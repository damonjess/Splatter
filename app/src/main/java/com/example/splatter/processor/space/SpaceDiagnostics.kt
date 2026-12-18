package com.example.splatter.processor.space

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
