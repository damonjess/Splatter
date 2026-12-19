package com.example.splatter.processor.space

import com.example.splatter.processor.mesh.DepthFrame

/**
 * Pure-Kotlin recovery policy for pose segments found by
 * [SpacePoseContinuity]. The caller supplies depth frames by index and pose;
 * this class decides which segments are aligned, which are excluded, and what
 * pose (if any) every input frame receives.
 *
 * Keeping this policy separate from reconstruction I/O lets JVM tests verify
 * that an unalignable segment and every following segment are excluded from
 * both geometry and colour views.
 */
internal object SpaceSegmentResolver {

    sealed class Action {
        data class Aligned(
            val framesPassed: Int,
            val framesChecked: Int,
            val medianResidualM: Float,
            val inlierFraction: Float,
            val correctionTranslationM: Float,
            val correctionRotationDeg: Float
        ) : Action()

        data class Excluded(
            val reason: String,
            val alignment: SpaceSegmentAligner.Result? = null
        ) : Action()
    }

    class Result(
        val transforms: Array<FloatArray?>,
        val anchorSegment: Int,
        /** Boundary frame index -> aligned/excluded action. */
        val actions: Map<Int, Action>,
        /** Final pose per input frame; null means excluded from all fusion/colour. */
        val alignedPoseByFrame: List<FloatArray?>,
        val realignedFlags: BooleanArray,
        val excludedFlags: BooleanArray
    )

    fun interface DepthProvider {
        fun prepare(frameIndex: Int, pose: FloatArray): DepthFrame?
    }

    private const val REFERENCE_LOOKBACK_FRAMES = 90
    private const val BOUNDARY_MAX_GAP_MS = 5_000L
    private const val MAX_MOVING_FRAMES = 2

    fun resolve(
        frames: List<SpaceFramePose>,
        continuity: SpacePoseContinuity.Analysis,
        hasDepth: BooleanArray,
        depthProvider: DepthProvider,
        minDepthM: Float,
        maxDepthM: Float
    ): Result {
        val n = frames.size
        val segments = continuity.segments
        if (segments.isEmpty()) {
            return Result(
                transforms = arrayOf(SpaceRigidTransform.identity()),
                anchorSegment = 0,
                actions = emptyMap(),
                alignedPoseByFrame = List(n) { null },
                realignedFlags = BooleanArray(n),
                excludedFlags = BooleanArray(n) { true }
            )
        }

        val isolated = continuity.isolatedOutliers
        val transforms = arrayOfNulls<FloatArray>(segments.size)
        val actions = HashMap<Int, Action>()
        val segmentByFrame = IntArray(n)
        for ((si, range) in segments.withIndex()) {
            for (idx in range) {
                if (idx in 0 until n) segmentByFrame[idx] = si
            }
        }

        // The first segment with usable depth is the main reconstruction frame.
        // If a scan has no depth anywhere, segment 0 stays temporary and the
        // reconstruction later fails with no_depth_frames.
        var anchor = segments.indexOfFirst { range ->
            range.any { idx -> idx !in isolated && hasDepth.getOrElse(idx) { false } }
        }
        if (anchor < 0) anchor = 0
        transforms[anchor] = SpaceRigidTransform.identity()
        for (si in 0 until anchor) {
            transforms[si] = null
            if (si > 0) actions[segments[si].first] = Action.Excluded("before_anchor_segment")
        }
        if (anchor > 0) {
            // The anchor segment itself stays as the identity reference; the
            // preceding segments have no usable depth and are excluded.
            actions[segments[anchor].first] =
                Action.Excluded("previous_segment_before_anchor;anchor_frames_kept_as_identity")
        }

        for (si in (anchor + 1) until segments.size) {
            val range = segments[si]
            val boundaryIndex = range.first
            val previousTransform = transforms[si - 1]
            if (previousTransform == null) {
                transforms[si] = null
                actions[boundaryIndex] = Action.Excluded("previous_segment_not_aligned")
                continue
            }
            val prevRange = segments[si - 1]
            var prevValidIndex = -1
            for (idx in prevRange.last downTo prevRange.first) {
                if (idx !in isolated) {
                    prevValidIndex = idx
                    break
                }
            }
            if (prevValidIndex < 0) {
                transforms[si] = null
                actions[boundaryIndex] = Action.Excluded("no_previous_valid_pose")
                continue
            }
            val boundaryTs = frames[boundaryIndex].timestampMs
            val initial = SpaceRigidTransform.multiply(
                previousTransform,
                SpaceRigidTransform.multiply(
                    frames[prevValidIndex].pose,
                    SpaceRigidTransform.invertRigid(frames[boundaryIndex].pose)
                )
            )

            // Reference depth frame: closest included, non-isolated frame before
            // the boundary within five seconds, using its already aligned pose.
            var referencePrepared: DepthFrame? = null
            var refIdx = boundaryIndex - 1
            var scanned = 0
            while (refIdx >= 0 && scanned < REFERENCE_LOOKBACK_FRAMES &&
                boundaryTs - frames[refIdx].timestampMs <= BOUNDARY_MAX_GAP_MS
            ) {
                if (refIdx !in isolated && hasDepth.getOrElse(refIdx) { false }) {
                    val refSegment = segmentByFrame[refIdx]
                    val refTransform = transforms.getOrNull(refSegment)
                    if (refTransform != null) {
                        val refPose = SpaceRigidTransform.transformPose(refTransform, frames[refIdx].pose)
                        val prepared = depthProvider.prepare(refIdx, refPose)
                        if (prepared != null) {
                            referencePrepared = prepared
                            break
                        }
                    }
                }
                refIdx--
                scanned++
            }
            if (referencePrepared == null) {
                transforms[si] = null
                actions[boundaryIndex] = Action.Excluded("no_reference_depth_near_boundary")
                continue
            }

            // Moving frames: first up to two usable depth frames inside the new
            // segment. A boundary frame without depth is skipped; its pose still
            // receives the segment transform once validation passes.
            val movingFrames = ArrayList<DepthFrame>(MAX_MOVING_FRAMES)
            var insideRange = false
            for (idx in range.first..range.last) {
                if (idx !in 0 until n) continue
                insideRange = true
                if (idx in isolated || !hasDepth.getOrElse(idx) { false }) continue
                if (frames[idx].timestampMs - boundaryTs > BOUNDARY_MAX_GAP_MS) break
                val prepared = depthProvider.prepare(idx, frames[idx].pose) ?: continue
                movingFrames.add(prepared)
                if (movingFrames.size >= MAX_MOVING_FRAMES) break
            }
            if (!insideRange || movingFrames.isEmpty()) {
                transforms[si] = null
                actions[boundaryIndex] = Action.Excluded("no_post_jump_depth_near_boundary")
                continue
            }

            val alignment = SpaceSegmentAligner.align(
                reference = referencePrepared,
                movingFrames = movingFrames,
                initialTransform = initial,
                minDepthM = minDepthM,
                maxDepthM = maxDepthM
            )
            val transform = alignment.transform
            if (alignment.aligned && transform != null) {
                transforms[si] = transform
                actions[boundaryIndex] = Action.Aligned(
                    framesPassed = alignment.framesPassed,
                    framesChecked = alignment.framesChecked,
                    medianResidualM = alignment.medianResidualM,
                    inlierFraction = alignment.inlierFraction,
                    correctionTranslationM = alignment.correctionTranslationM,
                    correctionRotationDeg = alignment.correctionRotationDeg
                )
            } else {
                transforms[si] = null
                actions[boundaryIndex] = Action.Excluded(alignment.reason, alignment)
            }
        }

        val alignedPoseByFrame = ArrayList<FloatArray?>(n)
        val realignedFlags = BooleanArray(n)
        val excludedFlags = BooleanArray(n)
        for (idx in 0 until n) {
            val segmentIndex = segmentByFrame.getOrElse(idx) { 0 }
            val transform = transforms.getOrNull(segmentIndex)
            if (idx in isolated || transform == null) {
                alignedPoseByFrame.add(null)
                excludedFlags[idx] = true
            } else if (segmentIndex == anchor) {
                alignedPoseByFrame.add(frames[idx].pose)
            } else {
                alignedPoseByFrame.add(
                    SpaceRigidTransform.transformPose(transform, frames[idx].pose)
                )
                realignedFlags[idx] = true
            }
        }
        return Result(
            transforms = transforms,
            anchorSegment = anchor,
            actions = actions,
            alignedPoseByFrame = alignedPoseByFrame,
            realignedFlags = realignedFlags,
            excludedFlags = excludedFlags
        )
    }
}
