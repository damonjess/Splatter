package com.example.splatter.processor.room

import com.example.splatter.model.SplatPoint
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Turns captured 3D geometry and ARCore planes into a measured top-down room
 * plan.
 *
 * When enough captured 3D points exist (the fused photo mesh, or the depth
 * cloud), the room footprint is measured from them: points in the room height
 * band are rasterised into an occupancy grid, small scan gaps are closed, the
 * main connected room is kept, holes are filled and the outline is simplified.
 * This avoids raw ARCore floor planes, which can extend far past the walls or
 * label a bed or drawer top as floor.
 *
 * When there is no 3D capture, the ARCore floor planes are rasterised into a
 * 5 cm occupancy grid instead, and their boundary is traced and simplified.
 * Detected wall planes provide wall lines and the ceiling height; if no wall
 * planes were tracked, walls are inferred from the floor outline so a room
 * still gets a closed 3D model.
 *
 * Pure Kotlin — no Android/ARCore dependencies, so synthetic rooms are tested
 * on the JVM.
 */
object RoomPlanBuilder {
    const val DEFAULT_GRID_M = 0.05f
    private const val MAX_GRID_CELLS_PER_AXIS = 600

    /** Minimum 3D points needed before the captured depth is trusted for the footprint. */
    private const val DEPTH_FOOTPRINT_MIN_POINTS = 300
    private const val DEPTH_BAND_FLOOR_M = 0.15f
    private const val DEPTH_BAND_TOP_M = 0.25f
    private const val DEPTH_BOUNDS_PAD_M = 0.30f
    private const val DEPTH_CLOSE_CELLS = 3
    private const val FOOTPRINT_SIMPLIFY_M = 0.20f

    private data class FloorPoly(val points: List<Vec2>, val y: Float)
    private data class WallRaw(
        val x1: Float, val z1: Float, val x2: Float, val z2: Float,
        val heightM: Float
    )

    private class GridMask(
        val nx: Int,
        val nz: Int,
        val originX: Float,
        val originZ: Float,
        val grid: Float,
        val cells: BooleanArray
    ) {
        fun isSet(ix: Int, iz: Int): Boolean =
            ix in 0 until nx && iz in 0 until nz && cells[iz * nx + ix]
    }

    fun build(
        planes: List<CapturedPlane>,
        points: List<SplatPoint> = emptyList(),
        gridSizeM: Float = DEFAULT_GRID_M
    ): RoomPlan {
        val grid = gridSizeM.coerceIn(0.02f, 0.25f)
        val floorPlanes = planes.filter { it.kind == PlaneKind.FLOOR }
        val ceilingPlanes = planes.filter { it.kind == PlaneKind.CEILING }
        val wallPlanes = planes.filter { it.kind == PlaneKind.WALL }

        // A captured 3D depth cloud is more reliable than raw ARCore plane
        // polygons: planes can extend far past the walls, or label a bed or
        // drawer top as "floor". When enough depth geometry exists, measure
        // the room from it instead.
        buildFromDepth(points, grid, floorPlanes, wallPlanes, ceilingPlanes)?.let { return it }

        val floorPolys = floorPlanes.mapNotNull { plane ->
            val world = planePolygonWorld(plane) ?: return@mapNotNull null
            val poly = world.map { Vec2(it[0], it[2]) }
            if (poly.size < 3) return@mapNotNull null
            FloorPoly(poly, world.map { it[1] }.average().toFloat())
        }

        // Work out the floor height: tracked floor planes are authoritative,
        // otherwise the lowest slice of the depth cloud is the floor.
        val floorY: Float
        val mask: GridMask
        val usedFallback: Boolean

        if (floorPolys.isNotEmpty()) {
            floorY = floorPolys.map { it.y }.average().toFloat()
            mask = rasterizePolygons(floorPolys, grid) ?: return RoomPlan.EMPTY
            usedFallback = false
        } else {
            val fallback = rasterizePointFloor(points, grid) ?: return RoomPlan.EMPTY
            floorY = fallback.first
            mask = fallback.second
            usedFallback = true
        }

        // Drop isolated speckle so one stray cell cannot create a fake room.
        removeSmallComponents(mask, minCells = 3)
        val occupied = mask.cells.count { it }
        if (occupied == 0) return RoomPlan.EMPTY

        val rawLoops = traceBoundary(mask)
        val loops = rawLoops
            .map { simplifyClosed(it, epsilon = grid * 1.75f) }
            .filter { it.size >= 3 && abs(polygonArea(it)) >= grid * grid * 2f }
            .sortedByDescending { abs(polygonArea(it)) }
        if (loops.isEmpty()) return RoomPlan.EMPTY

        val area = occupied * grid * grid
        val (width, depth) = orientedExtents(mask, grid)

        val rawWalls = wallPlanes.mapNotNull { wallFromPlane(it) }
        val outlineWalls = buildList {
            for (loop in loops) {
                for (i in loop.indices) {
                    val a = loop[i]
                    val b = loop[(i + 1) % loop.size]
                    if (hypot((b.x - a.x).toDouble(), (b.z - a.z).toDouble()) > 0.08) {
                        add(WallRaw(a.x, a.z, b.x, b.z, 0f))
                    }
                }
            }
        }

        val height = estimateHeight(wallPlanes, rawWalls, ceilingPlanes, points, floorY)
        val walls: List<RoomWall> = if (rawWalls.isNotEmpty()) {
            mergeCollinear(rawWalls).map { w ->
                RoomWall(
                    w.x1, w.z1, w.x2, w.z2,
                    heightM = if (w.heightM in 1.2f..6f) w.heightM else height,
                    fromPlane = true
                )
            }
        } else {
            outlineWalls.map { RoomWall(it.x1, it.z1, it.x2, it.z2, height, fromPlane = false) }
        }

        return RoomPlan(
            floorLoops = loops,
            walls = walls,
            floorAreaM2 = area,
            widthM = width,
            depthM = depth,
            heightM = height,
            floorY = floorY,
            floorPlaneCount = floorPlanes.size,
            wallPlaneCount = wallPlanes.size,
            ceilingPlaneCount = ceilingPlanes.size,
            usedPointFallback = usedFallback,
            pointCloudFloorCells = if (usedFallback) occupied else 0
        )
    }

    // ---- Depth-cloud room footprint ----

    private data class FloorPlaneSample(val y: Float, val area: Float)

    /**
     * Measures the room from the captured 3D geometry: takes the points in the
     * room height band, builds an occupancy grid, closes small scan gaps,
     * keeps the main connected room, fills interior holes and takes the
     * convex outline. Returns null when there is not enough 3D capture so the
     * ARCore floor-plane path can run instead.
     */
    private fun buildFromDepth(
        points: List<SplatPoint>,
        gridSizeM: Float,
        floorPlanes: List<CapturedPlane>,
        wallPlanes: List<CapturedPlane>,
        ceilingPlanes: List<CapturedPlane>
    ): RoomPlan? {
        if (points.size < DEPTH_FOOTPRINT_MIN_POINTS) return null
        val finite = points.filter { it.x.isFinite() && it.y.isFinite() && it.z.isFinite() }
        if (finite.size < DEPTH_FOOTPRINT_MIN_POINTS) return null

        val pointFloorY = estimatePointFloorY(finite) ?: return null
        val planeFloorY = clusterFloorPlanes(floorPlanes)
        val floorY = if (planeFloorY != null && abs(planeFloorY - pointFloorY) <= 0.35f) {
            planeFloorY
        } else {
            pointFloorY
        }
        val height = estimateDepthHeight(wallPlanes, ceilingPlanes, finite, floorY)
        val yLow = floorY + DEPTH_BAND_FLOOR_M
        val yHigh = floorY + height - DEPTH_BAND_TOP_M
        if (yHigh <= yLow) return null
        val band = finite.filter { it.y in yLow..yHigh }
        if (band.size < DEPTH_FOOTPRINT_MIN_POINTS) return null

        // Robust 0.5..99.5% bounds so stray depth fragments cannot stretch the grid.
        val xs = FloatArray(band.size) { band[it].x }
        val zs = FloatArray(band.size) { band[it].z }
        xs.sort()
        zs.sort()
        fun pct(arr: FloatArray, p: Float): Float =
            arr[((arr.size - 1) * p).toInt().coerceIn(0, arr.size - 1)]
        val minX = pct(xs, 0.005f) - DEPTH_BOUNDS_PAD_M
        val maxX = pct(xs, 0.995f) + DEPTH_BOUNDS_PAD_M
        val minZ = pct(zs, 0.005f) - DEPTH_BOUNDS_PAD_M
        val maxZ = pct(zs, 0.995f) + DEPTH_BOUNDS_PAD_M
        if (maxX - minX < 0.3f || maxZ - minZ < 0.3f) return null

        val cell = maxOf(gridSizeM, maxOf(maxX - minX, maxZ - minZ) / MAX_GRID_CELLS_PER_AXIS)
        val nx = ((maxX - minX) / cell).toInt().coerceIn(1, MAX_GRID_CELLS_PER_AXIS)
        val nz = ((maxZ - minZ) / cell).toInt().coerceIn(1, MAX_GRID_CELLS_PER_AXIS)
        val counts = IntArray(nx * nz)
        for (q in band) {
            val ix = ((q.x - minX) / cell).toInt()
            val iz = ((q.z - minZ) / cell).toInt()
            if (ix in 0 until nx && iz in 0 until nz) counts[iz * nx + ix]++
        }
        val minCount = maxOf(2, band.size / 15_000)
        val mask = BooleanArray(nx * nz) { counts[it] >= minCount }
        closeMask(mask, nx, nz, DEPTH_CLOSE_CELLS)
        if (!keepLargestComponent(mask, nx, nz)) return null
        fillHoles(mask, nx, nz)
        val filledCells = mask.count { it }
        if (filledCells < 20) return null

        val occupied = ArrayList<Vec2>(filledCells)
        for (iz in 0 until nz) {
            for (ix in 0 until nx) {
                if (mask[iz * nx + ix]) {
                    occupied.add(Vec2(minX + (ix + 0.5f) * cell, minZ + (iz + 0.5f) * cell))
                }
            }
        }
        val hull = convexHull(occupied) ?: return null
        val outline = simplifyClosed(hull, maxOf(FOOTPRINT_SIMPLIFY_M, cell * 3f))
        if (outline.size < 3) return null
        val area = abs(polygonArea(outline))
        if (area < 0.5f) return null
        val (width, depth) = orientedExtentsOfPolygon(outline)
        if (width <= 0f || depth <= 0f) return null

        val outlineWalls = buildList {
            for (i in outline.indices) {
                val a = outline[i]
                val b = outline[(i + 1) % outline.size]
                if (hypot((b.x - a.x).toDouble(), (b.z - a.z).toDouble()) > 0.08) {
                    add(RoomWall(a.x, a.z, b.x, b.z, height, fromPlane = false))
                }
            }
        }
        return RoomPlan(
            floorLoops = listOf(outline),
            walls = outlineWalls,
            floorAreaM2 = area,
            widthM = width,
            depthM = depth,
            heightM = height,
            floorY = floorY,
            floorPlaneCount = floorPlanes.size,
            wallPlaneCount = wallPlanes.size,
            ceilingPlaneCount = ceilingPlanes.size,
            usedPointFallback = true,
            pointCloudFloorCells = filledCells
        )
    }

    private fun estimatePointFloorY(points: List<SplatPoint>): Float? {
        if (points.size < 20) return null
        val ys = FloatArray(points.size) { points[it].y }
        ys.sort()
        return ys[(ys.size * 0.03f).toInt().coerceIn(0, ys.size - 1)]
    }

    /**
     * Picks the floor height from the ARCore floor planes. A bed or drawer top
     * is also reported as an upward plane, so the planes are grouped by height
     * and the lowest group with a significant share of the total area wins.
     */
    private fun clusterFloorPlanes(floorPlanes: List<CapturedPlane>): Float? {
        val samples = floorPlanes.mapNotNull { plane ->
            val world = planePolygonWorld(plane) ?: return@mapNotNull null
            if (world.size < 3) return@mapNotNull null
            val y = world.map { it[1] }.average().toFloat()
            val poly = world.map { Vec2(it[0], it[2]) }
            val area = abs(polygonArea(poly))
            if (area < 0.03f) null else FloorPlaneSample(y, area)
        }.sortedBy { it.y }
        if (samples.isEmpty()) return null

        val groups = ArrayList<MutableList<FloorPlaneSample>>()
        val groupAreas = ArrayList<Float>()
        for (sample in samples) {
            val last = groups.lastOrNull()
            if (last != null && abs(sample.y - last.last().y) <= 0.25f) {
                last.add(sample)
                groupAreas[groupAreas.lastIndex] += sample.area
            } else {
                groups.add(mutableListOf(sample))
                groupAreas.add(sample.area)
            }
        }
        val maxArea = groupAreas.maxOrNull() ?: return null
        val chosenIndex = groupAreas.indexOfFirst { it >= maxArea * 0.35f }
        if (chosenIndex < 0) return null
        val chosen = groups[chosenIndex]
        val totalArea = groupAreas[chosenIndex]
        if (totalArea <= 1e-4f) return null
        return (chosen.sumOf { (it.y * it.area).toDouble() } / totalArea).toFloat()
    }

    private fun estimateDepthHeight(
        wallPlanes: List<CapturedPlane>,
        ceilingPlanes: List<CapturedPlane>,
        points: List<SplatPoint>,
        floorY: Float
    ): Float {
        val ceilYs = ceilingPlanes.mapNotNull { plane ->
            planePolygonWorld(plane)?.map { it[1] }?.average()?.toFloat()
        }
        if (ceilYs.isNotEmpty()) {
            val h = ceilYs.average().toFloat() - floorY
            if (h in 1.8f..5f) return h.coerceIn(1.8f, 4.5f)
        }
        val wallHeights = wallPlanes.mapNotNull { wall ->
            wallFromPlane(wall)?.heightM?.takeIf { it in 1.2f..6f }
        }.sorted()
        if (wallHeights.isNotEmpty()) {
            return wallHeights[wallHeights.size / 2].coerceIn(1.8f, 4.5f)
        }
        if (points.size >= 20) {
            val ys = FloatArray(points.size) { points[it].y }
            ys.sort()
            val top = ys[(ys.size * 0.98f).toInt().coerceIn(0, ys.size - 1)]
            val h = top - floorY
            if (h in 1.8f..5f) return h
        }
        return 2.4f
    }

    /** Morphological closing (dilate then erode with an 8-neighbour square). */
    private fun closeMask(mask: BooleanArray, nx: Int, nz: Int, steps: Int) {
        repeat(steps) { dilateMask(mask, nx, nz) }
        repeat(steps) { erodeMask(mask, nx, nz) }
    }

    private fun dilateMask(mask: BooleanArray, nx: Int, nz: Int) {
        val src = mask.copyOf()
        for (iz in 0 until nz) {
            for (ix in 0 until nx) {
                if (!src[iz * nx + ix]) continue
                for (dz in -1..1) {
                    val z = iz + dz
                    if (z !in 0 until nz) continue
                    for (dx in -1..1) {
                        val x = ix + dx
                        if (x !in 0 until nx) continue
                        mask[z * nx + x] = true
                    }
                }
            }
        }
    }

    private fun erodeMask(mask: BooleanArray, nx: Int, nz: Int) {
        val src = mask.copyOf()
        for (iz in 0 until nz) {
            for (ix in 0 until nx) {
                if (!src[iz * nx + ix]) continue
                var allSet = true
                for (dz in -1..1) {
                    val z = iz + dz
                    if (z !in 0 until nz) { allSet = false; break }
                    for (dx in -1..1) {
                        val x = ix + dx
                        if (x !in 0 until nx || !src[z * nx + x]) {
                            allSet = false
                            break
                        }
                    }
                    if (!allSet) break
                }
                if (!allSet) mask[iz * nx + ix] = false
            }
        }
    }

    private fun keepLargestComponent(mask: BooleanArray, nx: Int, nz: Int): Boolean {
        val seen = BooleanArray(mask.size)
        val stack = IntArray(mask.size)
        var bestStart = -1
        var bestCount = 0
        for (start in mask.indices) {
            if (!mask[start] || seen[start]) continue
            var top = 0
            var count = 0
            stack[top++] = start
            seen[start] = true
            while (top > 0) {
                val idx = stack[--top]
                count++
                val ix = idx % nx
                val iz = idx / nx
                for (dz in -1..1) {
                    val z = iz + dz
                    if (z !in 0 until nz) continue
                    for (dx in -1..1) {
                        val x = ix + dx
                        if (x !in 0 until nx) continue
                        val n = z * nx + x
                        if (mask[n] && !seen[n]) {
                            seen[n] = true
                            stack[top++] = n
                        }
                    }
                }
            }
            if (count > bestCount) {
                bestCount = count
                bestStart = start
            }
        }
        if (bestStart < 0) return false
        // Re-run the largest component to keep it and clear the rest.
        val keep = BooleanArray(mask.size)
        var top = 0
        stack[top++] = bestStart
        keep[bestStart] = true
        while (top > 0) {
            val idx = stack[--top]
            val ix = idx % nx
            val iz = idx / nx
            for (dz in -1..1) {
                val z = iz + dz
                if (z !in 0 until nz) continue
                for (dx in -1..1) {
                    val x = ix + dx
                    if (x !in 0 until nx) continue
                    val n = z * nx + x
                    if (mask[n] && !keep[n]) {
                        keep[n] = true
                        stack[top++] = n
                    }
                }
            }
        }
        System.arraycopy(keep, 0, mask, 0, mask.size)
        return true
    }

    /** Fills empty cells that are enclosed by the mask (not reachable from the grid border). */
    private fun fillHoles(mask: BooleanArray, nx: Int, nz: Int) {
        val outside = BooleanArray(mask.size)
        val stack = IntArray(mask.size)
        var top = 0
        fun push(idx: Int) {
            if (!mask[idx] && !outside[idx]) {
                outside[idx] = true
                stack[top++] = idx
            }
        }
        for (ix in 0 until nx) {
            push(ix)
            push((nz - 1) * nx + ix)
        }
        for (iz in 0 until nz) {
            push(iz * nx)
            push(iz * nx + nx - 1)
        }
        while (top > 0) {
            val idx = stack[--top]
            val ix = idx % nx
            val iz = idx / nx
            if (ix > 0) push(idx - 1)
            if (ix < nx - 1) push(idx + 1)
            if (iz > 0) push(idx - nx)
            if (iz < nz - 1) push(idx + nx)
        }
        for (i in mask.indices) {
            if (!mask[i] && !outside[i]) mask[i] = true
        }
    }

    /** Monotone-chain convex hull, returned counter-clockwise without duplicates. */
    private fun convexHull(points: List<Vec2>): List<Vec2>? {
        if (points.size < 3) return null
        val sorted = points.sortedWith(compareBy<Vec2> { it.x }.thenBy { it.z })
        fun cross(o: Vec2, a: Vec2, b: Vec2): Float =
            (a.x - o.x) * (b.z - o.z) - (a.z - o.z) * (b.x - o.x)
        val lower = ArrayList<Vec2>()
        for (p in sorted) {
            while (lower.size >= 2 && cross(lower[lower.size - 2], lower[lower.size - 1], p) <= 0f) {
                lower.removeAt(lower.size - 1)
            }
            lower.add(p)
        }
        val upper = ArrayList<Vec2>()
        for (i in sorted.indices.reversed()) {
            val p = sorted[i]
            while (upper.size >= 2 && cross(upper[upper.size - 2], upper[upper.size - 1], p) <= 0f) {
                upper.removeAt(upper.size - 1)
            }
            upper.add(p)
        }
        lower.removeAt(lower.size - 1)
        upper.removeAt(upper.size - 1)
        val hull = lower + upper
        return if (hull.size >= 3) hull else null
    }

    private fun orientedExtentsOfPolygon(poly: List<Vec2>): Pair<Float, Float> {
        if (poly.isEmpty()) return 0f to 0f
        var bestArea = Float.MAX_VALUE
        var bestW = 0f
        var bestD = 0f
        val stepRad = Math.toRadians(0.5).toFloat()
        for (step in 0 until 180) {
            val theta = step * stepRad
            val c = cos(theta)
            val s = sin(theta)
            var min1 = Float.MAX_VALUE; var max1 = -Float.MAX_VALUE
            var min2 = Float.MAX_VALUE; var max2 = -Float.MAX_VALUE
            for (p in poly) {
                val p1 = p.x * c + p.z * s
                val p2 = -p.x * s + p.z * c
                if (p1 < min1) min1 = p1
                if (p1 > max1) max1 = p1
                if (p2 < min2) min2 = p2
                if (p2 > max2) max2 = p2
            }
            val e1 = max1 - min1
            val e2 = max2 - min2
            val area = e1 * e2
            if (area < bestArea - 1e-4f || (abs(area - bestArea) <= 1e-4f && max(e1, e2) > bestW)) {
                bestArea = area
                bestW = max(e1, e2)
                bestD = min(e1, e2)
            }
        }
        return bestW to bestD
    }

    // ---- ARCore plane helpers ----

    private fun transform(pose: FloatArray, x: Float, y: Float, z: Float): FloatArray =
        floatArrayOf(
            pose[0] * x + pose[4] * y + pose[8] * z + pose[12],
            pose[1] * x + pose[5] * y + pose[9] * z + pose[13],
            pose[2] * x + pose[6] * y + pose[10] * z + pose[14]
        )

    private fun planePolygonWorld(plane: CapturedPlane): List<FloatArray>? {
        if (plane.pose.size < 16) return null
        val localPairs = ArrayList<Pair<Float, Float>>()
        var i = 0
        while (i + 1 < plane.polygon.size) {
            localPairs.add(plane.polygon[i] to plane.polygon[i + 1])
            i += 2
        }
        if (localPairs.size < 3 && plane.extentX > 0.02f && plane.extentZ > 0.02f) {
            val hx = plane.extentX * 0.5f
            val hz = plane.extentZ * 0.5f
            localPairs.clear()
            localPairs.add(-hx to -hz)
            localPairs.add(hx to -hz)
            localPairs.add(hx to hz)
            localPairs.add(-hx to hz)
        }
        if (localPairs.size < 3) return null
        return localPairs.map { (x, z) -> transform(plane.pose, x, 0f, z) }
    }

    private fun wallFromPlane(plane: CapturedPlane): WallRaw? {
        val world = planePolygonWorld(plane) ?: return null
        if (world.size < 3) return null
        var bestA = 0
        var bestB = 1
        var bestD = -1f
        for (a in world.indices) {
            for (b in a + 1 until world.size) {
                val dx = world[a][0] - world[b][0]
                val dz = world[a][2] - world[b][2]
                val d = dx * dx + dz * dz
                if (d > bestD) {
                    bestD = d
                    bestA = a
                    bestB = b
                }
            }
        }
        val length = kotlin.math.sqrt(bestD)
        if (length < 0.15f) return null
        val ys = world.map { it[1] }
        val height = (ys.maxOrNull() ?: 0f) - (ys.minOrNull() ?: 0f)
        return WallRaw(
            world[bestA][0], world[bestA][2],
            world[bestB][0], world[bestB][2],
            height
        )
    }

    // ---- Rasterisation ----

    private fun rasterizePolygons(polys: List<FloorPoly>, grid: Float): GridMask? {
        var minX = Float.MAX_VALUE
        var minZ = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxZ = -Float.MAX_VALUE
        for (poly in polys) {
            for (p in poly.points) {
                if (p.x < minX) minX = p.x
                if (p.x > maxX) maxX = p.x
                if (p.z < minZ) minZ = p.z
                if (p.z > maxZ) maxZ = p.z
            }
        }
        if (minX > maxX || minZ > maxZ) return null

        val originX = kotlin.math.floor(minX / grid).toFloat() * grid - grid
        val originZ = kotlin.math.floor(minZ / grid).toFloat() * grid - grid
        val nx = (kotlin.math.ceil((maxX - originX) / grid).toInt() + 2).coerceIn(1, MAX_GRID_CELLS_PER_AXIS)
        val nz = (kotlin.math.ceil((maxZ - originZ) / grid).toInt() + 2).coerceIn(1, MAX_GRID_CELLS_PER_AXIS)
        val cells = BooleanArray(nx * nz)

        for (poly in polys) {
            val pts = poly.points
            var pMinX = Float.MAX_VALUE; var pMaxX = -Float.MAX_VALUE
            var pMinZ = Float.MAX_VALUE; var pMaxZ = -Float.MAX_VALUE
            for (p in pts) {
                if (p.x < pMinX) pMinX = p.x
                if (p.x > pMaxX) pMaxX = p.x
                if (p.z < pMinZ) pMinZ = p.z
                if (p.z > pMaxZ) pMaxZ = p.z
            }
            val ix0 = kotlin.math.floor((pMinX - originX) / grid).toInt().coerceIn(0, nx - 1)
            val ix1 = kotlin.math.ceil((pMaxX - originX) / grid).toInt().coerceIn(0, nx - 1)
            val iz0 = kotlin.math.floor((pMinZ - originZ) / grid).toInt().coerceIn(0, nz - 1)
            val iz1 = kotlin.math.ceil((pMaxZ - originZ) / grid).toInt().coerceIn(0, nz - 1)
            for (iz in iz0..iz1) {
                val z = originZ + (iz + 0.5f) * grid
                for (ix in ix0..ix1) {
                    if (cells[iz * nx + ix]) continue
                    val x = originX + (ix + 0.5f) * grid
                    if (pointInPolygon(x, z, pts)) cells[iz * nx + ix] = true
                }
            }
        }
        return GridMask(nx, nz, originX, originZ, grid, cells)
    }

    /** Floor fallback from the depth cloud when ARCore tracked no floor plane. */
    private fun rasterizePointFloor(points: List<SplatPoint>, grid: Float): Pair<Float, GridMask>? {
        if (points.size < 12) return null
        val ys = points.map { it.y }.sorted()
        val floorY = ys[(ys.size * 0.03f).toInt().coerceIn(0, ys.size - 1)]
        var slab = points.filter { abs(it.y - floorY) <= 0.15f }
        if (slab.size < 12) slab = points.filter { it.y <= floorY + 0.40f }
        if (slab.size < 12) return null

        var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
        var minZ = Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
        for (p in slab) {
            if (p.x < minX) minX = p.x
            if (p.x > maxX) maxX = p.x
            if (p.z < minZ) minZ = p.z
            if (p.z > maxZ) maxZ = p.z
        }
        if (maxX - minX < 0.15f || maxZ - minZ < 0.15f) return null
        // Reject absurd extents (tracking drift or far background noise).
        if (maxX - minX > 25f || maxZ - minZ > 25f) {
            val cx = slab.map { it.x }.average().toFloat()
            val cz = slab.map { it.z }.average().toFloat()
            slab = slab.filter { abs(it.x - cx) <= 8f && abs(it.z - cz) <= 8f }
            if (slab.size < 12) return null
            minX = slab.minOf { it.x }; maxX = slab.maxOf { it.x }
            minZ = slab.minOf { it.z }; maxZ = slab.maxOf { it.z }
        }

        val originX = kotlin.math.floor(minX / grid).toFloat() * grid - 2f * grid
        val originZ = kotlin.math.floor(minZ / grid).toFloat() * grid - 2f * grid
        val nx = (kotlin.math.ceil((maxX - originX) / grid).toInt() + 4).coerceIn(1, MAX_GRID_CELLS_PER_AXIS)
        val nz = (kotlin.math.ceil((maxZ - originZ) / grid).toInt() + 4).coerceIn(1, MAX_GRID_CELLS_PER_AXIS)
        val cells = BooleanArray(nx * nz)
        for (p in slab) {
            val ix = kotlin.math.floor((p.x - originX) / grid).toInt()
            val iz = kotlin.math.floor((p.z - originZ) / grid).toInt()
            if (ix in 0 until nx && iz in 0 until nz) cells[iz * nx + ix] = true
        }
        val mask = GridMask(nx, nz, originX, originZ, grid, cells)
        morph(mask, dilate = true, steps = 2)
        morph(mask, dilate = false, steps = 2)
        return floorY to mask
    }

    private fun morph(mask: GridMask, dilate: Boolean, steps: Int) {
        repeat(steps) {
            val src = mask.cells.copyOf()
            for (iz in 0 until mask.nz) {
                for (ix in 0 until mask.nx) {
                    val here = src[iz * mask.nx + ix]
                    if (dilate) {
                        if (!here && (
                                (ix > 0 && src[iz * mask.nx + ix - 1]) ||
                                    (ix < mask.nx - 1 && src[iz * mask.nx + ix + 1]) ||
                                    (iz > 0 && src[(iz - 1) * mask.nx + ix]) ||
                                    (iz < mask.nz - 1 && src[(iz + 1) * mask.nx + ix])
                                )
                        ) mask.cells[iz * mask.nx + ix] = true
                    } else if (here) {
                        val edges = (ix == 0 || !src[iz * mask.nx + ix - 1]) ||
                            (ix == mask.nx - 1 || !src[iz * mask.nx + ix + 1]) ||
                            (iz == 0 || !src[(iz - 1) * mask.nx + ix]) ||
                            (iz == mask.nz - 1 || !src[(iz + 1) * mask.nx + ix])
                        if (edges) mask.cells[iz * mask.nx + ix] = false
                    }
                }
            }
        }
    }

    private fun removeSmallComponents(mask: GridMask, minCells: Int) {
        val nx = mask.nx
        val nz = mask.nz
        val seen = BooleanArray(mask.cells.size)
        val stack = IntArray(mask.cells.size)
        val component = IntArray(mask.cells.size)
        for (start in mask.cells.indices) {
            if (!mask.cells[start] || seen[start]) continue
            var top = 0
            var count = 0
            stack[top++] = start
            seen[start] = true
            while (top > 0) {
                val idx = stack[--top]
                component[count++] = idx
                val ix = idx % nx
                val iz = idx / nx
                if (ix > 0) { val n = idx - 1; if (mask.cells[n] && !seen[n]) { seen[n] = true; stack[top++] = n } }
                if (ix < nx - 1) { val n = idx + 1; if (mask.cells[n] && !seen[n]) { seen[n] = true; stack[top++] = n } }
                if (iz > 0) { val n = idx - nx; if (mask.cells[n] && !seen[n]) { seen[n] = true; stack[top++] = n } }
                if (iz < nz - 1) { val n = idx + nx; if (mask.cells[n] && !seen[n]) { seen[n] = true; stack[top++] = n } }
            }
            if (count < minCells) {
                for (i in 0 until count) mask.cells[component[i]] = false
            }
        }
    }

    // ---- Boundary tracing + simplification ----

    private data class GEdge(val x1: Int, val z1: Int, val x2: Int, val z2: Int)

    private fun traceBoundary(mask: GridMask): List<List<Vec2>> {
        val nx = mask.nx
        val edges = ArrayList<GEdge>()
        for (iz in 0 until mask.nz) {
            for (ix in 0 until nx) {
                if (!mask.isSet(ix, iz)) continue
                if (!mask.isSet(ix, iz - 1)) edges.add(GEdge(ix, iz, ix + 1, iz))
                if (!mask.isSet(ix + 1, iz)) edges.add(GEdge(ix + 1, iz, ix + 1, iz + 1))
                if (!mask.isSet(ix, iz + 1)) edges.add(GEdge(ix + 1, iz + 1, ix, iz + 1))
                if (!mask.isSet(ix - 1, iz)) edges.add(GEdge(ix, iz + 1, ix, iz))
            }
        }
        if (edges.isEmpty()) return emptyList()

        fun key(x: Int, z: Int): Long = (x.toLong() shl 32) xor (z.toLong() and 0xFFFFFFFFL)
        val outgoing = HashMap<Long, MutableList<Int>>()
        for ((i, e) in edges.withIndex()) {
            outgoing.getOrPut(key(e.x1, e.z1)) { mutableListOf() }.add(i)
        }
        val used = BooleanArray(edges.size)
        val loops = ArrayList<List<Vec2>>()

        for (startIdx in edges.indices) {
            if (used[startIdx]) continue
            val start = edges[startIdx]
            val pts = ArrayList<Vec2>()
            pts.add(Vec2(mask.originX + start.x1 * mask.grid, mask.originZ + start.z1 * mask.grid))
            var curIdx = startIdx
            var guard = 0
            while (guard++ <= edges.size + 2) {
                val cur = edges[curIdx]
                used[curIdx] = true
                pts.add(Vec2(mask.originX + cur.x2 * mask.grid, mask.originZ + cur.z2 * mask.grid))
                if (cur.x2 == start.x1 && cur.z2 == start.z1) break
                val candidates = outgoing[key(cur.x2, cur.z2)]?.filter { !used[it] } ?: emptyList()
                if (candidates.isEmpty()) break
                val nextIdx: Int
                if (candidates.size == 1) {
                    nextIdx = candidates[0]
                } else {
                    val inDx = cur.x2 - cur.x1
                    val inDz = cur.z2 - cur.z1
                    // At a diagonal touch choose the sharpest clockwise turn so
                    // the two floor regions become separate clean loops.
                    nextIdx = candidates.maxByOrNull { idx ->
                        val e = edges[idx]
                        inDx * (e.z2 - e.z1) - inDz * (e.x2 - e.x1)
                    }!!
                }
                curIdx = nextIdx
            }
            // The tracing ends by repeating the start point; drop it.
            if (pts.size >= 4) {
                pts.removeAt(pts.size - 1)
                loops.add(pts)
            }
        }
        return loops
    }

    private fun simplifyClosed(points: List<Vec2>, epsilon: Float): List<Vec2> {
        // 1. Remove duplicates and collinear grid-step points.
        val compact = ArrayList<Vec2>(points.size)
        for (p in points) {
            if (compact.isEmpty() || distance(compact.last(), p) > 1e-6f) compact.add(p)
        }
        if (compact.size > 1 && distance(compact.first(), compact.last()) < 1e-6f) {
            compact.removeAt(compact.size - 1)
        }
        if (compact.size <= 3) return compact

        val collinear = ArrayList<Vec2>(compact.size)
        for (i in compact.indices) {
            val prev = compact[(i - 1 + compact.size) % compact.size]
            val cur = compact[i]
            val next = compact[(i + 1) % compact.size]
            val cross = (cur.x - prev.x) * (next.z - cur.z) - (cur.z - prev.z) * (next.x - cur.x)
            if (abs(cross) > 1e-7f) collinear.add(cur)
        }
        if (collinear.size <= 3) return collinear

        // 2. Closed Ramer-Douglas-Peucker using the point farthest from p0.
        val farIdx = collinear.indices.maxByOrNull { distance2(collinear[0], collinear[it]) } ?: 0
        if (farIdx == 0) return collinear
        val chain1 = collinear.subList(0, farIdx + 1)
        val chain2 = ArrayList<Vec2>(collinear.size - farIdx + 1).apply {
            addAll(collinear.subList(farIdx, collinear.size))
            add(collinear[0])
        }
        val s1 = rdp(chain1, epsilon)
        val s2 = rdp(chain2, epsilon)
        val merged = ArrayList<Vec2>(s1.size + s2.size)
        merged.addAll(s1)
        for (i in 1 until s2.size - 1) merged.add(s2[i])
        return merged
    }

    private fun rdp(points: List<Vec2>, epsilon: Float): List<Vec2> {
        if (points.size <= 2) return points
        val a = points.first()
        val b = points.last()
        var maxDist = -1f
        var index = -1
        for (i in 1 until points.size - 1) {
            val d = perpendicularDistance(points[i], a, b)
            if (d > maxDist) {
                maxDist = d
                index = i
            }
        }
        if (maxDist <= epsilon || index < 0) return listOf(a, b)
        val left = rdp(points.subList(0, index + 1), epsilon)
        val right = rdp(points.subList(index, points.size), epsilon)
        return left.dropLast(1) + right
    }

    private fun perpendicularDistance(p: Vec2, a: Vec2, b: Vec2): Float {
        val dx = b.x - a.x
        val dz = b.z - a.z
        val len = hypot(dx.toDouble(), dz.toDouble()).toFloat()
        if (len < 1e-6f) return distance(p, a)
        return abs(dz * (p.x - a.x) - dx * (p.z - a.z)) / len
    }

    // ---- Measurements ----

    /**
     * Overall room dimensions from the minimum-area oriented bounding box of
     * the floor cells (a 0.5° sweep is plenty accurate and, unlike a PCA box,
     * does not turn an L-shaped room's overall size into its diagonal).
     */
    private fun orientedExtents(mask: GridMask, grid: Float): Pair<Float, Float> {
        val xs = ArrayList<Float>()
        val zs = ArrayList<Float>()
        for (iz in 0 until mask.nz) {
            for (ix in 0 until mask.nx) {
                if (!mask.isSet(ix, iz)) continue
                xs.add(mask.originX + (ix + 0.5f) * grid)
                zs.add(mask.originZ + (iz + 0.5f) * grid)
            }
        }
        if (xs.isEmpty()) return 0f to 0f
        var bestArea = Float.MAX_VALUE
        var bestW = 0f
        var bestD = 0f
        val stepRad = Math.toRadians(0.5).toFloat()
        for (step in 0 until 180) {
            val theta = step * stepRad
            val c = cos(theta)
            val s = sin(theta)
            var min1 = Float.MAX_VALUE; var max1 = -Float.MAX_VALUE
            var min2 = Float.MAX_VALUE; var max2 = -Float.MAX_VALUE
            for (i in xs.indices) {
                val p1 = xs[i] * c + zs[i] * s
                val p2 = -xs[i] * s + zs[i] * c
                if (p1 < min1) min1 = p1
                if (p1 > max1) max1 = p1
                if (p2 < min2) min2 = p2
                if (p2 > max2) max2 = p2
            }
            val e1 = max1 - min1 + grid
            val e2 = max2 - min2 + grid
            val area = e1 * e2
            if (area < bestArea - 1e-4f || (abs(area - bestArea) <= 1e-4f && max(e1, e2) > bestW)) {
                bestArea = area
                bestW = max(e1, e2)
                bestD = min(e1, e2)
            }
        }
        return bestW to bestD
    }

    private fun estimateHeight(
        wallPlanes: List<CapturedPlane>,
        rawWalls: List<WallRaw>,
        ceilingPlanes: List<CapturedPlane>,
        points: List<SplatPoint>,
        floorY: Float
    ): Float {
        val planeHeights = rawWalls.map { it.heightM }.filter { it in 1.5f..6f }.sorted()
        if (planeHeights.isNotEmpty()) {
            return planeHeights[planeHeights.size / 2].coerceIn(1.8f, 4.5f)
        }
        if (ceilingPlanes.isNotEmpty()) {
            val ceilYs = ceilingPlanes.mapNotNull { plane ->
                planePolygonWorld(plane)?.map { it[1] }?.average()?.toFloat()
            }
            val h = if (ceilYs.isNotEmpty()) ceilYs.average().toFloat() - floorY else 0f
            if (h in 1.8f..5f) return h
        }
        if (points.size >= 20) {
            val ys = points.map { it.y }.sorted()
            val top = ys[(ys.size * 0.98f).toInt().coerceIn(0, ys.size - 1)]
            val h = top - floorY
            if (h in 1.8f..5f) return h
        }
        return 2.4f
    }

    private fun mergeCollinear(walls: List<WallRaw>): List<WallRaw> {
        val result = ArrayList<WallRaw>()
        for (wall in walls.sortedByDescending { hypot((it.x2 - it.x1).toDouble(), (it.z2 - it.z1).toDouble()) }) {
            var mergedInto: Int = -1
            var mergedWall: WallRaw? = null
            for (i in result.indices) {
                val m = tryMerge(result[i], wall)
                if (m != null) {
                    mergedInto = i
                    mergedWall = m
                    break
                }
            }
            if (mergedInto >= 0) result[mergedInto] = mergedWall!!
            else result.add(wall)
        }
        return result
    }

    private fun tryMerge(a: WallRaw, b: WallRaw): WallRaw? {
        val adx = a.x2 - a.x1; val adz = a.z2 - a.z1
        val bdx = b.x2 - b.x1; val bdz = b.z2 - b.z1
        val lenA = hypot(adx.toDouble(), adz.toDouble()).toFloat()
        val lenB = hypot(bdx.toDouble(), bdz.toDouble()).toFloat()
        if (lenA < 0.05f || lenB < 0.05f) return null
        val dirX = adx / lenA; val dirZ = adz / lenA
        val cosAngle = abs(dirX * bdx / lenB + dirZ * bdz / lenB)
        if (cosAngle < 0.9945f) return null // ~6 degrees
        val nx = -dirZ; val nz = dirX
        val d1 = abs((b.x1 - a.x1) * nx + (b.z1 - a.z1) * nz)
        val d2 = abs((b.x2 - a.x1) * nx + (b.z2 - a.z1) * nz)
        if (max(d1, d2) > 0.14f) return null

        val tb1 = (b.x1 - a.x1) * dirX + (b.z1 - a.z1) * dirZ
        val tb2 = (b.x2 - a.x1) * dirX + (b.z2 - a.z1) * dirZ
        val loB = min(tb1, tb2)
        val hiB = max(tb1, tb2)
        if (hiB < -0.25f || loB > lenA + 0.25f) return null
        val lo = min(0f, loB)
        val hi = max(lenA, hiB)
        return WallRaw(
            x1 = a.x1 + dirX * lo,
            z1 = a.z1 + dirZ * lo,
            x2 = a.x1 + dirX * hi,
            z2 = a.z1 + dirZ * hi,
            heightM = max(a.heightM, b.heightM)
        )
    }

    // ---- Small geometry helpers ----

    private fun pointInPolygon(x: Float, z: Float, poly: List<Vec2>): Boolean {
        var inside = false
        var j = poly.size - 1
        for (i in poly.indices) {
            val xi = poly[i].x; val zi = poly[i].z
            val xj = poly[j].x; val zj = poly[j].z
            val crosses = ((zi > z) != (zj > z)) &&
                (x < (xj - xi) * (z - zi) / (zj - zi + 1e-12f) + xi)
            if (crosses) inside = !inside
            j = i
        }
        return inside
    }

    fun polygonArea(poly: List<Vec2>): Float {
        if (poly.size < 3) return 0f
        var sum = 0f
        for (i in poly.indices) {
            val a = poly[i]
            val b = poly[(i + 1) % poly.size]
            sum += a.x * b.z - b.x * a.z
        }
        return 0.5f * sum
    }

    private fun distance(a: Vec2, b: Vec2): Float =
        hypot((a.x - b.x).toDouble(), (a.z - b.z).toDouble()).toFloat()

    private fun distance2(a: Vec2, b: Vec2): Float {
        val dx = a.x - b.x; val dz = a.z - b.z
        return dx * dx + dz * dz
    }
}
