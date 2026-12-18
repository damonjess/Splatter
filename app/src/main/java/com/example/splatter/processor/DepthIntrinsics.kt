package com.example.splatter.processor

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Depth-image intrinsics and camera-image -> depth-image mapping.
 *
 * ARCore reports raw intrinsics for the CPU camera image (for example a 4:3
 * 640x480 image). The raw depth image can have another aspect ratio (for
 * example 16:9 160x90 on the HONOR Magic8 Pro). In that case the depth image
 * is a centered crop of the camera view with square depth pixels that keep
 * the camera focal length. It is NOT stretched across the full 4:3 field of
 * view.
 *
 * Scaling fx by depthWidth/imageWidth and fy by depthHeight/imageHeight
 * compresses vertical angles whenever the aspect ratios differ, and a
 * normalized `u * depthWidth / imageWidth` lookup samples the wrong row of
 * the depth map for occlusion.
 *
 * The derivation below works for both cases:
 *  - same aspect ratio: scaleX == scaleY, so cx/cy scale normally;
 *  - different aspect ratio: both focal axes use the larger scale, and the
 *    principal point shifts for the centered crop of the smaller dimension.
 *
 * Pure Kotlin, no Android imports.
 */
data class DepthIntrinsics(
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    val imageToDepthScale: Float,
    val imageCx: Float,
    val imageCy: Float,
    val depthWidth: Int,
    val depthHeight: Int,
    val imageWidth: Int,
    val imageHeight: Int
) {
    /** Continuous depth-image x coordinate for a continuous camera-image x. */
    fun depthXForImageX(imageX: Float): Float =
        cx + (imageX - imageCx) * imageToDepthScale

    /** Continuous depth-image y coordinate for a continuous camera-image y. */
    fun depthYForImageY(imageY: Float): Float =
        cy + (imageY - imageCy) * imageToDepthScale

    /** True when a camera-image pixel centre falls inside the depth crop. */
    fun coversImagePixel(imageU: Float, imageV: Float): Boolean {
        if (depthWidth <= 0 || depthHeight <= 0) return false
        val u = depthXForImageX(imageU)
        val v = depthYForImageY(imageV)
        return u.isFinite() && v.isFinite() &&
            u >= -0.5f && u <= depthWidth - 0.5f &&
            v >= -0.5f && v <= depthHeight - 0.5f
    }

    /**
     * Flat row-major depth index for a camera-image pixel, or -1 when the
     * pixel lies outside the depth crop. Nearest-neighbour lookup is enough
     * for depth occlusion tests; out-of-crop pixels must NOT be clamped to
     * the border because the border depth belongs to a different direction.
     */
    fun depthIndexForImagePixel(imageU: Float, imageV: Float): Int {
        if (!coversImagePixel(imageU, imageV)) return -1
        val du = depthXForImageX(imageU).roundToInt().coerceIn(0, depthWidth - 1)
        val dv = depthYForImageY(imageV).roundToInt().coerceIn(0, depthHeight - 1)
        return dv * depthWidth + du
    }

    companion object {
        /**
         * Depth lookup from image and depth dimensions alone. The centered
         * crop mapping does not depend on the focal values, so colour and
         * exposure code can use the same rule as the geometry path.
         */
        fun depthIndexForImagePixel(
            imageU: Float,
            imageV: Float,
            imageWidth: Int,
            imageHeight: Int,
            depthWidth: Int,
            depthHeight: Int
        ): Int {
            if (imageWidth <= 0 || imageHeight <= 0 || depthWidth <= 0 || depthHeight <= 0) return -1
            val scale = max(depthWidth.toFloat() / imageWidth, depthHeight.toFloat() / imageHeight)
            val u = imageU * scale - (imageWidth * scale - depthWidth) * 0.5f
            val v = imageV * scale - (imageHeight * scale - depthHeight) * 0.5f
            if (!u.isFinite() || !v.isFinite()) return -1
            if (u < -0.5f || v < -0.5f || u > depthWidth - 0.5f || v > depthHeight - 0.5f) return -1
            val du = u.roundToInt().coerceIn(0, depthWidth - 1)
            val dv = v.roundToInt().coerceIn(0, depthHeight - 1)
            return dv * depthWidth + du
        }

        /**
         * Derives depth intrinsics from the camera image intrinsics. Returns
         * null for invalid sizes or focal values so callers can skip depth
         * alignment instead of silently using a stretched projection.
         */
        fun fromImage(
            imageFx: Float,
            imageFy: Float,
            imageCx: Float,
            imageCy: Float,
            imageWidth: Int,
            imageHeight: Int,
            depthWidth: Int,
            depthHeight: Int
        ): DepthIntrinsics? {
            if (imageWidth <= 0 || imageHeight <= 0 || depthWidth <= 0 || depthHeight <= 0) return null
            if (!(imageFx > 0f) || !(imageFy > 0f) || !imageCx.isFinite() || !imageCy.isFinite()) return null
            val ix = depthWidth.toFloat() / imageWidth.toFloat()
            val iy = depthHeight.toFloat() / imageHeight.toFloat()
            // Square depth pixels: both axes use the same image-plane scale.
            val scale = max(ix, iy)
            val fx = imageFx * scale
            val fy = imageFy * scale
            // Centered crop: the depth image's principal point is shifted by
            // half of the removed image margins, expressed in depth pixels.
            val cx = imageCx * scale - (imageWidth * scale - depthWidth) * 0.5f
            val cy = imageCy * scale - (imageHeight * scale - depthHeight) * 0.5f
            if (!fx.isFinite() || !fy.isFinite() || !cx.isFinite() || !cy.isFinite()) return null
            return DepthIntrinsics(
                fx = fx,
                fy = fy,
                cx = cx,
                cy = cy,
                imageToDepthScale = scale,
                imageCx = imageCx,
                imageCy = imageCy,
                depthWidth = depthWidth,
                depthHeight = depthHeight,
                imageWidth = imageWidth,
                imageHeight = imageHeight
            )
        }
    }
}
