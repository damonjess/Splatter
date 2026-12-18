package com.example.splatter.processor.imports

import kotlin.math.sqrt

/** Pinhole intrinsics for an imported frame, in pixels of its stored orientation. */
data class ImportIntrinsics(
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    val width: Int,
    val height: Int
) {
    /** Comma-separated form matching `intrinsics_*.txt`: fx,fy,cx,cy,w,h,focal35. */
    fun toFileText(focalLength35mm: Double): String =
        "$fx,$fy,$cx,$cy,$width,$height,$focalLength35mm"
}

/**
 * Pure planning logic for turning a user's photos or a video into a Splatter
 * SfM dataset. Android I/O (MediaMetadataRetriever / BitmapFactory) lives in
 * MediaImporter; everything that can be reasoned about without a device is
 * here and unit tested.
 */
object ImportPlanner {
    const val MAX_PHOTOS = 60
    const val MAX_VIDEO_FRAMES = 60
    const val MIN_FRAMES_FOR_SFM = 6
    /** Polycam Space manual-capture minimum: 20 overlapping photos of one room. */
    const val SPACE_MIN_PHOTOS = 20
    /** Longest edge of stored import frames (enough texture for colours, bounded memory). */
    const val TARGET_IMAGE_MAX_DIM = 1600
    /** Typical phone main-camera 35mm-equivalent focal length when EXIF is missing. */
    const val DEFAULT_FOCAL_35MM = 26.0
    const val SENSOR_WIDTH_35MM = 36.0

    /**
     * Evenly spaced timestamps for video frame extraction. Short clips get a
     * frame every [minIntervalMs]; long clips spread [maxFrames] over the
     * whole duration so the model still sees the complete camera move.
     */
    fun planVideoTimestamps(
        durationMs: Long,
        maxFrames: Int = MAX_VIDEO_FRAMES,
        minIntervalMs: Long = 180L
    ): List<Long> {
        if (durationMs <= 0L || maxFrames < 2) return emptyList()
        val intervals = (durationMs / minIntervalMs.coerceAtLeast(1L))
            .coerceIn(1L, (maxFrames - 1).toLong())
        val count = intervals.toInt() + 1
        val last = (durationMs - 30L).coerceAtLeast(0L)
        return List(count) { i ->
            if (i == count - 1) last else (last.toDouble() * i / (count - 1)).toLong()
        }.distinct()
    }

    /**
     * Camera intrinsics from display-oriented image dimensions and EXIF's
     * 35 mm equivalent focal length. The 35 mm convention is defined on the
     * sensor's long side, so a portrait frame uses max(width, height) too.
     */
    fun intrinsicsFor(
        width: Int,
        height: Int,
        focalLength35mm: Double? = null
    ): ImportIntrinsics {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val f35 = (focalLength35mm ?: DEFAULT_FOCAL_35MM)
            .takeIf { it.isFinite() && it in 8.0..300.0 } ?: DEFAULT_FOCAL_35MM
        val f = (maxOf(w, h) * f35 / SENSOR_WIDTH_35MM).toFloat().coerceAtLeast(1f)
        return ImportIntrinsics(f, f, w * 0.5f, h * 0.5f, w, h)
    }

    /** Number of frames to store from a photo picker selection. */
    fun selectPhotoIndices(total: Int, maxPhotos: Int = MAX_PHOTOS): List<Int> {
        if (total <= 0) return emptyList()
        if (total <= maxPhotos) return (0 until total).toList()
        return List(maxPhotos) { i ->
            (i.toDouble() * (total - 1) / (maxPhotos - 1)).toInt().coerceIn(0, total - 1)
        }.distinct()
    }

    /**
     * Variance of the Laplacian over a luminance image. Sharp, detailed frames
     * score high; motion-blurred frames score low. Used to drop the worst
     * video frames before SfM without ever dropping below [minKeep].
     */
    fun sharpness(pixels: IntArray, width: Int, height: Int): Float {
        if (width < 8 || height < 8 || pixels.size < width * height) return 0f
        val step = maxOf(1, maxOf(width, height) / 320)
        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        var y = step
        while (y < height - step) {
            var x = step
            while (x < width - step) {
                val c = luma(pixels[y * width + x])
                val up = luma(pixels[(y - step) * width + x])
                val down = luma(pixels[(y + step) * width + x])
                val left = luma(pixels[y * width + (x - step)])
                val right = luma(pixels[y * width + (x + step)])
                val lap = (4f * c - up - down - left - right).toDouble()
                sum += lap
                sumSq += lap * lap
                count++
                x += step
            }
            y += step
        }
        if (count == 0) return 0f
        val mean = sum / count
        val variance = sumSq / count - mean * mean
        return if (variance.isFinite()) sqrt(variance.coerceAtLeast(0.0)).toFloat() else 0f
    }

    /**
     * Indices of frames worth keeping (input order preserved). Frames scoring
     * below 30% of the clip's median sharpness are treated as blurry, unless
     * that would leave fewer than [minKeep] frames.
     */
    fun selectSharpFrameIndices(scores: List<Float>, minKeep: Int = MIN_FRAMES_FOR_SFM): List<Int> {
        if (scores.isEmpty()) return emptyList()
        val sorted = scores.sorted()
        val median = sorted[sorted.size / 2]
        val cutoff = median * 0.30f
        var kept = scores.indices.filter { scores[it] >= cutoff }.toMutableList()
        if (kept.size < minKeep.coerceAtMost(scores.size)) {
            val keepSet = kept.toSet().toMutableSet()
            for (idx in scores.indices.sortedByDescending { scores[it] }) {
                if (keepSet.size >= minKeep.coerceAtMost(scores.size)) break
                keepSet.add(idx)
            }
            kept = keepSet.toMutableList()
        }
        kept.sort()
        return kept
    }

    private fun luma(color: Int): Float =
        ((color shr 16) and 0xFF) * 0.299f +
            ((color shr 8) and 0xFF) * 0.587f +
            (color and 0xFF) * 0.114f
}
