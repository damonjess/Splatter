package com.example.splatter.processor.space

import kotlin.math.acos
import kotlin.math.min

/** Minimal camera pose description used for keyframe selection. */
data class SpaceFramePose(
    val index: Int,
    val timestampMs: Long,
    val pose: FloatArray
) {
    val cameraX: Float get() = pose[12]
    val cameraY: Float get() = pose[13]
    val cameraZ: Float get() = pose[14]

    /** Pipeline camera forward (+Z column), normalized. */
    fun forward(): FloatArray {
        val x = pose[8]; val y = pose[9]; val z = pose[10]
        val len = kotlin.math.sqrt(x * x + y * y + z * z)
        return if (len > 1e-6f) floatArrayOf(x / len, y / len, z / len) else floatArrayOf(0f, 0f, 1f)
    }
}

/**
 * Picks spatially and visually distinct keyframes from an ordered capture.
 *
 * Drops near-duplicate frames taken while standing still, and keeps frames
 * after enough camera translation OR view rotation. The result always keeps
 * the first selected frame and never exceeds [maxFrames]. Pure Kotlin.
 */
object SpaceKeyframeSelector {

    fun select(
        frames: List<SpaceFramePose>,
        maxFrames: Int,
        minTranslationM: Float,
        minRotationDeg: Float
    ): List<Int> {
        if (frames.isEmpty() || maxFrames <= 0) return emptyList()
        if (maxFrames == 1) return listOf(0)
        val cosThreshold = kotlin.math.cos(Math.toRadians(minRotationDeg.coerceIn(0.1f, 179f).toDouble())).toFloat()
        val selected = ArrayList<Int>(min(frames.size, maxFrames + 16))
        selected.add(0)
        var last = frames[0]
        val lastFwd = last.forward()
        for (i in 1 until frames.size) {
            val f = frames[i]
            val dx = f.cameraX - last.cameraX
            val dy = f.cameraY - last.cameraY
            val dz = f.cameraZ - last.cameraZ
            val moved = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
            val fwd = f.forward()
            val dot = (lastFwd[0] * fwd[0] + lastFwd[1] * fwd[1] + lastFwd[2] * fwd[2])
                .coerceIn(-1f, 1f)
            val rotated = dot < cosThreshold
            // 4.5 s fallback keeps slow pans and long room walks represented.
            val stale = f.timestampMs - last.timestampMs >= 4_500L
            if (moved >= minTranslationM || rotated || stale) {
                selected.add(i)
                last = f
                lastFwd[0] = fwd[0]; lastFwd[1] = fwd[1]; lastFwd[2] = fwd[2]
            }
        }
        if (selected.size <= maxFrames) return selected
        return evenlyThin(selected, maxFrames)
    }

    /**
     * Finds isolated tracking/motion spikes in a saved frame sequence.
     *
     * A frame is flagged only when its translation or rotation speed is both
     * high in absolute terms and several times larger than the local median.
     * Smooth fast motion keeps a high local median and is kept. Long capture
     * gaps (app pause, missing frames) are not treated as single-frame jumps.
     * Returns indices into [frames]. Pure Kotlin.
     */
    fun motionOutlierIndices(frames: List<SpaceFramePose>): Set<Int> {
        if (frames.size < 4) return emptySet()
        val steps = frames.size - 1
        val speeds = FloatArray(steps)
        val rotSpeeds = FloatArray(steps)
        val forward = Array(frames.size) { frames[it].forward() }
        for (i in 1 until frames.size) {
            val dtMs = frames[i].timestampMs - frames[i - 1].timestampMs
            if (dtMs <= 0L || dtMs > 5_000L) continue
            val dt = dtMs / 1000f
            val dx = frames[i].cameraX - frames[i - 1].cameraX
            val dy = frames[i].cameraY - frames[i - 1].cameraY
            val dz = frames[i].cameraZ - frames[i - 1].cameraZ
            val moved = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
            speeds[i - 1] = moved / dt
            rotSpeeds[i - 1] = angleBetweenDegrees(forward[i - 1], forward[i]) / dt
        }
        val out = HashSet<Int>()
        val neighbor = ArrayList<Float>(8)
        for (i in 1 until frames.size) {
            val stepIdx = i - 1
            neighbor.clear()
            for (k in maxOf(0, stepIdx - 4)..minOf(steps - 1, stepIdx + 4)) {
                if (k != stepIdx) neighbor.add(speeds[k])
            }
            if (neighbor.size < 2) continue
            neighbor.sort()
            val medianSpeed = neighbor[neighbor.size / 2]
            neighbor.clear()
            for (k in maxOf(0, stepIdx - 4)..minOf(steps - 1, stepIdx + 4)) {
                if (k != stepIdx) neighbor.add(rotSpeeds[k])
            }
            neighbor.sort()
            val medianRot = neighbor[neighbor.size / 2]
            val speed = speeds[stepIdx]
            val rot = rotSpeeds[stepIdx]
            if ((speed > 1.2f && speed > 4f * medianSpeed) ||
                (rot > 120f && rot > 4f * medianRot)
            ) {
                out.add(i)
            }
        }
        return out
    }

    /** Always keeps the first and last selected index, evenly spaced between. */
    fun evenlyThin(indices: List<Int>, maxCount: Int): List<Int> {
        if (indices.size <= maxCount || maxCount <= 0) return indices
        if (maxCount == 1) return listOf(indices.first())
        val out = LinkedHashSet<Int>(maxCount)
        for (k in 0 until maxCount) {
            val pos = Math.round(k.toDouble() * (indices.size - 1) / (maxCount - 1)).toInt()
            out.add(indices[pos.coerceIn(0, indices.size - 1)])
        }
        return out.toList()
    }
}

/** Small angle/geometry helpers used by Space keyframe tests and the pipeline. */
internal fun angleBetweenDegrees(a: FloatArray, b: FloatArray): Float {
    val la = kotlin.math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2])
    val lb = kotlin.math.sqrt(b[0] * b[0] + b[1] * b[1] + b[2] * b[2])
    if (la < 1e-6f || lb < 1e-6f) return 0f
    val dot = ((a[0] * b[0] + a[1] * b[1] + a[2] * b[2]) / (la * lb)).coerceIn(-1f, 1f)
    return Math.toDegrees(acos(dot.toDouble())).toFloat()
}
