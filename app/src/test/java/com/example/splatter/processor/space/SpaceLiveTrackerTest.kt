package com.example.splatter.processor.space

import com.example.splatter.model.SpaceScanType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpaceLiveTrackerTest {

    private fun tracker(type: SpaceScanType = SpaceScanType.SPACE): SpaceLiveTracker {
        val config = SpaceConfigs.forType(type)
        // 120 cells * 0.12 m = 14.4 m span, enough for the test rooms.
        return SpaceLiveTracker(
            config = config,
            gridCells = 120,
            rebuildIntervalMs = 0L,
            maxLivePoints = 6_000
        )
    }

    private fun feedSingleRoom(tracker: SpaceLiveTracker, startMs: Long = 1_000L): SpaceLiveSnapshot {
        var ts = startMs
        var snap = SpaceLiveSnapshot.empty(SpaceConfigs.forType(SpaceScanType.SPACE))
        // Camera in the middle of a 4 x 3 x 2.4 m room, at eye height.
        for (yaw in listOf(0, 90, 180, 270)) {
            snap = tracker.addSample(SpaceTestFixtures.boxRoomSample(0f, 1.5f, 0f, yaw.toFloat(), -35f, ts))
            ts += 600L
        }
        for (yaw in listOf(0, 90, 180, 270)) {
            snap = tracker.addSample(SpaceTestFixtures.boxRoomSample(0f, 1.5f, 0f, yaw.toFloat(), 35f, ts))
            ts += 600L
        }
        for (yaw in listOf(45, 135, 225, 315)) {
            snap = tracker.addSample(SpaceTestFixtures.boxRoomSample(0f, 1.5f, 0f, yaw.toFloat(), 0f, ts))
            ts += 600L
        }
        return snap
    }

    @Test
    fun `empty or invalid sample is ignored safely`() {
        val tracker = tracker()
        val empty = SpaceDepthSample(
            timestampMs = 10L, depthMm = ShortArray(0), width = 0, height = 0,
            posePipeline = FloatArray(16), fx = 50f, fy = 50f, cx = 0f, cy = 0f,
            cameraX = 0f, cameraY = 1.5f, cameraZ = 0f
        )
        val snap = tracker.addSample(empty)
        assertEquals(0, snap.samples)
        assertEquals(0, snap.roomCount)
        assertEquals(0, snap.livePoints.count)
        assertEquals("Scanning", snap.currentRoomName)
    }

    @Test
    fun `live room tracker builds floor walls ceiling coverage and one room`() {
        val tracker = tracker(SpaceScanType.SPACE)
        val snap = feedSingleRoom(tracker)
        assertTrue("floor plane hint is used", snap.floorKnown)
        assertEquals(0f, snap.floorY, 0.05f)
        assertEquals(2.4f, snap.ceilingY, 0.15f)
        assertTrue("floor surface is seen", snap.hasFloor)
        assertTrue("wall surface is seen", snap.hasWalls)
        assertTrue("ceiling surface is seen", snap.hasCeiling)
        assertTrue("coverage is non-trivial: ${snap.coveragePercent}", snap.coveragePercent >= 25)
        assertTrue("floor coverage=${snap.floorCoveredPercent}", snap.floorCoveredPercent >= 35)
        assertTrue("wall coverage=${snap.wallCoveredPercent}", snap.wallCoveredPercent >= 25)
        assertTrue("ceiling coverage=${snap.ceilingCoveredPercent}", snap.ceilingCoveredPercent >= 15)
        // 4 x 3 m room = 12 m2, with grid / wall rounding allowance.
        assertTrue("floor area=${snap.floorAreaM2}", snap.floorAreaM2 in 9.5f..14.5f)
        assertEquals(1, snap.roomCount)
        assertEquals(1, snap.currentRoomId)
        assertEquals("Room", snap.currentRoomName)
        assertEquals(1, snap.rooms.size)
        assertTrue("room area=${snap.rooms[0].areaM2}", snap.rooms[0].areaM2 in 9.0f..14.5f)
        assertTrue("live overlay cloud has points", snap.livePoints.count > 200)
        assertTrue("points are finite", snap.livePoints.positions.all { it.isFinite() })
        assertTrue("depth confidence is tracked", snap.depthConfidencePercent in 70..95)
        assertTrue("valid depth is tracked", snap.validDepthPercent >= 80)
        assertTrue("maps are published", snap.coverageFlags.size == 120 * 120)
        assertTrue("room grid is published", snap.roomAtCell.size == 120 * 120)
        assertTrue("ready hint becomes true for a covered room", snap.readyToFinish)
        assertEquals(0, snap.unscannedGapCells)
        // Counts must stay in step with the cap.
        assertTrue(snap.livePoints.count <= 6_000)
    }

    @Test
    fun `floor is estimated without ARCore plane hints`() {
        val tracker = tracker(SpaceScanType.SPACE)
        var snap = SpaceLiveSnapshot.empty(SpaceConfigs.forType(SpaceScanType.SPACE))
        var ts = 1_000L
        for (yaw in listOf(0, 90, 180, 270)) {
            snap = tracker.addSample(
                SpaceTestFixtures.boxRoomSample(
                    0f, 1.5f, 0f, yaw.toFloat(), -35f, ts,
                    floorYHint = null, ceilingYHint = null
                )
            )
            ts += 600L
        }
        assertTrue("floor becomes known from samples", snap.floorKnown)
        assertTrue("floor y near 0: ${snap.floorY}", kotlin.math.abs(snap.floorY) <= 0.18f)
        assertTrue("floor area measured: ${snap.floorAreaM2}", snap.floorAreaM2 > 2f)
        assertTrue(snap.hasFloor)
    }

    @Test
    fun `single room with a tall wardrobe stays one live room`() {
        val tracker = tracker(SpaceScanType.SPACE)
        var ts = 1_000L
        var snap = tracker.snapshot()
        val cameras = listOf(
            Triple(1.25f, 1.5f, 1.2f),
            Triple(1.25f, 1.5f, 0.0f),
            Triple(1.25f, 1.5f, -1.2f)
        )
        for ((cx, cy, cz) in cameras) {
            for (pitch in listOf(-35f, 0f, 35f)) {
                for (yaw in listOf(0, 90, 180, 270)) {
                    snap = tracker.addSample(
                        SpaceTestFixtures.furnishedRoomSample(cx, cy, cz, yaw.toFloat(), pitch, ts)
                    )
                    ts += 600L
                }
            }
        }
        assertTrue("some geometry is captured", snap.floorAreaM2 > 2f)
        assertEquals("one physical room must not split around furniture: ${snap.rooms.map { it.areaM2 }}", 1, snap.roomCount)
        assertEquals(1, snap.currentRoomId)
        assertEquals("Room", snap.currentRoomName)
        assertTrue("room area=${snap.rooms[0].areaM2}", snap.rooms[0].areaM2 in 10f..16f)
    }

    @Test
    fun `two rooms joined by a doorway split into separate sections`() {
        val tracker = tracker(SpaceScanType.MULTI_ROOM)
        var ts = 1_000L
        var snap = tracker.snapshot()
        // Scan room A around (-2, 1.5, 0).
        for (yaw in listOf(0, 90, 180, 270)) {
            snap = tracker.addSample(SpaceTestFixtures.twoRoomSample(-2f, 1.5f, 0f, yaw.toFloat(), -35f, ts)); ts += 600L
        }
        for (yaw in listOf(0, 90, 180, 270)) {
            snap = tracker.addSample(SpaceTestFixtures.twoRoomSample(-2f, 1.5f, 0f, yaw.toFloat(), 35f, ts)); ts += 600L
        }
        for (yaw in listOf(0, 90, 180, 270)) {
            snap = tracker.addSample(SpaceTestFixtures.twoRoomSample(-2f, 1.5f, 0f, yaw.toFloat(), 0f, ts)); ts += 600L
        }
        assertTrue("room A is detected: count=${snap.roomCount}", snap.roomCount >= 1)
        assertTrue("camera is in room 1: id=${snap.currentRoomId}", snap.currentRoomId == 1)

        // Walk through the doorway into room B around (2, 1.5, 0).
        for (yaw in listOf(0, 90, 180, 270)) {
            snap = tracker.addSample(SpaceTestFixtures.twoRoomSample(2f, 1.5f, 0f, yaw.toFloat(), -35f, ts)); ts += 600L
        }
        for (yaw in listOf(0, 90, 180, 270)) {
            snap = tracker.addSample(SpaceTestFixtures.twoRoomSample(2f, 1.5f, 0f, yaw.toFloat(), 35f, ts)); ts += 600L
        }
        for (yaw in listOf(0, 90, 180, 270)) {
            snap = tracker.addSample(SpaceTestFixtures.twoRoomSample(2f, 1.5f, 0f, yaw.toFloat(), 0f, ts)); ts += 600L
        }
        assertTrue("two rooms are split at the doorway: count=${snap.roomCount}, areas=${snap.rooms.map { it.areaM2 }}",
            snap.roomCount in 2..3)
        assertEquals(2, snap.currentRoomId)
        assertEquals("Room 2", snap.currentRoomName)
        assertTrue("combined floor area near 32 m2: ${snap.floorAreaM2}", snap.floorAreaM2 in 24f..40f)
        val totalRoomArea = snap.rooms.sumOf { it.areaM2.toDouble() }.toFloat()
        assertTrue("room areas sum near 32 m2: $totalRoomArea", totalRoomArea in 24f..40f)
        assertTrue("rooms are left-to-right", snap.rooms[0].centerX < snap.rooms[1].centerX)
    }

    @Test
    fun `outdoor coverage does not wait for a ceiling`() {
        val tracker = tracker(SpaceScanType.OUTDOOR)
        val config = SpaceConfigs.forType(SpaceScanType.OUTDOOR)
        // Use a taller synthetic yard: reuse the two-room ray world with no
        // ceiling requirement by feeding low pitch samples from a 4x3 box at
        // 2.4 m; the tracker's outdoor mode must ignore the ceiling band.
        var ts = 1_000L
        var snap = SpaceLiveSnapshot.empty(config)
        for (yaw in listOf(0, 90, 180, 270)) {
            snap = tracker.addSample(SpaceTestFixtures.boxRoomSample(0f, 1.5f, 0f, yaw.toFloat(), -30f, ts)); ts += 600L
        }
        assertTrue(snap.hasFloor)
        assertTrue(snap.hasWalls)
        assertFalse("outdoor mode does not require a ceiling", snap.hasCeiling)
        assertEquals(100, snap.ceilingCoveredPercent)
    }
}
