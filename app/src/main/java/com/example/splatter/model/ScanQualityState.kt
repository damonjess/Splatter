package com.example.splatter.model

data class CoverageCell(
    val x: Float,
    val y: Float
)

data class ScanQualityState(
    val tracking: String = "Searching",
    val depthCoveragePercent: Int = 0,
    val motion: String = "Stable",
    val distanceMeters: Float = 0f,
    val frameCount: Int = 0,
    val pointCount: Int = 0,
    val warnings: List<String> = emptyList(),
    val coverageCells: List<CoverageCell> = emptyList(),
    /** Live ARCore plane counts used by Room Map guidance. */
    val floorPlaneCount: Int = 0,
    val wallPlaneCount: Int = 0,
    val ceilingPlaneCount: Int = 0
)
