package com.example.splatter.processor.space

import com.example.splatter.processor.mesh.DepthFrame
import com.example.splatter.processor.mesh.MeshColorBaker
import com.example.splatter.processor.mesh.PhotoView
import com.example.splatter.processor.mesh.TriangleMesh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.sqrt

class SpaceQualityRegressionTest {

    private fun cameraPoseAt(x: Float = 0f, z: Float = -3f): FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, -1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        x, 0f, z, 1f
    )

    /** Camera on the +Z side of the origin, looking toward -Z. */
    private fun cameraPoseLookingNegativeZ(z: Float = 3f): FloatArray = floatArrayOf(
        -1f, 0f, 0f, 0f,
        0f, -1f, 0f, 0f,
        0f, 0f, -1f, 0f,
        0f, 0f, z, 1f
    )

    private fun identityPose(): FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f
    )

    private fun pose(x: Float, z: Float, yawDeg: Float = 0f): FloatArray {
        val yaw = Math.toRadians(yawDeg.toDouble())
        val c = kotlin.math.cos(yaw).toFloat()
        val s = kotlin.math.sin(yaw).toFloat()
        return floatArrayOf(
            c, 0f, s, 0f,
            0f, -1f, 0f, 0f,
            s, 0f, -c, 0f,
            x, 1.5f, z, 1f
        )
    }

    private fun planeMesh(normalPlusZ: Boolean = false): TriangleMesh {
        val positions = floatArrayOf(
            -1f, 1f, 0f,
            1f, 1f, 0f,
            1f, -1f, 0f,
            -1f, -1f, 0f
        )
        val triangles = if (normalPlusZ) {
            intArrayOf(0, 2, 1, 0, 3, 2)
        } else {
            intArrayOf(0, 1, 2, 0, 2, 3)
        }
        val mesh = TriangleMesh(positions, FloatArray(12) { 0.5f }, triangles)
        mesh.computeNormals()
        return mesh
    }

    /** Long sideways wall: left triangle and right triangle share an edge. */
    private fun longWallMesh(): TriangleMesh {
        val positions = floatArrayOf(
            -1f, 1f, 0f,
            0f, 1f, 0f,
            0f, -1f, 0f,
            3f, 1f, 0f,
            3f, -1f, 0f
        )
        val mesh = TriangleMesh(positions, FloatArray(15) { 0.5f }, intArrayOf(0, 1, 2, 1, 3, 4))
        mesh.computeNormals()
        return mesh
    }

    private fun wideViewMeta(pose: FloatArray): AtlasViewMeta = AtlasViewMeta(
        pose = pose,
        fx = 400f, fy = 400f, cx = 1000f, cy = 240f,
        imgWidth = 2000, imgHeight = 480,
        gainR = 1f, gainG = 1f, gainB = 1f
    )

    /** Small wall above the centered 16:9 depth crop, facing camera at -Z. */
    private fun highWallMesh(): TriangleMesh {
        val positions = floatArrayOf(
            -0.2f, 1.8f, 0f,
            0.2f, 1.8f, 0f,
            0.2f, 1.4f, 0f,
            -0.2f, 1.4f, 0f
        )
        val mesh = TriangleMesh(positions, FloatArray(12) { 0.5f }, intArrayOf(0, 1, 2, 0, 2, 3))
        mesh.computeNormals()
        return mesh
    }

    private fun cropDepthWithTopOccluder(): ShortArray {
        val depth = ShortArray(160 * 90) { 3000 }
        for (row in 0 until 15) {
            for (col in 0 until 160) depth[row * 160 + col] = 1000
        }
        return depth
    }

    private fun viewMeta(
        pose: FloatArray = cameraPoseAt(),
        depthMm: ShortArray? = null,
        depthWidth: Int = if (depthMm != null) 160 else 0,
        depthHeight: Int = if (depthMm != null) 90 else 0
    ): AtlasViewMeta = AtlasViewMeta(
        pose = pose,
        fx = 400f, fy = 400f, cx = 320f, cy = 240f,
        imgWidth = 640, imgHeight = 480,
        depthMm = depthMm, depthWidth = depthWidth, depthHeight = depthHeight,
        gainR = 1f, gainG = 1f, gainB = 1f
    )

    private fun solidPixels(color: Int = 0xFF808080.toInt()): IntArray = IntArray(640 * 480) { color }

    // ---- tracking ----

    @Test
    fun `isolated tracking jump is flagged but smooth fast motion is kept`() {
        val frames = ArrayList<SpaceFramePose>()
        var ts = 0L
        for (i in 0 until 30) {
            val x = when {
                i < 10 -> 0f
                i == 10 -> 0.30f
                else -> 0.30f + (i - 10) * 0.005f
            }
            frames.add(SpaceFramePose(i, ts, pose(x, 0f, 0f)))
            ts += 165
        }
        assertEquals(setOf(10), SpaceKeyframeSelector.motionOutlierIndices(frames))

        // A yaw spike is also rejected.
        val rotFrames = (0 until 30).map { i ->
            val yaw = when {
                i < 10 -> 0f
                i == 10 -> 50f
                else -> 50f + (i - 10) * 0.5f
            }
            SpaceFramePose(i, i * 165L, pose(0f, 0f, yaw))
        }
        assertEquals(setOf(10), SpaceKeyframeSelector.motionOutlierIndices(rotFrames))

        // 0.8 m/s smooth walk: same speed in every neighbour, must not be flagged.
        val fast = (0 until 30).map { i ->
            SpaceFramePose(i, i * 200L, pose(i * 0.16f, 0f, 0f))
        }
        assertTrue(SpaceKeyframeSelector.motionOutlierIndices(fast).isEmpty())

        // A long capture gap is not a single-frame tracking jump.
        val gap = (0 until 10).map { i ->
            SpaceFramePose(i, i * 200L, pose(if (i < 5) 0f else 0.5f, 0f, 0f))
        }
        val withGap = gap.mapIndexed { i, f ->
            SpaceFramePose(i, if (i >= 5) f.timestampMs + 8_000L else f.timestampMs, f.pose)
        }
        assertFalse(5 in SpaceKeyframeSelector.motionOutlierIndices(withGap))
    }

    @Test
    fun `depth overlap is small for aligned frames and large for a tracking jump`() {
        val prev = DepthFrame(ShortArray(24 * 24) { 3000 }, 24, 24, identityPose(), 20f, 20f, 11.5f, 11.5f)
        val aligned = SpaceDepthOverlap.evaluate(prev, prev, 0.3f, 5f, sampleStep = 1)!!
        assertTrue(aligned.samples > 100)
        assertEquals(0f, aligned.medianAbsErrorM, 1e-5f)
        assertEquals(1f, aligned.inlierFraction, 1e-4f)

        val movedPose = identityPose().copyOf()
        movedPose[14] = 0.30f // camera jumped 30 cm forward
        val moved = DepthFrame(ShortArray(24 * 24) { 3000 }, 24, 24, movedPose, 20f, 20f, 11.5f, 11.5f)
        val jump = SpaceDepthOverlap.evaluate(prev, moved, 0.3f, 5f, sampleStep = 1)!!
        assertEquals(0.30f, jump.medianAbsErrorM, 0.01f)
        assertTrue("inlier share=${jump.inlierFraction}", jump.inlierFraction < 0.25f)
        assertTrue("gate threshold must reject this jump", jump.medianAbsErrorM > 0.15f && jump.inlierFraction < 0.25f)
    }

    // ---- atlas and colour fixes ----

    @Test
    fun `atlas rejects a view that only sees the back side of a wall`() {
        val mesh = planeMesh(normalPlusZ = true)
        // Camera at z=-3 looking +Z sees the back side (normal points +Z).
        assertNull(SpaceTextureAtlas.prepare(mesh, listOf(viewMeta(cameraPoseAt())), maxSize = 512))

        val front = SpaceTextureAtlas.prepare(
            mesh,
            listOf(viewMeta(cameraPoseLookingNegativeZ())),
            maxSize = 512
        )
        assertNotNull("front-facing view should be accepted", front)
        assertEquals(listOf(0), front!!.viewsNeeded().toList())
        front.rasterizeView(0, solidPixels(), 640, 480)
        val result = front.finish()
        assertTrue(result.valid)
        assertEquals(2, result.paintedTriangles)
        assertEquals(1, result.assignedViewCount)
    }

    @Test
    fun `depth occlusion ignores camera pixels outside the centered crop`() {
        val mesh = highWallMesh()
        val depth = cropDepthWithTopOccluder()
        val builder = SpaceTextureAtlas.prepare(mesh, listOf(viewMeta(depthMm = depth)), maxSize = 512)
        assertNotNull("mesh above the depth crop must not sample the crop border", builder)
        builder!!.rasterizeView(0, solidPixels(0xFF336699.toInt()), 640, 480)
        val result = builder.finish()
        assertTrue(result.valid)
        assertEquals(2, result.paintedTriangles)
    }

    @Test
    fun `colour baker ignores depth samples outside the centered crop`() {
        val mesh = highWallMesh()
        val baker = MeshColorBaker(mesh, sharpColors = true)
        baker.bakeView(
            PhotoView(
                pixels = solidPixels(0xFFFF0000.toInt()),
                width = 640, height = 480,
                pose = cameraPoseAt(),
                fx = 400f, fy = 400f, cx = 320f, cy = 240f,
                depthMm = cropDepthWithTopOccluder(),
                depthWidth = 160, depthHeight = 90
            )
        )
        baker.applyTo(mesh)
        for (i in 0 until mesh.vertexCount) {
            assertTrue("vertex $i should be red", mesh.colors[i * 3] > 0.9f)
            assertTrue("vertex $i should be red", mesh.colors[i * 3 + 1] < 0.1f)
        }
    }

    private fun noisyWallMesh(n: Int = 16, spacing: Float = 0.1f, amplitude: Float = 0.02f): TriangleMesh {
        val side = n + 1
        val positions = FloatArray(side * side * 3)
        for (j in 0..n) {
            for (i in 0..n) {
                val idx = (j * side + i) * 3
                positions[idx] = (i - n / 2f) * spacing
                positions[idx + 1] = (n / 2f - j) * spacing
                positions[idx + 2] = amplitude * kotlin.math.sin(i * 1.9f + j * 2.7f)
            }
        }
        val triangles = IntArray(n * n * 6)
        var t = 0
        for (j in 0 until n) {
            for (i in 0 until n) {
                val a = j * side + i
                val b = a + 1
                val c = (j + 1) * side + i + 1
                val d = (j + 1) * side + i
                triangles[t++] = a; triangles[t++] = b; triangles[t++] = c
                triangles[t++] = a; triangles[t++] = c; triangles[t++] = d
            }
        }
        val mesh = TriangleMesh(positions, FloatArray(side * side * 3) { 0.5f }, triangles)
        mesh.computeNormals()
        return mesh
    }

    @Test
    fun `atlas reassigns a weak triangle in a chart to its own better view`() {
        val mesh = longWallMesh()
        val views = listOf(
            wideViewMeta(cameraPoseAt(x = -0.5f, z = -1.6f)),
            wideViewMeta(cameraPoseAt(x = 2f, z = -2.5f))
        )
        val builder = SpaceTextureAtlas.prepare(mesh, views, maxSize = 512)
        assertNotNull(builder)
        // The chart picks view 0. The far-right triangle is too oblique there,
        // so the per-triangle fallback must pick view 1 instead of keeping 0.
        assertEquals(listOf(0, 1), builder!!.viewsNeeded().toList())
    }

    @Test
    fun `exposure gain ignores bright pixels outside the depth crop`() {
        val pixels = IntArray(640 * 480) { i ->
            val y = i / 640
            if (y < 60 || y >= 420) 0xFFD0D0D0.toInt() else 0xFF505050.toInt()
        }
        val depth = ShortArray(160 * 90) { 1500 }
        val gain = SpaceExposure.estimateGain(pixels, 640, 480, depth, 160, 90, sampleStep = 8)
        assertTrue("dark in-crop pixels must drive the gain: ${gain.r}", gain.r > 1.2f)
    }

    @Test
    fun `confidence loader validates saved dimensions and accepts legacy scans`() {
        val dir = Files.createTempDirectory("space-confidence").toFile()
        try {
            val bytes = ByteArray(15) { (it * 7).toByte() }
            File(dir, "confidence_42.raw").writeBytes(bytes)
            File(dir, "confdims_42.txt").writeText("5,3")
            assertTrue(
                "matching dims should load",
                loadConfidenceFile(dir, 42L, 5, 3)!!.contentEquals(bytes)
            )
            File(dir, "confdims_42.txt").writeText("3,5")
            assertNull("swapped dims must be rejected", loadConfidenceFile(dir, 42L, 5, 3))
            File(dir, "confdims_42.txt").delete()
            assertTrue(
                "legacy scan without confdims still loads",
                loadConfidenceFile(dir, 42L, 5, 3)!!.contentEquals(bytes)
            )
            File(dir, "confdims_42.txt").writeText("bad,3")
            assertNull("malformed dims must be rejected", loadConfidenceFile(dir, 42L, 5, 3))
            File(dir, "confdims_42.txt").writeText("5,3")
            assertNull("wrong byte count must be rejected", loadConfidenceFile(dir, 42L, 4, 3))
            assertNull("missing mask returns null", loadConfidenceFile(dir, 99L, 5, 3))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `noisy surface groups into few charts and keeps a usable texel density`() {
        val mesh = noisyWallMesh()
        val builder = SpaceTextureAtlas.prepare(mesh, listOf(viewMeta()), maxSize = 512)
        assertNotNull(builder)
        builder!!.rasterizeView(0, solidPixels(), 640, 480)
        val result = builder.finish()
        assertTrue("atlas valid, painted ${result.paintedTriangles}/${result.totalTriangles}", result.valid)
        assertTrue("noisy wall should not fragment: charts=${result.chartCount}", result.chartCount in 1..8)
        val area = SpaceMeshStats.summarize(mesh).surfaceAreaM2
        val density = sqrt(result.chartTriangleTexels / area)
        assertTrue("texel density=${density}px/m", density > 100f)
    }

    // ---- diagnostics ----

    @Test
    fun `diagnostics builder serializes sections and mesh stats report topology`() {
        val positions = floatArrayOf(
            0f, 0f, 0f,
            1f, 0f, 0f,
            1f, 0f, 1f,
            0f, 0f, 1f
        )
        val mesh = TriangleMesh(positions, FloatArray(12) { 0.5f }, intArrayOf(0, 1, 2, 0, 2, 3))
        val stats = SpaceMeshStats.summarize(mesh)
        assertEquals(2, stats.triangles)
        assertEquals(4, stats.uniquePositions)
        assertEquals(4, stats.boundaryEdges)
        assertEquals(1, stats.manifoldEdges)
        assertEquals(0, stats.nonManifoldEdges)
        assertEquals(1, stats.connectedComponents)
        assertEquals(1f, stats.surfaceAreaM2, 1e-4f)
        assertEquals(1f, stats.bboxMaxX, 1e-5f)
        assertEquals(1f, stats.bboxMaxZ, 1e-5f)

        val builder = SpaceDiagnosticsBuilder()
        builder.section("capture")
        builder.line("frames", 12)
        builder.line("depth_fx", 108.168f)
        builder.section("mesh")
        builder.line("triangles", stats.triangles)
        val text = builder.build()
        assertTrue(text.contains("[capture]\nframes=12\n"))
        assertTrue(text.contains("[mesh]\ntriangles=2\n"))

        val report = SpaceDiagnosticsReport()
        report.scanTypeId = "multi_room"
        report.frames = 10
        report.failureReason = "no_depth_frames"
        report.errorDetail = "test detail"
        report.atlasStatus = "no_color_views"
        report.recordGain(1.2f, 1.0f, 0.9f)
        report.recordGain(1.1f, 1.05f, 0.95f)
        val failedText = report.build()
        assertTrue(failedText.contains("[result]\nstatus=failed\nreason=no_depth_frames\nerror=test detail\n"))
        assertTrue(failedText.contains("[mesh]\navailable=false\n"))
        assertTrue(failedText.contains("atlas_status=no_color_views\n"))
        assertTrue(failedText.contains("gain_r_min=1.1\n"))
        assertTrue(failedText.contains("gain_b_max=0.95\n"))

        val dir = Files.createTempDirectory("space-diagnostics").toFile()
        try {
            SpaceDiagnostics.save(dir, text)
            assertEquals(text, File(dir, SpaceDiagnostics.FILENAME).readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
