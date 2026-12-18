package com.example.splatter.processor.space

import com.example.splatter.model.SpaceScanType
import com.example.splatter.model.SplatPoint
import com.example.splatter.processor.mesh.MeshColorBaker
import com.example.splatter.processor.mesh.PhotoView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpaceLayoutBuilderTest {

    private val identityPose = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f
    )

    @Test
    fun `single room layout measures area height volume and outline`() {
        val mesh = SpaceTestFixtures.boxRoomMesh()
        val layout = SpaceLayoutBuilder.build(
            mesh = mesh,
            config = SpaceConfigs.forType(SpaceScanType.ROOM),
            coveragePercent = 80,
            depthConfidencePercent = 85
        )
        assertNotNull(layout)
        layout!!
        assertTrue(layout.isUsable)
        assertEquals(1, layout.rooms.size)
        assertEquals("Room", layout.rooms[0].name)
        assertTrue(layout.hasCeiling)
        assertEquals(0f, layout.floorY, 0.05f)
        assertEquals(2.4f, layout.ceilingHeightM, 0.12f)
        // 4 x 3 m = 12 m2 with grid rounding.
        assertTrue("area=${layout.totalAreaM2}", layout.totalAreaM2 in 10.5f..13.5f)
        assertTrue("volume=${layout.totalVolumeM3}", layout.totalVolumeM3 in 24f..33f)
        val room = layout.rooms[0]
        assertTrue("width=${room.widthM}, depth=${room.depthM}", room.widthM in 3.6f..4.4f && room.depthM in 2.6f..3.4f)
        assertTrue(room.perimeterM in 12.5f..15.5f)
        assertTrue(room.outline.size >= 4)
        assertTrue(room.walls.size >= 4)
        assertTrue(layout.confidence != SpaceConfidence.LOW)
        assertTrue(layout.totalWallLengthM() in 12f..16f)
        assertTrue(layout.bounds()!!.width > 3.6f)
    }

    @Test
    fun `layout text and svg round trip without rebuilding`() {
        val mesh = SpaceTestFixtures.boxRoomMesh()
        val layout = SpaceLayoutBuilder.build(
            mesh, SpaceConfigs.forType(SpaceScanType.ROOM), coveragePercent = 75, depthConfidencePercent = 80
        )!!
        val text = layout.toText()
        val restored = SpaceLayout.fromText(text)
        assertNotNull(restored)
        restored!!
        assertEquals(layout.rooms.size, restored.rooms.size)
        assertEquals(layout.totalAreaM2, restored.totalAreaM2, 1e-3f)
        assertEquals(layout.totalVolumeM3, restored.totalVolumeM3, 1e-3f)
        assertEquals(layout.ceilingHeightM, restored.ceilingHeightM, 1e-3f)
        assertEquals(layout.hasCeiling, restored.hasCeiling)
        assertEquals(layout.confidence, restored.confidence)
        assertEquals(layout.rooms[0].name, restored.rooms[0].name)
        assertEquals(layout.rooms[0].outline.size, restored.rooms[0].outline.size)
        assertEquals(layout.rooms[0].areaM2, restored.rooms[0].areaM2, 1e-3f)
        assertEquals(layout.rooms[0].walls.size, restored.rooms[0].walls.size)
        assertTrue(restored.isUsable)

        val svg = layout.toSvg("Test room")
        assertTrue(svg.contains("<svg"))
        assertTrue(svg.contains("Test room"))
        assertTrue(svg.contains("m²"))
        assertTrue(svg.contains("Room"))
        assertTrue(svg.contains("</svg>"))
        // Malformed text must not crash or return junk.
        assertEquals(null, SpaceLayout.fromText("not a layout"))
        assertEquals(null, SpaceLayout.fromText("space_layout_v1\nroom=bad"))
    }

    @Test
    fun `l-shaped open room keeps its concave footprint`() {
        val mesh = SpaceTestFixtures.lShapedRoomMesh()
        val layout = SpaceLayoutBuilder.build(
            mesh,
            SpaceConfigs.forType(SpaceScanType.ROOM),
            coveragePercent = 85,
            depthConfidencePercent = 80
        )
        assertNotNull(layout)
        layout!!
        assertEquals(1, layout.rooms.size)
        // L area = 3*2.5 + 1.5*1.5 = 9.75 m2; a convex hull would be 12 m2.
        assertTrue("L area=${layout.totalAreaM2}", layout.totalAreaM2 in 8.5f..10.9f)
        val b = layout.bounds()!!
        val boxArea = b.width * b.depth
        assertTrue("outline area must be clearly smaller than its bounding box ($boxArea)", layout.totalAreaM2 < boxArea * 0.9f)
        assertTrue("outline has more than a rectangle's 4 corners: ${layout.rooms[0].outline}", layout.rooms[0].outline.size >= 5)
    }

    @Test
    fun `two rooms with a shared doorway split and report the opening`() {
        val mesh = SpaceTestFixtures.twoRoomMesh()
        val layout = SpaceLayoutBuilder.build(
            mesh,
            SpaceConfigs.forType(SpaceScanType.MULTI_ROOM),
            coveragePercent = 85,
            depthConfidencePercent = 82
        )
        assertNotNull(layout)
        layout!!
        assertEquals("rooms=${layout.rooms.map { it.name to it.areaM2 }}", 2, layout.rooms.size)
        assertTrue(layout.doorways.isNotEmpty())
        val door = layout.doorways.maxByOrNull { it.widthM }!!
        assertEquals(1, door.roomA)
        assertEquals(2, door.roomB)
        // Door is 1.0 m wide; one grid cell of rounding is acceptable.
        assertTrue("door width=${door.widthM}", door.widthM in 0.6f..1.5f)
        assertTrue("door near x=0, z=0: ${door.x}, ${door.z}", kotlin.math.abs(door.x) < 0.6f && kotlin.math.abs(door.z) < 0.8f)
        assertTrue("total area=${layout.totalAreaM2}", layout.totalAreaM2 in 27f..37f)
        assertTrue(layout.doorwaysForRoom(1).isNotEmpty())
        assertTrue(layout.doorwaysForRoom(2).isNotEmpty())
        // Room 1 is left of room 2.
        assertTrue(layout.rooms[0].centerX < layout.rooms[1].centerX)
        // Combined plan has no extra closed shell hiding the doorway; rooms
        // stay separate with wall runs and the opening list carries the gap.
        val svg = layout.toSvg("Two rooms")
        assertTrue(svg.contains("Room 1"))
        assertTrue(svg.contains("Room 2"))
        assertTrue(svg.contains("opening"))
    }

    @Test
    fun `box room with one segment mode stays one room even with a wide area`() {
        val layout = SpaceLayoutBuilder.build(
            SpaceTestFixtures.twoRoomMesh(),
            SpaceConfigs.forType(SpaceScanType.ROOM),
            coveragePercent = 70,
            depthConfidencePercent = 75
        )!!
        assertEquals("Room mode does not split rooms", 1, layout.rooms.size)
        assertTrue(layout.doorways.isEmpty())
        assertEquals("Room", layout.rooms[0].name)
    }

    @Test
    fun `mesh too small or empty returns null`() {
        val empty = com.example.splatter.processor.mesh.TriangleMesh(FloatArray(0), FloatArray(0), IntArray(0))
        assertEquals(null, SpaceLayoutBuilder.build(empty, SpaceConfigs.forType(SpaceScanType.SPACE)))
        val tiny = SpaceTestFixtures.boxRoomMesh(-0.05f, 0.05f, -0.05f, 0.05f, 0f, 2.4f)
        assertEquals(null, SpaceLayoutBuilder.build(tiny, SpaceConfigs.forType(SpaceScanType.SPACE)))
    }

    @Test
    fun `outdoor layout skips volume when no ceiling is captured`() {
        val mesh = SpaceTestFixtures.boxRoomMesh(includeCeiling = false)
        val layout = SpaceLayoutBuilder.build(
            mesh,
            SpaceConfigs.forType(SpaceScanType.OUTDOOR),
            coveragePercent = 80,
            depthConfidencePercent = 80
        )
        assertNotNull(layout)
        layout!!
        assertFalse(layout.hasCeiling)
        assertEquals(0f, layout.totalVolumeM3, 0f)
        assertTrue(layout.totalAreaM2 > 9f)
        assertEquals("Outdoor area", layout.rooms[0].name)
    }

    @Test
    fun `color baker applies per-view exposure gain`() {
        val mesh = SpaceTestFixtures.boxRoomMesh()
        mesh.computeNormals()
        // Single triangle mesh facing the camera at the origin.
        val positions = floatArrayOf(
            0f, 0f, 1f,
            0f, 0.01f, 1f,
            0.01f, 0f, 1f
        )
        val tri = com.example.splatter.processor.mesh.TriangleMesh(
            positions, FloatArray(9) { 0.5f }, intArrayOf(0, 1, 2)
        )
        tri.computeNormals()
        val pixels = IntArray(32 * 32) { 0xFF808080.toInt() }
        val baseView = PhotoView(pixels, 32, 32, identityPose, 16f, 16f, 15.5f, 15.5f)
        val bakerBase = MeshColorBaker(tri)
        bakerBase.bakeView(baseView)
        bakerBase.applyTo(tri)
        val baseRed = tri.colors[0]
        assertEquals(128f / 255f, baseRed, 0.01f)

        val tri2 = com.example.splatter.processor.mesh.TriangleMesh(
            positions.copyOf(), FloatArray(9) { 0.5f }, intArrayOf(0, 1, 2)
        )
        tri2.computeNormals()
        val gainView = PhotoView(pixels, 32, 32, identityPose, 16f, 16f, 15.5f, 15.5f, gainR = 1.5f, gainG = 1.5f, gainB = 1.5f)
        val bakerGain = MeshColorBaker(tri2)
        bakerGain.bakeView(gainView)
        bakerGain.applyTo(tri2)
        assertTrue(tri2.colors[0] > baseRed + 0.2f)
    }
}
