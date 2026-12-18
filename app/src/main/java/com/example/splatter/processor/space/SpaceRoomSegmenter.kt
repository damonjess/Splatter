package com.example.splatter.processor.space

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Splits a connected Space footprint into rooms.
 *
 * Room seeds come from eroding the free area (footprint minus credible
 * separating walls), so a doorway between two real rooms breaks the seeds
 * while an open room does not. A candidate split is kept only when credible
 * wall (or doorway header) evidence supports the boundary between the two
 * candidate rooms. Unsupported splits are merged back, and small rooms merge
 * into a neighbour instead of becoming extra rooms. A small detached fragment
 * with no neighbour is dropped.
 *
 * Pure Kotlin, shared by [SpaceLayoutBuilder] and [SpaceLiveTracker].
 */
internal object SpaceRoomSegmenter {
    /** Rooms smaller than this are merged or dropped unless they are the only room. */
    const val DEFAULT_MIN_ROOM_AREA_M2 = 1.0f
    const val MIN_CORE_CELLS = 3

    /** Wall classification heights relative to the floor. */
    const val WALL_BASE_MAX_M = 0.85f
    const val WALL_HEADER_MIN_BOTTOM_M = 1.65f
    const val WALL_MIN_HEIGHT_M = 1.60f
    const val WALL_TOP_BELOW_CEILING_M = 0.60f
    const val WALL_MIN_EXTENT_M = 1.0f

    /** A room boundary must have wall/header evidence along at least this share. */
    const val DEFAULT_MIN_WALL_SUPPORT = 0.60f
    /**
     * An unsupported gap that reaches the outer footprint and is longer than
     * this is an open passage or a furniture gap, not a doorway between rooms.
     * Short gaps at wall corners are tolerated because depth frames often miss
     * the last few centimetres of a wall end.
     */
    const val DEFAULT_MAX_EXTERIOR_GAP_M = 0.45f
    /** Total unsupported length at both outer ends of a boundary. */
    const val DEFAULT_MAX_TOTAL_EXTERIOR_GAP_M = 0.55f
    private const val TERMINAL_MARGIN_CELLS = 5
    private const val WALL_PROXIMITY_CELLS = 1

    data class Result(val labels: IntArray, val roomCount: Int)

    /**
     * @param footprint observed/filled space footprint.
     * @param wall credible floor-to-ceiling separating walls. These cells are
     *   removed from free space before seeding rooms.
     * @param evidence wall plus doorway-header cells. Used to validate a
     *   candidate boundary; default is [wall].
     * @param excluded solid object footprints (for example the top of a tall
     *   wardrobe). They are not room seeds, so furniture cannot become a room.
     * @param observedFloor floor cells with real depth. A candidate region
     *   with no observed floor (for example the unobserved inside of a
     *   wardrobe) is merged into a neighbour and never becomes a room.
     * @param minRoomAreaM2 regions below this area merge into a neighbour, or
     *   are dropped when detached.
     */
    fun segment(
        footprint: BooleanArray,
        wall: BooleanArray,
        nx: Int,
        nz: Int,
        cell: Float,
        erodeSteps: Int,
        maxRooms: Int,
        evidence: BooleanArray = wall,
        excluded: BooleanArray? = null,
        observedFloor: BooleanArray? = null,
        minRoomAreaM2: Float = DEFAULT_MIN_ROOM_AREA_M2,
        minCoreCells: Int = MIN_CORE_CELLS,
        minWallSupport: Float = DEFAULT_MIN_WALL_SUPPORT,
        maxExteriorGapM: Float = DEFAULT_MAX_EXTERIOR_GAP_M,
        maxTotalExteriorGapM: Float = DEFAULT_MAX_TOTAL_EXTERIOR_GAP_M
    ): Result {
        val total = nx * nz
        if (total == 0 || footprint.size != total || wall.size != total) {
            return Result(IntArray(total), 0)
        }
        // Object tops can be sampled sparsely; close small holes so a tall
        // wardrobe interior cannot keep a seed cell and become a room.
        val blocked = excluded?.let { src ->
            src.copyOf().also { SpaceGrid.close(it, nx, nz, 2, eight = true) }
        }
        val free = BooleanArray(total) {
            footprint[it] && !wall[it] && (blocked == null || !blocked[it])
        }
        val seeds = IntArray(total)
        var nextSeed = 1

        // ---- room cores from eroded free space ----
        val cores = free.copyOf()
        SpaceGrid.erode(cores, nx, nz, erodeSteps, eight = false)
        val (coreLabels, coreSizes) = SpaceGrid.labelComponents(cores, nx, nz, eight = false)
        val (freeLabels, freeSizes) = SpaceGrid.labelComponents(free, nx, nz, eight = true)
        val keptCore = IntArray(coreSizes.size)
        for (cl in 1 until coreSizes.size) {
            if (coreSizes[cl] >= minCoreCells) keptCore[cl] = nextSeed++
        }
        val handledFree = BooleanArray(freeSizes.size)
        for (i in 0 until total) {
            val cl = coreLabels[i]
            if (cl != 0 && keptCore[cl] != 0) {
                seeds[i] = keptCore[cl]
                handledFree[freeLabels[i]] = true
            }
        }

        // Free components too narrow to hold a core still get one seed near
        // their middle. This keeps narrow connected rooms intact; small
        // isolated patches are removed later by the area threshold.
        for (fc in 1 until freeSizes.size) {
            if (handledFree[fc] || freeSizes[fc] == 0) continue
            var sx = 0.0
            var sz = 0.0
            var count = 0
            for (i in 0 until total) {
                if (freeLabels[i] == fc) {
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
                if (freeLabels[i] == fc) {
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

        if (nextSeed == 1) {
            // No free cell had a seed (rare: footprint covered by wall cells).
            val first = footprint.indexOfFirst { it }
            if (first < 0) return Result(IntArray(total), 0)
            seeds[first] = nextSeed++
        }

        // ---- flood labels over free space, then over the full footprint ----
        val walkLabels = seeds.copyOf()
        SpaceGrid.floodFillLabels(walkLabels, free, nx, nz)
        val roomGrid = walkLabels.copyOf()
        SpaceGrid.floodFillLabels(roomGrid, footprint, nx, nz)
        for (i in 0 until total) {
            if (!footprint[i]) roomGrid[i] = 0
        }
        compactLabels(roomGrid)

        // ---- merge candidate rooms without credible wall support ----
        mergeUnsupported(
            roomGrid, footprint, evidence, nx, nz, cell,
            minWallSupport, maxExteriorGapM, maxTotalExteriorGapM
        )

        // ---- merge regions with no observed floor, merge/drop small ones ----
        mergeUnobservedRegions(roomGrid, footprint, observedFloor, nx, nz)
        mergeSmallRegions(roomGrid, footprint, nx, nz, cell, minRoomAreaM2)
        enforceMaxRooms(roomGrid, footprint, nx, nz, maxRooms.coerceAtLeast(1))

        compactLabels(roomGrid)
        val roomCount = roomGrid.maxOrNull() ?: 0
        return Result(roomGrid, roomCount)
    }

    private class ContactStats(
        var edges: Int = 0,
        var supported: Int = 0,
        var maxExteriorGapM: Float = 0f,
        var totalExteriorGapM: Float = 0f,
        val unsupported: MutableList<ContactEdge> = ArrayList()
    )

    private class ContactEdge(val a: Int, val b: Int, val terminal: Boolean)

    private fun pairKey(a: Int, b: Int): Long {
        val lo = minOf(a, b).toLong()
        val hi = maxOf(a, b).toLong()
        return (lo shl 32) xor (hi and 0xFFFFFFFFL)
    }

    private fun mergeUnsupported(
        labels: IntArray,
        footprint: BooleanArray,
        evidence: BooleanArray,
        nx: Int,
        nz: Int,
        cell: Float,
        minWallSupport: Float,
        maxExteriorGapM: Float,
        maxTotalExteriorGapM: Float
    ) {
        var maxLabel = labels.maxOrNull() ?: 0
        if (maxLabel <= 1) return
        val total = labels.size
        val guardedRounds = maxLabel + 1
        for (round in 0 until guardedRounds) {
            val stats = collectContactStats(labels, footprint, evidence, nx, nz, cell)
            if (stats.isEmpty()) return
            val parent = IntArray(maxLabel + 1) { it }
            fun find(x: Int): Int {
                var r = x
                while (parent[r] != r) r = parent[r]
                var cur = x
                while (parent[cur] != r) {
                    val next = parent[cur]
                    parent[cur] = r
                    cur = next
                }
                return r
            }
            var merges = 0
            for ((key, s) in stats) {
                val a = (key ushr 32).toInt()
                val b = (key and 0xFFFFFFFFL).toInt()
                if (a == b || s.edges == 0) continue
                val support = s.supported.toFloat() / s.edges
                val ok = support >= minWallSupport &&
                    s.maxExteriorGapM <= maxExteriorGapM &&
                    s.totalExteriorGapM <= maxTotalExteriorGapM
                if (!ok) {
                    val ra = find(a)
                    val rb = find(b)
                    if (ra != rb) {
                        parent[rb] = ra
                        merges++
                    }
                }
            }
            if (merges == 0) return
            for (i in 0 until total) {
                val l = labels[i]
                if (l > 0) labels[i] = find(l)
            }
            compactLabels(labels)
            maxLabel = labels.maxOrNull() ?: 0
            if (maxLabel <= 1) return
        }
    }

    private fun collectContactStats(
        labels: IntArray,
        footprint: BooleanArray,
        evidence: BooleanArray,
        nx: Int,
        nz: Int,
        cell: Float
    ): Map<Long, ContactStats> {
        val out = HashMap<Long, ContactStats>()
        fun evidenceNear(i: Int, j: Int): Boolean {
            for (cellIdx in intArrayOf(i, j)) {
                val ix = cellIdx % nx
                val iz = cellIdx / nx
                for (dz in -WALL_PROXIMITY_CELLS..WALL_PROXIMITY_CELLS) {
                    val z = iz + dz
                    if (z !in 0 until nz) continue
                    for (dx in -WALL_PROXIMITY_CELLS..WALL_PROXIMITY_CELLS) {
                        val x = ix + dx
                        if (x !in 0 until nx) continue
                        if (evidence[z * nx + x]) return true
                    }
                }
            }
            return false
        }
        fun nearExterior(cellIdx: Int): Boolean {
            val ix = cellIdx % nx
            val iz = cellIdx / nx
            for (dz in -TERMINAL_MARGIN_CELLS..TERMINAL_MARGIN_CELLS) {
                val z = iz + dz
                for (dx in -TERMINAL_MARGIN_CELLS..TERMINAL_MARGIN_CELLS) {
                    val x = ix + dx
                    if (x !in 0 until nx || z !in 0 until nz || !footprint[z * nx + x]) {
                        return true
                    }
                }
            }
            return false
        }
        fun addEdge(i: Int, j: Int) {
            if (!footprint[i] || !footprint[j]) return
            val la = labels[i]
            val lb = labels[j]
            if (la <= 0 || lb <= 0 || la == lb) return
            val key = pairKey(la, lb)
            val s = out.getOrPut(key) { ContactStats() }
            val supported = evidenceNear(i, j)
            val terminal = nearExterior(i) || nearExterior(j)
            s.edges++
            if (supported) {
                s.supported++
            } else {
                s.unsupported.add(ContactEdge(i, j, terminal))
            }
        }
        for (iz in 0 until nz) {
            val row = iz * nx
            for (ix in 0 until nx) {
                val i = row + ix
                if (!footprint[i] || labels[i] <= 0) continue
                if (ix + 1 < nx) addEdge(i, i + 1)
                if (iz + 1 < nz) addEdge(i, i + nx)
            }
        }

        // Group adjacent unsupported boundary edges. A connected unsupported
        // run that touches the outer footprint is an exterior gap. A short
        // corner gap is normal capture loss; a long one is not a room door.
        for (s in out.values) {
            val list = s.unsupported
            val n = list.size
            if (n == 0) continue
            val parent = IntArray(n) { it }
            fun find(x: Int): Int {
                var r = x
                while (parent[r] != r) r = parent[r]
                var cur = x
                while (parent[cur] != r) {
                    val next = parent[cur]
                    parent[cur] = r
                    cur = next
                }
                return r
            }
            fun union(a: Int, b: Int) {
                val ra = find(a)
                val rb = find(b)
                if (ra != rb) parent[rb] = ra
            }
            val cellEdges = HashMap<Int, MutableList<Int>>()
            for (k in 0 until n) {
                cellEdges.getOrPut(list[k].a) { ArrayList() }.add(k)
                cellEdges.getOrPut(list[k].b) { ArrayList() }.add(k)
            }
            for (k in 0 until n) {
                val edge = list[k]
                for (edgeCell in intArrayOf(edge.a, edge.b)) {
                    val ix = edgeCell % nx
                    val iz = edgeCell / nx
                    for (dz in -1..1) {
                        val z = iz + dz
                        if (z !in 0 until nz) continue
                        for (dx in -1..1) {
                            val x = ix + dx
                            if (x !in 0 until nx) continue
                            val others = cellEdges[z * nx + x] ?: continue
                            for (o in others) {
                                if (o != k) union(k, o)
                            }
                        }
                    }
                }
            }
            val sizes = IntArray(n)
            val touchesExterior = BooleanArray(n)
            for (k in 0 until n) {
                val root = find(k)
                sizes[root]++
                if (list[k].terminal) touchesExterior[root] = true
            }
            var maxCells = 0
            var totalCells = 0
            for (k in 0 until n) {
                if (parent[k] == k && touchesExterior[k]) {
                    if (sizes[k] > maxCells) maxCells = sizes[k]
                    totalCells += sizes[k]
                }
            }
            s.maxExteriorGapM = maxCells * cell
            s.totalExteriorGapM = totalCells * cell
        }
        return out
    }

    private fun adjacencyCounts(
        labels: IntArray,
        footprint: BooleanArray,
        nx: Int,
        nz: Int
    ): Map<Long, Int> {
        val out = HashMap<Long, Int>()
        for (iz in 0 until nz) {
            val row = iz * nx
            for (ix in 0 until nx) {
                val i = row + ix
                if (!footprint[i] || labels[i] <= 0) continue
                if (ix + 1 < nx) {
                    val j = i + 1
                    if (labels[j] > 0 && labels[j] != labels[i]) {
                        val key = pairKey(labels[i], labels[j])
                        out[key] = (out[key] ?: 0) + 1
                    }
                }
                if (iz + 1 < nz) {
                    val j = i + nx
                    if (labels[j] > 0 && labels[j] != labels[i]) {
                        val key = pairKey(labels[i], labels[j])
                        out[key] = (out[key] ?: 0) + 1
                    }
                }
            }
        }
        return out
    }

    private fun areasOf(labels: IntArray, footprint: BooleanArray): Map<Int, Int> {
        val counts = HashMap<Int, Int>()
        for (i in labels.indices) {
            if (!footprint[i]) continue
            val l = labels[i]
            if (l > 0) counts[l] = (counts[l] ?: 0) + 1
        }
        return counts
    }

    /**
     * Merges a region into its strongest neighbour (or drops it when detached).
     * Returns true if the labels changed.
     */
    private fun mergeOrDrop(
        labels: IntArray,
        footprint: BooleanArray,
        nx: Int,
        nz: Int,
        label: Int,
        areas: Map<Int, Int>,
        adjacency: Map<Long, Int>,
        allowMerge: (Int) -> Boolean = { true }
    ): Boolean {
        var bestTarget = 0
        var bestEdges = -1
        var bestArea = -1
        for ((key, edges) in adjacency) {
            val a = (key ushr 32).toInt()
            val b = (key and 0xFFFFFFFFL).toInt()
            if (a != label && b != label) continue
            val other = if (a == label) b else a
            if (other == label || !allowMerge(other)) continue
            val area = areas[other] ?: 0
            if (edges > bestEdges || (edges == bestEdges && area > bestArea)) {
                bestEdges = edges
                bestArea = area
                bestTarget = other
            }
        }
        val replacement = bestTarget // 0 drops a detached region
        var changed = false
        for (i in labels.indices) {
            if (labels[i] == label) {
                labels[i] = replacement
                changed = true
            }
        }
        return changed
    }

    private fun mergeUnobservedRegions(
        labels: IntArray,
        footprint: BooleanArray,
        observedFloor: BooleanArray?,
        nx: Int,
        nz: Int
    ) {
        if (observedFloor == null || observedFloor.size != labels.size) return
        val guardedRounds = (labels.maxOrNull() ?: 0) + 1
        for (round in 0 until guardedRounds) {
            val areas = areasOf(labels, footprint)
            if (areas.size <= 1) return
            val floorCells = HashMap<Int, Int>()
            for (i in labels.indices) {
                val l = labels[i]
                if (l > 0 && observedFloor[i]) floorCells[l] = (floorCells[l] ?: 0) + 1
            }
            val unobserved = areas.keys
                .filter { (floorCells[it] ?: 0) == 0 }
                .minByOrNull { areas[it] ?: 0 } ?: return
            val adjacency = adjacencyCounts(labels, footprint, nx, nz)
            mergeOrDrop(labels, footprint, nx, nz, unobserved, areas, adjacency)
            compactLabels(labels)
        }
    }

    private fun mergeSmallRegions(
        labels: IntArray,
        footprint: BooleanArray,
        nx: Int,
        nz: Int,
        cell: Float,
        minRoomAreaM2: Float
    ) {
        val minCells = max(1, (minRoomAreaM2 / (cell * cell)).roundToInt())
        val guardedRounds = (labels.maxOrNull() ?: 0) + 1
        for (round in 0 until guardedRounds) {
            val areas = areasOf(labels, footprint)
            if (areas.size <= 1) return
            val small = areas.entries
                .filter { it.value < minCells }
                .minByOrNull { it.value } ?: return
            val adjacency = adjacencyCounts(labels, footprint, nx, nz)
            mergeOrDrop(labels, footprint, nx, nz, small.key, areas, adjacency)
            compactLabels(labels)
        }
    }

    private fun enforceMaxRooms(
        labels: IntArray,
        footprint: BooleanArray,
        nx: Int,
        nz: Int,
        maxRooms: Int
    ) {
        val guardedRounds = (labels.maxOrNull() ?: 0) + 1
        for (round in 0 until guardedRounds) {
            val areas = areasOf(labels, footprint)
            if (areas.size <= maxRooms) return
            val smallest = areas.entries.minByOrNull { it.value } ?: return
            val adjacency = adjacencyCounts(labels, footprint, nx, nz)
            // Prefer merging into a room that will stay in the cap.
            val keepLargest = areas.entries.sortedByDescending { it.value }.take(maxRooms).map { it.key }.toSet()
            mergeOrDrop(labels, footprint, nx, nz, smallest.key, areas, adjacency) { it in keepLargest }
            compactLabels(labels)
        }
    }

    /** Renumbers labels to 1..N in their current scan order. */
    private fun compactLabels(labels: IntArray) {
        val maxLabel = labels.maxOrNull() ?: 0
        if (maxLabel <= 0) return
        val remap = IntArray(maxLabel + 1)
        var next = 0
        for (i in labels.indices) {
            val l = labels[i]
            if (l <= 0) continue
            var mapped = remap[l]
            if (mapped == 0) {
                mapped = ++next
                remap[l] = mapped
            }
            labels[i] = mapped
        }
    }
}
