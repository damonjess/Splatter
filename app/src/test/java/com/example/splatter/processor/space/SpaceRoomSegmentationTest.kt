package com.example.splatter.processor.space

import com.example.splatter.model.SpaceScanType
import com.example.splatter.processor.mesh.TriangleMesh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for false room divisions in Space mode. A single open room
 * must stay one room unless credible walls and a doorway actually divide it.
 */
class SpaceRoomSegmentationTest {

    private fun layoutOf(mesh: TriangleMesh, type: SpaceScanType = SpaceScanType.SPACE): SpaceLayout {
        val layout = SpaceLayoutBuilder.build(
            mesh = mesh,
            config = SpaceConfigs.forType(type),
            coveragePercent = 80,
            depthConfidencePercent = 80
        )
        assertNotNull("layout should be usable", layout)
        return layout!!
    }

    private fun describe(layout: SpaceLayout): String =
        "rooms=${layout.rooms.size}, areas=${layout.rooms.map { "%.2f".format(it.areaM2) }}, " +
            "outlines=${layout.rooms.map { it.outline.size }}, " +
            "doors=${layout.doorways.map { "${it.roomA}-${it.roomB}@${"%.2f".format(it.widthM)}" }}"

    @Test
    fun `one rectangular room stays one room in Space mode`() {
        val layout = layoutOf(SpaceTestFixtures.boxRoomMesh())
        assertEquals(describe(layout), 1, layout.rooms.size)
        assertTrue(layout.doorways.isEmpty())
        assertTrue("area=${layout.totalAreaM2}", layout.totalAreaM2 in 10.5f..13.5f)
    }

    @Test
    fun `one irregular room with a narrow wing stays one room`() {
        val layout = layoutOf(SpaceTestFixtures.narrowWingRoomMesh())
        assertEquals(describe(layout), 1, layout.rooms.size)
        assertTrue(layout.doorways.isEmpty())
        // Main 4.4 x 2.6 + wing 1.0 x 2.2 = 13.64 m2.
        assertTrue("area=${layout.totalAreaM2}", layout.totalAreaM2 in 12f..15.5f)
    }

    @Test
    fun `one irregular room with two lobes and a narrow neck stays one room`() {
        val layout = layoutOf(SpaceTestFixtures.dumbbellRoomMesh())
        assertEquals(describe(layout), 1, layout.rooms.size)
        assertTrue("false doorways=${layout.doorways}", layout.doorways.isEmpty())
        // Two 3 x 4 m lobes plus a 1 x 1 m neck = 25 m2.
        assertTrue("area=${layout.totalAreaM2}", layout.totalAreaM2 in 22f..28f)
    }

    @Test
    fun `furniture and its floor occlusion do not create extra rooms`() {
        val layout = layoutOf(SpaceTestFixtures.furnishedRoomMesh())
        assertEquals(describe(layout), 1, layout.rooms.size)
        assertTrue("false doorways=${layout.doorways}", layout.doorways.isEmpty())
        // 5.2 x 4.4 m room plus the grid boundary rounding.
        assertTrue("area=${layout.totalAreaM2}", layout.totalAreaM2 in 22f..26f)
    }

    @Test
    fun `a tall wardrobe leaving a narrow gap does not split one room`() {
        val layout = layoutOf(SpaceTestFixtures.nearSpanningWardrobeRoomMesh())
        assertEquals(describe(layout), 1, layout.rooms.size)
        assertTrue("false doorways=${layout.doorways}", layout.doorways.isEmpty())
        // 3.6 x 3.6 m room with grid rounding.
        assertTrue("area=${layout.totalAreaM2}", layout.totalAreaM2 in 11.5f..15f)
    }

    @Test
    fun `several open doorways in one room do not divide that room`() {
        val layout = layoutOf(SpaceTestFixtures.oneRoomMultipleDoorwaysMesh())
        assertEquals(describe(layout), 1, layout.rooms.size)
        assertTrue("no adjoining room, so no inter-room opening: ${layout.doorways}", layout.doorways.isEmpty())
        assertTrue("area=${layout.totalAreaM2}", layout.totalAreaM2 in 17f..22f)
    }

    @Test
    fun `two genuinely connected rooms are detected with their doorway`() {
        val layout = layoutOf(SpaceTestFixtures.twoRoomMesh())
        assertEquals(describe(layout), 2, layout.rooms.size)
        assertEquals("one doorway between the rooms", 1, layout.doorways.size)
        val door = layout.doorways[0]
        assertEquals(1, door.roomA)
        assertEquals(2, door.roomB)
        assertTrue("door width=${door.widthM}", door.widthM in 0.6f..1.5f)
        assertTrue("total area=${layout.totalAreaM2}", layout.totalAreaM2 in 27f..37f)
    }

    @Test
    fun `two connected rooms stay separate when the doorway header is missing`() {
        val layout = layoutOf(SpaceTestFixtures.twoRoomWithoutHeaderMesh())
        assertEquals(describe(layout), 2, layout.rooms.size)
        val door = layout.doorways.maxByOrNull { it.widthM }
        assertNotNull("expected a doorway between the two rooms", door)
        assertEquals(1, door!!.roomA)
        assertEquals(2, door.roomB)
        assertTrue("door width=${door.widthM}", door.widthM in 0.6f..1.5f)
    }

    @Test
    fun `two connected rooms stay separate when the top wall band is missing`() {
        val layout = layoutOf(SpaceTestFixtures.twoRoomLowSharedWallMesh())
        assertEquals(describe(layout), 2, layout.rooms.size)
        val door = layout.doorways.maxByOrNull { it.widthM }
        assertNotNull("expected a doorway between the two rooms", door)
        assertEquals(1, door!!.roomA)
        assertEquals(2, door.roomB)
        assertTrue("door width=${door.widthM}", door.widthM in 0.6f..1.5f)
    }

    @Test
    fun `furniture and missing floor in one of two rooms keep two rooms`() {
        val layout = layoutOf(SpaceTestFixtures.furnishedTwoRoomMesh())
        assertEquals(describe(layout), 2, layout.rooms.size)
        val door = layout.doorways.maxByOrNull { it.widthM }
        assertNotNull("expected a doorway between the two rooms: $layout", door)
        assertEquals(1, door!!.roomA)
        assertEquals(2, door.roomB)
        assertTrue("door width=${door.widthM}", door.widthM in 0.6f..1.5f)
        assertTrue("total area=${layout.totalAreaM2}", layout.totalAreaM2 in 27f..37f)
    }

    @Test
    fun `three genuinely connected rooms are all detected with both doorways`() {
        val layout = layoutOf(SpaceTestFixtures.threeRoomMesh())
        assertEquals(describe(layout), 3, layout.rooms.size)
        val pairs = layout.doorways.map { setOf(it.roomA, it.roomB) }.toSet()
        assertTrue("expected openings 1-2 and 2-3, got ${layout.doorways}", pairs.contains(setOf(1, 2)))
        assertTrue("expected openings 1-2 and 2-3, got ${layout.doorways}", pairs.contains(setOf(2, 3)))
        // Three 3.5 x 4.0 m rooms = 42 m2.
        assertTrue("total area=${layout.totalAreaM2}", layout.totalAreaM2 in 36f..47f)
    }

    @Test
    fun `missing noisy wall and floor data does not split one room`() {
        val layout = layoutOf(SpaceTestFixtures.noisyMissingDataRoomMesh())
        assertEquals(describe(layout), 1, layout.rooms.size)
        assertTrue("false doorways=${layout.doorways}", layout.doorways.isEmpty())
        assertTrue("area=${layout.totalAreaM2}", layout.totalAreaM2 in 17f..22f)
    }

    @Test
    fun `small detached geometry does not become a room`() {
        val layout = layoutOf(SpaceTestFixtures.roomWithSmallDetachedFragmentMesh())
        assertEquals(describe(layout), 1, layout.rooms.size)
        // Both the main room and the small fragment cover 20.64 m2 in total.
        assertTrue("area=${layout.totalAreaM2}", layout.totalAreaM2 in 16f..22f)
    }

    @Test
    fun `small tracking drift seam does not split one room`() {
        val layout = layoutOf(SpaceTestFixtures.driftSeamRoomMesh())
        assertEquals(describe(layout), 1, layout.rooms.size)
        assertTrue("false doorways=${layout.doorways}", layout.doorways.isEmpty())
        // 5 x 4 m room plus the grid boundary rounding.
        assertTrue("area=${layout.totalAreaM2}", layout.totalAreaM2 in 19f..23.5f)
    }
}
