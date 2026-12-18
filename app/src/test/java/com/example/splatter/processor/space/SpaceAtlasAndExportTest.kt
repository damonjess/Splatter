package com.example.splatter.processor.space

import com.example.splatter.processor.mesh.GlbWriter
import com.example.splatter.processor.mesh.MeshIo
import com.example.splatter.processor.mesh.TriangleMesh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SpaceAtlasAndExportTest {

    private fun planeMesh(): TriangleMesh {
        val positions = floatArrayOf(
            -1f, 1f, 0f,
            1f, 1f, 0f,
            1f, -1f, 0f,
            -1f, -1f, 0f
        )
        val triangles = intArrayOf(0, 1, 2, 0, 2, 3)
        val mesh = TriangleMesh(positions, FloatArray(12) { 0.5f }, triangles)
        mesh.computeNormals()
        return mesh
    }

    /** Pipeline camera at (0,0,-3) looking +Z; world X right, world Y up. */
    private fun cameraPose(): FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, -1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, -3f, 1f
    )

    private fun photoPixels(w: Int = 640, h: Int = 480): IntArray =
        IntArray(w * h) { i ->
            val u = i % w
            val v = i / w
            val r = (u * 255 / (w - 1)).coerceIn(0, 255)
            val g = (v * 255 / (h - 1)).coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or (40 + (u + v) % 80)
        }

    private fun viewMeta(depthMm: Int = 3000, gainR: Float = 1f): AtlasViewMeta {
        val depth = ShortArray(160 * 120) { depthMm.toShort() }
        return AtlasViewMeta(
            pose = cameraPose(),
            fx = 400f, fy = 400f, cx = 320f, cy = 240f,
            imgWidth = 640, imgHeight = 480,
            depthMm = depth, depthWidth = 160, depthHeight = 120,
            gainR = gainR, gainG = gainR, gainB = gainR
        )
    }

    @Test
    fun `atlas charts packs and photo-projects a plane without seams`() {
        val mesh = planeMesh()
        val builder = SpaceTextureAtlas.prepare(mesh, listOf(viewMeta()), maxSize = 1024)
        assertNotNull("atlas builder should be created", builder)
        assertEquals(listOf(0), builder!!.viewsNeeded().toList())
        val pixels = photoPixels()
        builder.rasterizeView(0, pixels, 640, 480)
        val result = builder.finish()
        assertTrue("atlas valid, painted ${result.paintedTriangles}/${result.totalTriangles}", result.valid)
        assertEquals(2, result.paintedTriangles)
        assertEquals(2, result.totalTriangles)
        assertTrue(result.chartCount >= 1)
        assertEquals(1024 * 1024, result.pixels.size)
        assertEquals(2 * 6, result.cornerUvs.size)
        for (i in result.cornerUvs.indices) {
            val v = result.cornerUvs[i]
            assertTrue("uv[$i]=$v in range", v in 0f..1f)
        }
        var nonGray = 0
        for (c in result.pixels) {
            if (c != 0xFF808080.toInt()) nonGray++
        }
        assertTrue("atlas has painted texels: $nonGray", nonGray > 1000)
        // Vertex colours were accumulated from photo samples (not left at 0.5/0.62).
        var coloured = 0
        for (i in 0 until mesh.vertexCount) {
            val r = mesh.colors[i * 3]
            val g = mesh.colors[i * 3 + 1]
            if (kotlin.math.abs(r - 0.5f) > 0.02f || kotlin.math.abs(g - 0.5f) > 0.02f) coloured++
        }
        assertEquals("all 4 vertices coloured from photos", 4, coloured)
    }

    @Test
    fun `a view occluded by depth does not paint the mesh`() {
        val mesh = planeMesh()
        // Depth says the surface is 1 m away, but the plane is 3 m from camera.
        val builder = SpaceTextureAtlas.prepare(mesh, listOf(viewMeta(depthMm = 1000)), maxSize = 512)
        assertNull("occluded view should leave no assignable triangles", builder)
    }

    @Test
    fun `per texel depth check blocks an occluder from painting a visible surface`() {
        fun nonGray(pixels: IntArray): Int = pixels.count { it != 0xFF808080.toInt() }
        val meshA = planeMesh()
        val cleanBuilder = SpaceTextureAtlas.prepare(meshA, listOf(viewMeta(depthMm = 3000)), maxSize = 512)!!
        cleanBuilder.rasterizeView(0, photoPixels(), 640, 480)
        val clean = cleanBuilder.finish()
        assertTrue(clean.valid)
        val cleanCount = nonGray(clean.pixels)
        assertTrue("clean atlas should be mostly painted: $cleanCount", cleanCount > 20_000)

        // Left half of the photo has an occluder at 1 m; the wall is at 3 m.
        val meshB = planeMesh()
        val depth = ShortArray(160 * 120) { i ->
            val du = i % 160
            (if (du < 80) 1000 else 3000).toShort()
        }
        val meta = AtlasViewMeta(
            pose = cameraPose(),
            fx = 400f, fy = 400f, cx = 320f, cy = 240f,
            imgWidth = 640, imgHeight = 480,
            depthMm = depth, depthWidth = 160, depthHeight = 120,
            gainR = 1f, gainG = 1f, gainB = 1f
        )
        val occBuilder = SpaceTextureAtlas.prepare(meshB, listOf(meta), maxSize = 512)
        assertNotNull("the visible right half still lets the view be chosen", occBuilder)
        occBuilder!!.rasterizeView(0, photoPixels(), 640, 480)
        val occluded = occBuilder.finish()
        assertTrue("each triangle has visible texels, so the result is still usable", occluded.valid)
        val occludedCount = nonGray(occluded.pixels)
        assertTrue(
            "occluder-covered half must not be painted: clean=$cleanCount occluded=$occludedCount",
            occludedCount < cleanCount * 0.80f
        )
        assertTrue("visible right half is still painted: $occludedCount", occludedCount > cleanCount * 0.20f)
    }

    @Test
    fun `clean view is chosen over an occluded view with the same pose`() {
        val mesh = planeMesh()
        val views = listOf(
            viewMeta(depthMm = 1000),
            viewMeta(depthMm = 3000, gainR = 1.05f)
        )
        val builder = SpaceTextureAtlas.prepare(mesh, views, maxSize = 512)
        assertNotNull(builder)
        assertEquals(listOf(1), builder!!.viewsNeeded().toList())
        builder.rasterizeView(1, photoPixels(), 640, 480)
        val result = builder.finish()
        assertTrue(result.valid)
        assertEquals(2, result.paintedTriangles)
    }

    @Test
    fun `exposure gain is applied when sampling photo texels`() {
        val mesh = planeMesh()
        val builder = SpaceTextureAtlas.prepare(mesh, listOf(viewMeta(gainR = 1.5f)), maxSize = 512)
        assertNotNull(builder)
        val solid = IntArray(640 * 480) { 0xFF404040.toInt() }
        builder!!.rasterizeView(0, solid, 640, 480)
        val result = builder.finish()
        assertTrue(result.valid)
        // All channels get the 1.5 gain: 0x40 * 1.5 = 0x60 (96).
        var found = false
        for (c in result.pixels) {
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            if (r == 0x60 && g == 0x60 && b == 0x60) { found = true; break }
        }
        assertTrue("gain-adjusted texel present", found)
    }

    @Test
    fun `cleaner removes duplicates degenerates and tiny floating islands`() {
        // Main 2 x 2 quad = 2 triangles; plus a duplicate face, a degenerate
        // face, and a separate island with 2 triangles.
        val positions = floatArrayOf(
            // main quad (verts 0..3)
            0f, 0f, 0f,
            1f, 0f, 0f,
            1f, 0f, 1f,
            0f, 0f, 1f,
            // floating island (verts 4..6)
            5f, 0f, 5f,
            5.2f, 0f, 5f,
            5f, 0f, 5.2f,
            // far single triangle used only for degenerate test (verts 7..9)
            10f, 0f, 10f,
            11f, 0f, 10f,
            12f, 0f, 10f
        )
        val triangles = intArrayOf(
            0, 1, 2,
            0, 2, 3,
            // duplicate with opposite winding
            0, 2, 1,
            // collinear degenerate
            7, 8, 9,
            // floating island (1 triangle)
            4, 5, 6
        )
        val mesh = TriangleMesh(positions, FloatArray(30) { 0.5f }, triangles)
        val cleaned = SpaceMeshCleaner.clean(mesh, minComponentTriangles = 2)
        assertEquals("duplicates, degenerate and island removed", 2, cleaned.triangleCount)
        assertEquals(4, cleaned.vertexCount)
        // Main quad is intact.
        val box = cleaned.boundingBox()
        assertEquals(0f, box[0], 1e-5f)
        assertEquals(1f, box[3], 1e-5f)
      }

    @Test
    fun `keepMainComponents drops floating islands relative to the whole mesh`() {
        // Main floor: 10 x 10 quads = 200 triangles.
        val positions = ArrayList<Float>()
        val triangles = ArrayList<Int>()
        for (z in 0..10) {
            for (x in 0..10) {
                positions.add(x * 0.2f); positions.add(0f); positions.add(z * 0.2f)
            }
        }
        for (z in 0 until 10) {
            for (x in 0 until 10) {
                val a = z * 11 + x
                val b = a + 1
                val c = a + 11 + 1
                val d = a + 11
                triangles.add(a); triangles.add(b); triangles.add(c)
                triangles.add(a); triangles.add(c); triangles.add(d)
            }
        }
        // Floating 2-triangle island far from the main floor.
        val base = positions.size / 3
        positions.addAll(listOf(9f, 0f, 9f, 9f, 0f, 9.4f, 9.4f, 0f, 9.4f, 9.4f, 0f, 9f))
        triangles.addAll(listOf(base, base + 1, base + 2, base, base + 2, base + 3))
        val mesh = TriangleMesh(
            positions.toFloatArray(), FloatArray((positions.size / 3) * 3) { 0.5f }, triangles.toIntArray()
        )
        val keptAll = SpaceMeshCleaner.clean(mesh, minComponentTriangles = 1)
        assertEquals(202, keptAll.triangleCount)
        val mainOnly = SpaceMeshCleaner.keepMainComponents(mesh, minTriangles = 80, minFraction = 0.01f)
        assertEquals("floating island removed, main floor intact", 200, mainOnly.triangleCount)
        assertTrue(mainOnly.boundingBox()[3] <= 2.01f)
    }

    @Test
    fun `cleaning an empty mesh returns an empty mesh`() {
        val empty = TriangleMesh(FloatArray(0), FloatArray(0), IntArray(0))
        val cleaned = SpaceMeshCleaner.clean(empty)
        assertEquals(0, cleaned.vertexCount)
        assertEquals(0, cleaned.triangleCount)
    }

    @Test
    fun `textured GLB embeds the image UVs and per-corner attributes`() {
        val mesh = planeMesh()
        val uvs = floatArrayOf(
            0.1f, 0.1f, 0.2f, 0.1f, 0.2f, 0.2f,
            0.1f, 0.1f, 0.2f, 0.2f, 0.1f, 0.2f
        )
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte(), 1, 2, 3)
        val glb = GlbWriter.encodeTextured(mesh, fakeJpeg, uvs, "image/jpeg", "SplatterTest")
        assertTrue(glb.size > 20)
        assertEquals("glTF", String(glb, 0, 4, Charsets.US_ASCII))
        val buf = ByteBuffer.wrap(glb).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(2, buf.getInt(4))
        assertEquals(glb.size, buf.getInt(8))
        val jsonLen = buf.getInt(12)
        assertEquals(0x4E4F534A, buf.getInt(16))
        val json = String(glb, 20, jsonLen, Charsets.UTF_8)
        assertTrue(json.contains("\"TEXCOORD_0\":2"))
        assertTrue(json.contains("\"baseColorTexture\":{\"index\":0}"))
        assertTrue(json.contains("\"mimeType\":\"image/jpeg\""))
        assertTrue(json.contains("\"count\":6")) // 2 triangles x 3 corners
        assertTrue(json.contains("SplatterTest"))
        val binHeader = 20 + jsonLen
        assertEquals(0x004E4942, buf.getInt(binHeader + 4))
        val binLen = buf.getInt(binHeader)
        assertEquals(glb.size, binHeader + 8 + binLen)
        // Texture bytes sit inside the embedded image buffer view in BIN.
        assertTrue(json.contains("\"images\":[{\"bufferView\":4"))
        var foundTexture = false
        var start = binHeader + 8
        while (start + fakeJpeg.size <= glb.size) {
            var matches = true
            for (i in fakeJpeg.indices) {
                if (glb[start + i] != fakeJpeg[i]) { matches = false; break }
            }
            if (matches) { foundTexture = true; break }
            start++
        }
        assertTrue("texture bytes embedded in BIN chunk", foundTexture)
    }

    @Test
    fun `textured OBJ and MTL reference the atlas and flip V`() {
        val mesh = planeMesh()
        val uvs = floatArrayOf(
            0.25f, 0.25f, 0.5f, 0.25f, 0.5f, 0.5f,
            0.25f, 0.25f, 0.5f, 0.5f, 0.25f, 0.5f
        )
        val objOut = ByteArrayOutputStream()
        MeshIo.writeObjTextured(mesh, uvs, "model_mesh.mtl", objOut)
        val obj = objOut.toString(Charsets.US_ASCII.name())
        assertTrue(obj.contains("mtllib model_mesh.mtl"))
        assertTrue(obj.contains("usemtl splatter_photo"))
        assertEquals(6, obj.lines().count { it.startsWith("vt ") })
        // OBJ v is flipped: 1 - 0.25 = 0.75.
        assertTrue(obj.contains("vt 0.25000 0.75000"))
        val faces = obj.lines().filter { it.startsWith("f ") }
        assertEquals(2, faces.size)
        assertTrue(faces.all { Regex("""f \d+/\d+/\d+ \d+/\d+/\d+ \d+/\d+/\d+""").matches(it) })
        val mtlOut = ByteArrayOutputStream()
        MeshIo.writeMtl("space_texture.jpg", mtlOut)
        val mtl = mtlOut.toString(Charsets.US_ASCII.name())
        assertTrue(mtl.contains("newmtl splatter_photo"))
        assertTrue(mtl.contains("map_Kd space_texture.jpg"))
    }
}
