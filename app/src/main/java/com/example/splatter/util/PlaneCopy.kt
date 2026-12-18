package com.example.splatter.util

import java.nio.ByteBuffer

/**
 * Copies a plane from an Android media Image (or any strided byte buffer)
 * into a tightly packed row-major byte array. Pure Kotlin so the stride and
 * padding rules can be tested on the JVM.
 */
object PlaneCopy {
    fun copyPlane(
        buffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        width: Int,
        height: Int,
        bytesPerPixel: Int
    ): ByteArray {
        require(width >= 0 && height >= 0 && bytesPerPixel > 0) { "Invalid plane size" }
        val out = ByteArray(width * height * bytesPerPixel)
        if (width == 0 || height == 0) return out
        val base = buffer.position()
        val limit = buffer.limit()
        if (rowStride <= 0 || pixelStride <= 0) return out
        var dst = 0
        for (row in 0 until height) {
            val rowStart = base + row * rowStride
            for (col in 0 until width) {
                val src = rowStart + col * pixelStride
                for (b in 0 until bytesPerPixel) {
                    val idx = src + b
                    out[dst++] = if (idx in base until limit) buffer.get(idx) else 0
                }
            }
        }
        return out
    }
}
