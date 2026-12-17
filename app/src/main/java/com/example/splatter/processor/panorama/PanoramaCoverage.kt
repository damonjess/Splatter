package com.example.splatter.processor.panorama

import kotlin.math.abs
import kotlin.math.floor

/**
 * Live sweep guidance for 360 Photo mode.
 *
 * The sphere is split into 12 yaw columns x 3 pitch bands (up / level / down)
 * = 36 cells. A normal hand-held turn fills the 12 level cells — the "ring" —
 * which is what makes the panorama stitchable. The up and down rows are
 * optional extras for the zenith and nadir.
 */
object PanoramaCoverage {
    const val COLUMNS = 12
    const val ROWS = 3
    const val TOTAL_CELLS = COLUMNS * ROWS
    const val UP_PITCH_DEG = 20f
    const val DOWN_PITCH_DEG = -20f
    /** Ring counts as complete with 10/12 columns (small gap tolerance). */
    const val RING_COMPLETE_CELLS = 10

    /** Capture cadence for panorama sweeps. */
    const val AUTO_CAPTURE_ANGLE_DEG = 4f
    const val AUTO_CAPTURE_MIN_INTERVAL_MS = 120L

    val RING_CELLS: Set<Int> = (COLUMNS until COLUMNS * 2).toSet()
    val UP_CELLS: Set<Int> = (0 until COLUMNS).toSet()
    val DOWN_CELLS: Set<Int> = (COLUMNS * 2 until TOTAL_CELLS).toSet()

    /**
     * Cell index for a camera direction relative to the sweep start.
     * [deltaYawDeg] is clockwise/horizontal progress in [0, 360); [pitchDeg]
     * is positive when looking up.
     */
    fun cellFor(deltaYawDeg: Float, pitchDeg: Float): Int {
        var yaw = deltaYawDeg % 360f
        if (yaw < 0f) yaw += 360f
        val col = floor(yaw / 360f * COLUMNS).toInt().coerceIn(0, COLUMNS - 1)
        val row = when {
            pitchDeg >= UP_PITCH_DEG -> 0
            pitchDeg <= DOWN_PITCH_DEG -> 2
            else -> 1
        }
        return row * COLUMNS + col
    }

    /** Short status line shown over the live preview. */
    fun guidance(covered: Set<Int>): String {
        val ring = covered.count { it in RING_CELLS }
        if (ring < RING_CELLS.size) {
            return "Turn slowly in one spot — ring $ring/${RING_CELLS.size}"
        }
        val up = covered.count { it in UP_CELLS }
        val down = covered.count { it in DOWN_CELLS }
        return when {
            up < 4 && down < 4 -> "Ring done ✓ · tilt up and down to fill the poles"
            up < 4 -> "Ring done ✓ · tilt up for the ceiling/sky"
            down < 4 -> "Ring done ✓ · tilt down for the floor"
            else -> "Full sphere covered ✓ — tap DONE"
        }
    }

    /** True when the sweep is already good enough to stitch. */
    fun ringComplete(covered: Set<Int>): Boolean =
        covered.count { it in RING_CELLS } >= RING_COMPLETE_CELLS

    /**
     * Auto-capture gate. Ordinary scans save every [captureIntervalMs]; 360
     * sweeps save only after the camera turned at least [AUTO_CAPTURE_ANGLE_DEG]
     * so storage goes to new directions instead of near-duplicate frames.
     */
    fun shouldAutoCapture(
        isPanorama: Boolean,
        elapsedMs: Long,
        angleSinceLastFrameDeg: Float,
        captureIntervalMs: Long
    ): Boolean {
        if (!isPanorama) return elapsedMs >= captureIntervalMs
        return elapsedMs >= AUTO_CAPTURE_MIN_INTERVAL_MS &&
            angleSinceLastFrameDeg >= AUTO_CAPTURE_ANGLE_DEG
    }

    /** Absolute angular difference between two unit-ish direction vectors, in degrees. */
    fun angleBetweenDegrees(ax: Float, ay: Float, az: Float, bx: Float, by: Float, bz: Float): Float {
        val dot = ax * bx + ay * by + az * bz
        return Math.toDegrees(kotlin.math.acos(dot.coerceIn(-1f, 1f).toDouble())).toFloat()
    }

    /** Signed yaw (degrees) and pitch (degrees) of a camera forward vector. */
    fun yawPitchDegrees(forwardX: Float, forwardY: Float, forwardZ: Float): Pair<Float, Float> {
        val horizontal = kotlin.math.sqrt((forwardX * forwardX + forwardZ * forwardZ).toDouble()).toFloat()
        val yaw = Math.toDegrees(kotlin.math.atan2(forwardX.toDouble(), forwardZ.toDouble())).toFloat()
        val pitch = Math.toDegrees(kotlin.math.atan2(forwardY.toDouble(), horizontal.coerceAtLeast(1e-5f).toDouble())).toFloat()
        return yaw to pitch
    }

    /** Horizontal progress around the circle in [0, 360) from a reference yaw. */
    fun yawDeltaDegrees(referenceYawDeg: Float, currentYawDeg: Float): Float {
        var delta = (currentYawDeg - referenceYawDeg) % 360f
        if (delta < 0f) delta += 360f
        if (delta >= 360f - 1e-4f) delta = 0f
        return delta
    }

}
