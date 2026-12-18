package com.example.splatter.processor.space

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * One throttled live depth frame for [SpaceLiveTracker]. The depth array is a
 * copy made on the GL thread; all CPU work happens on the tracker's own
 * background thread.
 *
 * [posePipeline] is the camera-to-world matrix in pipeline camera space
 * (x right, y down, z forward), as produced by `CameraPose.toPipelineSpace`.
 * [fx]/[fy]/[cx]/[cy] are already scaled to the depth image.
 */
class SpaceDepthSample(
    val timestampMs: Long,
    val depthMm: ShortArray,
    val width: Int,
    val height: Int,
    val posePipeline: FloatArray,
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    val cameraX: Float,
    val cameraY: Float,
    val cameraZ: Float,
    val floorYHint: Float? = null,
    val ceilingYHint: Float? = null,
    /** Mean raw depth confidence 0..100 for this frame, or -1 if not read. */
    val depthConfidencePercent: Int = -1,
    /** Share of depth pixels with nonzero depth, 0..100, or -1 if unknown. */
    val validDepthPercent: Int = -1,
    /** Pixel stride used when reading depth samples. */
    val sampleStep: Int = 4
)

/** Bounded, recent-coloured live point cloud for the camera overlay. */
class SpaceLivePointCloud(
    val positions: FloatArray,
    val colors: FloatArray,
    val count: Int
) {
    companion object {
        val EMPTY = SpaceLivePointCloud(FloatArray(0), FloatArray(0), 0)
    }
}

/** Measured estimate for one live room section. */
data class SpaceRoomEstimate(
    val id: Int,
    val areaM2: Float,
    val centerX: Float,
    val centerZ: Float,
    val minX: Float,
    val minZ: Float,
    val maxX: Float,
    val maxZ: Float
)

/**
 * Bit flags stored per cell of the live coverage map.
 */
object SpaceCoverageFlags {
    const val FOOTPRINT = 1
    const val FLOOR = 2
    const val WALL = 4
    const val CEILING = 8
    const val OBJECT = 16
    const val FRONTIER = 32
    const val GAP = 64
}

/** Immutable snapshot of the live space reconstruction for the overlay. */
data class SpaceLiveSnapshot(
    val timestampMs: Long,
    val samples: Int,
    val floorKnown: Boolean,
    val ceilingKnown: Boolean,
    val floorY: Float,
    val ceilingY: Float,
    val ceilingHeightM: Float,
    val floorAreaM2: Float,
    val coveragePercent: Int,
    val floorCoveredPercent: Int,
    val wallCoveredPercent: Int,
    val ceilingCoveredPercent: Int,
    val hasFloor: Boolean,
    val hasWalls: Boolean,
    val hasCeiling: Boolean,
    val hasObjects: Boolean,
    val readyToFinish: Boolean,
    val roomCount: Int,
    val currentRoomId: Int,
    val currentRoomName: String,
    val rooms: List<SpaceRoomEstimate>,
    val gridCells: Int,
    val gridCellM: Float,
    val gridOriginX: Float,
    val gridOriginZ: Float,
    val coverageFlags: ByteArray,
    val roomAtCell: ShortArray,
    val unscannedGapCells: Int,
    val frontierCells: Int,
    val depthConfidencePercent: Int,
    val validDepthPercent: Int,
    val livePoints: SpaceLivePointCloud,
    val cameraX: Float,
    val cameraZ: Float,
    val cameraYawDegrees: Float
) {
    companion object {
        fun empty(config: SpaceConfig, gridCells: Int = 240): SpaceLiveSnapshot {
            val cell = config.liveGridCellM
            val span = gridCells * cell
            return SpaceLiveSnapshot(
                timestampMs = 0L, samples = 0, floorKnown = false, ceilingKnown = false,
                floorY = 0f, ceilingY = 2.4f, ceilingHeightM = 2.4f,
                floorAreaM2 = 0f, coveragePercent = 0,
                floorCoveredPercent = 0, wallCoveredPercent = 0, ceilingCoveredPercent = 0,
                hasFloor = false, hasWalls = false, hasCeiling = false, hasObjects = false,
                readyToFinish = false, roomCount = 0, currentRoomId = 0,
                currentRoomName = "Scanning", rooms = emptyList(),
                gridCells = gridCells, gridCellM = cell,
                gridOriginX = -span / 2f, gridOriginZ = -span / 2f,
                coverageFlags = ByteArray(0), roomAtCell = ShortArray(0),
                unscannedGapCells = 0, frontierCells = 0,
                depthConfidencePercent = 0, validDepthPercent = 0,
                livePoints = SpaceLivePointCloud.EMPTY,
                cameraX = 0f, cameraZ = 0f, cameraYawDegrees = 0f
            )
        }
    }
}

/**
 * Incremental live Space reconstruction state.
 *
 * Consumes small samples of ARCore depth at a throttled rate and maintains:
 *  - a bounded ring buffer of world-space points for the live camera overlay,
 *  - a top-down footprint, floor, wall, ceiling and object grid,
 *  - doorway-aware room sections from wall-supported floor segmentation,
 *  - coverage, surface indicators and a non-blocking "ready" hint.
 *
 * Pure Kotlin and independent of Android, so synthetic room views test it on
 * the JVM. Call [addSample] from one background thread at a time.
 */
class SpaceLiveTracker(
    private val config: SpaceConfig,
    private val gridCells: Int = 240,
    private val erodeSteps: Int = 5,
    private val maxLivePoints: Int = 18_000,
    private val pointVoxelM: Float = 0.08f,
    private val rebuildIntervalMs: Long = 600L
) {
    private val cell = config.liveGridCellM
    private val span = gridCells * cell
    private val halfSpan = span * 0.5f
    private val total = gridCells * gridCells

    private val floorHit = BooleanArray(total)
    private val wallHit = BooleanArray(total)
    private val ceilHit = BooleanArray(total)
    private val objectHit = BooleanArray(total)
    // Horizontal tops of tall furniture (below the ceiling). They are not
    // room seeds, so a near-ceiling wardrobe cannot become its own room.
    private val objectHighHit = BooleanArray(total)
    // Wall points seen low on a wall and near the ceiling. Only a cell with
    // both can separate rooms; furniture sides and noisy fragments do not
    // reach the ceiling and stay out of the separator mask.
    private val wallLowHit = BooleanArray(total)
    private val wallTopHit = BooleanArray(total)
    private val footprint = BooleanArray(total)
    private val frontier = BooleanArray(total)
    private val gap = BooleanArray(total)
    private var roomLabels = ShortArray(total)
    private var coverageFlags = ByteArray(0)
    private var rooms: List<SpaceRoomEstimate> = emptyList()

    private var floorY = Float.NaN
    private var ceilingY = Float.NaN
    private var floorKnown = false
    private var ceilingKnown = false
    private var sampleCount = 0
    private var lastRebuildMs = Long.MIN_VALUE
    private var lastTimestampMs = 0L

    private var depthConfidenceEma = 0f
    private var validDepthEma = 0f
    private var hasDepthEma = false

    private var floorCoveredPct = 0
    private var wallCoveredPct = 0
    private var ceilingCoveredPct = 0
    private var coveragePct = 0
    private var floorAreaM2 = 0f
    private var gapCells = 0
    private var frontierCellCount = 0
    private var roomCount = 0
    private var currentRoomId = 0
    private var cameraGridX = 0f
    private var cameraGridZ = 0f
    private var yawDegrees = 0f

    // Bounded recent live points for the camera overlay.
    private val livePositions = FloatArray(maxLivePoints * 3)
    private val liveColors = FloatArray(maxLivePoints * 3)
    private val liveKeys = LongArray(maxLivePoints)
    private val liveIndex = HashMap<Long, Int>(maxLivePoints * 2)
    private var liveCount = 0
    private var liveCursor = 0

    companion object {
        private const val CLASS_NONE: Byte = 0
        private const val CLASS_FLOOR: Byte = 1
        private const val CLASS_WALL: Byte = 2
        private const val CLASS_CEILING: Byte = 3
        private const val CLASS_OBJECT: Byte = 4
        private const val MIN_LIVE_ROOM_AREA_M2 = SpaceRoomSegmenter.DEFAULT_MIN_ROOM_AREA_M2

        private const val COLOR_FLOOR_R = 0.36f
        private const val COLOR_FLOOR_G = 0.92f
        private const val COLOR_FLOOR_B = 0.78f
        private const val COLOR_WALL_R = 0.50f
        private const val COLOR_WALL_G = 0.78f
        private const val COLOR_WALL_B = 1.00f
        private const val COLOR_CEIL_R = 1.00f
        private const val COLOR_CEIL_G = 0.78f
        private const val COLOR_CEIL_B = 0.42f
        private const val COLOR_OBJ_R = 0.92f
        private const val COLOR_OBJ_G = 0.95f
        private const val COLOR_OBJ_B = 1.00f
    }

    /**
     * Adds one throttled depth sample and returns the latest live snapshot.
     * Rebuilds the coarse maps at most once per [rebuildIntervalMs].
     */
    @Synchronized
    fun addSample(sample: SpaceDepthSample): SpaceLiveSnapshot {
        if (sample.width <= 0 || sample.height <= 0 || sample.depthMm.isEmpty()) return snapshot()
        if (sample.posePipeline.size < 16) return snapshot()
        lastTimestampMs = sample.timestampMs

        applyPlaneHints(sample)
        val camY = sample.cameraY
        if (floorY.isNaN()) floorY = camY - 1.45f
        if (ceilingY.isNaN()) ceilingY = floorY + 2.4f

        val step = sample.sampleStep.coerceAtLeast(1)
        val w = sample.width
        val h = sample.height

        val m = sample.posePipeline
        val fx = sample.fx.coerceAtLeast(1f)
        val fy = sample.fy.coerceAtLeast(1f)
        val minD = config.minDepthMeters
        val maxD = config.maxDepthMeters
        val ceilingEnabled = config.ceilingEnabledForCoverage
        val defaultCeilHeight = (ceilingY - floorY).coerceIn(1.8f, 6f)
        val wallTopReq = max(
            SpaceRoomSegmenter.WALL_MIN_HEIGHT_M,
            defaultCeilHeight - SpaceRoomSegmenter.WALL_TOP_BELOW_CEILING_M
        )

        // Histogram of points below the camera (5 cm bins over 3 m) for a
        // floor estimate when ARCore has not yet found a floor plane.
        val lowBins = IntArray(60)
        var lowTotal = 0
        var validPixels = 0
        var totalPixels = 0
        var ceilSumY = 0f
        var ceilSurfCount = 0
        var floorSeenThisFrame = 0

        var v = 0
        while (v < h) {
            var u = 0
            while (u < w) {
                totalPixels++
                val i = v * w + u
                val z0 = (sample.depthMm[i].toInt() and 0xFFFF) / 1000f
                if (z0 < minD || z0 > maxD) {
                    u += step
                    continue
                }
                validPixels++

                val x0 = (u - sample.cx) * z0 / fx
                val y0 = (v - sample.cy) * z0 / fy
                val wx = m[0] * x0 + m[4] * y0 + m[8] * z0 + m[12]
                val wy = m[1] * x0 + m[5] * y0 + m[9] * z0 + m[13]
                val wz = m[2] * x0 + m[6] * y0 + m[10] * z0 + m[14]

                // Estimate |normal.y| from right/down depth neighbours.
                val nyAbs = depthNormalY(
                    u, v, z0, step, sample, w, h, fx, fy, minD, maxD, wx, wy, wz
                )

                val hRel = wy - floorY
                val cls = classify(hRel, nyAbs, ceilingEnabled, defaultCeilHeight)

                if (wy in (camY - 3.0f)..(camY - 0.25f)) {
                    val bin = ((wy - (camY - 3.0f)) / 0.05f).toInt()
                    if (bin in 0 until 60) {
                        lowBins[bin]++
                        lowTotal++
                    }
                }

                val cellIdx = cellIndex(wx, wz)
                when (cls) {
                    CLASS_FLOOR -> {
                        floorSeenThisFrame++
                        if (cellIdx >= 0) {
                            // Raw depth gets sparse along grazing floor rays.
                            // Mark cells along the line of sight on the floor
                            // so the walkable map has no radial gaps.
                            markLine(floorHit, sample.cameraX, sample.cameraZ, wx, wz)
                        }
                        addLivePoint(wx, wy, wz, COLOR_FLOOR_R, COLOR_FLOOR_G, COLOR_FLOOR_B)
                    }
                    CLASS_WALL -> {
                        if (cellIdx >= 0) {
                            wallHit[cellIdx] = true
                            val hRel = wy - floorY
                            if (hRel <= SpaceRoomSegmenter.WALL_BASE_MAX_M && hRel > -0.55f) {
                                wallLowHit[cellIdx] = true
                            }
                            if (hRel >= wallTopReq) {
                                wallTopHit[cellIdx] = true
                            }
                        }
                        addLivePoint(wx, wy, wz, COLOR_WALL_R, COLOR_WALL_G, COLOR_WALL_B)
                    }
                    CLASS_CEILING -> {
                        if (cellIdx >= 0) markLine(ceilHit, sample.cameraX, sample.cameraZ, wx, wz)
                        ceilSumY += wy
                        ceilSurfCount++
                        addLivePoint(wx, wy, wz, COLOR_CEIL_R, COLOR_CEIL_G, COLOR_CEIL_B)
                    }
                    CLASS_OBJECT -> {
                        if (cellIdx >= 0) {
                            objectHit[cellIdx] = true
                            if (ceilingEnabled && ceilingKnown && nyAbs != null &&
                                nyAbs > 0.60f && hRel > 1.25f &&
                                hRel < defaultCeilHeight - 0.12f
                            ) {
                                objectHighHit[cellIdx] = true
                            }
                        }
                        addLivePoint(wx, wy, wz, COLOR_OBJ_R, COLOR_OBJ_G, COLOR_OBJ_B)
                    }
                }
                u += step
            }
            v += step
        }

        sampleCount++

        // Update floor estimate without an ARCore floor plane.
        if (lowTotal >= 8) {
            val minBinCount = max(3, lowTotal / 90)
            var candBin = -1
            for (b in 0 until 60) {
                if (lowBins[b] >= minBinCount) {
                    candBin = b
                    break
                }
            }
            if (candBin >= 0) {
                val candidate = camY - 3.0f + (candBin + 0.5f) * 0.05f
                if (!floorKnown) {
                    floorY = if (floorY.isNaN()) candidate else floorY * 0.55f + candidate * 0.45f
                    if (floorSeenThisFrame > 2) floorKnown = true
                } else if (sample.floorYHint == null && candidate < floorY - 0.10f) {
                    floorY = candidate
                }
            }
        } else if (floorSeenThisFrame > 3) {
            floorKnown = true
        }

        // Update ceiling estimate from horizontal high surfaces when ARCore
        // has no ceiling plane yet.
        if (ceilingEnabled && sample.ceilingYHint == null && ceilSurfCount >= 8) {
            val avg = ceilSumY / ceilSurfCount
            val hNow = ceilingY - floorY
            val target = (avg - floorY).coerceIn(1.9f, 4.5f)
            ceilingY = floorY + if (ceilingKnown) hNow * 0.85f + target * 0.15f else target
            ceilingKnown = true
        }

        if (sample.depthConfidencePercent >= 0) {
            val c = sample.depthConfidencePercent.coerceIn(0, 100).toFloat()
            if (!hasDepthEma) {
                depthConfidenceEma = c
            } else {
                depthConfidenceEma = depthConfidenceEma * 0.82f + c * 0.18f
            }
        }
        val validPct = if (sample.validDepthPercent >= 0) {
            sample.validDepthPercent.toFloat()
        } else if (totalPixels > 0) {
            validPixels * 100f / totalPixels
        } else 0f
        if (!hasDepthEma) {
            validDepthEma = validPct
            hasDepthEma = true
        } else {
            validDepthEma = validDepthEma * 0.85f + validPct * 0.15f
        }

        updateCamera(sample)

        if (lastRebuildMs == Long.MIN_VALUE || sample.timestampMs - lastRebuildMs >= rebuildIntervalMs || sample.timestampMs < lastRebuildMs) {
            rebuild(sample.timestampMs)
            lastRebuildMs = sample.timestampMs
        }
        return snapshot()
    }

    /** Current live snapshot without adding a sample. */
    @Synchronized
    fun snapshot(): SpaceLiveSnapshot {
        val cloud = if (liveCount == 0) {
            SpaceLivePointCloud.EMPTY
        } else {
            SpaceLivePointCloud(
                livePositions.copyOf(liveCount * 3),
                liveColors.copyOf(liveCount * 3),
                liveCount
            )
        }
        val ceilingHeight = if (floorY.isNaN() || ceilingY.isNaN()) 2.4f else (ceilingY - floorY).coerceIn(1.5f, 12f)
        val flags = if (coverageFlags.isEmpty()) ByteArray(0) else coverageFlags
        val labels = if (roomLabels.isEmpty()) ShortArray(0) else roomLabels
        val current = rooms.firstOrNull { it.id == currentRoomId }
        return SpaceLiveSnapshot(
            timestampMs = lastTimestampMs,
            samples = sampleCount,
            floorKnown = floorKnown,
            ceilingKnown = ceilingKnown,
            floorY = if (floorY.isNaN()) 0f else floorY,
            ceilingY = if (ceilingY.isNaN()) 2.4f else ceilingY,
            ceilingHeightM = ceilingHeight,
            floorAreaM2 = floorAreaM2,
            coveragePercent = coveragePct,
            floorCoveredPercent = floorCoveredPct,
            wallCoveredPercent = wallCoveredPct,
            ceilingCoveredPercent = ceilingCoveredPct,
            hasFloor = floorCoveredPct > 0 && floorAreaM2 > 0f,
            hasWalls = wallCoveredPct > 0,
            hasCeiling = ceilingCoveredPct > 0 && config.ceilingEnabledForCoverage,
            hasObjects = objectHit.any { it },
            readyToFinish = isReady(),
            roomCount = roomCount,
            currentRoomId = if (current != null) current.id else 0,
            currentRoomName = roomName(currentRoomId, roomCount),
            rooms = rooms,
            gridCells = gridCells,
            gridCellM = cell,
            gridOriginX = -halfSpan,
            gridOriginZ = -halfSpan,
            coverageFlags = flags,
            roomAtCell = labels,
            unscannedGapCells = gapCells,
            frontierCells = frontierCellCount,
            depthConfidencePercent = (if (hasDepthEma) depthConfidenceEma else 0f).roundToInt().coerceIn(0, 100),
            validDepthPercent = (if (hasDepthEma) validDepthEma else 0f).roundToInt().coerceIn(0, 100),
            livePoints = cloud,
            cameraX = lastCameraX,
            cameraZ = lastCameraZ,
            cameraYawDegrees = yawDegrees
        )
    }

    private var lastCameraX = 0f
    private var lastCameraZ = 0f

    private fun applyPlaneHints(sample: SpaceDepthSample) {
        sample.floorYHint?.let { hint ->
            if (hint.isFinite()) {
                if (!floorKnown || floorY.isNaN()) {
                    floorY = hint
                } else {
                    floorY = floorY * 0.75f + hint * 0.25f
                }
                floorKnown = true
            }
        }
        sample.ceilingYHint?.let { hint ->
            if (hint.isFinite()) {
                val candidate = if (floorKnown) hint.coerceIn(floorY + 1.5f, floorY + 8f) else hint
                if (!ceilingKnown || ceilingY.isNaN()) {
                    ceilingY = candidate
                } else {
                    ceilingY = ceilingY * 0.75f + candidate * 0.25f
                }
                ceilingKnown = true
            }
        }
        if (floorKnown && (ceilingY.isNaN() || ceilingY <= floorY + 1.2f)) {
            ceilingY = floorY + 2.4f
        }
    }

    private fun classify(hRel: Float, nyAbs: Float?, ceilingEnabled: Boolean, ceilingHeight: Float): Byte {
        if (hRel < -0.55f) return CLASS_NONE
        val horizontal = nyAbs != null && nyAbs > 0.68f
        // Near floor height, only a horizontal surface is floor. A wall's
        // bottom edge is also low, but it must stay a wall so it does not
        // connect rooms through solid walls.
        if (hRel <= 0.30f) {
            // A low point is floor only when its local surface is horizontal.
            // Without a reliable normal, a low point is far more likely to be
            // a wall base, so keep it out of the walkable floor mask.
            return if (horizontal) CLASS_FLOOR else CLASS_WALL
        }
        if (!ceilingEnabled) {
            if (hRel > 12f) return CLASS_NONE
            return if (horizontal) CLASS_OBJECT else CLASS_WALL
        }
        if (horizontal && hRel > 1.90f) return CLASS_CEILING
        if (hRel >= ceilingHeight - 0.22f && hRel < ceilingHeight + 0.65f &&
            (nyAbs == null || nyAbs > 0.35f)
        ) return CLASS_CEILING
        if (hRel > ceilingHeight + 0.65f) return CLASS_NONE
        return if (horizontal) CLASS_OBJECT else CLASS_WALL
    }

    /**
     * Absolute world-space Y component of the local surface normal, computed
     * from the depth neighbours one sample step right and down. Returns null
     * when a neighbour is missing or across a depth jump.
     */
    private fun depthNormalY(
        u: Int, v: Int, z0: Float, step: Int, s: SpaceDepthSample,
        w: Int, h: Int, fx: Float, fy: Float,
        minD: Float, maxD: Float, wx: Float, wy: Float, wz: Float
    ): Float? {
        val uR = u + step
        val vD = v + step
        if (uR >= w || vD >= h) return null
        val zR = (s.depthMm[v * w + uR].toInt() and 0xFFFF) / 1000f
        val zD = (s.depthMm[vD * w + u].toInt() and 0xFFFF) / 1000f
        if (zR < minD || zR > maxD || zD < minD || zD > maxD) return null
        val tol = max(0.12f, 0.08f * z0)
        if (abs(zR - z0) > tol || abs(zD - z0) > tol) return null

        val xR = (uR - s.cx) * zR / fx
        val yR = (v - s.cy) * zR / fy
        val xD = (u - s.cx) * zD / fx
        val yD = (vD - s.cy) * zD / fy
        val m = s.posePipeline
        val rx = m[0] * xR + m[4] * yR + m[8] * zR + m[12] - wx
        val ry = m[1] * xR + m[5] * yR + m[9] * zR + m[13] - wy
        val rz = m[2] * xR + m[6] * yR + m[10] * zR + m[14] - wz
        val dx = m[0] * xD + m[4] * yD + m[8] * zD + m[12] - wx
        val dy = m[1] * xD + m[5] * yD + m[9] * zD + m[13] - wy
        val dz = m[2] * xD + m[6] * yD + m[10] * zD + m[14] - wz

        val nx = ry * dz - rz * dy
        val ny = rz * dx - rx * dz
        val nz = rx * dy - ry * dx
        val len = sqrt(nx * nx + ny * ny + nz * nz)
        if (len < 1e-9f) return null
        return abs(ny / len)
    }

    private fun addLivePoint(x: Float, y: Float, z: Float, r: Float, g: Float, b: Float) {
        if (maxLivePoints <= 0) return
        val key = voxelKey(x, y, z, pointVoxelM)
        if (liveIndex.containsKey(key)) return
        val slot: Int
        if (liveCount < maxLivePoints) {
            slot = liveCount++
        } else {
            slot = liveCursor
            val oldKey = liveKeys[slot]
            liveIndex.remove(oldKey)
            liveCursor = (liveCursor + 1) % maxLivePoints
        }
        liveKeys[slot] = key
        liveIndex[key] = slot
        val p = slot * 3
        livePositions[p] = x; livePositions[p + 1] = y; livePositions[p + 2] = z
        liveColors[p] = r; liveColors[p + 1] = g; liveColors[p + 2] = b
    }

    private fun updateCamera(sample: SpaceDepthSample) {
        lastCameraX = sample.cameraX
        lastCameraZ = sample.cameraZ
        cameraGridX = (sample.cameraX - (-halfSpan)) / cell
        cameraGridZ = (sample.cameraZ - (-halfSpan)) / cell
        val m = sample.posePipeline
        // Pipeline camera forward is +Z in camera space; column 2 of the pose
        // is the forward direction in world space.
        val fxw = m[8]
        val fzw = m[10]
        if (abs(fxw) > 1e-5f || abs(fzw) > 1e-5f) {
            yawDegrees = Math.toDegrees(kotlin.math.atan2(fxw.toDouble(), fzw.toDouble())).toFloat()
        }
    }

    private fun rebuild(nowMs: Long) {
        java.util.Arrays.fill(footprint, false)
        for (i in 0 until total) {
            footprint[i] = floorHit[i] || wallHit[i] || objectHit[i] || ceilHit[i]
        }
        SpaceGrid.close(footprint, gridCells, gridCells, 2, eight = true)
        if (config.segmentRooms) {
            SpaceGrid.dropSmallComponents(footprint, gridCells, gridCells, minCells = 4, eight = true)
        } else {
            SpaceGrid.keepLargest(footprint, gridCells, gridCells, eight = true)
        }
        SpaceGrid.fillHoles(footprint, gridCells, gridCells)

        val ceilingEnabled = config.ceilingEnabledForCoverage
        var footprintCount = 0
        var floorCount = 0
        var ceilingCount = 0
        var perimeterCount = 0
        var wallCount = 0
        var gapCount = 0
        for (iz in 0 until gridCells) {
            for (ix in 0 until gridCells) {
                val idx = iz * gridCells + ix
                if (!footprint[idx]) {
                    gap[idx] = false
                    continue
                }
                footprintCount++
                val fl = floorHit[idx] || objectHit[idx]
                if (fl) floorCount++
                if (ceilHit[idx]) ceilingCount++
                val isGap = !fl && !wallHit[idx] && !ceilHit[idx] && !objectHit[idx]
                gap[idx] = isGap
                if (isGap) gapCount++
                val edge = ix == 0 || iz == 0 || ix == gridCells - 1 || iz == gridCells - 1 ||
                    !footprint[idx - 1] || !footprint[idx + 1] ||
                    !footprint[idx - gridCells] || !footprint[idx + gridCells]
                if (edge) {
                    perimeterCount++
                    if (wallHit[idx]) wallCount++
                }
            }
        }
        floorAreaM2 = footprintCount * cell * cell
        floorCoveredPct = if (footprintCount > 0) floorCount * 100 / footprintCount else 0
        ceilingCoveredPct = if (!ceilingEnabled) 100 else if (footprintCount > 0) ceilingCount * 100 / footprintCount else 0
        wallCoveredPct = if (perimeterCount > 0) wallCount * 100 / perimeterCount else 0
        coveragePct = if (footprintCount == 0) {
            0
        } else if (ceilingEnabled) {
            (floorCoveredPct * 0.45f + wallCoveredPct * 0.35f + ceilingCoveredPct * 0.20f).roundToInt().coerceIn(0, 100)
        } else {
            (floorCoveredPct * 0.65f + wallCoveredPct * 0.35f).roundToInt().coerceIn(0, 100)
        }
        gapCells = gapCount

        // Frontier: empty cells next to the footprint. Drawn as faint "not yet
        // scanned" hints; it is a rough guide, not a promise of unseen rooms.
        frontierCellCount = 0
        for (iz in 0 until gridCells) {
            for (ix in 0 until gridCells) {
                val idx = iz * gridCells + ix
                var isFrontier = false
                if (!footprint[idx]) {
                    outer@ for (dz in -1..1) {
                        val z = iz + dz
                        if (z !in 0 until gridCells) continue
                        for (dx in -1..1) {
                            if (dx == 0 && dz == 0) continue
                            val x = ix + dx
                            if (x !in 0 until gridCells) continue
                            if (footprint[z * gridCells + x]) {
                                isFrontier = true
                                break@outer
                            }
                        }
                    }
                }
                frontier[idx] = isFrontier
                if (isFrontier) frontierCellCount++
            }
        }

        // Publish flags for this rebuild.
        val flags = ByteArray(total)
        for (i in 0 until total) {
            var f = 0
            if (footprint[i]) f = f or SpaceCoverageFlags.FOOTPRINT
            if (floorHit[i] || objectHit[i]) f = f or SpaceCoverageFlags.FLOOR
            if (wallHit[i]) f = f or SpaceCoverageFlags.WALL
            if (ceilHit[i]) f = f or SpaceCoverageFlags.CEILING
            if (objectHit[i]) f = f or SpaceCoverageFlags.OBJECT
            if (frontier[i]) f = f or SpaceCoverageFlags.FRONTIER
            if (gap[i]) f = f or SpaceCoverageFlags.GAP
            flags[i] = f.toByte()
        }
        coverageFlags = flags

        rebuildRooms()
        updateCurrentRoom()
    }

    private fun rebuildRooms() {
        val n = gridCells
        val labels = ShortArray(total)
        if (!config.segmentRooms) {
            var any = false
            for (i in 0 until total) {
                if (footprint[i]) {
                    labels[i] = 1
                    any = true
                }
            }
            roomLabels = labels
            rooms = if (any) estimateRooms(labels) else emptyList()
            roomCount = rooms.size
            if (!any) roomLabels = ShortArray(total)
            return
        }

        // Credible separating walls: seen both low on the wall and near the
        // ceiling. Their cells are removed from free space before room seeds
        // are eroded. Top-only cells are doorway headers and act as evidence.
        val wallSep = BooleanArray(total) { i -> wallLowHit[i] && wallTopHit[i] }
        val evidence = BooleanArray(total) { i -> wallTopHit[i] }
        val segment = SpaceRoomSegmenter.segment(
            footprint = footprint,
            wall = wallSep,
            nx = n,
            nz = n,
            cell = cell,
            erodeSteps = erodeSteps,
            maxRooms = config.maxRooms,
            evidence = evidence,
            excluded = objectHighHit,
            observedFloor = floorHit,
            minRoomAreaM2 = MIN_LIVE_ROOM_AREA_M2
        )
        val roomGrid = segment.labels
        val labelCount = segment.roomCount

        // Renumber rooms left to right so names stay stable while scanning.
        val sumsX = FloatArray(labelCount + 1)
        val sumsZ = FloatArray(labelCount + 1)
        val counts = IntArray(labelCount + 1)
        for (iz in 0 until n) {
            for (ix in 0 until n) {
                val l = roomGrid[iz * n + ix]
                if (l in 1..labelCount) {
                    counts[l]++
                    sumsX[l] += ix.toFloat()
                    sumsZ[l] += iz.toFloat()
                }
            }
        }
        val order = (1..labelCount)
            .filter { counts[it] > 0 }
            .sortedWith(compareBy<Int> { sumsX[it] / counts[it] }
                .thenBy { sumsZ[it] / counts[it] })
        val remap = IntArray(labelCount + 1)
        order.forEachIndexed { index, old -> remap[old] = index + 1 }
        val outLabels = ShortArray(total)
        for (i in 0 until total) {
            val old = roomGrid[i]
            val nl = if (old in 0..labelCount) remap[old] else 0
            outLabels[i] = nl.toShort()
        }
        roomLabels = outLabels
        rooms = estimateRooms(outLabels)
        roomCount = rooms.size
    }

    private fun estimateRooms(labels: ShortArray): List<SpaceRoomEstimate> {
        val acc = HashMap<Int, RoomAcc>()
        for (iz in 0 until gridCells) {
            for (ix in 0 until gridCells) {
                val id = labels[iz * gridCells + ix].toInt()
                if (id <= 0) continue
                acc.getOrPut(id) { RoomAcc(ix, iz) }.add(ix, iz)
            }
        }
        val areaPerCell = cell * cell
        return acc.entries.sortedBy { it.key }.map { (id, a) ->
            SpaceRoomEstimate(
                id = id,
                areaM2 = a.count * areaPerCell,
                centerX = -halfSpan + (a.sumX / a.count + 0.5f) * cell,
                centerZ = -halfSpan + (a.sumZ / a.count + 0.5f) * cell,
                minX = -halfSpan + a.minX * cell,
                minZ = -halfSpan + a.minZ * cell,
                maxX = -halfSpan + (a.maxX + 1) * cell,
                maxZ = -halfSpan + (a.maxZ + 1) * cell
            )
        }
    }

    private class RoomAcc(ix: Int, iz: Int) {
        var sumX: Float = 0f
        var sumZ: Float = 0f
        var count: Int = 0
        var minX: Int = ix
        var minZ: Int = iz
        var maxX: Int = ix
        var maxZ: Int = iz
        fun add(x: Int, z: Int) {
            count++
            sumX += x
            sumZ += z
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (z < minZ) minZ = z
            if (z > maxZ) maxZ = z
        }
    }

    private fun updateCurrentRoom() {
        val ix = floor(cameraGridX).toInt()
        val iz = floor(cameraGridZ).toInt()
        var id = 0
        if (ix in 0 until gridCells && iz in 0 until gridCells) {
            id = roomLabels[iz * gridCells + ix].toInt()
        }
        if (id == 0) {
            // Search rings around the camera for a labelled room cell.
            outer@ for (r in 1..5) {
                for (dz in -r..r) {
                    val z = iz + dz
                    if (z !in 0 until gridCells) continue
                    for (dx in -r..r) {
                        if (max(abs(dx), abs(dz)) != r) continue
                        val x = ix + dx
                        if (x !in 0 until gridCells) continue
                        val v = roomLabels[z * gridCells + x].toInt()
                        if (v != 0) {
                            id = v
                            break@outer
                        }
                    }
                }
            }
        }
        currentRoomId = id
    }

    private fun roomName(id: Int, count: Int): String {
        if (id <= 0) return "Scanning"
        val outdoor = config.isOutdoor
        if (count <= 1) return if (outdoor) "Outdoor area" else "Room"
        return if (outdoor) "Area $id" else "Room $id"
    }

    private fun isReady(): Boolean {
        if (sampleCount < 3 || floorAreaM2 < config.minReadyAreaM2) return false
        if (floorCoveredPct < 40 || wallCoveredPct < 30) return false
        if (config.ceilingEnabledForCoverage && ceilingCoveredPct < 18) return false
        return true
    }

    private fun markLine(mask: BooleanArray, x0: Float, z0: Float, x1: Float, z1: Float) {
        val dx = x1 - x0
        val dz = z1 - z0
        val dist = sqrt(dx * dx + dz * dz)
        val steps = ceil(dist / (cell * 0.5f)).toInt().coerceIn(1, 48)
        for (s in 1..steps) {
            val t = s.toFloat() / steps
            val idx = cellIndex(x0 + dx * t, z0 + dz * t)
            if (idx >= 0) mask[idx] = true
        }
    }

    private fun cellIndex(x: Float, z: Float): Int {
        val ix = floor((x + halfSpan) / cell).toInt()
        val iz = floor((z + halfSpan) / cell).toInt()
        if (ix !in 0 until gridCells || iz !in 0 until gridCells) return -1
        return iz * gridCells + ix
    }

    private fun voxelKey(x: Float, y: Float, z: Float, size: Float): Long {
        val vx = (x / size).roundToInt().toLong()
        val vy = (y / size).roundToInt().toLong()
        val vz = (z / size).roundToInt().toLong()
        return (vx and 0x1FFFFFL) or ((vy and 0x1FFFFFL) shl 21) or ((vz and 0x1FFFFFL) shl 42)
    }
}
