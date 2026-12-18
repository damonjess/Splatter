package com.example.splatter.processor.space

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Saves the per-corner atlas UVs (six floats per triangle, v = 0 at the top)
 * next to the mesh so the Space viewer can draw the baked photo atlas without
 * re-running reconstruction.
 */
object SpaceUvStore {
    const val FILENAME = "space_uvs.bin"
    private const val MAGIC = 0x53555631 // "SUV1"

    fun save(datasetDir: File, cornerUvs: FloatArray): Boolean {
        if (cornerUvs.isEmpty() || cornerUvs.size % 6 != 0) return false
        return try {
            val buffer = ByteBuffer.allocate(8 + cornerUvs.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            buffer.putInt(MAGIC)
            buffer.putInt(cornerUvs.size)
            for (v in cornerUvs) buffer.putFloat(v)
            File(datasetDir, FILENAME).writeBytes(buffer.array())
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Loads UVs for a mesh with [triangleCount] triangles; null if missing or malformed. */
    fun load(datasetDir: File, triangleCount: Int): FloatArray? {
        val file = File(datasetDir, FILENAME)
        if (!file.isFile) return null
        return try {
            val bytes = file.readBytes()
            if (bytes.size < 8) return null
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (buffer.int != MAGIC) return null
            val count = buffer.int
            if (count <= 0 || count % 6 != 0) return null
            if (triangleCount > 0 && count != triangleCount * 6) return null
            if (bytes.size != 8 + count * 4) return null
            val out = FloatArray(count)
            for (i in 0 until count) {
                val v = buffer.float
                if (!v.isFinite()) return null
                out[i] = v
            }
            out
        } catch (_: Exception) {
            null
        }
    }
}
