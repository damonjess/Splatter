package com.example.splatter.processor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthIntrinsicsTest {

    @Test
    fun `16 by 9 depth crop keeps camera focal length and shifts principal point`() {
        // HONOR Magic8 Pro values measured from a real scan: 640x480 camera
        // intrinsics and a centered 160x90 depth crop.
        val intr = DepthIntrinsics.fromImage(
            imageFx = 432.672f, imageFy = 431.248f,
            imageCx = 320.288f, imageCy = 239.188f,
            imageWidth = 640, imageHeight = 480,
            depthWidth = 160, depthHeight = 90
        )!!
        assertEquals(0.25f, intr.imageToDepthScale, 1e-6f)
        assertEquals(108.168f, intr.fx, 1e-3f)
        assertEquals(107.812f, intr.fy, 1e-3f)
        assertEquals(80.072f, intr.cx, 1e-3f)
        assertEquals(44.797f, intr.cy, 1e-3f)
        // The old fy * 90 / 480 mapping compressed vertical angles.
        val oldStretchedFy = 431.248f * 90f / 480f
        assertTrue("correct fy must not be the stretched value", kotlin.math.abs(intr.fy - oldStretchedFy) > 20f)
    }

    @Test
    fun `equal aspect ratio depth uses the simple uniform scale`() {
        val intr = DepthIntrinsics.fromImage(
            imageFx = 432.672f, imageFy = 431.248f,
            imageCx = 320.288f, imageCy = 239.188f,
            imageWidth = 640, imageHeight = 480,
            depthWidth = 160, depthHeight = 120
        )!!
        assertEquals(0.25f, intr.imageToDepthScale, 1e-6f)
        assertEquals(108.168f, intr.fx, 1e-3f)
        assertEquals(107.812f, intr.fy, 1e-3f)
        assertEquals(80.072f, intr.cx, 1e-3f)
        assertEquals(59.797f, intr.cy, 1e-3f)
    }

    @Test
    fun `camera pixels round trip to depth pixels and outside the crop is rejected`() {
        val intr = DepthIntrinsics.fromImage(
            imageFx = 432.672f, imageFy = 431.248f,
            imageCx = 320.288f, imageCy = 239.188f,
            imageWidth = 640, imageHeight = 480,
            depthWidth = 160, depthHeight = 90
        )!!
        val duSamples = intArrayOf(0, 1, 37, 80, 159)
        val dvSamples = intArrayOf(0, 1, 22, 45, 89)
        for (dv in dvSamples) {
            for (du in duSamples) {
                val imageX = intr.imageCx + (du - intr.cx) / intr.imageToDepthScale
                val imageY = intr.imageCy + (dv - intr.cy) / intr.imageToDepthScale
                assertEquals(
                    "depth pixel $du,$dv",
                    dv * 160 + du,
                    DepthIntrinsics.depthIndexForImagePixel(imageX, imageY, 640, 480, 160, 90)
                )
            }
        }
        // Image rows above/below the centered 16:9 crop have no depth sample.
        assertEquals(-1, DepthIntrinsics.depthIndexForImagePixel(320f, 5f, 640, 480, 160, 90))
        assertEquals(-1, DepthIntrinsics.depthIndexForImagePixel(320f, 475f, 640, 480, 160, 90))
        // Image row 60 is the first row of the crop; row 100 maps to depth row 10.
        assertEquals(0 * 160 + 80, DepthIntrinsics.depthIndexForImagePixel(320f, 60f, 640, 480, 160, 90))
        assertEquals(10 * 160 + 80, DepthIntrinsics.depthIndexForImagePixel(320f, 100f, 640, 480, 160, 90))
        assertTrue(!intr.coversImagePixel(320f, 5f))
        assertTrue(intr.coversImagePixel(320f, 100f))
    }

    @Test
    fun `invalid depth or image sizes and focal values return null`() {
        assertNull(DepthIntrinsics.fromImage(400f, 400f, 320f, 240f, 640, 480, 0, 90))
        assertNull(DepthIntrinsics.fromImage(400f, 400f, 320f, 240f, 0, 480, 160, 90))
        assertNull(DepthIntrinsics.fromImage(0f, 400f, 320f, 240f, 640, 480, 160, 90))
        assertNull(DepthIntrinsics.fromImage(400f, 400f, Float.NaN, 240f, 640, 480, 160, 90))
        assertEquals(-1, DepthIntrinsics.depthIndexForImagePixel(10f, 10f, 0, 480, 160, 90))
    }
}
