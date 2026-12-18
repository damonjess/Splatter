package com.example.splatter.processor.space

import com.example.splatter.processor.mesh.TriangleMesh
import com.example.splatter.processor.room.Vec2
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Final geometry clean-up for a fused Space mesh. Removes invalid and
 * degenerate triangles, duplicate faces, thin spikes, small disconnected
 * islands and stray geometry outside the measured room, fills only small
 * planar holes, and keeps legitimate disconnected objects. Pure Kotlin.
 */
object SpaceMeshCleaner {

    data class CleanOptions(
        val minComponentTriangles: Int = 24,
        /** Triangles with an edge longer than this are treated as spikes. */
        val maxEdgeLengthMeters: Float = Float.MAX_VALUE,
        /** Needle triangles thinner than this altitude, longer than 2 cm and touching an open boundary are spikes. */
        val minEdgeAltitudeMeters: Float = 0f
    )

    data class CleanStats(
        val inputTriangles: Int,
        val outputTriangles: Int,
        val degenerateRemoved: Int,
        val duplicateRemoved: Int,
        val spikeRemoved: Int,
        val fragmentsRemoved: Int,
        val fragmentTrianglesRemoved: Int,
        val nonManifoldRemoved: Int = 0
    )

    data class CleanResult(val mesh: TriangleMesh, val stats: CleanStats)

    data class HoleFillResult(
        val mesh: TriangleMesh,
        val holesDetected: Int,
        val holesFilled: Int,
        val trianglesAdded: Int
    )

    data class PruneResult(
        val mesh: TriangleMesh,
        val componentsRemoved: Int,
        val trianglesRemoved: Int
    )

    fun clean(mesh: TriangleMesh, minComponentTriangles: Int = 24): TriangleMesh =
        cleanWithStats(mesh, CleanOptions(minComponentTriangles = minComponentTriangles)).mesh

    fun cleanWithStats(mesh: TriangleMesh, options: CleanOptions = CleanOptions()): CleanResult {
        val vertexCount = mesh.vertexCount
        val triCount = mesh.triangleCount
        val inputTris = triCount
        if (vertexCount == 0 || triCount == 0) {
            return CleanResult(
                TriangleMesh(FloatArray(0), FloatArray(0), IntArray(0)),
                CleanStats(inputTris, 0, 0, 0, 0, 0, 0)
            )
        }
        val p = mesh.positions
        val t = mesh.triangles

        // ---- reject invalid / degenerate / spike / duplicate faces ----
        val keep = BooleanArray(triCount)
        val canDedup = vertexCount < (1 shl 21)
        val seen = if (canDedup) HashSet<Long>(triCount * 2) else null
        var keptCount = 0
        var degenerateRemoved = 0
        var duplicateRemoved = 0
        var spikeRemoved = 0
        val minAltitude = options.minEdgeAltitudeMeters
        val maxEdge = options.maxEdgeLengthMeters
        // Sorted edge incidence lets the spike filter require a free boundary
        // edge, so needle triangles on open borders are trimmed while interior
        // surface slivers (which would leave new holes) are preserved.
        val edgeIncidence: LongArray? = if (minAltitude > 0f) {
            val all = LongArray(triCount * 3)
            var n = 0
            for (f in 0 until triCount) {
                val ia = t[f * 3]; val ib = t[f * 3 + 1]; val ic = t[f * 3 + 2]
                if (ia !in 0 until vertexCount || ib !in 0 until vertexCount || ic !in 0 until vertexCount) continue
                all[n++] = edgeKey(ia, ib)
                all[n++] = edgeKey(ib, ic)
                all[n++] = edgeKey(ic, ia)
            }
            val sorted = all.copyOf(n)
            java.util.Arrays.sort(sorted)
            sorted
        } else null
        for (f in 0 until triCount) {
            val ia = t[f * 3]; val ib = t[f * 3 + 1]; val ic = t[f * 3 + 2]
            if (ia !in 0 until vertexCount || ib !in 0 until vertexCount || ic !in 0 until vertexCount) {
                degenerateRemoved++
                continue
            }
            if (ia == ib || ib == ic || ia == ic) {
                degenerateRemoved++
                continue
            }
            val ax = p[ia * 3]; val ay = p[ia * 3 + 1]; val az = p[ia * 3 + 2]
            val bx = p[ib * 3]; val by = p[ib * 3 + 1]; val bz = p[ib * 3 + 2]
            val cx = p[ic * 3]; val cy = p[ic * 3 + 1]; val cz = p[ic * 3 + 2]
            if (!ax.isFinite() || !ay.isFinite() || !az.isFinite() ||
                !bx.isFinite() || !by.isFinite() || !bz.isFinite() ||
                !cx.isFinite() || !cy.isFinite() || !cz.isFinite()
            ) {
                degenerateRemoved++
                continue
            }
            val e1x = bx - ax; val e1y = by - ay; val e1z = bz - az
            val e2x = cx - ax; val e2y = cy - ay; val e2z = cz - az
            val nx = e1y * e2z - e1z * e2y
            val ny = e1z * e2x - e1x * e2z
            val nz = e1x * e2y - e1y * e2x
            val area2 = sqrt(nx * nx + ny * ny + nz * nz)
            if (!area2.isFinite() || area2 < 1e-10f) {
                degenerateRemoved++
                continue
            }
            // Spikes: very long edges or needle-thin triangles.
            val longest = max(
                max(dist3(ax, ay, az, bx, by, bz), dist3(bx, by, bz, cx, cy, cz)),
                dist3(cx, cy, cz, ax, ay, az)
            )
            val needleOnBoundary = if (minAltitude > 0f && longest > 0.02f && area2 / longest < minAltitude && edgeIncidence != null) {
                countKey(edgeIncidence, edgeKey(ia, ib)) == 1 ||
                    countKey(edgeIncidence, edgeKey(ib, ic)) == 1 ||
                    countKey(edgeIncidence, edgeKey(ic, ia)) == 1
            } else false
            if (longest > maxEdge || needleOnBoundary) {
                spikeRemoved++
                continue
            }
            if (seen != null) {
                var a = ia; var b = ib; var c = ic
                if (a > b) { val s = a; a = b; b = s }
                if (b > c) { val s = b; b = c; c = s }
                if (a > b) { val s = a; a = b; b = s }
                val key = a.toLong() or (b.toLong() shl 21) or (c.toLong() shl 42)
                if (!seen.add(key)) {
                    duplicateRemoved++
                    continue
                }
            }
            keep[f] = true
            keptCount++
        }
        if (keptCount == 0) {
            return CleanResult(
                TriangleMesh(FloatArray(0), FloatArray(0), IntArray(0)),
                CleanStats(inputTris, 0, degenerateRemoved, duplicateRemoved, spikeRemoved, 0, 0)
            )
        }

        // ---- drop excess faces on non-manifold edges (keep at most two) ----
        var nonManifoldRemoved = 0
        val edgeFaces = HashMap<Long, Int>(keptCount * 2)
        for (f in 0 until triCount) {
            if (!keep[f]) continue
            val a = t[f * 3]; val b = t[f * 3 + 1]; val c = t[f * 3 + 2]
            val e1 = edgeKey(a, b); val e2 = edgeKey(b, c); val e3 = edgeKey(c, a)
            if ((edgeFaces[e1] ?: 0) >= 2 || (edgeFaces[e2] ?: 0) >= 2 || (edgeFaces[e3] ?: 0) >= 2) {
                keep[f] = false
                keptCount--
                nonManifoldRemoved++
                continue
            }
            edgeFaces[e1] = (edgeFaces[e1] ?: 0) + 1
            edgeFaces[e2] = (edgeFaces[e2] ?: 0) + 1
            edgeFaces[e3] = (edgeFaces[e3] ?: 0) + 1
        }
        if (keptCount == 0) {
            return CleanResult(
                TriangleMesh(FloatArray(0), FloatArray(0), IntArray(0)),
                CleanStats(
                    inputTris, 0, degenerateRemoved, duplicateRemoved, spikeRemoved,
                    0, 0, nonManifoldRemoved
                )
            )
        }

        // ---- drop small connected components (union-find on vertices) ----
        val parent = IntArray(vertexCount) { it }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var cur = x
            while (parent[cur] != cur) {
                val next = parent[cur]
                parent[cur] = r
                cur = next
            }
            return r
        }
        for (f in 0 until triCount) {
            if (!keep[f]) continue
            val ra = find(t[f * 3])
            val rb = find(t[f * 3 + 1])
            if (ra != rb) parent[ra] = rb
            val rc = find(t[f * 3 + 2])
            val rb2 = find(t[f * 3 + 1])
            if (rb2 != rc) parent[rc] = rb2
        }
        val compTris = HashMap<Int, Int>()
        for (f in 0 until triCount) {
            if (!keep[f]) continue
            val r = find(t[f * 3])
            compTris[r] = (compTris[r] ?: 0) + 1
        }
        val minComp = options.minComponentTriangles.coerceAtLeast(1)
        var fragmentsRemoved = 0
        var fragmentTrianglesRemoved = 0
        val removedRoots = HashSet<Int>()
        for (f in 0 until triCount) {
            if (!keep[f]) continue
            val root = find(t[f * 3])
            val count = compTris[root] ?: 0
            if (count < minComp) {
                keep[f] = false
                if (removedRoots.add(root)) {
                    fragmentsRemoved++
                    fragmentTrianglesRemoved += count
                }
            }
        }

        // ---- remap kept vertices ----
        val remap = IntArray(vertexCount) { -1 }
        var outVerts = 0
        var outTris = 0
        for (f in 0 until triCount) {
            if (!keep[f]) continue
            for (k in 0..2) {
                val vi = t[f * 3 + k]
                if (remap[vi] == -1) remap[vi] = outVerts++
            }
            outTris++
        }
        if (outTris == 0) {
            return CleanResult(
                TriangleMesh(FloatArray(0), FloatArray(0), IntArray(0)),
                CleanStats(
                    inputTris, 0, degenerateRemoved, duplicateRemoved, spikeRemoved,
                    fragmentsRemoved, fragmentTrianglesRemoved, nonManifoldRemoved
                )
            )
        }
        val outPositions = FloatArray(outVerts * 3)
        val outColors = FloatArray(outVerts * 3) { 0.62f }
        val hasColors = mesh.colors.size >= vertexCount * 3
        for (i in 0 until vertexCount) {
            val ni = remap[i]
            if (ni == -1) continue
            outPositions[ni * 3] = p[i * 3]
            outPositions[ni * 3 + 1] = p[i * 3 + 1]
            outPositions[ni * 3 + 2] = p[i * 3 + 2]
            if (hasColors) {
                outColors[ni * 3] = mesh.colors[i * 3]
                outColors[ni * 3 + 1] = mesh.colors[i * 3 + 1]
                outColors[ni * 3 + 2] = mesh.colors[i * 3 + 2]
            }
        }
        val outTriangles = IntArray(outTris * 3)
        var w = 0
        for (f in 0 until triCount) {
            if (!keep[f]) continue
            outTriangles[w++] = remap[t[f * 3]]
            outTriangles[w++] = remap[t[f * 3 + 1]]
            outTriangles[w++] = remap[t[f * 3 + 2]]
        }
        val out = TriangleMesh(outPositions, outColors, outTriangles)
        out.computeNormals()
        return CleanResult(
            out,
            CleanStats(
                inputTriangles = inputTris,
                outputTriangles = out.triangleCount,
                degenerateRemoved = degenerateRemoved,
                duplicateRemoved = duplicateRemoved,
                spikeRemoved = spikeRemoved,
                fragmentsRemoved = fragmentsRemoved,
                fragmentTrianglesRemoved = fragmentTrianglesRemoved,
                nonManifoldRemoved = nonManifoldRemoved
            )
        )
    }

    /**
     * Fills only small, simple, nearly planar boundary loops. Large openings,
     * doorways and non-planar borders are left untouched so missing surfaces
     * are never invented.
     */
    fun fillSmallHoles(
        mesh: TriangleMesh,
        maxHoleEdges: Int = 12,
        maxHoleDiameterMeters: Float = 0.25f,
        maxPlanarityDeviationMeters: Float = 0.02f
    ): HoleFillResult {
        val triCount = mesh.triangleCount
        val vertexCount = mesh.vertexCount
        if (triCount == 0 || vertexCount == 0) {
            return HoleFillResult(mesh, 0, 0, 0)
        }
        val p = mesh.positions
        val t = mesh.triangles
        val edgeCounts = HashMap<Long, Int>(triCount * 2)
        for (f in 0 until triCount) {
            val a = t[f * 3]; val b = t[f * 3 + 1]; val c = t[f * 3 + 2]
            addEdge(edgeCounts, a, b); addEdge(edgeCounts, b, c); addEdge(edgeCounts, c, a)
        }
        val next = IntArray(vertexCount) { -1 }
        val prev = IntArray(vertexCount) { -1 }
        val bad = BooleanArray(vertexCount)
        for (f in 0 until triCount) {
            val a = t[f * 3]; val b = t[f * 3 + 1]; val c = t[f * 3 + 2]
            for (e in 0 until 3) {
                val u = if (e == 0) a else if (e == 1) b else c
                val v = if (e == 0) b else if (e == 1) c else a
                if (edgeCount(edgeCounts, u, v) != 1) continue
                if (next[u] != -1 || prev[v] != -1) {
                    bad[u] = true; bad[v] = true
                } else {
                    next[u] = v; prev[v] = u
                }
            }
        }
        val visited = BooleanArray(vertexCount)
        val newCenters = ArrayList<Float>()
        val newTriangles = ArrayList<Int>()
        var holesDetected = 0
        var holesFilled = 0
        var trianglesAdded = 0
        for (start in 0 until vertexCount) {
            if (next[start] == -1 || visited[start] || bad[start]) continue
            val loop = ArrayList<Int>()
            var cur = start
            var valid = true
            while (true) {
                if (bad[cur] || visited[cur] || loop.size > vertexCount) { valid = false; break }
                visited[cur] = true
                loop.add(cur)
                val n = next[cur]
                if (n == -1) { valid = false; break }
                cur = n
                if (cur == start) break
            }
            if (!valid || loop.size < 3) continue
            holesDetected++
            if (loop.size > maxHoleEdges) continue
            var cx = 0f; var cy = 0f; var cz = 0f
            for (vi in loop) { cx += p[vi * 3]; cy += p[vi * 3 + 1]; cz += p[vi * 3 + 2] }
            val inv = 1f / loop.size
            cx *= inv; cy *= inv; cz *= inv
            // Newell normal for planarity and orientation.
            var nx = 0f; var ny = 0f; var nz = 0f
            for (i in loop.indices) {
                val a = loop[i] * 3
                val b = loop[(i + 1) % loop.size] * 3
                nx += (p[a + 1] - p[b + 1]) * (p[a + 2] + p[b + 2])
                ny += (p[a + 2] - p[b + 2]) * (p[a] + p[b])
                nz += (p[a] - p[b]) * (p[a + 1] + p[b + 1])
            }
            val nLen = sqrt(nx * nx + ny * ny + nz * nz)
            if (!(nLen > 1e-10f)) continue
            // Ignore degenerate pinholes: fanning a tiny sliver loop creates
            // needle triangles and a centre vertex almost on top of the rim.
            if (0.5f * nLen < 2e-4f) continue
            val nnx = nx / nLen; val nny = ny / nLen; val nnz = nz / nLen
            var planar = true
            for (vi in loop) {
                val dx = p[vi * 3] - cx; val dy = p[vi * 3 + 1] - cy; val dz = p[vi * 3 + 2] - cz
                val dev = abs(dx * nnx + dy * nny + dz * nnz)
                val radius = sqrt(dx * dx + dy * dy + dz * dz)
                if (dev > maxPlanarityDeviationMeters || radius > maxHoleDiameterMeters * 0.5f ||
                    radius < 0.015f
                ) {
                    planar = false
                    break
                }
            }
            if (!planar) continue
            val centerIndex = vertexCount + newCenters.size / 3
            newCenters.add(cx); newCenters.add(cy); newCenters.add(cz)
            for (i in loop.indices) {
                val a = loop[i]
                val b = loop[(i + 1) % loop.size]
                // Existing boundary edge runs a -> b; the new face must run b -> a.
                newTriangles.add(b); newTriangles.add(a); newTriangles.add(centerIndex)
                trianglesAdded++
            }
            holesFilled++
        }
        if (holesFilled == 0) {
            return HoleFillResult(mesh, holesDetected, 0, 0)
        }
        val addedVerts = newCenters.size / 3
        val totalVerts = vertexCount + addedVerts
        val outPos = FloatArray(totalVerts * 3)
        System.arraycopy(p, 0, outPos, 0, p.size)
        for (i in newCenters.indices) outPos[vertexCount * 3 + i] = newCenters[i]
        val outCol = FloatArray(totalVerts * 3) { 0.62f }
        val hasColors = mesh.colors.size >= vertexCount * 3
        if (hasColors) System.arraycopy(mesh.colors, 0, outCol, 0, vertexCount * 3)
        val outTri = IntArray(t.size + newTriangles.size)
        System.arraycopy(t, 0, outTri, 0, t.size)
        for (i in newTriangles.indices) outTri[t.size + i] = newTriangles[i]
        val out = TriangleMesh(outPos, outCol, outTri)
        out.computeNormals()
        return HoleFillResult(out, holesDetected, holesFilled, trianglesAdded)
    }

    /**
     * Removes whole connected components that lie almost completely outside
     * the measured room bounds (floor/ceiling limits and the outline expanded
     * by a safety margin). Components with most vertices inside the room are
     * never clipped, so furniture and doorway geometry stay intact.
     */
    fun pruneOutsideRoom(
        mesh: TriangleMesh,
        layout: SpaceLayout,
        marginHorizontalMeters: Float = 0.4f,
        marginVerticalMeters: Float = 0.35f,
        outdoor: Boolean = false,
        minOutsideFraction: Float = 0.75f
    ): PruneResult {
        val triCount = mesh.triangleCount
        val vertexCount = mesh.vertexCount
        val polygons = layout.rooms.map { it.outline }.filter { it.size >= 3 }
        if (triCount == 0 || vertexCount == 0 || polygons.isEmpty()) {
            return PruneResult(mesh, 0, 0)
        }
        val p = mesh.positions
        val t = mesh.triangles
        val floorLimit = layout.floorY - marginVerticalMeters
        val enforceCeiling = !outdoor && layout.hasCeiling
        val ceilingLimit = layout.ceilingY + marginVerticalMeters
        val inside = BooleanArray(vertexCount)
        for (i in 0 until vertexCount) {
            val x = p[i * 3]; val y = p[i * 3 + 1]; val z = p[i * 3 + 2]
            if (!x.isFinite() || !y.isFinite() || !z.isFinite()) continue
            if (y < floorLimit) continue
            if (enforceCeiling && y > ceilingLimit) continue
            var near = false
            for (poly in polygons) {
                if (pointInPolygon(x, z, poly) || distanceToPolygon(x, z, poly) <= marginHorizontalMeters) {
                    near = true
                    break
                }
            }
            inside[i] = near
        }
        val parent = IntArray(vertexCount) { it }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var cur = x
            while (parent[cur] != cur) {
                val n = parent[cur]; parent[cur] = r; cur = n
            }
            return r
        }
        for (f in 0 until triCount) {
            val ra = find(t[f * 3]); val rb = find(t[f * 3 + 1])
            if (ra != rb) parent[ra] = rb
            val rc = find(t[f * 3 + 2]); val rb2 = find(t[f * 3 + 1])
            if (rb2 != rc) parent[rc] = rb2
        }
        val totalInComp = HashMap<Int, Int>()
        val insideInComp = HashMap<Int, Int>()
        for (i in 0 until vertexCount) {
            val r = find(i)
            totalInComp[r] = (totalInComp[r] ?: 0) + 1
            if (inside[i]) insideInComp[r] = (insideInComp[r] ?: 0) + 1
        }
        val keepComp = HashMap<Int, Boolean>()
        for ((root, total) in totalInComp) {
            val inCount = insideInComp[root] ?: 0
            val outsideFraction = 1f - inCount.toFloat() / total.coerceAtLeast(1)
            keepComp[root] = outsideFraction < minOutsideFraction
        }
        var trianglesRemoved = 0
        val removedRoots = HashSet<Int>()
        val keepTri = BooleanArray(triCount)
        for (f in 0 until triCount) {
            val r = find(t[f * 3])
            val keep = keepComp[r] ?: true
            keepTri[f] = keep
            if (!keep) {
                trianglesRemoved++
                removedRoots.add(r)
            }
        }
        if (trianglesRemoved == 0) return PruneResult(mesh, 0, 0)
        val remap = IntArray(vertexCount) { -1 }
        var outVerts = 0
        var outTris = 0
        for (f in 0 until triCount) {
            if (!keepTri[f]) continue
            for (k in 0..2) {
                val vi = t[f * 3 + k]
                if (remap[vi] == -1) remap[vi] = outVerts++
            }
            outTris++
        }
        if (outTris == 0) {
            return PruneResult(
                TriangleMesh(FloatArray(0), FloatArray(0), IntArray(0)),
                removedRoots.size, trianglesRemoved
            )
        }
        val outPos = FloatArray(outVerts * 3)
        val outCol = FloatArray(outVerts * 3) { 0.62f }
        val hasColors = mesh.colors.size >= vertexCount * 3
        for (i in 0 until vertexCount) {
            val ni = remap[i]
            if (ni == -1) continue
            outPos[ni * 3] = p[i * 3]; outPos[ni * 3 + 1] = p[i * 3 + 1]; outPos[ni * 3 + 2] = p[i * 3 + 2]
            if (hasColors) {
                outCol[ni * 3] = mesh.colors[i * 3]
                outCol[ni * 3 + 1] = mesh.colors[i * 3 + 1]
                outCol[ni * 3 + 2] = mesh.colors[i * 3 + 2]
            }
        }
        val outTri = IntArray(outTris * 3)
        var w = 0
        for (f in 0 until triCount) {
            if (!keepTri[f]) continue
            outTri[w++] = remap[t[f * 3]]
            outTri[w++] = remap[t[f * 3 + 1]]
            outTri[w++] = remap[t[f * 3 + 2]]
        }
        val out = TriangleMesh(outPos, outCol, outTri)
        out.computeNormals()
        return PruneResult(out, removedRoots.size, trianglesRemoved)
    }

    /**
     * Removes floating geometry leaving only the main connected body and any
     * large secondary components. Unlike [clean] this considers components
     * relative to the total mesh size; kept components have at least
     * [minTriangles] and at least [minFraction] of all triangles.
     */
    fun keepMainComponents(mesh: TriangleMesh, minTriangles: Int = 80, minFraction: Float = 0.01f): TriangleMesh {
        val triCount = mesh.triangleCount
        if (triCount == 0) return mesh
        val threshold = maxOf(minTriangles, (triCount * minFraction).toInt())
        return clean(mesh, threshold)
    }

    private fun addEdge(map: HashMap<Long, Int>, a: Int, b: Int) {
        val key = edgeKey(a, b)
        map[key] = (map[key] ?: 0) + 1
    }

    private fun edgeCount(map: HashMap<Long, Int>, a: Int, b: Int): Int = map[edgeKey(a, b)] ?: 0

    private fun edgeKey(a: Int, b: Int): Long {
        val lo = if (a < b) a else b
        val hi = if (a < b) b else a
        return (lo.toLong() shl 32) or (hi.toLong() and 0xFFFFFFFFL)
    }

    private fun countKey(sorted: LongArray, key: Long): Int {
        var lo = 0; var hi = sorted.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (sorted[mid] < key) lo = mid + 1 else hi = mid
        }
        val first = lo
        hi = sorted.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (sorted[mid] <= key) lo = mid + 1 else hi = mid
        }
        return lo - first
    }

    private fun dist3(ax: Float, ay: Float, az: Float, bx: Float, by: Float, bz: Float): Float {
        val dx = ax - bx; val dy = ay - by; val dz = az - bz
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    private fun pointInPolygon(x: Float, z: Float, poly: List<Vec2>): Boolean {
        var inside = false
        var j = poly.size - 1
        for (i in poly.indices) {
            val xi = poly[i].x; val zi = poly[i].z
            val xj = poly[j].x; val zj = poly[j].z
            if (((zi > z) != (zj > z)) &&
                (x < (xj - xi) * (z - zi) / (zj - zi + 1e-12f) + xi)
            ) {
                inside = !inside
            }
            j = i
        }
        return inside
    }

    private fun distanceToPolygon(x: Float, z: Float, poly: List<Vec2>): Float {
        var best = Float.MAX_VALUE
        var j = poly.size - 1
        for (i in poly.indices) {
            val ax = poly[j].x; val az = poly[j].z
            val bx = poly[i].x; val bz = poly[i].z
            val dx = bx - ax; val dz = bz - az
            val len2 = dx * dx + dz * dz
            val t = if (len2 > 1e-12f) (((x - ax) * dx + (z - az) * dz) / len2).coerceIn(0f, 1f) else 0f
            val px = ax + dx * t; val pz = az + dz * t
            val d = hypot((x - px).toDouble(), (z - pz).toDouble()).toFloat()
            if (d < best) best = d
            j = i
        }
        return best
    }
}
