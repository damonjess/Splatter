package com.example.splatter.processor.space

import com.example.splatter.processor.mesh.TriangleMesh
import kotlin.math.sqrt

/**
 * Final geometry clean-up for a fused Space mesh. Removes invalid and
 * degenerate triangles, duplicate faces (including opposite winding duplicates
 * from overlapping depth frames), and small disconnected islands. Pure Kotlin.
 */
object SpaceMeshCleaner {

    fun clean(mesh: TriangleMesh, minComponentTriangles: Int = 24): TriangleMesh {
        val vertexCount = mesh.vertexCount
        val triCount = mesh.triangleCount
        if (vertexCount == 0 || triCount == 0) {
            return TriangleMesh(FloatArray(0), FloatArray(0), IntArray(0))
        }
        val p = mesh.positions
        val t = mesh.triangles

        // ---- reject invalid / degenerate / duplicate faces ----
        val keep = BooleanArray(triCount)
        val canDedup = vertexCount < (1 shl 21)
        val seen = if (canDedup) HashSet<Long>(triCount * 2) else null
        var keptCount = 0
        for (f in 0 until triCount) {
            val ia = t[f * 3]; val ib = t[f * 3 + 1]; val ic = t[f * 3 + 2]
            if (ia !in 0 until vertexCount || ib !in 0 until vertexCount || ic !in 0 until vertexCount) continue
            if (ia == ib || ib == ic || ia == ic) continue
            val ax = p[ia * 3]; val ay = p[ia * 3 + 1]; val az = p[ia * 3 + 2]
            val bx = p[ib * 3]; val by = p[ib * 3 + 1]; val bz = p[ib * 3 + 2]
            val cx = p[ic * 3]; val cy = p[ic * 3 + 1]; val cz = p[ic * 3 + 2]
            val e1x = bx - ax; val e1y = by - ay; val e1z = bz - az
            val e2x = cx - ax; val e2y = cy - ay; val e2z = cz - az
            val nx = e1y * e2z - e1z * e2y
            val ny = e1z * e2x - e1x * e2z
            val nz = e1x * e2y - e1y * e2x
            val area2 = sqrt(nx * nx + ny * ny + nz * nz)
            if (!area2.isFinite() || area2 < 1e-10f) continue
            if (seen != null) {
                var a = ia; var b = ib; var c = ic
                if (a > b) { val s = a; a = b; b = s }
                if (b > c) { val s = b; b = c; c = s }
                if (a > b) { val s = a; a = b; b = s }
                val key = a.toLong() or (b.toLong() shl 21) or (c.toLong() shl 42)
                if (!seen.add(key)) continue
            }
            keep[f] = true
            keptCount++
        }
        if (keptCount == 0) {
            return TriangleMesh(FloatArray(0), FloatArray(0), IntArray(0))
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
        val minComp = minComponentTriangles.coerceAtLeast(1)

        // ---- remap kept vertices ----
        val remap = IntArray(vertexCount) { -1 }
        var outVerts = 0
        var outTris = 0
        for (f in 0 until triCount) {
            if (!keep[f]) continue
            if ((compTris[find(t[f * 3])] ?: 0) < minComp) continue
            for (k in 0..2) {
                val vi = t[f * 3 + k]
                if (remap[vi] == -1) remap[vi] = outVerts++
            }
            outTris++
        }
        if (outTris == 0) {
            return TriangleMesh(FloatArray(0), FloatArray(0), IntArray(0))
        }
        val outPositions = FloatArray(outVerts * 3)
        val outColors = FloatArray(outVerts * 3) { 0.62f }
        val outNormals = FloatArray(outVerts * 3)
        val hasColors = mesh.colors.size >= vertexCount * 3
        val hasNormals = mesh.normals.size >= vertexCount * 3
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
            if (hasNormals) {
                outNormals[ni * 3] = mesh.normals[i * 3]
                outNormals[ni * 3 + 1] = mesh.normals[i * 3 + 1]
                outNormals[ni * 3 + 2] = mesh.normals[i * 3 + 2]
            }
        }
        val outTriangles = IntArray(outTris * 3)
        var w = 0
        for (f in 0 until triCount) {
            if (!keep[f]) continue
            if ((compTris[find(t[f * 3])] ?: 0) < minComp) continue
            outTriangles[w++] = remap[t[f * 3]]
            outTriangles[w++] = remap[t[f * 3 + 1]]
            outTriangles[w++] = remap[t[f * 3 + 2]]
        }
        val out = TriangleMesh(outPositions, outColors, outTriangles, outNormals)
        out.computeNormals()
        return out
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
}
