package com.example.splatter.util

import com.example.splatter.model.CoverageCell
import com.example.splatter.model.ScanMode
import com.example.splatter.model.ScanQualityState
import com.google.ar.core.TrackingState

object ScanQualityEvaluator {

    fun evaluateLive(
        trackingState: TrackingState,
        motionMetersPerFrame: Float,
        distanceMeters: Float,
        depthCoveragePercent: Int,
        brightness: Float,
        frameCount: Int,
        elapsedRecordingMs: Long,
        scanMode: ScanMode,
        storageLow: Boolean,
        previouslyScannedAreaDetected: Boolean
    ): ScanQualityState {
        val warnings = mutableListOf<String>()
        val requiresDepth = scanMode == ScanMode.OBJECT || scanMode == ScanMode.ROOM ||
            scanMode == ScanMode.PHOTO || scanMode == ScanMode.SPACE
        val isTooClose = requiresDepth && distanceMeters > 0f && distanceMeters < scanMode.minDepthMeters * 1.10f
        val isTooFar = requiresDepth && distanceMeters > 0f && distanceMeters > scanMode.maxDepthMeters * 0.82f

        val trackingText = when (trackingState) {
            TrackingState.TRACKING -> {
                if ((requiresDepth && depthCoveragePercent < 22) || motionMetersPerFrame > 0.25f) "Limited"
                else if (isTooFar || isTooClose) "Limited"
                else "Good"
            }
            TrackingState.PAUSED -> "Searching"
            TrackingState.STOPPED -> "Lost"
        }

        if (trackingState != TrackingState.TRACKING) {
            warnings += "Tracking lost"
        }

        if (motionMetersPerFrame > 0.30f) {
            warnings += "Moving too quickly"
        }

        if (isTooFar) {
            warnings += "Too far from the subject"
        }

        if (isTooClose) {
            warnings += "Too close"
        }

        if (brightness < 32f) {
            warnings += "Low light"
        }

        if (requiresDepth && depthCoveragePercent < 28) {
            warnings += "Insufficient depth"
        }

        if (motionMetersPerFrame > 0.12f && (!requiresDepth || depthCoveragePercent > 45)) {
            warnings += "Excessive motion blur"
        }

        if (previouslyScannedAreaDetected) {
            warnings += "Previously scanned area detected"
        }

        if (elapsedRecordingMs > 180_000 && frameCount > 600) {
            warnings += "Phone overheating"
        }

        if (storageLow) {
            warnings += "Storage becoming low"
        }

        // Room Map guidance uses real tracked ARCore planes instead of a
        // synthetic coverage grid, so no fake cells are produced here.
        val coverageCells = emptyList<CoverageCell>()
        val estimatedPointCount = estimatePointCount(scanMode, depthCoveragePercent, frameCount)

        return ScanQualityState(
            tracking = trackingText,
            depthCoveragePercent = depthCoveragePercent.coerceIn(0, 100),
            motion = when {
                motionMetersPerFrame > 0.30f -> "Too fast"
                motionMetersPerFrame > 0.12f -> "Fast"
                else -> "Stable"
            },
            distanceMeters = distanceMeters,
            frameCount = frameCount,
            pointCount = estimatedPointCount,
            warnings = warnings.distinct(),
            coverageCells = coverageCells
        )
    }

    private fun estimatePointCount(scanMode: ScanMode, depthCoveragePercent: Int, frameCount: Int): Int {
        val basePoints = when (scanMode) {
            ScanMode.OBJECT -> 180_000
            ScanMode.ROOM -> 550_000
            ScanMode.SPACE -> 850_000
            ScanMode.PHOTO -> 400_000
            ScanMode.PHOTO_SFM -> 300_000
            ScanMode.PHOTOS, ScanMode.VIDEO -> 300_000
            ScanMode.PANORAMA -> 1 // not a point cloud; coverage is what matters
        }
        val coverageBoost = (depthCoveragePercent / 100f) * 1.4f
        val frameBoost = (frameCount.coerceAtMost(1200) / 1200f) * 0.8f
        return ((basePoints * coverageBoost * (1f + frameBoost))).toInt()
    }

}
