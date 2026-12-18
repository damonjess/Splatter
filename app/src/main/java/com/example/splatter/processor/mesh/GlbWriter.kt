package com.example.splatter.processor.mesh

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Writes a [TriangleMesh] as a binary glTF 2.0 file (.glb) — the format
 * AR/3D viewers, Blender, Windows 3D Viewer, three.js and Polycam itself
 * consume, unlike the raw PLY/OBJ the app exported before.
 *
 * The container is the standard two-chunk GLB layout:
 *
 * ```
 * header   12 bytes  magic "glTF", version 2, total length
 * chunk 0   JSON     (space-padded to 4 bytes)
 * chunk 1   BIN      (zero-padded to 4 bytes): POSITION, COLOR_0, indices
 * ```
 *
 * Geometry is emitted as float32 POSITION + float32 COLOR_0 vertex colours
 * (so the model keeps the colours baked from the captured photos) and
 * uint32 indices. Y-up conversion is *not* applied: the app's world is
 * Y-up/down depending on the capture, but glTF's Y-up convention is the
 * closest match, so the mesh is written as-is.
 *
 * Pure Kotlin — no Android APIs — so it can be unit tested on the JVM.
 */
object GlbWriter {

    private const val MAGIC = 0x46546C67 // "glTF"
    private const val VERSION = 2
    private const val CHUNK_JSON = 0x4E4F534A // "JSON"
    private const val CHUNK_BIN = 0x004E4942  // "BIN\0"

    private const val FLOAT = 5126
    private const val UINT = 5125
    private const val ARRAY_BUFFER = 34962
    private const val ELEMENT_ARRAY_BUFFER = 34963

    /** Encodes [mesh] into a complete .glb file. */
    fun encode(mesh: TriangleMesh, generator: String = "Splatter"): ByteArray {
        val vertexCount = mesh.vertexCount
        val indexCount = mesh.triangles.size
        require(vertexCount > 0) { "mesh has no vertices" }

        // ---- binary chunk ----
        val positionsBytes = vertexCount * 3 * 4
        val colorsBytes = vertexCount * 3 * 4
        val indicesBytes = indexCount * 4
        val bin = ByteBuffer.allocate(positionsBytes + colorsBytes + indicesBytes)
            .order(ByteOrder.LITTLE_ENDIAN)

        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var minZ = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
        for (i in 0 until vertexCount) {
            val x = mesh.positions[i * 3]
            val y = mesh.positions[i * 3 + 1]
            val z = mesh.positions[i * 3 + 2]
            bin.putFloat(x); bin.putFloat(y); bin.putFloat(z)
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y
            if (z < minZ) minZ = z; if (z > maxZ) maxZ = z
        }

        val hasColors = mesh.colors.size >= vertexCount * 3
        for (i in 0 until vertexCount) {
            if (hasColors) {
                bin.putFloat(mesh.colors[i * 3].coerceIn(0f, 1f))
                bin.putFloat(mesh.colors[i * 3 + 1].coerceIn(0f, 1f))
                bin.putFloat(mesh.colors[i * 3 + 2].coerceIn(0f, 1f))
            } else {
                bin.putFloat(0.8f); bin.putFloat(0.8f); bin.putFloat(0.8f)
            }
        }

        for (i in 0 until indexCount) {
            bin.putInt(mesh.triangles[i])
        }

        val binBytes = bin.array()

        // ---- JSON chunk ----
        val json = buildString {
            append("{\"asset\":{\"version\":\"2.0\",\"generator\":\"")
            append(escape(generator))
            append("\"},\"scene\":0,\"scenes\":[{\"nodes\":[0]}],\"nodes\":[{\"mesh\":0}],")
            append("\"meshes\":[{\"name\":\"SplatterScan\",\"primitives\":[{")
            append("\"attributes\":{\"POSITION\":0,\"COLOR_0\":1},\"indices\":2,\"mode\":4,\"material\":0}]}],")
            // Double-sided so the room scan is visible from outside the walls
            // in external glTF viewers as well as in the app.
            append("\"materials\":[{\"doubleSided\":true,\"pbrMetallicRoughness\":")
            append("{\"baseColorFactor\":[1.0,1.0,1.0,1.0],\"metallicFactor\":0.0,\"roughnessFactor\":1.0}}],")
            append("\"buffers\":[{\"byteLength\":").append(binBytes.size).append("}],")
            append("\"bufferViews\":[")
            append("{\"buffer\":0,\"byteOffset\":0,\"byteLength\":").append(positionsBytes)
            append(",\"target\":").append(ARRAY_BUFFER).append("},")
            append("{\"buffer\":0,\"byteOffset\":").append(positionsBytes)
            append(",\"byteLength\":").append(colorsBytes)
            append(",\"target\":").append(ARRAY_BUFFER).append("},")
            append("{\"buffer\":0,\"byteOffset\":").append(positionsBytes + colorsBytes)
            append(",\"byteLength\":").append(indicesBytes)
            append(",\"target\":").append(ELEMENT_ARRAY_BUFFER).append("}],")
            append("\"accessors\":[")
            append("{\"bufferView\":0,\"componentType\":").append(FLOAT)
            append(",\"count\":").append(vertexCount).append(",\"type\":\"VEC3\",\"min\":")
            append(boundsMin(minX, minY, minZ))
            append(",\"max\":").append(boundsMax(maxX, maxY, maxZ)).append("},")
            append("{\"bufferView\":1,\"componentType\":").append(FLOAT)
            append(",\"count\":").append(vertexCount).append(",\"type\":\"VEC3\"},")
            append("{\"bufferView\":2,\"componentType\":").append(UINT)
            append(",\"count\":").append(indexCount).append(",\"type\":\"SCALAR\"}")
            append("]}")
        }

        val jsonBytes = json.toByteArray(Charsets.UTF_8)
        val jsonPadded = padTo4(jsonBytes, 0x20)   // JSON chunks pad with spaces
        val binPadded = padTo4(binBytes, 0x00)

        val total = 12 + 8 + jsonPadded.size + 8 + binPadded.size
        val out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(MAGIC)
        out.putInt(VERSION)
        out.putInt(total)
        out.putInt(jsonPadded.size)
        out.putInt(CHUNK_JSON)
        out.put(jsonPadded)
        out.putInt(binPadded.size)
        out.putInt(CHUNK_BIN)
        out.put(binPadded)
        return out.array()
    }

    /**
     * Encodes [mesh] as a textured .glb. All coordinates stay in the app's
     * world frame. Every triangle corner gets its own vertex with TEXCOORD_0
     * taken from [cornerUvs] (six floats per triangle, v=0 at the top, as
     * glTF expects). The atlas image is embedded in the binary chunk, so the
     * exported .glb is a single self-contained textured file.
     */
    fun encodeTextured(
        mesh: TriangleMesh,
        textureBytes: ByteArray,
        cornerUvs: FloatArray,
        mimeType: String = "image/jpeg",
        generator: String = "Splatter"
    ): ByteArray {
        val triCount = mesh.triangleCount
        val srcVerts = mesh.vertexCount
        require(srcVerts > 0 && triCount > 0) { "mesh has no triangles" }
        require(cornerUvs.size >= triCount * 6) { "cornerUvs too small" }
        require(textureBytes.isNotEmpty()) { "texture is empty" }

        val vertexCount = triCount * 3
        val positionsBytes = vertexCount * 3 * 4
        val colorsBytes = vertexCount * 3 * 4
        val uvsBytes = vertexCount * 2 * 4
        val indicesBytes = vertexCount * 4
        val texOffset = positionsBytes + colorsBytes + uvsBytes + indicesBytes
        val bin = ByteBuffer.allocate(texOffset + textureBytes.size).order(ByteOrder.LITTLE_ENDIAN)

        val hasColors = mesh.colors.size >= srcVerts * 3
        val p = mesh.positions
        val t = mesh.triangles
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var minZ = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
        for (f in 0 until triCount) {
            for (c in 0..2) {
                val vi = t[f * 3 + c]
                val x = p[vi * 3]; val y = p[vi * 3 + 1]; val z = p[vi * 3 + 2]
                bin.putFloat(x); bin.putFloat(y); bin.putFloat(z)
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (y < minY) minY = y; if (y > maxY) maxY = y
                if (z < minZ) minZ = z; if (z > maxZ) maxZ = z
            }
        }
        for (f in 0 until triCount) {
            for (c in 0..2) {
                val vi = t[f * 3 + c]
                if (hasColors) {
                    bin.putFloat(mesh.colors[vi * 3].coerceIn(0f, 1f))
                    bin.putFloat(mesh.colors[vi * 3 + 1].coerceIn(0f, 1f))
                    bin.putFloat(mesh.colors[vi * 3 + 2].coerceIn(0f, 1f))
                } else {
                    bin.putFloat(0.8f); bin.putFloat(0.8f); bin.putFloat(0.8f)
                }
            }
        }
        for (f in 0 until triCount) {
            for (c in 0..2) {
                val base = f * 6 + c * 2
                bin.putFloat(cornerUvs[base].coerceIn(0f, 1f))
                bin.putFloat(cornerUvs[base + 1].coerceIn(0f, 1f))
            }
        }
        for (i in 0 until vertexCount) bin.putInt(i)
        bin.put(textureBytes)
        val binBytes = bin.array()

        val mime = if (mimeType.equals("image/png", ignoreCase = true)) "image/png" else "image/jpeg"
        val json = buildString {
            append("{\"asset\":{\"version\":\"2.0\",\"generator\":\"")
            append(escape(generator))
            append("\"},\"scene\":0,\"scenes\":[{\"nodes\":[0]}],\"nodes\":[{\"mesh\":0,\"name\":\"SplatterSpace\"}],")
            append("\"meshes\":[{\"name\":\"SplatterSpace\",\"primitives\":[{")
            append("\"attributes\":{\"POSITION\":0,\"COLOR_0\":1,\"TEXCOORD_0\":2},\"indices\":3,\"mode\":4,\"material\":0}]}],")
            append("\"materials\":[{\"name\":\"SplatterPhoto\",\"doubleSided\":true,\"pbrMetallicRoughness\":")
            append("{\"baseColorFactor\":[1.0,1.0,1.0,1.0],\"baseColorTexture\":{\"index\":0},\"metallicFactor\":0.0,\"roughnessFactor\":1.0}}],")
            append("\"textures\":[{\"source\":0,\"sampler\":0}],")
            append("\"images\":[{\"bufferView\":4,\"mimeType\":\"").append(mime).append("\"}],")
            append("\"samplers\":[{\"magFilter\":9729,\"minFilter\":9987,\"wrapS\":33071,\"wrapT\":33071}],")
            append("\"buffers\":[{\"byteLength\":").append(binBytes.size).append("}],")
            append("\"bufferViews\":[")
            append("{\"buffer\":0,\"byteOffset\":0,\"byteLength\":").append(positionsBytes)
            append(",\"target\":").append(ARRAY_BUFFER).append("},")
            append("{\"buffer\":0,\"byteOffset\":").append(positionsBytes)
            append(",\"byteLength\":").append(colorsBytes)
            append(",\"target\":").append(ARRAY_BUFFER).append("},")
            append("{\"buffer\":0,\"byteOffset\":").append(positionsBytes + colorsBytes)
            append(",\"byteLength\":").append(uvsBytes)
            append(",\"target\":").append(ARRAY_BUFFER).append("},")
            append("{\"buffer\":0,\"byteOffset\":").append(positionsBytes + colorsBytes + uvsBytes)
            append(",\"byteLength\":").append(indicesBytes)
            append(",\"target\":").append(ELEMENT_ARRAY_BUFFER).append("},")
            append("{\"buffer\":0,\"byteOffset\":").append(texOffset)
            append(",\"byteLength\":").append(textureBytes.size).append("}],")
            append("\"accessors\":[")
            append("{\"bufferView\":0,\"componentType\":").append(FLOAT)
            append(",\"count\":").append(vertexCount).append(",\"type\":\"VEC3\",\"min\":")
            append(boundsMin(minX, minY, minZ))
            append(",\"max\":").append(boundsMax(maxX, maxY, maxZ)).append("},")
            append("{\"bufferView\":1,\"componentType\":").append(FLOAT)
            append(",\"count\":").append(vertexCount).append(",\"type\":\"VEC3\"},")
            append("{\"bufferView\":2,\"componentType\":").append(FLOAT)
            append(",\"count\":").append(vertexCount).append(",\"type\":\"VEC2\"},")
            append("{\"bufferView\":3,\"componentType\":").append(UINT)
            append(",\"count\":").append(vertexCount).append(",\"type\":\"SCALAR\"}")
            append("]}")
        }

        val jsonBytes = json.toByteArray(Charsets.UTF_8)
        val jsonPadded = padTo4(jsonBytes, 0x20)
        val binPadded = padTo4(binBytes, 0x00)
        val total = 12 + 8 + jsonPadded.size + 8 + binPadded.size
        val out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(MAGIC)
        out.putInt(VERSION)
        out.putInt(total)
        out.putInt(jsonPadded.size)
        out.putInt(CHUNK_JSON)
        out.put(jsonPadded)
        out.putInt(binPadded.size)
        out.putInt(CHUNK_BIN)
        out.put(binPadded)
        return out.array()
    }

    private fun padTo4(bytes: ByteArray, pad: Int): ByteArray {
        val remainder = bytes.size % 4
        if (remainder == 0) return bytes
        val padded = ByteArray(bytes.size + (4 - remainder)) { pad.toByte() }
        System.arraycopy(bytes, 0, padded, 0, bytes.size)
        return padded
    }

    /** glTF requires separate min and max arrays on POSITION. */
    private fun boundsMin(minX: Float, minY: Float, minZ: Float): String =
        "[$minX,$minY,$minZ]"

    private fun boundsMax(maxX: Float, maxY: Float, maxZ: Float): String =
        "[$maxX,$maxY,$maxZ]"

    private fun escape(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")
}
