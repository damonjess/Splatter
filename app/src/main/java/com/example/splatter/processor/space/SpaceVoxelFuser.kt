package com.example.splatter.processor.space

import com.example.splatter.processor.mesh.DepthFrame
import com.example.splatter.processor.mesh.FloatList
import com.example.splatter.processor.mesh.IntList
import com.example.splatter.processor.mesh.TriangleMesh
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Sparse voxel depth fusion for Space Mode.
 *
 * Keyframes are fused projectively into a shared sparse truncated signed
 * distance field (TSDF): every voxel near an observed surface is projected
 * into each depth image and receives a confidence-weighted signed distance
 * sample. Because observations are averaged in 3D, overlapping frames
 * reinforce one surface and depth noise cancels out instead of producing
 * duplicated per-frame sheets.
 *
 * The isosurface is extracted once with Marching Tetrahedra. The six
 * tetrahedra per cell share face diagonals with neighbouring cells, so grid
 * edge crossings are cached and the extracted mesh is manifold and watertight
 * wherever the fused field is complete. Pure Kotlin — no Android dependencies.
 */
class SpaceVoxelFuser(
    private val voxelSize: Float,
    private val maxTriangles: Int,
    /** Truncation distance in voxel units on either side of the surface. */
    private val truncationVoxels: Float = 2.5f,
    /** Minimum accepted depth in metres for integration. */
    private val minValidDepthM: Float = 0.15f
) {
    init {
        require(voxelSize > 0f) { "voxelSize must be positive" }
    }

    data class FuseStats(
        val pointsInput: Int,
        val pointsAccepted: Int,
        val pointsRejectedRange: Int,
        val pointsRejectedZeroWeight: Int,
        val voxelsTouched: Int
    )

    data class BuildStats(
        val surfaceCells: Int,
        val trianglesGenerated: Int,
        val trianglesRejectedDegenerate: Int,
        val voxelsUsed: Int,
        val voxelsMultiView: Int,
        val capReached: Boolean
    )

    data class BuildResult(val mesh: TriangleMesh, val stats: BuildStats)

    private companion object {
        const val EMPTY_KEY = -1L
        const val BIAS = 1 shl 20
        const val COORD_MASK = 0x1FFFFF
        const val COORD_LIMIT = 1 shl 21
        const val MAX_VOXELS = 1_000_000

        // Grid-edge cache key: 19 bits per voxel coordinate + 5 bits delta code.
        const val EDGE_BIAS = 1 shl 18
        const val EDGE_COORD_LIMIT = 1 shl 19

        val CORNER_DX = intArrayOf(0, 1, 0, 1, 0, 1, 0, 1)
        val CORNER_DY = intArrayOf(0, 0, 1, 1, 0, 0, 1, 1)
        val CORNER_DZ = intArrayOf(0, 0, 0, 0, 1, 1, 1, 1)

        // Six tetrahedra around the 0-7 cube diagonal. Face diagonals match
        // between neighbouring cells, so the extracted surface stays watertight.
        val TETS = intArrayOf(
            0, 1, 3, 7,
            0, 3, 2, 7,
            0, 2, 6, 7,
            0, 6, 4, 7,
            0, 4, 5, 7,
            0, 5, 1, 7
        )
    }

    // ---- sparse voxel field (open-addressing hash map, primitive arrays) ----
    private var keys = LongArray(1 shl 18) { EMPTY_KEY }
    private var sumW = FloatArray(1 shl 18)
    private var sumSdf = FloatArray(1 shl 18)
    private var obsCount = IntArray(1 shl 18)
    private var lastFrame = IntArray(1 shl 18) { -1 }
    private var capacityMask = keys.size - 1
    private var growThreshold = (keys.size * 0.6f).toInt()
    private var fieldSize = 0
    private var currentFrame = -1

    val voxelCount: Int get() = fieldSize

    val isFull: Boolean get() = fieldSize >= MAX_VOXELS

    fun fuseFrame(
        frame: DepthFrame,
        minDepthM: Float,
        maxDepthM: Float,
        stride: Int = 1,
        confidence: FloatArray? = null
    ): FuseStats {
        val step = stride.coerceAtLeast(1)
        currentFrame++
        val d = frame.depthMm
        val w = frame.depthWidth
        val h = frame.depthHeight
        if (w < 3 || h < 3 || d.size < w * h) {
            return FuseStats(0, 0, 0, 0, 0)
        }
        val m = frame.pose
        val fx = frame.fx
        val fy = frame.fy
        val cx = frame.cx
        val cy = frame.cy
        if (!(fx > 0f) || !(fy > 0f) || m.size < 16) {
            return FuseStats(0, 0, 0, 0, 0)
        }
        val weights = if (confidence != null && confidence.size >= w * h) confidence else null
        val minMm = (minDepthM * 1000f).roundToInt()
        val maxMm = (maxDepthM * 1000f).roundToInt()
        val floorMm = (minValidDepthM * 1000f).roundToInt()
        val camX = m[12]; val camY = m[13]; val camZ = m[14]
        val camDirX = m[8]; val camDirY = m[9]; val camDirZ = m[10]

        var pointsInput = 0
        var pointsAccepted = 0
        var rejectedRange = 0
        var rejectedZeroWeight = 0

        // Pass 1: allocate voxels in a thin band around every observed surface
        // point, along the viewing ray. No surface normal is needed here.
        for (v in 0 until h step step) {
            for (u in 0 until w step step) {
                pointsInput++
                val idx = v * w + u
                val raw = d[idx].toInt() and 0xFFFF
                if (raw < minMm || raw > maxMm || raw < floorMm) {
                    rejectedRange++
                    continue
                }
                val weight0 = weights?.get(idx) ?: 1f
                if (!(weight0 > 0f)) {
                    rejectedZeroWeight++
                    continue
                }
                pointsAccepted++
                val z = raw / 1000f
                val x = (u - cx) * z / fx
                val y = (v - cy) * z / fy
                val wx = m[0] * x + m[4] * y + m[8] * z + camX
                val wy = m[1] * x + m[5] * y + m[9] * z + camY
                val wz = m[2] * x + m[6] * y + m[10] * z + camZ
                for (k in -2..2) {
                    val off = k * voxelSize
                    val qx = wx + camDirX * off
                    val qy = wy + camDirY * off
                    val qz = wz + camDirZ * off
                    val ix = (qx / voxelSize).roundToInt()
                    val iy = (qy / voxelSize).roundToInt()
                    val iz = (qz / voxelSize).roundToInt()
                    if (ix + BIAS !in 0 until COORD_LIMIT ||
                        iy + BIAS !in 0 until COORD_LIMIT ||
                        iz + BIAS !in 0 until COORD_LIMIT
                    ) continue
                    allocate(pack(ix, iy, iz))
                }
            }
        }

        // Pass 2: project every allocated voxel into this depth image and
        // integrate the truncated signed distance weighted by confidence.
        val truncDist = truncationVoxels * voxelSize
        val m0 = m[0]; val m1 = m[1]; val m2 = m[2]
        val m4 = m[4]; val m5 = m[5]; val m6 = m[6]
        val m8 = m[8]; val m9 = m[9]; val m10 = m[10]
        val frameId = currentFrame
        for (slot in keys.indices) {
            val key = keys[slot]
            if (key == EMPTY_KEY) continue
            val wx = unpackX(key) * voxelSize
            val wy = unpackY(key) * voxelSize
            val wz = unpackZ(key) * voxelSize
            val dx = wx - camX; val dy = wy - camY; val dz = wz - camZ
            val cz = m8 * dx + m9 * dy + m10 * dz
            if (cz < minValidDepthM || cz > maxDepthM) continue
            val cxp = m0 * dx + m1 * dy + m2 * dz
            val cyp = m4 * dx + m5 * dy + m6 * dz
            val invZ = 1f / cz
            val pu = (fx * cxp * invZ + cx).roundToInt()
            val pv = (fy * cyp * invZ + cy).roundToInt()
            if (pu < 0 || pu >= w || pv < 0 || pv >= h) continue
            val idx = pv * w + pu
            val raw = d[idx].toInt() and 0xFFFF
            if (raw < minMm || raw > maxMm || raw < floorMm) continue
            val weight0 = weights?.get(idx) ?: 1f
            if (!(weight0 > 0f)) continue
            val measured = raw / 1000f
            val delta = measured - cz
            if (abs(delta) > truncDist) continue
            val wgt = weight0 * (1f - 0.5f * abs(delta) / truncDist)
            sumW[slot] += wgt
            sumSdf[slot] += delta * wgt
            if (lastFrame[slot] != frameId) {
                lastFrame[slot] = frameId
                obsCount[slot]++
            }
        }

        return FuseStats(
            pointsInput = pointsInput,
            pointsAccepted = pointsAccepted,
            pointsRejectedRange = rejectedRange,
            pointsRejectedZeroWeight = rejectedZeroWeight,
            voxelsTouched = fieldSize
        )
    }

    private fun allocate(key: Long): Boolean {
        if (fieldSize >= MAX_VOXELS) return false
        if (fieldSize + 1 > growThreshold) grow()
        var slot = hash(key) and capacityMask
        while (true) {
            val k = keys[slot]
            if (k == EMPTY_KEY) {
                keys[slot] = key
                fieldSize++
                return true
            }
            if (k == key) return false
            slot = (slot + 1) and capacityMask
        }
    }

    private fun grow() {
        val oldKeys = keys
        val oldW = sumW
        val oldSdf = sumSdf
        val oldCount = obsCount
        val oldLast = lastFrame
        val newCap = oldKeys.size * 2
        keys = LongArray(newCap) { EMPTY_KEY }
        sumW = FloatArray(newCap)
        sumSdf = FloatArray(newCap)
        obsCount = IntArray(newCap)
        lastFrame = IntArray(newCap) { -1 }
        capacityMask = newCap - 1
        growThreshold = (newCap * 0.6f).toInt()
        for (i in oldKeys.indices) {
            val key = oldKeys[i]
            if (key == EMPTY_KEY) continue
            var slot = hash(key) and capacityMask
            while (keys[slot] != EMPTY_KEY) slot = (slot + 1) and capacityMask
            keys[slot] = key
            sumW[slot] = oldW[i]
            sumSdf[slot] = oldSdf[i]
            obsCount[slot] = oldCount[i]
            lastFrame[slot] = oldLast[i]
        }
    }

    private fun findSlot(key: Long): Int {
        var slot = hash(key) and capacityMask
        while (true) {
            val k = keys[slot]
            if (k == key) return slot
            if (k == EMPTY_KEY) return -1
            slot = (slot + 1) and capacityMask
        }
    }

    private fun hash(key: Long): Int {
        var h = key
        h = (h xor (h ushr 33)) * -49064778989728563L
        h = (h xor (h ushr 33)) * -4265267296055464877L
        h = h xor (h ushr 33)
        return h.toInt()
    }

    private fun pack(x: Int, y: Int, z: Int): Long =
        ((x + BIAS).toLong() shl 42) or ((y + BIAS).toLong() shl 21) or (z + BIAS).toLong()

    private fun unpackX(key: Long): Int = ((key ushr 42) and COORD_MASK.toLong()).toInt() - BIAS
    private fun unpackY(key: Long): Int = ((key ushr 21) and COORD_MASK.toLong()).toInt() - BIAS
    private fun unpackZ(key: Long): Int = (key and COORD_MASK.toLong()).toInt() - BIAS

    /**
     * Extract the fused isosurface with Marching Tetrahedra: every sign-change
     * cell is split into six tetrahedra, each producing one or two triangles.
     * Grid-edge crossings are cached, so neighbours share vertices and the
     * result is watertight and manifold except at genuine data boundaries.
     * A cell needs all eight fused corners, so missing depth areas stay open
     * instead of being bridged with invented surface.
     */
    fun buildMesh(): BuildResult {
        val emptyMesh = TriangleMesh(FloatArray(0), FloatArray(0), IntArray(0))
        val emptyStats = BuildStats(0, 0, 0, 0, 0, false)
        if (fieldSize == 0) return BuildResult(emptyMesh, emptyStats)

        var minX = Int.MAX_VALUE; var minY = Int.MAX_VALUE; var minZ = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE; var maxY = Int.MIN_VALUE; var maxZ = Int.MIN_VALUE
        var multiView = 0
        var usedVoxels = 0
        for (i in keys.indices) {
            val key = keys[i]
            if (key == EMPTY_KEY) continue
            usedVoxels++
            if (obsCount[i] >= 2) multiView++
            val x = unpackX(key); val y = unpackY(key); val z = unpackZ(key)
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y
            if (z < minZ) minZ = z; if (z > maxZ) maxZ = z
        }
        if (minX == Int.MAX_VALUE) return BuildResult(emptyMesh, emptyStats)

        val positions = FloatList(1 shl 15)
        val triangles = IntList(1 shl 16)

        // Grid-edge vertex cache (open addressing).
        var edgeCap = 1 shl 16
        var edgeKeys = LongArray(edgeCap) { EMPTY_KEY }
        var edgeValues = IntArray(edgeCap)
        var edgeMask = edgeCap - 1
        var edgeSize = 0

        fun growEdges() {
            val newCap = edgeCap * 2
            val nk = LongArray(newCap) { EMPTY_KEY }
            val nv = IntArray(newCap)
            val nm = newCap - 1
            for (i in edgeKeys.indices) {
                val k = edgeKeys[i]
                if (k == EMPTY_KEY) continue
                var slot = edgeHash(k) and nm
                while (nk[slot] != EMPTY_KEY) slot = (slot + 1) and nm
                nk[slot] = k; nv[slot] = edgeValues[i]
            }
            edgeKeys = nk; edgeValues = nv; edgeCap = newCap; edgeMask = nm
        }

        fun edgeKey(ax: Int, ay: Int, az: Int, bx: Int, by: Int, bz: Int): Long {
            val aFirst = ax < bx || (ax == bx && (ay < by || (ay == by && az < bz)))
            val x0: Int; val y0: Int; val z0: Int
            val dx: Int; val dy: Int; val dz: Int
            if (aFirst) {
                x0 = ax; y0 = ay; z0 = az
                dx = bx - ax; dy = by - ay; dz = bz - az
            } else {
                x0 = bx; y0 = by; z0 = bz
                dx = ax - bx; dy = ay - by; dz = az - bz
            }
            val code = ((dx + 1) * 9 + (dy + 1) * 3 + (dz + 1)).toLong()
            return ((x0 + EDGE_BIAS).toLong() shl 43) or
                ((y0 + EDGE_BIAS).toLong() shl 24) or
                ((z0 + EDGE_BIAS).toLong() shl 5) or code
        }

        fun edgeVertex(
            cax: Int, cay: Int, caz: Int, va: Float,
            cbx: Int, cby: Int, cbz: Int, vb: Float
        ): Int {
            if (cax + EDGE_BIAS !in 0 until EDGE_COORD_LIMIT ||
                cay + EDGE_BIAS !in 0 until EDGE_COORD_LIMIT ||
                caz + EDGE_BIAS !in 0 until EDGE_COORD_LIMIT ||
                cbx + EDGE_BIAS !in 0 until EDGE_COORD_LIMIT ||
                cby + EDGE_BIAS !in 0 until EDGE_COORD_LIMIT ||
                cbz + EDGE_BIAS !in 0 until EDGE_COORD_LIMIT
            ) {
                val denom0 = va - vb
                val tt = if (denom0 != 0f) (va / denom0).coerceIn(0f, 1f) else 0.5f
                positions.add(
                    (cax + (cbx - cax) * tt) * voxelSize,
                    (cay + (cby - cay) * tt) * voxelSize,
                    (caz + (cbz - caz) * tt) * voxelSize
                )
                return positions.size / 3 - 1
            }
            val key = edgeKey(cax, cay, caz, cbx, cby, cbz)
            var slot = edgeHash(key) and edgeMask
            while (true) {
                val k = edgeKeys[slot]
                if (k == EMPTY_KEY) break
                if (k == key) return edgeValues[slot]
                slot = (slot + 1) and edgeMask
            }
            val denom = va - vb
            val t = if (denom != 0f) (va / denom).coerceIn(0f, 1f) else 0.5f
            val px = (cax + (cbx - cax) * t) * voxelSize
            val py = (cay + (cby - cay) * t) * voxelSize
            val pz = (caz + (cbz - caz) * t) * voxelSize
            positions.add(px, py, pz)
            val vi = positions.size / 3 - 1
            if (edgeSize + 1 > (edgeCap * 0.6f).toInt()) growEdges()
            slot = edgeHash(key) and edgeMask
            while (edgeKeys[slot] != EMPTY_KEY) slot = (slot + 1) and edgeMask
            edgeKeys[slot] = key; edgeValues[slot] = vi; edgeSize++
            return vi
        }

        val cornerValues = FloatArray(8)
        val cornerVx = IntArray(8)
        val cornerVy = IntArray(8)
        val cornerVz = IntArray(8)
        var surfaceCells = 0
        var degenerateSkipped = 0
        var capReached = false

        fun emitTriangle(a: Int, b: Int, c: Int, gx: Float, gy: Float, gz: Float) {
            if (a == b || b == c || a == c) {
                degenerateSkipped++
                return
            }
            if (triangles.size / 3 >= maxTriangles) {
                capReached = true
                return
            }
            val pa = a * 3; val pb = b * 3; val pc = c * 3
            val e1x = positions[pb] - positions[pa]
            val e1y = positions[pb + 1] - positions[pa + 1]
            val e1z = positions[pb + 2] - positions[pa + 2]
            val e2x = positions[pc] - positions[pa]
            val e2y = positions[pc + 1] - positions[pa + 1]
            val e2z = positions[pc + 2] - positions[pa + 2]
            val nx = e1y * e2z - e1z * e2y
            val ny = e1z * e2x - e1x * e2z
            val nz = e1x * e2y - e1y * e2x
            val area2 = sqrt(nx * nx + ny * ny + nz * nz)
            if (!(area2 > 1e-12f)) {
                degenerateSkipped++
                return
            }
            val dot = nx * gx + ny * gy + nz * gz
            if (dot >= 0f) {
                triangles.add(a, b, c)
            } else {
                triangles.add(a, c, b)
            }
        }

        cellLoop@ for (z in minZ until maxZ) {
            for (y in minY until maxY) {
                for (x in minX until maxX) {
                    if (capReached) break@cellLoop
                    val baseSlot = findSlot(pack(x, y, z))
                    if (baseSlot < 0) continue
                    val w0 = sumW[baseSlot]
                    if (!(w0 > 0f)) continue
                    var complete = true
                    cornerValues[0] = sumSdf[baseSlot] / w0
                    for (c in 1 until 8) {
                        val slot = findSlot(pack(x + CORNER_DX[c], y + CORNER_DY[c], z + CORNER_DZ[c]))
                        if (slot < 0) { complete = false; break }
                        val wc = sumW[slot]
                        if (!(wc > 0f)) { complete = false; break }
                        cornerValues[c] = sumSdf[slot] / wc
                    }
                    if (!complete) continue
                    var negMask = 0
                    var gx = 0f; var gy = 0f; var gz = 0f
                    for (c in 0 until 8) {
                        val v = cornerValues[c]
                        if (v < 0f) negMask = negMask or (1 shl c)
                        gx += v * (CORNER_DX[c] - 0.5f)
                        gy += v * (CORNER_DY[c] - 0.5f)
                        gz += v * (CORNER_DZ[c] - 0.5f)
                    }
                    if (negMask == 0 || negMask == 0xFF) continue
                    if (!(gx * gx + gy * gy + gz * gz > 1e-12f)) continue
                    for (c in 0 until 8) {
                        cornerVx[c] = x + CORNER_DX[c]
                        cornerVy[c] = y + CORNER_DY[c]
                        cornerVz[c] = z + CORNER_DZ[c]
                    }
                    surfaceCells++

                    for (ti in 0 until 6) {
                        val t0 = TETS[ti * 4]; val t1 = TETS[ti * 4 + 1]
                        val t2 = TETS[ti * 4 + 2]; val t3 = TETS[ti * 4 + 3]
                        val v0 = cornerValues[t0]; val v1 = cornerValues[t1]
                        val v2 = cornerValues[t2]; val v3 = cornerValues[t3]
                        var negCount = 0
                        if (v0 < 0f) negCount++
                        if (v1 < 0f) negCount++
                        if (v2 < 0f) negCount++
                        if (v3 < 0f) negCount++
                        if (negCount == 0 || negCount == 4) continue
                        if (negCount == 1 || negCount == 3) {
                            val lone: Int; val o0: Int; val o1: Int; val o2: Int
                            if (negCount == 1) {
                                lone = if (v0 < 0f) t0 else if (v1 < 0f) t1 else if (v2 < 0f) t2 else t3
                                val others = IntArray(3)
                                var k = 0
                                for (c in intArrayOf(t0, t1, t2, t3)) if (c != lone) others[k++] = c
                                o0 = others[0]; o1 = others[1]; o2 = others[2]
                            } else {
                                lone = if (v0 >= 0f) t0 else if (v1 >= 0f) t1 else if (v2 >= 0f) t2 else t3
                                val others = IntArray(3)
                                var k = 0
                                for (c in intArrayOf(t0, t1, t2, t3)) if (c != lone) others[k++] = c
                                o0 = others[0]; o1 = others[1]; o2 = others[2]
                            }
                            val a = edgeVertex(
                                cornerVx[lone], cornerVy[lone], cornerVz[lone], cornerValues[lone],
                                cornerVx[o0], cornerVy[o0], cornerVz[o0], cornerValues[o0]
                            )
                            val b = edgeVertex(
                                cornerVx[lone], cornerVy[lone], cornerVz[lone], cornerValues[lone],
                                cornerVx[o1], cornerVy[o1], cornerVz[o1], cornerValues[o1]
                            )
                            val c = edgeVertex(
                                cornerVx[lone], cornerVy[lone], cornerVz[lone], cornerValues[lone],
                                cornerVx[o2], cornerVy[o2], cornerVz[o2], cornerValues[o2]
                            )
                            emitTriangle(a, b, c, gx, gy, gz)
                            if (capReached) break@cellLoop
                        } else {
                            val negs = IntArray(2); val poss = IntArray(2)
                            var ni = 0; var pi = 0
                            if (v0 < 0f) negs[ni++] = t0 else poss[pi++] = t0
                            if (v1 < 0f) negs[ni++] = t1 else poss[pi++] = t1
                            if (v2 < 0f) negs[ni++] = t2 else poss[pi++] = t2
                            if (v3 < 0f) negs[ni++] = t3 else poss[pi++] = t3
                            val n0 = negs[0]; val n1 = negs[1]
                            val p0 = poss[0]; val p1 = poss[1]
                            val q0 = edgeVertex(
                                cornerVx[n0], cornerVy[n0], cornerVz[n0], cornerValues[n0],
                                cornerVx[p0], cornerVy[p0], cornerVz[p0], cornerValues[p0]
                            )
                            val q1 = edgeVertex(
                                cornerVx[n1], cornerVy[n1], cornerVz[n1], cornerValues[n1],
                                cornerVx[p0], cornerVy[p0], cornerVz[p0], cornerValues[p0]
                            )
                            val q2 = edgeVertex(
                                cornerVx[n1], cornerVy[n1], cornerVz[n1], cornerValues[n1],
                                cornerVx[p1], cornerVy[p1], cornerVz[p1], cornerValues[p1]
                            )
                            val q3 = edgeVertex(
                                cornerVx[n0], cornerVy[n0], cornerVz[n0], cornerValues[n0],
                                cornerVx[p1], cornerVy[p1], cornerVz[p1], cornerValues[p1]
                            )
                            emitTriangle(q0, q1, q2, gx, gy, gz)
                            if (capReached) break@cellLoop
                            emitTriangle(q0, q2, q3, gx, gy, gz)
                            if (capReached) break@cellLoop
                        }
                    }
                }
            }
        }

        val triArr = triangles.trim()
        val vertexCount = positions.size / 3
        if (triArr.isEmpty()) {
            return BuildResult(emptyMesh, BuildStats(
                surfaceCells, 0, degenerateSkipped, usedVoxels, multiView, capReached
            ))
        }
        val pos = positions.trim()
        val mesh = compactMesh(pos, vertexCount, triArr)
        return BuildResult(
            mesh = mesh,
            stats = BuildStats(
                surfaceCells = surfaceCells,
                trianglesGenerated = mesh.triangleCount,
                trianglesRejectedDegenerate = degenerateSkipped,
                voxelsUsed = usedVoxels,
                voxelsMultiView = multiView,
                capReached = capReached
            )
        )
    }

    private fun edgeHash(key: Long): Int {
        var h = key
        h = (h xor (h ushr 33)) * -49064778989728563L
        h = (h xor (h ushr 33)) * -4265267296055464877L
        h = h xor (h ushr 33)
        return h.toInt()
    }

    private fun compactMesh(positions: FloatArray, vertexCount: Int, tri: IntArray): TriangleMesh {
        val remap = IntArray(vertexCount) { -1 }
        var outCount = 0
        for (idx in tri) {
            if (remap[idx] == -1) remap[idx] = outCount++
        }
        val outPos = FloatArray(outCount * 3)
        for (i in 0 until vertexCount) {
            val ni = remap[i]
            if (ni == -1) continue
            outPos[ni * 3] = positions[i * 3]
            outPos[ni * 3 + 1] = positions[i * 3 + 1]
            outPos[ni * 3 + 2] = positions[i * 3 + 2]
        }
        val outTri = IntArray(tri.size) { remap[tri[it]] }
        return TriangleMesh(outPos, FloatArray(outCount * 3) { 0.5f }, outTri)
    }
}
