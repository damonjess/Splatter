package com.example.splatter.processor

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class PhotogrammetryProcessorTest {

    @Test
    fun highConfidenceDepthPixelsAreKeptWhenConfidenceIsUnsigned() {
        // 255 (high confidence) is -1 when read as a signed Byte; it must not
        // be treated as low confidence.
        val depth = shortArrayOf(1000, 1500, 0, 2000)
        val confidence = byteArrayOf(
            255.toByte(), // 255 -> keep
            120,          // 120 -> keep
            (-1).toByte(), // 255 -> keep (depth is already invalid)
            10            // 10 -> drop
        )

        PhotogrammetryProcessor.maskLowConfidenceDepth(depth, confidence, threshold = 75)

        assertArrayEquals(shortArrayOf(1000, 1500, 0, 0), depth)
    }
}
