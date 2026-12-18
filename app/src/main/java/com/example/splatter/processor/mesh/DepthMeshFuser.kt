package com.example.splatter.processor.mesh

import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * One depth frame prepared for fusion.
 *
 * [depthMm] is a row-major array of [depthWidth] x [depthHeight] millimetre
 * depths (0 = invalid). [pose] is the 16-float column-major OpenGL-style
 * matrix mapping camera space to world space (camera looks down +Z in camera
 * space, X right, Y down — matching ARCore unprojection used elsewhere).
 * [fx], [fy], [cx], [cy] are intrinsics already scaled to the DEPTH image
 * resolution.
 */
class DepthFrame(
    val depthMm: ShortArray,
    val depthWidth: Int,
    val depthHeight: Int,
    val pose: FloatArray,
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float
)

/**
 * Fuses depth frames into a single triangle mesh — the geometry half of the
 * "Photo Mesh" (photogrammetry-style) pipeline.
 *
 * For every frame, the depth grid is unprojected to world space and
 * neighbouring depth samples are connected into triangles, subject to:
 *  - depth continuity (no triangles stretched across depth jumps)
 *  - a maximum edge length (no giant sliver triangles)
 *  - coverage suppression (quads whose corners were already meshed by an
 *    earlier frame are skipped, so overlapping views don't produce duplicate
 *    coincident surfaces)
 *
 * Vertices are shared between triangles via a voxel-quantized spatial hash,
 * which stitches neighbouring frames together along shared surfaces.
 *
 * Pure Kotlin — no Android dependencies.
 */
class DepthMeshFuser(
    private val voxelSize: Float,
    private val maxTriangles: Int,
    private val maxEdgeLengthFactor: Float = 10f,
    /** Connected components with fewer triangles than this are dropped as noise. */
    private val minComponentTriangles: Int = 15,
    /** Depth-continuity tolerance as a fraction of the average quad depth.
     *  Quads whose depth range exceeds this are rejected as depth jumps.
     *  Default 0.06 suits fine ARCore depth; the photo-SfM pipeline passes a
     *  larger value to accommodate the coarser plane-sweep depth resolution. */
    private val depthToleranceFactor: Float = 0.06f,
    /** Minimum depth-continuity tolerance in metres (floor on the factor above). */
    private val depthToleranceMin: Float = 0.025f
) {
    private val maxEdgeLength = voxelSize * maxEdgeLengthFactor

    private val vertexIndexByVoxel = HashMap<Long, Int>()
    private val voxelCoveredByFrame = HashMap<Long, Int>()
    private val positions = FloatList(1 shl 16)
    private val triangles = IntList(1 shl 16)
    private val vertexSamples = IntList(1 shl 16)

    private var currentFrame = -1

    data class FuseStats(
        val trianglesAdded: Int,
        val totalTriangles: Int,
        val totalVertices: Int,
        val quadsEvaluated: Int = 0,
        val fullQuadsEmitted: Int = 0,
        /** Quads with exactly three valid corners that still emit one triangle. */
        val partialQuadsEmitted: Int = 0,
        val quadsMissingDepth: Int = 0,
        val quadsOutOfRange: Int = 0,
        val quadsDepthJump: Int = 0,
        val quadsAlreadyCovered: Int = 0
    )

    val isFull: Boolean get() = triangles.size / 3 >= maxTriangles

    /** Current number of fused triangles (live progress reporting). */
    val triangleCount: Int get() = triangles.size / 3

    /** Current number of unique vertices. */
    val vertexCount: Int get() = positions.size / 3

    /**
     * Fuse one frame. [minDepthM]/[maxDepthM] clip the accepted depth range;
     * [stride] skips depth samples so one quad edge spans roughly the voxel
     * size (see DepthFilters.suggestStride). Returns stats for this frame.
     */
    fun fuseFrame(
        frame: DepthFrame,
        minDepthM: Float,
        maxDepthM: Float,
        stride: Int = 1
    ): FuseStats {
        currentFrame++
        val trianglesBefore = triangles.size / 3
        var quadsEvaluated = 0
        var fullQuadsEmitted = 0
        var partialQuadsEmitted = 0
        var quadsMissingDepth = 0
        var quadsOutOfRange = 0
        var quadsDepthJump = 0
        var quadsAlreadyCovered = 0

        val d = frame.depthMm
        val w = frame.depthWidth
        val h = frame.depthHeight
        val m = frame.pose
        val fx = frame.fx; val fy = frame.fy
        val cx = frame.cx; val cy = frame.cy

        // Bound both axes by stride so the last quad never wraps into the
        // next image row when stride is 2 or more.
        for (v in 0 until h - stride step stride) {
            if (isFull) break
            for (u in 0 until w - stride step stride) {
                if (isFull) break
                val i00 = v * w + u
                val i10 = i00 + stride
                val i01 = i00 + stride * w
                val i11 = i01 + stride
                if (i11 >= d.size) continue
                quadsEvaluated++

                val raw00 = d[i00].toInt() and 0xFFFF
                val raw10 = d[i10].toInt() and 0xFFFF
                val raw01 = d[i01].toInt() and 0xFFFF
                val raw11 = d[i11].toInt() and 0xFFFF
                val z00 = raw00 / 1000f
                val z10 = raw10 / 1000f
                val z01 = raw01 / 1000f
                val z11 = raw11 / 1000f
                val ok00 = z00 >= minDepthM && z00 <= maxDepthM
                val ok10 = z10 >= minDepthM && z10 <= maxDepthM
                val ok01 = z01 >= minDepthM && z01 <= maxDepthM
                val ok11 = z11 >= minDepthM && z11 <= maxDepthM
                val validCount = (if (ok00) 1 else 0) + (if (ok10) 1 else 0) +
                    (if (ok01) 1 else 0) + (if (ok11) 1 else 0)
                if (validCount < 3) {
                    if (raw00 == 0 || raw10 == 0 || raw01 == 0 || raw11 == 0) {
                        quadsMissingDepth++
                    } else {
                        quadsOutOfRange++
                    }
                    continue
                }

                // Depth continuity over the valid corners. Reject quads spanning
                // a depth discontinuity. A single invalid corner is handled by
                // the partial-triangle path below so one noisy pixel does not
                // punch a full quad-sized hole in the surface.
                var zMin = Float.MAX_VALUE
                var zMax = -Float.MAX_VALUE
                var zSum = 0f
                if (ok00) { if (z00 < zMin) zMin = z00; if (z00 > zMax) zMax = z00; zSum += z00 }
                if (ok10) { if (z10 < zMin) zMin = z10; if (z10 > zMax) zMax = z10; zSum += z10 }
                if (ok01) { if (z01 < zMin) zMin = z01; if (z01 > zMax) zMax = z01; zSum += z01 }
                if (ok11) { if (z11 < zMin) zMin = z11; if (z11 > zMax) zMax = z11; zSum += z11 }
                val zAvg = zSum / validCount
                val tolerance = max(depthToleranceMin, depthToleranceFactor * zAvg)
                if (zMax - zMin > tolerance) {
                    quadsDepthJump++
                    continue
                }

                val u10 = u + stride; val v01 = v + stride
                // Camera-space unprojection (x right, y down, z forward)
                val x00 = if (ok00) (u - cx) * z00 / fx else 0f
                val y00 = if (ok00) (v - cy) * z00 / fy else 0f
                val x10 = if (ok10) (u10 - cx) * z10 / fx else 0f
                val y10 = if (ok10) (v - cy) * z10 / fy else 0f
                val x01 = if (ok01) (u - cx) * z01 / fx else 0f
                val y01 = if (ok01) (v01 - cy) * z01 / fy else 0f
                val x11 = if (ok11) (u10 - cx) * z11 / fx else 0f
                val y11 = if (ok11) (v01 - cy) * z11 / fy else 0f

                // World-space positions
                val wx00 = m[0] * x00 + m[4] * y00 + m[8] * z00 + m[12]
                val wy00 = m[1] * x00 + m[5] * y00 + m[9] * z00 + m[13]
                val wz00 = m[2] * x00 + m[6] * y00 + m[10] * z00 + m[14]
                val wx10 = m[0] * x10 + m[4] * y10 + m[8] * z10 + m[12]
                val wy10 = m[1] * x10 + m[5] * y10 + m[9] * z10 + m[13]
                val wz10 = m[2] * x10 + m[6] * y10 + m[10] * z10 + m[14]
                val wx01 = m[0] * x01 + m[4] * y01 + m[8] * z01 + m[12]
                val wy01 = m[1] * x01 + m[5] * y01 + m[9] * z01 + m[13]
                val wz01 = m[2] * x01 + m[6] * y01 + m[10] * z01 + m[14]
                val wx11 = m[0] * x11 + m[4] * y11 + m[8] * z11 + m[12]
                val wy11 = m[1] * x11 + m[5] * y11 + m[9] * z11 + m[13]
                val wz11 = m[2] * x11 + m[6] * y11 + m[10] * z11 + m[14]

                val k00 = voxelKey(wx00, wy00, wz00)
                val k10 = voxelKey(wx10, wy10, wz10)
                val k01 = voxelKey(wx01, wy01, wz01)
                val k11 = voxelKey(wx11, wy11, wz11)

                if (validCount == 4) {
                    // Coverage suppression: if every corner voxel was already
                    // meshed by an EARLIER frame, skip the duplicate surface.
                    val c00 = voxelCoveredByFrame[k00]
                    val c10 = voxelCoveredByFrame[k10]
                    val c01 = voxelCoveredByFrame[k01]
                    val c11 = voxelCoveredByFrame[k11]
                    if (c00 != null && c00 < currentFrame &&
                        c10 != null && c10 < currentFrame &&
                        c01 != null && c01 < currentFrame &&
                        c11 != null && c11 < currentFrame
                    ) {
                        quadsAlreadyCovered++
                        continue
                    }

                    val vi00 = getOrCreateVertex(k00, wx00, wy00, wz00)
                    val vi10 = getOrCreateVertex(k10, wx10, wy10, wz10)
                    val vi01 = getOrCreateVertex(k01, wx01, wy01, wz01)
                    val vi11 = getOrCreateVertex(k11, wx11, wy11, wz11)

                    // Two triangles per quad, oriented so the face normal points
                    // back toward the capturing camera (normal.z < 0 in camera space).
                    val added1 = addOrientedTriangle(vi00, vi01, vi11, x00, y00, z00, x01, y01, z01, x11, y11, z11)
                    val added2 = addOrientedTriangle(vi00, vi11, vi10, x00, y00, z00, x11, y11, z11, x10, y10, z10)

                    if (added1 || added2) {
                        fullQuadsEmitted++
                        voxelCoveredByFrame[k00] = currentFrame
                        voxelCoveredByFrame[k10] = currentFrame
                        voxelCoveredByFrame[k01] = currentFrame
                        voxelCoveredByFrame[k11] = currentFrame
                    }
                } else {
                    // Exactly three valid corners: emit the one valid triangle
                    // instead of dropping the whole quad. This recovers thin
                    // strips beside depth holes without bridging two missing
                    // corners or smoothing real detail.
                    val mask = (if (ok00) 1 else 0) or (if (ok10) 2 else 0) or
                        (if (ok01) 4 else 0) or (if (ok11) 8 else 0)
                    val cornerIndices = when (mask) {
                        7 -> intArrayOf(0, 1, 2)
                        11 -> intArrayOf(0, 1, 3)
                        13 -> intArrayOf(0, 2, 3)
                        14 -> intArrayOf(1, 2, 3)
                        else -> continue
                    }
                    val keys = longArrayOf(k00, k10, k01, k11)
                    val lx = floatArrayOf(x00, x10, x01, x11)
                    val ly = floatArrayOf(y00, y10, y01, y11)
                    val lz = floatArrayOf(z00, z10, z01, z11)
                    val wx = floatArrayOf(wx00, wx10, wx01, wx11)
                    val wy = floatArrayOf(wy00, wy10, wy01, wy11)
                    val wz = floatArrayOf(wz00, wz10, wz01, wz11)
                    val a = cornerIndices[0]; val b = cornerIndices[1]; val c = cornerIndices[2]
                    val ca = voxelCoveredByFrame[keys[a]]
                    val cb = voxelCoveredByFrame[keys[b]]
                    val cc = voxelCoveredByFrame[keys[c]]
                    if (ca != null && ca < currentFrame &&
                        cb != null && cb < currentFrame &&
                        cc != null && cc < currentFrame
                    ) {
                        quadsAlreadyCovered++
                        continue
                    }
                    val va = getOrCreateVertex(keys[a], wx[a], wy[a], wz[a])
                    val vb = getOrCreateVertex(keys[b], wx[b], wy[b], wz[b])
                    val vc = getOrCreateVertex(keys[c], wx[c], wy[c], wz[c])
                    if (addOrientedTriangle(
                            va, vb, vc,
                            lx[a], ly[a], lz[a],
                            lx[b], ly[b], lz[b],
                            lx[c], ly[c], lz[c]
                        )
                    ) {
                        partialQuadsEmitted++
                        voxelCoveredByFrame[keys[a]] = currentFrame
                        voxelCoveredByFrame[keys[b]] = currentFrame
                        voxelCoveredByFrame[keys[c]] = currentFrame
                    }
                }
            }
        }

        return FuseStats(
            trianglesAdded = triangles.size / 3 - trianglesBefore,
            totalTriangles = triangles.size / 3,
            totalVertices = positions.size / 3,
            quadsEvaluated = quadsEvaluated,
            fullQuadsEmitted = fullQuadsEmitted,
            partialQuadsEmitted = partialQuadsEmitted,
            quadsMissingDepth = quadsMissingDepth,
            quadsOutOfRange = quadsOutOfRange,
            quadsDepthJump = quadsDepthJump,
            quadsAlreadyCovered = quadsAlreadyCovered
        )
    }

    private fun addOrientedTriangle(
        ia: Int, ib: Int, ic: Int,
        ax: Float, ay: Float, az: Float,
        bx: Float, by: Float, bz: Float,
        cx: Float, cy: Float, cz: Float
    ): Boolean {
        if (ia == ib || ib == ic || ia == ic) return false

        // Reject long sliver triangles (world-space edge lengths)
        val pos = positions
        val pa = ia * 3; val pb = ib * 3; val pc = ic * 3
        val e1 = dist(pos, pa, pos, pb)
        if (e1 > maxEdgeLength) return false
        val e2 = dist(pos, pa, pos, pc)
        if (e2 > maxEdgeLength) return false
        val e3 = dist(pos, pb, pos, pc)
        if (e3 > maxEdgeLength) return false

        // Orient so the camera sees the front face
        val e1x = bx - ax; val e1y = by - ay; val e1z = bz - az
        val e2x = cx - ax; val e2y = cy - ay; val e2z = cz - az
        val nz = e1x * e2y - e1y * e2x
        if (nz > 0f) {
            triangles.add(ia, ic, ib)
        } else {
            triangles.add(ia, ib, ic)
        }
        return true
    }

    private fun dist(p1: FloatList, o1: Int, p2: FloatList, o2: Int): Float {
        val dx = p1[o1] - p2[o2]
        val dy = p1[o1 + 1] - p2[o2 + 1]
        val dz = p1[o1 + 2] - p2[o2 + 2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    private fun getOrCreateVertex(key: Long, x: Float, y: Float, z: Float): Int {
        val existing = vertexIndexByVoxel[key]
        if (existing != null) {
            // Running average inside the voxel: avoids the first-depth-pixel
            // bias that made overlapping frames alternate between voxel
            // corners and look jagged. It averages noise only within one
            // voxel (1–2 cm), so real edges and details stay sharp.
            val count = vertexSamples[existing] + 1
            vertexSamples[existing] = count
            val base = existing * 3
            val inv = 1f / count
            positions[base] = positions[base] + (x - positions[base]) * inv
            positions[base + 1] = positions[base + 1] + (y - positions[base + 1]) * inv
            positions[base + 2] = positions[base + 2] + (z - positions[base + 2]) * inv
            return existing
        }
        val index = positions.size / 3
        positions.add(x, y, z)
        vertexSamples.add(1)
        vertexIndexByVoxel[key] = index
        return index
    }

    private fun voxelKey(x: Float, y: Float, z: Float): Long {
        val vx = (x / voxelSize).roundToInt().toLong()
        val vy = (y / voxelSize).roundToInt().toLong()
        val vz = (z / voxelSize).roundToInt().toLong()
        return (vx and 0x1FFFFFL) or ((vy and 0x1FFFFFL) shl 21) or ((vz and 0x1FFFFFL) shl 42)
    }

    /**
     * Build the final mesh with per-vertex colors initialized to neutral grey.
     * Vertices not referenced by any triangle are compacted away, and indices
     * are remapped accordingly. Callers should bake photo colors afterwards.
     */
    fun buildMesh(): TriangleMesh {
        if (triangles.size == 0) {
            return TriangleMesh(FloatArray(0), FloatArray(0), IntArray(0))
        }

        // Drop tiny disconnected fragments (leftover depth noise) before
        // compaction, so their vertices disappear entirely.
        val tri: IntArray = if (minComponentTriangles > 1) {
            filterSmallComponents()
        } else {
            IntArray(triangles.size).also { copy -> for (i in 0 until triangles.size) copy[i] = triangles[i] }
        }
        if (tri.isEmpty()) {
            return TriangleMesh(FloatArray(0), FloatArray(0), IntArray(0))
        }
        val oldCount = positions.size / 3

        // Remap used vertices to a dense range
        val remap = IntArray(oldCount) { -1 }
        var newCount = 0
        for (f in 0 until tri.size) {
            val idx = tri[f]
            if (remap[idx] == -1) remap[idx] = newCount++
        }

        val newPositions = FloatArray(newCount * 3)
        for (i in 0 until oldCount) {
            val ni = remap[i]
            if (ni == -1) continue
            newPositions[ni * 3] = positions[i * 3]
            newPositions[ni * 3 + 1] = positions[i * 3 + 1]
            newPositions[ni * 3 + 2] = positions[i * 3 + 2]
        }

        val newTriangles = IntArray(tri.size)
        for (f in 0 until tri.size) {
            newTriangles[f] = remap[tri[f]]
        }

        val colors = FloatArray(newCount * 3) { 0.5f }
        return TriangleMesh(newPositions, colors, newTriangles)
    }

    /**
     * Union-find over triangle connectivity; returns the subset of triangles
     * that belong to components of at least [minComponentTriangles] faces.
     */
    private fun filterSmallComponents(): IntArray {
        val vertexCount = positions.size / 3
        val parent = IntArray(vertexCount) { it }

        fun find(x: Int): Int {
            var root = x
            while (parent[root] != root) root = parent[root]
            var cur = x
            while (parent[cur] != cur) {
                val next = parent[cur]
                parent[cur] = root
                cur = next
            }
            return root
        }

        for (f in 0 until triangles.size step 3) {
            val ra = find(triangles[f])
            val rb = find(triangles[f + 1])
            if (ra != rb) parent[ra] = rb
            val rc = find(triangles[f + 2])
            val rr = find(triangles[f + 1])
            if (rr != rc) parent[rc] = rr
        }

        val triPerRoot = HashMap<Int, Int>()
        for (f in 0 until triangles.size step 3) {
            val r = find(triangles[f])
            triPerRoot[r] = (triPerRoot[r] ?: 0) + 1
        }

        val kept = IntArray(triangles.size)
        var n = 0
        for (f in 0 until triangles.size step 3) {
            if ((triPerRoot[find(triangles[f])] ?: 0) >= minComponentTriangles) {
                kept[n++] = triangles[f]
                kept[n++] = triangles[f + 1]
                kept[n++] = triangles[f + 2]
            }
        }
        return if (n == kept.size) kept else kept.copyOf(n)
    }
}
