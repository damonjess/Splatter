package com.example.splatter.processor.space

import com.example.splatter.processor.mesh.TriangleMesh
import com.example.splatter.processor.room.CapturedPlane
import com.example.splatter.processor.room.PlaneKind
import com.example.splatter.processor.room.RoomWall
import com.example.splatter.processor.room.Vec2
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Measures a Space capture from its fused, photo-coloured triangle mesh.
 *
 * Unlike the single-room convex hull in RoomPlanBuilder, this builder:
 *  - keeps non-convex outlines (L-shaped rooms and open-plan areas),
 *  - separates rooms at doorways by eroding the observed floor mask,
 *  - detects doorways/openings from the boundary between room labels,
 *  - detects floor, ceiling, walls and door/window gaps from the mesh itself,
 *  - reports per-room area, width, depth, height, wall length and volume.
 *
 * Pure Kotlin, no Android dependencies.
 */
object SpaceLayoutBuilder {
    const val DEFAULT_CELL_M = 0.10f
    private const val MAX_CELLS_PER_AXIS = 360
    private const val DOOR_ERODE_M = 0.60f
    private const val MIN_COMPONENT_AREA_M2 = 0.25f
    private const val MIN_ROOM_AREA_M2 = 0.30f
    private const val OUTLINE_SIMPLIFY_M = 0.15f
    private const val MAX_DOORWAYS = 24

    /**
     * @param mesh fused photo-textured mesh (normals should be computed;
     *   the builder computes them if they are missing).
     * @param planes ARCore plane snapshots, used only as floor/ceiling hints.
     * @param coveragePercent live scan coverage (0..100) for confidence.
     * @param depthConfidencePercent mean raw depth confidence (0..100).
     */
    fun build(
        mesh: TriangleMesh,
        config: SpaceConfig,
        planes: List<CapturedPlane> = emptyList(),
        floorYHint: Float? = null,
        ceilingYHint: Float? = null,
        coveragePercent: Int = 0,
        depthConfidencePercent: Int = 0
    ): SpaceLayout? {
        if (mesh.vertexCount < 12 || mesh.triangleCount == 0) return null
        ensureNormals(mesh)
        val pos = mesh.positions
        val nrm = mesh.normals
        val vertexCount = mesh.vertexCount

        // ---- robust bounds and finite vertex check ----
        var finiteCount = 0
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        val xs = FloatArray(vertexCount)
        val zs = FloatArray(vertexCount)
        for (i in 0 until vertexCount) {
            val x = pos[i * 3]; val y = pos[i * 3 + 1]; val z = pos[i * 3 + 2]
            if (!x.isFinite() || !y.isFinite() || !z.isFinite()) continue
            xs[finiteCount] = x
            zs[finiteCount] = z
            finiteCount++
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        if (finiteCount < 12 || maxY - minY < 0.15f) return null
        val xSlice = xs.copyOf(finiteCount).also { it.sort() }
        val zSlice = zs.copyOf(finiteCount).also { it.sort() }
        fun pct(arr: FloatArray, p: Float): Float =
            arr[((arr.size - 1) * p).toInt().coerceIn(0, arr.size - 1)]
        val minX = pct(xSlice, 0.004f) - 0.30f
        val maxX = pct(xSlice, 0.996f) + 0.30f
        val minZ = pct(zSlice, 0.004f) - 0.30f
        val maxZ = pct(zSlice, 0.996f) + 0.30f
        if (maxX - minX < 0.25f || maxZ - minZ < 0.25f) return null

        val baseCell = if (config.isOutdoor) 0.12f else DEFAULT_CELL_M
        val cell = max(baseCell, max(maxX - minX, maxZ - minZ) / MAX_CELLS_PER_AXIS)
        val originX = minX
        val originZ = minZ
        val nx = ceil((maxX - minX) / cell).toInt().coerceIn(2, MAX_CELLS_PER_AXIS)
        val nz = ceil((maxZ - minZ) / cell).toInt().coerceIn(2, MAX_CELLS_PER_AXIS)
        val total = nx * nz

        // ---- plane hints and floor / ceiling heights ----
        val planeHints = planeHints(planes)
        val floorHint = floorYHint ?: planeHints.floorY
        val ceilHint = ceilingYHint ?: planeHints.ceilingY
        val floorEst = estimateFloorY(pos, nrm, vertexCount, floorHint)
        val floorY = floorEst.y
        val usedPlaneFloor = floorEst.fromPlane
        val ceilEst = estimateCeilingY(pos, nrm, vertexCount, floorY, ceilHint, config)
        var heightM = ceilEst.heightM
        val ceilingY = floorY + heightM
        val hasCeiling = ceilEst.detected || ceilEst.fromPlane
        if (!config.isOutdoor) {
            heightM = heightM.coerceIn(1.6f, 6f)
        } else {
            heightM = heightM.coerceIn(0.8f, 15f)
        }

        // ---- mark observed surfaces and floor / low-object footprints ----
        val observed = BooleanArray(total)
        val floorObs = BooleanArray(total)
        val objectLow = BooleanArray(total)
        // Vertical surfaces in door height (0.35..1.45 m) block walking. Wall
        // above a door is higher, so open doorways stay connected.
        val barrier = BooleanArray(total)
        val outdoor = config.isOutdoor
        val maxBandH = if (outdoor) max(heightM, 3.0f) + 1.5f else heightM + 0.60f

        fun markAt(mask: BooleanArray, x: Float, z: Float) {
            val ix = floor((x - originX) / cell).toInt()
            val iz = floor((z - originZ) / cell).toInt()
            if (ix in 0 until nx && iz in 0 until nz) mask[iz * nx + ix] = true
        }

        fun markSegment(mask: BooleanArray, x0: Float, z0: Float, x1: Float, z1: Float) {
            val len = hypot((x1 - x0).toDouble(), (z1 - z0).toDouble()).toFloat()
            val steps = max(1, ceil(len / (cell * 0.6f)).toInt())
            for (s in 0..steps) {
                val t = s.toFloat() / steps
                markAt(mask, x0 + (x1 - x0) * t, z0 + (z1 - z0) * t)
            }
        }

        fun rasterizeProjected(
            mask: BooleanArray,
            ax: Float, az: Float, bx: Float, bz: Float, cx: Float, cz: Float
        ) {
            val projArea = abs((bx - ax) * (cz - az) - (bz - az) * (cx - ax)) * 0.5f
            if (projArea < 0.12f * cell * cell) {
                // Edge-on or tiny triangle: mark along its edges so thin
                // projected surfaces still get covered.
                markSegment(mask, ax, az, bx, bz)
                markSegment(mask, bx, bz, cx, cz)
                markSegment(mask, cx, cz, ax, az)
                markAt(mask, (ax + bx + cx) / 3f, (az + bz + cz) / 3f)
                return
            }
            val minX = min(ax, min(bx, cx)); val maxX = max(ax, max(bx, cx))
            val minZ = min(az, min(bz, cz)); val maxZ = max(az, max(bz, cz))
            val ix0 = floor((minX - originX) / cell).toInt().coerceIn(0, nx - 1)
            val ix1 = floor((maxX - originX) / cell).toInt().coerceIn(0, nx - 1)
            val iz0 = floor((minZ - originZ) / cell).toInt().coerceIn(0, nz - 1)
            val iz1 = floor((maxZ - originZ) / cell).toInt().coerceIn(0, nz - 1)
            for (iz in iz0..iz1) {
                val z = originZ + (iz + 0.5f) * cell
                for (ix in ix0..ix1) {
                    val x = originX + (ix + 0.5f) * cell
                    if (pointInTriangle2D(x, z, ax, az, bx, bz, cx, cz)) {
                        mask[iz * nx + ix] = true
                    }
                }
            }
        }

        val triPos = mesh.triangles
        for (f in triPos.indices step 3) {
            val ia = triPos[f]; val ib = triPos[f + 1]; val ic = triPos[f + 2]
            if (ia !in 0 until vertexCount || ib !in 0 until vertexCount || ic !in 0 until vertexCount) continue
            val ax = pos[ia * 3]; val ay = pos[ia * 3 + 1]; val az = pos[ia * 3 + 2]
            val bx = pos[ib * 3]; val by = pos[ib * 3 + 1]; val bz = pos[ib * 3 + 2]
            val cx = pos[ic * 3]; val cy = pos[ic * 3 + 1]; val cz = pos[ic * 3 + 2]
            if (!ax.isFinite() || !bx.isFinite() || !cx.isFinite() ||
                !ay.isFinite() || !by.isFinite() || !cy.isFinite() ||
                !az.isFinite() || !bz.isFinite() || !cz.isFinite()
            ) continue
            val cyH = ((ay + by + cy) / 3f) - floorY
            if (cyH < -0.30f || cyH > maxBandH) continue
            // Face normal from geometry.
            val e1x = bx - ax; val e1y = by - ay; val e1z = bz - az
            val e2x = cx - ax; val e2y = cy - ay; val e2z = cz - az
            val nxF = e1y * e2z - e1z * e2y
            val nyF = e1z * e2x - e1x * e2z
            val nzF = e1x * e2y - e1y * e2x
            val len = sqrt(nxF * nxF + nyF * nyF + nzF * nzF)
            if (len < 1e-10f) continue
            val ny = nyF / len

            // Footprint: every surface seen in the space projects onto the plan.
            markSegment(observed, ax, az, bx, bz)
            markSegment(observed, bx, bz, cx, cz)
            markSegment(observed, cx, cz, ax, az)
            markAt(observed, (ax + bx + cx) / 3f, (az + bz + cz) / 3f)

            if (ny > 0.50f && cyH <= 0.28f) {
                // Upward horizontal surface near floor height = walkable floor.
                rasterizeProjected(floorObs, ax, az, bx, bz, cx, cz)
            } else if (cyH > 0.25f && cyH <= 1.25f && abs(ny) > 0.62f) {
                // Horizontal furniture tops / beds keep floor connected for
                // room segmentation without bridging solid walls.
                rasterizeProjected(objectLow, ax, az, bx, bz, cx, cz)
            }
            if (abs(ny) < 0.55f) {
                val minH = min(ay, min(by, cy)) - floorY
                val maxH = max(ay, max(by, cy)) - floorY
                if (maxH > 0.40f && minH < 1.45f) {
                    markSegment(barrier, ax, az, bx, bz)
                    markSegment(barrier, bx, bz, cx, cz)
                    markSegment(barrier, cx, cz, ax, az)
                    markAt(barrier, (ax + bx + cx) / 3f, (az + bz + cz) / 3f)
                }
            }
        }
        val floorObsCells = floorObs.count { it }

        // ---- footprint mask ----
        val footprint = observed.copyOf()
        SpaceGrid.close(footprint, nx, nz, 2, eight = true)
        val minCompCells = max(3, (MIN_COMPONENT_AREA_M2 / (cell * cell)).roundToInt())
        if (!config.segmentRooms) {
            SpaceGrid.keepLargest(footprint, nx, nz, eight = true)
        } else {
            SpaceGrid.dropSmallComponents(footprint, nx, nz, minCompCells, eight = true)
        }
        SpaceGrid.fillHoles(footprint, nx, nz)
        var footprintCells = 0
        for (i in 0 until total) if (footprint[i]) footprintCells++
        if (footprintCells < 4) return null

        // ---- floor connectivity mask and room segmentation ----
        val floorErodeSteps = max(2, (DOOR_ERODE_M / cell).roundToInt())
        var floorWalk = BooleanArray(total) { i ->
            footprint[i] && (floorObs[i] || objectLow[i]) && !barrier[i]
        }
        // Fill enclosed holes only. Closing would bridge solid walls and merge
        // rooms before the doorway split.
        SpaceGrid.fillHoles(floorWalk, nx, nz)
        var floorWalkCells = 0
        for (i in 0 until total) {
            if (!footprint[i]) floorWalk[i] = false
            if (floorWalk[i]) floorWalkCells++
        }
        val enoughFloor = floorObsCells >= 12 && floorWalkCells >= max(4, footprintCells / 12)

        val roomGrid: IntArray
        if (!config.segmentRooms || !enoughFloor) {
            roomGrid = IntArray(total) { if (footprint[it]) 1 else 0 }
        } else {
            roomGrid = segmentRooms(floorWalk, footprint, nx, nz, cell, floorErodeSteps, config.maxRooms)
        }

        // Renumber left-to-right.
        val labelCount = roomGrid.maxOrNull() ?: 0
        if (labelCount == 0) return null
        val labSumsX = FloatArray(labelCount + 1)
        val labSumsZ = FloatArray(labelCount + 1)
        val labCounts = IntArray(labelCount + 1)
        for (iz in 0 until nz) {
            for (ix in 0 until nx) {
                val l = roomGrid[iz * nx + ix]
                if (l in 1..labelCount) {
                    labCounts[l]++
                    labSumsX[l] += ix
                    labSumsZ[l] += iz
                }
            }
        }
        val order = (1..labelCount)
            .filter { labCounts[it] * cell * cell >= MIN_ROOM_AREA_M2 }
            .sortedWith(compareBy<Int> { labSumsX[it] / max(1, labCounts[it]) }
                .thenBy { labSumsZ[it] / max(1, labCounts[it]) })
        if (order.isEmpty()) return null
        val remap = IntArray(labelCount + 1)
        order.forEachIndexed { index, old -> remap[old] = index + 1 }
        for (i in 0 until total) {
            val old = roomGrid[i]
            roomGrid[i] = if (old in 0..labelCount) remap[old] else 0
        }
        val roomCount = order.size

        // ---- per-room outline, measurements and walls ----
        val rooms = ArrayList<SpaceRoom>(roomCount)
        for (roomId in 1..roomCount) {
            val loops = traceBoundaryLoops(roomGrid, nx, nz, roomId, originX, originZ, cell)
            val outer = loops.maxByOrNull { abs(signedArea(it)) } ?: continue
            val outline = simplifyClosed(outer, OUTLINE_SIMPLIFY_M)
            if (outline.size < 3) continue
            var cells = 0
            var sumIx = 0.0
            var sumIz = 0.0
            for (iz in 0 until nz) {
                for (ix in 0 until nx) {
                    if (roomGrid[iz * nx + ix] == roomId) {
                        cells++
                        sumIx += ix
                        sumIz += iz
                    }
                }
            }
            if (cells == 0) continue
            val area = cells * cell * cell
            val cx = originX + (sumIx / cells + 0.5).toFloat() * cell
            val cz = originZ + (sumIz / cells + 0.5).toFloat() * cell
            var perimeter = 0f
            val walls = ArrayList<RoomWall>(outline.size)
            for (i in outline.indices) {
                val a = outline[i]
                val b = outline[(i + 1) % outline.size]
                val len = hypot((b.x - a.x).toDouble(), (b.z - a.z).toDouble()).toFloat()
                if (len < 0.12f) continue
                perimeter += len
                walls.add(RoomWall(a.x, a.z, b.x, b.z, heightM, fromPlane = false))
            }
            val (rw, rd) = orientedExtents(outline)
            val name = when {
                roomCount <= 1 -> if (outdoor) "Outdoor area" else "Room"
                outdoor -> "Area $roomId"
                else -> "Room $roomId"
            }
            rooms.add(
                SpaceRoom(
                    id = roomId,
                    name = name,
                    areaM2 = area,
                    perimeterM = perimeter,
                    widthM = rw,
                    depthM = rd,
                    heightM = heightM,
                    volumeM3 = if (hasCeiling) area * heightM else 0f,
                    centerX = cx,
                    centerZ = cz,
                    floorY = floorY,
                    outline = outline,
                    walls = walls
                )
            )
        }
        if (rooms.isEmpty()) return null

        // ---- doorways / openings between room labels ----
        val doorways = if (roomCount > 1) {
            detectDoorways(roomGrid, floorWalk, nx, nz, originX, originZ, cell)
        } else emptyList()

        val totalArea = rooms.sumOf { it.areaM2.toDouble() }.toFloat()
        val totalVolume = if (hasCeiling) rooms.sumOf { it.volumeM3.toDouble() }.toFloat() else 0f

        // ---- confidence from geometry and capture statistics ----
        var score = 0
        score += (coveragePercent.coerceIn(0, 100) * 0.25f).roundToInt()
        score += (depthConfidencePercent.coerceIn(0, 100) * 0.15f).roundToInt()
        score += (mesh.vertexCount / 20_000).coerceIn(0, 25)
        score += if (usedPlaneFloor || floorEst.confident) 15 else 4
        score += if (hasCeiling) 15 else if (outdoor) 10 else 0
        score += 5
        val confidence = if (mesh.vertexCount < 2_000) SpaceConfidence.LOW else SpaceConfidence.fromScore(score.coerceIn(0, 100))

        return SpaceLayout(
            rooms = rooms,
            doorways = doorways,
            totalAreaM2 = totalArea,
            totalVolumeM3 = totalVolume,
            footprintAreaM2 = footprintCells * cell * cell,
            ceilingHeightM = heightM,
            hasCeiling = hasCeiling,
            floorY = floorY,
            ceilingY = floorY + heightM,
            confidence = confidence,
            usedPlaneFloor = usedPlaneFloor
        )
    }

    // ---- plane hints ----

    private data class PlaneHints(val floorY: Float?, val ceilingY: Float?)

    private fun planeHints(planes: List<CapturedPlane>): PlaneHints {
        if (planes.isEmpty()) return PlaneHints(null, null)
        data class Sample(val y: Float, val area: Float)
        val floors = ArrayList<Sample>()
        val ceilings = ArrayList<Sample>()
        for (plane in planes) {
            if (plane.pose.size < 16) continue
            val kind = when (plane.kind) {
                PlaneKind.FLOOR -> 0
                PlaneKind.CEILING -> 1
                else -> continue
            }
            val pose = plane.pose
            var sumY = 0.0
            var count = 0
            var i = 0
            while (i + 1 < plane.polygon.size) {
                val lx = plane.polygon[i]
                val lz = plane.polygon[i + 1]
                // Local (x, 0, z) in plane space -> world Y.
                val wy = pose[1] * lx + pose[5] * 0f + pose[9] * lz + pose[13]
                sumY += wy
                count++
                i += 2
            }
            if (count == 0) continue
            val y = (sumY / count).toFloat()
            val area = max(0.01f, plane.extentX * plane.extentZ)
            if (kind == 0) floors.add(Sample(y, area)) else ceilings.add(Sample(y, area))
        }
        fun chooseFloor(): Float? {
            if (floors.isEmpty()) return null
            val sorted = floors.sortedBy { it.y }
            val groups = ArrayList<MutableList<Sample>>()
            for (s in sorted) {
                val last = groups.lastOrNull()
                if (last != null && abs(s.y - last.last().y) <= 0.25f) last.add(s) else groups.add(mutableListOf(s))
            }
            val areas = groups.map { g -> g.sumOf { it.area.toDouble() }.toFloat() }
            val maxArea = areas.maxOrNull() ?: return null
            val idx = areas.indexOfFirst { it >= maxArea * 0.35f }
            if (idx < 0) return null
            val g = groups[idx]
            val a = g.sumOf { it.area.toDouble() }.toFloat()
            return (g.sumOf { (it.y * it.area).toDouble() }.toFloat() / a)
        }
        fun chooseCeiling(): Float? {
            if (ceilings.isEmpty()) return null
            val sorted = ceilings.sortedBy { it.y }
            val groups = ArrayList<MutableList<Sample>>()
            for (s in sorted) {
                val last = groups.lastOrNull()
                if (last != null && abs(s.y - last.last().y) <= 0.25f) last.add(s) else groups.add(mutableListOf(s))
            }
            val areas = groups.map { g -> g.sumOf { it.area.toDouble() }.toFloat() }
            val maxArea = areas.maxOrNull() ?: return null
            val idx = areas.indexOfLast { it >= maxArea * 0.35f }
            if (idx < 0) return null
            val g = groups[idx]
            val a = g.sumOf { it.area.toDouble() }.toFloat()
            return g.sumOf { (it.y * it.area).toDouble() }.toFloat() / a
        }
        return PlaneHints(chooseFloor(), chooseCeiling())
    }

    // ---- floor and ceiling estimates ----

    private data class FloorEstimate(val y: Float, val fromPlane: Boolean, val confident: Boolean)
    private data class CeilingEstimate(val heightM: Float, val detected: Boolean, val fromPlane: Boolean)

    private fun estimateFloorY(
        pos: FloatArray,
        nrm: FloatArray,
        vertexCount: Int,
        hint: Float?
    ): FloorEstimate {
        var upCount = 0
        var upMinY = Float.MAX_VALUE
        var upMaxY = -Float.MAX_VALUE
        for (i in 0 until vertexCount) {
            if (nrm[i * 3 + 1] < 0.55f) continue
            val y = pos[i * 3 + 1]
            if (!y.isFinite()) continue
            upCount++
            if (y < upMinY) upMinY = y
            if (y > upMaxY) upMaxY = y
        }
        var estY: Float? = null
        var confident = false
        if (upCount >= 12 && upMaxY - upMinY <= 0.05f) {
            // Perfectly flat floor (common in clean or synthetic meshes).
            var sum = 0.0
            var n = 0
            for (i in 0 until vertexCount) {
                if (nrm[i * 3 + 1] >= 0.55f) {
                    sum += pos[i * 3 + 1]
                    n++
                }
            }
            if (n > 0) {
                estY = (sum / n).toFloat()
                confident = true
            }
        } else if (upCount >= 12 && upMaxY - upMinY > 0.05f) {
            val bin = 0.02f
            val binCount = ceil((upMaxY - upMinY) / bin).toInt().coerceAtLeast(1).coerceAtMost(4096)
            val hist = IntArray(binCount)
            for (i in 0 until vertexCount) {
                if (nrm[i * 3 + 1] < 0.55f) continue
                val y = pos[i * 3 + 1]
                val b = floor((y - upMinY) / bin).toInt().coerceIn(0, binCount - 1)
                hist[b]++
            }
            // Smooth with neighbours so a noisy plane does not split its peak.
            val smooth = IntArray(binCount) { b ->
                hist[b] + (if (b > 0) hist[b - 1] else 0) + (if (b + 1 < binCount) hist[b + 1] else 0)
            }
            val threshold = max(3, upCount / 60)
            var peak = -1
            for (b in 0 until binCount) {
                if (smooth[b] >= threshold) {
                    peak = b
                    break
                }
            }
            if (peak >= 0) {
                // Weighted mean around the peak bin.
                var sum = 0.0
                var n = 0
                for (i in 0 until vertexCount) {
                    if (nrm[i * 3 + 1] < 0.55f) continue
                    val y = pos[i * 3 + 1]
                    if (abs(y - (upMinY + (peak + 0.5f) * bin)) <= 0.08f + bin) {
                        sum += y
                        n++
                    }
                }
                if (n > 0) {
                    estY = (sum / n).toFloat()
                    confident = n >= 12
                }
            }
        }
        if (hint != null && hint.isFinite()) {
            if (estY == null || !confident || abs(hint - estY) <= 0.35f) {
                return FloorEstimate(hint, fromPlane = true, confident = true)
            }
        }
        if (estY != null) return FloorEstimate(estY, fromPlane = false, confident = confident)
        // Fall back to a low percentile of all Y values.
        val ys = FloatArray(vertexCount) { pos[it * 3 + 1] }.also { it.sort() }
        val y = ys[(ys.size * 0.02f).toInt().coerceIn(0, ys.size - 1)]
        return FloorEstimate(y, fromPlane = false, confident = false)
    }

    private fun estimateCeilingY(
        pos: FloatArray,
        nrm: FloatArray,
        vertexCount: Int,
        floorY: Float,
        hint: Float?,
        config: SpaceConfig
    ): CeilingEstimate {
        var downCount = 0
        var downSum = 0.0
        var downMin = Float.MAX_VALUE
        var downMax = -Float.MAX_VALUE
        val upLimit = if (config.isOutdoor) 14f else 6f
        for (i in 0 until vertexCount) {
            val y = pos[i * 3 + 1]
            if (!y.isFinite()) continue
            val h = y - floorY
            if (h < 1.5f || h > upLimit) continue
            if (nrm[i * 3 + 1] > -0.55f) continue
            downCount++
            downSum += y
            if (y < downMin) downMin = y
            if (y > downMax) downMax = y
        }
        var detectedY: Float? = null
        if (downCount >= 12 && downMax - downMin <= 0.05f) {
            // Perfectly flat ceiling.
            detectedY = (downSum / downCount).toFloat()
        } else if (downCount >= 12 && downMax - downMin > 0.05f) {
            val bin = 0.03f
            val bins = ceil((downMax - downMin) / bin).toInt().coerceAtLeast(1).coerceAtMost(4096)
            val hist = IntArray(bins)
            for (i in 0 until vertexCount) {
                val y = pos[i * 3 + 1]
                if (!y.isFinite() || nrm[i * 3 + 1] > -0.55f) continue
                val h = y - floorY
                if (h < 1.5f || h > upLimit) continue
                val b = floor((y - downMin) / bin).toInt().coerceIn(0, bins - 1)
                hist[b]++
            }
            val smooth = IntArray(bins) { b ->
                hist[b] + (if (b > 0) hist[b - 1] else 0) + (if (b + 1 < bins) hist[b + 1] else 0)
            }
            val maxCount = smooth.maxOrNull() ?: 0
            val threshold = max(4, maxCount / 3)
            // Highest significant peak is the ceiling; avoid counting a single
            // protruding beam above it by requiring a third of the main peak.
            var peak = -1
            for (b in bins - 1 downTo 0) {
                if (smooth[b] >= threshold) {
                    peak = b
                    break
                }
            }
            if (peak >= 0) {
                val center = downMin + (peak + 0.5f) * bin
                var sum = 0.0
                var n = 0
                for (i in 0 until vertexCount) {
                    val y = pos[i * 3 + 1]
                    if (!y.isFinite() || nrm[i * 3 + 1] > -0.55f) continue
                    val h = y - floorY
                    if (h < 1.5f || h > upLimit) continue
                    if (abs(y - center) <= 0.10f + bin) {
                        sum += y
                        n++
                    }
                }
                if (n >= 12) detectedY = (sum / n).toFloat()
            }
        }
        val hintOk = hint != null && hint.isFinite() && (hint - floorY) in 1.5f..upLimit
        if (hintOk) {
            val useHint = detectedY == null || abs(detectedY - hint!!) > 0.45f
            return CeilingEstimate(
                heightM = (if (useHint) hint!! - floorY else detectedY!! - floorY).coerceAtLeast(1.5f),
                detected = detectedY != null || !config.isOutdoor,
                fromPlane = useHint
            )
        }
        if (detectedY != null) {
            return CeilingEstimate((detectedY - floorY).coerceAtLeast(1.5f), detected = true, fromPlane = false)
        }
        if (config.isOutdoor) {
            val ys = FloatArray(vertexCount) { pos[it * 3 + 1] }.also { it.sort() }
            val top = ys[(ys.size * 0.98f).toInt().coerceIn(0, ys.size - 1)]
            return CeilingEstimate((top - floorY).coerceIn(0.8f, 15f), detected = false, fromPlane = false)
        }
        val ys = FloatArray(vertexCount) { pos[it * 3 + 1] }.also { it.sort() }
        val top = ys[(ys.size * 0.98f).toInt().coerceIn(0, ys.size - 1)]
        val h = (top - floorY).let { if (it in 1.7f..5.5f) it else 2.4f }
        return CeilingEstimate(h, detected = false, fromPlane = false)
    }

    // ---- room segmentation ----

    private fun segmentRooms(
        floorWalk: BooleanArray,
        footprint: BooleanArray,
        nx: Int,
        nz: Int,
        cell: Float,
        erodeSteps: Int,
        maxRooms: Int
    ): IntArray {
        val total = nx * nz
        val cores = floorWalk.copyOf()
        SpaceGrid.erode(cores, nx, nz, erodeSteps, eight = false)
        val (coreLabels, coreSizes) = SpaceGrid.labelComponents(cores, nx, nz, eight = false)
        val (floorComp, floorSizes) = SpaceGrid.labelComponents(floorWalk, nx, nz, eight = true)

        val minCoreCells = 3
        val seeds = IntArray(total)
        var nextSeed = 1
        val kept = IntArray(coreSizes.size)
        for (cl in 1 until coreSizes.size) {
            if (coreSizes[cl] >= minCoreCells) kept[cl] = nextSeed++
        }
        val handled = BooleanArray(floorSizes.size)
        for (i in 0 until total) {
            val cl = coreLabels[i]
            if (cl != 0 && kept[cl] != 0) {
                seeds[i] = kept[cl]
                handled[floorComp[i]] = true
            }
        }
        // Floor components too narrow for a surviving core get a central seed.
        for (fc in 1 until floorSizes.size) {
            if (handled[fc]) continue
            var sx = 0.0
            var sz = 0.0
            var count = 0
            for (i in 0 until total) {
                if (floorComp[i] == fc) {
                    sx += i % nx
                    sz += i / nx
                    count++
                }
            }
            if (count == 0) continue
            val cx = sx / count
            val cz = sz / count
            var best = -1
            var bestD = Double.MAX_VALUE
            for (i in 0 until total) {
                if (floorComp[i] == fc) {
                    val dx = (i % nx) - cx
                    val dz = (i / nx) - cz
                    val d = dx * dx + dz * dz
                    if (d < bestD) {
                        bestD = d
                        best = i
                    }
                }
            }
            if (best >= 0) seeds[best] = nextSeed++
        }

        val walkLabels = seeds.copyOf()
        SpaceGrid.floodFillLabels(walkLabels, floorWalk, nx, nz)
        var seedCount = nextSeed - 1
        if (seedCount > maxRooms) {
            val counts = IntArray(seedCount + 1)
            for (i in 0 until total) {
                val l = walkLabels[i]
                if (l in 1..seedCount) counts[l]++
            }
            val keepLargest = BooleanArray(seedCount + 1)
            val order = (1..seedCount).sortedByDescending { counts[it] }
            for (k in 0 until min(maxRooms, order.size)) keepLargest[order[k]] = true
            val remap = IntArray(seedCount + 1)
            var newCount = 0
            for (l in 1..seedCount) if (keepLargest[l]) remap[l] = ++newCount
            val limitedSeeds = IntArray(total)
            for (i in 0 until total) {
                val nl = remap[walkLabels[i]]
                if (nl != 0) limitedSeeds[i] = nl
            }
            val refilled = limitedSeeds.copyOf()
            SpaceGrid.floodFillLabels(refilled, floorWalk, nx, nz)
            for (i in 0 until total) walkLabels[i] = refilled[i]
            seedCount = newCount
        }

        // Expand room labels over walls and furniture so each footprint cell
        // belongs to one room; label boundaries then mark doorway lines.
        val roomGrid = walkLabels.copyOf()
        SpaceGrid.floodFillLabels(roomGrid, footprint, nx, nz)
        for (i in 0 until total) {
            if (!footprint[i]) roomGrid[i] = 0
        }
        return roomGrid
    }

    // ---- boundary tracing and geometry ----

    private data class Edge(val sx: Int, val sz: Int, val ex: Int, val ez: Int)

    /**
     * Traces all closed boundary loops of [label] cells using directed unit
     * edges with the room interior on the right (positive signed area in
     * x-right / z-down grid coordinates). Returns loops in world metres.
     */
    private fun traceBoundaryLoops(
        roomGrid: IntArray,
        nx: Int,
        nz: Int,
        label: Int,
        originX: Float,
        originZ: Float,
        cell: Float
    ): List<List<Vec2>> {
        fun inside(ix: Int, iz: Int): Boolean =
            ix in 0 until nx && iz in 0 until nz && roomGrid[iz * nx + ix] == label

        val edges = ArrayList<Edge>()
        for (iz in 0 until nz) {
            for (ix in 0 until nx) {
                if (!inside(ix, iz)) continue
                if (!inside(ix, iz - 1)) edges.add(Edge(ix, iz, ix + 1, iz))
                if (!inside(ix + 1, iz)) edges.add(Edge(ix + 1, iz, ix + 1, iz + 1))
                if (!inside(ix, iz + 1)) edges.add(Edge(ix + 1, iz + 1, ix, iz + 1))
                if (!inside(ix - 1, iz)) edges.add(Edge(ix, iz + 1, ix, iz))
            }
        }
        if (edges.isEmpty()) return emptyList()

        fun key(x: Int, z: Int): Long = (x.toLong() shl 32) xor (z.toLong() and 0xFFFFFFFFL)
        val outgoing = HashMap<Long, MutableList<Int>>()
        edges.forEachIndexed { index, e ->
            outgoing.getOrPut(key(e.sx, e.sz)) { ArrayList() }.add(index)
        }
        val used = BooleanArray(edges.size)
        val loops = ArrayList<List<Vec2>>()

        for (startEdge in edges.indices) {
            if (used[startEdge]) continue
            val corners = ArrayList<Vec2>()
            var current = startEdge
            val startKey = key(edges[startEdge].sx, edges[startEdge].sz)
            var guard = 0
            while (!used[current] && guard++ <= edges.size + 1) {
                used[current] = true
                val e = edges[current]
                corners.add(Vec2(originX + e.sx * cell, originZ + e.sz * cell))
                val endKey = key(e.ex, e.ez)
                if (endKey == startKey) break
                val candidates = outgoing[endKey]
                var next = -1
                if (candidates != null) {
                    for (c in candidates) {
                        if (!used[c]) {
                            next = c
                            break
                        }
                    }
                }
                if (next < 0) break
                current = next
            }
            if (corners.size >= 3) {
                loops.add(mergeCollinearClosed(corners))
            }
        }
        return loops.filter { it.size >= 3 && signedArea(it) > 0.5f * cell * cell }
    }

    private fun mergeCollinearClosed(points: List<Vec2>): List<Vec2> {
        if (points.size < 3) return points
        val out = ArrayList<Vec2>(points.size)
        val n = points.size
        for (i in 0 until n) {
            val prev = points[(i - 1 + n) % n]
            val cur = points[i]
            val next = points[(i + 1) % n]
            val ax = cur.x - prev.x; val az = cur.z - prev.z
            val bx = next.x - cur.x; val bz = next.z - cur.z
            val cross = ax * bz - az * bx
            val lenA = hypot(ax.toDouble(), az.toDouble())
            val lenB = hypot(bx.toDouble(), bz.toDouble())
            if (lenA < 1e-6 || lenB < 1e-6) continue
            if (abs(cross) / (lenA * lenB) > 1e-4f) out.add(cur)
        }
        return if (out.size >= 3) out else points
    }

    private fun signedArea(poly: List<Vec2>): Float {
        var sum = 0f
        for (i in poly.indices) {
            val a = poly[i]
            val b = poly[(i + 1) % poly.size]
            sum += a.x * b.z - b.x * a.z
        }
        return 0.5f * sum
    }

    private fun simplifyClosed(points: List<Vec2>, epsilon: Float): List<Vec2> {
        if (points.size <= 4) return points
        // Split at the point farthest from points[0], simplify both halves.
        var far = 0
        var farD = -1f
        for (i in 1 until points.size) {
            val dx = points[i].x - points[0].x
            val dz = points[i].z - points[0].z
            val d = dx * dx + dz * dz
            if (d > farD) {
                farD = d
                far = i
            }
        }
        val first = rdpOpen(points.subList(0, far + 1), epsilon)
        val second = rdpOpen((points.subList(far, points.size) + points[0]), epsilon)
        val out = ArrayList<Vec2>(first.size + second.size)
        out.addAll(first.dropLast(1))
        out.addAll(second.dropLast(1))
        return if (out.size >= 3) out else points
    }

    private fun rdpOpen(points: List<Vec2>, epsilon: Float): List<Vec2> {
        if (points.size <= 2) return points
        val a = points.first()
        val b = points.last()
        var maxD = -1f
        var index = 0
        for (i in 1 until points.size - 1) {
            val d = perpendicularDistance(points[i], a, b)
            if (d > maxD) {
                maxD = d
                index = i
            }
        }
        if (maxD <= epsilon) return listOf(a, b)
        val left = rdpOpen(points.subList(0, index + 1), epsilon)
        val right = rdpOpen(points.subList(index, points.size), epsilon)
        return left.dropLast(1) + right
    }

    private fun perpendicularDistance(p: Vec2, a: Vec2, b: Vec2): Float {
        val dx = b.x - a.x
        val dz = b.z - a.z
        val len2 = dx * dx + dz * dz
        if (len2 < 1e-12f) return hypot((p.x - a.x).toDouble(), (p.z - a.z).toDouble()).toFloat()
        val t = (((p.x - a.x) * dx + (p.z - a.z) * dz) / len2).coerceIn(0f, 1f)
        val qx = a.x + dx * t
        val qz = a.z + dz * t
        return hypot((p.x - qx).toDouble(), (p.z - qz).toDouble()).toFloat()
    }

    private fun orientedExtents(poly: List<Vec2>): Pair<Float, Float> {
        if (poly.isEmpty()) return 0f to 0f
        var bestArea = Float.MAX_VALUE
        var best1 = 0f
        var best2 = 0f
        val step = Math.toRadians(0.5).toFloat()
        for (s in 0 until 180) {
            val theta = s * step
            val c = kotlin.math.cos(theta)
            val sin = kotlin.math.sin(theta)
            var min1 = Float.MAX_VALUE; var max1 = -Float.MAX_VALUE
            var min2 = Float.MAX_VALUE; var max2 = -Float.MAX_VALUE
            for (p in poly) {
                val p1 = p.x * c + p.z * sin
                val p2 = -p.x * sin + p.z * c
                if (p1 < min1) min1 = p1
                if (p1 > max1) max1 = p1
                if (p2 < min2) min2 = p2
                if (p2 > max2) max2 = p2
            }
            val e1 = max1 - min1
            val e2 = max2 - min2
            val area = e1 * e2
            if (area < bestArea - 1e-4f) {
                bestArea = area
                best1 = max(e1, e2)
                best2 = min(e1, e2)
            }
        }
        return best1 to best2
    }

    // ---- doorways ----

    private data class BoundaryEdge(
        val roomA: Int,
        val roomB: Int,
        val x: Float,
        val z: Float
    )

    private fun detectDoorways(
        roomGrid: IntArray,
        floorWalk: BooleanArray,
        nx: Int,
        nz: Int,
        originX: Float,
        originZ: Float,
        cell: Float
    ): List<SpaceDoorway> {
        val byPair = HashMap<Long, MutableList<BoundaryEdge>>()
        fun addEdge(ix: Int, iz: Int, jx: Int, jz: Int, mx: Float, mz: Float) {
            val i = iz * nx + ix
            val j = jz * nx + jx
            if (!floorWalk[i] || !floorWalk[j]) return
            val a0 = roomGrid[i]
            val b0 = roomGrid[j]
            if (a0 <= 0 || b0 <= 0 || a0 == b0) return
            val a = min(a0, b0)
            val b = max(a0, b0)
            val key = (a.toLong() shl 32) xor (b.toLong() and 0xFFFFFFFFL)
            byPair.getOrPut(key) { ArrayList() }.add(BoundaryEdge(a, b, mx, mz))
        }
        for (iz in 0 until nz) {
            for (ix in 0 until nx) {
                val i = iz * nx + ix
                if (!floorWalk[i]) continue
                if (ix + 1 < nx) {
                    addEdge(ix, iz, ix + 1, iz, originX + (ix + 1) * cell, originZ + (iz + 0.5f) * cell)
                }
                if (iz + 1 < nz) {
                    addEdge(ix, iz, ix, iz + 1, originX + (ix + 0.5f) * cell, originZ + (iz + 1) * cell)
                }
            }
        }
        val result = ArrayList<SpaceDoorway>()
        val linkDist = cell * 1.65f
        for (edges in byPair.values) {
            val n = edges.size
            if (n == 0) continue
            val parent = IntArray(n) { it }
            fun find(x: Int): Int {
                var r = x
                while (parent[r] != r) r = parent[r]
                var cur = x
                while (parent[cur] != r) {
                    val next = parent[cur]
                    parent[cur] = r
                    if (next == cur) break
                    cur = next
                }
                return r
            }
            for (i in 0 until n) {
                for (j in i + 1 until n) {
                    val dx = edges[i].x - edges[j].x
                    val dz = edges[i].z - edges[j].z
                    if (dx * dx + dz * dz <= linkDist * linkDist) {
                        val a = find(i); val b = find(j)
                        if (a != b) parent[a] = b
                    }
                }
            }
            val groups = HashMap<Int, MutableList<BoundaryEdge>>()
            for (i in 0 until n) groups.getOrPut(find(i)) { ArrayList() }.add(edges[i])
            for (g in groups.values) {
                val width = g.size * cell
                if (width < 0.35f) continue
                if (width > 6f) continue
                val cx = g.sumOf { it.x.toDouble() }.toFloat() / g.size
                val cz = g.sumOf { it.z.toDouble() }.toFloat() / g.size
                result.add(
                    SpaceDoorway(
                        id = 0,
                        roomA = g[0].roomA,
                        roomB = g[0].roomB,
                        x = cx,
                        z = cz,
                        widthM = width
                    )
                )
            }
        }
        return result.sortedWith(compareByDescending<SpaceDoorway> { it.widthM }.thenBy { it.x })
            .take(MAX_DOORWAYS)
            .mapIndexed { index, doorway -> doorway.copy(id = index + 1) }
    }

    private fun pointInTriangle2D(
        px: Float, pz: Float,
        ax: Float, az: Float, bx: Float, bz: Float, cx: Float, cz: Float
    ): Boolean {
        val d1 = (px - bx) * (az - bz) - (ax - bx) * (pz - bz)
        val d2 = (px - cx) * (bz - cz) - (bx - cx) * (pz - cz)
        val d3 = (px - ax) * (cz - az) - (cx - ax) * (pz - az)
        val hasNeg = d1 < -1e-7f || d2 < -1e-7f || d3 < -1e-7f
        val hasPos = d1 > 1e-7f || d2 > 1e-7f || d3 > 1e-7f
        return !(hasNeg && hasPos)
    }

    private fun ensureNormals(mesh: TriangleMesh) {
        val n = mesh.normals
        var nonZero = false
        for (i in n.indices step 3) {
            if (n[i] != 0f || n[i + 1] != 0f || n[i + 2] != 0f) {
                nonZero = true
                break
            }
        }
        if (!nonZero) mesh.computeNormals()
    }
}
