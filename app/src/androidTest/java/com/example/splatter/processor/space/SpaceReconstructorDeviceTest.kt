package com.example.splatter.processor.space

import android.content.Intent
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
            ?.mapNotNull { dir ->
                var latestPose = -1L
                var hasDepth = false
                for (file in dir.listFiles() ?: return@mapNotNull null) {
                    if (!file.isFile) continue
                    if (file.name.startsWith("pose_") && file.name.endsWith(".txt")) {
                        val ts = file.name.removePrefix("pose_").removeSuffix(".txt").toLongOrNull()
                        if (ts != null && ts > latestPose) latestPose = ts
                    } else if (file.name.startsWith("depth_") && file.name.endsWith(".raw")) {
                        hasDepth = true
                    }
                }
                if (latestPose >= 0 && hasDepth) dir to latestPose else null
            }
            ?.maxByOrNull { it.second }
            ?.first
    }

    /**
     * The physical kitchen capture is the Phase 6A regression fixture. Select
     * it by ID so a newer unrelated scan cannot silently remove its coverage.
     */
    private fun kitchenFixtureScan(): File? {
        val context = targetContext()
        val dir = File(File(context.getExternalFilesDir(null), "scans"), "scan_1797623320785")
        if (!dir.isDirectory) return null
        val hasDepth = dir.listFiles()?.any {
            it.isFile && it.name.startsWith("depth_") && it.name.endsWith(".raw")
        } == true
        return if (hasDepth) dir else null
    }

    /**
     * OEM power management (observed on HONOR) can freeze an instrumentation
     * process that has no visible activity. Starting the app's main screen
     * keeps the process in the foreground while reconstruction runs.
     */
    private fun keepTargetForeground() {
        val context = targetContext()
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        if (launch == null) {
            throw AssertionError("No launch intent for ${context.packageName}; cannot keep test foreground")
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        try {
            InstrumentationRegistry.getInstrumentation().startActivitySync(launch)
        } catch (t: Throwable) {
            throw AssertionError("Could not start ${context.packageName} foreground activity", t)
        }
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
        val source = kitchenFixtureScan() ?: newestScan()
        assumeTrue("No saved scan on device", source != null)
        source!!
        val context = targetContext()
        val root = File(context.cacheDir, "space_device_verify")
        val work = File(root, "success_${System.nanoTime()}")
        try {
            keepTargetForeground()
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
            assertTrue(
                "pose continuity diagnostics missing",
                report.contains("pose_segments=") &&
                    report.contains("pose_discontinuities=") &&
                    report.contains("pose_discontinuities_aligned=") &&
                    report.contains("pose_discontinuities_excluded=") &&
                    report.contains("geometry_frames_realigned=") &&
                    report.contains("pose_discontinuity_details=")
            )
            if (source.name == "scan_1797623320785") {
                // Physical kitchen regression fixture: both large persistent
                // coordinate jumps must be detected and aligned, and no frame
                // segment may be fused without an accepted transform.
                val detailLine = report.lineSequence()
                    .firstOrNull { it.startsWith("pose_discontinuity_details=") }
                    ?.removePrefix("pose_discontinuity_details=")
                    ?: ""
                val events = detailLine.split("; ").filter { it.isNotBlank() }
                for (ts in listOf("1797623440600", "1797623562507")) {
                    val event = events.firstOrNull { it.startsWith("$ts:idx=") }
                    assertTrue("kitchen jump $ts missing from: $detailLine", event != null)
                    assertTrue("kitchen jump $ts not aligned: $event", event!!.contains("action=aligned("))
                }
                assertTrue(
                    "kitchen excluded a pose segment: $detailLine",
                    report.contains("pose_discontinuities_excluded=0\n")
                )
                assertTrue(
                    "kitchen frames were not realigned: $report",
                    !report.contains("pose_frames_realigned=0\n") &&
                        !report.contains("geometry_frames_realigned=0\n")
                )
            }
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
