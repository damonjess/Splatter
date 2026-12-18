package com.example.splatter.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class PlaneCopyTest {

    @Test
    fun `strided depth plane strips row padding and keeps pixel bytes`() {
        val width = 3
        val height = 2
        val rowStride = 10 // 6 useful bytes + 4 bytes padding per row
        val pixelStride = 2
        val base = 4
        val buffer = ByteBuffer.allocate(64)
        for (i in 0 until buffer.capacity()) buffer.put(i, 0x77.toByte())
        for (row in 0 until height) {
            for (col in 0 until width) {
                val idx = base + row * rowStride + col * pixelStride
                buffer.put(idx, (row * 10 + col * 2).toByte())
                buffer.put(idx + 1, (1 + row * 10 + col * 2).toByte())
            }
        }
        buffer.position(base)
        val out = PlaneCopy.copyPlane(buffer, rowStride, pixelStride, width, height, 2)
        assertArrayEquals(
            byteArrayOf(0, 1, 2, 3, 4, 5, 10, 11, 12, 13, 14, 15),
            out
        )
        assertEquals("copy must not move the source position", base, buffer.position())
    }

    @Test
    fun `confidence plane with row padding is copied tightly`() {
        val width = 5
        val height = 3
        val rowStride = 8
        val buffer = ByteBuffer.allocate(40)
        for (row in 0 until height) {
            for (col in 0 until width) {
                buffer.put(row * rowStride + col, (row * 10 + col).toByte())
            }
        }
        val out = PlaneCopy.copyPlane(buffer, rowStride, 1, width, height, 1)
        assertArrayEquals(
            byteArrayOf(0, 1, 2, 3, 4, 10, 11, 12, 13, 14, 20, 21, 22, 23, 24),
            out
        )
    }

    @Test
    fun `empty plane and out of bounds bytes are safe`() {
        val buffer = ByteBuffer.allocate(4)
        buffer.put(0, 9)
        assertEquals(0, PlaneCopy.copyPlane(buffer, 2, 2, 0, 3, 2).size)
        assertEquals(0, PlaneCopy.copyPlane(buffer, 2, 2, 2, 0, 1).size)
        val truncated = PlaneCopy.copyPlane(buffer, 2, 2, 2, 2, 1)
        assertArrayEquals(byteArrayOf(9, 0, 0, 0), truncated)
    }
}
