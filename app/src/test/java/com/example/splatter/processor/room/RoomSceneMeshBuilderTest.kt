package com.example.splatter.processor.room

import com.example.splatter.processor.mesh.TriangleMesh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomSceneMeshBuilderTest {

    private fun floorPlane(): CapturedPlane {
        val pose = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val hx = 2.5f
        val hz = 1.5f
        val poly = floatArrayOf(-hx, -hz, hx, -hz, hx, hz, -hx, hz)
        return CapturedPlane("floor", PlaneKind.FLOOR, pose, hx * 2f, hz * 2f, poly)
    }

    private fun wallPlane(x1: Float, z1: Float, x2: Float, z2: Float, height: Float = 2.5f): CapturedPlane {
        val dx = x2 - x1
        val dz = z2 - z1
        val len = kotlin.math.hypot(dx.toDouble(), dz.toDouble()).toFloat()
        val ux = dx / len
        val uz = dz / len
        val pose = floatArrayOf(
            ux, 0f, uz, 0f,
            uz, 0f, -ux, 0f,
            0f, 1f, 0f, 0f,
            (x1 + x2) * 0.5f, 0f, (z1 + z2) * 0.5f, 1f
        )
        val h = len * 0.5f
        val poly = floatArrayOf(-h, 0f, h, 0f, h, height, -h, height)
        return CapturedPlane("wall_${x1}_${z1}", PlaneKind.WALL, pose, len, height, poly)
    }

    private fun roomPlan(): RoomPlan {
        val planes = listOf(
            floorPlane(),
            wallPlane(-2.5f, -1.5f, 2.5f, -1.5f),
            wallPlane(2.5f, -1.5f, 2.5f, 1.5f),
            wallPlane(2.5f, 1.5f, -2.5f, 1.5f),
            wallPlane(-2.5f, 1.5f, -2.5f, -1.5f)
        )
        return RoomPlanBuilder.build(planes)
    }

    private fun triangle(
        positions: ArrayList<Float>,
        colors: ArrayList<Float>,
        triangles: ArrayList<Int>,
        a: FloatArray,
        b: FloatArray,
        c: FloatArray,
        color: FloatArray
    ) {
        val base = positions.size / 3
        for (p in listOf(a, b, c)) {
            positions.add(p[0]); positions.add(p[1]); positions.add(p[2])
            colors.add(color[0]); colors.add(color[1]); colors.add(color[2])
        }
        triangles.add(base); triangles.add(base + 1); triangles.add(base + 2)
    }

    @Test
    fun measuredShellIsKeptWhenThereIsNoScannedMesh() {
        val plan = roomPlan()
        val plain = RoomMeshBuilder.build(plan)
        val result = RoomSceneMeshBuilder.buildScene(plan, null)
        assertNotNull(plain)
        assertNotNull(result)
        assertEquals(10, plain!!.triangleCount)
        assertEquals(plain.triangleCount, result!!.mesh.triangleCount)
        assertEquals("shell-only result reports no photo triangles", 0, result.photoTriangles)
        assertEquals(plain.triangleCount, RoomSceneMeshBuilder.build(plan, null)!!.triangleCount)
    }

    @Test
    fun roomContentsInsideTheRoomAreAddedAndCeilingAndOutsideNoiseAreDropped() {
        val plan = roomPlan()
        val positions = ArrayList<Float>()
        val colors = ArrayList<Float>()
        val triangles = ArrayList<Int>()

        // 1. Coloured triangle inside the room at furniture height (keep).
        triangle(
            positions, colors, triangles,
            floatArrayOf(-0.5f, 0.5f, -0.3f),
            floatArrayOf(0.1f, 0.9f, -0.3f),
            floatArrayOf(-0.2f, 1.0f, 0.2f),
            floatArrayOf(1f, 0.1f, 0.1f)
        )
        // 2. Same spot but outside the room bounds (drop).
        triangle(
            positions, colors, triangles,
            floatArrayOf(10f, 0.5f, 0f),
            floatArrayOf(11f, 0.5f, 0f),
            floatArrayOf(10f, 1.5f, 0f),
            floatArrayOf(0f, 1f, 0f)
        )
        // 3. Horizontal ceiling triangle at room height (drop).
        triangle(
            positions, colors, triangles,
            floatArrayOf(-0.5f, 2.5f, -0.5f),
            floatArrayOf(0.5f, 2.5f, -0.5f),
            floatArrayOf(0.5f, 2.5f, 0.5f),
            floatArrayOf(0.1f, 0.1f, 1f)
        )
        val scanned = TriangleMesh(positions.toFloatArray(), colors.toFloatArray(), triangles.toIntArray())

        val result = RoomSceneMeshBuilder.buildScene(plan, scanned)
        assertNotNull(result)
        val scene = result!!.mesh
        // 10 shell triangles + the one scanned interior triangle.
        assertEquals(11, scene.triangleCount)
        assertEquals(1, result.photoTriangles)

        var redVertices = 0
        for (i in 0 until scene.vertexCount) {
            val r = scene.colors[i * 3]
            val g = scene.colors[i * 3 + 1]
            if (r > 0.9f && g < 0.2f) redVertices++
        }
        assertEquals(3, redVertices)

        val bb = scene.boundingBox()
        assertTrue("outside scan triangle should be dropped", bb[3] < 4f && bb[5] < 3f)
    }

    @Test
    fun shellSitsBehindScannedSurfacesToAvoidOverlap() {
        val plan = roomPlan()
        val scene = RoomSceneMeshBuilder.build(plan, null)!!
        val bb = scene.boundingBox()
        // Shell floor is lowered so the photo floor sits above it, and the
        // shell walls are inset so the photo walls show from an outside view.
        assertTrue(bb[1] < plan.floorY - 0.01f)
        assertTrue(bb[0] > -2.5f && bb[0] < -2.3f)
        assertTrue(bb[3] < 2.5f && bb[3] > 2.3f)
    }

    @Test
    fun furnitureJustOutsideAPartlyTrackedFloorIsKeptInThePhotoRoom() {
        // Floor plane only covers a 2 x 1.2 m patch; the real room and its
        // furniture extend past it. The photo mesh must not be clipped away.
        val pose = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val partialFloor = CapturedPlane(
            "floor",
            PlaneKind.FLOOR,
            pose,
            2f,
            1.2f,
            floatArrayOf(-1f, -0.6f, 1f, -0.6f, 1f, 0.6f, -1f, 0.6f)
        )
        val plan = RoomPlanBuilder.build(listOf(partialFloor))
        assertTrue(plan.isUsable)

        val positions = ArrayList<Float>()
        val colors = ArrayList<Float>()
        val triangles = ArrayList<Int>()
        // Furniture about 0.2-0.35 m outside the tracked floor outline, still
        // inside the small margin kept around the measured plan.
        triangle(
            positions, colors, triangles,
            floatArrayOf(1.2f, 0.5f, -0.2f),
            floatArrayOf(1.35f, 0.5f, -0.2f),
            floatArrayOf(1.28f, 1.0f, 0.2f),
            floatArrayOf(0.2f, 0.4f, 0.9f)
        )
        val scanned = TriangleMesh(positions.toFloatArray(), colors.toFloatArray(), triangles.toIntArray())

        val result = RoomSceneMeshBuilder.buildScene(plan, scanned)
        assertNotNull(result)
        assertEquals(1, result!!.photoTriangles)
        assertEquals(11, result.mesh.triangleCount)
    }
}
