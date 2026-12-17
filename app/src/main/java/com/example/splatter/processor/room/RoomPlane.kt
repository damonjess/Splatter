package com.example.splatter.processor.room

import java.io.File
import java.util.Locale
import kotlin.math.abs

/** How a tracked ARCore plane was oriented when it was captured. */
enum class PlaneKind {
    FLOOR,
    CEILING,
    WALL,
    UNKNOWN
}

/**
 * A snapshot of one tracked ARCore plane in world coordinates.
 *
 * [pose] is ARCore's column-major plane centre pose (16 floats), [polygon] is
 * the plane outline in its local X/Z plane as flat (x, z) pairs. Pure data so
 * the floor-plan builder can be unit tested without ARCore.
 */
class CapturedPlane(
    val id: String,
    val kind: PlaneKind,
    val pose: FloatArray,
    val extentX: Float,
    val extentZ: Float,
    val polygon: FloatArray
)

/**
 * Plain-text storage for one ARCore plane snapshot (`arcore_planes.txt`).
 *
 * The format is deliberately simple and versioned so the capture side and the
 * room-map builder cannot drift apart:
 *
 * ```
 * v1
 * plane|id|FLOOR|16 pose floats|extentX|extentZ|x,z;x,z;...
 * ```
 */
object RoomPlaneFile {
    const val FILENAME = "arcore_planes.txt"
    private const val HEADER = "v1"

    fun encode(planes: List<CapturedPlane>): String = buildString {
        appendLine(HEADER)
        for (plane in planes) {
            if (plane.pose.size < 16) continue
            append("plane|")
            append(plane.id.replace("|", "_"))
            append("|")
            append(plane.kind.name)
            append("|")
            append(plane.pose.take(16).joinToString(",") { fmt(it) })
            append("|")
            append(fmt(plane.extentX))
            append("|")
            append(fmt(plane.extentZ))
            append("|")
            append(plane.polygon.joinToString(";") { fmt(it) })
            appendLine()
        }
    }

    fun decode(text: String): List<CapturedPlane> {
        val out = ArrayList<CapturedPlane>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line == HEADER) continue
            val parts = line.split("|")
            if (parts.size < 7 || parts[0] != "plane") continue
            val id = parts[1]
            val kind = try {
                PlaneKind.valueOf(parts[2])
            } catch (_: Exception) {
                PlaneKind.UNKNOWN
            }
            val pose = parts[3].split(",").mapNotNull { it.trim().toFloatOrNull() }.toFloatArray()
            if (pose.size != 16) continue
            val extentX = parts[4].trim().toFloatOrNull() ?: 0f
            val extentZ = parts[5].trim().toFloatOrNull() ?: 0f
            val polygon = parts[6].split(";")
                .flatMap { pair -> pair.split(",").mapNotNull { it.trim().toFloatOrNull() } }
                .toFloatArray()
            out.add(CapturedPlane(id, kind, pose, extentX, extentZ, polygon))
        }
        return out
    }

    fun save(file: File, planes: List<CapturedPlane>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(encode(planes))
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
    }

    fun load(file: File): List<CapturedPlane> {
        if (!file.isFile) return emptyList()
        return try {
            decode(file.readText())
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun fmt(v: Float): String =
        if (abs(v) < 1e-6f) "0" else String.format(Locale.US, "%.5f", v).trimEnd('0').trimEnd('.')
}
