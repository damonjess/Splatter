package com.example.splatter.processor.space

import com.example.splatter.model.ScanMode
import com.example.splatter.model.SpaceScanType
import com.example.splatter.processor.MeshExporter
import com.example.splatter.processor.mesh.TriangleMesh
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Edge cases from the Space Mode acceptance list: rotation, holes, drift, missing depth and exports. */
class SpaceEdgeCaseTest {

    private fun tempDir(): File = Files.createTempDirectory("splatter_space_edge").toFile()

    private fun rotated(mesh: TriangleMesh, degrees: Float, dx: Float = 0f, dz: Float = 0f): TriangleMesh {
        val rad = Math.toRadians(degrees.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        val src = mesh.positions
        val out = FloatArray(src.size)
        var i = 0
        while (i + 2 < src.size) {
            val x = src[i]
            val y = src[i + 1]
            val z = src[i + 2]
            out[i] = c * x + s * z + dx
            out[i + 1] = y
            out[i + 2] = -s * x + c * z + dz
            i += 3
        }
        val copy = TriangleMesh(out, mesh.colors.copyOf(), mesh.triangles.copyOf())
        copy.computeNormals()
        return copy
    }

    @Test
    fun `triangle limits agree across scan mode configs and atlas budget`() {
        assertEquals(SpaceLimits.MAX_TRIANGLES, ScanMode.SPACE.maxPointLimit)
        for (type in SpaceScanType.entries) {
            val config = SpaceConfigs.forType(type)
            assertTrue("${type.id} triangles=${config.maxTriangles}", config.maxTriangles in 1..SpaceLimits.MAX_TRIANGLES)
            assertTrue("${type.id} atlas=${config.atlasMaxSize}", config.atlasMaxSize <= SpaceLimits.MAX_ATLAS_SIZE)
        }
    }

    @Test
    fun `rotated and moved room still measures the same floor area and height`() {
        val mesh = rotated(SpaceTestFixtures.boxRoomMesh(), 90f, dx = 3.2f, dz = -1.7f)
        val layout = SpaceLayoutBuilder.build(
            mesh, SpaceConfigs.forType(SpaceScanType.ROOM),
            coveragePercent = 80, depthConfidencePercent = 85
        )
        assertNotNull(layout)
        layout!!
        assertTrue(layout.isUsable)
        assertEquals(1, layout.rooms.size)
        assertTrue("area=${layout.totalAreaM2}", layout.totalAreaM2 in 10.5f..13.5f)
        assertEquals(2.4f, layout.ceilingHeightM, 0.15f)
        assertTrue("volume=${layout.totalVolumeM3}", layout.totalVolumeM3 in 23f..34f)
        val room = layout.rooms[0]
        // Room centre follows the rotation + translation (old centre 0,0 -> 3.2,-1.7).
        assertTrue("centreX=${room.centerX}", abs(room.centerX - 3.2f) < 0.6f)
        assertTrue("centreZ=${room.centerZ}", abs(room.centerZ + 1.7f) < 0.6f)
    }

    @Test
    fun `room turned by an arbitrary angle keeps area and footprint`() {
        val mesh = rotated(SpaceTestFixtures.boxRoomMesh(), 30f)
        val layout = SpaceLayoutBuilder.build(
            mesh, SpaceConfigs.forType(SpaceScanType.ROOM),
            coveragePercent = 80, depthConfidencePercent = 85
        )
        assertNotNull(layout)
        layout!!
        assertEquals(1, layout.rooms.size)
        assertTrue("area=${layout.totalAreaM2}", layout.totalAreaM2 in 9.5f..14.5f)
        assertEquals(2.4f, layout.ceilingHeightM, 0.15f)
        val room = layout.rooms[0]
        // Rotated 4 x 3 rectangle has a bigger axis-aligned box, but the measured
        // room width and depth stay near the true side lengths (or swap order).
        val sides = listOf(room.widthM, room.depthM).sorted()
        assertTrue("sides=${room.widthM} x ${room.depthM}", sides[0] in 2.5f..3.9f && sides[1] in 3.9f..5.4f)
    }

    @Test
    fun `floor-only mesh with missing walls still yields a usable floor area`() {
        val full = SpaceTestFixtures.boxRoomMesh()
        // Keep only triangles whose three vertices lie on the floor (y <= 0.01).
        val keep = ArrayList<Int>()
        val tri = full.triangles
        val pos = full.positions
        var f = 0
        while (f + 2 < tri.size) {
            val onFloor = (0..2).all { k -> abs(pos[tri[f + k] * 3 + 1]) <= 0.01f }
            if (onFloor) { keep.add(tri[f]); keep.add(tri[f + 1]); keep.add(tri[f + 2]) }
            f += 3
        }
        val floorOnly = TriangleMesh(pos.copyOf(), full.colors.copyOf(), keep.toIntArray())
        floorOnly.computeNormals()
        val layout = SpaceLayoutBuilder.build(
            floorOnly, SpaceConfigs.forType(SpaceScanType.SPACE),
            coveragePercent = 60, depthConfidencePercent = 60
        )
        assertNotNull("floor-only capture should still measure a room", layout)
        layout!!
        assertTrue(layout.isUsable)
        assertTrue("area=${layout.totalAreaM2}", layout.totalAreaM2 in 10f..14f)
        assertEquals(1, layout.rooms.size)
        assertFalse("no ceiling was captured", layout.hasCeiling)
        // Never claim a volume without a ceiling.
        assertEquals(0f, layout.totalVolumeM3, 0.01f)
    }

    @Test
    fun `all-zero depth frame adds no points or coverage and stays finite`() {
        val config = SpaceConfigs.forType(SpaceScanType.SPACE)
        val tracker = SpaceLiveTracker(config = config, gridCells = 120, rebuildIntervalMs = 0L, maxLivePoints = 2000)
        val emptyDepth = SpaceDepthSample(
            timestampMs = 1000L,
            depthMm = ShortArray(80 * 60),
            width = 80, height = 60,
            posePipeline = SpaceTestFixtures.pipelinePose(0f, 1.5f, 0f, 0f, 0f),
            fx = 52f, fy = 52f, cx = 39.5f, cy = 29.5f,
            cameraX = 0f, cameraY = 1.5f, cameraZ = 0f,
            depthConfidencePercent = 0, validDepthPercent = 0, sampleStep = 2
        )
        val snap = tracker.addSample(emptyDepth)
        assertEquals(0, snap.livePoints.count)
        assertEquals(0, snap.coveragePercent)
        assertEquals(0f, snap.floorAreaM2, 0.01f)
        assertTrue(snap.rooms.isEmpty())
        assertTrue(snap.coverageFlags.all { it == 0.toByte() })
        // Values shown in the HUD must not be NaN or negative.
        assertTrue(snap.floorY.isFinite() && snap.ceilingY.isFinite())
        assertTrue(snap.depthConfidencePercent in 0..100)
        assertTrue(snap.coveragePercent in 0..100)
    }

    @Test
    fun `partly missing depth only counts valid pixels`() {
        val config = SpaceConfigs.forType(SpaceScanType.SPACE)
        val tracker = SpaceLiveTracker(config = config, gridCells = 120, rebuildIntervalMs = 0L, maxLivePoints = 6000)
        val sample = SpaceTestFixtures.boxRoomSample(0f, 1.5f, 0f, 0f, -35f, 1000L)
        // Remove the right half of the depth image (no return there).
        val half = sample.depthMm.copyOf()
        for (v in 0 until sample.height) {
            for (u in sample.width / 2 until sample.width) half[v * sample.width + u] = 0
        }
        val halfSample = SpaceDepthSample(
            timestampMs = sample.timestampMs, depthMm = half, width = sample.width, height = sample.height,
            posePipeline = sample.posePipeline, fx = sample.fx, fy = sample.fy, cx = sample.cx, cy = sample.cy,
            cameraX = sample.cameraX, cameraY = sample.cameraY, cameraZ = sample.cameraZ,
            floorYHint = sample.floorYHint, ceilingYHint = sample.ceilingYHint,
            depthConfidencePercent = sample.depthConfidencePercent, validDepthPercent = 50,
            sampleStep = sample.sampleStep
        )
        val snap = tracker.addSample(halfSample)
        assertTrue("valid depth is below 100%: ${snap.validDepthPercent}", snap.validDepthPercent in 1..70)
        assertTrue("some geometry is still captured", snap.livePoints.count > 30)
        assertTrue("coverage stays below a complete scan: ${snap.coveragePercent}", snap.coveragePercent in 1..75)
        assertTrue(snap.livePoints.positions.all { it.isFinite() })
    }

    @Test
    fun `keyframes ignore small tracking jitter and keep real movement`() {
        val frames = ArrayList<SpaceFramePose>()
        var ts = 0L
        var idx = 0
        fun pipeline(x: Float, y: Float, z: Float, yawDeg: Float): FloatArray {
            val yaw = Math.toRadians(yawDeg.toDouble())
            val c = cos(yaw).toFloat(); val s = sin(yaw).toFloat()
            return floatArrayOf(
                c, 0f, s, 0f,
                0f, -1f, 0f, 0f,
                s, 0f, -c, 0f,
                x, y, z, 1f
            )
        }
        // 10 noisy frames that jitter 1-3 cm and 1-2 degrees around (0, 1.5, 0).
        for (k in 0 until 10) {
            val jitter = (k % 3) * 0.015f
            frames.add(SpaceFramePose(idx++, ts, pipeline(jitter, 1.5f, -jitter * 0.5f, (k % 2) * 1.5f))); ts += 100
        }
        // A real 0.6 m step (drift or walking) is kept.
        frames.add(SpaceFramePose(idx++, ts, pipeline(0.6f, 1.5f, 0f, 0f))); ts += 100
        val sel = SpaceKeyframeSelector.select(frames, maxFrames = 50, minTranslationM = 0.12f, minRotationDeg = 10f)
        assertEquals("jitter collapses to the first frame plus the real move", listOf(0, 10), sel.toList())
    }

    @Test
    fun `far tracking outlier does not corrupt grid sizes or throw`() {
        val config = SpaceConfigs.forType(SpaceScanType.SPACE)
        val tracker = SpaceLiveTracker(config = config, gridCells = 120, rebuildIntervalMs = 0L, maxLivePoints = 6000)
        var ts = 1000L
        var snap = SpaceLiveSnapshot.empty(config)
        for (yaw in listOf(0, 90, 180, 270)) {
            snap = tracker.addSample(SpaceTestFixtures.boxRoomSample(0f, 1.5f, 0f, yaw.toFloat(), -35f, ts)); ts += 500L
        }
        for (yaw in listOf(0, 90, 180, 270)) {
            snap = tracker.addSample(SpaceTestFixtures.boxRoomSample(0f, 1.5f, 0f, yaw.toFloat(), 35f, ts)); ts += 500L
        }
        val baselineRooms = snap.roomCount
        assertTrue(baselineRooms >= 1)
        assertTrue(snap.coveragePercent >= 15)

        // A misaligned / drifted pose 80 m away must be dropped by the grid.
        val base = SpaceTestFixtures.boxRoomSample(0f, 1.5f, 0f, 0f, -35f, ts)
        val pose = base.posePipeline.copyOf()
        pose[12] += 80f; pose[14] -= 40f
        val outlier = SpaceDepthSample(
            timestampMs = base.timestampMs, depthMm = base.depthMm, width = base.width, height = base.height,
            posePipeline = pose, fx = base.fx, fy = base.fy, cx = base.cx, cy = base.cy,
            cameraX = base.cameraX + 80f, cameraY = base.cameraY, cameraZ = base.cameraZ - 40f,
            floorYHint = base.floorYHint, ceilingYHint = base.ceilingYHint,
            depthConfidencePercent = base.depthConfidencePercent, validDepthPercent = base.validDepthPercent,
            sampleStep = base.sampleStep
        )
        snap = tracker.addSample(outlier)
        assertEquals(120 * 120, snap.coverageFlags.size)
        assertEquals(120 * 120, snap.roomAtCell.size)
        assertTrue(snap.coveragePercent in 0..100)
        assertTrue(snap.depthConfidencePercent in 0..100)
        assertTrue(snap.floorY.isFinite() && snap.ceilingY.isFinite())
        assertTrue("outlier adds no rooms: ${snap.roomCount} vs $baselineRooms", snap.roomCount in 0..(baselineRooms + 1))
        assertTrue("original coverage is kept: ${snap.coveragePercent}", snap.coveragePercent >= 15)
        assertTrue(snap.livePoints.positions.all { it.isFinite() })
        assertTrue(snap.livePoints.count <= 6000)
    }

    @Test
    fun `space metadata layout and measurements survive save and reload`() {
        val dir = tempDir()
        try {
            val mesh = SpaceTestFixtures.boxRoomMesh()
            val layout = SpaceLayoutBuilder.build(
                mesh, SpaceConfigs.forType(SpaceScanType.ROOM), coveragePercent = 80, depthConfidencePercent = 85
            )!!
            val meta = SpaceMetadata(
                scanType = SpaceScanType.ROOM, durationMs = 61_000L, coveragePercent = 80,
                depthConfidencePercent = 85, geometryFrames = 24, colorViews = 30, frameCount = 40,
                triangleCount = mesh.triangleCount, vertexCount = mesh.vertexCount,
                roomCount = layout.rooms.size, doorwayCount = layout.doorways.size,
                totalAreaM2 = layout.totalAreaM2, totalVolumeM3 = layout.totalVolumeM3,
                ceilingHeightM = layout.ceilingHeightM, confidence = layout.confidence,
                hasTextureAtlas = true, hasTexturedGlb = true, hasTexturedObj = true, createdMs = 1234L
            )
            File(dir, SpaceMetadata.FILENAME).writeText(meta.toText())
            File(dir, SpaceLayout.FILENAME).writeText(layout.toText())
            SpaceMeasurementsStore.save(
                dir, listOf(SpaceMeasurementLine(floatArrayOf(0f, 0f, 0f), floatArrayOf(4f, 0f, 0f)))
            )
            // Reload exactly as the viewer does.
            val meta2 = SpaceMetadata.load(File(dir, SpaceMetadata.FILENAME))
            val layout2 = SpaceLayout.fromText(File(dir, SpaceLayout.FILENAME).readText())
            val lines2 = SpaceMeasurementsStore.load(dir)
            assertNotNull(meta2)
            meta2!!
            assertEquals(meta.scanType, meta2.scanType)
            assertEquals(meta.durationMs, meta2.durationMs)
            assertEquals(meta.triangleCount, meta2.triangleCount)
            assertEquals(meta.roomCount, meta2.roomCount)
            assertEquals(meta.confidence, meta2.confidence)
            assertEquals(meta.hasTextureAtlas, meta2.hasTextureAtlas)
            assertEquals(meta.totalAreaM2, meta2.totalAreaM2, 1e-3f)
            assertEquals(meta.totalVolumeM3, meta2.totalVolumeM3, 1e-3f)
            assertEquals(meta.ceilingHeightM, meta2.ceilingHeightM, 1e-3f)
            assertNotNull(layout2)
            assertEquals(layout.rooms.size, layout2!!.rooms.size)
            assertEquals(layout.totalAreaM2, layout2.totalAreaM2, 1e-3f)
            assertEquals(layout.totalWallLengthM(), layout2.totalWallLengthM(), 1e-3f)
            assertEquals(1, lines2.size)
            assertEquals(4f, lines2[0].distanceM, 1e-3f)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `OBJ bundle zip contains matching obj mtl and atlas references`() = runBlocking {
        val dir = tempDir()
        try {
            File(dir, "model_mesh.obj").writeText("mtllib model_mesh.mtl\nusemtl splatter_photo\nv 0 0 0\n")
            File(dir, "model_mesh.mtl").writeText("newmtl splatter_photo\nmap_Kd space_texture.jpg\n")
            File(dir, "space_texture.jpg").writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3))
            val zip = File(dir, "bundle.zip")
            assertTrue(MeshExporter.writeObjBundle(dir, zip))
            ZipFile(zip).use { zf ->
                val names = zf.entries().toList().map { it.name }.sorted()
                assertEquals(listOf("model_mesh.mtl", "model_mesh.obj", "space_texture.jpg"), names)
                val obj = zf.getInputStream(zf.getEntry("model_mesh.obj")).bufferedReader().readText()
                val mtl = zf.getInputStream(zf.getEntry("model_mesh.mtl")).bufferedReader().readText()
                assertTrue(obj.contains("mtllib model_mesh.mtl"))
                assertTrue(mtl.contains("map_Kd space_texture.jpg"))
            }
            // Without an OBJ there is nothing to bundle.
            File(dir, "model_mesh.obj").delete()
            val missing = File(dir, "missing.zip")
            assertFalse(MeshExporter.writeObjBundle(dir, missing))
            assertFalse(missing.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
