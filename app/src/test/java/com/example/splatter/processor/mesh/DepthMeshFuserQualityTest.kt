package com.example.splatter.processor.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DepthMeshFuserQualityTest {

    private fun identityPose(): FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f
    )

    @Test
    fun `a quad with three valid corners still emits one triangle`() {
        val fuser = DepthMeshFuser(voxelSize = 0.05f, maxTriangles = 10_000)
        // 2x2 depth grid = one quad; corner 00 is invalid, corners 10/01/11 are valid.
        val depth = shortArrayOf(0, 1500, 1500, 1500)
        val frame = DepthFrame(depth, 2, 2, identityPose(), 20f, 20f, 0f, 0f)
        val stats = fuser.fuseFrame(frame, minDepthM = 0.3f, maxDepthM = 5f, stride = 1)
        assertEquals(1, stats.partialQuadsEmitted)
        assertEquals(0, stats.fullQuadsEmitted)
        assertEquals(1, stats.trianglesAdded)
        assertEquals(1, fuser.triangleCount)
        assertEquals(3, fuser.vertexCount)
    }

    @Test
    fun `two missing corners do not bridge the hole`() {
        val fuser = DepthMeshFuser(voxelSize = 0.05f, maxTriangles = 10_000)
        val depth = shortArrayOf(0, 0, 1500, 1500)
        val frame = DepthFrame(depth, 2, 2, identityPose(), 20f, 20f, 0f, 0f)
        val stats = fuser.fuseFrame(frame, minDepthM = 0.3f, maxDepthM = 5f, stride = 1)
        assertEquals(0, stats.partialQuadsEmitted)
        assertEquals(0, stats.trianglesAdded)
        assertEquals(0, fuser.triangleCount)
        assertEquals(1, stats.quadsEvaluated)
    }

    @Test
    fun `shared vertices average their position across frames in one voxel`() {
        val fuser = DepthMeshFuser(voxelSize = 0.05f, maxTriangles = 10_000, minComponentTriangles = 1)
        // Frame 1 has corners 00/10/01 valid. Frame 2 has 10/01/11 valid, two
        // millimetres farther away. Corners 10 and 01 stay in the same voxel
        // and their positions become the mean of both observations.
        val frame1 = DepthFrame(
            shortArrayOf(1500, 1500, 1500, 0),
            2, 2, identityPose(), 20f, 20f, 0f, 0f
        )
        val frame2 = DepthFrame(
            shortArrayOf(0, 1502, 1502, 1502),
            2, 2, identityPose(), 20f, 20f, 0f, 0f
        )
        val stats1 = fuser.fuseFrame(frame1, 0.3f, 5f, 1)
        assertEquals(1, stats1.trianglesAdded)
        val stats2 = fuser.fuseFrame(frame2, 0.3f, 5f, 1)
        assertEquals(1, stats2.trianglesAdded)
        assertEquals(1, stats2.partialQuadsEmitted)

        val mesh = fuser.buildMesh()
        assertEquals(2, mesh.triangleCount)
        assertEquals(4, mesh.vertexCount)
        val pos = mesh.positions
        var sharedCorner10 = false
        var sharedCorner01 = false
        var untouchedCorner00 = false
        for (i in 0 until mesh.vertexCount) {
            val x = pos[i * 3]; val y = pos[i * 3 + 1]; val z = pos[i * 3 + 2]
            if (abs(x - 0.07505f) < 1e-4f && abs(y) < 1e-4f) {
                // corner 10: (0.075 / 0.0751) averaged with 1.501 m depth
                assertEquals(1.501f, z, 1e-4f)
                sharedCorner10 = true
            }
            if (abs(x) < 1e-4f && abs(y - 0.07505f) < 1e-4f) {
                assertEquals(1.501f, z, 1e-4f)
                sharedCorner01 = true
            }
            if (abs(x) < 1e-4f && abs(y) < 1e-4f) {
                // corner 00 was only seen by frame 1
                assertEquals(1.5f, z, 1e-4f)
                untouchedCorner00 = true
            }
        }
        assertTrue("average vertex for corner 10", sharedCorner10)
        assertTrue("average vertex for corner 01", sharedCorner01)
        assertTrue("single-sample corner 00 unchanged", untouchedCorner00)
    }
}
