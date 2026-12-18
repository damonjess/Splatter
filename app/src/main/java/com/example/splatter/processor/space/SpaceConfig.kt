package com.example.splatter.processor.space

import com.example.splatter.model.SpaceScanType

/** Shared Space budgets so fusion, atlas baking and the viewer agree. */
object SpaceLimits {
    const val MAX_TRIANGLES = 1_000_000
    const val MAX_ATLAS_SIZE = 2048
}

/**
 * Tuning for one Space scan type. These limits keep a large multi-room capture
 * inside phone memory while single-room scans keep finer geometry.
 */
data class SpaceConfig(
    val type: SpaceScanType,
    val minDepthMeters: Float,
    val maxDepthMeters: Float,
    /** Voxel size for sparse TSDF fusion and Marching Tetrahedra extraction. */
    val voxelSizeMeters: Float,
    val maxTriangles: Int,
    val maxGeometryFrames: Int,
    val maxColorViews: Int,
    /** A new geometry keyframe is needed after this much camera travel. */
    val keyframeTranslationM: Float,
    /** ... or after this much camera rotation. */
    val keyframeRotationDeg: Float,
    val confidenceThreshold: Int,
    val smoothingIterations: Int,
    val smoothingAlpha: Float,
    val minComponentTriangles: Int,
    val segmentRooms: Boolean,
    val requireCeiling: Boolean,
    val ceilingOptionalHint: Boolean,
    /** Grid cell size and minimum area for the live "ready" hint. */
    val liveGridCellM: Float,
    val minReadyAreaM2: Float,
    val captureIntervalMs: Long,
    val liveTrackIntervalMs: Long,
    val maxRooms: Int,
    val atlasMaxSize: Int
) {
    val isOutdoor: Boolean get() = type == SpaceScanType.OUTDOOR
    val ceilingEnabledForCoverage: Boolean get() = !isOutdoor
}

object SpaceConfigs {
    fun forType(type: SpaceScanType): SpaceConfig = when (type) {
        SpaceScanType.SPACE -> SpaceConfig(
            type = type,
            minDepthMeters = 0.30f,
            maxDepthMeters = 7.0f,
            voxelSizeMeters = 0.050f,
            maxTriangles = 700_000,
            maxGeometryFrames = 650,
            maxColorViews = 340,
            keyframeTranslationM = 0.14f,
            keyframeRotationDeg = 12f,
            confidenceThreshold = 25,
            smoothingIterations = 1,
            smoothingAlpha = 0.35f,
            minComponentTriangles = 24,
            segmentRooms = true,
            requireCeiling = false,
            ceilingOptionalHint = true,
            liveGridCellM = 0.12f,
            minReadyAreaM2 = 3.5f,
            captureIntervalMs = 160L,
            liveTrackIntervalMs = 220L,
            maxRooms = 8,
            atlasMaxSize = SpaceLimits.MAX_ATLAS_SIZE
        )

        SpaceScanType.ROOM -> SpaceConfig(
            type = type,
            minDepthMeters = 0.30f,
            maxDepthMeters = 6.0f,
            voxelSizeMeters = 0.050f,
            maxTriangles = 800_000,
            maxGeometryFrames = 540,
            maxColorViews = 320,
            keyframeTranslationM = 0.11f,
            keyframeRotationDeg = 9f,
            confidenceThreshold = 25,
            smoothingIterations = 1,
            smoothingAlpha = 0.35f,
            minComponentTriangles = 24,
            segmentRooms = false,
            requireCeiling = true,
            ceilingOptionalHint = false,
            liveGridCellM = 0.12f,
            minReadyAreaM2 = 3.0f,
            captureIntervalMs = 150L,
            liveTrackIntervalMs = 200L,
            maxRooms = 1,
            atlasMaxSize = SpaceLimits.MAX_ATLAS_SIZE
        )

        SpaceScanType.MULTI_ROOM -> SpaceConfig(
            type = type,
            minDepthMeters = 0.30f,
            maxDepthMeters = 7.0f,
            voxelSizeMeters = 0.060f,
            maxTriangles = SpaceLimits.MAX_TRIANGLES,
            maxGeometryFrames = 900,
            maxColorViews = 440,
            keyframeTranslationM = 0.17f,
            keyframeRotationDeg = 13f,
            confidenceThreshold = 25,
            smoothingIterations = 1,
            smoothingAlpha = 0.38f,
            minComponentTriangles = 28,
            segmentRooms = true,
            requireCeiling = false,
            ceilingOptionalHint = false,
            liveGridCellM = 0.12f,
            minReadyAreaM2 = 5.0f,
            captureIntervalMs = 180L,
            liveTrackIntervalMs = 240L,
            maxRooms = 8,
            atlasMaxSize = SpaceLimits.MAX_ATLAS_SIZE
        )

        SpaceScanType.OUTDOOR -> SpaceConfig(
            type = type,
            minDepthMeters = 0.40f,
            maxDepthMeters = 8.0f,
            voxelSizeMeters = 0.060f,
            maxTriangles = SpaceLimits.MAX_TRIANGLES,
            maxGeometryFrames = 820,
            maxColorViews = 400,
            keyframeTranslationM = 0.20f,
            keyframeRotationDeg = 14f,
            confidenceThreshold = 20,
            smoothingIterations = 1,
            smoothingAlpha = 0.40f,
            minComponentTriangles = 32,
            segmentRooms = true,
            requireCeiling = false,
            ceilingOptionalHint = false,
            liveGridCellM = 0.14f,
            minReadyAreaM2 = 5.0f,
            captureIntervalMs = 200L,
            liveTrackIntervalMs = 260L,
            maxRooms = 6,
            atlasMaxSize = SpaceLimits.MAX_ATLAS_SIZE
        )
    }
}
