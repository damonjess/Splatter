package com.example.splatter.processor.room

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A 2D point on the floor plane, in metres. */
data class Vec2(val x: Float, val z: Float)

/** A measured wall line with its height in metres. */
data class RoomWall(
    val x1: Float,
    val z1: Float,
    val x2: Float,
    val z2: Float,
    val heightM: Float,
    /** True when this came from an ARCore wall plane; false when inferred from the floor edge. */
    val fromPlane: Boolean = false
) {
    val lengthM: Float
        get() = kotlin.math.hypot((x2 - x1).toDouble(), (z2 - z1).toDouble()).toFloat()
}

data class PlanBounds(
    val minX: Float,
    val minZ: Float,
    val maxX: Float,
    val maxZ: Float
) {
    val width: Float get() = maxX - minX
    val depth: Float get() = maxZ - minZ
}

/**
 * The measured top-down map of a room (or several connected floor areas).
 *
 * Coordinates are metres in ARCore's gravity-aligned world frame, projected onto
 * X/Z. [floorLoops] are the simplified floor outlines (largest first), [walls]
 * are the wall lines used for measurements and display. The real 3D room is
 * built from [floorLoops] + [heightM] by [RoomMeshBuilder].
 */
data class RoomPlan(
    val floorLoops: List<List<Vec2>> = emptyList(),
    val walls: List<RoomWall> = emptyList(),
    val floorAreaM2: Float = 0f,
    val widthM: Float = 0f,
    val depthM: Float = 0f,
    val heightM: Float = 0f,
    val floorY: Float = 0f,
    val floorPlaneCount: Int = 0,
    val wallPlaneCount: Int = 0,
    val ceilingPlaneCount: Int = 0,
    val usedPointFallback: Boolean = false,
    val pointCloudFloorCells: Int = 0
) {
    val isUsable: Boolean
        get() = floorLoops.isNotEmpty() && floorAreaM2 >= 0.1f && widthM > 0f && depthM > 0f

    val totalWallLengthM: Float
        get() = walls.sumOf { it.lengthM.toDouble() }.toFloat()

    fun bounds(): PlanBounds? {
        var minX = Float.MAX_VALUE
        var minZ = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxZ = -Float.MAX_VALUE
        for (loop in floorLoops) {
            for (p in loop) {
                if (p.x < minX) minX = p.x
                if (p.x > maxX) maxX = p.x
                if (p.z < minZ) minZ = p.z
                if (p.z > maxZ) maxZ = p.z
            }
        }
        if (minX > maxX || minZ > maxZ) return null
        return PlanBounds(minX, minZ, maxX, maxZ)
    }

    /** Compact versioned text format stored as `room_plan.txt`. */
    fun toText(): String = buildString {
        appendLine(TEXT_VERSION)
        appendLine("area=${fmt(floorAreaM2, 4)}")
        appendLine("width=${fmt(widthM, 4)}")
        appendLine("depth=${fmt(depthM, 4)}")
        appendLine("height=${fmt(heightM, 4)}")
        appendLine("floorY=${fmt(floorY, 4)}")
        appendLine("floorPlanes=$floorPlaneCount")
        appendLine("wallPlanes=$wallPlaneCount")
        appendLine("ceilingPlanes=$ceilingPlaneCount")
        appendLine("fallback=${if (usedPointFallback) 1 else 0}")
        appendLine("pointCells=$pointCloudFloorCells")
        for (loop in floorLoops) {
            append("outline=")
            appendLine(loop.joinToString(";") { "${fmt(it.x, 4)},${fmt(it.z, 4)}" })
        }
        for (wall in walls) {
            append("wall=")
            appendLine(
                listOf(
                    fmt(wall.x1, 4), fmt(wall.z1, 4), fmt(wall.x2, 4), fmt(wall.z2, 4),
                    fmt(wall.heightM, 4), if (wall.fromPlane) "1" else "0"
                ).joinToString(",")
            )
        }
    }

    /**
     * Blueprint-style SVG of the plan with a 1 m grid, wall lines, floor
     * outline, dimensions and summary. Pure Kotlin so it is unit tested.
     */
    fun toSvg(title: String): String {
        val b = bounds() ?: return ""
        val padM = 0.7f
        val worldW = b.width + padM * 2f
        val worldD = b.depth + padM * 2f
        val scale = 760f / max(worldW, worldD).coerceAtLeast(0.5f)
        val margin = 70f
        val mapW = worldW * scale
        val mapD = worldD * scale
        val svgW = (mapW + margin * 2f).coerceAtLeast(640f)
        val mapTop = 132f
        val svgH = mapTop + mapD + 104f

        fun sx(x: Float): Float = margin + (x - b.minX + padM) * scale
        fun sz(z: Float): Float = mapTop + (z - b.minZ + padM) * scale

        fun loopPoints(loop: List<Vec2>): String =
            loop.joinToString(" ") { "${fmt(sx(it.x), 2)},${fmt(sz(it.z), 2)}" }

        return buildString {
            appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            appendLine(
                """<svg xmlns="http://www.w3.org/2000/svg" width="${fmt(svgW, 0)}" height="${fmt(svgH, 0)}" """ +
                    """viewBox="0 0 ${fmt(svgW, 0)} ${fmt(svgH, 0)}">"""
            )
            appendLine("""<rect width="100%" height="100%" fill="#F6F8FB"/>""")
            appendLine(
                """<text x="$margin" y="52" font-family="Arial, Helvetica, sans-serif" font-size="28" """ +
                    """font-weight="700" fill="#10141C">${escapeXml(title)}</text>"""
            )
            appendLine(
                """<text x="$margin" y="82" font-family="Arial, Helvetica, sans-serif" font-size="16" """ +
                    """fill="#4A5364">${fmt(floorAreaM2, 1)} m²  ·  ${fmt(widthM, 2)} × ${fmt(depthM, 2)} m  ·  """ +
                    """${fmt(heightM, 2)} m ceiling  ·  ${walls.size} walls</text>"""
            )

            // 1 m grid aligned to the plan bounds.
            appendLine("""<g stroke="#DDE3EC" stroke-width="1">""")
            var gx = kotlin.math.floor(b.minX.toDouble()).toFloat()
            while (gx <= b.maxX + 0.001f) {
                val x = sx(gx)
                appendLine("""<line x1="${fmt(x, 2)}" y1="${fmt(sz(b.minZ), 2)}" x2="${fmt(x, 2)}" y2="${fmt(sz(b.maxZ), 2)}"/>""")
                gx += 1f
            }
            var gz = kotlin.math.floor(b.minZ.toDouble()).toFloat()
            while (gz <= b.maxZ + 0.001f) {
                val z = sz(gz)
                appendLine("""<line x1="${fmt(sx(b.minX), 2)}" y1="${fmt(z, 2)}" x2="${fmt(sx(b.maxX), 2)}" y2="${fmt(z, 2)}"/>""")
                gz += 1f
            }
            appendLine("</g>")

            // Floor areas + outline.
            for ((index, loop) in floorLoops.withIndex()) {
                if (loop.size < 3) continue
                val fill = if (index == 0) "#DFF6EF" else "#E9F8F4"
                appendLine(
                    """<polygon points="${loopPoints(loop)}" fill="$fill" fill-opacity="0.92" """ +
                        """stroke="#10141C" stroke-width="5" stroke-linejoin="round"/>"""
                )
            }

            // Detected wall planes as periwinkle lines (or inferred walls as dark edges).
            appendLine("""<g stroke-linecap="round">""")
            for (wall in walls) {
                val color = if (wall.fromPlane) "#4D5FE8" else "#10141C"
                val width = if (wall.fromPlane) "7" else "4"
                appendLine(
                    """<line x1="${fmt(sx(wall.x1), 2)}" y1="${fmt(sz(wall.z1), 2)}" """ +
                        """x2="${fmt(sx(wall.x2), 2)}" y2="${fmt(sz(wall.z2), 2)}" """ +
                        """stroke="$color" stroke-width="$width" stroke-opacity="0.86"/>"""
                )
            }
            appendLine("</g>")

            // Dimension lines.
            val dimY = sz(b.maxZ) + 34f
            appendLine(
                """<line x1="${fmt(sx(b.minX), 2)}" y1="${fmt(dimY, 2)}" x2="${fmt(sx(b.maxX), 2)}" """ +
                    """y2="${fmt(dimY, 2)}" stroke="#4A5364" stroke-width="1.5"/>"""
            )
            appendLine(
                """<text x="${fmt((sx(b.minX) + sx(b.maxX)) / 2f, 2)}" y="${fmt(dimY + 20f, 2)}" """ +
                    """text-anchor="middle" font-family="Arial, Helvetica, sans-serif" font-size="15" """ +
                    """fill="#10141C">${fmt(widthM, 2)} m</text>"""
            )
            val dimX = sx(b.maxX) + 30f
            appendLine(
                """<line x1="${fmt(dimX, 2)}" y1="${fmt(sz(b.minZ), 2)}" x2="${fmt(dimX, 2)}" """ +
                    """y2="${fmt(sz(b.maxZ), 2)}" stroke="#4A5364" stroke-width="1.5"/>"""
            )
            appendLine(
                """<text x="${fmt(dimX + 12f, 2)}" y="${fmt((sz(b.minZ) + sz(b.maxZ)) / 2f, 2)}" """ +
                    """font-family="Arial, Helvetica, sans-serif" font-size="15" fill="#10141C" """ +
                    """transform="rotate(90 ${fmt(dimX + 12f, 2)} ${fmt((sz(b.minZ) + sz(b.maxZ)) / 2f, 2)})" """ +
                    """text-anchor="middle">${fmt(depthM, 2)} m</text>"""
            )

            appendLine(
                """<text x="$margin" y="${fmt(svgH - 24f, 0)}" font-family="Arial, Helvetica, sans-serif" """ +
                    """font-size="12" fill="#6B7383">Measured on-device with ARCore planes / depth. """ +
                    """Check dimensions on site before cutting or drilling.</text>"""
            )
            appendLine("</svg>")
        }
    }

    companion object {
        const val TEXT_VERSION = "roomplan-v1"
        const val PLAN_FILENAME = "room_plan.txt"
        const val SVG_FILENAME = "room_plan.svg"
        val EMPTY = RoomPlan()

        fun fromText(text: String): RoomPlan? {
            val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            if (lines.isEmpty() || lines.first() != TEXT_VERSION) return null
            var area = 0f
            var width = 0f
            var depth = 0f
            var height = 2.4f
            var floorY = 0f
            var floorPlanes = 0
            var wallPlanes = 0
            var ceilingPlanes = 0
            var fallback = false
            var pointCells = 0
            val loops = ArrayList<List<Vec2>>()
            val walls = ArrayList<RoomWall>()

            for (line in lines.drop(1)) {
                val key = line.substringBefore('=', "")
                val value = line.substringAfter('=', "")
                when (key) {
                    "area" -> area = value.toFloatOrNull() ?: 0f
                    "width" -> width = value.toFloatOrNull() ?: 0f
                    "depth" -> depth = value.toFloatOrNull() ?: 0f
                    "height" -> height = value.toFloatOrNull() ?: 2.4f
                    "floorY" -> floorY = value.toFloatOrNull() ?: 0f
                    "floorPlanes" -> floorPlanes = value.toIntOrNull() ?: 0
                    "wallPlanes" -> wallPlanes = value.toIntOrNull() ?: 0
                    "ceilingPlanes" -> ceilingPlanes = value.toIntOrNull() ?: 0
                    "fallback" -> fallback = value == "1"
                    "pointCells" -> pointCells = value.toIntOrNull() ?: 0
                    "outline" -> {
                        val points = value.split(";").mapNotNull { pair ->
                            val xy = pair.split(",")
                            if (xy.size < 2) return@mapNotNull null
                            val x = xy[0].trim().toFloatOrNull() ?: return@mapNotNull null
                            val z = xy[1].trim().toFloatOrNull() ?: return@mapNotNull null
                            Vec2(x, z)
                        }
                        if (points.size >= 3) loops.add(points)
                    }
                    "wall" -> {
                        val p = value.split(",").mapNotNull { it.trim().toFloatOrNull() }
                        if (p.size >= 5) {
                            walls.add(
                                RoomWall(
                                    p[0], p[1], p[2], p[3], p[4],
                                    fromPlane = p.getOrNull(5)?.let { abs(it - 1f) < 0.1f } ?: false
                                )
                            )
                        }
                    }
                }
            }
            return RoomPlan(
                floorLoops = loops,
                walls = walls,
                floorAreaM2 = area,
                widthM = width,
                depthM = depth,
                heightM = height,
                floorY = floorY,
                floorPlaneCount = floorPlanes,
                wallPlaneCount = wallPlanes,
                ceilingPlaneCount = ceilingPlanes,
                usedPointFallback = fallback,
                pointCloudFloorCells = pointCells
            )
        }

        private fun fmt(value: Float, decimals: Int): String =
            String.format(Locale.US, "%.${decimals.coerceIn(0, 6)}f", value)

        private fun escapeXml(value: String): String = value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    private fun fmt(value: Float, decimals: Int): String =
        String.format(Locale.US, "%.${decimals.coerceIn(0, 6)}f", value)
}
