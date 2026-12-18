package com.example.splatter.processor.space

import com.example.splatter.processor.mesh.DepthFrame
import com.example.splatter.processor.mesh.DepthMeshFuser
import com.example.splatter.processor.mesh.DepthFilters
import com.example.splatter.processor.mesh.TriangleMesh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Geometry-quality regression tests for the Space voxel fusion pipeline.
 * These use deterministic synthetic depth captures and meshes; real-world
 * capture quality still has to be confirmed on a new physical scan.
 */
class SpaceGeometryQualityTest {

    // ---- helpers ----

    private fun framesFor(
        samples: List<SpaceDepthSample>,
        noiseMm: Int = 0,
        seed: Long = 4242L,
        clear: ((x: Float, y: Float, z: Float) -> Boolean)? = null
    ): List<DepthFrame> {
        val rng = Random(seed)
        return samples.map { s ->
            val depth = s.depthMm.copyOf()
            for (v in 0 until s.height) {
                for (u in 0 until s.width) {
                    val idx = v * s.width + u
                    val raw = depth[idx].toInt() and 0xFFFF
                    if (raw <= 0) continue
                    if (clear != null) {
                        val z = raw / 1000f
                        val x = (u - s.cx) * z / s.fx
                        val y = (v - s.cy) * z / s.fy
                        val m = s.posePipeline
                        val wx = m[0] * x + m[4] * y + m[8] * z + m[12]
                        val wy = m[1] * x + m[5] * y + m[9] * z + m[13]
                        val wz = m[2] * x + m[6] * y + m[10] * z + m[14]
                        if (clear(wx, wy, wz)) {
                            depth[idx] = 0
                            continue
                        }
                    }
                    if (noiseMm > 0) {
                        val delta = rng.nextInt(noiseMm * 2 + 1) - noiseMm
                        depth[idx] = (raw + delta).coerceIn(150, 8000).toShort()
                    }
                }
            }
            DepthFrame(depth, s.width, s.height, s.posePipeline, s.fx, s.fy, s.cx, s.cy)
        }
    }

    private fun fuseAll(
        frames: List<DepthFrame>,
        voxelSize: Float,
        maxTriangles: Int = 300_000
    ): SpaceVoxelFuser.BuildResult {
        val fuser = SpaceVoxelFuser(voxelSize, maxTriangles)
        for (f in frames) {
            fuser.fuseFrame(f, 0.25f, 8.5f, stride = 1, confidence = null)
        }
        return fuser.buildMesh()
    }

    private fun cleanVoxelMesh(mesh: TriangleMesh, voxelSize: Float, minComponentTriangles: Int = 24): Pair<TriangleMesh, SpaceMeshCleaner.CleanStats> {
        val result = SpaceMeshCleaner.cleanWithStats(
            mesh,
            SpaceMeshCleaner.CleanOptions(
                minComponentTriangles = minComponentTriangles,
                maxEdgeLengthMeters = voxelSize * 2.5f,
                minEdgeAltitudeMeters = 0f
            )
        )
        return result.mesh to result.stats
    }

    private fun boxRoomViews(): List<SpaceDepthSample> {
        val out = ArrayList<SpaceDepthSample>()
        var ts = 1000L
        var yaw = 0
        while (yaw < 360) {
            for (pitch in intArrayOf(-35, 0, 35)) {
                out.add(
                    SpaceTestFixtures.boxRoomSample(
                        0f, 1.2f, 0f, yaw.toFloat(), pitch.toFloat(), ts++,
                        floorYHint = null, ceilingYHint = null
                    )
                )
            }
            yaw += 45
        }
        return out
    }

    private fun meshStats(mesh: TriangleMesh): SpaceMeshStats.Summary = SpaceMeshStats.summarize(mesh)

    private fun largestComponentShare(mesh: TriangleMesh): Float {
        val n = mesh.vertexCount
        if (n == 0 || mesh.triangleCount == 0) return 0f
        val parent = IntArray(n) { it }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var c = x
            while (parent[c] != c) {
                val next = parent[c]; parent[c] = r; c = next
            }
            return r
        }
        val t = mesh.triangles
        for (f in 0 until mesh.triangleCount) {
            val a = t[f * 3]; val b = t[f * 3 + 1]; val c = t[f * 3 + 2]
            val ra = find(a); val rb = find(b)
            if (ra != rb) parent[ra] = rb
            val rc = find(c); val rb2 = find(b)
            if (rb2 != rc) parent[rc] = rb2
        }
        val counts = HashMap<Int, Int>()
        for (f in 0 until mesh.triangleCount) {
            val r = find(t[f * 3])
            counts[r] = (counts[r] ?: 0) + 1
        }
        val maxCount = counts.values.maxOrNull() ?: 0
        return maxCount.toFloat() / mesh.triangleCount
    }

    private fun countTriangles(mesh: TriangleMesh, predicate: (cx: Float, cy: Float, cz: Float) -> Boolean): Int {
        val p = mesh.positions
        val t = mesh.triangles
        var count = 0
        for (f in 0 until mesh.triangleCount) {
            val a = t[f * 3] * 3; val b = t[f * 3 + 1] * 3; val c = t[f * 3 + 2] * 3
            val cx = (p[a] + p[b] + p[c]) / 3f
            val cy = (p[a + 1] + p[b + 1] + p[c + 1]) / 3f
            val cz = (p[a + 2] + p[b + 2] + p[c + 2]) / 3f
            if (predicate(cx, cy, cz)) count++
        }
        return count
    }

    private fun mergeMeshes(vararg meshes: TriangleMesh): TriangleMesh {
        var vCount = 0
        var tCount = 0
        for (m in meshes) { vCount += m.vertexCount; tCount += m.triangleCount }
        val pos = FloatArray(vCount * 3)
        val col = FloatArray(vCount * 3)
        val tri = IntArray(tCount * 3)
        var vOff = 0; var tOff = 0
        for (m in meshes) {
            System.arraycopy(m.positions, 0, pos, vOff * 3, m.vertexCount * 3)
            val colors = if (m.colors.size >= m.vertexCount * 3) m.colors else FloatArray(m.vertexCount * 3) { 0.6f }
            System.arraycopy(colors, 0, col, vOff * 3, m.vertexCount * 3)
            for (i in m.triangles.indices) tri[tOff * 3 + i] = m.triangles[i] + vOff
            vOff += m.vertexCount
            tOff += m.triangleCount
        }
        val out = TriangleMesh(pos, col, tri)
        out.computeNormals()
        return out
    }

    private fun gridPlaneMesh(size: Float = 0.6f, cells: Int = 6, omit: Set<Pair<Int, Int>> = emptySet()): TriangleMesh {
        val positions = ArrayList<Float>()
        val triangles = ArrayList<Int>()
        val vertexIds = HashMap<Long, Int>()
        fun vertex(ix: Int, iz: Int): Int {
            val key = ix.toLong() * 1000L + iz.toLong()
            vertexIds[key]?.let { return it }
            val id = positions.size / 3
            positions.add(-size * 0.5f + ix * (size / cells))
            positions.add(0f)
            positions.add(-size * 0.5f + iz * (size / cells))
            vertexIds[key] = id
            return id
        }
        for (iz in 0 until cells) {
            for (ix in 0 until cells) {
                if ((ix to iz) in omit) continue
                val a = vertex(ix, iz); val b = vertex(ix, iz + 1)
                val c = vertex(ix + 1, iz + 1); val d = vertex(ix + 1, iz)
                triangles.add(a); triangles.add(b); triangles.add(c)
                triangles.add(a); triangles.add(c); triangles.add(d)
            }
        }
        val mesh = TriangleMesh(positions.toFloatArray(), FloatArray(positions.size) { 0.6f }, triangles.toIntArray())
        mesh.computeNormals()
        return mesh
    }

    /** Merges duplicate vertex positions so connectivity matches geometry. */
    private fun weldMesh(mesh: TriangleMesh, epsilon: Float = 1e-4f): TriangleMesh {
        val p = mesh.positions
        val map = HashMap<Long, Int>()
        val remap = IntArray(mesh.vertexCount)
        val outPos = ArrayList<Float>()
        for (i in 0 until mesh.vertexCount) {
            val x = p[i * 3]; val y = p[i * 3 + 1]; val z = p[i * 3 + 2]
            val qx = (x / epsilon).roundToInt().toLong()
            val qy = (y / epsilon).roundToInt().toLong()
            val qz = (z / epsilon).roundToInt().toLong()
            val key = (qx and 0x1FFFFFL) or ((qy and 0x1FFFFFL) shl 21) or ((qz and 0x1FFFFFL) shl 42)
            val id = map.getOrPut(key) {
                outPos.add(x); outPos.add(y); outPos.add(z)
                outPos.size / 3 - 1
            }
            remap[i] = id
        }
        val tri = IntArray(mesh.triangles.size) { remap[mesh.triangles[it]] }
        val out = TriangleMesh(outPos.toFloatArray(), FloatArray(outPos.size) { 0.6f }, tri)
        out.computeNormals()
        return out
    }

    private fun boxObjectMesh(cx: Float, cy: Float, cz: Float, half: Float, subdiv: Int = 2): TriangleMesh {
        // Subdivided axis-aligned cube with enough triangles to survive fragment cleanup.
        val positions = ArrayList<Float>()
        val triangles = ArrayList<Int>()
        fun vertex(x: Float, y: Float, z: Float): Int {
            val id = positions.size / 3
            positions.add(x); positions.add(y); positions.add(z)
            return id
        }
        fun face(origin: FloatArray, uAxis: FloatArray, vAxis: FloatArray) {
            val grid = Array(subdiv + 1) { i ->
                Array(subdiv + 1) { j ->
                    val t = i.toFloat() / subdiv * 2f - 1f
                    val s = j.toFloat() / subdiv * 2f - 1f
                    vertex(
                        cx + origin[0] + uAxis[0] * t + vAxis[0] * s,
                        cy + origin[1] + uAxis[1] * t + vAxis[1] * s,
                        cz + origin[2] + uAxis[2] * t + vAxis[2] * s
                    )
                }
            }
            for (i in 0 until subdiv) {
                for (j in 0 until subdiv) {
                    val a = grid[i][j]; val b = grid[i + 1][j]
                    val c = grid[i + 1][j + 1]; val d = grid[i][j + 1]
                    triangles.add(a); triangles.add(b); triangles.add(c)
                    triangles.add(a); triangles.add(c); triangles.add(d)
                }
            }
        }
        face(floatArrayOf(half, 0f, 0f), floatArrayOf(0f, half, 0f), floatArrayOf(0f, 0f, half))
        face(floatArrayOf(-half, 0f, 0f), floatArrayOf(0f, 0f, half), floatArrayOf(0f, half, 0f))
        face(floatArrayOf(0f, half, 0f), floatArrayOf(half, 0f, 0f), floatArrayOf(0f, 0f, half))
        face(floatArrayOf(0f, -half, 0f), floatArrayOf(0f, 0f, half), floatArrayOf(half, 0f, 0f))
        face(floatArrayOf(0f, 0f, half), floatArrayOf(half, 0f, 0f), floatArrayOf(0f, half, 0f))
        face(floatArrayOf(0f, 0f, -half), floatArrayOf(0f, half, 0f), floatArrayOf(half, 0f, 0f))
        val mesh = TriangleMesh(positions.toFloatArray(), FloatArray(positions.size) { 0.6f }, triangles.toIntArray())
        mesh.computeNormals()
        return mesh
    }

    // ---- reconstruction tests ----

    @Test
    fun `clean rectangular room yields a coherent watertight shell`() {
        val frames = framesFor(boxRoomViews())
        val build = fuseAll(frames, voxelSize = 0.10f)
        val rawStats = meshStats(build.mesh)
        println("GEO room raw=$rawStats stats=${build.stats}")
        assertTrue("no triangle cap", !build.stats.capReached)
        assertEquals("raw voxel mesh should be manifold", 0, rawStats.nonManifoldEdges)
        val shellArea = 2f * (4f * 3f) + 2f * (4f + 3f) * 2.4f
        assertTrue("raw area ${rawStats.surfaceAreaM2} near shell $shellArea",
            rawStats.surfaceAreaM2 in shellArea * 0.7f..shellArea * 1.35f)
        assertTrue("largest component covers most of shell, was ${largestComponentShare(build.mesh)}",
            largestComponentShare(build.mesh) > 0.8f)
        assertTrue("boundary edges stay a small share, boundary=${rawStats.boundaryEdges} tris=${rawStats.triangles}",
            rawStats.boundaryEdges < rawStats.triangles)

        val (cleaned, cleanStats) = cleanVoxelMesh(build.mesh, 0.10f)
        val final = SpaceMeshCleaner.fillSmallHoles(cleaned).mesh
        val finalStats = meshStats(final)
        println("GEO room final=$finalStats clean=$cleanStats")
        assertEquals(0, finalStats.nonManifoldEdges)
        assertTrue("final area ${finalStats.surfaceAreaM2} close to shell", finalStats.surfaceAreaM2 in shellArea * 0.65f..shellArea * 1.3f)
        assertTrue("final largest component share ${largestComponentShare(final)}", largestComponentShare(final) > 0.8f)
    }

    @Test
    fun `duplicate and overlapping frames do not create duplicate sheets`() {
        val frames = framesFor(boxRoomViews())
        val single = fuseAll(frames, voxelSize = 0.12f)
        val duplicate = fuseAll(frames + frames, voxelSize = 0.12f)
        val a = meshStats(single.mesh)
        val b = meshStats(duplicate.mesh)
        println("GEO duplicate single=$a duplicate=$b")
        assertEquals("duplicate frames must not add triangles", a.triangles, b.triangles)
        assertEquals("duplicate frames must not double surface area", a.surfaceAreaM2, b.surfaceAreaM2, 0.02f)
    }

    @Test
    fun `missing depth patch stays open and is not bridged or filled`() {
        val views = boxRoomViews()
        val fullFrames = framesFor(views)
        val full = cleanVoxelMesh(fuseAll(fullFrames, 0.10f).mesh, 0.10f).first
        val fullArea = meshStats(full).surfaceAreaM2
        val patchClear: (Float, Float, Float) -> Boolean = { x, y, z ->
            abs(z + 1.5f) < 0.08f && x in -0.6f..0.6f && y in 0.6f..1.8f
        }
        val patchedFrames = framesFor(views, clear = patchClear)
        val build = fuseAll(patchedFrames, 0.10f)
        val (cleaned, _) = cleanVoxelMesh(build.mesh, 0.10f)
        val holeResult = SpaceMeshCleaner.fillSmallHoles(cleaned)
        val final = holeResult.mesh
        val area = meshStats(final).surfaceAreaM2
        val insidePatch = countTriangles(final) { x, y, z -> abs(z + 1.5f) < 0.12f && x in -0.45f..0.45f && y in 0.75f..1.65f }
        println("GEO patch fullArea=$fullArea patchedArea=$area inside=$insidePatch holes=${holeResult.holesDetected}/${holeResult.holesFilled}")
        assertEquals("no invented surface inside the missing patch", 0, insidePatch)
        assertTrue("missing patch must remove area: full=$fullArea patched=$area", area < fullArea - 0.4f)
    }

    @Test
    fun `noisy depth still produces one coherent bounded surface`() {
        val clean = cleanVoxelMesh(fuseAll(framesFor(boxRoomViews()), 0.10f).mesh, 0.10f).first
        val cleanArea = meshStats(clean).surfaceAreaM2
        val noisyFrames = framesFor(boxRoomViews(), noiseMm = 25)
        val build = fuseAll(noisyFrames, 0.10f)
        val (cleaned, cleanStats) = cleanVoxelMesh(build.mesh, 0.10f)
        val final = SpaceMeshCleaner.fillSmallHoles(cleaned).mesh
        val raw = meshStats(build.mesh)
        val stats = meshStats(final)
        println("GEO noisy raw=$raw cleaned=${meshStats(cleaned)} final=$stats clean=$cleanStats share=${largestComponentShare(final)}")
        assertEquals(0, raw.nonManifoldEdges)
        assertEquals(0, stats.nonManifoldEdges)
        assertTrue("noisy area ${stats.surfaceAreaM2} vs clean $cleanArea",
            stats.surfaceAreaM2 in cleanArea * 0.75f..cleanArea * 1.35f)
        assertTrue("largest component ${largestComponentShare(final)}", largestComponentShare(final) > 0.8f)
        assertTrue("noise must not explode boundary edges", stats.boundaryEdges < stats.triangles * 0.6f)
    }

    @Test
    fun `large missing surface is never invented`() {
        val fullFrames = framesFor(boxRoomViews())
        val full = cleanVoxelMesh(fuseAll(fullFrames, 0.10f).mesh, 0.10f).first
        val fullArea = meshStats(full).surfaceAreaM2
        // Remove the whole front wall z = -1.5 (4 m x 2.4 m = 9.6 m2).
        val frames = framesFor(boxRoomViews()) { x, y, z -> abs(z + 1.5f) < 0.08f && abs(x) < 2.05f && y in -0.05f..2.45f }
        val build = fuseAll(frames, 0.10f)
        val (cleaned, _) = cleanVoxelMesh(build.mesh, 0.10f)
        val holeResult = SpaceMeshCleaner.fillSmallHoles(cleaned)
        val final = holeResult.mesh
        val area = meshStats(final).surfaceAreaM2
        val wallInterior = countTriangles(final) { x, y, z -> abs(z + 1.5f) < 0.12f && abs(x) < 1.75f && y in 0.25f..2.15f }
        println("GEO largehole fullArea=$fullArea area=$area wallInterior=$wallInterior holes=${holeResult.holesDetected}/${holeResult.holesFilled}")
        assertEquals("no invented wall surface", 0, wallInterior)
        assertTrue("large missing wall must leave a large hole: $fullArea -> $area", area < fullArea - 2.5f)
        assertTrue("large hole must not be repaired: ${holeResult.holesFilled}/${holeResult.holesDetected}",
            holeResult.holesFilled <= 2)
    }

    @Test
    fun `furniture near walls is preserved and does not split the room`() {
        val samples = ArrayList<SpaceDepthSample>()
        var ts = 2000L
        val positions = arrayOf(floatArrayOf(0f, 1.2f, 1.15f), floatArrayOf(1.15f, 1.2f, -1.0f))
        for (pos in positions) {
            var yaw = 0
            while (yaw < 360) {
                for (pitch in intArrayOf(-30, 0, 30)) {
                    samples.add(
                        SpaceTestFixtures.furnishedRoomSample(
                            pos[0], pos[1], pos[2], yaw.toFloat(), pitch.toFloat(), ts++,
                            floorYHint = null, ceilingYHint = null
                        )
                    )
                }
                yaw += 60
            }
        }
        val build = fuseAll(framesFor(samples), 0.10f, maxTriangles = 400_000)
        val (cleaned, _) = cleanVoxelMesh(build.mesh, 0.10f)
        val final = SpaceMeshCleaner.fillSmallHoles(cleaned).mesh
        final.laplacianSmooth(1, 0.35f)
        final.computeNormals()
        val stats = meshStats(final)
        val wardrobeTris = countTriangles(final) { x, y, z ->
            y in 2.0f..2.35f && x in -1.7f..0.7f && z in -0.4f..0.4f
        }
        println("GEO furniture final=$stats wardrobeTris=$wardrobeTris share=${largestComponentShare(final)}")
        assertTrue("wardrobe top must remain: tris=$wardrobeTris", wardrobeTris > 20)
        val layout = SpaceLayoutBuilder.build(final, SpaceConfigs.forType(com.example.splatter.model.SpaceScanType.ROOM))
        println("GEO furniture layout rooms=${layout?.rooms?.size} area=${layout?.totalAreaM2} height=${layout?.ceilingHeightM}")
        assertNotNull("layout should be measurable", layout)
        assertEquals("furniture must not split the room", 1, layout!!.rooms.size)
        assertTrue("room area ${layout.totalAreaM2} near 12.96", layout.totalAreaM2 in 9f..15f)
        assertTrue("ceiling height ${layout.ceilingHeightM} near 2.4", layout.ceilingHeightM in 2.0f..2.8f)
    }

    @Test
    fun `doorway remains open and connects two rooms`() {
        val samples = ArrayList<SpaceDepthSample>()
        var ts = 3000L
        val positions = arrayOf(floatArrayOf(-2f, 1.2f, 0f), floatArrayOf(2f, 1.2f, 0f))
        for (pos in positions) {
            var yaw = 0
            while (yaw < 360) {
                for (pitch in intArrayOf(-30, 0, 30)) {
                    samples.add(
                        SpaceTestFixtures.twoRoomSample(
                            pos[0], pos[1], pos[2], yaw.toFloat(), pitch.toFloat(), ts++,
                            floorYHint = null, ceilingYHint = null
                        )
                    )
                }
                yaw += 45
            }
        }
        val build = fuseAll(framesFor(samples), 0.14f, maxTriangles = 500_000)
        val rawStats = meshStats(build.mesh)
        println("GEO doorway raw=$rawStats")
        assertEquals(0, rawStats.nonManifoldEdges)
        val (cleaned, _) = cleanVoxelMesh(build.mesh, 0.14f)
        val holeResult = SpaceMeshCleaner.fillSmallHoles(cleaned)
        val final = holeResult.mesh
        val stats = meshStats(final)
        val doorwayTris = countTriangles(final) { x, y, z ->
            abs(x) < 0.10f && abs(z) < 0.32f && y in 0.35f..1.75f
        }
        val leftFloor = countTriangles(final) { x, y, z -> x < -1.2f && y < 0.25f }
        val rightFloor = countTriangles(final) { x, y, z -> x > 1.2f && y < 0.25f }
        val wallPieces = countTriangles(final) { x, y, z -> abs(x) < 0.15f && abs(z) > 0.85f && y in 0.4f..2.0f }
        println("GEO doorway final=$stats doorwayTris=$doorwayTris leftFloor=$leftFloor rightFloor=$rightFloor wallPieces=$wallPieces holes=${holeResult.holesDetected}/${holeResult.holesFilled}")
        assertEquals("doorway opening must stay open", 0, doorwayTris)
        assertTrue("left room floor present: $leftFloor", leftFloor > 100)
        assertTrue("right room floor present: $rightFloor", rightFloor > 100)
        assertTrue("shared wall pieces present: $wallPieces", wallPieces > 50)
        assertEquals(0, stats.nonManifoldEdges)
    }

    @Test
    fun `tracking jump is rejected by the overlap gate and adds no ghost geometry`() {
        val baseFrames = framesFor(boxRoomViews().take(1))
        val base = baseFrames[0]
        val jumpedPose = base.pose.copyOf().also { it[14] += 1.0f }
        val jumped = DepthFrame(base.depthMm.copyOf(), base.depthWidth, base.depthHeight, jumpedPose, base.fx, base.fy, base.cx, base.cy)
        val overlap = SpaceDepthOverlap.evaluate(base, jumped, 0.25f, 8.5f)
        println("GEO tracking overlap=$overlap")
        assertNotNull(overlap)
        val isJump = overlap!!.medianAbsErrorM > 0.15f && overlap.inlierFraction < 0.25f
        assertTrue("overlap gate must reject the jump: $overlap", isJump)
        // Gated pipeline: the jumped frame is skipped, so the room bounds stay clean.
        val frames = framesFor(boxRoomViews())
        val withJump = fuseAll(frames + jumped, 0.10f)
        val gated = fuseAll(frames, 0.10f)
        val gatedStats = meshStats(gated.mesh)
        val ungatedStats = meshStats(withJump.mesh)
        println("GEO tracking gated=$gatedStats ungated=$ungatedStats")
        assertTrue("jumped frame must not add ghost surface area: gated=${gatedStats.surfaceAreaM2} ungated=${ungatedStats.surfaceAreaM2}",
            ungatedStats.surfaceAreaM2 > gatedStats.surfaceAreaM2 + 1.5f)
        val shellArea = 2f * (4f * 3f) + 2f * (4f + 3f) * 2.4f
        assertTrue("gated room stays near shell area: ${gatedStats.surfaceAreaM2} vs $shellArea",
            gatedStats.surfaceAreaM2 in shellArea * 0.7f..shellArea * 1.3f)
    }

    // ---- cleanup and hole-fill tests ----

    @Test
    fun `isolated floating fragments are removed while genuine disconnected objects are kept`() {
        val room = SpaceTestFixtures.boxRoomMesh()
        val objectMesh = boxObjectMesh(1.0f, 1.0f, 0.5f, 0.15f, subdiv = 2) // 48 tris
        val tinyFragment = gridPlaneMesh(size = 0.06f, cells = 1) // 2 tris, far away
        val combined = weldMesh(mergeMeshes(room, objectMesh, tinyFragment))
        val result = SpaceMeshCleaner.cleanWithStats(
            combined,
            SpaceMeshCleaner.CleanOptions(minComponentTriangles = 24, maxEdgeLengthMeters = 10f)
        )
        println("GEO fragments clean=${result.stats} outTris=${result.mesh.triangleCount}")
        assertEquals(1, result.stats.fragmentsRemoved)
        assertEquals(2, result.stats.fragmentTrianglesRemoved)
        assertEquals(room.triangleCount + objectMesh.triangleCount, result.mesh.triangleCount)
        val keptObject = countTriangles(result.mesh) { x, y, z -> abs(x - 1f) < 0.25f && abs(y - 1f) < 0.25f && abs(z - 0.5f) < 0.25f }
        assertEquals("genuine object keeps all its triangles", objectMesh.triangleCount, keptObject)
    }

    @Test
    fun `thin spikes degenerate faces and non-manifold faces are removed`() {
        val base = gridPlaneMesh(size = 0.6f, cells = 6)
        val baseArea = meshStats(base).surfaceAreaM2
        val spikeMesh = mergeMeshes(base, gridPlaneMesh(size = 0.01f, cells = 1).also { m ->
            // Stretch the tiny quad into a needle sticking 0.5 m up.
            val p = m.positions
            for (i in 0 until m.vertexCount) {
                p[i * 3 + 1] = if (i % 2 == 0) 0.5f else 0.0f
                p[i * 3] = p[i * 3] * 0.05f
            }
            m.computeNormals()
        })
        val clean = SpaceMeshCleaner.cleanWithStats(
            spikeMesh,
            SpaceMeshCleaner.CleanOptions(
                minComponentTriangles = 1,
                maxEdgeLengthMeters = 0.25f,
                minEdgeAltitudeMeters = 0.004f
            )
        )
        println("GEO spike clean=${clean.stats} baseArea=$baseArea outArea=${meshStats(clean.mesh).surfaceAreaM2}")
        assertTrue("spike triangles removed", clean.stats.spikeRemoved >= 1)
        assertEquals(base.triangleCount, clean.mesh.triangleCount)
        assertEquals(baseArea, meshStats(clean.mesh).surfaceAreaM2, 0.02f)

        // Three faces sharing one edge is non-manifold.
        val nmPositions = floatArrayOf(
            0f, 0f, 0f, 1f, 0f, 0f, 0.5f, 0f, 1f, 0.5f, 0f, -1f, 0.5f, 1f, 0f
        )
        val nonManifold = TriangleMesh(
            nmPositions, FloatArray(15) { 0.6f },
            intArrayOf(0, 1, 2, 0, 1, 3, 0, 1, 4)
        )
        val fixed = SpaceMeshCleaner.cleanWithStats(nonManifold, SpaceMeshCleaner.CleanOptions(minComponentTriangles = 1))
        println("GEO nonmanifold clean=${fixed.stats} stats=${meshStats(fixed.mesh)}")
        assertTrue("non-manifold face removed", fixed.stats.nonManifoldRemoved >= 1)
        assertEquals(0, meshStats(fixed.mesh).nonManifoldEdges)

        // Degenerate face.
        val degPos = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f)
        val deg = mergeMeshes(base, TriangleMesh(degPos, FloatArray(9) { 0.6f }, intArrayOf(0, 1, 2)))
        val degFixed = SpaceMeshCleaner.cleanWithStats(deg, SpaceMeshCleaner.CleanOptions(minComponentTriangles = 1))
        assertTrue("degenerate triangle removed", degFixed.stats.degenerateRemoved >= 1)
    }

    @Test
    fun `small planar holes are filled but large holes are left open`() {
        val smallHole = gridPlaneMesh(size = 0.6f, cells = 6, omit = setOf(2 to 2))
        val smallResult = SpaceMeshCleaner.fillSmallHoles(smallHole)
        println("GEO small hole ${smallResult.holesDetected}/${smallResult.holesFilled} added=${smallResult.trianglesAdded}")
        assertEquals(1, smallResult.holesFilled)
        assertEquals(4, smallResult.trianglesAdded)

        val bigOmit = HashSet<Pair<Int, Int>>()
        for (ix in 2..4) for (iz in 2..4) bigOmit.add(ix to iz)
        val bigHole = gridPlaneMesh(size = 1.2f, cells = 8, omit = bigOmit)
        val bigResult = SpaceMeshCleaner.fillSmallHoles(bigHole)
        println("GEO large hole ${bigResult.holesDetected}/${bigResult.holesFilled} added=${bigResult.trianglesAdded}")
        assertTrue("large hole detected", bigResult.holesDetected >= 1)
        assertEquals("large hole not filled", 0, bigResult.holesFilled)

        // Genuine doorway opening in a room mesh must not be closed.
        val twoRooms = weldMesh(SpaceTestFixtures.twoRoomMesh())
        val doorHoles = SpaceMeshCleaner.fillSmallHoles(twoRooms)
        val doorInterior = countTriangles(doorHoles.mesh) { x, y, z ->
            abs(x) < 0.25f && abs(z) < 0.30f && y in 0.3f..1.8f
        }
        println("GEO doorway holes ${doorHoles.holesDetected}/${doorHoles.holesFilled} doorInterior=$doorInterior")
        assertEquals("no doorway fill triangle", 0, doorInterior)
    }

    @Test
    fun `detached geometry outside the measured room is pruned while the room stays intact`() {
        val mesh = SpaceTestFixtures.roomWithSmallDetachedFragmentMesh()
        val layout = SpaceLayoutBuilder.build(mesh, SpaceConfigs.forType(com.example.splatter.model.SpaceScanType.ROOM))
        assertNotNull(layout)
        val prune = SpaceMeshCleaner.pruneOutsideRoom(mesh, layout!!)
        println("GEO prune comps=${prune.componentsRemoved} tris=${prune.trianglesRemoved} out=${prune.mesh.triangleCount}/${mesh.triangleCount}")
        assertTrue("detached fragment removed", prune.trianglesRemoved > 0)
        assertTrue("main room kept", prune.mesh.triangleCount > mesh.triangleCount * 0.9f)
    }

    @Test
    fun `diagnostics report includes fusion cleanup geometry and bounding box fields`() {
        val mesh = SpaceTestFixtures.boxRoomMesh()
        val stats = SpaceMeshStats.summarize(mesh)
        val report = SpaceDiagnosticsReport()
        report.failureReason = "ok"
        report.depthPointsInput = 1000
        report.depthPointsAccepted = 800
        report.depthPointsRejectedRange = 100
        report.surfaceCells = 900
        report.trianglesGenerated = 2100
        report.trianglesRejectedDegenerate = 4
        report.rawMeshStats = stats
        report.cleanupStats = SpaceMeshCleaner.CleanStats(600, 500, 2, 0, 1, 3, 12, 1)
        report.holesDetected = 4
        report.holesFilled = 2
        report.holeFillTriangles = 8
        report.meshStats = stats
        val text = report.build()
        for (key in listOf(
            "depth_points_input=1000", "depth_points_accepted=800", "depth_points_rejected_range=100",
            "surface_cells=900", "triangles_generated=2100", "triangles_rejected_degenerate=4",
            "boundary_edges=", "connected_components=",
            "degenerate_triangles_removed=2", "non_manifold_triangles_removed=1",
            "spike_triangles_removed=1", "removed_fragments=3", "removed_fragment_triangles=12",
            "holes_detected=4", "holes_filled=2", "surface_area_m2=", "bbox_min=", "bbox_max="
        )) {
            assertTrue("missing diagnostics field $key\n$text", text.contains(key))
        }
    }

    @Test
    fun `fusion stats account for accepted and rejected depth points with confidence and stride`() {
        val sample = SpaceTestFixtures.boxRoomSample(0f, 1.2f, 0f, 0f, 0f, 5000L, floorYHint = null, ceilingYHint = null)
        val depth = sample.depthMm.copyOf()
        val confidence = FloatArray(depth.size) { 1f }
        var zeroWeight = 0
        for (i in depth.indices step 17) {
            depth[i] = 0 // out of range after masking
        }
        for (i in depth.indices step 13) {
            if (depth[i].toInt() != 0) {
                confidence[i] = 0f
                zeroWeight++
            }
        }
        val frame = DepthFrame(depth, sample.width, sample.height, sample.posePipeline, sample.fx, sample.fy, sample.cx, sample.cy)
        val fuser = SpaceVoxelFuser(0.10f, 200_000)
        val stats = fuser.fuseFrame(frame, 0.25f, 8.5f, stride = 2, confidence = confidence)
        println("GEO accounting $stats")
        assertEquals(stats.pointsInput, stats.pointsAccepted + stats.pointsRejectedRange + stats.pointsRejectedZeroWeight)
        assertTrue("stride 2 samples all pixels", stats.pointsInput == ((sample.width + 1) / 2) * ((sample.height + 1) / 2))
        assertTrue("accepted points counted", stats.pointsAccepted > 100)
        assertTrue("zero-weight rejected", stats.pointsRejectedZeroWeight > 0)
        assertTrue("range rejected", stats.pointsRejectedRange > 0)
        val build = fuser.buildMesh()
        println("GEO accounting build=${build.stats}")
        assertEquals(0, meshStats(build.mesh).nonManifoldEdges)
        assertTrue(build.stats.trianglesGenerated > 100)
    }

    @Test
    fun `thin closed surfaces without open boundary edges are preserved by spike cleanup`() {
        // A very flat closed tetrahedron has no boundary edges. The altitude
        // spike rule must not delete its faces (only open-boundary needles).
        val verts = floatArrayOf(
            0f, 0f, 0f,
            1f, 0f, 0f,
            0.5f, 0.02f, 0.5f,
            0.5f, 0.02f, -0.5f
        )
        val closed = TriangleMesh(
            verts, FloatArray(12) { 0.6f },
            intArrayOf(0, 1, 2, 0, 3, 1, 0, 2, 3, 1, 3, 2)
        )
        val result = SpaceMeshCleaner.cleanWithStats(
            closed,
            SpaceMeshCleaner.CleanOptions(minComponentTriangles = 1, minEdgeAltitudeMeters = 0.05f, maxEdgeLengthMeters = 10f)
        )
        println("GEO flat closed clean=${result.stats}")
        assertEquals("closed thin faces must be preserved", 4, result.mesh.triangleCount)
        assertEquals(0, result.stats.spikeRemoved)
    }

    @Test
    fun `voxel stride helper and legacy depth fuser edge wrap`() {
        assertEquals(1, DepthFilters.suggestStrideForVoxel(2f, 100f, 0.05f))
        assertTrue(DepthFilters.suggestStrideForVoxel(0.5f, 400f, 0.05f) in 1..4)
        assertTrue(DepthFilters.suggestStrideForVoxel(0.5f, 400f, 0.05f) > 1)
        assertEquals(1, DepthFilters.suggestStrideForVoxel(0f, 400f, 0.05f))

        val w = 16; val h = 12
        val depth = ShortArray(w * h) { 2000 }
        val pose = FloatArray(16).also { it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f }
        val frame = DepthFrame(depth, w, h, pose, 20f, 20f, 8f, 6f)
        val fuser = DepthMeshFuser(voxelSize = 0.05f, maxTriangles = 100_000, minComponentTriangles = 1)
        fuser.fuseFrame(frame, 0.2f, 8f, stride = 2)
        val mesh = fuser.buildMesh()
        val stats = meshStats(mesh)
        println("GEO legacy fuser $stats")
        assertTrue("edge-wrap fix produces triangles: ${stats.triangles}", stats.triangles > 50)
        assertTrue("bbox x stays on the plane: ${stats.bboxMinX}..${stats.bboxMaxX}",
            stats.bboxMinX > -0.95f && stats.bboxMaxX < 0.85f)
        assertTrue("bbox y stays on the plane: ${stats.bboxMinY}..${stats.bboxMaxY}",
            stats.bboxMinY > -0.75f && stats.bboxMaxY < 0.65f)
        assertTrue("plane depth stays near 2m: ${stats.bboxMinZ}..${stats.bboxMaxZ}",
            abs(stats.bboxMinZ - 2f) < 0.15f && abs(stats.bboxMaxZ - 2f) < 0.15f)
    }
}
