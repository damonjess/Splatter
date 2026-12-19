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
import com.example.splatter.processor.mesh.GlbWriter
import com.example.splatter.processor.mesh.MeshColorBaker
import com.example.splatter.processor.mesh.MeshIo
import com.example.splatter.processor.mesh.PhotoView
import com.example.splatter.processor.mesh.TriangleMesh
import com.example.splatter.processor.room.CapturedPlane
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * On-device Space reconstruction pipeline.
 *
 *  1. Pick spatial keyframes from the saved ARCore frames.
 *  2. Filter raw depth by confidence + median and fuse frames with
 *     [SpaceVoxelFuser] (sparse confidence-weighted TSDF) in one ARCore world
 *     frame so overlapping views reinforce one shared surface.
 *  3. Clean, fill small planar holes, smooth and normalise the mesh.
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
        fun withPose(alignedPose: FloatArray): FrameInfo =
            FrameInfo(timestamp, alignedPose, fx, fy, cx, cy, imgWidth, imgHeight)
    }

    private class DepthData(val values: ShortArray, val width: Int, val height: Int)
    private class BitmapData(val pixels: IntArray, val width: Int, val height: Int)

    private class PreparedDepth(
        val frame: DepthFrame,
        val confidenceUsed: Boolean,
        val validFraction: Float,
        val confidenceWeights: FloatArray?,
        val lowConfidenceMaskedPixels: Int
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
        val report = SpaceDiagnosticsReport()
        report.scanTypeId = scanType.id
        report.durationMs = durationMs
        try {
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
        report.frames = frames.size
        if (frames.isEmpty()) {
            report.failureReason = "no_usable_frames"
            SpaceDiagnostics.save(datasetDir, report.build())
            Log.w(TAG, "No usable pose+rgb frames found in ${datasetDir.absolutePath}")
            return@withContext null
        }

        // ---- capture/tracking summary + pose continuity ----
        val allPoses = frames.mapIndexed { i, f -> SpaceFramePose(i, f.timestamp, f.pose) }
        val allDepthFramesRaw = frames.filter { it.hasDepth(datasetDir) }
        report.framesWithDepth = allDepthFramesRaw.size
        report.framesMissingDepth = frames.size - allDepthFramesRaw.size
        report.framesMissingConfidence = allDepthFramesRaw.count {
            !File(datasetDir, "confidence_${it.timestamp}.raw").isFile
        }
        report.confidenceDimsFiles = allDepthFramesRaw.count {
            File(datasetDir, "confdims_${it.timestamp}.txt").isFile
        }

        // Pose continuity runs before keyframe selection, overlap checks and
        // TSDF fusion so shifted coordinate frames are aligned or excluded.
        val poseProbe = createPoseDepthProbe(frames, datasetDir, config)
        val continuity = SpacePoseContinuity.analyze(allPoses, poseProbe)
        val isolatedDetails = continuity.isolatedEvents.map { event ->
            "${event.timestampMs}:idx=${event.boundaryIndex}:" +
                "step=${fmt(event.translationM, 2)}m/rot=${fmt(event.rotationDeg, 1)}deg:" +
                event.reason
        }
        report.motionOutliers = continuity.isolatedEvents.size
        report.motionOutlierDetails = isolatedDetails.joinToString("; ")
        val hasDepth = BooleanArray(frames.size) { frames[it].hasDepth(datasetDir) }
        val depthProvider = SpaceSegmentResolver.DepthProvider { idx, pose ->
            val target = frames.getOrNull(idx) ?: return@DepthProvider null
            prepareDepth(datasetDir, target.withPose(pose), config, median = false)?.frame
        }
        val resolution = SpaceSegmentResolver.resolve(
            frames = allPoses,
            continuity = continuity,
            hasDepth = hasDepth,
            depthProvider = depthProvider,
            minDepthM = config.minDepthMeters,
            maxDepthM = config.maxDepthMeters
        )
        val usableFrames = ArrayList<FrameInfo>(frames.size)
        val realignedTimestamps = HashSet<Long>()
        var poseFramesRealigned = 0
        var poseFramesExcluded = 0
        for ((idx, frame) in frames.withIndex()) {
            val alignedPose = resolution.alignedPoseByFrame.getOrNull(idx)
            if (alignedPose == null) {
                poseFramesExcluded++
                continue
            }
            if (resolution.realignedFlags.getOrElse(idx) { false }) {
                usableFrames.add(frame.withPose(alignedPose))
                realignedTimestamps.add(frame.timestamp)
                poseFramesRealigned++
            } else {
                usableFrames.add(frame)
            }
        }
        val discontinuityDetails = continuity.discontinuities.map { event ->
            val action = formatAction(resolution.actions[event.boundaryIndex])
            "${event.timestampMs}:idx=${event.boundaryIndex}:" +
                "step=${fmt(event.translationM, 3)}m/rot=${fmt(event.rotationDeg, 1)}deg/" +
                "dt=${event.dtMs}ms/speed=${fmt(event.speedMps, 2)}mps:" +
                "${event.reason}:$action"
        }
        val alignedShifts = continuity.discontinuities.count { event ->
            resolution.actions[event.boundaryIndex] is SpaceSegmentResolver.Action.Aligned
        }
        val excludedShifts = continuity.discontinuities.count { event ->
            resolution.actions[event.boundaryIndex] is SpaceSegmentResolver.Action.Excluded
        }
        report.poseSegments = continuity.segments.size
        report.poseDiscontinuities = continuity.discontinuities.size
        report.poseDiscontinuitiesAligned = alignedShifts
        report.poseDiscontinuitiesExcluded = excludedShifts
        report.poseFramesRealigned = poseFramesRealigned
        report.poseFramesExcluded = poseFramesExcluded
        report.poseDiscontinuityDetails = discontinuityDetails.joinToString("; ")

        val depthFrames = usableFrames.filter { it.hasDepth(datasetDir) }

        // Map each included frame to the previous included depth frame so
        // depth consistency is checked in the aligned main coordinate frame.
        val previousDepthFrame = HashMap<Long, FrameInfo>()
        var rawPrevDepth: FrameInfo? = null
        for (f in depthFrames) {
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
        report.pathLengthM = pathLength
        report.maxFrameStepM = maxFrameStep
        report.maxFrameRotationDeg = maxFrameRotation
        report.maxFrameGapMs = maxFrameGapMs
        var maxDepthGapMs = 0L
        for (i in 1 until depthFrames.size) {
            val gap = depthFrames[i].timestamp - depthFrames[i - 1].timestamp
            if (gap > maxDepthGapMs) maxDepthGapMs = gap
        }
        report.maxDepthGapMs = maxDepthGapMs
        if (depthFrames.isEmpty()) {
            report.failureReason = "no_depth_frames"
            SpaceDiagnostics.save(datasetDir, report.build())
            Log.w(TAG, "No depth frames found in ${datasetDir.absolutePath}")
            return@withContext null
        }
        report.depthIntrinsics = depthFrames.firstNotNullOfOrNull { frame ->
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
        report.geometryFramesSelected = geometryFrames.size
        report.geometryFramesRealigned = geometryFrames.count { it.timestamp in realignedTimestamps }
        report.colorViewsSelected = colorFrames.size
        if (geometryFrames.isEmpty()) {
            report.failureReason = "no_geometry_keyframes"
            SpaceDiagnostics.save(datasetDir, report.build())
            Log.w(TAG, "No geometry keyframes selected")
            return@withContext null
        }
        Log.i(
            TAG,
            "Space ${scanType.id}: ${frames.size} frames, " +
                "${continuity.discontinuities.size} pose discontinuities (${alignedShifts} aligned), " +
                "${continuity.isolatedOutliers.size} isolated outliers, ${depthFrames.size} depth frames, " +
                "${geometryFrames.size} geometry keyframes, ${colorFrames.size} colour views"
        )

        // ---- depth fusion ----
        val fuser = SpaceVoxelFuser(
            voxelSize = config.voxelSizeMeters,
            maxTriangles = config.maxTriangles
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
        var depthPointsInput = 0
        var depthPointsAccepted = 0
        var depthPointsRejectedRange = 0
        var depthPointsRejectedZeroWeight = 0
        var lowConfidenceMaskedPixels = 0
        var minValidDepthFraction = 1f
        for ((index, frame) in geometryFrames.withIndex()) {
            ensureActive()
            if (fuser.isFull) {
                Log.i(TAG, "Voxel budget reached after ${index + 1}/${geometryFrames.size} frames")
                break
            }
            val prepared = prepareDepth(datasetDir, frame, config, median = true)
            if (prepared == null) {
                // prepareDepth returns null only for a read failure or invalid
                // image/depth dimensions or intrinsics. Keep those separate in
                // the report; re-reading only happens on this rare error path.
                if (loadDepth(datasetDir, frame.timestamp) == null) fusionLoadFailures++
                else fusionSkippedIntrinsics++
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
                DepthFilters.suggestStrideForVoxel(medianDepthM, currentDepth.fx, config.voxelSizeMeters)
            } else 1
            strideCounts[stride.coerceIn(0, 8)]++
            val fused = fuser.fuseFrame(
                frame = currentDepth,
                minDepthM = config.minDepthMeters,
                maxDepthM = config.maxDepthMeters,
                stride = stride,
                confidence = prepared.confidenceWeights
            )
            fusedFrames++
            depthPointsInput += fused.pointsInput
            depthPointsAccepted += fused.pointsAccepted
            depthPointsRejectedRange += fused.pointsRejectedRange
            depthPointsRejectedZeroWeight += fused.pointsRejectedZeroWeight
            lowConfidenceMaskedPixels += prepared.lowConfidenceMaskedPixels
            val percent = 8 + ((index + 1).toFloat() / geometryFrames.size * 46).toInt()
            onProgress(
                FrameProcessor.ProcessingProgress(
                    currentStep = "Fusing depth frame ${index + 1}/${geometryFrames.size}...",
                    progressPercent = percent.coerceAtMost(54),
                    pointCount = fuser.voxelCount
                )
            )
        }

        report.geometryFramesFused = fusedFrames
        report.geometrySkippedOverlap = fusionSkippedOverlap
        report.geometrySkippedIntrinsics = fusionSkippedIntrinsics
        report.geometryLoadFailed = fusionLoadFailures
        report.confidenceFramesUsed = confidenceUsedFrames
        report.confidenceFramesMissing = confidenceMissingFrames
        report.overlapChecks = overlapChecks
        report.overlapMedians.addAll(overlapMedians)
        report.overlapInliers.addAll(overlapInliers)
        for (i in report.strideCounts.indices) report.strideCounts[i] = strideCounts[i]
        report.minValidDepthFraction = minValidDepthFraction
        report.depthPointsInput = depthPointsInput
        report.depthPointsAccepted = depthPointsAccepted
        report.depthPointsRejectedRange = depthPointsRejectedRange
        report.depthPointsRejectedZeroWeight = depthPointsRejectedZeroWeight
        report.depthPointsRejectedLowConfidence = lowConfidenceMaskedPixels
        report.voxelSizeM = config.voxelSizeMeters

        val buildResult = fuser.buildMesh()
        val buildStats = buildResult.stats
        report.voxelsAllocated = buildStats.voxelsUsed
        report.voxelsMultiView = buildStats.voxelsMultiView
        report.surfaceCells = buildStats.surfaceCells
        report.trianglesGenerated = buildStats.trianglesGenerated
        report.trianglesRejectedDegenerate = buildStats.trianglesRejectedDegenerate

        var mesh = buildResult.mesh
        report.rawTriangleCount = mesh.triangleCount
        report.rawVertexCount = mesh.vertexCount
        if (mesh.triangleCount == 0) {
            report.failureReason = "empty_fused_mesh"
            SpaceDiagnostics.save(datasetDir, report.build())
            Log.w(TAG, "Space mesh came out empty")
            return@withContext null
        }
        val rawMeshStats = SpaceMeshStats.summarize(mesh)
        report.rawMeshStats = rawMeshStats

        onProgress(FrameProcessor.ProcessingProgress("Cleaning and smoothing mesh...", 57, mesh.vertexCount))
        val cleanResult = SpaceMeshCleaner.cleanWithStats(
            mesh,
            SpaceMeshCleaner.CleanOptions(
                minComponentTriangles = config.minComponentTriangles,
                maxEdgeLengthMeters = config.voxelSizeMeters * 2.5f,
                minEdgeAltitudeMeters = config.voxelSizeMeters * 0.04f
            )
        )
        mesh = cleanResult.mesh
        report.cleanupStats = cleanResult.stats
        if (mesh.triangleCount == 0) {
            report.failureReason = "empty_cleaned_mesh"
            SpaceDiagnostics.save(datasetDir, report.build())
            return@withContext null
        }
        onProgress(FrameProcessor.ProcessingProgress("Repairing small holes...", 59, mesh.vertexCount))
        val holeResult = SpaceMeshCleaner.fillSmallHoles(mesh)
        mesh = holeResult.mesh
        report.holesDetected = holeResult.holesDetected
        report.holesFilled = holeResult.holesFilled
        report.holeFillTriangles = holeResult.trianglesAdded
        mesh.laplacianSmooth(iterations = config.smoothingIterations.coerceAtLeast(0), alpha = config.smoothingAlpha)
        mesh.computeNormals()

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
        // Remove only whole components lying almost entirely outside the
        // measured room bounds. Objects inside the room are never clipped.
        if (layout != null) {
            val prune = SpaceMeshCleaner.pruneOutsideRoom(
                mesh = mesh,
                layout = layout,
                marginHorizontalMeters = if (config.isOutdoor) 0.8f else 0.4f,
                marginVerticalMeters = if (config.isOutdoor) 0.5f else 0.35f,
                outdoor = config.isOutdoor
            )
            report.strayComponentsRemoved = prune.componentsRemoved
            report.strayTrianglesRemoved = prune.trianglesRemoved
            if (prune.trianglesRemoved > 0) {
                mesh = prune.mesh
                if (mesh.triangleCount == 0) {
                    report.failureReason = "empty_pruned_mesh"
                    SpaceDiagnostics.save(datasetDir, report.build())
                    return@withContext null
                }
            }
        }
        mesh.computeNormals()
        val meshStats = SpaceMeshStats.summarize(mesh)
        report.meshStats = meshStats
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
            report.recordGain(gain.r, gain.g, gain.b)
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

        if (colorViews.isNotEmpty()) {
            report.atlasStatus = "prepare_returned_null"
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
                    report.atlasPrepared = true
                    report.atlasStatus = "incomplete"
                    val needed = builder.viewsNeeded()
                    report.atlasNeededViews = needed.size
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
                    report.atlasMetrics = result
                    report.atlasAssignedViews = result.assignedViewCount
                    if (result.valid) {
                        val encoded = encodeAtlasJpeg(result)
                        if (encoded != null) {
                            jpegBytes = encoded
                            atlasResult = result
                            meshBaked = true
                            report.atlasStatus = "atlas"
                            report.textureMode = "atlas"
                            File(datasetDir, TEXTURE_FILENAME).writeBytes(encoded)
                            SpaceUvStore.save(datasetDir, result.cornerUvs)
                        } else {
                            report.atlasStatus = "jpeg_encode_failed"
                            Log.w(TAG, "Atlas JPEG encode failed; using vertex colours")
                        }
                    } else {
                        report.atlasStatus = "coverage_too_low"
                        Log.w(TAG, "Atlas painted too few triangles (${result.paintedTriangles}/${result.totalTriangles}); using vertex colours")
                    }
                }
            } catch (e: Exception) {
                report.atlasStatus = "exception"
                report.atlasError = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "Texture atlas failed (${e.message}); using vertex colours")
                atlasResult = null
                jpegBytes = null
            } catch (oom: OutOfMemoryError) {
                report.atlasStatus = "out_of_memory"
                Log.w(TAG, "Texture atlas ran out of memory; using vertex colours")
                System.gc()
                atlasResult = null
                jpegBytes = null
            }
        } else {
            report.atlasStatus = "no_color_views"
        }

        if (!meshBaked && colorViews.isNotEmpty()) {
            report.textureMode = "vertex_colors"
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
            report.textureMode = "neutral_clay"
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
        report.texturedObj = texturedObj
        report.texturedGlb = texturedGlb
        report.failureReason = "ok"
        SpaceDiagnostics.save(datasetDir, report.build())
        Log.i(
            TAG,
            "Space diagnostics: ${meshStats.triangles} tris, ${meshStats.uniquePositions} unique verts, " +
                "${report.atlasMetrics?.chartCount ?: 0} charts, " +
                "${report.overlapMedians.size} overlap checks"
        )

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
            createdMs = System.currentTimeMillis(),
            segmentationVersion = SpaceLayout.SEGMENTATION_VERSION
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
        } catch (e: CancellationException) {
            if (datasetDir.isDirectory) {
                report.failureReason = "cancelled"
                report.errorDetail = e.message ?: "cancelled"
                SpaceDiagnostics.save(datasetDir, report.build())
            }
            throw e
        } catch (e: Exception) {
            if (datasetDir.isDirectory) {
                report.failureReason = "exception"
                report.errorDetail = e.message ?: e.javaClass.simpleName
                SpaceDiagnostics.save(datasetDir, report.build())
            }
            throw e
        }
    }

    private fun fmt(value: Float, decimals: Int): String =
        String.format(Locale.US, "%.${decimals}f", value)

    private fun fmtOrNone(value: Float, decimals: Int): String =
        if (value.isFinite()) fmt(value, decimals) else "none"

    private fun formatAction(action: SpaceSegmentResolver.Action?): String = when (action) {
        is SpaceSegmentResolver.Action.Aligned ->
            "action=aligned(frames=${action.framesPassed}/${action.framesChecked}," +
                "median=${fmtOrNone(action.medianResidualM * 100f, 2)}cm," +
                "inliers=${fmt(action.inlierFraction * 100f, 1)}%," +
                "corr=${fmt(action.correctionTranslationM * 100f, 1)}cm/" +
                "${fmt(action.correctionRotationDeg, 1)}deg)"
        is SpaceSegmentResolver.Action.Excluded -> {
            val alignment = action.alignment
            if (alignment == null) {
                "action=excluded(reason=${action.reason})"
            } else {
                "action=excluded(reason=${action.reason}," +
                    "frames=${alignment.framesPassed}/${alignment.framesChecked}," +
                    "median=${fmtOrNone(alignment.medianResidualM * 100f, 2)}cm," +
                    "inliers=${fmt(alignment.inlierFraction * 100f, 1)}%," +
                    "corr=${fmt(alignment.correctionTranslationM * 100f, 1)}cm/" +
                    "${fmt(alignment.correctionRotationDeg, 1)}deg)"
            }
        }
        null -> "action=unknown"
    }

    /**
     * Checks raw pose/depth agreement around a candidate shift. A consistent
     * overlap means the motion is genuine fast camera movement. Inconsistent
     * overlap strongly supports a coordinate-frame jump. Missing depth is
     * reported as UNKNOWN so only strong pose evidence splits there.
     */
    private fun createPoseDepthProbe(
        frames: List<FrameInfo>,
        datasetDir: File,
        config: SpaceConfig
    ): SpacePoseContinuity.DepthProbe = SpacePoseContinuity.DepthProbe { boundaryIndex ->
        if (boundaryIndex <= 0 || boundaryIndex >= frames.size) {
            return@DepthProbe SpacePoseContinuity.DepthProbeResult.UNKNOWN
        }
        val boundaryTs = frames[boundaryIndex].timestamp
        var before: FrameInfo? = null
        var i = boundaryIndex - 1
        var steps = 0
        while (i >= 0 && steps < 60 && boundaryTs - frames[i].timestamp <= 5_000L) {
            if (frames[i].hasDepth(datasetDir)) {
                before = frames[i]
                break
            }
            i--
            steps++
        }
        var after: FrameInfo? = null
        i = boundaryIndex
        steps = 0
        while (i < frames.size && steps < 60 && frames[i].timestamp - boundaryTs <= 5_000L) {
            if (frames[i].hasDepth(datasetDir)) {
                after = frames[i]
                break
            }
            i++
            steps++
        }
        if (before == null || after == null) {
            return@DepthProbe SpacePoseContinuity.DepthProbeResult.UNKNOWN
        }
        val preparedBefore = prepareDepth(datasetDir, before, config, median = false)?.frame
            ?: return@DepthProbe SpacePoseContinuity.DepthProbeResult.UNKNOWN
        val preparedAfter = prepareDepth(datasetDir, after, config, median = false)?.frame
            ?: return@DepthProbe SpacePoseContinuity.DepthProbeResult.UNKNOWN
        val overlap = SpaceDepthOverlap.evaluate(
            preparedBefore,
            preparedAfter,
            config.minDepthMeters,
            config.maxDepthMeters,
            sampleStep = 4
        ) ?: return@DepthProbe SpacePoseContinuity.DepthProbeResult.UNKNOWN
        if (overlap.samples < 60) {
            return@DepthProbe SpacePoseContinuity.DepthProbeResult.UNKNOWN
        }
        if (overlap.medianAbsErrorM <= 0.08f && overlap.inlierFraction >= 0.35f) {
            return@DepthProbe SpacePoseContinuity.DepthProbeResult.CONSISTENT
        }
        if (overlap.medianAbsErrorM >= 0.12f && overlap.inlierFraction <= 0.35f) {
            return@DepthProbe SpacePoseContinuity.DepthProbeResult.INCONSISTENT
        }
        SpacePoseContinuity.DepthProbeResult.UNKNOWN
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
        val confidence = loadConfidenceFile(datasetDir, frame.timestamp, depth.width, depth.height)
        var maskedPixels = 0
        if (confidence != null) {
            val threshold = config.confidenceThreshold
            for (i in depth.values.indices) {
                val c = confidence[i].toInt() and 0xFF
                if (depth.values[i].toInt() != 0 && c < threshold) maskedPixels++
            }
            PhotogrammetryProcessor.maskLowConfidenceDepth(
                depth.values, confidence, threshold
            )
        }
        val maskedValues = depth.values
        val values = if (median) {
            DepthFilters.medianFilter3x3(maskedValues, depth.width, depth.height)
        } else {
            maskedValues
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
        // Confidence weights: high-confidence pixels weigh more; pixels that
        // were masked by confidence are rejected; pixels recovered by the
        // median filter from neighbours get a moderate weight.
        val weights: FloatArray? = if (confidence != null) {
            val weightsOut = FloatArray(values.size)
            for (i in values.indices) {
                if (values[i].toInt() == 0) continue
                weightsOut[i] = if (maskedValues[i].toInt() != 0) {
                    ((confidence[i].toInt() and 0xFF) / 255f).coerceAtLeast(0.08f)
                } else {
                    0.35f
                }
            }
            weightsOut
        } else {
            null
        }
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
            confidenceUsed = confidence != null,
            validFraction = validFraction,
            confidenceWeights = weights,
            lowConfidenceMaskedPixels = maskedPixels
        )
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
