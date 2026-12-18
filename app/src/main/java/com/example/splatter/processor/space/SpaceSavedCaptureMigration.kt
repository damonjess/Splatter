package com.example.splatter.processor.space

import com.example.splatter.model.SpaceScanType
import com.example.splatter.processor.mesh.MeshIo
import com.example.splatter.processor.mesh.TriangleMesh
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Safely upgrades saved Space captures whose room layout was produced by an
 * older segmentation algorithm.
 *
 * Only the derived layout files (`space_layout.txt`, `space_plan.svg`) and
 * summary metadata (`space_meta.txt`) are rewritten. Camera frames, depth,
 * confidence, mesh and texture outputs are read-only inputs. A stale layout is
 * rebuilt with [SpaceLayoutBuilder] from the saved `model_mesh.ply`, so the
 * mesh and photo atlas are never rebuilt or rebaked.
 *
 * Writes use temporary files in the capture folder and atomic replacement.
 * The original files are restored if any replacement fails.
 */
object SpaceSavedCaptureMigration {
    private const val TITLE_FILENAME = "title.txt"
    private const val DEFAULT_PLAN_TITLE = "Space plan"
    private const val UV_FILENAME = SpaceUvStore.FILENAME

    private val tempCounter = AtomicLong()
    private val migrationLock = Any()

    enum class Status {
        UP_TO_DATE,
        MIGRATED,
        FAILED
    }

    data class Result(
        val status: Status,
        val metadata: SpaceMetadata?,
        val layout: SpaceLayout?,
        val reason: String
    )

    internal interface Hooks {
        fun readMesh(file: File): TriangleMesh?
        fun buildLayout(
            mesh: TriangleMesh,
            scanType: SpaceScanType,
            floorYHint: Float?,
            ceilingYHint: Float?,
            coveragePercent: Int,
            depthConfidencePercent: Int
        ): SpaceLayout?

        fun replaceFile(source: File, target: File): Boolean =
            replaceFileAtomically(source, target)
    }

    private val defaultHooks = object : Hooks {
        override fun readMesh(file: File): TriangleMesh? {
            if (!file.isFile) return null
            return try {
                FileInputStream(file).use { MeshIo.readPly(it) }
            } catch (_: Exception) {
                null
            }
        }

        override fun buildLayout(
            mesh: TriangleMesh,
            scanType: SpaceScanType,
            floorYHint: Float?,
            ceilingYHint: Float?,
            coveragePercent: Int,
            depthConfidencePercent: Int
        ): SpaceLayout? = SpaceLayoutBuilder.build(
            mesh = mesh,
            config = SpaceConfigs.forType(scanType),
            floorYHint = floorYHint,
            ceilingYHint = ceilingYHint,
            coveragePercent = coveragePercent,
            depthConfidencePercent = depthConfidencePercent
        )
    }

    private data class OriginalFile(val existed: Boolean, val bytes: ByteArray?)

    /**
     * Migrates [datasetDir] when its saved layout or metadata is stale.
     * [meshOverride] may be the mesh already loaded by the viewer, which
     * avoids reading the saved PLY a second time.
     */
    fun migrate(datasetDir: File, meshOverride: TriangleMesh? = null): Result =
        migrateWithHooks(datasetDir, meshOverride, defaultHooks)

    internal fun migrateWithHooks(
        datasetDir: File,
        meshOverride: TriangleMesh? = null,
        hooks: Hooks
    ): Result = synchronized(migrationLock) {
        migrateLocked(datasetDir, meshOverride, hooks)
    }

    private fun migrateLocked(
        datasetDir: File,
        meshOverride: TriangleMesh?,
        hooks: Hooks
    ): Result {
        if (!datasetDir.isDirectory) {
            return Result(Status.FAILED, null, null, "missing_dataset_dir")
        }

        val layoutFile = File(datasetDir, SpaceLayout.FILENAME)
        val metaFile = File(datasetDir, SpaceMetadata.FILENAME)
        val existingLayout = readLayout(layoutFile)
        val existingMeta = loadMetadataForMigration(metaFile)

        val layoutRegenerationNeeded = existingLayout == null ||
            existingLayout.segmentationVersion < SpaceLayout.SEGMENTATION_VERSION ||
            !existingLayout.isUsable

        if (layoutRegenerationNeeded) {
            return regenerateLayoutAndMetadata(
                datasetDir = datasetDir,
                existingLayout = existingLayout,
                existingMeta = existingMeta,
                meshOverride = meshOverride,
                hooks = hooks
            )
        }

        val currentLayout = existingLayout!!
        val metadataNeedsWrite = existingMeta == null ||
            existingMeta.segmentationVersion < SpaceLayout.SEGMENTATION_VERSION ||
            !metadataMatchesLayout(existingMeta, currentLayout)
        if (!metadataNeedsWrite) {
            return Result(Status.UP_TO_DATE, existingMeta, currentLayout, "up_to_date")
        }

        val newMeta = buildMetadata(
            existing = existingMeta,
            layout = currentLayout,
            stats = SpaceCaptureStatsStore.load(datasetDir),
            datasetDir = datasetDir,
            meshVertexCount = null,
            meshTriangleCount = null
        )
        val metaBytes = newMeta.toText().toByteArray(Charsets.UTF_8)
        if (!commitWrites(listOf(metaFile to metaBytes), hooks)) {
            return Result(Status.FAILED, existingMeta, currentLayout, "write_failed")
        }
        return Result(Status.MIGRATED, newMeta, currentLayout, "metadata_repaired")
    }

    private fun regenerateLayoutAndMetadata(
        datasetDir: File,
        existingLayout: SpaceLayout?,
        existingMeta: SpaceMetadata?,
        meshOverride: TriangleMesh?,
        hooks: Hooks
    ): Result {
        val scanType = existingMeta?.scanType ?: SpaceConfigStore.load(datasetDir)
        val stats = SpaceCaptureStatsStore.load(datasetDir)
        val mesh = meshOverride ?: hooks.readMesh(File(datasetDir, SpaceReconstructor.PLY_FILENAME))
        if (mesh == null) {
            return Result(Status.FAILED, existingMeta, existingLayout, "mesh_unavailable")
        }

        val newLayout = try {
            hooks.buildLayout(
                mesh = mesh,
                scanType = scanType,
                floorYHint = stats?.floorY ?: existingLayout?.floorY,
                ceilingYHint = stats?.ceilingY ?: existingLayout?.ceilingY,
                coveragePercent = existingMeta?.coveragePercent ?: stats?.coveragePercent ?: 0,
                depthConfidencePercent = existingMeta?.depthConfidencePercent
                    ?: stats?.depthConfidencePercent ?: 0
            )
        } catch (_: Exception) {
            null
        }
        if (newLayout == null || !newLayout.isUsable) {
            return Result(Status.FAILED, existingMeta, existingLayout, "layout_regeneration_failed")
        }

        val versionedLayout = newLayout.copy(
            segmentationVersion = SpaceLayout.SEGMENTATION_VERSION
        )
        val newMeta = buildMetadata(
            existing = existingMeta,
            layout = versionedLayout,
            stats = stats,
            datasetDir = datasetDir,
            meshVertexCount = mesh.vertexCount,
            meshTriangleCount = mesh.triangleCount
        )

        val writes = ArrayList<Pair<File, ByteArray>>()
        writes.add(
            File(datasetDir, SpaceLayout.FILENAME) to
                versionedLayout.toText().toByteArray(Charsets.UTF_8)
        )
        writes.add(
            File(datasetDir, SpaceMetadata.FILENAME) to
                newMeta.toText().toByteArray(Charsets.UTF_8)
        )
        val svg = versionedLayout.toSvg(readTitle(datasetDir))
        if (svg.isNotEmpty()) {
            writes.add(
                File(datasetDir, SpaceLayout.SVG_FILENAME) to
                    svg.toByteArray(Charsets.UTF_8)
            )
        }
        if (!commitWrites(writes, hooks)) {
            return Result(Status.FAILED, existingMeta, existingLayout, "write_failed")
        }
        return Result(Status.MIGRATED, newMeta, versionedLayout, "layout_regenerated")
    }

    private fun metadataMatchesLayout(meta: SpaceMetadata, layout: SpaceLayout): Boolean =
        meta.roomCount == layout.rooms.size &&
            meta.doorwayCount == layout.doorways.size &&
            abs(meta.totalAreaM2 - layout.totalAreaM2) <= 0.01f &&
            abs(meta.totalVolumeM3 - layout.totalVolumeM3) <= 0.05f &&
            abs(meta.ceilingHeightM - layout.ceilingHeightM) <= 0.01f &&
            meta.confidence == layout.confidence

    private fun buildMetadata(
        existing: SpaceMetadata?,
        layout: SpaceLayout,
        stats: SpaceCaptureStats?,
        datasetDir: File,
        meshVertexCount: Int?,
        meshTriangleCount: Int?
    ): SpaceMetadata {
        val needsInferredCounts = existing == null || existing.vertexCount == 0 || existing.triangleCount == 0
        val plyCounts = if (needsInferredCounts) {
            readPlyCounts(File(datasetDir, SpaceReconstructor.PLY_FILENAME))
        } else null
        val inferredFrames = countFiles(datasetDir, "pose_", ".txt")
            .let { if (it > 0) it else countFiles(datasetDir, "rgb_", ".jpg") }
        val hasAtlas = File(datasetDir, SpaceReconstructor.TEXTURE_FILENAME).isFile &&
            File(datasetDir, UV_FILENAME).isFile
        val hasGlb = File(datasetDir, SpaceReconstructor.GLB_FILENAME)
            .let { it.isFile && it.length() > 0L }
        val hasObj = File(datasetDir, SpaceReconstructor.OBJ_FILENAME).isFile &&
            File(datasetDir, SpaceReconstructor.MTL_FILENAME).isFile

        return SpaceMetadata(
            scanType = existing?.scanType ?: SpaceConfigStore.load(datasetDir),
            durationMs = existing?.durationMs ?: stats?.durationMs ?: 0L,
            coveragePercent = existing?.coveragePercent ?: stats?.coveragePercent ?: 0,
            depthConfidencePercent = existing?.depthConfidencePercent
                ?: stats?.depthConfidencePercent ?: 0,
            geometryFrames = existing?.geometryFrames ?: 0,
            colorViews = existing?.colorViews ?: countFiles(datasetDir, "rgb_", ".jpg"),
            frameCount = existing?.frameCount ?: inferredFrames,
            triangleCount = existing?.triangleCount ?: meshTriangleCount ?: plyCounts?.second ?: 0,
            vertexCount = existing?.vertexCount ?: meshVertexCount ?: plyCounts?.first ?: 0,
            roomCount = layout.rooms.size,
            doorwayCount = layout.doorways.size,
            totalAreaM2 = layout.totalAreaM2,
            totalVolumeM3 = layout.totalVolumeM3,
            ceilingHeightM = layout.ceilingHeightM,
            confidence = layout.confidence,
            hasTextureAtlas = existing?.hasTextureAtlas ?: hasAtlas,
            hasTexturedGlb = existing?.hasTexturedGlb ?: hasGlb,
            hasTexturedObj = existing?.hasTexturedObj ?: hasObj,
            createdMs = existing?.createdMs ?: inferCreatedMs(datasetDir),
            segmentationVersion = SpaceLayout.SEGMENTATION_VERSION
        )
    }

    private fun readLayout(file: File): SpaceLayout? {
        if (!file.isFile) return null
        return try {
            SpaceLayout.fromText(file.readText())
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Treats a file with a valid header but missing or invalid fields as
     * corrupt, so migration rebuilds its metadata instead of preserving zeros.
     */
    private fun loadMetadataForMigration(file: File): SpaceMetadata? {
        if (!file.isFile) return null
        return try {
            val text = file.readText()
            val meta = SpaceMetadata.fromText(text) ?: return null
            val values = HashMap<String, String>()
            for (line in text.lineSequence()) {
                val trimmed = line.trim()
                val eq = trimmed.indexOf('=')
                if (eq > 0) values[trimmed.substring(0, eq).trim()] = trimmed.substring(eq + 1).trim()
            }
            val intKeys = listOf(
                "durationMs", "coverage", "depthConfidence", "geometryFrames",
                "colorViews", "frames", "triangles", "vertices", "rooms",
                "doorways", "createdMs"
            )
            val floatKeys = listOf("area", "volume", "height")
            val flagKeys = listOf("textureAtlas", "texturedGlb", "texturedObj")
            for (key in intKeys) {
                if (values[key]?.toLongOrNull() == null) return null
            }
            for (key in floatKeys) {
                if (values[key]?.toFloatOrNull() == null) return null
            }
            for (key in flagKeys) {
                if (values[key] != "0" && values[key] != "1") return null
            }
            if (values["scanType"].isNullOrBlank() || values["confidence"].isNullOrBlank()) return null
            meta
        } catch (_: Exception) {
            null
        }
    }

    private fun readTitle(datasetDir: File): String {
        val file = File(datasetDir, TITLE_FILENAME)
        if (!file.isFile) return DEFAULT_PLAN_TITLE
        return try {
            file.readText().trim().takeIf { it.isNotEmpty() } ?: DEFAULT_PLAN_TITLE
        } catch (_: Exception) {
            DEFAULT_PLAN_TITLE
        }
    }

    private fun inferCreatedMs(datasetDir: File): Long {
        val fromName = datasetDir.name.removePrefix("scan_").toLongOrNull()
        return if (fromName != null && fromName > 0L) fromName else datasetDir.lastModified()
    }

    private fun countFiles(dir: File, prefix: String, suffix: String): Int =
        dir.listFiles()?.count { it.isFile && it.name.startsWith(prefix) && it.name.endsWith(suffix) }
            ?: 0

    private fun readPlyCounts(file: File): Pair<Int, Int>? {
        if (!file.isFile) return null
        return try {
            val size = minOf(file.length(), 4096L).toInt()
            if (size <= 0) return null
            val header = ByteArray(size)
            FileInputStream(file).use { it.read(header) }
            val text = String(header, Charsets.US_ASCII)
            val vertices = Regex("element vertex (\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull()
                ?: return null
            val faces = Regex("element face (\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull()
                ?: return null
            vertices to faces
        } catch (_: Exception) {
            null
        }
    }

    private fun commitWrites(
        writes: List<Pair<File, ByteArray>>,
        hooks: Hooks
    ): Boolean {
        val prepared = ArrayList<Pair<File, File>>()
        val originals = HashMap<File, OriginalFile>()
        try {
            for ((target, bytes) in writes) {
                val original = if (target.exists()) {
                    val existingBytes = try {
                        target.readBytes()
                    } catch (_: Exception) {
                        return false
                    }
                    OriginalFile(true, existingBytes)
                } else {
                    OriginalFile(false, null)
                }
                originals[target] = original
                val temp = writeTempFile(target.parentFile, target, bytes) ?: return false
                prepared.add(temp to target)
            }

            val replaced = ArrayList<Pair<File, OriginalFile>>()
            for ((temp, target) in prepared) {
                val ok = try {
                    hooks.replaceFile(temp, target)
                } catch (_: Exception) {
                    false
                }
                if (!ok) {
                    for ((oldTarget, oldFile) in replaced.asReversed()) {
                        restoreOriginal(oldTarget, oldFile)
                    }
                    return false
                }
                replaced.add(target to originals.getValue(target))
            }
            return true
        } finally {
            for ((temp, _) in prepared) {
                if (temp.exists()) temp.delete()
            }
        }
    }

    private fun restoreOriginal(target: File, original: OriginalFile) {
        try {
            if (original.existed && original.bytes != null) {
                val temp = writeTempFile(target.parentFile, target, original.bytes)
                if (temp == null) return
                if (!replaceFileAtomically(temp, target)) temp.delete()
            } else if (target.exists()) {
                target.delete()
            }
        } catch (_: Exception) {
            // Best effort rollback; the original bytes were never discarded.
        }
    }

    private fun writeTempFile(parent: File?, target: File, bytes: ByteArray): File? {
        val dir = parent ?: return null
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val temp = File(
            dir,
            ".${target.name}.tmp-${System.nanoTime()}-${tempCounter.incrementAndGet()}"
        )
        return try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            temp
        } catch (_: Exception) {
            if (temp.exists()) temp.delete()
            null
        }
    }
}

/**
 * Moves [source] over [target] using an atomic rename when the file system
 * supports it. Falls back to a regular replace on file systems without atomic
 * move support.
 */
internal fun replaceFileAtomically(source: File, target: File): Boolean {
    if (!source.isFile) return false
    val sourcePath = source.toPath()
    val targetPath = target.toPath()
    return try {
        try {
            Files.move(
                sourcePath,
                targetPath,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
            true
        } catch (_: Exception) {
            try {
                Files.move(sourcePath, targetPath, StandardCopyOption.REPLACE_EXISTING)
                true
            } catch (_: Exception) {
                false
            }
        }
    } catch (_: Exception) {
        false
    }
}
