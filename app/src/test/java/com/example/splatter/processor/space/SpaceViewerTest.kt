package com.example.splatter.processor.space

import com.example.splatter.processor.mesh.TriangleMesh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.tan

class SpaceViewerTest {

    private fun tempDir(): File = Files.createTempDirectory("splatter_space_viewer").toFile()

    private fun perspective(fovYDeg: Float, aspect: Float, near: Float, far: Float): FloatArray {
        val f = 1f / tan(Math.toRadians(fovYDeg / 2.0).toFloat())
        val m = FloatArray(16)
        m[0] = f / aspect
        m[5] = f
        m[10] = (far + near) / (near - far)
        m[11] = -1f
        m[14] = 2f * far * near / (near - far)
        return m
    }

    /** Translation view matrix for a camera at (x, y, z) looking down -Z. */
    private fun translateView(x: Float, y: Float, z: Float): FloatArray =
        floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            -x, -y, -z, 1f
        )

    private fun floorAndCeilingMesh(): TriangleMesh {
        val pos = floatArrayOf(
            -1f, 0f, -1f, -1f, 0f, 1f, 1f, 0f, 1f, 1f, 0f, -1f,
            -1f, 2f, -1f, -1f, 2f, 1f, 1f, 2f, 1f, 1f, 2f, -1f
        )
        val col = FloatArray(24) { 0.7f }
        val tri = intArrayOf(0, 1, 2, 0, 2, 3, 4, 5, 6, 4, 6, 7)
        return TriangleMesh(pos, col, tri)
    }

    // ---- UV store ----

    @Test
    fun uvStoreRoundTripAndRejectsBadInput() {
        val dir = tempDir()
        try {
            assertNull(SpaceUvStore.load(dir, 2))
            val uvs = floatArrayOf(
                0.1f, 0.2f, 0.3f, 0.4f, 0.5f, 0.6f,
                0.7f, 0.8f, 0.9f, 0.1f, 0.2f, 0.3f
            )
            assertTrue(SpaceUvStore.save(dir, uvs))
            val loaded = SpaceUvStore.load(dir, 2)
            assertNotNull(loaded)
            assertEquals(uvs.size, loaded!!.size)
            for (i in uvs.indices) assertEquals(uvs[i], loaded[i], 1e-6f)

            // Wrong triangle count (for example after a mesh change) is rejected.
            assertNull(SpaceUvStore.load(dir, 3))
            // A bad element count is rejected on save.
            assertFalse(SpaceUvStore.save(dir, floatArrayOf(1f, 2f, 3f)))

            // Corrupted magic is rejected.
            val f = File(dir, SpaceUvStore.FILENAME)
            val bytes = f.readBytes()
            bytes[0] = 0
            f.writeBytes(bytes)
            assertNull(SpaceUvStore.load(dir, 2))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- ray picking ----

    @Test
    fun rayPickerHitsNearestSurfaceFromBothSidesAndRespectsCutaway() {
        val mesh = floorAndCeilingMesh()
        val roomy = SpaceTestFixtures.boxRoomMesh()

        // From above: ceiling (y = 2) is nearer than floor (y = 0).
        val hitCeiling = SpaceRayPicker.pick(
            roomy, floatArrayOf(0.3f, 5f, 0.2f), floatArrayOf(0f, -1f, 0f)
        )
        assertNotNull(hitCeiling)
        assertEquals(2.4f, hitCeiling!![1], 0.02f)

        // With the cutaway height, the ceiling is ignored and the floor is hit.
        val hitFloor = SpaceRayPicker.pick(
            roomy, floatArrayOf(0.3f, 5f, 0.2f), floatArrayOf(0f, -1f, 0f), ignoreAboveY = 1.2f
        )
        assertNotNull(hitFloor)
        assertEquals(0f, hitFloor!![1], 0.02f)
        assertEquals(0.3f, hitFloor[0], 0.02f)
        assertEquals(0.2f, hitFloor[2], 0.02f)

        // Double-sided: a ray pointing up from below hits the ceiling.
        val fromBelow = SpaceRayPicker.pick(
            mesh, floatArrayOf(0f, -1f, 0f), floatArrayOf(0f, 1f, 0f)
        )
        assertNotNull(fromBelow)
        assertEquals(0f, fromBelow!![1], 1e-3f)

        // A miss returns null, and so does a zero direction.
        assertNull(
            SpaceRayPicker.pick(mesh, floatArrayOf(5f, 5f, 5f), floatArrayOf(0f, 1f, 0f))
        )
        assertNull(
            SpaceRayPicker.pick(mesh, floatArrayOf(0f, 1f, 0f), floatArrayOf(0f, 0f, 0f))
        )
    }

    @Test
    fun rayFromNdcUnprojectsThroughCameraMatrices() {
        val cam = floatArrayOf(0f, 1f, 5f)
        val view = translateView(cam[0], cam[1], cam[2])
        val proj = perspective(45f, 1f, 0.1f, 100f)

        val center = SpaceRayPicker.rayFromNdc(0f, 0f, view, proj, cam)
        assertNotNull(center)
        assertEquals(cam[0], center!![0], 1e-4f)
        assertEquals(cam[1], center[1], 1e-4f)
        assertEquals(cam[2], center[2], 1e-4f)
        assertEquals(0f, center[3], 1e-3f)
        assertEquals(0f, center[4], 1e-3f)
        assertEquals(-1f, center[5], 1e-3f)

        // Right side of the screen looks toward +X; top looks toward +Y.
        val right = SpaceRayPicker.rayFromNdc(0.5f, 0f, view, proj, cam)!!
        assertTrue(right[3] > 0.1f)
        assertTrue(abs(right[5] + 1f) < 0.5f)
        val top = SpaceRayPicker.rayFromNdc(0f, 0.5f, view, proj, cam)!!
        assertTrue(top[4] > 0.1f)
        assertTrue(abs(top[0]) < 1e-3f)

        // A flat wall 2 m in front of the camera is picked at the centre.
        val wallZ = 3f
        val pos = floatArrayOf(
            -2f, -1f, wallZ, 2f, -1f, wallZ, 2f, 3f, wallZ, -2f, 3f, wallZ
        )
        val wall = TriangleMesh(pos, FloatArray(12) { 0.5f }, intArrayOf(0, 1, 2, 0, 2, 3))
        val hit = SpaceRayPicker.pick(wall, center.copyOfRange(0, 3), center.copyOfRange(3, 6))
        assertNotNull(hit)
        assertEquals(cam[0], hit!![0], 1e-2f)
        assertEquals(cam[1], hit[1], 1e-2f)
        assertEquals(wallZ, hit[2], 1e-2f)

        // A corner tap on the wall moves the hit point right and up.
        val corner = SpaceRayPicker.rayFromNdc(0.5f, 0.5f, view, proj, cam)!!
        val cornerHit = SpaceRayPicker.pick(wall, corner.copyOfRange(0, 3), corner.copyOfRange(3, 6))
        assertNotNull(cornerHit)
        assertTrue(cornerHit!![0] > cam[0] + 0.25f)
        assertTrue(cornerHit[1] > cam[1] + 0.25f)
        assertEquals(0.414f, cornerHit[0] - cam[0], 0.02f)
        assertEquals(0.414f, cornerHit[1] - cam[1], 0.02f)
    }

    @Test
    fun matrixInverseRoundTripsAndDetectsSingular() {
        val view = translateView(1.5f, -2f, 4f)
        val proj = perspective(60f, 0.75f, 0.05f, 200f)
        val vp = SpaceRayPicker.multiply4(proj, view)
        val inv = FloatArray(16)
        assertTrue(SpaceRayPicker.invert4(vp, inv))
        val identity = SpaceRayPicker.multiply4(vp, inv)
        for (c in 0 until 4) {
            for (r in 0 until 4) {
                val expected = if (c == r) 1f else 0f
                assertEquals("m[$c,$r]", expected, identity[c * 4 + r], 1e-3f)
            }
        }
        val singular = FloatArray(16)
        assertFalse(SpaceRayPicker.invert4(singular, FloatArray(16)))
        val zeroView = SpaceRayPicker.rayFromNdc(
            0f, 0f, floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
            proj, floatArrayOf(0f, 0f, 0f)
        )
        assertNull(zeroView)
    }

    // ---- measurement store ----

    @Test
    fun measurementsStoreRoundTripAndSkipsBadRows() {
        val dir = tempDir()
        try {
            assertTrue(SpaceMeasurementsStore.load(dir).isEmpty())
            val lines = listOf(
                SpaceMeasurementLine(floatArrayOf(0f, 0f, 0f), floatArrayOf(3f, 0f, 4f)),
                SpaceMeasurementLine(floatArrayOf(1f, 2f, 3f), floatArrayOf(-0.5f, 2.5f, 3.25f))
            )
            SpaceMeasurementsStore.save(dir, lines)
            val loaded = SpaceMeasurementsStore.load(dir)
            assertEquals(2, loaded.size)
            assertEquals(5f, loaded[0].distanceM, 1e-3f)
            assertEquals("5.000 m", loaded[0].formatted())
            assertEquals(1.6008f, loaded[1].distanceM, 1e-3f)
            assertEquals(-0.5f, loaded[1].b[0], 1e-4f)

            // Bad rows are skipped without losing the valid ones.
            val file = File(dir, SpaceMeasurementsStore.FILENAME)
            file.appendText("junk\nm=1,2,3\n")
            val again = SpaceMeasurementsStore.load(dir)
            assertEquals(2, again.size)

            // A wrong header means the file is ignored.
            file.writeText("other_v1\nm=0,0,0,1,0,0\n")
            assertTrue(SpaceMeasurementsStore.load(dir).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun measurementFitsInsideReconstructedRoom() {
        val room = SpaceTestFixtures.boxRoomMesh()
        // Ceiling-to-floor measurement down the middle of the room is 2.4 m.
        val top = SpaceRayPicker.pick(room, floatArrayOf(0.5f, 1.2f, 0.5f), floatArrayOf(0f, 1f, 0f))
        val bottom = SpaceRayPicker.pick(room, floatArrayOf(0.5f, 1.2f, 0.5f), floatArrayOf(0f, -1f, 0f))
        assertNotNull(top)
        assertNotNull(bottom)
        val height = SpaceMeasurement.distanceMeters(top!!, bottom!!)
        assertEquals(2.4f, height, 0.02f)

        // Wall-to-wall width across x = -2..2 at mid height is 4.0 m.
        val left = SpaceRayPicker.pick(room, floatArrayOf(0f, 1.2f, 0f), floatArrayOf(-1f, 0f, 0f))
        val right = SpaceRayPicker.pick(room, floatArrayOf(0f, 1.2f, 0f), floatArrayOf(1f, 0f, 0f))
        assertNotNull(left)
        assertNotNull(right)
        assertEquals(4f, SpaceMeasurement.distanceMeters(left!!, right!!), 0.05f)
    }
}
