package com.example.splatter.processor.room

import com.example.splatter.processor.mesh.TriangleMesh
import kotlin.math.abs
import kotlin.math.sqrt

/** Result of building the 3D Room Map model. */
data class RoomSceneMesh(
    val mesh: TriangleMesh,
    /** Scanned photo triangles kept; 0 means only the measured white shell exists. */
    val photoTriangles: Int
)

/**
 * Builds the 3D Room Map model: the clean measured room shell plus the
 * photo-coloured depth mesh of everything captured inside the room — sink,
 * toilet, cabinets, furniture, floor and walls.
 *
 * The shell floor is lowered and the shell walls are inset slightly behind
 * the scanned surfaces, then dimmed when photo geometry exists, so unscanned
 * gaps read as missing data instead of a bright white box. Horizontal ceiling
 * triangles are removed so the room stays open from above (the "dollhouse"
 * cutout), and only geometry more than 0.45 m outside the measured plan is
 * dropped, so stray depth fragments are trimmed without cutting furniture.
 *
 * Pure Kotlin — no Android dependencies.
 */
object RoomSceneMeshBuilder {
    /** Marker file written after a room map has been rebuilt with contents. */
    const val SCENE_MARKER = "room_scene_v2"
    const val MARKER_PHOTO = "photo"
    const val MARKER_SHELL = "shell"

    private const val SHELL_FLOOR_DROP_M = 0.035f
    // Negative: the shell walls sit slightly INSIDE the measured outline so
    // the photo mesh walls are in front of them from an outside orbit camera.
    private const val SHELL_WALL_OUT_M = -0.06f
    private const val HORIZONTAL_MARGIN_M = 0.45f
    private const val FLOOR_MARGIN_M = 0.30f
    private const val TOP_MARGIN_M = 0.25f
    private const val CEILING_NORMAL_RATIO = 0.55f

    /**
     * Returns the measured room shell with [scanned] (a photo-coloured mesh
     * from the captured RGB-D frames) inside it. If the scan mesh is null or
     * has no triangles inside the room, the plain shell is returned.
     */
    fun build(plan: RoomPlan, scanned: TriangleMesh?): TriangleMesh? =
        buildScene(plan, scanned)?.mesh

    /**
     * Like [build], but also reports how many photo triangles were kept so
     * callers can tell a photo-textured room from a shell-only fallback.
     */
    fun buildScene(plan: RoomPlan, scanned: TriangleMesh?): RoomSceneMesh? {
        if (!plan.isUsable) return null
        val shell = RoomMeshBuilder.build(
            plan,
            floorDropM = SHELL_FLOOR_DROP_M,
            wallOffsetOutwardM = SHELL_WALL_OUT_M
        ) ?: return null
        if (scanned == null || scanned.triangleCount == 0 || scanned.vertexCount == 0) {
            return RoomSceneMesh(shell, photoTriangles = 0)
        }
        val scene = combineShellWithScan(plan, shell, scanned) ?: return RoomSceneMesh(shell, 0)
        return scene
    }

    /**
     * Filters the scanned mesh and writes it together with [shell] in one
     * pass, keeping memory use close to the size of the final mesh.
     */
    private fun combineShellWithScan(
        plan: RoomPlan,
        shell: TriangleMesh,
        scanned: TriangleMesh
    ): RoomSceneMesh? {
        val floorY = plan.floorY
        val height = plan.heightM.coerceIn(0.5f, 8f)
        val yMin = floorY - FLOOR_MARGIN_M
        val yMax = floorY + height + TOP_MARGIN_M
        val ceilingBandStart = floorY + height * 0.8f

        // Very generous horizontal bounds around the measured room: a room
        // scan can only contain real captured surfaces, and partial floor
        // tracking must not cut walls or furniture out of the photo mesh.
        var minX = Float.MAX_VALUE
        var minZ = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxZ = -Float.MAX_VALUE
        for (loop in plan.floorLoops) {
            for (p in loop) {
                if (p.x < minX) minX = p.x
                if (p.x > maxX) maxX = p.x
                if (p.z < minZ) minZ = p.z
                if (p.z > maxZ) maxZ = p.z
            }
        }
        for (wall in plan.walls) {
            if (wall.x1 < minX) minX = wall.x1
            if (wall.x2 < minX) minX = wall.x2
            if (wall.x1 > maxX) maxX = wall.x1
            if (wall.x2 > maxX) maxX = wall.x2
            if (wall.z1 < minZ) minZ = wall.z1
            if (wall.z2 < minZ) minZ = wall.z2
            if (wall.z1 > maxZ) maxZ = wall.z1
            if (wall.z2 > maxZ) maxZ = wall.z2
        }
        if (minX > maxX || minZ > maxZ) return null
        minX -= HORIZONTAL_MARGIN_M
        maxX += HORIZONTAL_MARGIN_M
        minZ -= HORIZONTAL_MARGIN_M
        maxZ += HORIZONTAL_MARGIN_M

        val p = scanned.positions
        val c = scanned.colors
        val t = scanned.triangles
        val vertexCount = scanned.vertexCount
        val triCount = scanned.triangleCount
        val keep = BooleanArray(triCount)
        var kept = 0
        for (f in 0 until triCount) {
            val va = t[f * 3]
            val vb = t[f * 3 + 1]
            val vc = t[f * 3 + 2]
            if (va !in 0 until vertexCount || vb !in 0 until vertexCount || vc !in 0 until vertexCount) {
                continue
            }
            val ia = va * 3
            val ib = vb * 3
            val ic = vc * 3
            if (ia + 2 >= p.size || ib + 2 >= p.size || ic + 2 >= p.size) continue
            val cx = (p[ia] + p[ib] + p[ic]) / 3f
            val cy = (p[ia + 1] + p[ib + 1] + p[ic + 1]) / 3f
            val cz = (p[ia + 2] + p[ib + 2] + p[ic + 2]) / 3f
            if (cy < yMin || cy > yMax) continue
            if (cx < minX || cx > maxX || cz < minZ || cz > maxZ) continue

            val e1x = p[ib] - p[ia]; val e1y = p[ib + 1] - p[ia + 1]; val e1z = p[ib + 2] - p[ia + 2]
            val e2x = p[ic] - p[ia]; val e2y = p[ic + 1] - p[ia + 1]; val e2z = p[ic + 2] - p[ia + 2]
            val nx = e1y * e2z - e1z * e2y
            val ny = e1z * e2x - e1x * e2z
            val nz = e1x * e2y - e1y * e2x
            val len = sqrt(nx * nx + ny * ny + nz * nz)
            if (len > 1e-9f && abs(ny) / len > CEILING_NORMAL_RATIO && cy > ceilingBandStart) {
                continue
            }
            keep[f] = true
            kept++
        }
        if (kept == 0) return null

        val shellVertexCount = shell.vertexCount
        val shellTriangles = shell.triangles
        val outTriangles = IntArray(shellTriangles.size + kept * 3)
        System.arraycopy(shellTriangles, 0, outTriangles, 0, shellTriangles.size)

        // Remap the kept scan vertices straight to their final index
        // (shell vertices first) so the final arrays are allocated only once.
        val remap = IntArray(vertexCount) { -1 }
        var usedScanVertices = 0
        var outIndex = shellTriangles.size
        for (f in 0 until triCount) {
            if (!keep[f]) continue
            for (k in 0..2) {
                val old = t[f * 3 + k]
                var mapped = remap[old]
                if (mapped == -1) {
                    mapped = shellVertexCount + usedScanVertices
                    remap[old] = mapped
                    usedScanVertices++
                }
                outTriangles[outIndex++] = mapped
            }
        }

        val totalVertices = shellVertexCount + usedScanVertices
        val outPositions = FloatArray(totalVertices * 3)
        val outColors = FloatArray(totalVertices * 3) { 0.75f }
        val shellPositions = shell.positions
        val shellColors = shell.colors
        System.arraycopy(
            shellPositions, 0, outPositions, 0,
            minOf(shellPositions.size, shellVertexCount * 3)
        )
        System.arraycopy(
            shellColors, 0, outColors, 0,
            minOf(shellColors.size, shellVertexCount * 3)
        )

        // With photo geometry present, dim the measured shell so unscanned
        // gaps read as missing scan data (dark) instead of a bright white box
        // that hides the photo-textured room.
        for (i in 0 until minOf(shellVertexCount * 3, outColors.size)) {
            outColors[i] *= 0.10f
        }

        val hasColors = c.size >= vertexCount * 3
        for (old in 0 until vertexCount) {
            val mapped = remap[old]
            if (mapped == -1) continue
            outPositions[mapped * 3] = p[old * 3]
            outPositions[mapped * 3 + 1] = p[old * 3 + 1]
            outPositions[mapped * 3 + 2] = p[old * 3 + 2]
            if (hasColors) {
                outColors[mapped * 3] = c[old * 3]
                outColors[mapped * 3 + 1] = c[old * 3 + 1]
                outColors[mapped * 3 + 2] = c[old * 3 + 2]
            }
        }

        val mesh = TriangleMesh(outPositions, outColors, outTriangles)
        mesh.computeNormals()
        return RoomSceneMesh(mesh, photoTriangles = kept)
    }
}
