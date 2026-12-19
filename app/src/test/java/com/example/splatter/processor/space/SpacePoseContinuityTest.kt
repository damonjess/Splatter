package com.example.splatter.processor.space

import com.example.splatter.processor.mesh.DepthFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Regression tests for Phase 6A camera-pose continuity.
 *
 * The pose tests use deterministic smooth trajectories with a known spike,
 * known persistent coordinate shift or rapid normal motion. The alignment
 * tests use depth frames rendered from the synthetic box room, so a reliable
 * segment and an unrelated segment can both be checked.
 */
class SpacePoseContinuityTest {

    private fun poseFrame(
        index: Int,
        timestampMs: Long,
        x: Float,
        y: Float = 1.4f,
        z: Float = 0f,
        yawDeg: Float = 0f,
        pitchDeg: Float = 0f
    ): SpaceFramePose = SpaceFramePose(
        index,
        timestampMs,
        SpaceTestFixtures.pipelinePose(x, y, z, yawDeg, pitchDeg)
    )

    private fun continuousFrames(
        count: Int,
        stepX: Float = 0.03f,
        stepYawDeg: Float = 0f,
        dtMs: Long = 165L,
        startMs: Long = 1_000L
    ): List<SpaceFramePose> {
        val out = ArrayList<SpaceFramePose>(count)
        var x = 0f
        var yaw = 0f
        var ts = startMs
        for (i in 0 until count) {
            out.add(poseFrame(i, ts, x, yawDeg = yaw))
            x += stepX
            yaw += stepYawDeg
            ts += dtMs
        }
        return out
    }

    private fun shiftedFrames(
        count: Int,
        boundary: Int,
        jumpM: Float,
        jumpYawDeg: Float = 0f
    ): List<SpaceFramePose> {
        require(boundary in 1 until count)
        val out = ArrayList<SpaceFramePose>(count)
        var x = 0f
        var yaw = 0f
        var ts = 1_000L
        for (i in 0 until count) {
            if (i > 0) {
                if (i == boundary) {
                    x += jumpM
                    yaw += jumpYawDeg
                } else {
                    x += 0.03f
                    yaw += 0.5f
                }
            }
            out.add(poseFrame(i, ts, x, yawDeg = yaw))
            ts += 165L
        }
        return out
    }

    private fun overlapProbe(result: SpacePoseContinuity.DepthProbeResult, calls: AtomicInteger? = null) =
        SpacePoseContinuity.DepthProbe { _ ->
            calls?.incrementAndGet()
            result
        }

    // ---- detection tests ----

    @Test
    fun `1 normal continuous camera trajectory has no discontinuity`() {
        val frames = continuousFrames(60, stepX = 0.04f, stepYawDeg = 1.2f)
        val analysis = SpacePoseContinuity.analyze(frames, overlapProbe(SpacePoseContinuity.DepthProbeResult.UNKNOWN))
        assertTrue("unexpected discontinuities: ${analysis.discontinuities}", analysis.discontinuities.isEmpty())
        assertTrue("unexpected isolated outliers: ${analysis.isolatedOutliers}", analysis.isolatedOutliers.isEmpty())
        assertEquals(listOf(0..59), analysis.segments)
    }

    @Test
    fun `2 single isolated pose spike returns to the original trajectory`() {
        val frames = ArrayList<SpaceFramePose>()
        for (i in 0 until 41) {
            val spike = if (i == 20) 1.25f else 0f
            frames.add(poseFrame(i, 1_000L + i * 165L, i * 0.03f + spike))
        }
        val calls = AtomicInteger()
        val analysis = SpacePoseContinuity.analyze(
            frames,
            overlapProbe(SpacePoseContinuity.DepthProbeResult.UNKNOWN, calls)
        )
        assertEquals(setOf(20), analysis.isolatedOutliers)
        assertEquals(1, analysis.isolatedEvents.size)
        assertEquals(20, analysis.isolatedEvents[0].boundaryIndex)
        assertTrue("spike must not split the trajectory", analysis.discontinuities.isEmpty())
        assertEquals(listOf(0..40), analysis.segments)
        assertEquals("isolated spike must not need a depth probe", 0, calls.get())
    }

    @Test
    fun `3 persistent 1 point 93 metre position shift is detected`() {
        val frames = shiftedFrames(count = 45, boundary = 18, jumpM = 1.93f)
        val calls = AtomicInteger()
        val analysis = SpacePoseContinuity.analyze(
            frames,
            overlapProbe(SpacePoseContinuity.DepthProbeResult.INCONSISTENT, calls)
        )
        assertEquals(1, analysis.discontinuities.size)
        val event = analysis.discontinuities[0]
        assertEquals(SpacePoseContinuity.Kind.PERSISTENT_SHIFT, event.kind)
        assertEquals(18, event.boundaryIndex)
        assertEquals(1.93f, event.translationM, 0.01f)
        assertEquals(SpacePoseContinuity.DepthProbeResult.INCONSISTENT, event.depthProbe)
        assertEquals(listOf(0..17, 18..44), analysis.segments)
        assertEquals(1, calls.get())
    }

    @Test
    fun `4 persistent 2 point 13 metre position shift is detected`() {
        val frames = shiftedFrames(count = 45, boundary = 21, jumpM = 2.13f)
        val analysis = SpacePoseContinuity.analyze(
            frames,
            overlapProbe(SpacePoseContinuity.DepthProbeResult.INCONSISTENT)
        )
        assertEquals(1, analysis.discontinuities.size)
        val event = analysis.discontinuities[0]
        assertEquals(21, event.boundaryIndex)
        assertEquals(2.13f, event.translationM, 0.01f)
        assertEquals(listOf(0..20, 21..44), analysis.segments)
    }

    @Test
    fun `5 coordinate shift followed by stable subsequent frames splits once`() {
        val frames = shiftedFrames(count = 55, boundary = 20, jumpM = 0.82f, jumpYawDeg = 14f)
        val calls = AtomicInteger()
        val analysis = SpacePoseContinuity.analyze(
            frames,
            overlapProbe(SpacePoseContinuity.DepthProbeResult.INCONSISTENT, calls)
        )
        assertEquals(1, analysis.discontinuities.size)
        assertEquals(20, analysis.discontinuities[0].boundaryIndex)
        assertEquals("stable frames must not create extra splits", 1, calls.get())
        assertEquals(listOf(0..19, 20..54), analysis.segments)
    }

    @Test
    fun `6 shift with no depth on the triggering frame is still detected`() {
        val frames = shiftedFrames(count = 45, boundary = 17, jumpM = 1.93f)
        // The trigger frame has no depth pair, so the probe returns UNKNOWN.
        val probe = SpacePoseContinuity.DepthProbe { _ ->
            SpacePoseContinuity.DepthProbeResult.UNKNOWN
        }
        val analysis = SpacePoseContinuity.analyze(frames, probe)
        assertEquals(1, analysis.discontinuities.size)
        assertEquals(17, analysis.discontinuities[0].boundaryIndex)
        assertEquals(SpacePoseContinuity.DepthProbeResult.UNKNOWN, analysis.discontinuities[0].depthProbe)
        assertTrue("large persistent jump must be safe without depth", analysis.discontinuities[0].poseStrong)
    }

    @Test
    fun `7 legitimate rapid camera rotation is kept as one continuous segment`() {
        val frames = continuousFrames(40, stepX = 0.01f, stepYawDeg = 35f, dtMs = 165L)
        val analysis = SpacePoseContinuity.analyze(
            frames,
            overlapProbe(SpacePoseContinuity.DepthProbeResult.UNKNOWN)
        )
        assertTrue("smooth rapid rotation must not split: ${analysis.discontinuities}", analysis.discontinuities.isEmpty())
        assertTrue(analysis.isolatedOutliers.isEmpty())
        assertEquals(listOf(0..39), analysis.segments)
    }

    @Test
    fun `8 period of missing depth frames does not create a false discontinuity`() {
        val frames = ArrayList<SpaceFramePose>()
        var x = 0f
        var yaw = 0f
        var ts = 1_000L
        for (i in 0 until 50) {
            if (i == 20) {
                // 3 s capture gap while depth is unavailable; the camera moved
                // only 0.55 m during the gap, so elapsed time makes it normal.
                ts += 3_000L
                x += 0.55f
                yaw += 8f
            } else if (i > 0) {
                x += 0.03f
                yaw += 0.5f
            }
            frames.add(poseFrame(i, ts, x, yawDeg = yaw))
            ts += 165L
        }
        val calls = AtomicInteger()
        val analysis = SpacePoseContinuity.analyze(
            frames,
            overlapProbe(SpacePoseContinuity.DepthProbeResult.UNKNOWN, calls)
        )
        assertTrue("depth gap must not split poses: ${analysis.discontinuities}", analysis.discontinuities.isEmpty())
        assertTrue(analysis.isolatedOutliers.isEmpty())
        assertEquals(0, calls.get())
        assertEquals(listOf(0..49), analysis.segments)
    }

    @Test
    fun `consistent depth overlap keeps an abrupt fast movement in the main segment`() {
        val frames = ArrayList<SpaceFramePose>()
        for (i in 0 until 45) {
            val abrupt = if (i >= 16) 0.40f else 0f
            frames.add(poseFrame(i, 1_000L + i * 165L, i * 0.03f + abrupt))
        }
        val analysis = SpacePoseContinuity.analyze(
            frames,
            overlapProbe(SpacePoseContinuity.DepthProbeResult.CONSISTENT)
        )
        assertTrue("consistent depth proves genuine motion", analysis.discontinuities.isEmpty())
        assertEquals(listOf(0..44), analysis.segments)
    }

    // ---- alignment tests ----

    private fun depthFrame(
        sample: SpaceDepthSample,
        poseOverride: FloatArray? = null
    ): DepthFrame = DepthFrame(
        sample.depthMm,
        sample.width,
        sample.height,
        poseOverride ?: sample.posePipeline,
        sample.fx,
        sample.fy,
        sample.cx,
        sample.cy
    )

    private fun shiftedPose(shiftWorld: FloatArray, physicalPose: FloatArray): FloatArray =
        SpaceRigidTransform.transformPose(shiftWorld, physicalPose)

    /** Pure world rigid transform: translation plus rotation around world +Y. */
    private fun worldShift(tx: Float, ty: Float, tz: Float, yawDeg: Float): FloatArray {
        val rad = Math.toRadians(yawDeg.toDouble())
        val c = kotlin.math.cos(rad).toFloat()
        val s = kotlin.math.sin(rad).toFloat()
        // Column-major rotation [[c,0,s],[0,1,0],[-s,0,c]] + translation.
        return floatArrayOf(
            c, 0f, -s, 0f,
            0f, 1f, 0f, 0f,
            s, 0f, c, 0f,
            tx, ty, tz, 1f
        )
    }

    @Test
    fun `9 reliably alignable shifted segment receives a validated rigid transform`() {
        val referenceSample = SpaceTestFixtures.boxRoomSample(
            0f, 1.2f, 0f, 0f, 0f, 1_000L, floorYHint = null, ceilingYHint = null
        )
        val physicalA = SpaceTestFixtures.boxRoomSample(
            0.06f, 1.2f, 0.02f, 2f, 0f, 1_165L, floorYHint = null, ceilingYHint = null
        )
        val physicalB = SpaceTestFixtures.boxRoomSample(
            0.10f, 1.2f, 0.03f, 4f, 0f, 1_330L, floorYHint = null, ceilingYHint = null
        )
        // The whole new segment's coordinate frame is wrong by S: a realistic
        // 1.93 m translation with an 8-degree yaw coordinate-frame change.
        val shiftWorld = worldShift(1.93f, 0.25f, -0.40f, 8f)
        val trueCorrection = SpaceRigidTransform.invertRigid(shiftWorld)
        val storedA = shiftedPose(shiftWorld, physicalA.posePipeline)
        val storedB = shiftedPose(shiftWorld, physicalB.posePipeline)
        val reference = depthFrame(referenceSample)
        val moving = listOf(
            depthFrame(physicalA, storedA),
            depthFrame(physicalB, storedB)
        )
        val initial = SpaceRigidTransform.multiply(
            reference.pose,
            SpaceRigidTransform.invertRigid(storedA)
        )
        val result = SpaceSegmentAligner.align(
            reference,
            moving,
            initial,
            minDepthM = 0.30f,
            maxDepthM = 6.0f
        )
        assertTrue("expected alignment, reason=${result.reason}, median=${result.medianResidualM}, inliers=${result.inlierFraction}",
            result.aligned)
        assertEquals(2, result.framesChecked)
        assertEquals(2, result.framesPassed)
        assertTrue("median residual=${result.medianResidualM}", result.medianResidualM <= 0.06f)
        assertTrue("inlier share=${result.inlierFraction}", result.inlierFraction >= 0.50f)
        val transform = result.transform
        assertTrue("aligned result must carry a transform", transform != null)
        val error = SpaceRigidTransform.multiply(transform!!, SpaceRigidTransform.invertRigid(trueCorrection))
        assertTrue("transform translation error=${SpaceRigidTransform.translationDistance(error)}",
            SpaceRigidTransform.translationDistance(error) < 0.12f)
        assertTrue("transform rotation error=${SpaceRigidTransform.rotationAngleDegrees(error)}",
            SpaceRigidTransform.rotationAngleDegrees(error) < 5f)
    }

    @Test
    fun `10 segment with unrelated depth cannot be reliably aligned and is rejected`() {
        val referenceSample = SpaceTestFixtures.boxRoomSample(
            0f, 1.2f, 0f, 0f, 0f, 1_000L, floorYHint = null, ceilingYHint = null
        )
        val physical = SpaceTestFixtures.boxRoomSample(
            0.05f, 1.2f, 0.01f, 2f, 0f, 1_165L, floorYHint = null, ceilingYHint = null
        )
        val shiftWorld = worldShift(1.93f, 0.25f, -0.40f, 8f)
        val stored = shiftedPose(shiftWorld, physical.posePipeline)
        val rng = Random(20261219L)
        val noiseDepth = ShortArray(physical.width * physical.height) { i ->
            if (i % 23 == 0) 0 else (1_000 + rng.nextInt(3_000)).toShort()
        }
        val movingNoise = DepthFrame(
            noiseDepth,
            physical.width,
            physical.height,
            stored,
            physical.fx,
            physical.fy,
            physical.cx,
            physical.cy
        )
        val reference = depthFrame(referenceSample)
        val initial = SpaceRigidTransform.multiply(
            reference.pose,
            SpaceRigidTransform.invertRigid(stored)
        )
        val result = SpaceSegmentAligner.align(
            reference,
            listOf(movingNoise),
            initial,
            minDepthM = 0.30f,
            maxDepthM = 6.0f
        )
        assertFalse("unrelated depth must not align", result.aligned)
        assertTrue("failed result must not carry a transform", result.transform == null)
        assertTrue("failure reason should be recorded", result.reason.isNotBlank())
        assertTrue("frames passed=${result.framesPassed}", result.framesPassed == 0)
    }

    @Test
    fun `aligner rejects a transform that drifts far from the pose jump`() {
        // Same depth content, but the initial guess is deliberately far away
        // from the correct rigid relation; the correction bound protects fusion.
        val referenceSample = SpaceTestFixtures.boxRoomSample(
            0f, 1.2f, 0f, 0f, 0f, 1_000L, floorYHint = null, ceilingYHint = null
        )
        val physical = SpaceTestFixtures.boxRoomSample(
            0.04f, 1.2f, 0f, 1f, 0f, 1_165L, floorYHint = null, ceilingYHint = null
        )
        val wrongInitial = SpaceTestFixtures.pipelinePose(1.2f, 0f, 0f, 0f, 0f)
        val result = SpaceSegmentAligner.align(
            depthFrame(referenceSample),
            listOf(depthFrame(physical)),
            wrongInitial,
            minDepthM = 0.30f,
            maxDepthM = 6.0f
        )
        assertFalse("large unexplained correction must be rejected", result.aligned)
    }

    // ---- segment resolver tests (alignment, exclusion, missing depth) ----

    private fun physicalTrajectory(count: Int): List<SpaceDepthSample> {
        val out = ArrayList<SpaceDepthSample>(count)
        var x = 0f
        var yaw = 0f
        for (i in 0 until count) {
            if (i > 0) {
                x += 0.04f
                yaw += 1.5f
            }
            out.add(
                SpaceTestFixtures.boxRoomSample(
                    x, 1.2f, 0f, yaw, 0f, 1_000L + i * 165L,
                    floorYHint = null, ceilingYHint = null
                )
            )
        }
        return out
    }

    private fun shiftedTrajectory(
        samples: List<SpaceDepthSample>,
        shifts: List<Pair<Int, FloatArray>>
    ): List<SpaceFramePose> {
        val out = ArrayList<SpaceFramePose>(samples.size)
        var current = SpaceRigidTransform.identity()
        var nextShift = 0
        for ((i, sample) in samples.withIndex()) {
            while (nextShift < shifts.size && shifts[nextShift].first <= i) {
                current = SpaceRigidTransform.multiply(current, shifts[nextShift].second)
                nextShift++
            }
            out.add(
                SpaceFramePose(
                    i,
                    sample.timestampMs,
                    SpaceRigidTransform.transformPose(current, sample.posePipeline)
                )
            )
        }
        return out
    }

    private fun resolverProvider(
        samples: List<SpaceDepthSample>,
        hasDepth: BooleanArray,
        noiseFor: Set<Int> = emptySet(),
        requested: MutableList<Int>? = null
    ): SpaceSegmentResolver.DepthProvider = SpaceSegmentResolver.DepthProvider { idx, pose ->
        requested?.add(idx)
        if (idx !in samples.indices || !hasDepth.getOrElse(idx) { false }) {
            return@DepthProvider null
        }
        val sample = samples[idx]
        val depth = if (idx in noiseFor) {
            val rng = Random(20261219L + idx)
            ShortArray(sample.width * sample.height) { k ->
                if (k % 23 == 0) 0 else (1_000 + rng.nextInt(3_000)).toShort()
            }
        } else {
            sample.depthMm
        }
        DepthFrame(
            depth, sample.width, sample.height, pose.copyOf(),
            sample.fx, sample.fy, sample.cx, sample.cy
        )
    }

    @Test
    fun `11 resolver excludes an unalignable segment and all following segments`() {
        val samples = physicalTrajectory(12)
        val shiftA = worldShift(1.93f, 0.25f, -0.40f, 8f)
        val shiftB = worldShift(0.32f, 0.05f, 0.20f, 4f)
        val frames = shiftedTrajectory(samples, listOf(6 to shiftA, 8 to shiftB))
        val continuity = SpacePoseContinuity.analyze(
            frames,
            SpacePoseContinuity.DepthProbe { _ -> SpacePoseContinuity.DepthProbeResult.INCONSISTENT }
        )
        assertEquals(listOf(0..5, 6..7, 8..11), continuity.segments)

        val hasDepth = BooleanArray(12) { true }
        val requested = ArrayList<Int>()
        val result = SpaceSegmentResolver.resolve(
            frames = frames,
            continuity = continuity,
            hasDepth = hasDepth,
            depthProvider = resolverProvider(samples, hasDepth, noiseFor = setOf(6, 7), requested = requested),
            minDepthM = 0.30f,
            maxDepthM = 6.0f
        )
        assertTrue("anchor must stay valid", result.transforms[0] != null)
        assertTrue("unalignable segment must have no transform", result.transforms[1] == null)
        assertTrue("following segment must have no transform", result.transforms[2] == null)
        assertTrue(result.actions[6] is SpaceSegmentResolver.Action.Excluded)
        val following = result.actions[8]
        assertTrue("following segment must be excluded: $following", following is SpaceSegmentResolver.Action.Excluded)
        assertEquals("previous_segment_not_aligned", (following as SpaceSegmentResolver.Action.Excluded).reason)
        for (i in 0..5) {
            assertTrue("anchor frame $i must stay included", result.alignedPoseByFrame[i] != null)
            assertFalse(result.excludedFlags[i])
            assertFalse(result.realignedFlags[i])
        }
        for (i in 6..11) {
            assertTrue("frame $i must be excluded from geometry and colour", result.alignedPoseByFrame[i] == null)
            assertTrue(result.excludedFlags[i])
            assertFalse(result.realignedFlags[i])
        }
        assertTrue(
            "following segment depth must not be aligned after failure: $requested",
            requested.none { it in 8..11 }
        )
    }

    @Test
    fun `12 resolver aligns a reliable segment and chains its pose`() {
        val samples = physicalTrajectory(12)
        val shift = worldShift(1.93f, 0.25f, -0.40f, 8f)
        val frames = shiftedTrajectory(samples, listOf(6 to shift))
        val continuity = SpacePoseContinuity.analyze(
            frames,
            SpacePoseContinuity.DepthProbe { _ -> SpacePoseContinuity.DepthProbeResult.INCONSISTENT }
        )
        assertEquals(listOf(0..5, 6..11), continuity.segments)
        val hasDepth = BooleanArray(12) { true }
        val result = SpaceSegmentResolver.resolve(
            frames = frames,
            continuity = continuity,
            hasDepth = hasDepth,
            depthProvider = resolverProvider(samples, hasDepth),
            minDepthM = 0.30f,
            maxDepthM = 6.0f
        )
        val action = result.actions[6]
        assertTrue("expected aligned action, got $action", action is SpaceSegmentResolver.Action.Aligned)
        action as SpaceSegmentResolver.Action.Aligned
        assertEquals(2, action.framesChecked)
        assertEquals(2, action.framesPassed)
        for (i in 0..5) {
            assertTrue(result.alignedPoseByFrame[i] != null)
            assertFalse(result.realignedFlags[i])
            assertFalse(result.excludedFlags[i])
        }
        for (i in 6..11) {
            val aligned = result.alignedPoseByFrame[i]
            assertTrue("frame $i must be aligned", aligned != null)
            assertTrue(result.realignedFlags[i])
            assertFalse(result.excludedFlags[i])
            if (i == 6 || i == 9 || i == 11) {
                val error = SpaceRigidTransform.multiply(
                    aligned!!,
                    SpaceRigidTransform.invertRigid(samples[i].posePipeline)
                )
                assertTrue(
                    "frame $i translation error=${SpaceRigidTransform.translationDistance(error)}",
                    SpaceRigidTransform.translationDistance(error) < 0.15f
                )
                assertTrue(
                    "frame $i rotation error=${SpaceRigidTransform.rotationAngleDegrees(error)}",
                    SpaceRigidTransform.rotationAngleDegrees(error) < 5f
                )
            }
        }
    }

    @Test
    fun `13 resolver aligns a segment when the boundary frame has no depth`() {
        val samples = physicalTrajectory(12)
        val shift = worldShift(1.93f, 0.25f, -0.40f, 8f)
        val frames = shiftedTrajectory(samples, listOf(6 to shift))
        val continuity = SpacePoseContinuity.analyze(
            frames,
            SpacePoseContinuity.DepthProbe { _ -> SpacePoseContinuity.DepthProbeResult.INCONSISTENT }
        )
        assertEquals(listOf(0..5, 6..11), continuity.segments)
        val hasDepth = BooleanArray(12) { true }
        hasDepth[6] = false
        val requested = ArrayList<Int>()
        val result = SpaceSegmentResolver.resolve(
            frames = frames,
            continuity = continuity,
            hasDepth = hasDepth,
            depthProvider = resolverProvider(samples, hasDepth, requested = requested),
            minDepthM = 0.30f,
            maxDepthM = 6.0f
        )
        val action = result.actions[6]
        assertTrue("expected aligned action, got $action", action is SpaceSegmentResolver.Action.Aligned)
        action as SpaceSegmentResolver.Action.Aligned
        assertEquals(2, action.framesChecked)
        assertEquals(2, action.framesPassed)
        assertTrue("missing-depth boundary frame must not be loaded", 6 !in requested)
        assertTrue("boundary frame pose must still be aligned", result.alignedPoseByFrame[6] != null)
        assertTrue(result.realignedFlags[6])
        assertFalse(result.excludedFlags[6])
        for (i in 0..11) {
            assertTrue("frame $i must remain usable", result.alignedPoseByFrame[i] != null)
            assertFalse(result.excludedFlags[i])
        }
    }

    @Test
    fun `diagnostics report records pose continuity fields`() {
        val report = SpaceDiagnosticsReport()
        report.poseSegments = 4
        report.poseDiscontinuities = 3
        report.poseDiscontinuitiesAligned = 3
        report.poseFramesRealigned = 781
        report.poseFramesExcluded = 0
        report.geometryFramesRealigned = 254
        report.poseDiscontinuityDetails = "1797623440600:idx=689:persistent_shift;action=aligned"
        val text = report.build()
        for (key in listOf(
            "geometry_frames_realigned=254",
            "pose_segments=4",
            "pose_discontinuities=3",
            "pose_discontinuities_aligned=3",
            "pose_discontinuities_excluded=0",
            "pose_frames_realigned=781",
            "pose_frames_excluded=0",
            "pose_discontinuity_details="
        )) {
            assertTrue("missing diagnostics field $key\n$text", text.contains(key))
        }
    }

    @Test
    fun `rigid helpers invert and multiply a known transform`() {
        val m = SpaceTestFixtures.pipelinePose(1.93f, 0.25f, -0.4f, 8f, 0f)
        val inv = SpaceRigidTransform.invertRigid(m)
        val id = SpaceRigidTransform.multiply(m, inv)
        for (i in 0 until 4) {
            for (j in 0 until 4) {
                val expected = if (i == j) 1f else 0f
                assertTrue("identity[$i,$j]=${id[i * 4 + j]}", abs(id[i * 4 + j] - expected) < 1e-4f)
            }
        }
        val expectedTranslation = kotlin.math.sqrt(1.93f * 1.93f + 0.25f * 0.25f + 0.4f * 0.4f)
        assertEquals(expectedTranslation, SpaceRigidTransform.translationDistance(m), 0.02f)
        val pureShift = worldShift(1.93f, 0.25f, -0.4f, 8f)
        assertEquals(expectedTranslation, SpaceRigidTransform.translationDistance(pureShift), 0.02f)
        assertEquals(8f, SpaceRigidTransform.rotationAngleDegrees(pureShift), 0.2f)
        // pipelinePose includes the pipeline camera-frame orientation; compare
        // against the same pose at yaw 0 to get the pure 8-degree change.
        val base = SpaceTestFixtures.pipelinePose(0f, 0f, 0f, 0f, 0f)
        val yawChange = SpaceRigidTransform.multiply(m, SpaceRigidTransform.invertRigid(base))
        assertEquals(8f, SpaceRigidTransform.rotationAngleDegrees(yawChange), 0.2f)
    }
}
