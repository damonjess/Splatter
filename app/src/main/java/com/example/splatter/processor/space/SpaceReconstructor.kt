package com.example.splatter.processor.space

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.example.splatter.model.SpaceScanType
import com.example.splatter.processor.CameraPose
import com.example.splatter.processor.DepthIntrinsics
import com.example.splatter.processor.FrameProcessor
import com.example.splatter.processor.PhotogrammetryProcessor
import com.example.splatter.processor.mesh.DepthFilters
import com.example.splatter.processor.mesh.DepthFrame
import com.example.splatter.processor.mesh.DepthMeshFuser
import com.example.splatter.processor.mesh.GlbWriter
import com.example.splatter.processor.mesh.MeshColorBaker
import com.example.splatter.processor.mesh.MeshIo
import com.example.splatter.processor.mesh.PhotoView
import com.example.splatter.processor.mesh.TriangleMesh
import com.example.splatter.processor.room.CapturedPlane
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * On-device Space reconstruction pipeline.
 *
 *  1. Pick spatial keyframes from the saved ARCore frames.
 *  2. Filter raw depth by confidence + median and fuse frames with
 *     [DepthMeshFuser] in one ARCore world frame (rooms stay aligned).
 *  3. Clean, smooth and normalise the mesh.
 *  4. Measure rooms/doorways/walls with [SpaceLayoutBuilder] and save the plan.
 *  5. Balance photo exposure, bake one multi-view texture atlas with
 *     perspective-correct projection and occlusion checks, and write
 *     textured GLB + OBJ/MTL/JPEG. If atlas baking is not possible, fall back
 *     to per-vertex photo baking and vertex-coloured PLY/OBJ/GLB.
 *  6. Save space_meta.txt so saves reopen without re-processing.
 */
object SpaceReconstructor {
    private const val TAG = "SpaceReconstructor"

    const val TEXTURE_FILENAME = "space_texture.jpg"
    const val MTL_FILENAME = "model_mesh.mtl"
    const val PLY_FILENAME = "model_mesh.ply"
    const val OBJ_FILENAME = "model_mesh.obj"
    const val GLB_FILENAME = "model_mesh.glb"

    data class Result(
        val mesh: TriangleMesh,
        val layout: SpaceLayout?,
        val metadata: SpaceMetadata,
        val usedTextureAtlas: Boolean
    )

    private class FrameInfo(
        val timestamp: Long,
        val pose: FloatArray,
        val fx: Float,
        val fy: Float,
        val cx: Float,
        val cy: Float,
        val imgWidth: Int,
        val imgHeight: Int
    ) {
        fun hasDepth(dir: File): Boolean = File(dir, "depth_$timestamp.raw").isFile
    }

    private class DepthData(val values: ShortArray, val width: Int, val height: Int)
    private class BitmapData(val pixels: IntArray, val width: Int, val height: Int)

    private class PreparedDepth(
        val frame: DepthFrame,
        val intrinsics: DepthIntrinsics,
        val confidenceUsed: Boolean,
        val validFraction: Float
    )

    private class ColorView(
        val frame: FrameInfo,
        val depth: DepthData?,
        val gain: ViewGain
    )

    suspend fun process(
        datasetDir: File,
        scanType: SpaceScanType,
        durationMs: Long,
        planes: List<CapturedPlane> = emptyList(),
        onProgress: (FrameProcessor.ProcessingProgress) -> Unit
    ): Result? = withContext(Dispatchers.IO) {
        val config = SpaceConfigs.forType(scanType)
        onProgress(FrameProcessor.ProcessingProgress("Scanning captured frames...", 4, 0))

        if (!datasetDir.exists() || !datasetDir.isDirectory) {
            Log.e(TAG, "Dataset directory does not exist: ${datasetDir.absolutePath}")
            return@withContext null
        }

        // Old derived files are removed up front so a failed run never leaves
        // a stale mesh, plan or metadata that looks like a fresh result.
        for (name in listOf(
            PLY_FILENAME, OBJ_FILENAME, GLB_FILENAME, MTL_FILENAME, TEXTURE_FILENAME,
            SpaceUvStore.FILENAME, SpaceLayout.FILENAME, SpaceLayout.SVG_FILENAME,
            SpaceMetadata.FILENAME, SpaceMeasurementsStore.FILENAME,
            SpaceDiagnostics.FILENAME
        )) {
            File(datasetDir, name).delete()
        }

        val frames = enumerateFrames(datasetDir)
        if (frames.isEmpty()) {
            Log.w(TAG, "No usable pose+rgb frames found in ${datasetDir.absolutePath}")
            return@withContext null
        }

        // ---- capture/tracking summary + motion outliers ----
        val allPoses = frames.mapIndexed { i, f -> SpaceFramePose(i, f.timestamp, f.pose) }
        val motionOutliers = SpaceKeyframeSelector.motionOutlierIndices(allPoses)
        val outlierDetails = ArrayList<String>()
        for (pos in motionOutliers.sorted()) {
            if (pos <= 0 || pos >= frames.size) continue
            val prev = frames[pos - 1]
            val cur = frames[pos]
            val dx = cur.pose[12] - prev.pose[12]
            val dy = cur.pose[13] - prev.pose[13]
            val dz = cur.pose[14] - prev.pose[14]
            val step = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
            val rot = angleBetweenDegrees(allPoses[pos - 1].forward(), allPoses[pos].forward())
            outlierDetails.add("${cur.timestamp}:${(step * 100).toInt()}cm/${rot.toInt()}deg/" +
                "${cur.timestamp - prev.timestamp}ms")
        }
        val usableFrames = frames.filterIndexed { idx, _ -> idx !in motionOutliers }
        val allDepthFramesRaw = frames.filter { it.hasDepth(datasetDir) }
        val depthFrames = usableFrames.filter { it.hasDepth(datasetDir) }
        if (depthFrames.isEmpty()) {
            Log.w(TAG, "No depth frames found in ${datasetDir.absolutePath}")
            return@withContext null
        }

        // Map each frame to the previous saved depth frame (even a frame later
        // rejected as a motion outlier) so depth consistency can be checked
        // against the closest capture in time.
        val previousDepthFrame = HashMap<Long, FrameInfo>()
        var rawPrevDepth: FrameInfo? = null
        for (f in allDepthFramesRaw) {
            if (rawPrevDepth != null && f.timestamp - rawPrevDepth.timestamp in 1..1_000L) {
                previousDepthFrame[f.timestamp] = rawPrevDepth
            }
            rawPrevDepth = f
        }

        var pathLength = 0f
        var maxFrameStep = 0f
        var maxFrameRotation = 0f
        var maxFrameGapMs = 0L
        for (i in 1 until frames.size) {
            val dx = frames[i].pose[12] - frames[i - 1].pose[12]
            val dy = frames[i].pose[13] - frames[i - 1].pose[13]
            val dz = frames[i].pose[14] - frames[i - 1].pose[14]
            val step = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
            pathLength += step
            if (step > maxFrameStep) maxFrameStep = step
            val rot = angleBetweenDegrees(allPoses[i - 1].forward(), allPoses[i].forward())
            if (rot > maxFrameRotation) maxFrameRotation = rot
            val gap = frames[i].timestamp - frames[i - 1].timestamp
            if (gap > maxFrameGapMs) maxFrameGapMs = gap
        }
        var maxDepthGapMs = 0L
        for (i in 1 until depthFrames.size) {
            val gap = depthFrames[i].timestamp - depthFrames[i - 1].timestamp
            if (gap > maxDepthGapMs) maxDepthGapMs = gap
        }
        val missingDepthFrames = frames.size - allDepthFramesRaw.size
        val missingConfidenceFrames = allDepthFramesRaw.count {
            !File(datasetDir, "confidence_${it.timestamp}.raw").isFile
        }
        val firstDepthIntrinsics = depthFrames.firstNotNullOfOrNull { frame ->
            val depth = loadDepth(datasetDir, frame.timestamp) ?: return@firstNotNullOfOrNull null
            DepthIntrinsics.fromImage(
                frame.fx, frame.fy, frame.cx, frame.cy,
                frame.imgWidth, frame.imgHeight, depth.width, depth.height
            )
        }

        // ---- keyframes ----
        val geometryFrames = selectFrames(
            depthFrames, config.maxGeometryFrames, config.keyframeTranslationM, config.keyframeRotationDeg
        )
        val colorFrames = selectFrames(
            usableFrames, config.maxColorViews, config.keyframeTranslationM * 0.8f, config.keyframeRotationDeg * 0.8f
        )
        if (geometryFrames.isEmpty()) {
            Log.w(TAG, "No geometry keyframes selected")
            return@withContext null
        }
        Log.i(
            TAG,
            "Space ${scanType.id}: ${frames.size} frames, " +
                "${motionOutliers.size} motion outliers, ${depthFrames.size} depth frames, " +
                "${geometryFrames.size} geometry keyframes, ${colorFrames.size} colour views"
        )

        // ---- depth fusion ----
        val fuser = DepthMeshFuser(
            voxelSize = config.voxelSizeMeters,
            maxTriangles = config.maxTriangles,
            minComponentTriangles = config.minComponentTriangles,
            depthToleranceFactor = config.depthToleranceFactor
        )
        var fusedFrames = 0
        var fusionSkippedOverlap = 0
        var fusionSkippedIntrinsics = 0
        var fusionLoadFailures = 0
        var overlapChecks = 0
        val overlapMedians = ArrayList<Float>()
        val overlapInliers = ArrayList<Float>()
        var confidenceUsedFrames = 0
        var confidenceMissingFrames = 0
        val strideCounts = IntArray(9)
        var quadsEvaluated = 0
        var fullQuadsEmitted = 0
        var partialQuadsEmitted = 0
        var quadsMissingDepth = 0
        var quadsOutOfRange = 0
        var quadsDepthJump = 0
        var quadsAlreadyCovered = 0
        var minValidDepthFraction = 1f
        for ((index, frame) in geometryFrames.withIndex()) {
            ensureActive()
            if (fuser.isFull) {
                Log.i(TAG, "Triangle cap reached after ${index + 1}/${geometryFrames.size} frames")
                break
            }
            val prepared = prepareDepth(datasetDir, frame, config, median = true)
            if (prepared == null) {
                val depthExists = frame.hasDepth(datasetDir)
                if (depthExists) fusionSkippedIntrinsics++ else fusionLoadFailures++
                continue
            }
            val currentDepth = prepared.frame

            // Compare the keyframe with the closest saved depth frame in time.
            // Only a severe disagreement (tracking jump / stale depth buffer)
            // is dropped; small viewpoint changes and occlusion edges are normal.
            val previousInfo = previousDepthFrame[frame.timestamp]
            if (previousInfo != null) {
                val previousPrepared = prepareDepth(datasetDir, previousInfo, config, median = false)
                if (previousPrepared != null) {
                    val overlap = SpaceDepthOverlap.evaluate(
                        previousPrepared.frame,
                        currentDepth,
                        config.minDepthMeters,
                        config.maxDepthMeters,
                        sampleStep = 4
                    )
                    if (overlap != null && overlap.samples >= 60) {
                        overlapChecks++
                        overlapMedians.add(overlap.medianAbsErrorM)
                        overlapInliers.add(overlap.inlierFraction)
                        if (overlap.medianAbsErrorM > 0.15f && overlap.inlierFraction < 0.25f) {
                            fusionSkippedOverlap++
                            Log.w(
                                TAG,
                                "Skipping depth keyframe ${frame.timestamp}: " +
                                    "overlap residual ${(overlap.medianAbsErrorM * 100).toInt()} cm, " +
                                    "inliers ${(overlap.inlierFraction * 100).toInt()}%"
                            )
                            continue
                        }
                    }
                }
            }

            if (prepared.confidenceUsed) confidenceUsedFrames++ else confidenceMissingFrames++
            if (prepared.validFraction < minValidDepthFraction) minValidDepthFraction = prepared.validFraction
            val medianDepthM = DepthFilters.medianDepthMm(currentDepth.depthMm) / 1000f
            val stride = if (medianDepthM > 0f) {
                DepthFilters.suggestStride(medianDepthM, currentDepth.fx, config.voxelSizeMeters * 1.5f)
            } else 1
            strideCounts[stride.coerceIn(0, 8)]++
            val fused = fuser.fuseFrame(
                frame = currentDepth,
                minDepthM = config.minDepthMeters,
                maxDepthM = config.maxDepthMeters,
                stride = stride
            )
            fusedFrames++
            quadsEvaluated += fused.quadsEvaluated
            fullQuadsEmitted += fused.fullQuadsEmitted
            partialQuadsEmitted += fused.partialQuadsEmitted
            quadsMissingDepth += fused.quadsMissingDepth
            quadsOutOfRange += fused.quadsOutOfRange
            quadsDepthJump += fused.quadsDepthJump
            quadsAlreadyCovered += fused.quadsAlreadyCovered
            val percent = 8 + ((index + 1).toFloat() / geometryFrames.size * 46).toInt()
            onProgress(
                FrameProcessor.ProcessingProgress(
                    currentStep = "Fusing depth frame ${index + 1}/${geometryFrames.size}...",
                    progressPercent = percent.coerceAtMost(54),
                    pointCount = fuser.vertexCount
                )
            )
        }

        var mesh = fuser.buildMesh()
        val rawTriangleCount = mesh.triangleCount
        val rawVertexCount = mesh.vertexCount
        if (mesh.triangleCount == 0) {
            Log.w(TAG, "Space mesh came out empty")
            return@withContext null
        }

        onProgress(FrameProcessor.ProcessingProgress("Cleaning and smoothing mesh...", 57, mesh.vertexCount))
        mesh = SpaceMeshCleaner.clean(mesh, config.minComponentTriangles)
        if (mesh.triangleCount == 0) return@withContext null
        // Drop floating fragments relative to the whole capture (for example a
        // stray 2,000-triangle island beside a 700,000-triangle room).
        mesh = SpaceMeshCleaner.keepMainComponents(mesh, minTriangles = 160, minFraction = 0.01f)
        if (mesh.triangleCount == 0) return@withContext null
        mesh.laplacianSmooth(iterations = config.smoothingIterations.coerceAtLeast(0), alpha = config.smoothingAlpha)
        mesh.computeNormals()
        val meshStats = SpaceMeshStats.summarize(mesh)

        val stats = SpaceCaptureStatsStore.load(datasetDir)

        // ---- measured layout ----
        onProgress(FrameProcessor.ProcessingProgress("Measuring rooms and openings...", 61, mesh.vertexCount))
        val layout = try {
            SpaceLayoutBuilder.build(
                mesh = mesh,
                config = config,
                planes = planes,
                floorYHint = stats?.floorY,
                ceilingYHint = stats?.ceilingY,
                coveragePercent = stats?.coveragePercent ?: 0,
                depthConfidencePercent = stats?.depthConfidencePercent ?: 0
            )
        } catch (e: Exception) {
            Log.w(TAG, "Layout measurement failed: ${e.message}")
            null
        }
        if (layout != null) {
            try {
                File(datasetDir, SpaceLayout.FILENAME).writeText(layout.toText())
                val svg = layout.toSvg("Space plan")
                if (svg.isNotEmpty()) File(datasetDir, SpaceLayout.SVG_FILENAME).writeText(svg)
            } catch (e: Exception) {
                Log.w(TAG, "Could not save layout files: ${e.message}")
            }
        }

        // ---- photo views: depth + exposure balance ----
        onProgress(FrameProcessor.ProcessingProgress("Balancing photo exposure...", 64, mesh.vertexCount))
        val colorViews = ArrayList<ColorView>(colorFrames.size)
        for ((index, frame) in colorFrames.withIndex()) {
            ensureActive()
            val depth = loadDepth(datasetDir, frame.timestamp)
            val gain = estimateGain(datasetDir, frame, depth)
            colorViews.add(ColorView(frame, depth, gain))
            if (index % 20 == 0) {
                onProgress(
                    FrameProcessor.ProcessingProgress(
                        "Balancing photo exposure ${index + 1}/${colorFrames.size}...",
                        (65 + 4f * index / colorFrames.size.coerceAtLeast(1)).toInt(),
                        mesh.vertexCount
                    )
                )
            }
        }

        // ---- texture atlas with vertex-colour fallback ----
        var atlasResult: TextureAtlasResult? = null
        var jpegBytes: ByteArray? = null
        var meshBaked = false
        var atlasPrepared = false
        var atlasNeededViews = 0
        var atlasAssignedViews = 0

        if (colorViews.isNotEmpty()) {
            try {
                val metas = colorViews.map { view ->
                    AtlasViewMeta(
                        pose = view.frame.pose,
                        fx = view.frame.fx, fy = view.frame.fy,
                        cx = view.frame.cx, cy = view.frame.cy,
                        imgWidth = view.frame.imgWidth, imgHeight = view.frame.imgHeight,
                        depthMm = view.depth?.values,
                        depthWidth = view.depth?.width ?: 0,
                        depthHeight = view.depth?.height ?: 0,
                        gainR = view.gain.r, gainG = view.gain.g, gainB = view.gain.b
                    )
                }
                val builder = SpaceTextureAtlas.prepare(mesh, metas, config.atlasMaxSize)
                if (builder != null) {
                    atlasPrepared = true
                    val needed = builder.viewsNeeded()
                    atlasNeededViews = needed.size
                    for ((k, viewIndex) in needed.withIndex()) {
                        ensureActive()
                        onProgress(
                            FrameProcessor.ProcessingProgress(
                                "Baking photo texture ${k + 1}/${needed.size}...",
                                (70 + 18f * k / needed.size.coerceAtLeast(1)).toInt(),
                                mesh.vertexCount
                            )
                        )
                        val bitmapData = try {
                            decodeFullBitmap(File(datasetDir, "rgb_${colorViews[viewIndex].frame.timestamp}.jpg"))
                        } catch (oom: OutOfMemoryError) {
                            System.gc()
                            null
                        }
                        if (bitmapData != null) {
                            builder.rasterizeView(viewIndex, bitmapData.pixels, bitmapData.width, bitmapData.height)
                        }
                    }
                    val result = builder.finish()
                    atlasAssignedViews = result.assignedViewCount
                    if (result.valid) {
                        val encoded = encodeAtlasJpeg(result)
                        if (encoded != null) {
                            jpegBytes = encoded
                            atlasResult = result
                            meshBaked = true
                            File(datasetDir, TEXTURE_FILENAME).writeBytes(encoded)
                            SpaceUvStore.save(datasetDir, result.cornerUvs)
                        } else {
                            Log.w(TAG, "Atlas JPEG encode failed; using vertex colours")
                        }
                    } else {
                        Log.w(TAG, "Atlas painted too few triangles (${result.paintedTriangles}/${result.totalTriangles}); using vertex colours")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Texture atlas failed (${e.message}); using vertex colours")
                atlasResult = null
                jpegBytes = null
            } catch (oom: OutOfMemoryError) {
                Log.w(TAG, "Texture atlas ran out of memory; using vertex colours")
                System.gc()
                atlasResult = null
                jpegBytes = null
            }
        }

        if (!meshBaked && colorViews.isNotEmpty()) {
            val baker = MeshColorBaker(mesh, sharpColors = true)
            for ((index, view) in colorViews.withIndex()) {
                ensureActive()
                val bitmapData = try {
                    decodeFullBitmap(File(datasetDir, "rgb_${view.frame.timestamp}.jpg"))
                } catch (oom: OutOfMemoryError) {
                    System.gc()
                    null
                } catch (e: Exception) {
                    Log.w(TAG, "Skipping colour view ${view.frame.timestamp}: ${e.message}")
                    null
                }
                if (bitmapData != null) {
                    baker.bakeView(
                        PhotoView(
                            pixels = bitmapData.pixels,
                            width = bitmapData.width,
                            height = bitmapData.height,
                            pose = view.frame.pose,
                            fx = (view.frame.fx * bitmapData.width / view.frame.imgWidth).coerceAtLeast(1f),
                            fy = (view.frame.fy * bitmapData.height / view.frame.imgHeight).coerceAtLeast(1f),
                            cx = view.frame.cx * bitmapData.width / view.frame.imgWidth,
                            cy = view.frame.cy * bitmapData.height / view.frame.imgHeight,
                            depthMm = view.depth?.values,
                            depthWidth = view.depth?.width ?: 0,
                            depthHeight = view.depth?.height ?: 0,
                            gainR = view.gain.r, gainG = view.gain.g, gainB = view.gain.b
                        )
                    )
                }
                if (index % 8 == 0) {
                    onProgress(
                        FrameProcessor.ProcessingProgress(
                            "Baking photo colours ${index + 1}/${colorViews.size}...",
                            (74 + 18f * index / colorViews.size.coerceAtLeast(1)).toInt(),
                            mesh.vertexCount
                        )
                    )
                }
            }
            baker.applyTo(mesh)
        } else if (!meshBaked) {
            // No RGB photos: neutral clay colours, geometry is still usable.
            val colors = mesh.colors
            for (i in colors.indices) colors[i] = 0.62f
        }

        // ---- exports ----
        onProgress(FrameProcessor.ProcessingProgress("Writing mesh files...", 95, mesh.vertexCount))
        var texturedGlb = false
        var texturedObj = false
        try {
            FileOutputStream(File(datasetDir, PLY_FILENAME)).use { MeshIo.writePly(mesh, it) }
        } catch (e: Exception) {
            Log.e(TAG, "PLY export failed: ${e.message}")
        }
        if (atlasResult != null && jpegBytes != null) {
            try {
                FileOutputStream(File(datasetDir, OBJ_FILENAME)).use {
                    MeshIo.writeObjTextured(mesh, atlasResult.cornerUvs, MTL_FILENAME, it)
                }
                FileOutputStream(File(datasetDir, MTL_FILENAME)).use {
                    MeshIo.writeMtl(TEXTURE_FILENAME, it)
                }
                texturedObj = true
            } catch (e: Exception) {
                Log.e(TAG, "Textured OBJ export failed: ${e.message}")
            }
            try {
                File(datasetDir, GLB_FILENAME).writeBytes(
                    GlbWriter.encodeTextured(mesh, jpegBytes, atlasResult.cornerUvs, "image/jpeg")
                )
                texturedGlb = true
            } catch (e: Exception) {
                Log.e(TAG, "Textured GLB export failed: ${e.message}")
            }
        }
        if (!texturedObj) {
            try {
                FileOutputStream(File(datasetDir, OBJ_FILENAME)).use { MeshIo.writeObj(mesh, it) }
            } catch (e: Exception) {
                Log.e(TAG, "OBJ export failed: ${e.message}")
            }
        }
        if (!texturedGlb) {
            try {
                if (mesh.triangleCount > 0) {
                    File(datasetDir, GLB_FILENAME).writeBytes(GlbWriter.encode(mesh))
                }
            } catch (e: Exception) {
                Log.w(TAG, "GLB export skipped: ${e.message}")
            }
        }
        if (!texturedObj) File(datasetDir, MTL_FILENAME).delete()
        if (atlasResult == null) {
            File(datasetDir, TEXTURE_FILENAME).delete()
            File(datasetDir, SpaceUvStore.FILENAME).delete()
        }

        // ---- diagnostics ----
        try {
            val diag = SpaceDiagnosticsBuilder()
            diag.section("capture")
            diag.line("scan_type", scanType.id)
            diag.line("duration_ms", durationMs)
            diag.line("frames", frames.size)
            diag.line("frames_with_depth", allDepthFramesRaw.size)
            diag.line("frames_missing_depth", missingDepthFrames)
            diag.line("frames_missing_confidence", missingConfidenceFrames)
            diag.line("max_frame_gap_ms", maxFrameGapMs)
            diag.line("max_depth_gap_ms", maxDepthGapMs)
            diag.line("geometry_frames_selected", geometryFrames.size)
            diag.line("geometry_frames_fused", fusedFrames)
            diag.line("geometry_frames_skipped_overlap", fusionSkippedOverlap)
            diag.line("geometry_frames_skipped_intrinsics", fusionSkippedIntrinsics)
            diag.line("geometry_frames_load_failed", fusionLoadFailures)
            diag.line("color_views_selected", colorFrames.size)
            diag.line("confidence_frames_used", confidenceUsedFrames)
            diag.line("confidence_frames_missing", confidenceMissingFrames)
            val confidenceDimsFiles = allDepthFramesRaw.count {
                File(datasetDir, "confdims_${it.timestamp}.txt").isFile
            }
            diag.line("confidence_dims_files", confidenceDimsFiles)
            firstDepthIntrinsics?.let { intr ->
                diag.line("image_size", "${intr.imageWidth}x${intr.imageHeight}")
                diag.line("depth_size", "${intr.depthWidth}x${intr.depthHeight}")
                diag.line("depth_image_to_depth_scale", intr.imageToDepthScale)
                diag.line("depth_fx", intr.fx)
                diag.line("depth_fy", intr.fy)
                diag.line("depth_cx", intr.cx)
                diag.line("depth_cy", intr.cy)
                diag.line("depth_crop_left_px", (intr.imageWidth - intr.depthWidth / intr.imageToDepthScale) * 0.5f)
                diag.line("depth_crop_top_px", (intr.imageHeight - intr.depthHeight / intr.imageToDepthScale) * 0.5f)
            }

            diag.section("tracking")
            diag.line("path_length_m", pathLength)
            diag.line("max_frame_step_m", maxFrameStep)
            diag.line("max_frame_rotation_deg", maxFrameRotation)
            diag.line("motion_outliers", motionOutliers.size)
            if (outlierDetails.isNotEmpty()) {
                diag.line("motion_outlier_details", outlierDetails.joinToString("; "))
            }
            diag.line("depth_overlap_checks", overlapChecks)
            diag.line("depth_overlap_median_cm", medianOf(overlapMedians) * 100f)
            diag.line("depth_overlap_max_cm", (overlapMedians.maxOrNull() ?: 0f) * 100f)
            diag.line("depth_overlap_min_inliers_pct", (overlapInliers.minOrNull() ?: 0f) * 100f)

            diag.section("fusion")
            diag.line("min_valid_depth_fraction", minValidDepthFraction)
            diag.line("stride_counts", strideCounts.withIndex().filter { it.value > 0 }
                .joinToString(",") { "${it.index}:${it.value}" })
            diag.line("quads_evaluated", quadsEvaluated)
            diag.line("full_quads_emitted", fullQuadsEmitted)
            diag.line("partial_quads_emitted", partialQuadsEmitted)
            diag.line("quads_missing_depth", quadsMissingDepth)
            diag.line("quads_out_of_range", quadsOutOfRange)
            diag.line("quads_depth_jump", quadsDepthJump)
            diag.line("quads_already_covered", quadsAlreadyCovered)
            diag.line("raw_triangles", rawTriangleCount)
            diag.line("raw_vertices", rawVertexCount)

            diag.section("mesh")
            diag.line("triangles", meshStats.triangles)
            diag.line("vertices", meshStats.vertices)
            diag.line("unique_positions", meshStats.uniquePositions)
            diag.line("boundary_edges", meshStats.boundaryEdges)
            diag.line("manifold_edges", meshStats.manifoldEdges)
            diag.line("non_manifold_edges", meshStats.nonManifoldEdges)
            diag.line("connected_components", meshStats.connectedComponents)
            diag.line("surface_area_m2", meshStats.surfaceAreaM2)
            diag.line("bbox_min", "${meshStats.bboxMinX},${meshStats.bboxMinY},${meshStats.bboxMinZ}")
            diag.line("bbox_max", "${meshStats.bboxMaxX},${meshStats.bboxMaxY},${meshStats.bboxMaxZ}")

            diag.section("texture")
            diag.line("mode", if (atlasResult != null) "atlas" else "vertex_colors")
            diag.line("atlas_prepared", atlasPrepared)
            diag.line("views_needed", atlasNeededViews)
            diag.line("views_assigned", atlasAssignedViews)
            val gains = colorViews.map { it.gain }
            diag.line("gain_r_min", gains.minOfOrNull { it.r } ?: 1f)
            diag.line("gain_r_max", gains.maxOfOrNull { it.r } ?: 1f)
            diag.line("gain_g_min", gains.minOfOrNull { it.g } ?: 1f)
            diag.line("gain_g_max", gains.maxOfOrNull { it.g } ?: 1f)
            diag.line("gain_b_min", gains.minOfOrNull { it.b } ?: 1f)
            diag.line("gain_b_max", gains.maxOfOrNull { it.b } ?: 1f)
            val atlas = atlasResult
            if (atlas != null) {
                diag.line("atlas_size", "${atlas.width}x${atlas.height}")
                diag.line("charts", atlas.chartCount)
                diag.line("painted_triangles", atlas.paintedTriangles)
                diag.line("total_triangles", atlas.totalTriangles)
                diag.line("painted_texels", atlas.paintedTexels)
                diag.line("chart_triangle_texels", atlas.chartTriangleTexels)
                val atlasTexels = (atlas.width.toLong() * atlas.height).coerceAtLeast(1L).toFloat()
                diag.line("painted_texels_pct", atlas.paintedTexels / atlasTexels * 100f)
                diag.line("chart_texel_fill_pct", atlas.chartTriangleTexels / atlasTexels * 100f)
                if (meshStats.surfaceAreaM2 > 0f) {
                    diag.line(
                        "density_px_per_m",
                        kotlin.math.sqrt(atlas.chartTriangleTexels / meshStats.surfaceAreaM2)
                    )
                }
            }
            diag.line("textured_obj", texturedObj)
            diag.line("textured_glb", texturedGlb)

            val report = diag.build()
            SpaceDiagnostics.save(datasetDir, report)
            Log.i(
                TAG,
                "Space diagnostics: ${meshStats.triangles} tris, ${meshStats.uniquePositions} unique verts, " +
                    "${atlasResult?.chartCount ?: 0} charts, " +
                    "${overlapMedians.size} overlap checks"
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not build Space diagnostics: ${e.message}")
        }

        // ---- metadata ----
        val metadata = SpaceMetadata(
            scanType = scanType,
            durationMs = durationMs,
            coveragePercent = stats?.coveragePercent ?: 0,
            depthConfidencePercent = stats?.depthConfidencePercent ?: 0,
            geometryFrames = fusedFrames,
            colorViews = colorViews.size,
            frameCount = frames.size,
            triangleCount = mesh.triangleCount,
            vertexCount = mesh.vertexCount,
            roomCount = layout?.rooms?.size ?: 0,
            doorwayCount = layout?.doorways?.size ?: 0,
            totalAreaM2 = layout?.totalAreaM2 ?: 0f,
            totalVolumeM3 = layout?.totalVolumeM3 ?: 0f,
            ceilingHeightM = layout?.ceilingHeightM ?: 0f,
            confidence = layout?.confidence
                ?: if (mesh.vertexCount >= 20_000) SpaceConfidence.MEDIUM else SpaceConfidence.LOW,
            hasTextureAtlas = atlasResult != null,
            hasTexturedGlb = texturedGlb,
            hasTexturedObj = texturedObj,
            createdMs = System.currentTimeMillis()
        )
        try {
            SpaceMetadata.save(File(datasetDir, SpaceMetadata.FILENAME), metadata)
            SpaceConfigStore.save(datasetDir, scanType)
        } catch (e: Exception) {
            Log.w(TAG, "Could not save Space metadata: ${e.message}")
        }

        onProgress(
            FrameProcessor.ProcessingProgress(
                currentStep = "Space ready — ${mesh.triangleCount} triangles",
                progressPercent = 98,
                pointCount = mesh.vertexCount,
                note = if (atlasResult != null) {
                    "Photo-textured Space · %d rooms · %d frames fused".format(metadata.roomCount, fusedFrames)
                } else {
                    "Space mesh with vertex colours · %d frames fused".format(fusedFrames)
                }
            )
        )
        Result(
            mesh = mesh,
            layout = layout,
            metadata = metadata,
            usedTextureAtlas = atlasResult != null
        )
    }

    private fun enumerateFrames(datasetDir: File): List<FrameInfo> {
        val poseFiles = datasetDir.listFiles { _, name -> name.startsWith("pose_") && name.endsWith(".txt") }
            ?.sortedBy { it.name.removePrefix("pose_").removeSuffix(".txt").toLongOrNull() ?: 0L }
            ?: return emptyList()
        val out = ArrayList<FrameInfo>(poseFiles.size)
        for (poseFile in poseFiles) {
            val ts = poseFile.name.removePrefix("pose_").removeSuffix(".txt").toLongOrNull() ?: continue
            val rgbFile = File(datasetDir, "rgb_$ts.jpg")
            if (!rgbFile.isFile) continue
            val pose = try {
                CameraPose.parsePoseFile(poseFile.readText())
            } catch (_: Exception) {
                null
            } ?: continue
            val intrinsics = parseIntrinsics(File(datasetDir, "intrinsics_$ts.txt"))
            var imgW = intrinsics?.getOrNull(4)?.toInt() ?: 0
            var imgH = intrinsics?.getOrNull(5)?.toInt() ?: 0
            if (imgW <= 0 || imgH <= 0) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(rgbFile.absolutePath, bounds)
                imgW = bounds.outWidth
                imgH = bounds.outHeight
            }
            if (imgW <= 0 || imgH <= 0) continue
            out.add(
                FrameInfo(
                    timestamp = ts,
                    pose = pose,
                    fx = intrinsics?.getOrNull(0) ?: (imgW * 0.8f),
                    fy = intrinsics?.getOrNull(1) ?: (imgH * 0.8f),
                    cx = intrinsics?.getOrNull(2) ?: (imgW * 0.5f),
                    cy = intrinsics?.getOrNull(3) ?: (imgH * 0.5f),
                    imgWidth = imgW,
                    imgHeight = imgH
                )
            )
        }
        return out
    }

    private fun selectFrames(
        frames: List<FrameInfo>,
        maxFrames: Int,
        minTranslationM: Float,
        minRotationDeg: Float
    ): List<FrameInfo> {
        if (frames.isEmpty()) return emptyList()
        val poses = frames.mapIndexed { i, f -> SpaceFramePose(i, f.timestamp, f.pose) }
        val picked = SpaceKeyframeSelector.select(poses, maxFrames, minTranslationM, minRotationDeg)
        return picked.mapNotNull { frames.getOrNull(it) }
    }

    private fun parseIntrinsics(file: File): FloatArray? {
        if (!file.isFile) return null
        return try {
            val parts = file.readText().trim().split(",")
            if (parts.size >= 4) FloatArray(parts.size) { i -> parts[i].trim().toFloatOrNull() ?: 0f } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun prepareDepth(
        datasetDir: File,
        frame: FrameInfo,
        config: SpaceConfig,
        median: Boolean
    ): PreparedDepth? {
        val depth = loadDepth(datasetDir, frame.timestamp) ?: return null
        val confidence = loadConfidence(datasetDir, frame.timestamp, depth.width, depth.height)
        if (confidence != null) {
            PhotogrammetryProcessor.maskLowConfidenceDepth(
                depth.values, confidence, config.confidenceThreshold
            )
        }
        val values = if (median) {
            DepthFilters.medianFilter3x3(depth.values, depth.width, depth.height)
        } else {
            depth.values
        }
        val intrinsics = DepthIntrinsics.fromImage(
            frame.fx, frame.fy, frame.cx, frame.cy,
            frame.imgWidth, frame.imgHeight, depth.width, depth.height
        ) ?: return null
        val minMm = (config.minDepthMeters * 1000f).toInt()
        val maxMm = (config.maxDepthMeters * 1000f).toInt()
        var valid = 0
        for (v in values) {
            val mm = v.toInt() and 0xFFFF
            if (mm in minMm..maxMm) valid++
        }
        val validFraction = if (values.isEmpty()) 0f else valid.toFloat() / values.size
        return PreparedDepth(
            frame = DepthFrame(
                depthMm = values,
                depthWidth = depth.width,
                depthHeight = depth.height,
                pose = frame.pose,
                fx = intrinsics.fx,
                fy = intrinsics.fy,
                cx = intrinsics.cx,
                cy = intrinsics.cy
            ),
            intrinsics = intrinsics,
            confidenceUsed = confidence != null,
            validFraction = validFraction
        )
    }

    private fun medianOf(values: List<Float>): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.toFloatArray()
        sorted.sort()
        return sorted[sorted.size / 2]
    }

    private fun angleBetweenDegrees(a: FloatArray, b: FloatArray): Float {
        val dot = (a[0] * b[0] + a[1] * b[1] + a[2] * b[2]).coerceIn(-1f, 1f)
        return Math.toDegrees(Math.acos(dot.toDouble())).toFloat()
    }

    private fun loadDepth(datasetDir: File, timestamp: Long): DepthData? {
        val depthFile = File(datasetDir, "depth_$timestamp.raw")
        if (!depthFile.isFile) return null
        return try {
            val bytes = depthFile.readBytes()
            if (bytes.isEmpty()) return null
            val values = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val pixelCount = values.remaining()
            if (pixelCount == 0) return null
            var w = 0
            var h = 0
            val dimsFile = File(datasetDir, "depthdims_$timestamp.txt")
            if (dimsFile.isFile) {
                val parts = dimsFile.readText().trim().split(",")
                if (parts.size >= 2) {
                    w = parts[0].trim().toIntOrNull() ?: 0
                    h = parts[1].trim().toIntOrNull() ?: 0
                }
            }
            if (w <= 0) {
                w = when (pixelCount) {
                    160 * 120 -> 160
                    240 * 180 -> 240
                    256 * 192 -> 256
                    320 * 240 -> 320
                    640 * 480 -> 640
                    else -> 0
                }
            }
            if (w <= 0) return null
            if (h <= 0) h = pixelCount / w
            if (w * h != pixelCount) return null
            val array = ShortArray(pixelCount)
            values.get(array)
            DepthData(array, w, h)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load depth for $timestamp: ${e.message}")
            null
        }
    }

    private fun loadConfidence(datasetDir: File, timestamp: Long, width: Int, height: Int): ByteArray? {
        val file = File(datasetDir, "confidence_$timestamp.raw")
        if (!file.isFile) return null
        return try {
            val dimsFile = File(datasetDir, "confdims_$timestamp.txt")
            if (dimsFile.isFile) {
                val parts = dimsFile.readText().trim().split(",")
                if (parts.size >= 2) {
                    val cw = parts[0].trim().toIntOrNull() ?: return null
                    val ch = parts[1].trim().toIntOrNull() ?: return null
                    if (cw != width || ch != height) return null
                }
            }
            val bytes = file.readBytes()
            if (bytes.size == width * height) bytes else null
        } catch (_: Exception) {
            null
        }
    }

    private fun estimateGain(datasetDir: File, frame: FrameInfo, depth: DepthData?): ViewGain {
        val opts = BitmapFactory.Options().apply {
            inSampleSize = 4
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bitmap = try {
            BitmapFactory.decodeFile(File(datasetDir, "rgb_${frame.timestamp}.jpg").absolutePath, opts)
        } catch (_: Throwable) {
            null
        } ?: return ViewGain.NEUTRAL
        return try {
            val w = bitmap.width
            val h = bitmap.height
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            SpaceExposure.estimateGain(
                pixels = pixels,
                width = w,
                height = h,
                depthMm = depth?.values,
                depthWidth = depth?.width ?: 0,
                depthHeight = depth?.height ?: 0,
                sampleStep = 2,
                targetLuma = 0.46f
            )
        } catch (_: Throwable) {
            ViewGain.NEUTRAL
        } finally {
            bitmap.recycle()
        }
    }

    private fun decodeFullBitmap(file: File): BitmapData? {
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bitmap = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        return try {
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0) return null
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            BitmapData(pixels, w, h)
        } finally {
            bitmap.recycle()
        }
    }

    private fun encodeAtlasJpeg(result: TextureAtlasResult): ByteArray? {
        var bitmap: Bitmap? = null
        return try {
            bitmap = Bitmap.createBitmap(result.pixels, result.width, result.height, Bitmap.Config.ARGB_8888)
            val out = ByteArrayOutputStream(1 shl 20)
            val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
            if (ok && out.size() > 0) out.toByteArray() else null
        } catch (e: Exception) {
            Log.w(TAG, "Atlas JPEG encode failed: ${e.message}")
            null
        } catch (oom: OutOfMemoryError) {
            System.gc()
            null
        } finally {
            bitmap?.recycle()
        }
    }
}
