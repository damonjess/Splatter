package com.example.splatter.processor.space

import com.example.splatter.model.SpaceScanType
import java.io.File
import java.util.Locale

/**
 * Saved Space capture summary. Written to `space_meta.txt` after processing so
 * the gallery and viewer can show duration, type, rooms, area, confidence and
 * reconstruction statistics without re-running anything.
 */
data class SpaceMetadata(
    val scanType: SpaceScanType = SpaceScanType.SPACE,
    val durationMs: Long = 0L,
    val coveragePercent: Int = 0,
    val depthConfidencePercent: Int = 0,
    val geometryFrames: Int = 0,
    val colorViews: Int = 0,
    val frameCount: Int = 0,
    val triangleCount: Int = 0,
    val vertexCount: Int = 0,
    val roomCount: Int = 0,
    val doorwayCount: Int = 0,
    val totalAreaM2: Float = 0f,
    val totalVolumeM3: Float = 0f,
    val ceilingHeightM: Float = 0f,
    val confidence: SpaceConfidence = SpaceConfidence.LOW,
    val hasTextureAtlas: Boolean = false,
    val hasTexturedGlb: Boolean = false,
    val hasTexturedObj: Boolean = false,
    val createdMs: Long = 0L,
    /** Segmentation algorithm version that produced the saved room layout. */
    val segmentationVersion: Int = 0
) {
    fun toText(): String = buildString {
        appendLine(TEXT_VERSION)
        appendLine("segmentationVersion=$segmentationVersion")
        appendLine("scanType=${scanType.id}")
        appendLine("durationMs=$durationMs")
        appendLine("coverage=$coveragePercent")
        appendLine("depthConfidence=$depthConfidencePercent")
        appendLine("geometryFrames=$geometryFrames")
        appendLine("colorViews=$colorViews")
        appendLine("frames=$frameCount")
        appendLine("triangles=$triangleCount")
        appendLine("vertices=$vertexCount")
        appendLine("rooms=$roomCount")
        appendLine("doorways=$doorwayCount")
        appendLine("area=${fmt(totalAreaM2)}")
        appendLine("volume=${fmt(totalVolumeM3)}")
        appendLine("height=${fmt(ceilingHeightM)}")
        appendLine("confidence=${confidence.name}")
        appendLine("textureAtlas=${if (hasTextureAtlas) 1 else 0}")
        appendLine("texturedGlb=${if (hasTexturedGlb) 1 else 0}")
        appendLine("texturedObj=${if (hasTexturedObj) 1 else 0}")
        appendLine("createdMs=$createdMs")
    }

    fun summaryLine(): String {
        val parts = ArrayList<String>()
        parts.add(scanType.displayName)
        if (roomCount > 0) parts.add("$roomCount ${if (roomCount == 1) "room" else "rooms"}")
        if (totalAreaM2 > 0f) parts.add("%.1f m²".format(Locale.US, totalAreaM2))
        if (durationMs > 0) parts.add(formatDuration(durationMs))
        return parts.joinToString(" · ")
    }

    companion object {
        const val TEXT_VERSION = "space_meta_v2"
        const val FILENAME = "space_meta.txt"
        const val CONFIG_FILENAME = "space_config.txt"

        fun formatDuration(ms: Long): String {
            val totalSec = (ms / 1000L).coerceAtLeast(0L)
            val min = totalSec / 60
            val sec = totalSec % 60
            return if (min > 0) "%d:%02d".format(Locale.US, min, sec) else "%ds".format(Locale.US, sec)
        }

        fun fromText(text: String): SpaceMetadata? {
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty() || !lines.first().startsWith("space_meta")) return null
            val map = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val eq = line.indexOf('=')
                if (eq > 0) map[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
            }
            return SpaceMetadata(
                scanType = SpaceScanType.fromId(map["scanType"]),
                durationMs = map["durationMs"]?.toLongOrNull() ?: 0L,
                coveragePercent = map["coverage"]?.toIntOrNull() ?: 0,
                depthConfidencePercent = map["depthConfidence"]?.toIntOrNull() ?: 0,
                geometryFrames = map["geometryFrames"]?.toIntOrNull() ?: 0,
                colorViews = map["colorViews"]?.toIntOrNull() ?: 0,
                frameCount = map["frames"]?.toIntOrNull() ?: 0,
                triangleCount = map["triangles"]?.toIntOrNull() ?: 0,
                vertexCount = map["vertices"]?.toIntOrNull() ?: 0,
                roomCount = map["rooms"]?.toIntOrNull() ?: 0,
                doorwayCount = map["doorways"]?.toIntOrNull() ?: 0,
                totalAreaM2 = map["area"]?.toFloatOrNull() ?: 0f,
                totalVolumeM3 = map["volume"]?.toFloatOrNull() ?: 0f,
                ceilingHeightM = map["height"]?.toFloatOrNull() ?: 0f,
                confidence = SpaceConfidence.parse(map["confidence"]),
                hasTextureAtlas = map["textureAtlas"] == "1",
                hasTexturedGlb = map["texturedGlb"] == "1",
                hasTexturedObj = map["texturedObj"] == "1",
                createdMs = map["createdMs"]?.toLongOrNull() ?: 0L,
                segmentationVersion = map["segmentationVersion"]?.toIntOrNull() ?: 0
            )
        }

        fun load(file: File): SpaceMetadata? {
            if (!file.isFile) return null
            return try {
                fromText(file.readText())
            } catch (_: Exception) {
                null
            }
        }

        fun save(file: File, metadata: SpaceMetadata) {
            file.parentFile?.mkdirs()
            file.writeText(metadata.toText())
        }

        private fun fmt(value: Float): String =
            String.format(Locale.US, "%.4f", value)
    }
}

/**
 * Live statistics saved during a Space capture. The reconstruction pipeline
 * uses coverage, depth confidence and floor/ceiling hints for layout
 * confidence; the viewer shows the saved values without re-scanning.
 */
data class SpaceCaptureStats(
    val coveragePercent: Int = 0,
    val depthConfidencePercent: Int = 0,
    val floorY: Float? = null,
    val ceilingY: Float? = null,
    val floorAreaM2: Float = 0f,
    val roomName: String = "",
    val durationMs: Long = 0L
)

object SpaceCaptureStatsStore {
    const val FILENAME = "space_capture.txt"

    fun save(datasetDir: File, stats: SpaceCaptureStats) {
        try {
            val text = buildString {
                appendLine("space_capture_v1")
                appendLine("coverage=${stats.coveragePercent.coerceIn(0, 100)}")
                appendLine("depthConfidence=${stats.depthConfidencePercent.coerceIn(0, 100)}")
                if (stats.floorY != null && stats.floorY.isFinite()) {
                    appendLine("floorY=${String.format(Locale.US, "%.4f", stats.floorY)}")
                }
                if (stats.ceilingY != null && stats.ceilingY.isFinite()) {
                    appendLine("ceilingY=${String.format(Locale.US, "%.4f", stats.ceilingY)}")
                }
                appendLine("floorArea=${String.format(Locale.US, "%.3f", stats.floorAreaM2)}")
                appendLine("durationMs=${stats.durationMs}")
                appendLine("roomName=${stats.roomName.replace('\n', ' ').replace('\r', ' ').trim()}")
            }
            File(datasetDir, FILENAME).writeText(text)
        } catch (_: Exception) {
        }
    }

    fun load(datasetDir: File): SpaceCaptureStats? {
        val file = File(datasetDir, FILENAME)
        if (!file.isFile) return null
        return try {
            val map = HashMap<String, String>()
            for (line in file.readLines()) {
                val eq = line.indexOf('=')
                if (eq > 0) map[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
            }
            SpaceCaptureStats(
                coveragePercent = map["coverage"]?.toIntOrNull() ?: 0,
                depthConfidencePercent = map["depthConfidence"]?.toIntOrNull() ?: 0,
                floorY = map["floorY"]?.toFloatOrNull(),
                ceilingY = map["ceilingY"]?.toFloatOrNull(),
                floorAreaM2 = map["floorArea"]?.toFloatOrNull() ?: 0f,
                roomName = map["roomName"] ?: "",
                durationMs = map["durationMs"]?.toLongOrNull() ?: 0L
            )
        } catch (_: Exception) {
            null
        }
    }
}

/** Saves / loads the chosen Space scan type with the capture. */
object SpaceConfigStore {
    fun save(datasetDir: File, type: SpaceScanType) {
        try {
            File(datasetDir, SpaceMetadata.CONFIG_FILENAME).writeText("scanType=${type.id}\n")
        } catch (_: Exception) {
        }
    }

    fun load(datasetDir: File): SpaceScanType {
        val file = File(datasetDir, SpaceMetadata.CONFIG_FILENAME)
        if (!file.isFile) return SpaceScanType.SPACE
        return try {
            val line = file.readLines().firstOrNull { it.trim().startsWith("scanType=") }
            SpaceScanType.fromId(line?.substringAfter("=")?.trim())
        } catch (_: Exception) {
            SpaceScanType.SPACE
        }
    }
}
