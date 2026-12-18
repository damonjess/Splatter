package com.example.splatter.processor.space

import com.example.splatter.processor.room.PlanBounds
import com.example.splatter.processor.room.RoomWall
import com.example.splatter.processor.room.Vec2
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/** Confidence grade for Space measurements. Never a tape-measure claim. */
enum class SpaceConfidence(val label: String, val detail: String) {
    HIGH("High confidence", "Dense depth and full surfaces · check key sizes on site"),
    MEDIUM("Medium confidence", "Partial depth or surfaces · check key sizes on site"),
    LOW("Low confidence", "Sparse depth · treat sizes as rough estimates");

    companion object {
        fun fromScore(score: Int): SpaceConfidence = when {
            score >= 70 -> HIGH
            score >= 40 -> MEDIUM
            else -> LOW
        }

        fun parse(text: String?): SpaceConfidence =
            entries.firstOrNull { it.name.equals(text, ignoreCase = true) } ?: LOW
    }
}

/** One measured room or outdoor area section. */
data class SpaceRoom(
    val id: Int,
    val name: String,
    val areaM2: Float,
    val perimeterM: Float,
    val widthM: Float,
    val depthM: Float,
    val heightM: Float,
    val volumeM3: Float,
    val centerX: Float,
    val centerZ: Float,
    val floorY: Float,
    val outline: List<Vec2>,
    val walls: List<RoomWall>
)

/** An opening between two room sections, found where floor labels touch. */
data class SpaceDoorway(
    val id: Int,
    val roomA: Int,
    val roomB: Int,
    val x: Float,
    val z: Float,
    val widthM: Float
)

/**
 * Measured site layout for a Space capture. Persisted as `space_layout.txt`
 * and loaded without rebuilding the meshes.
 */
data class SpaceLayout(
    val rooms: List<SpaceRoom>,
    val doorways: List<SpaceDoorway>,
    val totalAreaM2: Float,
    val totalVolumeM3: Float,
    val footprintAreaM2: Float,
    val ceilingHeightM: Float,
    val hasCeiling: Boolean,
    val floorY: Float,
    val ceilingY: Float,
    val confidence: SpaceConfidence = SpaceConfidence.MEDIUM,
    val usedPlaneFloor: Boolean = false,
    /** Segmentation algorithm version that produced this layout. 0 means legacy. */
    val segmentationVersion: Int = 0
) {
    val isUsable: Boolean get() = rooms.isNotEmpty() && totalAreaM2 > 0.05f

    fun bounds(): PlanBounds? {
        var minX = Float.MAX_VALUE
        var minZ = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxZ = -Float.MAX_VALUE
        for (room in rooms) {
            for (p in room.outline) {
                if (p.x < minX) minX = p.x
                if (p.x > maxX) maxX = p.x
                if (p.z < minZ) minZ = p.z
                if (p.z > maxZ) maxZ = p.z
            }
        }
        if (minX > maxX || minZ > maxZ) return null
        return PlanBounds(minX, minZ, maxX, maxZ)
    }

    fun doorwaysForRoom(roomId: Int): List<SpaceDoorway> =
        doorways.filter { it.roomA == roomId || it.roomB == roomId }

    fun totalWallLengthM(): Float = rooms.sumOf { room ->
        val openings = doorwaysForRoom(room.id).sumOf { doorway ->
            if (doorway.roomA == doorway.roomB) 0.0 else (doorway.widthM * 0.5f).toDouble()
        }
        (room.perimeterM - openings.toFloat()).coerceAtLeast(0f).toDouble()
    }.toFloat()

    fun toText(): String = buildString {
        appendLine(TEXT_VERSION)
        appendLine("segmentationVersion=$segmentationVersion")
        appendLine("floorY=${fmt(floorY, 4)}")
        appendLine("ceilingY=${fmt(ceilingY, 4)}")
        appendLine("height=${fmt(ceilingHeightM, 4)}")
        appendLine("hasCeiling=${if (hasCeiling) 1 else 0}")
        appendLine("totalArea=${fmt(totalAreaM2, 4)}")
        appendLine("totalVolume=${fmt(totalVolumeM3, 4)}")
        appendLine("footprintArea=${fmt(footprintAreaM2, 4)}")
        appendLine("confidence=${confidence.name}")
        appendLine("usedPlaneFloor=${if (usedPlaneFloor) 1 else 0}")
        for (door in doorways) {
            appendLine(
                "door=${door.id},${door.roomA},${door.roomB}," +
                    "${fmt(door.x, 4)},${fmt(door.z, 4)},${fmt(door.widthM, 4)}"
            )
        }
        for (room in rooms) {
            appendLine(
                "room=${room.id}|${sanitize(room.name)}|${fmt(room.areaM2, 4)}|" +
                    "${fmt(room.perimeterM, 4)}|${fmt(room.widthM, 4)}|${fmt(room.depthM, 4)}|" +
                    "${fmt(room.heightM, 4)}|${fmt(room.volumeM3, 4)}|" +
                    "${fmt(room.centerX, 4)}|${fmt(room.centerZ, 4)}|${fmt(room.floorY, 4)}"
            )
            appendLine(
                "outline=${room.id}|" +
                    room.outline.joinToString(";") { "${fmt(it.x, 4)},${fmt(it.z, 4)}" }
            )
            for (wall in room.walls) {
                appendLine(
                    "wall=${room.id}|${fmt(wall.x1, 4)},${fmt(wall.z1, 4)}," +
                        "${fmt(wall.x2, 4)},${fmt(wall.z2, 4)},${fmt(wall.heightM, 4)}," +
                        if (wall.fromPlane) "1" else "0"
                )
            }
        }
    }

    /**
     * Blueprint-style plan of the whole Space with room fills, outlines,
     * doorway markers, room names, areas, total area, volume and ceiling.
     */
    fun toSvg(title: String): String {
        val b = bounds() ?: return ""
        val padM = 0.8f
        val worldW = b.width + padM * 2f
        val worldD = b.depth + padM * 2f
        val scale = 760f / max(worldW, worldD).coerceAtLeast(0.5f)
        val margin = 70f
        val mapW = worldW * scale
        val mapD = worldD * scale
        val svgW = (mapW + margin * 2f).coerceAtLeast(680f)
        val mapTop = 144f
        val svgH = mapTop + mapD + 112f

        fun sx(x: Float): Float = margin + (x - b.minX + padM) * scale
        fun sz(z: Float): Float = mapTop + (z - b.minZ + padM) * scale
        val fills = listOf("#DDF6EE", "#E4ECFF", "#FFF0D8", "#F1E4FF", "#E2F4FF", "#FFE6E6")

        return buildString {
            appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            appendLine(
                """<svg xmlns="http://www.w3.org/2000/svg" width="${fmt(svgW, 0)}" height="${fmt(svgH, 0)}" """ +
                    """viewBox="0 0 ${fmt(svgW, 0)} ${fmt(svgH, 0)}">"""
            )
            appendLine("""<rect width="100%" height="100%" fill="#F6F8FB"/>""")
            appendLine(
                """<text x="$margin" y="50" font-family="Arial, Helvetica, sans-serif" font-size="27" """ +
                    """font-weight="700" fill="#10141C">${escapeXml(title)}</text>"""
            )
            appendLine(
                """<text x="$margin" y="78" font-family="Arial, Helvetica, sans-serif" font-size="15" """ +
                    """fill="#4A5364">${rooms.size} ${if (rooms.size == 1) "room" else "rooms"}  ·  """ +
                    """${fmt(totalAreaM2, 1)} m² floor  ·  ${if (totalVolumeM3 > 0f) fmt(totalVolumeM3, 1) + " m³" else "volume not measured"}  ·  """ +
                    """${fmt(ceilingHeightM, 2)} m height  ·  ${doorways.size} openings</text>"""
            )
            appendLine(
                """<text x="$margin" y="100" font-family="Arial, Helvetica, sans-serif" font-size="12" """ +
                    """fill="#6A7385">${escapeXml(confidence.label)} · depth-based on-device estimate · check key sizes on site</text>"""
            )

            // 1 m grid.
            appendLine("""<g stroke="#DFE5EE" stroke-width="1">""")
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

            for ((index, room) in rooms.withIndex()) {
                if (room.outline.size < 3) continue
                val pts = room.outline.joinToString(" ") { "${fmt(sx(it.x), 2)},${fmt(sz(it.z), 2)}" }
                val fill = fills[index % fills.size]
                appendLine("""<polygon points="$pts" fill="$fill" stroke="#10141C" stroke-width="3" stroke-linejoin="round"/>""")
            }
            for (room in rooms) {
                if (room.outline.size < 3) continue
                val cx = sx(room.centerX)
                val cz = sz(room.centerZ)
                appendLine(
                    """<text x="${fmt(cx, 2)}" y="${fmt(cz - 4, 2)}" text-anchor="middle" """ +
                        """font-family="Arial, Helvetica, sans-serif" font-size="14" font-weight="700" fill="#10141C">""" +
                        """${escapeXml(room.name)}</text>"""
                )
                appendLine(
                    """<text x="${fmt(cx, 2)}" y="${fmt(cz + 12, 2)}" text-anchor="middle" """ +
                        """font-family="Arial, Helvetica, sans-serif" font-size="11" fill="#4A5364">""" +
                        """${fmt(room.areaM2, 1)} m² · ${fmt(room.widthM, 2)} × ${fmt(room.depthM, 2)} m</text>"""
                )
            }
            for (door in doorways) {
                val x = sx(door.x)
                val z = sz(door.z)
                val r = 7f
                appendLine("""<circle cx="${fmt(x, 2)}" cy="${fmt(z, 2)}" r="${fmt(r, 1)}" fill="#F5A524" stroke="#10141C" stroke-width="1.5"/>""")
                appendLine(
                    """<text x="${fmt(x + 11, 2)}" y="${fmt(z + 4, 2)}" font-family="Arial, Helvetica, sans-serif" """ +
                        """font-size="10" fill="#8A5A00">opening ${fmt(door.widthM, 2)} m</text>"""
                )
            }

            // Overall width and depth.
            val dimY = mapTop + mapD + 36f
            appendLine("""<line x1="${fmt(sx(b.minX), 2)}" y1="${fmt(dimY, 2)}" x2="${fmt(sx(b.maxX), 2)}" y2="${fmt(dimY, 2)}" stroke="#4A5364" stroke-width="1.2"/>""")
            appendLine(
                """<text x="${fmt((sx(b.minX) + sx(b.maxX)) / 2, 2)}" y="${fmt(dimY + 20, 2)}" text-anchor="middle" """ +
                    """font-family="Arial, Helvetica, sans-serif" font-size="13" fill="#10141C">${fmt(b.width, 2)} m</text>"""
            )
            val dimX = sx(b.maxX) + 34f
            appendLine("""<line x1="${fmt(dimX, 2)}" y1="${fmt(sz(b.minZ), 2)}" x2="${fmt(dimX, 2)}" y2="${fmt(sz(b.maxZ), 2)}" stroke="#4A5364" stroke-width="1.2"/>""")
            appendLine(
                """<text x="${fmt(dimX + 16, 2)}" y="${fmt((sz(b.minZ) + sz(b.maxZ)) / 2, 2)}" text-anchor="middle" """ +
                    """font-family="Arial, Helvetica, sans-serif" font-size="13" fill="#10141C" """ +
                    """transform="rotate(90 ${fmt(dimX + 16, 2)} ${fmt((sz(b.minZ) + sz(b.maxZ)) / 2, 2)})">${fmt(b.depth, 2)} m</text>"""
            )
            appendLine("</svg>")
        }
    }

    companion object {
        const val TEXT_VERSION = "space_layout_v2"
        const val FILENAME = "space_layout.txt"
        const val SVG_FILENAME = "space_plan.svg"

        /**
         * Bump this when room segmentation changes. Saved layouts with an
         * older version are regenerated from the saved mesh without rebuilding
         * the mesh or texture atlas.
         */
        const val SEGMENTATION_VERSION = 2

        fun fromText(text: String): SpaceLayout? {
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) return null
            val header = lines.first()
            if (!header.startsWith("space_layout")) return null
            var floorY = 0f
            var ceilingY = 2.4f
            var height = 2.4f
            var hasCeiling = false
            var totalArea = 0f
            var totalVolume = 0f
            var footprintArea = 0f
            var confidence = SpaceConfidence.MEDIUM
            var usedPlaneFloor = false
            var segmentationVersion = 0

            val doorways = ArrayList<SpaceDoorway>()
            data class RoomRow(
                val id: Int, val name: String, val area: Float, val perimeter: Float,
                val width: Float, val depth: Float, val height: Float, val volume: Float,
                val cx: Float, val cz: Float, val floorY: Float
            )
            data class WallRow(val roomId: Int, val wall: RoomWall)

            val roomRows = HashMap<Int, RoomRow>()
            val outlines = HashMap<Int, List<Vec2>>()
            val walls = HashMap<Int, MutableList<RoomWall>>()

            for (line in lines.drop(1)) {
                val eq = line.indexOf('=')
                if (eq <= 0) continue
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                when (key) {
                    "segmentationVersion" -> value.toIntOrNull()?.let { segmentationVersion = it }
                    "floorY" -> value.toFloatOrNull()?.let { floorY = it }
                    "ceilingY" -> value.toFloatOrNull()?.let { ceilingY = it }
                    "height" -> value.toFloatOrNull()?.let { height = it }
                    "hasCeiling" -> hasCeiling = value == "1" || value.equals("true", true)
                    "totalArea" -> value.toFloatOrNull()?.let { totalArea = it }
                    "totalVolume" -> value.toFloatOrNull()?.let { totalVolume = it }
                    "footprintArea" -> value.toFloatOrNull()?.let { footprintArea = it }
                    "confidence" -> confidence = SpaceConfidence.parse(value)
                    "usedPlaneFloor" -> usedPlaneFloor = value == "1" || value.equals("true", true)
                    "door" -> {
                        val p = value.split(",")
                        if (p.size >= 6) {
                            val id = p[0].trim().toIntOrNull() ?: continue
                            val a = p[1].trim().toIntOrNull() ?: continue
                            val b = p[2].trim().toIntOrNull() ?: continue
                            val x = p[3].trim().toFloatOrNull() ?: continue
                            val z = p[4].trim().toFloatOrNull() ?: continue
                            val w = p[5].trim().toFloatOrNull() ?: continue
                            doorways.add(SpaceDoorway(id, a, b, x, z, w))
                        }
                    }
                    "room" -> {
                        val p = value.split("|")
                        if (p.size >= 11) {
                            val id = p[0].trim().toIntOrNull() ?: continue
                            val row = RoomRow(
                                id = id,
                                name = p[1].trim(),
                                area = p[2].trim().toFloatOrNull() ?: continue,
                                perimeter = p[3].trim().toFloatOrNull() ?: 0f,
                                width = p[4].trim().toFloatOrNull() ?: 0f,
                                depth = p[5].trim().toFloatOrNull() ?: 0f,
                                height = p[6].trim().toFloatOrNull() ?: height,
                                volume = p[7].trim().toFloatOrNull() ?: 0f,
                                cx = p[8].trim().toFloatOrNull() ?: 0f,
                                cz = p[9].trim().toFloatOrNull() ?: 0f,
                                floorY = p[10].trim().toFloatOrNull() ?: floorY
                            )
                            roomRows[id] = row
                        }
                    }
                    "outline" -> {
                        val bar = value.indexOf('|')
                        if (bar <= 0) continue
                        val id = value.substring(0, bar).trim().toIntOrNull() ?: continue
                        val pts = ArrayList<Vec2>()
                        for (pair in value.substring(bar + 1).split(";")) {
                            val xy = pair.split(",")
                            if (xy.size < 2) continue
                            val x = xy[0].trim().toFloatOrNull() ?: continue
                            val z = xy[1].trim().toFloatOrNull() ?: continue
                            pts.add(Vec2(x, z))
                        }
                        if (pts.size >= 3) outlines[id] = pts
                    }
                    "wall" -> {
                        val bar = value.indexOf('|')
                        if (bar <= 0) continue
                        val id = value.substring(0, bar).trim().toIntOrNull() ?: continue
                        val p = value.substring(bar + 1).split(",")
                        if (p.size < 6) continue
                        val x1 = p[0].trim().toFloatOrNull() ?: continue
                        val z1 = p[1].trim().toFloatOrNull() ?: continue
                        val x2 = p[2].trim().toFloatOrNull() ?: continue
                        val z2 = p[3].trim().toFloatOrNull() ?: continue
                        val wallH = p[4].trim().toFloatOrNull() ?: height
                        val fromPlane = p[5].trim() == "1"
                        walls.getOrPut(id) { ArrayList() }
                            .add(RoomWall(x1, z1, x2, z2, wallH, fromPlane))
                    }
                }
            }
            if (roomRows.isEmpty()) return null
            val rooms = roomRows.values.sortedBy { it.id }.map { row ->
                SpaceRoom(
                    id = row.id,
                    name = row.name.ifBlank { "Room ${row.id}" },
                    areaM2 = row.area,
                    perimeterM = row.perimeter,
                    widthM = row.width,
                    depthM = row.depth,
                    heightM = row.height,
                    volumeM3 = row.volume,
                    centerX = row.cx,
                    centerZ = row.cz,
                    floorY = row.floorY,
                    outline = outlines[row.id] ?: emptyList(),
                    walls = walls[row.id] ?: emptyList()
                )
            }
            return SpaceLayout(
                rooms = rooms,
                doorways = doorways.sortedBy { it.id },
                totalAreaM2 = totalArea,
                totalVolumeM3 = totalVolume,
                footprintAreaM2 = footprintArea,
                ceilingHeightM = height,
                hasCeiling = hasCeiling,
                floorY = floorY,
                ceilingY = ceilingY,
                confidence = confidence,
                usedPlaneFloor = usedPlaneFloor,
                segmentationVersion = segmentationVersion
            )
        }

        private fun sanitize(name: String): String =
            name.replace('|', '-').replace('\n', ' ').replace('\r', ' ').trim()

        private fun fmt(value: Float, decimals: Int): String =
            String.format(Locale.US, "%.${decimals.coerceIn(0, 6)}f", value)

        private fun escapeXml(value: String): String = value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }
}
