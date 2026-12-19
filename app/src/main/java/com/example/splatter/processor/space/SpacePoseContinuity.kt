package com.example.splatter.processor.space

import kotlin.math.acos
import kotlin.math.max
import kotlin.math.sqrt
import java.util.Locale

/**
 * Rigid 4x4 matrix helpers for saved Space camera poses.
 *
 * All matrices use the same column-major layout as the saved ARCore pose
 * files: columns 0..2 are the camera axes and column 3 (indices 12..14) is
 * the camera centre in world space.
 */
internal object SpaceRigidTransform {
    fun identity(): FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f
    )

    fun multiply(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(16)
        for (c in 0 until 4) {
            val b0 = b[c * 4]
            val b1 = b[c * 4 + 1]
            val b2 = b[c * 4 + 2]
            val b3 = b[c * 4 + 3]
            for (r in 0 until 4) {
                out[c * 4 + r] =
                    a[r] * b0 + a[4 + r] * b1 + a[8 + r] * b2 + a[12 + r] * b3
            }
        }
        return out
    }

    /** Inverse of a rigid transform (rotation transpose + translated centre). */
    fun invertRigid(m: FloatArray): FloatArray {
        val out = FloatArray(16)
        for (c in 0 until 3) {
            for (r in 0 until 3) {
                out[c * 4 + r] = m[r * 4 + c]
            }
        }
        val tx = m[12]
        val ty = m[13]
        val tz = m[14]
        out[12] = -(m[0] * tx + m[1] * ty + m[2] * tz)
        out[13] = -(m[4] * tx + m[5] * ty + m[6] * tz)
        out[14] = -(m[8] * tx + m[9] * ty + m[10] * tz)
        out[15] = 1f
        return out
    }

    fun transformPoint(m: FloatArray, x: Float, y: Float, z: Float): FloatArray =
        floatArrayOf(
            m[0] * x + m[4] * y + m[8] * z + m[12],
            m[1] * x + m[5] * y + m[9] * z + m[13],
            m[2] * x + m[6] * y + m[10] * z + m[14]
        )

    fun transformPose(transform: FloatArray, pose: FloatArray): FloatArray =
        multiply(transform, pose)

    fun translationDistance(m: FloatArray): Float =
        sqrt(m[12] * m[12] + m[13] * m[13] + m[14] * m[14])

    fun rotationAngleDegrees(m: FloatArray): Float {
        val trace = (m[0] + m[5] + m[10]).toDouble()
        val cos = ((trace - 1.0) * 0.5).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(cos)).toFloat()
    }

    fun translationDistance(a: FloatArray, b: FloatArray): Float {
        val dx = a[12] - b[12]
        val dy = a[13] - b[13]
        val dz = a[14] - b[14]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** Full 3-D rotation angle between two poses (includes roll and pitch). */
    fun rotationDistanceDegrees(a: FloatArray, b: FloatArray): Float {
        val dot =
            a[0] * b[0] + a[1] * b[1] + a[2] * b[2] +
                a[4] * b[4] + a[5] * b[5] + a[6] * b[6] +
                a[8] * b[8] + a[9] * b[9] + a[10] * b[10]
        val cos = ((dot.toDouble() - 1.0) * 0.5).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(cos)).toFloat()
    }
}

/**
 * Finds persistent camera-coordinate discontinuities before TSDF fusion.
 *
 * The detector separates three cases:
 *  - normal motion (including smooth fast movement or rotation);
 *  - an isolated pose spike that returns to the previous trajectory on the
 *    next frame (the single frame is dropped);
 *  - a persistent shift where the sudden step is followed by frames that stay
 *    in the new coordinate frame (the frames are treated as a new segment).
 *
 * Elapsed time, translation, rotation and the local motion baseline are all
 * used. A caller may supply a [DepthProbe] so depth agreement with the raw
 * poses can reject a false positive from genuine fast motion; very large
 * persistent steps can still be detected when depth is missing.
 */
object SpacePoseContinuity {
    const val MIN_TRANSLATION_JUMP_M = 0.30f
    const val MIN_TRANSLATION_JUMP_SPEED_MPS = 1.5f
    const val TRANSLATION_JUMP_RATIO = 4f
    const val MIN_ROTATION_JUMP_DEG = 30f
    const val MIN_ROTATION_JUMP_SPEED_DPS = 120f
    const val ROTATION_JUMP_RATIO = 4f

    /** A step this large and fast is a discontinuity even without depth. */
    const val STRONG_TRANSLATION_JUMP_M = 0.75f
    const val STRONG_TRANSLATION_SPEED_MPS = 3.0f
    const val STRONG_ROTATION_JUMP_DEG = 45f
    const val STRONG_ROTATION_SPEED_DPS = 200f

    private const val MAX_STEP_DT_MS = 1_000L
    private const val MAX_PERSISTENCE_GAP_MS = 5_000L
    private const val LOCAL_MEDIAN_WINDOW = 6

    enum class DepthProbeResult {
        /** Raw poses and depth agree: genuine fast camera motion. */
        CONSISTENT,
        /** Raw poses and depth disagree: supports a coordinate shift. */
        INCONSISTENT,
        /** No usable depth pair near the boundary. */
        UNKNOWN
    }

    /**
     * Checks raw depths on both sides of a candidate boundary with the raw
     * (uncorrected) poses. Returning [DepthProbeResult.UNKNOWN] is safe for
     * strong persistent position jumps.
     */
    fun interface DepthProbe {
        fun check(boundaryIndex: Int): DepthProbeResult
    }

    enum class Kind { ISOLATED_OUTLIER, PERSISTENT_SHIFT }

    data class Event(
        val boundaryIndex: Int,
        val timestampMs: Long,
        val kind: Kind,
        val dtMs: Long,
        val translationM: Float,
        val rotationDeg: Float,
        val speedMps: Float,
        val rotationSpeedDps: Float,
        val poseStrong: Boolean,
        val depthProbe: DepthProbeResult,
        val reason: String
    )

    data class Analysis(
        val isolatedOutliers: Set<Int>,
        val isolatedEvents: List<Event>,
        val discontinuities: List<Event>,
        val segments: List<IntRange>
    )

    fun analyze(
        frames: List<SpaceFramePose>,
        depthProbe: DepthProbe? = null
    ): Analysis {
        if (frames.size < 2) {
            val only = if (frames.isEmpty()) emptyList() else listOf(0..0)
            return Analysis(emptySet(), emptyList(), emptyList(), only)
        }
        val n = frames.size
        val stepCount = n - 1
        val dtMs = LongArray(stepCount)
        val dist = FloatArray(stepCount)
        val rot = FloatArray(stepCount)
        val speed = FloatArray(stepCount)
        val rotSpeed = FloatArray(stepCount)
        for (step in 0 until stepCount) {
            val a = frames[step]
            val b = frames[step + 1]
            val dt = b.timestampMs - a.timestampMs
            dtMs[step] = dt
            dist[step] = SpaceRigidTransform.translationDistance(a.pose, b.pose)
            rot[step] = SpaceRigidTransform.rotationDistanceDegrees(a.pose, b.pose)
            if (dt > 0L) {
                val seconds = dt / 1000f
                speed[step] = dist[step] / seconds
                rotSpeed[step] = rot[step] / seconds
            }
        }

        val isolated = LinkedHashSet<Int>()
        val isolatedEvents = ArrayList<Event>()
        val discontinuities = ArrayList<Event>()
        val boundaries = ArrayList<Int>()

        for (i in 1 until n) {
            // A return step after a spike must not become a second event.
            if ((i - 1) in isolated || i in isolated) continue
            val stepIndex = i - 1
            val dt = dtMs[stepIndex]
            if (dt <= 0L || dt > MAX_STEP_DT_MS) continue

            val neighborsSpeed = ArrayList<Float>(2 * LOCAL_MEDIAN_WINDOW)
            val neighborsRot = ArrayList<Float>(2 * LOCAL_MEDIAN_WINDOW)
            for (k in max(0, stepIndex - LOCAL_MEDIAN_WINDOW)..minOf(stepCount - 1, stepIndex + LOCAL_MEDIAN_WINDOW)) {
                if (k == stepIndex) continue
                if (dtMs[k] <= 0L || dtMs[k] > MAX_STEP_DT_MS) continue
                neighborsSpeed.add(speed[k])
                neighborsRot.add(rotSpeed[k])
            }
            val medianSpeed = if (neighborsSpeed.size >= 2) {
                neighborsSpeed.sort()
                neighborsSpeed[neighborsSpeed.size / 2]
            } else {
                0f
            }
            val medianRot = if (neighborsRot.size >= 2) {
                neighborsRot.sort()
                neighborsRot[neighborsRot.size / 2]
            } else {
                0f
            }

            val translationCandidate =
                dist[stepIndex] >= MIN_TRANSLATION_JUMP_M &&
                    speed[stepIndex] >= MIN_TRANSLATION_JUMP_SPEED_MPS &&
                    (neighborsSpeed.size < 2 || speed[stepIndex] > TRANSLATION_JUMP_RATIO * medianSpeed)
            val rotationCandidate =
                rot[stepIndex] >= MIN_ROTATION_JUMP_DEG &&
                    rotSpeed[stepIndex] >= MIN_ROTATION_JUMP_SPEED_DPS &&
                    (neighborsRot.size < 2 || rotSpeed[stepIndex] > ROTATION_JUMP_RATIO * medianRot)
            if (!translationCandidate && !rotationCandidate) continue

            val poseStrong =
                (translationCandidate &&
                    dist[stepIndex] >= STRONG_TRANSLATION_JUMP_M &&
                    speed[stepIndex] >= STRONG_TRANSLATION_SPEED_MPS) ||
                    (rotationCandidate &&
                        rot[stepIndex] >= STRONG_ROTATION_JUMP_DEG &&
                        rotSpeed[stepIndex] >= STRONG_ROTATION_SPEED_DPS)

            val baseEvent = Event(
                boundaryIndex = i,
                timestampMs = frames[i].timestampMs,
                kind = Kind.PERSISTENT_SHIFT,
                dtMs = dt,
                translationM = dist[stepIndex],
                rotationDeg = rot[stepIndex],
                speedMps = speed[stepIndex],
                rotationSpeedDps = rotSpeed[stepIndex],
                poseStrong = poseStrong,
                depthProbe = DepthProbeResult.UNKNOWN,
                reason = ""
            )

            // The final frame has no successor to prove persistence. Dropping
            // one unconfirmed frame is safer than corrupting the whole scan.
            if (i == n - 1) {
                val event = baseEvent.copy(
                    kind = Kind.ISOLATED_OUTLIER,
                    reason = "no_following_frame_to_confirm_persistence"
                )
                isolated.add(i)
                isolatedEvents.add(event)
                continue
            }

            val dtNext = frames[i + 1].timestampMs - frames[i].timestampMs
            if (dtNext <= 0L || dtNext > MAX_PERSISTENCE_GAP_MS) {
                // A long spacing hides real movement; do not guess a shift.
                continue
            }

            val spanDist = SpaceRigidTransform.translationDistance(frames[i - 1].pose, frames[i + 1].pose)
            val spanRot = SpaceRigidTransform.rotationDistanceDegrees(frames[i - 1].pose, frames[i + 1].pose)
            val nextDist = dist[stepIndex + 1]
            val nextRot = rot[stepIndex + 1]

            val returnsTranslation =
                translationCandidate &&
                    spanDist < dist[stepIndex] * 0.35f &&
                    spanDist <= 0.45f &&
                    spanRot <= 25f
            val returnsRotation =
                rotationCandidate &&
                    spanRot < rot[stepIndex] * 0.35f &&
                    spanRot <= 20f &&
                    spanDist <= 0.45f
            if (returnsTranslation || returnsRotation) {
                val event = baseEvent.copy(
                    kind = Kind.ISOLATED_OUTLIER,
                    reason = "next_frame_returns_to_previous_trajectory"
                )
                isolated.add(i)
                isolatedEvents.add(event)
                continue
            }

            // Persistence requires the next frame to sit close to the shifted
            // frame and remain far from the pre-jump frame.
            val staysNew =
                nextDist <= max(0.60f, dist[stepIndex] * 0.60f) &&
                    nextRot <= max(25f, rot[stepIndex] * 0.60f) &&
                    (spanDist > max(0.5f * dist[stepIndex], 0.25f) ||
                        spanRot > max(0.5f * rot[stepIndex], 20f))
            if (!staysNew) continue

            val probe = depthProbe?.check(i) ?: DepthProbeResult.UNKNOWN
            val accepted = when (probe) {
                DepthProbeResult.CONSISTENT -> false
                DepthProbeResult.INCONSISTENT -> true
                DepthProbeResult.UNKNOWN -> poseStrong
            }
            if (!accepted) continue

            val reason = buildString {
                append("persistent_shift:step=")
                append(String.format(Locale.US, "%.3fm", dist[stepIndex]))
                append("/").append(dt).append("ms")
                append(String.format(Locale.US, ",speed=%.2fm/s", speed[stepIndex]))
                append(String.format(Locale.US, ",rot=%.1fdeg", rot[stepIndex]))
                append(",probe=").append(probe.name.lowercase(Locale.US))
                append(",pose_strong=").append(poseStrong)
            }
            val event = baseEvent.copy(
                kind = Kind.PERSISTENT_SHIFT,
                depthProbe = probe,
                reason = reason
            )
            discontinuities.add(event)
            boundaries.add(i)
        }

        val segments = ArrayList<IntRange>()
        var start = 0
        for (boundary in boundaries.sorted()) {
            if (boundary <= start) continue
            segments.add(start..(boundary - 1))
            start = boundary
        }
        segments.add(start..(n - 1))
        return Analysis(
            isolatedOutliers = isolated,
            isolatedEvents = isolatedEvents,
            discontinuities = discontinuities,
            segments = segments
        )
    }

}
