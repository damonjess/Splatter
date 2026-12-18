package com.example.splatter.processor.space

import com.example.splatter.model.SpaceScanType
import com.example.splatter.processor.mesh.MeshIo
import com.example.splatter.processor.mesh.TriangleMesh
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.Locale

class SpaceSavedCaptureMigrationTest {

    private data class FileSnapshot(val bytes: ByteArray, val lastModified: Long)

    private fun tempDir(): File = Files.createTempDirectory("space_migration_test_").toFile()

    private fun fmt(value: Float): String = String.format(Locale.US, "%.4f", value)

    private fun legacyLayoutText(roomCount: Int, totalArea: Float): String = buildString {
        appendLine("space_layout_v1")
        appendLine("floorY=0.0000")
        appendLine("ceilingY=2.4000")
        appendLine("height=2.4000")
        appendLine("hasCeiling=1")
        appendLine("totalArea=${fmt(totalArea)}")
        appendLine("totalVolume=${fmt(totalArea * 2.4f)}")
        appendLine("footprintArea=${fmt(totalArea)}")
        appendLine("confidence=LOW")
        appendLine("usedPlaneFloor=0")
        val perRoom = totalArea / roomCount
        for (i in 1..roomCount) {
            appendLine(
                "room=$i|Room $i|${fmt(perRoom)}|4.0000|1.0000|1.0000|2.4000|" +
                    "${fmt(perRoom * 2.4f)}|0.0000|0.0000|0.0000"
            )
            appendLine("outline=$i|-0.5000,-0.5000;0.5000,-0.5000;0.5000,0.5000;-0.5000,0.5000")
            appendLine("wall=$i|-0.5000,-0.5000,0.5000,-0.5000,2.4000,0")
        }
    }

    private fun legacyMetadataText(
        roomCount: Int,
        totalArea: Float,
        scanType: SpaceScanType = SpaceScanType.SPACE
    ): String = buildString {
        appendLine("space_meta_v1")
        appendLine("scanType=${scanType.id}")
        appendLine("durationMs=61000")
        appendLine("coverage=22")
        appendLine("depthConfidence=16")
        appendLine("geometryFrames=115")
        appendLine("colorViews=146")
        appendLine("frames=366")
        appendLine("triangles=200780")
        appendLine("vertices=123456")
        appendLine("rooms=$roomCount")
        appendLine("doorways=0")
        appendLine("area=${fmt(totalArea)}")
        appendLine("volume=${fmt(totalArea * 2.4f)}")
        appendLine("height=1.6000")
        appendLine("confidence=LOW")
        appendLine("textureAtlas=1")
        appendLine("texturedGlb=1")
        appendLine("texturedObj=1")
        appendLine("createdMs=1797560268365")
    }

    private fun writePly(dir: File, mesh: TriangleMesh) {
        FileOutputStream(File(dir, "model_mesh.ply")).use { MeshIo.writePly(mesh, it) }
    }

    private fun writeCaptureOutputs(dir: File) {
        File(dir, "space_texture.jpg").writeBytes(ByteArray(96) { (it * 3 and 0xFF).toByte() })
        File(dir, "space_uvs.bin").writeBytes(ByteArray(64) { (it * 5 and 0xFF).toByte() })
        File(dir, "model_mesh.obj").writeText("# saved textured mesh\n")
        File(dir, "model_mesh.mtl").writeText("newmtl photo\n")
        File(dir, "model_mesh.glb").writeBytes("glTF-saved-bytes".toByteArray())
        File(dir, "pose_1000.txt").writeText("pose data\n")
        File(dir, "rgb_1000.jpg").writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        File(dir, "depth_1000.raw").writeBytes(ByteArray(32) { it.toByte() })
        File(dir, "confidence_1000.raw").writeBytes(ByteArray(16) { (255 - it).toByte() })
        File(dir, "intrinsics_1000.txt").writeText("fx=100\n")
        File(dir, "space_diagnostics.txt").writeText("saved diagnostics\n")
        File(dir, "title.txt").writeText("Saved room\n")
    }

    private fun writeLegacyCapture(
        dir: File,
        mesh: TriangleMesh,
        roomCount: Int,
        totalArea: Float,
        scanType: SpaceScanType = SpaceScanType.SPACE
    ) {
        writePly(dir, mesh)
        writeCaptureOutputs(dir)
        File(dir, SpaceLayout.FILENAME).writeText(legacyLayoutText(roomCount, totalArea))
        File(dir, SpaceMetadata.FILENAME).writeText(legacyMetadataText(roomCount, totalArea, scanType))
        File(dir, SpaceLayout.SVG_FILENAME).writeText("<svg>old four-room plan</svg>\n")
        File(dir, SpaceMetadata.CONFIG_FILENAME).writeText("scanType=${scanType.id}\n")
        SpaceCaptureStatsStore.save(
            dir,
            SpaceCaptureStats(
                coveragePercent = 22,
                depthConfidencePercent = 16,
                floorY = 0f,
                ceilingY = 2.4f,
                floorAreaM2 = totalArea,
                roomName = "Living room",
                durationMs = 61_000L
            )
        )
    }

    private fun snapshotFiles(dir: File, excluded: Set<String> = emptySet()): Map<String, FileSnapshot> =
        dir.listFiles()!!
            .filter { it.isFile && it.name !in excluded }
            .associate { it.name to FileSnapshot(it.readBytes(), it.lastModified()) }

    private fun assertSnapshotEquals(before: Map<String, FileSnapshot>, after: Map<String, FileSnapshot>) {
        assertEquals("file set changed", before.keys, after.keys)
        for (name in before.keys) {
            assertArrayEquals("bytes changed: $name", before.getValue(name).bytes, after.getValue(name).bytes)
            assertEquals(
                "mtime changed: $name",
                before.getValue(name).lastModified,
                after.getValue(name).lastModified
            )
        }
    }

    private fun assertNoTempFiles(dir: File) {
        val leftovers = dir.listFiles()?.filter { it.name.contains(".tmp-") } ?: emptyList()
        assertTrue("temporary files left behind: ${leftovers.map { it.name }}", leftovers.isEmpty())
    }

    private fun assertMetadataReloaded(expected: SpaceMetadata, actual: SpaceMetadata?) {
        assertNotNull(actual)
        actual!!
        assertEquals(expected.scanType, actual.scanType)
        assertEquals(expected.durationMs, actual.durationMs)
        assertEquals(expected.coveragePercent, actual.coveragePercent)
        assertEquals(expected.depthConfidencePercent, actual.depthConfidencePercent)
        assertEquals(expected.geometryFrames, actual.geometryFrames)
        assertEquals(expected.colorViews, actual.colorViews)
        assertEquals(expected.frameCount, actual.frameCount)
        assertEquals(expected.triangleCount, actual.triangleCount)
        assertEquals(expected.vertexCount, actual.vertexCount)
        assertEquals(expected.roomCount, actual.roomCount)
        assertEquals(expected.doorwayCount, actual.doorwayCount)
        assertEquals(expected.totalAreaM2, actual.totalAreaM2, 1e-3f)
        assertEquals(expected.totalVolumeM3, actual.totalVolumeM3, 1e-2f)
        assertEquals(expected.ceilingHeightM, actual.ceilingHeightM, 1e-3f)
        assertEquals(expected.confidence, actual.confidence)
        assertEquals(expected.hasTextureAtlas, actual.hasTextureAtlas)
        assertEquals(expected.hasTexturedGlb, actual.hasTexturedGlb)
        assertEquals(expected.hasTexturedObj, actual.hasTexturedObj)
        assertEquals(expected.createdMs, actual.createdMs)
        assertEquals(expected.segmentationVersion, actual.segmentationVersion)
    }

    private fun realReadMesh(file: File): TriangleMesh? =
        if (!file.isFile) null else FileInputStream(file).use { MeshIo.readPly(it) }

    private fun noWorkHooks() = object : SpaceSavedCaptureMigration.Hooks {
        override fun readMesh(file: File): TriangleMesh? =
            throw AssertionError("up-to-date migration must not read the mesh")

        override fun buildLayout(
            mesh: TriangleMesh,
            scanType: SpaceScanType,
            floorYHint: Float?,
            ceilingYHint: Float?,
            coveragePercent: Int,
            depthConfidencePercent: Int
        ): SpaceLayout = throw AssertionError("up-to-date migration must not rebuild the layout")

        override fun replaceFile(source: File, target: File): Boolean =
            throw AssertionError("up-to-date migration must not write ${target.name}")
    }

    private fun noMeshHooks() = object : SpaceSavedCaptureMigration.Hooks {
        override fun readMesh(file: File): TriangleMesh? =
            throw AssertionError("metadata repair must not read the mesh")

        override fun buildLayout(
            mesh: TriangleMesh,
            scanType: SpaceScanType,
            floorYHint: Float?,
            ceilingYHint: Float?,
            coveragePercent: Int,
            depthConfidencePercent: Int
        ): SpaceLayout = throw AssertionError("metadata repair must not rebuild the layout")
    }

    @Test
    fun `legacy four room capture migrates to one room and preserves saved inputs`() {
        val dir = tempDir()
        try {
            val mesh = SpaceTestFixtures.furnishedRoomMesh()
            writeLegacyCapture(dir, mesh, roomCount = 4, totalArea = 8.29f)
            val before = snapshotFiles(
                dir,
                excluded = setOf(
                    SpaceLayout.FILENAME,
                    SpaceMetadata.FILENAME,
                    SpaceLayout.SVG_FILENAME
                )
            )

            val result = SpaceSavedCaptureMigration.migrate(dir)

            assertEquals(result.reason, SpaceSavedCaptureMigration.Status.MIGRATED, result.status)
            assertEquals("layout_regenerated", result.reason)
            val layout = result.layout
            assertNotNull(layout)
            layout!!
            assertEquals(1, layout.rooms.size)
            assertEquals(SpaceLayout.SEGMENTATION_VERSION, layout.segmentationVersion)

            val onDiskLayout = SpaceLayout.fromText(File(dir, SpaceLayout.FILENAME).readText())
            assertNotNull(onDiskLayout)
            assertEquals(1, onDiskLayout!!.rooms.size)
            assertEquals(SpaceLayout.SEGMENTATION_VERSION, onDiskLayout.segmentationVersion)

            val after = snapshotFiles(
                dir,
                excluded = setOf(
                    SpaceLayout.FILENAME,
                    SpaceMetadata.FILENAME,
                    SpaceLayout.SVG_FILENAME
                )
            )
            assertSnapshotEquals(before, after)
            assertNoTempFiles(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `migration updates metadata consistently with the regenerated layout`() {
        val dir = tempDir()
        try {
            val mesh = SpaceTestFixtures.furnishedRoomMesh()
            writeLegacyCapture(dir, mesh, roomCount = 4, totalArea = 8.29f)

            val result = SpaceSavedCaptureMigration.migrate(dir)

            assertEquals(SpaceSavedCaptureMigration.Status.MIGRATED, result.status)
            val layout = result.layout!!
            val meta = result.metadata
            assertNotNull(meta)
            meta!!
            assertEquals(SpaceLayout.SEGMENTATION_VERSION, meta.segmentationVersion)
            assertEquals(layout.rooms.size, meta.roomCount)
            assertEquals(layout.doorways.size, meta.doorwayCount)
            assertEquals(layout.totalAreaM2, meta.totalAreaM2, 1e-4f)
            assertEquals(layout.totalVolumeM3, meta.totalVolumeM3, 1e-4f)
            assertEquals(layout.ceilingHeightM, meta.ceilingHeightM, 1e-4f)
            assertEquals(layout.confidence, meta.confidence)
            assertFalse("stored area must change from the stale 8.29 m2", meta.totalAreaM2 == 8.29f)
            // Fields that are not derived from room segmentation are preserved.
            assertEquals(SpaceScanType.SPACE, meta.scanType)
            assertEquals(61_000L, meta.durationMs)
            assertEquals(22, meta.coveragePercent)
            assertEquals(16, meta.depthConfidencePercent)
            assertEquals(115, meta.geometryFrames)
            assertEquals(146, meta.colorViews)
            assertEquals(366, meta.frameCount)
            assertEquals(200_780, meta.triangleCount)
            assertEquals(123_456, meta.vertexCount)
            assertEquals(1797560268365L, meta.createdMs)
            assertTrue(meta.hasTextureAtlas)
            assertTrue(meta.hasTexturedGlb)
            assertTrue(meta.hasTexturedObj)

            val metaText = File(dir, SpaceMetadata.FILENAME).readText()
            assertTrue(metaText.startsWith(SpaceMetadata.TEXT_VERSION))
            val reloadedMeta = SpaceMetadata.load(File(dir, SpaceMetadata.FILENAME))
            assertMetadataReloaded(meta, reloadedMeta)

            val layoutText = File(dir, SpaceLayout.FILENAME).readText()
            assertTrue(layoutText.startsWith(SpaceLayout.TEXT_VERSION))
            assertTrue(layoutText.contains("segmentationVersion=${SpaceLayout.SEGMENTATION_VERSION}"))

            val svg = File(dir, SpaceLayout.SVG_FILENAME).readText()
            assertTrue("plan SVG was not regenerated", svg.contains("1 room"))
            assertFalse(svg.contains("old four-room plan"))
            assertNoTempFiles(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `reopening a migrated capture keeps one room and a repeated migration does no work`() {
        val dir = tempDir()
        try {
            val mesh = SpaceTestFixtures.furnishedRoomMesh()
            writeLegacyCapture(dir, mesh, roomCount = 4, totalArea = 8.29f)
            val first = SpaceSavedCaptureMigration.migrate(dir)
            assertEquals(SpaceSavedCaptureMigration.Status.MIGRATED, first.status)

            // This is the same read path the gallery and viewer use after closing.
            val reopenedMeta = SpaceMetadata.load(File(dir, SpaceMetadata.FILENAME))
            val reopenedLayout = SpaceLayout.fromText(File(dir, SpaceLayout.FILENAME).readText())
            assertNotNull(reopenedMeta)
            assertNotNull(reopenedLayout)
            assertEquals(1, reopenedMeta!!.roomCount)
            assertEquals(1, reopenedLayout!!.rooms.size)
            assertEquals(SpaceLayout.SEGMENTATION_VERSION, reopenedMeta.segmentationVersion)

            val files = listOf(
                File(dir, SpaceLayout.FILENAME),
                File(dir, SpaceMetadata.FILENAME),
                File(dir, SpaceLayout.SVG_FILENAME),
                File(dir, "model_mesh.ply")
            )
            val before = files.associate { it.name to FileSnapshot(it.readBytes(), it.lastModified()) }
            Thread.sleep(25L)

            val second = SpaceSavedCaptureMigration.migrateWithHooks(dir, null, noWorkHooks())

            assertEquals(SpaceSavedCaptureMigration.Status.UP_TO_DATE, second.status)
            assertEquals("up_to_date", second.reason)
            assertEquals(1, second.layout!!.rooms.size)
            assertEquals(1, second.metadata!!.roomCount)
            val after = files.associate { it.name to FileSnapshot(it.readBytes(), it.lastModified()) }
            assertSnapshotEquals(before, after)
            assertNoTempFiles(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `legacy multi room capture keeps genuine separate rooms and doorways`() {
        val dir = tempDir()
        try {
            val mesh = SpaceTestFixtures.twoRoomMesh()
            // The stored legacy result was wrong (one room), while the mesh
            // contains two real rooms joined by a doorway.
            writeLegacyCapture(dir, mesh, roomCount = 1, totalArea = 30.72f)

            val result = SpaceSavedCaptureMigration.migrate(dir)

            assertEquals(result.reason, SpaceSavedCaptureMigration.Status.MIGRATED, result.status)
            val layout = result.layout!!
            assertEquals(2, layout.rooms.size)
            assertTrue("doorway between the two rooms was lost", layout.doorways.isNotEmpty())
            assertEquals(SpaceLayout.SEGMENTATION_VERSION, layout.segmentationVersion)
            val meta = result.metadata!!
            assertEquals(2, meta.roomCount)
            assertEquals(layout.doorways.size, meta.doorwayCount)
            assertEquals(layout.totalAreaM2, meta.totalAreaM2, 1e-4f)
            assertEquals(layout.ceilingHeightM, meta.ceilingHeightM, 1e-4f)
            val reloaded = SpaceLayout.fromText(File(dir, SpaceLayout.FILENAME).readText())!!
            assertEquals(2, reloaded.rooms.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `missing metadata is rebuilt from the current layout and saved files`() {
        val dir = tempDir()
        try {
            val mesh = SpaceTestFixtures.boxRoomMesh()
            val layout = SpaceLayoutBuilder.build(
                mesh,
                SpaceConfigs.forType(SpaceScanType.ROOM),
                coveragePercent = 65,
                depthConfidencePercent = 72
            )!!
            writePly(dir, mesh)
            writeCaptureOutputs(dir)
            File(dir, SpaceLayout.FILENAME).writeText(layout.toText())
            SpaceConfigStore.save(dir, SpaceScanType.ROOM)
            SpaceCaptureStatsStore.save(
                dir,
                SpaceCaptureStats(
                    coveragePercent = 65,
                    depthConfidencePercent = 72,
                    floorY = 0f,
                    ceilingY = 2.4f,
                    durationMs = 45_000L
                )
            )
            val layoutBytes = File(dir, SpaceLayout.FILENAME).readBytes()
            val layoutMtime = File(dir, SpaceLayout.FILENAME).lastModified()

            val result = SpaceSavedCaptureMigration.migrateWithHooks(dir, null, noMeshHooks())

            assertEquals(result.reason, SpaceSavedCaptureMigration.Status.MIGRATED, result.status)
            assertEquals("metadata_repaired", result.reason)
            val meta = result.metadata
            assertNotNull(meta)
            meta!!
            assertEquals(SpaceLayout.SEGMENTATION_VERSION, meta.segmentationVersion)
            assertEquals(layout.rooms.size, meta.roomCount)
            assertEquals(layout.totalAreaM2, meta.totalAreaM2, 1e-4f)
            assertEquals(SpaceScanType.ROOM, meta.scanType)
            assertEquals(45_000L, meta.durationMs)
            assertEquals(65, meta.coveragePercent)
            assertEquals(72, meta.depthConfidencePercent)
            assertEquals(mesh.triangleCount, meta.triangleCount)
            assertEquals(mesh.vertexCount, meta.vertexCount)
            assertTrue(meta.hasTextureAtlas)
            assertTrue(meta.hasTexturedGlb)
            assertTrue(meta.hasTexturedObj)
            assertTrue(meta.frameCount >= 1)
            assertTrue(meta.createdMs > 0L)
            assertArrayEquals(layoutBytes, File(dir, SpaceLayout.FILENAME).readBytes())
            assertEquals(layoutMtime, File(dir, SpaceLayout.FILENAME).lastModified())
            val reloaded = SpaceMetadata.load(File(dir, SpaceMetadata.FILENAME))
            assertMetadataReloaded(meta, reloaded)
            assertNoTempFiles(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `corrupted metadata with current layout is repaired without rebuilding the mesh`() {
        val dir = tempDir()
        try {
            val mesh = SpaceTestFixtures.boxRoomMesh()
            val layout = SpaceLayoutBuilder.build(
                mesh,
                SpaceConfigs.forType(SpaceScanType.ROOM),
                coveragePercent = 60,
                depthConfidencePercent = 70
            )!!
            writePly(dir, mesh)
            writeCaptureOutputs(dir)
            File(dir, SpaceLayout.FILENAME).writeText(layout.toText())
            SpaceConfigStore.save(dir, SpaceScanType.ROOM)
            File(dir, SpaceMetadata.FILENAME).writeText("this is not metadata\n\u0000broken")
            val layoutBytes = File(dir, SpaceLayout.FILENAME).readBytes()
            val nonDerivedBefore = snapshotFiles(
                dir,
                excluded = setOf(SpaceLayout.FILENAME, SpaceMetadata.FILENAME, SpaceLayout.SVG_FILENAME)
            )

            val result = SpaceSavedCaptureMigration.migrateWithHooks(dir, null, noMeshHooks())

            assertEquals(SpaceSavedCaptureMigration.Status.MIGRATED, result.status)
            assertEquals("metadata_repaired", result.reason)
            assertNotNull(result.metadata)
            assertEquals(layout.rooms.size, result.metadata!!.roomCount)
            assertEquals(SpaceLayout.SEGMENTATION_VERSION, result.metadata!!.segmentationVersion)
            assertEquals(layout.totalAreaM2, result.metadata!!.totalAreaM2, 1e-4f)
            assertNotNull(SpaceMetadata.load(File(dir, SpaceMetadata.FILENAME)))
            assertArrayEquals(layoutBytes, File(dir, SpaceLayout.FILENAME).readBytes())
            val nonDerivedAfter = snapshotFiles(
                dir,
                excluded = setOf(SpaceLayout.FILENAME, SpaceMetadata.FILENAME, SpaceLayout.SVG_FILENAME)
            )
            assertSnapshotEquals(nonDerivedBefore, nonDerivedAfter)
            assertNoTempFiles(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `truncated metadata header is treated as corrupt and rebuilt from files`() {
        val dir = tempDir()
        try {
            val mesh = SpaceTestFixtures.boxRoomMesh()
            val layout = SpaceLayoutBuilder.build(
                mesh,
                SpaceConfigs.forType(SpaceScanType.ROOM),
                coveragePercent = 60,
                depthConfidencePercent = 70
            )!!
            writePly(dir, mesh)
            writeCaptureOutputs(dir)
            File(dir, SpaceLayout.FILENAME).writeText(layout.toText())
            SpaceConfigStore.save(dir, SpaceScanType.ROOM)
            SpaceCaptureStatsStore.save(
                dir,
                SpaceCaptureStats(
                    coveragePercent = 60,
                    depthConfidencePercent = 70,
                    floorY = 0f,
                    ceilingY = 2.4f,
                    durationMs = 33_000L
                )
            )
            // Header and some fields exist, but the rest of the file is cut off.
            File(dir, SpaceMetadata.FILENAME).writeText(
                "space_meta_v2\nscanType=SPACE\nrooms=1\narea=12.0\n"
            )

            val result = SpaceSavedCaptureMigration.migrateWithHooks(dir, null, noMeshHooks())

            assertEquals(SpaceSavedCaptureMigration.Status.MIGRATED, result.status)
            assertEquals("metadata_repaired", result.reason)
            val meta = result.metadata!!
            assertEquals(SpaceScanType.ROOM, meta.scanType)
            assertEquals(33_000L, meta.durationMs)
            assertEquals(60, meta.coveragePercent)
            assertEquals(70, meta.depthConfidencePercent)
            assertEquals(mesh.triangleCount, meta.triangleCount)
            assertEquals(mesh.vertexCount, meta.vertexCount)
            assertEquals(layout.rooms.size, meta.roomCount)
            assertEquals(layout.totalAreaM2, meta.totalAreaM2, 1e-4f)
            assertTrue(meta.hasTextureAtlas)
            assertTrue(meta.hasTexturedGlb)
            assertTrue(meta.hasTexturedObj)
            assertTrue(meta.frameCount >= 1)
            assertTrue(meta.createdMs > 0L)
            assertNoTempFiles(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `corrupted metadata on a stale capture is rebuilt from the saved mesh`() {
        val dir = tempDir()
        try {
            val mesh = SpaceTestFixtures.furnishedRoomMesh()
            writeLegacyCapture(dir, mesh, roomCount = 4, totalArea = 8.29f, scanType = SpaceScanType.ROOM)
            // Valid header but corrupted essential fields.
            File(dir, SpaceMetadata.FILENAME).writeText(
                "space_meta_v1\nscanType=ROOM\nrooms=not-a-number\n"
            )
            val before = snapshotFiles(
                dir,
                excluded = setOf(SpaceLayout.FILENAME, SpaceMetadata.FILENAME, SpaceLayout.SVG_FILENAME)
            )

            val result = SpaceSavedCaptureMigration.migrate(dir)

            assertEquals(result.reason, SpaceSavedCaptureMigration.Status.MIGRATED, result.status)
            val layout = result.layout!!
            val meta = result.metadata!!
            assertEquals(1, layout.rooms.size)
            assertEquals(1, meta.roomCount)
            assertEquals(SpaceScanType.ROOM, meta.scanType)
            assertEquals(layout.totalAreaM2, meta.totalAreaM2, 1e-4f)
            assertEquals(mesh.triangleCount, meta.triangleCount)
            assertEquals(mesh.vertexCount, meta.vertexCount)
            assertTrue(meta.hasTextureAtlas)
            assertTrue(meta.hasTexturedGlb)
            assertTrue(meta.hasTexturedObj)
            assertNotNull(SpaceMetadata.load(File(dir, SpaceMetadata.FILENAME)))
            assertSnapshotEquals(
                before,
                snapshotFiles(
                    dir,
                    excluded = setOf(SpaceLayout.FILENAME, SpaceMetadata.FILENAME, SpaceLayout.SVG_FILENAME)
                )
            )
            assertNoTempFiles(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `failed regeneration leaves original metadata layout and outputs intact`() {
        val dir = tempDir()
        try {
            writeLegacyCapture(
                dir,
                SpaceTestFixtures.furnishedRoomMesh(),
                roomCount = 4,
                totalArea = 8.29f
            )
            File(dir, "model_mesh.ply").writeText("corrupted mesh data")
            val before = snapshotFiles(dir)

            val result = SpaceSavedCaptureMigration.migrate(dir)

            assertEquals(SpaceSavedCaptureMigration.Status.FAILED, result.status)
            assertEquals("mesh_unavailable", result.reason)
            assertEquals(4, result.metadata?.roomCount)
            assertEquals(4, result.layout?.rooms?.size)
            assertSnapshotEquals(before, snapshotFiles(dir))
            assertNoTempFiles(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `failed layout build preserves original metadata and layout files`() {
        val dir = tempDir()
        try {
            val mesh = SpaceTestFixtures.furnishedRoomMesh()
            writeLegacyCapture(dir, mesh, roomCount = 4, totalArea = 8.29f)
            val before = snapshotFiles(dir)
            val hooks = object : SpaceSavedCaptureMigration.Hooks {
                override fun readMesh(file: File): TriangleMesh? = realReadMesh(file)
                override fun buildLayout(
                    mesh: TriangleMesh,
                    scanType: SpaceScanType,
                    floorYHint: Float?,
                    ceilingYHint: Float?,
                    coveragePercent: Int,
                    depthConfidencePercent: Int
                ): SpaceLayout = throw IllegalStateException("synthetic layout failure")
            }

            val result = SpaceSavedCaptureMigration.migrateWithHooks(dir, null, hooks)

            assertEquals(SpaceSavedCaptureMigration.Status.FAILED, result.status)
            assertEquals("layout_regeneration_failed", result.reason)
            assertSnapshotEquals(before, snapshotFiles(dir))
            assertNoTempFiles(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `failed commit rolls back replaced layout and metadata`() {
        val dir = tempDir()
        try {
            val mesh = SpaceTestFixtures.furnishedRoomMesh()
            writeLegacyCapture(dir, mesh, roomCount = 4, totalArea = 8.29f)
            val originalLayout = File(dir, SpaceLayout.FILENAME).readBytes()
            val originalMeta = File(dir, SpaceMetadata.FILENAME).readBytes()
            val originalSvg = File(dir, SpaceLayout.SVG_FILENAME).readBytes()
            var failedOnce = false
            val hooks = object : SpaceSavedCaptureMigration.Hooks {
                override fun readMesh(file: File): TriangleMesh? = realReadMesh(file)
                override fun buildLayout(
                    mesh: TriangleMesh,
                    scanType: SpaceScanType,
                    floorYHint: Float?,
                    ceilingYHint: Float?,
                    coveragePercent: Int,
                    depthConfidencePercent: Int
                ): SpaceLayout? = SpaceLayoutBuilder.build(
                    mesh,
                    SpaceConfigs.forType(scanType),
                    floorYHint = floorYHint,
                    ceilingYHint = ceilingYHint,
                    coveragePercent = coveragePercent,
                    depthConfidencePercent = depthConfidencePercent
                )

                override fun replaceFile(source: File, target: File): Boolean {
                    if (!failedOnce && target.name == SpaceMetadata.FILENAME) {
                        failedOnce = true
                        return false
                    }
                    return replaceFileAtomically(source, target)
                }
            }

            val result = SpaceSavedCaptureMigration.migrateWithHooks(dir, null, hooks)

            assertEquals(SpaceSavedCaptureMigration.Status.FAILED, result.status)
            assertEquals("write_failed", result.reason)
            assertTrue("synthetic write failure did not trigger", failedOnce)
            assertArrayEquals(originalLayout, File(dir, SpaceLayout.FILENAME).readBytes())
            assertArrayEquals(originalMeta, File(dir, SpaceMetadata.FILENAME).readBytes())
            assertArrayEquals(originalSvg, File(dir, SpaceLayout.SVG_FILENAME).readBytes())
            assertNoTempFiles(dir)
            // The old layout and metadata are still readable after rollback.
            assertEquals(4, SpaceMetadata.load(File(dir, SpaceMetadata.FILENAME))?.roomCount)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `concurrent migration of the same capture runs once`() {
        val dir = tempDir()
        try {
            writeLegacyCapture(
                dir,
                SpaceTestFixtures.furnishedRoomMesh(),
                roomCount = 4,
                totalArea = 8.29f
            )
            val start = java.util.concurrent.CountDownLatch(1)
            val results = java.util.concurrent.ConcurrentLinkedQueue<SpaceSavedCaptureMigration.Result>()
            val threads = (0 until 2).map {
                Thread {
                    start.await()
                    results.add(SpaceSavedCaptureMigration.migrate(dir))
                }.also { it.start() }
            }
            start.countDown()
            threads.forEach { it.join() }

            assertEquals(2, results.size)
            assertEquals(
                1,
                results.count { it.status == SpaceSavedCaptureMigration.Status.MIGRATED }
            )
            assertEquals(
                1,
                results.count { it.status == SpaceSavedCaptureMigration.Status.UP_TO_DATE }
            )
            assertEquals(1, SpaceMetadata.load(File(dir, SpaceMetadata.FILENAME))?.roomCount)
            assertNoTempFiles(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `current schema version marks layouts and older versions are detected as stale`() {
        val dir = tempDir()
        try {
            val mesh = SpaceTestFixtures.boxRoomMesh()
            writeLegacyCapture(dir, mesh, roomCount = 4, totalArea = 8.29f)
            assertEquals(0, SpaceLayout.fromText(File(dir, SpaceLayout.FILENAME).readText())!!.segmentationVersion)
            val metaText = File(dir, SpaceMetadata.FILENAME).readText()
            assertTrue(metaText.startsWith("space_meta_v1"))
            assertFalse(metaText.contains("segmentationVersion="))

            val result = SpaceSavedCaptureMigration.migrate(dir)
            assertEquals(SpaceSavedCaptureMigration.Status.MIGRATED, result.status)
            val current = SpaceLayout.SEGMENTATION_VERSION
            assertEquals(current, result.layout!!.segmentationVersion)
            assertEquals(current, result.metadata!!.segmentationVersion)

            // A saved layout from one algorithm version behind is stale even
            // when its values otherwise look valid.
            val currentLayout = result.layout!!
            val olderLayout = currentLayout.copy(segmentationVersion = current - 1)
            val olderMeta = result.metadata!!.copy(segmentationVersion = current - 1)
            File(dir, SpaceLayout.FILENAME).writeText(olderLayout.toText())
            File(dir, SpaceMetadata.FILENAME).writeText(olderMeta.toText())

            val upgraded = SpaceSavedCaptureMigration.migrate(dir)
            assertEquals(SpaceSavedCaptureMigration.Status.MIGRATED, upgraded.status)
            assertEquals("layout_regenerated", upgraded.reason)
            assertEquals(current, upgraded.layout!!.segmentationVersion)
            assertEquals(current, upgraded.metadata!!.segmentationVersion)
        } finally {
            dir.deleteRecursively()
        }
    }
}
