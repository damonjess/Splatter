package com.example.splatter.processor.room

import com.example.splatter.processor.mesh.TriangleMesh
import kotlin.math.abs

/**
 * Builds a clean, walk-in 3D room shell (floor + extruded walls) from the 2D
 * [RoomPlan]. The floor is triangulated with ear clipping so L-shaped and
 * other non-convex rooms come out filled correctly, and every floor outline
 * edge becomes a wall up to [RoomPlan.heightM].
 *
 * No ceiling is added, so from the orbit camera you can look down into the
 * room and see the plan-shaped floor and wall height.
 */
object RoomMeshBuilder {

    private const val FLOOR_R = 0.66f
    private const val FLOOR_G = 0.70f
    private const val FLOOR_B = 0.74f
    private const val WALL_R = 0.85f
    private const val WALL_G = 0.87f
    private const val WALL_B = 0.91f
    private const val WALL_ALT_R = 0.78f
    private const val WALL_ALT_G = 0.81f
    private const val WALL_ALT_B = 0.87f

    /**
     * @param floorDropM lowers the floor shell slightly below the measured
     *   floor so a photo mesh can sit on top without z-fighting.
     * @param wallOffsetOutwardM moves the shell outline away from the room
     *   centre for the same reason. A negative value moves it inward, behind
     *   the scanned wall surfaces when the room is viewed from outside. Both
     *   default to 0 so the plain measured shell keeps its exact coordinates.
     */
    fun build(
        plan: RoomPlan,
        floorDropM: Float = 0f,
        wallOffsetOutwardM: Float = 0f
    ): TriangleMesh? {
        if (!plan.isUsable) return null
        val positions = ArrayList<Float>()
        val colors = ArrayList<Float>()
        val triangles = ArrayList<Int>()
        val height = plan.heightM.coerceIn(0.5f, 8f)
        val floorY = plan.floorY - floorDropM
        val wallOut = wallOffsetOutwardM

        fun addVertex(x: Float, y: Float, z: Float, r: Float, g: Float, b: Float): Int {
            val index = positions.size / 3
            positions.add(x); positions.add(y); positions.add(z)
            colors.add(r); colors.add(g); colors.add(b)
            return index
        }

        for ((loopIndex, loop) in plan.floorLoops.withIndex()) {
            if (loop.size < 3) continue
            val ccw = polygonArea(loop) > 0f
            // Outward-offset copy of the outline so the shell can sit just
            // behind the photo mesh without changing its winding or shape.
            val shellPoints = if (wallOut != 0f) {
                offsetLoopOutward(loop, ccw, wallOut)
            } else loop

            val floorIndices = ArrayList<Int>(loop.size)
            for (p in shellPoints) {
                floorIndices.add(addVertex(p.x, floorY, p.z, FLOOR_R, FLOOR_G, FLOOR_B))
            }
            val tris = triangulate(loop)
            for (tri in tris) {
                val a = floorIndices[tri[0]]
                val b = floorIndices[tri[1]]
                val c = floorIndices[tri[2]]
                // Flip floor triangles so their normals point up (+Y).
                if (ccw) {
                    triangles.add(a); triangles.add(c); triangles.add(b)
                } else {
                    triangles.add(a); triangles.add(b); triangles.add(c)
                }
            }

            // Extruded walls along every outline edge.
            for (i in loop.indices) {
                val p = shellPoints[i]
                val q = shellPoints[(i + 1) % loop.size]
                val edgeLen = kotlin.math.hypot((q.x - p.x).toDouble(), (q.z - p.z).toDouble())
                if (edgeLen < 0.05) continue
                val alt = (i + loopIndex) % 2 == 1
                val wr = if (alt) WALL_ALT_R else WALL_R
                val wg = if (alt) WALL_ALT_G else WALL_G
                val wb = if (alt) WALL_ALT_B else WALL_B

                val b0 = addVertex(p.x, floorY, p.z, wr, wg, wb)
                val b1 = addVertex(q.x, floorY, q.z, wr, wg, wb)
                val t1 = addVertex(q.x, floorY + height, q.z, wr, wg, wb)
                val t0 = addVertex(p.x, floorY + height, p.z, wr, wg, wb)

                // Wall normals face inward for the room outline; GL renderer
                // and exported glTF are double-sided anyway.
                triangles.add(b0); triangles.add(b1); triangles.add(t1)
                triangles.add(b0); triangles.add(t1); triangles.add(t0)
            }
        }

        if (positions.isEmpty() || triangles.isEmpty()) return null
        val mesh = TriangleMesh(
            positions = positions.toFloatArray(),
            colors = colors.toFloatArray(),
            triangles = triangles.toIntArray()
        )
        mesh.computeNormals()
        return mesh
    }

    /** Moves every outline vertex [amount] away from the room interior. */
    private fun offsetLoopOutward(loop: List<Vec2>, ccw: Boolean, amount: Float): List<Vec2> {
        val n = loop.size
        return List(n) { i ->
            val p = loop[i]
            val prev = loop[(i - 1 + n) % n]
            val next = loop[(i + 1) % n]
            var nx = 0f
            var nz = 0f
            for ((a, b) in listOf(prev to p, p to next)) {
                val dx = b.x - a.x
                val dz = b.z - a.z
                val len = kotlin.math.hypot(dx.toDouble(), dz.toDouble()).toFloat()
                if (len < 1e-5f) continue
                // Left-hand normal is (-dz, dx); outward depends on winding.
                nx += (if (ccw) dz else -dz) / len
                nz += (if (ccw) -dx else dx) / len
            }
            val len = kotlin.math.hypot(nx.toDouble(), nz.toDouble()).toFloat()
            if (len < 1e-5f) p
            else Vec2(p.x + nx / len * amount, p.z + nz / len * amount)
        }
    }

    /** Ear-clipping triangulation of a simple 2D polygon. Returns index triples into [poly]. */
    fun triangulate(poly: List<Vec2>): List<IntArray> {
        val n = poly.size
        if (n < 3) return emptyList()
        val indices = ArrayList<Int>(n)
        val ccw = polygonArea(poly) > 0f
        if (ccw) {
            for (i in 0 until n) indices.add(i)
        } else {
            for (i in 0 until n) indices.add(n - 1 - i)
        }
        val out = ArrayList<IntArray>(n - 2)
        var guard = 0
        while (indices.size > 3 && guard++ < n * n * 2) {
            var earFound = false
            for (i in indices.indices) {
                val iPrev = indices[(i - 1 + indices.size) % indices.size]
                val iCur = indices[i]
                val iNext = indices[(i + 1) % indices.size]
                val a = poly[iPrev]
                val b = poly[iCur]
                val c = poly[iNext]
                val cross = (b.x - a.x) * (c.z - b.z) - (b.z - a.z) * (c.x - b.x)
                if (cross <= 1e-7f) continue // reflex or collinear
                var contains = false
                for (j in indices) {
                    if (j == iPrev || j == iCur || j == iNext) continue
                    if (pointInTriangle(poly[j], a, b, c)) {
                        contains = true
                        break
                    }
                }
                if (contains) continue
                out.add(intArrayOf(iPrev, iCur, iNext))
                indices.removeAt(i)
                earFound = true
                break
            }
            if (!earFound) {
                // Degenerate/self-touching corner: fall back to a fan over the
                // remaining vertices so the room still gets a floor.
                for (i in 1 until indices.size - 1) {
                    out.add(intArrayOf(indices[0], indices[i], indices[i + 1]))
                }
                return out
            }
        }
        if (indices.size == 3) {
            out.add(intArrayOf(indices[0], indices[1], indices[2]))
        }
        return out
    }

    private fun pointInTriangle(p: Vec2, a: Vec2, b: Vec2, c: Vec2): Boolean {
        val d1 = sign(p, a, b)
        val d2 = sign(p, b, c)
        val d3 = sign(p, c, a)
        val hasNeg = (d1 < -1e-7f) || (d2 < -1e-7f) || (d3 < -1e-7f)
        val hasPos = (d1 > 1e-7f) || (d2 > 1e-7f) || (d3 > 1e-7f)
        return !(hasNeg && hasPos)
    }

    private fun sign(p: Vec2, a: Vec2, b: Vec2): Float =
        (p.x - b.x) * (a.z - b.z) - (a.x - b.x) * (p.z - b.z)

    private fun polygonArea(poly: List<Vec2>): Float {
        var sum = 0f
        for (i in poly.indices) {
            val a = poly[i]
            val b = poly[(i + 1) % poly.size]
            sum += a.x * b.z - b.x * a.z
        }
        return 0.5f * sum
    }
}
