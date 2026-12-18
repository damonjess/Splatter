package com.example.splatter.processor.space

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.splatter.model.SpaceScanType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Runs the real Android reconstruction path on a copy of the newest saved
 * scan on the device. The original scan is never modified. If no saved scan
 * exists, the tests are skipped.
 */
@RunWith(AndroidJUnit4::class)
class SpaceReconstructorDeviceTest {

    private fun targetContext() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newestScan(): File? {
        val context = targetContext()
        val scans = File(context.getExternalFilesDir(null), "scans")
        return scans.listFiles { f -> f.isDirectory && f.name.startsWith("scan_") }
            ?.maxByOrNull { it.lastModified() }
    }

    private fun isInputFile(name: String): Boolean =
        name.startsWith("pose_") || name.startsWith("rgb_") || name.startsWith("depth_") ||
            name.startsWith("depthdims_") || name.startsWith("confidence_") ||
            name.startsWith("confdims_") || name.startsWith("intrinsics_") ||
            name == "space_capture.txt" || name == "space_config.txt"

    private fun copyScanInputs(source: File, destination: File) {
        destination.mkdirs()
        val files = source.listFiles() ?: return
        for (file in files) {
            if (!file.isFile || !isInputFile(file.name)) continue
            file.copyTo(File(destination, file.name), overwrite = true)
        }
    }

    private fun scanTypeAndDuration(source: File): Pair<SpaceScanType, Long> {
        val meta = File(source, "space_meta.txt")
        var type = SpaceScanType.SPACE
        var duration = 105_000L
        if (meta.isFile) {
            for (line in meta.readLines()) {
                if (line.startsWith("scanType=")) type = SpaceScanType.fromId(line.substringAfter("="))
                if (line.startsWith("durationMs=")) duration = line.substringAfter("=").toLongOrNull() ?: duration
            }
        }
        return type to duration
    }

    @Test
    fun reconstructsSavedScanAndWritesDiagnostics() {
        val source = newestScan()
        assumeTrue("No saved scan on device", source != null)
        source!!
        val context = targetContext()
        val root = File(context.cacheDir, "space_device_verify")
        val work = File(root, "success_${System.nanoTime()}")
        try {
            copyScanInputs(source, work)
            val (type, duration) = scanTypeAndDuration(source)
            val result = runBlocking {
                SpaceReconstructor.process(work, type, duration) { }
            }
            assertNotNull("reconstruction returned null", result)
            result!!
            val reportFile = File(work, SpaceDiagnostics.FILENAME)
            assertTrue("diagnostics file missing", reportFile.isFile)
            val report = reportFile.readText()
            assertTrue("report failed: $report", report.contains("[result]\nstatus=ok\nreason=ok\n"))
            assertTrue("geometry not fused", report.contains("geometry_frames_fused=") &&
                !report.contains("geometry_frames_fused=0\n"))
            assertTrue("mesh stats missing", report.contains("triangles=") && report.contains("unique_positions="))
            assertTrue("atlas did not bake", result.usedTextureAtlas)
            assertTrue("report atlas status not atlas", report.contains("atlas_status=atlas\n"))
            assertTrue("charts missing", report.contains("charts=") && !report.contains("charts=0\n"))
            assertTrue("density missing", report.contains("density_px_per_m="))
            assertTrue("model mesh too small", result.mesh.triangleCount > 1_000)

            val glb = File(work, SpaceReconstructor.GLB_FILENAME)
            val obj = File(work, SpaceReconstructor.OBJ_FILENAME)
            val ply = File(work, SpaceReconstructor.PLY_FILENAME)
            val texture = File(work, SpaceReconstructor.TEXTURE_FILENAME)
            assertTrue("textured GLB missing", glb.isFile && glb.length() > 10_000)
            assertTrue("textured OBJ missing", obj.isFile && obj.length() > 10_000)
            assertTrue("PLY missing", ply.isFile && ply.length() > 10_000)
            assertTrue("atlas JPEG missing", texture.isFile && texture.length() > 1_000)
            val header = ByteArray(4)
            glb.inputStream().use { it.read(header) }
            assertTrue("GLB header mismatch", String(header, Charsets.US_ASCII) == "glTF")

            Log.i(
                "SpaceDeviceTestDiag",
                "mesh_triangles=${result.mesh.triangleCount} mesh_vertices=${result.mesh.vertexCount} " +
                    "used_atlas=${result.usedTextureAtlas} meta_triangles=${result.metadata.triangleCount} " +
                    "meta_rooms=${result.metadata.roomCount} meta_area_m2=${result.metadata.totalAreaM2} " +
                    "glb_bytes=${glb.length()} atlas_bytes=${texture.length()}"
            )
            for (line in report.lineSequence()) {
                if (line.isNotEmpty()) Log.i("SpaceDeviceTestDiag", line)
            }
            Log.i("SpaceDeviceTest", "Reconstruction OK: ${result.mesh.triangleCount} tris, " +
                "atlas=${result.usedTextureAtlas}, rooms=${result.metadata.roomCount}")
        } finally {
            work.deleteRecursively()
            root.deleteRecursively()
        }
    }

    @Test
    fun writesDiagnosticsOnMissingDepthFailure() {
        val source = newestScan()
        assumeTrue("No saved scan on device", source != null)
        source!!
        val context = targetContext()
        val root = File(context.cacheDir, "space_device_verify")
        val work = File(root, "missing_depth_${System.nanoTime()}")
        try {
            work.mkdirs()
            val pose = source.listFiles { f -> f.isFile && f.name.startsWith("pose_") }
                ?.sortedBy { it.name }?.firstOrNull()
            assumeTrue("No pose frame in saved scan", pose != null)
            val timestamp = pose!!.name.removePrefix("pose_").removeSuffix(".txt")
            pose.copyTo(File(work, pose.name))
            val intrinsics = File(source, "intrinsics_$timestamp.txt")
            if (intrinsics.isFile) intrinsics.copyTo(File(work, intrinsics.name))
            // enumerateFrames only needs the JPEG file to exist plus image dims;
            // it never decodes the photo before the no-depth early exit.
            File(work, "rgb_$timestamp.jpg").writeBytes(ByteArray(16))
            val result = runBlocking {
                SpaceReconstructor.process(work, SpaceScanType.SPACE, 1_000L) { }
            }
            assertNull("missing-depth scan should fail", result)
            val reportFile = File(work, SpaceDiagnostics.FILENAME)
            assertTrue("failure diagnostics file missing", reportFile.isFile)
            val report = reportFile.readText()
            assertTrue("failure reason missing: $report",
                report.contains("[result]\nstatus=failed\nreason=no_depth_frames\n"))
            assertTrue("mesh section should be unavailable", report.contains("[mesh]\navailable=false\n"))
            assertTrue("capture frames should be counted", report.contains("frames=1\n"))
        } finally {
            work.deleteRecursively()
            root.deleteRecursively()
        }
    }
}
