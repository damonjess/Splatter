package com.example.splatter.util

import android.util.Log
import com.example.splatter.processor.room.CapturedPlane
import com.example.splatter.processor.room.PlaneKind
import com.example.splatter.processor.room.RoomPlaneFile
import com.google.ar.core.Plane
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import java.io.File

/**
 * Snapshots the ARCore planes the session currently tracks into
 * `arcore_planes.txt`. Must be called on the GL thread right after
 * `Session.update()` (ARCore objects are only safe to read there).
 */
object RoomPlaneCapture {
    private const val TAG = "RoomPlaneCapture"
    private const val MAX_PLANES = 96

    fun snapshot(session: Session): List<CapturedPlane> {
        return try {
            val out = ArrayList<CapturedPlane>()
            session.getAllTrackables(Plane::class.java)
                .asSequence()
                .filter { it.trackingState == TrackingState.TRACKING }
                .filter { it.subsumedBy == null }
                .forEach { plane ->
                    val kind = when (plane.type) {
                        Plane.Type.HORIZONTAL_UPWARD_FACING -> PlaneKind.FLOOR
                        Plane.Type.HORIZONTAL_DOWNWARD_FACING -> PlaneKind.CEILING
                        Plane.Type.VERTICAL -> PlaneKind.WALL
                    }
                    val pose = FloatArray(16)
                    plane.centerPose.toMatrix(pose, 0)
                    val polygon = try {
                        val src = plane.polygon
                        val dup = src.duplicate()
                        dup.position(0)
                        FloatArray(dup.remaining()).also { dup.get(it) }
                    } catch (_: Exception) {
                        FloatArray(0)
                    }
                    if (kind == PlaneKind.UNKNOWN) return@forEach
                    if (plane.extentX < 0.05f || plane.extentZ < 0.05f) return@forEach
                    out.add(
                        CapturedPlane(
                            id = "p_${plane.hashCode()}",
                            kind = kind,
                            pose = pose,
                            extentX = plane.extentX,
                            extentZ = plane.extentZ,
                            polygon = polygon
                        )
                    )
                }
        out.sortWith(
            compareBy<CapturedPlane> { it.kind.ordinal }
                .thenByDescending { it.extentX * it.extentZ }
        )
        return out.take(MAX_PLANES).toList()
        } catch (e: Exception) {
            Log.w(TAG, "Could not snapshot AR planes: ${e.message}")
            emptyList()
        }
    }

    fun writeSnapshot(datasetDir: File, planes: List<CapturedPlane>) {
        try {
            RoomPlaneFile.save(File(datasetDir, RoomPlaneFile.FILENAME), planes)
        } catch (e: Exception) {
            Log.w(TAG, "Could not save AR planes: ${e.message}")
        }
    }
}
