package com.example.splatter.processor.space

import com.example.splatter.model.SpaceScanType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SpaceCoreTest {

    private fun pose(x: Float, z: Float, yawDeg: Float = 0f): FloatArray {
        val yaw = Math.toRadians(yawDeg.toDouble())
        val c = kotlin.math.cos(yaw).toFloat()
        val s = kotlin.math.sin(yaw).toFloat()
        // Forward = (s, 0, -c); columns X=(c,0,s), Z=(s,0,-c), Y=(0,-1,0) pipeline.
        return floatArrayOf(
            c, 0f, s, 0f,
            0f, -1f, 0f, 0f,
            s, 0f, -c, 0f,
            x, 1.5f, z, 1f
        )
    }

    @Test
    fun `keyframes skip standing-still duplicates and keep movement and rotation`() {
        val frames = ArrayList<SpaceFramePose>()
        var ts = 0L
        var idx = 0
        // 4 identical frames at the origin.
        repeat(4) { frames.add(SpaceFramePose(idx++, ts, pose(0f, 0f, 0f))); ts += 200 }
        // Move 0.05 m steps for 6 frames (0.05, 0.10 ... 0.30).
        for (k in 1..6) { frames.add(SpaceFramePose(idx++, ts, pose(k * 0.05f, 0f, 0f))); ts += 200 }
        // Stand still and rotate 20 degrees a step, 5 frames.
        for (k in 1..5) { frames.add(SpaceFramePose(idx++, ts, pose(0.30f, 0f, k * 20f))); ts += 200 }
        val sel = SpaceKeyframeSelector.select(frames, maxFrames = 100, minTranslationM = 0.10f, minRotationDeg = 12f)
        assertTrue(sel.contains(0))
        assertEquals(0, sel.first())
        // Frames 1..2 (0.0, 0.05) are too close to frame 0; frame at 0.10 is chosen.
        val selectedFrames = sel.map { frames[it] }
        assertTrue(selectedFrames.any { abs(it.cameraX - 0.10f) < 1e-4f })
        assertTrue(selectedFrames.any { abs(it.cameraX - 0.30f) < 1e-4f })
        // Every 20-degree rotation should be selected once rotation starts.
        assertTrue(selectedFrames.count { abs(it.cameraX - 0.30f) < 1e-4f } >= 4)
        // Duplicates at the origin add only the first frame.
        assertEquals(1, selectedFrames.count { abs(it.cameraX) < 1e-5f && abs(it.cameraZ) < 1e-5f })
    }

    @Test
    fun `keyframe selection respects the frame cap and edge cases`() {
        val frames = (0 until 50).map { i -> SpaceFramePose(i, i * 100L, pose(i * 0.1f, 0f, 0f)) }
        val capped = SpaceKeyframeSelector.select(frames, maxFrames = 10, minTranslationM = 0.05f, minRotationDeg = 5f)
        assertEquals(10, capped.size)
        assertEquals(0, capped.first())
        assertEquals(49, capped.last())
        assertTrue(capped == capped.sorted())
        assertEquals(emptyList<Int>(), SpaceKeyframeSelector.select(emptyList(), 5, 0.1f, 10f))
        assertEquals(listOf(0), SpaceKeyframeSelector.select(frames, 1, 0.1f, 10f))
    }

    @Test
    fun `exposure gain brightens dark views and darkens bright views`() {
        val dark = IntArray(64 * 64) { 0xFF303030.toInt() }
        val bright = IntArray(64 * 64) { 0xFFD0D0D0.toInt() }
        val neutral = IntArray(64 * 64) { 0xFF757575.toInt() }
        val darkGain = SpaceExposure.estimateGain(dark, 64, 64)
        val brightGain = SpaceExposure.estimateGain(bright, 64, 64)
        val neutralGain = SpaceExposure.estimateGain(neutral, 64, 64)
        assertTrue("dark gain=${darkGain.r}", darkGain.r > 1.1f && darkGain.g > 1.1f && darkGain.b > 1.1f)
        assertTrue("bright gain=${brightGain.r}", brightGain.r < 0.9f && brightGain.g < 0.9f && brightGain.b < 0.9f)
        assertTrue("neutral gain=${neutralGain.r}", abs(neutralGain.r - 1f) < 0.12f)
        // Gains are clamped even for near-black input.
        val nearlyBlack = IntArray(64 * 64) { 0xFF0B0B0B.toInt() }
        val clamped = SpaceExposure.estimateGain(nearlyBlack, 64, 64)
        assertTrue(clamped.r <= 1.50f && clamped.g <= 1.50f && clamped.b <= 1.50f)
        // No valid samples -> neutral.
        val tooSmall = SpaceExposure.estimateGain(IntArray(4), 2, 2)
        assertEquals(ViewGain.NEUTRAL, tooSmall)
    }

    @Test
    fun `exposure gain uses only pixels with valid depth`() {
        // Half the image is blown-out white with no depth, the other half dark
        // gray with valid depth. Gain must react to the valid dark half only.
        val pixels = IntArray(64 * 64) { i ->
            val x = i % 64
            if (x < 32) 0xFFFFFFFF.toInt() else 0xFF404040.toInt()
        }
        val depth = ShortArray(64 * 64) { i ->
            val x = i % 64
            if (x < 32) 0 else 1500
        }
        val gain = SpaceExposure.estimateGain(pixels, 64, 64, depth, 64, 64)
        assertTrue("valid dark pixels should be brightened, gain=${gain.r}", gain.r > 1.1f)
    }

    @Test
    fun `metadata saves and loads all stats`() {
        val metadata = SpaceMetadata(
            scanType = SpaceScanType.MULTI_ROOM,
            durationMs = 125_000L,
            coveragePercent = 78,
            depthConfidencePercent = 84,
            geometryFrames = 420,
            colorViews = 310,
            frameCount = 600,
            triangleCount = 345_678,
            vertexCount = 210_000,
            roomCount = 3,
            doorwayCount = 2,
            totalAreaM2 = 38.4f,
            totalVolumeM3 = 92.16f,
            ceilingHeightM = 2.4f,
            confidence = SpaceConfidence.HIGH,
            hasTextureAtlas = true,
            hasTexturedGlb = true,
            hasTexturedObj = true,
            createdMs = 1_700_000_000_000L
        )
        val restored = SpaceMetadata.fromText(metadata.toText())
        assertNotNull(restored)
        assertEquals(metadata, restored)
        assertTrue(metadata.summaryLine().contains("Multi-Room Scan"))
        assertTrue(metadata.summaryLine().contains("3 rooms"))
        assertTrue(metadata.summaryLine().contains("38.4 m²"))
        assertEquals("2:05", SpaceMetadata.formatDuration(125_000L))
        assertEquals("45s", SpaceMetadata.formatDuration(45_000L))
        assertEquals(null, SpaceMetadata.fromText("garbage"))
    }

    @Test
    fun `measurement distance and formatting`() {
        val a = floatArrayOf(0f, 0f, 0f)
        val b = floatArrayOf(3f, 4f, 0f)
        assertEquals(5f, SpaceMeasurement.distanceMeters(a, b), 1e-4f)
        assertEquals("5.000 m", SpaceMeasurement.formatDistance(5f))
        assertEquals("42.0 cm", SpaceMeasurement.formatDistance(0.42f))
        assertEquals("—", SpaceMeasurement.formatDistance(Float.NaN))
        assertEquals(0f, SpaceMeasurement.distanceMeters(a, a), 0f)
    }

    @Test
    fun `confidence grades follow score thresholds`() {
        assertEquals(SpaceConfidence.HIGH, SpaceConfidence.fromScore(70))
        assertEquals(SpaceConfidence.HIGH, SpaceConfidence.fromScore(100))
        assertEquals(SpaceConfidence.MEDIUM, SpaceConfidence.fromScore(69))
        assertEquals(SpaceConfidence.MEDIUM, SpaceConfidence.fromScore(40))
        assertEquals(SpaceConfidence.LOW, SpaceConfidence.fromScore(39))
        assertEquals(SpaceConfidence.LOW, SpaceConfidence.fromScore(0))
        assertTrue(SpaceConfidence.HIGH.detail.contains("check"))
    }
}
