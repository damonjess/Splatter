package com.example.splatter.processor.room

import com.example.splatter.model.SplatPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomPlanBuilderTest {

    /** Horizontal floor plane at world y = [y], posed at identity + translation. */
    private fun floorPlane(
        halfX: Float = 2.5f,
        halfZ: Float = 1.5f,
        y: Float = 0f,
        id: String = "floor"
    ): CapturedPlane {
        val pose = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, y, 0f, 1f
        )
        val poly = floatArrayOf(-halfX, -halfZ, halfX, -halfZ, halfX, halfZ, -halfX, halfZ)
        return CapturedPlane(id, PlaneKind.FLOOR, pose, halfX * 2f, halfZ * 2f, poly)
    }

    /** Vertical wall plane whose footprint runs from (x1,z1) to (x2,z2), floor y=0. */
    private fun wallPlane(
        x1: Float, z1: Float, x2: Float, z2: Float,
        height: Float = 2.5f,
        floorY: Float = 0f,
        id: String = "wall"
    ): CapturedPlane {
        val dx = x2 - x1
        val dz = z2 - z1
        val len = kotlin.math.hypot(dx.toDouble(), dz.toDouble()).toFloat()
        val ux = dx / len
        val uz = dz / len
        // local X -> along wall, local Z -> world up, local Y -> Z x X
        val pose = floatArrayOf(
            ux, 0f, uz, 0f,
            uz, 0f, -ux, 0f,
            0f, 1f, 0f, 0f,
            (x1 + x2) * 0.5f, floorY, (z1 + z2) * 0.5f, 1f
        )
        val h = len * 0.5f
        val poly = floatArrayOf(-h, 0f, h, 0f, h, height, -h, height)
        return CapturedPlane(id, PlaneKind.WALL, pose, len, height, poly)
    }

    private fun rectangleRoomPlanes(): List<CapturedPlane> = listOf(
        floorPlane(),
        wallPlane(-2.5f, -1.5f, 2.5f, -1.5f, id = "north"),
        wallPlane(2.5f, -1.5f, 2.5f, 1.5f, id = "east"),
        wallPlane(2.5f, 1.5f, -2.5f, 1.5f, id = "south"),
        wallPlane(-2.5f, 1.5f, -2.5f, -1.5f, id = "west")
    )

    @Test
    fun rectangularRoomGetsMeasuredFloorPlanAndWalls() {
        val plan = RoomPlanBuilder.build(rectangleRoomPlanes())

        assertTrue("plan should be usable", plan.isUsable)
        assertEquals(1, plan.floorLoops.size)
        assertEquals(15f, plan.floorAreaM2, 0.6f)
        assertEquals(5f, plan.widthM, 0.25f)
        assertEquals(3f, plan.depthM, 0.25f)
        assertEquals(2.5f, plan.heightM, 0.05f)
        assertEquals(1, plan.floorPlaneCount)
        assertEquals(4, plan.wallPlaneCount)
        assertFalse(plan.usedPointFallback)
        assertEquals(4, plan.walls.size)
        assertTrue(plan.walls.all { it.fromPlane })
        assertEquals(16f, plan.totalWallLengthM, 1.2f)

        val outline = plan.floorLoops.first()
        assertEquals(4, outline.size)
        assertEquals(15f, kotlin.math.abs(RoomPlanBuilder.polygonArea(outline)), 0.9f)
    }

    @Test
    fun floorOnlyFallsBackToOutlineWallsAndDefaultHeight() {
        val plan = RoomPlanBuilder.build(listOf(floorPlane()))

        assertTrue(plan.isUsable)
        assertEquals(4, plan.walls.size)
        assertTrue(plan.walls.none { it.fromPlane })
        assertEquals(2.4f, plan.heightM, 0.01f)
        assertTrue(plan.totalWallLengthM > 14f)
    }

    @Test
    fun lShapedFloorIsRasterisedAndTriangulatedWithoutFillingTheNotch() {
        // L shape: 4x4 square minus a 2x2 corner = 12 m².
        val lPose = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            -2f, 0f, -2f, 1f
        )
        val poly = floatArrayOf(
            -2f, -2f, 2f, -2f, 2f, 0f, 0f, 0f, 0f, 2f, -2f, 2f
        )
        val plan = RoomPlanBuilder.build(
            listOf(CapturedPlane("l-floor", PlaneKind.FLOOR, lPose, 4f, 4f, poly))
        )
        assertTrue(plan.isUsable)
        assertEquals(12f, plan.floorAreaM2, 0.8f)
        assertEquals(4f, plan.widthM, 0.25f)
        assertEquals(4f, plan.depthM, 0.25f)

        val outline = plan.floorLoops.first()
        assertEquals(12f, kotlin.math.abs(RoomPlanBuilder.polygonArea(outline)), 2.0f)

        val mesh = RoomMeshBuilder.build(plan)
        assertNotNull(mesh)
        // L shape triangulates to 4 floor triangles + 6 edges * 2 wall triangles.
        assertEquals(4 + 6 * 2, mesh!!.triangleCount)
        assertTrue(mesh.vertexCount >= 6 + 6 * 4)
    }

    @Test
    fun floorCanBeRecoveredFromDepthPointsWhenNoFloorPlaneWasTracked() {
        val points = ArrayList<SplatPoint>()
        var x = 0f
        while (x <= 2.0f) {
            var z = 0f
            while (z <= 1.0f) {
                points.add(SplatPoint(x, -1.2f, z, 0.7f, 0.7f, 0.7f))
                z += 0.08f
            }
            x += 0.08f
        }
        val plan = RoomPlanBuilder.build(emptyList(), points)

        assertTrue(plan.isUsable)
        assertTrue(plan.usedPointFallback)
        assertEquals(-1.2f, plan.floorY, 0.05f)
        assertTrue("area=${plan.floorAreaM2}", plan.floorAreaM2 in 1.2f..2.8f)
        assertEquals(2.0f, plan.widthM, 0.35f)
        assertEquals(1.0f, plan.depthM, 0.35f)
        assertTrue(plan.pointCloudFloorCells > 20)
        assertTrue(RoomMeshBuilder.build(plan)!!.triangleCount > 0)
    }

    @Test
    fun roomFootprintComesFromDepthGeometryInsteadOfOverextendedFloorPlanes() {
        // ARCore floor plane is far too large and a bed top is also reported
        // as an upward plane. The captured 3D points cover a 4 x 3 m room with
        // walls, so the plan must measure that room, not the planes.
        val hugePose = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val hugeFloor = CapturedPlane(
            "huge-floor", PlaneKind.FLOOR, hugePose,
            14f, 10f,
            floatArrayOf(-7f, -5f, 7f, -5f, 7f, 5f, -7f, 5f)
        )
        val bedPose = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            1.5f, 0.5f, 1.5f, 1f
        )
        val bedTop = CapturedPlane(
            "bed-top", PlaneKind.FLOOR, bedPose,
            2f, 2f,
            floatArrayOf(-1f, -1f, 1f, -1f, 1f, 1f, -1f, 1f)
        )

        val points = ArrayList<SplatPoint>()
        // Floor and ceiling points at 0.1 m spacing.
        var x = 0f
        while (x <= 4f) {
            var z = 0f
            while (z <= 3f) {
                points.add(SplatPoint(x, 0f, z, 0.5f, 0.5f, 0.5f))
                points.add(SplatPoint(x, 2.4f, z, 0.8f, 0.8f, 0.8f))
                z += 0.1f
            }
            x += 0.1f
        }
        // Walls on the 4 x 3 m outline, from 0.2 m to 2.2 m height.
        fun addWall(ax: Float, az: Float, bx: Float, bz: Float) {
            val steps = kotlin.math.max(1f, kotlin.math.abs((bx - ax) + (bz - az)) / 0.1f).toInt()
            for (i in 0..steps) {
                val t = i / steps.toFloat()
                val px = ax + (bx - ax) * t
                val pz = az + (bz - az) * t
                var y = 0.2f
                while (y <= 2.2f) {
                    points.add(SplatPoint(px, y, pz, 0.9f, 0.9f, 0.9f))
                    y += 0.05f
                }
            }
        }
        addWall(0f, 0f, 4f, 0f)
        addWall(4f, 0f, 4f, 3f)
        addWall(4f, 3f, 0f, 3f)
        addWall(0f, 3f, 0f, 0f)

        val plan = RoomPlanBuilder.build(listOf(hugeFloor, bedTop), points)

        assertTrue("plan should be usable", plan.isUsable)
        assertTrue(plan.usedPointFallback)
        assertEquals(12f, plan.floorAreaM2, 1.2f)
        assertEquals(4f, plan.widthM, 0.35f)
        assertEquals(3f, plan.depthM, 0.35f)
        assertEquals(0f, plan.floorY, 0.1f)
        assertEquals(2.4f, plan.heightM, 0.25f)
        assertTrue(plan.walls.none { it.fromPlane })
        assertEquals(4, plan.walls.size)
    }

    @Test
    fun textAndSvgRoundTrip() {
        val plan = RoomPlanBuilder.build(rectangleRoomPlanes())
        val restored = RoomPlan.fromText(plan.toText())
        assertNotNull(restored)
        restored!!
        assertEquals(plan.floorAreaM2, restored.floorAreaM2, 0.001f)
        assertEquals(plan.widthM, restored.widthM, 0.001f)
        assertEquals(plan.depthM, restored.depthM, 0.001f)
        assertEquals(plan.heightM, restored.heightM, 0.001f)
        assertEquals(plan.floorPlaneCount, restored.floorPlaneCount)
        assertEquals(plan.wallPlaneCount, restored.wallPlaneCount)
        assertEquals(plan.floorLoops.size, restored.floorLoops.size)
        assertEquals(plan.floorLoops.first().size, restored.floorLoops.first().size)
        assertEquals(plan.walls.size, restored.walls.size)
        assertEquals(plan.walls.first().fromPlane, restored.walls.first().fromPlane)

        val svg = plan.toSvg("Living & Kitchen <Upstairs>")
        assertTrue(svg.startsWith("<?xml"))
        assertTrue(svg.contains("<polygon"))
        assertTrue(svg.contains("Living &amp; Kitchen &lt;Upstairs&gt;"))
        assertTrue(svg.contains("15.0 m²"))
        assertTrue(svg.contains("</svg>"))
    }

    @Test
    fun planeFileRoundTripsSnapshot() {
        val planes = rectangleRoomPlanes()
        val text = RoomPlaneFile.encode(planes)
        val decoded = RoomPlaneFile.decode(text)
        assertEquals(planes.size, decoded.size)
        assertEquals(PlaneKind.FLOOR, decoded[0].kind)
        assertEquals(PlaneKind.WALL, decoded[1].kind)
        assertEquals(planes[0].pose[13], decoded[0].pose[13], 1e-4f)
        assertEquals(planes[0].polygon.size, decoded[0].polygon.size)
        assertEquals(planes[1].pose[0], decoded[1].pose[0], 1e-4f)
        assertEquals(planes[1].polygon[3], decoded[1].polygon[3], 1e-4f)
    }
}
