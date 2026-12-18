package com.example.splatter.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import com.example.splatter.processor.imports.ImportPlanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Android half of Space (photos of a room) and "Video → 3D": turns picked
 * images / a picked video into the same `rgb_<timestamp>.jpg` +
 * `intrinsics_<timestamp>.txt` dataset the rest of the app already processes.
 * The SfM stage never needs to know the frames came from the gallery instead
 * of the camera.
 */
object MediaImporter {
    private const val TAG = "MediaImporter"

    data class Summary(
        val frameCount: Int,
        val candidates: Int,
        val width: Int,
        val height: Int
    )

    /** Copies, orientates and downscales picked photos into [datasetDir]. */
    suspend fun importPhotos(
        context: Context,
        uris: List<Uri>,
        datasetDir: File,
        onProgress: (done: Int, total: Int) -> Unit
    ): Summary = withContext(Dispatchers.IO) {
        datasetDir.mkdirs()
        val chosen = ImportPlanner.selectPhotoIndices(uris.size, ImportPlanner.MAX_PHOTOS)
        val baseTs = System.currentTimeMillis()
        var saved = 0
        var lastW = 0
        var lastH = 0

        for ((slot, uriIndex) in chosen.withIndex()) {
            val uri = uris[uriIndex]
            try {
                val photo = readPhoto(context, uri) ?: continue
                val ts = baseTs + saved
                File(datasetDir, "rgb_$ts.jpg").writeBytes(photo.jpeg)
                File(datasetDir, "intrinsics_$ts.txt").writeText(photo.intrinsics.toFileText(photo.focal35))
                saved++
                lastW = photo.intrinsics.width
                lastH = photo.intrinsics.height
            } catch (e: OutOfMemoryError) {
                Log.w(TAG, "Skipping oversized photo $uri")
                System.gc()
            } catch (e: Exception) {
                Log.w(TAG, "Skipping unreadable photo $uri: ${e.message}")
            }
            onProgress(slot + 1, chosen.size)
        }
        Summary(saved, chosen.size, lastW, lastH)
    }

    /** Extracts evenly spaced, sharpness-filtered frames from a picked video. */
    suspend fun importVideo(
        context: Context,
        uri: Uri,
        datasetDir: File,
        onProgress: (done: Int, total: Int) -> Unit
    ): Summary = withContext(Dispatchers.IO) {
        datasetDir.mkdirs()
        val retriever = MediaMetadataRetriever()
        val tempFiles = ArrayList<File>()
        try {
            retriever.setDataSource(context, uri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val timestamps = ImportPlanner.planVideoTimestamps(
                durationMs,
                maxFrames = ImportPlanner.MAX_VIDEO_FRAMES
            )
            if (timestamps.isEmpty()) return@withContext Summary(0, 0, 0, 0)

            val videoWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val videoHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            val displayW = if (rotation == 90 || rotation == 270) videoHeight else videoWidth
            val displayH = if (rotation == 90 || rotation == 270) videoWidth else videoHeight

            val files = ArrayList<File>()
            val scores = ArrayList<Float>()
            var lastW = 0
            var lastH = 0

            for ((i, timeMs) in timestamps.withIndex()) {
                val bitmap = try {
                    decodeVideoFrame(retriever, timeMs * 1000L, displayW, displayH)
                } catch (e: Exception) {
                    Log.w(TAG, "Video frame $timeMs ms failed: ${e.message}")
                    null
                } ?: continue
                try {
                    val normalized = scaleDownIfNeeded(bitmap, ImportPlanner.TARGET_IMAGE_MAX_DIM)
                    val pixels = IntArray(normalized.width * normalized.height)
                    normalized.getPixels(pixels, 0, normalized.width, 0, 0, normalized.width, normalized.height)
                    val score = ImportPlanner.sharpness(pixels, normalized.width, normalized.height)
                    val jpeg = ByteArrayOutputStream().use { out ->
                        normalized.compress(Bitmap.CompressFormat.JPEG, 90, out)
                        out.toByteArray()
                    }
                    val tmp = File(datasetDir, "import_cand_$i.jpg")
                    tmp.writeBytes(jpeg)
                    tempFiles.add(tmp)
                    files.add(tmp)
                    scores.add(score)
                    lastW = normalized.width
                    lastH = normalized.height
                    if (normalized !== bitmap) normalized.recycle()
                } finally {
                    bitmap.recycle()
                }
                onProgress(i + 1, timestamps.size)
            }

            if (files.isEmpty()) return@withContext Summary(0, 0, 0, 0)
            val keep = ImportPlanner.selectSharpFrameIndices(scores, ImportPlanner.MIN_FRAMES_FOR_SFM)
                .filter { it in files.indices }
            val baseTs = System.currentTimeMillis()
            val intrinsics = ImportPlanner.intrinsicsFor(lastW, lastH, ImportPlanner.DEFAULT_FOCAL_35MM)
            var saved = 0
            for (idx in keep) {
                val ts = baseTs + saved
                val dest = File(datasetDir, "rgb_$ts.jpg")
                if (files[idx].renameTo(dest)) {
                    File(datasetDir, "intrinsics_$ts.txt")
                        .writeText(intrinsics.toFileText(ImportPlanner.DEFAULT_FOCAL_35MM))
                    saved++
                }
            }
            Summary(saved, files.size, lastW, lastH)
        } catch (e: Exception) {
            Log.e(TAG, "Video import failed: ${e.message}", e)
            Summary(0, 0, 0, 0)
        } finally {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) retriever.close()
                else @Suppress("DEPRECATION") retriever.release()
            } catch (_: Exception) {
            }
            // Remove any temp candidates that were not promoted (rejected blurry frames).
            tempFiles.forEach { if (it.exists()) it.delete() }
        }
    }

    // ---- photo helpers ----

    private class PhotoData(
        val jpeg: ByteArray,
        val intrinsics: com.example.splatter.processor.imports.ImportIntrinsics,
        val focal35: Double
    )

    private fun readPhoto(context: Context, uri: Uri): PhotoData? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        var sample = 1
        while (max(srcW, srcH) / (sample * 2) >= ImportPlanner.TARGET_IMAGE_MAX_DIM) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: return null

        var orientation = ExifInterface.ORIENTATION_NORMAL
        var focal35 = ImportPlanner.DEFAULT_FOCAL_35MM
        try {
            resolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                orientation = exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
                val f35 = exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0.0)
                if (f35 in 8.0..300.0) focal35 = f35
            }
        } catch (_: Exception) {
        }

        val oriented = applyExifOrientation(raw, orientation)
        val finalBmp = scaleDownIfNeeded(oriented, ImportPlanner.TARGET_IMAGE_MAX_DIM)
        if (oriented !== raw) raw.recycle()
        if (finalBmp !== oriented) oriented.recycle()

        val jpeg = ByteArrayOutputStream().use { out ->
            finalBmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
            out.toByteArray()
        }
        val intrinsics = ImportPlanner.intrinsicsFor(finalBmp.width, finalBmp.height, focal35)
        finalBmp.recycle()
        return PhotoData(jpeg, intrinsics, focal35)
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        if (orientation == ExifInterface.ORIENTATION_NORMAL ||
            orientation == ExifInterface.ORIENTATION_UNDEFINED
        ) return bitmap
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            else -> return bitmap
        }
        return try {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (_: OutOfMemoryError) {
            bitmap
        }
    }

    // ---- video helpers ----

    private fun decodeVideoFrame(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        displayW: Int,
        displayH: Int
    ): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 &&
            displayW > 0 && displayH > 0
        ) {
            val scale = min(
                1f,
                ImportPlanner.TARGET_IMAGE_MAX_DIM.toFloat() / max(displayW, displayH).toFloat()
            )
            val dstW = (displayW * scale).roundToInt().coerceAtLeast(1)
            val dstH = (displayH * scale).roundToInt().coerceAtLeast(1)
            try {
                retriever.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST,
                    dstW,
                    dstH
                )?.let { return it }
            } catch (_: Exception) {
                // Fall back to a full frame below.
            }
        }
        return retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
    }

    private fun scaleDownIfNeeded(bitmap: Bitmap, maxDim: Int): Bitmap {
        val longest = max(bitmap.width, bitmap.height)
        if (longest <= maxDim) return bitmap
        val scale = maxDim.toFloat() / longest.toFloat()
        val w = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
        val h = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
        return try {
            Bitmap.createScaledBitmap(bitmap, w, h, true)
        } catch (_: OutOfMemoryError) {
            bitmap
        }
    }
}
