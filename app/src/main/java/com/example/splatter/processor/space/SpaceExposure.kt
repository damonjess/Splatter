package com.example.splatter.processor.space

import com.example.splatter.processor.DepthIntrinsics
import kotlin.math.sqrt

/**
 * Per-view colour gains that bring overlapping photos to a common exposure
 * and neutral colour balance before multi-view texture baking. Reduces bright
 * / dark patchwork and colour seams between photos.
 */
data class ViewGain(val r: Float = 1f, val g: Float = 1f, val b: Float = 1f) {
    companion object {
        val NEUTRAL = ViewGain()
    }
}

/** Pure Kotlin exposure / white-balance normalisation for photo baking. */
object SpaceExposure {
    /**
     * Estimates gain from pixels with valid depth. Pixels are sampled on a
     * grid (`sampleStep`); mid-black and blown-out pixels are ignored. Without
     * a depth map all pixels are used. Gains are gently clamped so a single
     * badly lit photo cannot tint its neighbours.
     */
    fun estimateGain(
        pixels: IntArray,
        width: Int,
        height: Int,
        depthMm: ShortArray? = null,
        depthWidth: Int = 0,
        depthHeight: Int = 0,
        sampleStep: Int = 4,
        targetLuma: Float = 0.46f
    ): ViewGain {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return ViewGain.NEUTRAL
        val step = sampleStep.coerceAtLeast(1)
        val hasDepth = depthMm != null && depthWidth > 0 && depthHeight > 0
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var sumL = 0.0
        var count = 0
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                if (hasDepth) {
                    val depthIdx = DepthIntrinsics.depthIndexForImagePixel(
                        x.toFloat(), y.toFloat(), width, height, depthWidth, depthHeight
                    )
                    if (depthIdx < 0) {
                        x += step
                        continue
                    }
                    val d = depthMm!![depthIdx].toInt() and 0xFFFF
                    if (d == 0) {
                        x += step
                        continue
                    }
                }
                val color = pixels[y * width + x]
                val r = ((color ushr 16) and 0xFF) / 255f
                val g = ((color ushr 8) and 0xFF) / 255f
                val b = (color and 0xFF) / 255f
                val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                if (luma in 0.04f..0.96f) {
                    sumR += r
                    sumG += g
                    sumB += b
                    sumL += luma
                    count++
                }
                x += step
            }
            y += step
        }
        if (count < 12) return ViewGain.NEUTRAL
        val meanR = (sumR / count).toFloat().coerceAtLeast(1e-3f)
        val meanG = (sumG / count).toFloat().coerceAtLeast(1e-3f)
        val meanB = (sumB / count).toFloat().coerceAtLeast(1e-3f)
        val meanL = (sumL / count).toFloat().coerceAtLeast(1e-3f)

        val lumaGain = (targetLuma / meanL).coerceIn(0.72f, 1.38f)
        // Gentle gray-world balance; clamp so strongly coloured rooms keep their colour.
        val meanAll = (meanR + meanG + meanB) / 3f
        val wbR = (meanAll / meanR).coerceIn(0.86f, 1.16f)
        val wbG = (meanAll / meanG).coerceIn(0.86f, 1.16f)
        val wbB = (meanAll / meanB).coerceIn(0.86f, 1.16f)
        return ViewGain(
            r = (lumaGain * wbR).coerceIn(0.65f, 1.50f),
            g = (lumaGain * wbG).coerceIn(0.65f, 1.50f),
            b = (lumaGain * wbB).coerceIn(0.65f, 1.50f)
        )
    }
}

/** Formats a Space distance for the measurement overlay. */
object SpaceMeasurement {
    fun distanceMeters(a: FloatArray, b: FloatArray): Float {
        val dx = a[0] - b[0]
        val dy = a[1] - b[1]
        val dz = a[2] - b[2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    fun formatDistance(meters: Float): String {
        if (!meters.isFinite() || meters < 0f) return "—"
        return if (meters < 1f) "%.1f cm".format(java.util.Locale.US, meters * 100f)
        else "%.3f m".format(java.util.Locale.US, meters)
    }
}
