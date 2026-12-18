package com.example.splatter.processor.space

import com.example.splatter.processor.mesh.TriangleMesh
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/** A saved point-to-point measurement in the capture's metric world frame. */
data class SpaceMeasurementLine(
    val a: FloatArray,
    val b: FloatArray
) {
    val distanceM: Float get() = SpaceMeasurement.distanceMeters(a, b)
    fun formatted(): String = SpaceMeasurement.formatDistance(distanceM)
}

/** Persists hand-placed measurements with the Space capture. */
object SpaceMeasurementsStore {
    const val FILENAME = "space_measurements.txt"
    private const val HEADER = "space_measurements_v1"

    fun save(datasetDir: File, lines: List<SpaceMeasurementLine>) {
        try {
            val text = buildString {
                appendLine(HEADER)
                for (line in lines) {
                    appendLine(
                        "m=" + listOf(
                            line.a[0], line.a[1], line.a[2], line.b[0], line.b[1], line.b[2]
                        ).joinToString(",") { String.format(Locale.US, "%.4f", it) }
                    )
                }
            }
            File(datasetDir, FILENAME).writeText(text)
        } catch (_: Exception) {
        }
    }

    fun load(datasetDir: File): List<SpaceMeasurementLine> {
        val file = File(datasetDir, FILENAME)
        if (!file.isFile) return emptyList()
        return try {
            val lines = file.readLines()
            if (lines.firstOrNull()?.trim() != HEADER) return emptyList()
            val out = ArrayList<SpaceMeasurementLine>()
            for (raw in lines.drop(1)) {
                val line = raw.trim()
                if (!line.startsWith("m=")) continue
                val p = line.substringAfter("m=").split(",").mapNotNull { it.trim().toFloatOrNull() }
                if (p.size >= 6) {
                    out.add(
                        SpaceMeasurementLine(
                            floatArrayOf(p[0], p[1], p[2]),
                            floatArrayOf(p[3], p[4], p[5])
                        )
                    )
                }
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }
}

/**
 * Ray / triangle picking and screen-ray math for the Space viewer. Pure
 * Kotlin so it can be unit tested on the JVM.
 */
object SpaceRayPicker {

    /**
     * Returns the nearest intersection of the ray ([origin] + t*[direction],
     * t > 0) with [mesh] as [x, y, z], or null. Both triangle sides count so
     * measurements work from inside and outside the room.
     */
    fun pick(
        mesh: TriangleMesh,
        origin: FloatArray,
        direction: FloatArray,
        ignoreAboveY: Float? = null
    ): FloatArray? {
        if (origin.size < 3 || direction.size < 3) return null
        val dvx = direction[0]; val dvy = direction[1]; val dvz = direction[2]
        val dLen = sqrt(dvx * dvx + dvy * dvy + dvz * dvz)
        if (dLen < 1e-8f) return null
        val dx = dvx / dLen; val dy = dvy / dLen; val dz = dvz / dLen
        val ox = origin[0]; val oy = origin[1]; val oz = origin[2]
        val p = mesh.positions
        val t = mesh.triangles
        val vc = mesh.vertexCount
        var bestT = Float.MAX_VALUE
        var i = 0
        while (i + 2 < t.size) {
            val ia = t[i]; val ib = t[i + 1]; val ic = t[i + 2]
            i += 3
            if (ia !in 0 until vc || ib !in 0 until vc || ic !in 0 until vc) continue
            val ax = p[ia * 3]; val ay = p[ia * 3 + 1]; val az = p[ia * 3 + 2]
            val bx = p[ib * 3]; val by = p[ib * 3 + 1]; val bz = p[ib * 3 + 2]
            val cx = p[ic * 3]; val cy = p[ic * 3 + 1]; val cz = p[ic * 3 + 2]
            val e1x = bx - ax; val e1y = by - ay; val e1z = bz - az
            val e2x = cx - ax; val e2y = cy - ay; val e2z = cz - az
            // pvec = direction x e2
            val px = dy * e2z - dz * e2y
            val py = dz * e2x - dx * e2z
            val pz = dx * e2y - dy * e2x
            val det = e1x * px + e1y * py + e1z * pz
            if (abs(det) < 1e-9f) continue
            val invDet = 1f / det
            val tx = ox - ax; val ty = oy - ay; val tz = oz - az
            val u = (tx * px + ty * py + tz * pz) * invDet
            if (u < -1e-5f || u > 1.00001f) continue
            // qvec = tvec x e1
            val qx = ty * e1z - tz * e1y
            val qy = tz * e1x - tx * e1z
            val qz = tx * e1y - ty * e1x
            val v = (dx * qx + dy * qy + dz * qz) * invDet
            if (v < -1e-5f || u + v > 1.00001f) continue
            val hitT = (e2x * qx + e2y * qy + e2z * qz) * invDet
            if (hitT > 1e-4f && hitT < bestT) {
                if (ignoreAboveY != null && oy + dy * hitT > ignoreAboveY) continue
                bestT = hitT
            }
        }
        if (bestT == Float.MAX_VALUE) return null
        return floatArrayOf(ox + dx * bestT, oy + dy * bestT, oz + dz * bestT)
    }

    /**
     * Builds a world-space ray from a NDC tap and the camera view/projection
     * matrices. Returns [ox, oy, oz, dx, dy, dz] or null when the matrices are
     * not invertible.
     */
    fun rayFromNdc(
        ndcX: Float,
        ndcY: Float,
        view: FloatArray,
        projection: FloatArray,
        cameraPosition: FloatArray
    ): FloatArray? {
        if (view.size < 16 || projection.size < 16 || cameraPosition.size < 3) return null
        val vp = FloatArray(16)
        multiply4(projection, view, vp)
        val inv = FloatArray(16)
        if (!invert4(vp, inv)) return null
        // Far point at NDC z = 1.
        val x = ndcX; val y = ndcY; val z = 1f
        val fx = inv[0] * x + inv[4] * y + inv[8] * z + inv[12]
        val fy = inv[1] * x + inv[5] * y + inv[9] * z + inv[13]
        val fz = inv[2] * x + inv[6] * y + inv[10] * z + inv[14]
        val fw = inv[3] * x + inv[7] * y + inv[11] * z + inv[15]
        if (abs(fw) < 1e-12f) return null
        val wx = fx / fw; val wy = fy / fw; val wz = fz / fw
        val ox = cameraPosition[0]; val oy = cameraPosition[1]; val oz = cameraPosition[2]
        var dx = wx - ox; var dy = wy - oy; var dz = wz - oz
        val len = sqrt(dx * dx + dy * dy + dz * dz)
        if (len < 1e-9f) return null
        // Direction is already in far-point space relative to the camera.
        // Snap the direction to the camera-to-far vector, normalized.
        dx /= len; dy /= len; dz /= len
        return floatArrayOf(ox, oy, oz, dx, dy, dz)
    }

    /** Column-major 4x4 matrix product out = a * b. */
    fun multiply4(a: FloatArray, b: FloatArray, out: FloatArray = FloatArray(16)): FloatArray {
        for (c in 0 until 4) {
            for (r in 0 until 4) {
                var sum = 0f
                for (k in 0 until 4) {
                    sum += a[k * 4 + r] * b[c * 4 + k]
                }
                out[c * 4 + r] = sum
            }
        }
        return out
    }

    /** Column-major 4x4 inverse (gl-matrix algorithm). Returns false if singular. */
    fun invert4(m: FloatArray, out: FloatArray = FloatArray(16)): Boolean {
        val a00 = m[0]; val a01 = m[1]; val a02 = m[2]; val a03 = m[3]
        val a10 = m[4]; val a11 = m[5]; val a12 = m[6]; val a13 = m[7]
        val a20 = m[8]; val a21 = m[9]; val a22 = m[10]; val a23 = m[11]
        val a30 = m[12]; val a31 = m[13]; val a32 = m[14]; val a33 = m[15]

        val b00 = a00 * a11 - a01 * a10
        val b01 = a00 * a12 - a02 * a10
        val b02 = a00 * a13 - a03 * a10
        val b03 = a01 * a12 - a02 * a11
        val b04 = a01 * a13 - a03 * a11
        val b05 = a02 * a13 - a03 * a12
        val b06 = a20 * a31 - a21 * a30
        val b07 = a20 * a32 - a22 * a30
        val b08 = a20 * a33 - a23 * a30
        val b09 = a21 * a32 - a22 * a31
        val b10 = a21 * a33 - a23 * a31
        val b11 = a22 * a33 - a23 * a32
        val det = b00 * b11 - b01 * b10 + b02 * b09 + b03 * b08 - b04 * b07 + b05 * b06
        if (abs(det) < 1e-14f) return false
        val invDet = 1f / det
        out[0] = (a11 * b11 - a12 * b10 + a13 * b09) * invDet
        out[1] = (a02 * b10 - a01 * b11 - a03 * b09) * invDet
        out[2] = (a31 * b05 - a32 * b04 + a33 * b03) * invDet
        out[3] = (a22 * b04 - a21 * b05 - a23 * b03) * invDet
        out[4] = (a12 * b08 - a10 * b11 - a13 * b07) * invDet
        out[5] = (a00 * b11 - a02 * b08 + a03 * b07) * invDet
        out[6] = (a32 * b02 - a30 * b05 - a33 * b01) * invDet
        out[7] = (a20 * b05 - a22 * b02 + a23 * b01) * invDet
        out[8] = (a10 * b10 - a11 * b08 + a13 * b06) * invDet
        out[9] = (a01 * b08 - a00 * b10 - a03 * b06) * invDet
        out[10] = (a30 * b04 - a31 * b02 + a33 * b00) * invDet
        out[11] = (a21 * b02 - a20 * b04 - a23 * b00) * invDet
        out[12] = (a11 * b07 - a10 * b09 - a12 * b06) * invDet
        out[13] = (a00 * b09 - a01 * b07 + a02 * b06) * invDet
        out[14] = (a31 * b01 - a30 * b03 - a32 * b00) * invDet
        out[15] = (a20 * b03 - a21 * b01 + a22 * b00) * invDet
        return true
    }
}
