package com.example.splatter.processor.space

import com.example.splatter.processor.DepthIntrinsics
import com.example.splatter.processor.mesh.TriangleMesh
import java.io.File
import kotlin.math.sqrt

/**
 * Writes a small plain-text report per Space reconstruction. The report
 * separates capture, tracking, fusion, meshing and texture numbers so a bad
 * result can be narrowed to the stage that produced it without reproducing
 * the scan. Pure Kotlin.
 */
class SpaceDiagnosticsBuilder {
    private val out = StringBuilder(4096)

    fun section(name: String) {
        if (out.isNotEmpty()) out.append('\n')
        out.append('[').append(name).append("]\n")
    }

    fun line(key: String, value: Any?) {
        out.append(key).append('=').append(value ?: "").append('\n')
    }

    fun build(): String = out.toString()
}

object SpaceDiagnostics {
    const val FILENAME = "space_diagnostics.txt"

    fun save(datasetDir: File, text: String) {
        try {
            File(datasetDir, FILENAME).writeText(text)
        } catch (_: Exception) {
        }
    }
}

/**
 * Collects stage counters while a reconstruction runs and formats the report.
 * [build] works on every exit path, so a failed run still shows whether
 * capture, tracking, fusion, meshing or texturing stopped it.
 */
class SpaceDiagnosticsReport {
    var failureReason: String = "in_progress"
    var errorDetail: String = ""

    // capture
    var scanTypeId: String = ""
    var durationMs: Long = 0L
    var frames: Int = 0
    var framesWithDepth: Int = 0
    var framesMissingDepth: Int = 0
    var framesMissingConfidence: Int = 0
    var confidenceDimsFiles: Int = 0
    var maxFrameGapMs: Long = 0L
    var maxDepthGapMs: Long = 0L
    var geometryFramesSelected: Int = 0
    var geometryFramesRealigned: Int = 0
    var geometryFramesFused: Int = 0
    var geometrySkippedOverlap: Int = 0
    var geometrySkippedIntrinsics: Int = 0
    var geometryLoadFailed: Int = 0
    var colorViewsSelected: Int = 0
    var confidenceFramesUsed: Int = 0
    var confidenceFramesMissing: Int = 0
    var depthIntrinsics: DepthIntrinsics? = null

    // tracking
    var pathLengthM: Float = 0f
    var maxFrameStepM: Float = 0f
    var maxFrameRotationDeg: Float = 0f
    var motionOutliers: Int = 0
    var motionOutlierDetails: String = ""
    var poseSegments: Int = 1
    var poseDiscontinuities: Int = 0
    var poseDiscontinuitiesAligned: Int = 0
    var poseDiscontinuitiesExcluded: Int = 0
    var poseFramesRealigned: Int = 0
    var poseFramesExcluded: Int = 0
    var poseDiscontinuityDetails: String = ""
    var overlapChecks: Int = 0
    val overlapMedians = ArrayList<Float>()
    val overlapInliers = ArrayList<Float>()

    // fusion (confidence-weighted voxel signed-distance fusion)
    var minValidDepthFraction: Float = 1f
    val strideCounts = IntArray(9)
    var depthPointsInput: Int = 0
    var depthPointsAccepted: Int = 0
    var depthPointsRejectedRange: Int = 0
    var depthPointsRejectedZeroWeight: Int = 0
    var depthPointsRejectedLowConfidence: Int = 0
    var voxelSizeM: Float = 0f
    var voxelsAllocated: Int = 0
    var voxelsMultiView: Int = 0
    var surfaceCells: Int = 0
    var trianglesGenerated: Int = 0
    var trianglesRejectedDegenerate: Int = 0
    var rawTriangleCount: Int = 0
    var rawVertexCount: Int = 0

    // geometry cleanup
    var rawMeshStats: SpaceMeshStats.Summary? = null
    var cleanupStats: SpaceMeshCleaner.CleanStats? = null
    var holesDetected: Int = 0
    var holesFilled: Int = 0
    var holeFillTriangles: Int = 0
    var strayComponentsRemoved: Int = 0
    var strayTrianglesRemoved: Int = 0

    // mesh + texture
    var meshStats: SpaceMeshStats.Summary? = null
    var textureMode: String = "not_started"
    var atlasStatus: String = "not_started"
    var atlasError: String = ""
    var atlasPrepared: Boolean = false
    var atlasNeededViews: Int = 0
    var atlasAssignedViews: Int = 0
    var atlasMetrics: TextureAtlasResult? = null
    private var gainCount = 0
    private var gainRMin = 1f
    private var gainRMax = 1f
    private var gainGMin = 1f
    private var gainGMax = 1f
    private var gainBMin = 1f
    private var gainBMax = 1f
    var texturedObj: Boolean = false
    var texturedGlb: Boolean = false

    fun recordGain(r: Float, g: Float, b: Float) {
        if (gainCount == 0) {
            gainRMin = r; gainRMax = r
            gainGMin = g; gainGMax = g
            gainBMin = b; gainBMax = b
        } else {
            if (r < gainRMin) gainRMin = r
            if (r > gainRMax) gainRMax = r
            if (g < gainGMin) gainGMin = g
            if (g > gainGMax) gainGMax = g
            if (b < gainBMin) gainBMin = b
            if (b > gainBMax) gainBMax = b
        }
        gainCount++
    }

    fun build(): String {
        val diag = SpaceDiagnosticsBuilder()
        diag.section("result")
        diag.line("status", if (failureReason == "ok") "ok" else "failed")
        diag.line("reason", failureReason)
        if (errorDetail.isNotEmpty()) diag.line("error", errorDetail)

        diag.section("capture")
        diag.line("scan_type", scanTypeId)
        diag.line("duration_ms", durationMs)
        diag.line("frames", frames)
        diag.line("frames_with_depth", framesWithDepth)
        diag.line("frames_missing_depth", framesMissingDepth)
        diag.line("frames_missing_confidence", framesMissingConfidence)
        diag.line("confidence_dims_files", confidenceDimsFiles)
        diag.line("max_frame_gap_ms", maxFrameGapMs)
        diag.line("max_depth_gap_ms", maxDepthGapMs)
        diag.line("geometry_frames_selected", geometryFramesSelected)
        diag.line("geometry_frames_realigned", geometryFramesRealigned)
        diag.line("geometry_frames_fused", geometryFramesFused)
        diag.line("geometry_frames_skipped_overlap", geometrySkippedOverlap)
        diag.line("geometry_frames_skipped_intrinsics", geometrySkippedIntrinsics)
        diag.line("geometry_frames_load_failed", geometryLoadFailed)
        diag.line("color_views_selected", colorViewsSelected)
        diag.line("confidence_frames_used", confidenceFramesUsed)
        diag.line("confidence_frames_missing", confidenceFramesMissing)
        depthIntrinsics?.let { intr ->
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
        diag.line("path_length_m", pathLengthM)
        diag.line("max_frame_step_m", maxFrameStepM)
        diag.line("max_frame_rotation_deg", maxFrameRotationDeg)
        diag.line("motion_outliers", motionOutliers)
        if (motionOutlierDetails.isNotEmpty()) {
            diag.line("motion_outlier_details", motionOutlierDetails)
        }
        diag.line("pose_segments", poseSegments)
        diag.line("pose_discontinuities", poseDiscontinuities)
        diag.line("pose_discontinuities_aligned", poseDiscontinuitiesAligned)
        diag.line("pose_discontinuities_excluded", poseDiscontinuitiesExcluded)
        diag.line("pose_frames_realigned", poseFramesRealigned)
        diag.line("pose_frames_excluded", poseFramesExcluded)
        if (poseDiscontinuityDetails.isNotEmpty()) {
            diag.line("pose_discontinuity_details", poseDiscontinuityDetails)
        }
        diag.line("depth_overlap_checks", overlapChecks)
        diag.line("depth_overlap_median_cm", medianOf(overlapMedians) * 100f)
        diag.line("depth_overlap_max_cm", (overlapMedians.maxOrNull() ?: 0f) * 100f)
        diag.line("depth_overlap_min_inliers_pct", (overlapInliers.minOrNull() ?: 0f) * 100f)

        diag.section("fusion")
        diag.line("min_valid_depth_fraction", minValidDepthFraction)
        diag.line(
            "stride_counts",
            strideCounts.withIndex().filter { it.value > 0 }
                .joinToString(",") { "${it.index}:${it.value}" }
        )
        diag.line("depth_points_input", depthPointsInput)
        diag.line("depth_points_accepted", depthPointsAccepted)
        diag.line("depth_points_rejected_range", depthPointsRejectedRange)
        diag.line("low_confidence_pixels_masked", depthPointsRejectedLowConfidence)
        diag.line("depth_points_rejected_zero_weight", depthPointsRejectedZeroWeight)
        diag.line("mesher", "sparse_tsdf_marching_tetrahedra")
        diag.line("voxel_size_m", voxelSizeM)
        diag.line("voxels_allocated", voxelsAllocated)
        diag.line("voxels_multi_view", voxelsMultiView)
        diag.line("surface_cells", surfaceCells)
        diag.line("triangles_generated", trianglesGenerated)
        diag.line("triangles_rejected_degenerate", trianglesRejectedDegenerate)
        diag.line("raw_triangles", rawTriangleCount)
        diag.line("raw_vertices", rawVertexCount)

        diag.section("cleanup")
        val raw = rawMeshStats
        if (raw != null) {
            diag.line("boundary_edges_before", raw.boundaryEdges)
            diag.line("connected_components_before", raw.connectedComponents)
            diag.line("non_manifold_edges_before", raw.nonManifoldEdges)
            diag.line("surface_area_before_m2", raw.surfaceAreaM2)
        }
        val clean = cleanupStats
        if (clean != null) {
            diag.line("degenerate_triangles_removed", clean.degenerateRemoved)
            diag.line("duplicate_triangles_removed", clean.duplicateRemoved)
            diag.line("non_manifold_triangles_removed", clean.nonManifoldRemoved)
            diag.line("spike_triangles_removed", clean.spikeRemoved)
            diag.line("removed_fragments", clean.fragmentsRemoved)
            diag.line("removed_fragment_triangles", clean.fragmentTrianglesRemoved)
        }
        diag.line("holes_detected", holesDetected)
        diag.line("holes_filled", holesFilled)
        diag.line("hole_fill_triangles", holeFillTriangles)
        diag.line("stray_components_removed", strayComponentsRemoved)
        diag.line("stray_triangles_removed", strayTrianglesRemoved)

        diag.section("mesh")
        val mesh = meshStats
        if (mesh != null) {
            diag.line("triangles", mesh.triangles)
            diag.line("vertices", mesh.vertices)
            diag.line("unique_positions", mesh.uniquePositions)
            diag.line("boundary_edges", mesh.boundaryEdges)
            diag.line("manifold_edges", mesh.manifoldEdges)
            diag.line("non_manifold_edges", mesh.nonManifoldEdges)
            diag.line("connected_components", mesh.connectedComponents)
            diag.line("surface_area_m2", mesh.surfaceAreaM2)
            diag.line("bbox_min", "${mesh.bboxMinX},${mesh.bboxMinY},${mesh.bboxMinZ}")
            diag.line("bbox_max", "${mesh.bboxMaxX},${mesh.bboxMaxY},${mesh.bboxMaxZ}")
        } else {
            diag.line("available", false)
        }

        diag.section("texture")
        diag.line("mode", textureMode)
        diag.line("atlas_status", atlasStatus)
        if (atlasError.isNotEmpty()) diag.line("atlas_error", atlasError)
        diag.line("atlas_prepared", atlasPrepared)
        diag.line("views_needed", atlasNeededViews)
        diag.line("views_assigned", atlasAssignedViews)
        if (gainCount > 0) {
            diag.line("gain_r_min", gainRMin)
            diag.line("gain_r_max", gainRMax)
            diag.line("gain_g_min", gainGMin)
            diag.line("gain_g_max", gainGMax)
            diag.line("gain_b_min", gainBMin)
            diag.line("gain_b_max", gainBMax)
        } else {
            diag.line("gain_r_min", 1f)
            diag.line("gain_r_max", 1f)
            diag.line("gain_g_min", 1f)
            diag.line("gain_g_max", 1f)
            diag.line("gain_b_min", 1f)
            diag.line("gain_b_max", 1f)
        }
        val atlas = atlasMetrics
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
            if (mesh != null && mesh.surfaceAreaM2 > 0f) {
                diag.line(
                    "density_px_per_m",
                    sqrt(atlas.chartTriangleTexels / mesh.surfaceAreaM2)
                )
            }
        }
        diag.line("textured_obj", texturedObj)
        diag.line("textured_glb", texturedGlb)
        return diag.build()
    }

    private fun medianOf(values: List<Float>): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.toFloatArray()
        sorted.sort()
        return sorted[sorted.size / 2]
    }
}

/**
 * Loads a saved confidence mask and validates optional saved dimensions.
 * Scans saved before confdims files existed still load when byte count
 * matches the depth image.
 */
internal fun loadConfidenceFile(datasetDir: File, timestamp: Long, width: Int, height: Int): ByteArray? {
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

/** Topology and shape summary for the final exported mesh. */
object SpaceMeshStats {
    data class Summary(
        val triangles: Int,
        val vertices: Int,
        val uniquePositions: Int,
        val boundaryEdges: Int,
        val manifoldEdges: Int,
        val nonManifoldEdges: Int,
        val connectedComponents: Int,
        val surfaceAreaM2: Float,
        val bboxMinX: Float,
        val bboxMinY: Float,
        val bboxMinZ: Float,
        val bboxMaxX: Float,
        val bboxMaxY: Float,
        val bboxMaxZ: Float
    )

    fun summarize(mesh: TriangleMesh): Summary {
        val p = mesh.positions
        val t = mesh.triangles
        val vCount = mesh.vertexCount
        val triCount = mesh.triangleCount
        if (vCount == 0 || triCount == 0) {
            return Summary(0, 0, 0, 0, 0, 0, 0, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
        }
        // Weld vertices at 0.1 mm so the GLB's per-corner UV split does not
        // hide real topology. (The writer splits after this stage, but tests
        // and callers may pass a split mesh.)
        val keyToId = HashMap<Long, Int>(vCount * 2)
        val remap = IntArray(vCount) { -1 }
        var unique = 0
        val ids = IntArray(vCount)
        for (i in 0 until vCount) {
            val x = p[i * 3]; val y = p[i * 3 + 1]; val z = p[i * 3 + 2]
            val qx = Math.round(x * 10000f)
            val qy = Math.round(y * 10000f)
            val qz = Math.round(z * 10000f)
            val key = (qx.toLong() and 0x1FFFFFL) or
                ((qy.toLong() and 0x1FFFFFL) shl 21) or
                ((qz.toLong() and 0x1FFFFFL) shl 42)
            val id = keyToId.getOrPut(key) { unique++ }
            ids[i] = id
        }
        val parent = IntArray(unique) { it }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var c = x
            while (parent[c] != c) {
                val n = parent[c]; parent[c] = r; c = n
            }
            return r
        }
        fun union(a: Int, b: Int) {
            val ra = find(a); val rb = find(b)
            if (ra != rb) parent[ra] = rb
        }
        val edges = HashMap<Long, Int>(triCount * 3)
        var area = 0.0
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var minZ = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
        for (i in 0 until vCount) {
            val x = p[i * 3]; val y = p[i * 3 + 1]; val z = p[i * 3 + 2]
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y
            if (z < minZ) minZ = z; if (z > maxZ) maxZ = z
        }
        var validTris = 0
        for (f in 0 until triCount) {
            val a = ids[t[f * 3]]; val b = ids[t[f * 3 + 1]]; val c = ids[t[f * 3 + 2]]
            if (a == b || b == c || a == c) continue
            validTris++
            union(a, b); union(b, c)
            val ax = p[t[f * 3] * 3]; val ay = p[t[f * 3] * 3 + 1]; val az = p[t[f * 3] * 3 + 2]
            val bx = p[t[f * 3 + 1] * 3]; val by = p[t[f * 3 + 1] * 3 + 1]; val bz = p[t[f * 3 + 1] * 3 + 2]
            val cx = p[t[f * 3 + 2] * 3]; val cy = p[t[f * 3 + 2] * 3 + 1]; val cz = p[t[f * 3 + 2] * 3 + 2]
            val e1x = bx - ax; val e1y = by - ay; val e1z = bz - az
            val e2x = cx - ax; val e2y = cy - ay; val e2z = cz - az
            val nx = e1y * e2z - e1z * e2y
            val ny = e1z * e2x - e1x * e2z
            val nz = e1x * e2y - e1y * e2x
            area += 0.5 * sqrt(nx.toDouble() * nx + ny.toDouble() * ny + nz.toDouble() * nz)
            addEdge(edges, a, b)
            addEdge(edges, b, c)
            addEdge(edges, c, a)
        }
        if (validTris == 0) {
            return Summary(0, vCount, unique, 0, 0, 0, 0, 0f, minX, minY, minZ, maxX, maxY, maxZ)
        }
        var boundary = 0
        var manifold = 0
        var nonManifold = 0
        val counts = edges.values
        for (c in counts) {
            when (c) {
                1 -> boundary++
                2 -> manifold++
                else -> if (c > 2) nonManifold++
            }
        }
        val roots = HashSet<Int>()
        for (f in 0 until triCount) {
            val a = ids[t[f * 3]]; val b = ids[t[f * 3 + 1]]; val c = ids[t[f * 3 + 2]]
            if (a == b || b == c || a == c) continue
            roots.add(find(a))
        }
        return Summary(
            triangles = triCount,
            vertices = vCount,
            uniquePositions = unique,
            boundaryEdges = boundary,
            manifoldEdges = manifold,
            nonManifoldEdges = nonManifold,
            connectedComponents = roots.size,
            surfaceAreaM2 = area.toFloat(),
            bboxMinX = minX, bboxMinY = minY, bboxMinZ = minZ,
            bboxMaxX = maxX, bboxMaxY = maxY, bboxMaxZ = maxZ
        )
    }

    private fun addEdge(map: HashMap<Long, Int>, a: Int, b: Int) {
        val lo = if (a < b) a else b
        val hi = if (a < b) b else a
        val key = (lo.toLong() shl 32) or (hi.toLong() and 0xFFFFFFFFL)
        map[key] = (map[key] ?: 0) + 1
    }
}
