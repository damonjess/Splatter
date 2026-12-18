package com.example.splatter.processor.space

import com.example.splatter.processor.mesh.DepthFrame
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Depth overlap check between two consecutive depth frames.
 *
 * Points from [previous] are unprojected with its depth intrinsics and pose,
 * then projected into [current]. The depth residual shows whether capture and
 * ARCore tracking agree: a small residual means the frames can be fused; a
 * large residual or low inlier share points to a tracking jump, a broken
 * depth frame, or stale world coordinates. Pure Kotlin.
 */
object SpaceDepthOverlap {
    data class Stats(
        val samples: Int,
        val medianAbsErrorM: Float,
        val inlierFraction: Float
    ) {
        val isUsable: Boolean get() = samples > 0
    }

    fun evaluate(
        previous: DepthFrame,
        current: DepthFrame,
        minDepthM: Float,
        maxDepthM: Float,
        sampleStep: Int = 4,
        inlierToleranceM: Float = 0.05f
    ): Stats? {
        val step = sampleStep.coerceAtLeast(1)
        val pw = previous.depthWidth
        val ph = previous.depthHeight
        val cw = current.depthWidth
        val ch = current.depthHeight
        if (pw <= 0 || ph <= 0 || cw <= 0 || ch <= 0) return null
        if (previous.depthMm.size < pw * ph || current.depthMm.size < cw * ch) return null
        if (previous.fx <= 0f || previous.fy <= 0f || current.fx <= 0f || current.fy <= 0f) return null

        val pm = previous.pose
        val cm = current.pose
        if (pm.size < 16 || cm.size < 16) return null
        val errors = FloatArray((pw / step + 1) * (ph / step + 1))
        var count = 0
        val tolRange = maxDepthM - minDepthM
        if (!(tolRange > 0f)) return null

        var v = 0
        while (v < ph) {
            val rowBase = v * pw
            var u = 0
            while (u < pw) {
                val raw = previous.depthMm[rowBase + u].toInt() and 0xFFFF
                val z = raw / 1000f
                if (z >= minDepthM && z <= maxDepthM) {
                    val x = (u - previous.cx) * z / previous.fx
                    val y = (v - previous.cy) * z / previous.fy
                    val wx = pm[0] * x + pm[4] * y + pm[8] * z + pm[12]
                    val wy = pm[1] * x + pm[5] * y + pm[9] * z + pm[13]
                    val wz = pm[2] * x + pm[6] * y + pm[10] * z + pm[14]
                    val dx = wx - cm[12]
                    val dy = wy - cm[13]
                    val dz = wz - cm[14]
                    // world -> current camera (R^T * d)
                    val cx = cm[0] * dx + cm[1] * dy + cm[2] * dz
                    val cy = cm[4] * dx + cm[5] * dy + cm[6] * dz
                    val cz = cm[8] * dx + cm[9] * dy + cm[10] * dz
                    if (cz >= minDepthM && cz <= maxDepthM) {
                        val cu = (current.fx * cx / cz + current.cx).roundToInt()
                        val cv = (current.fy * cy / cz + current.cy).roundToInt()
                        if (cu in 0 until cw && cv in 0 until ch) {
                            val observed = (current.depthMm[cv * cw + cu].toInt() and 0xFFFF) / 1000f
                            if (observed >= minDepthM && observed <= maxDepthM) {
                                if (count < errors.size) errors[count++] = abs(cz - observed)
                            }
                        }
                    }
                }
                u += step
            }
            v += step
        }
        if (count == 0) return null
        val sorted = errors.copyOf(count)
        java.util.Arrays.sort(sorted)
        val median = sorted[count / 2]
        var inliers = 0
        for (i in 0 until count) if (sorted[i] <= inlierToleranceM) inliers++
        return Stats(
            samples = count,
            medianAbsErrorM = median,
            inlierFraction = inliers.toFloat() / count.toFloat()
        )
    }
}
