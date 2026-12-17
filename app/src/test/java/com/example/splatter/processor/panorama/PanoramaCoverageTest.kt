package com.example.splatter.processor.panorama

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanoramaCoverageTest {

    @Test
    fun cellLayoutHasTwelveColumnsAndThreePitchBands() {
        assertEquals(0, PanoramaCoverage.cellFor(13.75f, 35f))
        assertEquals(11, PanoramaCoverage.cellFor(345f, 35f))
        assertEquals(12, PanoramaCoverage.cellFor(0f, 0f))
        assertEquals(23, PanoramaCoverage.cellFor(359.9f, 19.9f))
        assertEquals(24, PanoramaCoverage.cellFor(5f, -20f))
        assertEquals(35, PanoramaCoverage.cellFor(355f, -80f))
        // Wrapping yaw stays in range.
        assertEquals(23, PanoramaCoverage.cellFor(-0.1f, 0f))
        assertEquals(12, PanoramaCoverage.cellFor(360f, 0f))
    }

    @Test
    fun fullLevelTurnCompletesTheStitchableRing() {
        val ring = (0 until 36 step 3).map { PanoramaCoverage.cellFor(it * 360f / 36f, 0f) }.toSet()
        assertEquals(12, ring.size)
        assertTrue(PanoramaCoverage.RING_CELLS.containsAll(ring))
        assertTrue(PanoramaCoverage.ringComplete(ring))
        assertTrue(PanoramaCoverage.guidance(ring).contains("Ring done"))
        assertTrue(PanoramaCoverage.guidance(ring).contains("tilt up"))

        val onlyNine = ring.take(9).toSet()
        assertFalse(PanoramaCoverage.ringComplete(onlyNine))
        assertTrue(PanoramaCoverage.guidance(onlyNine).contains("ring 9/12"))
    }

    @Test
    fun guidanceMovesFromRingToPolesToDone() {
        val ring = PanoramaCoverage.RING_CELLS
        val withUp = ring + PanoramaCoverage.UP_CELLS.take(5)
        assertTrue(PanoramaCoverage.guidance(withUp).contains("tilt down"))
        val withDown = withUp + PanoramaCoverage.DOWN_CELLS.take(5)
        assertTrue(PanoramaCoverage.guidance(withDown).contains("Full sphere covered"))
    }

    @Test
    fun panoramaAutoCaptureWaitsForAngleWhileNormalCaptureUsesTime() {
        assertTrue(PanoramaCoverage.shouldAutoCapture(false, 100L, 0f, 100L))
        assertFalse(PanoramaCoverage.shouldAutoCapture(false, 99L, 90f, 100L))
        // Panorama ignores a tiny wobble even after plenty of time.
        assertFalse(PanoramaCoverage.shouldAutoCapture(true, 500L, 2.5f, 100L))
        // But saves after a real turn.
        assertTrue(PanoramaCoverage.shouldAutoCapture(true, 160L, 4.2f, 100L))
    }

    @Test
    fun yawDeltaWrapsAcrossNorth() {
        assertEquals(20f, PanoramaCoverage.yawDeltaDegrees(170f, -170f), 0.5f)
        assertEquals(340f, PanoramaCoverage.yawDeltaDegrees(-170f, 170f), 0.5f)
        val (yaw, pitch) = PanoramaCoverage.yawPitchDegrees(0f, 1f, 0f)
        assertEquals(0f, yaw, 0.01f)
        assertEquals(90f, pitch, 0.01f)
        val angle = PanoramaCoverage.angleBetweenDegrees(0f, 0f, 1f, 1f, 0f, 0f)
        assertEquals(90f, angle, 0.1f)
    }
}
