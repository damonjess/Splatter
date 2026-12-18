package com.example.splatter.processor.space

/**
 * Small 2D mask helpers shared by the live Space tracker and the offline
 * layout builder. Pure Kotlin; no Android dependencies.
 */
internal object SpaceGrid {

    /** 8-neighbour dilation repeated [steps] times. */
    fun dilate(mask: BooleanArray, nx: Int, nz: Int, steps: Int, eight: Boolean = true) {
        if (steps <= 0) return
        val src = BooleanArray(mask.size)
        repeat(steps) {
            System.arraycopy(mask, 0, src, 0, mask.size)
            for (iz in 0 until nz) {
                for (ix in 0 until nx) {
                    val idx = iz * nx + ix
                    if (src[idx]) continue
                    var hit = false
                    for (dz in -1..1) {
                        val z = iz + dz
                        if (z !in 0 until nz) continue
                        for (dx in -1..1) {
                            if (dx == 0 && dz == 0) continue
                            if (!eight && dx != 0 && dz != 0) continue
                            val x = ix + dx
                            if (x !in 0 until nx) continue
                            if (src[z * nx + x]) {
                                hit = true
                                break
                            }
                        }
                        if (hit) break
                    }
                    if (hit) mask[idx] = true
                }
            }
        }
    }

    /**
     * Erosion repeated [steps] times. Cells on the grid border and cells
     * outside the mask count as empty, so border regions erode normally.
     */
    fun erode(mask: BooleanArray, nx: Int, nz: Int, steps: Int, eight: Boolean = false) {
        if (steps <= 0) return
        val src = BooleanArray(mask.size)
        repeat(steps) {
            System.arraycopy(mask, 0, src, 0, mask.size)
            for (iz in 0 until nz) {
                for (ix in 0 until nx) {
                    val idx = iz * nx + ix
                    if (!src[idx]) continue
                    var allSet = true
                    outer@ for (dz in -1..1) {
                        val z = iz + dz
                        if (z !in 0 until nz) {
                            // Outside the grid counts as empty so closing does
                            // not grow a mask at its border.
                            allSet = false
                            break
                        }
                        for (dx in -1..1) {
                            if (dx == 0 && dz == 0) continue
                            if (!eight && dx != 0 && dz != 0) continue
                            val x = ix + dx
                            if (x !in 0 until nx || !src[z * nx + x]) {
                                allSet = false
                                break@outer
                            }
                        }
                    }
                    if (!allSet) mask[idx] = false
                }
            }
        }
    }

    /** Closing (dilate then erode) with an 8-neighbour square. */
    fun close(mask: BooleanArray, nx: Int, nz: Int, steps: Int, eight: Boolean = true) {
        if (steps <= 0) return
        dilate(mask, nx, nz, steps, eight)
        erode(mask, nx, nz, steps, eight)
    }

    /** Fills empty regions that cannot reach the grid border through empty cells. */
    fun fillHoles(mask: BooleanArray, nx: Int, nz: Int) {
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

    /**
     * Labels 4- or 8-connected components of [mask]. Labels are 1..N in scan
     * order; 0 means not in the mask. Returns labels plus component sizes
     * indexed by label (index 0 unused).
     */
    fun labelComponents(
        mask: BooleanArray,
        nx: Int,
        nz: Int,
        eight: Boolean = false
    ): Pair<IntArray, IntArray> {
        val labels = IntArray(mask.size)
        val sizes = ArrayList<Int>()
        sizes.add(0)
        val queue = IntArray(mask.size)
        var nextLabel = 0
        for (start in mask.indices) {
            if (!mask[start] || labels[start] != 0) continue
            nextLabel++
            var head = 0
            var tail = 0
            queue[tail++] = start
            labels[start] = nextLabel
            var size = 0
            while (head < tail) {
                val idx = queue[head++]
                size++
                val ix = idx % nx
                val iz = idx / nx
                for (dz in -1..1) {
                    val z = iz + dz
                    if (z !in 0 until nz) continue
                    for (dx in -1..1) {
                        if (dx == 0 && dz == 0) continue
                        if (!eight && dx != 0 && dz != 0) continue
                        val x = ix + dx
                        if (x !in 0 until nx) continue
                        val n = z * nx + x
                        if (mask[n] && labels[n] == 0) {
                            labels[n] = nextLabel
                            queue[tail++] = n
                        }
                    }
                }
            }
            sizes.add(size)
        }
        return labels to sizes.toIntArray()
    }

    /** Keeps cells whose component size is at least [minCells]; returns removed count. */
    fun dropSmallComponents(mask: BooleanArray, nx: Int, nz: Int, minCells: Int, eight: Boolean = true): Int {
        val (labels, sizes) = labelComponents(mask, nx, nz, eight)
        var removed = 0
        for (i in mask.indices) {
            val label = labels[i]
            if (label != 0 && sizes[label] < minCells) {
                mask[i] = false
                removed++
            }
        }
        return removed
    }

    /** Keeps only the largest connected component. Returns false if none. */
    fun keepLargest(mask: BooleanArray, nx: Int, nz: Int, eight: Boolean = true): Boolean {
        val (labels, sizes) = labelComponents(mask, nx, nz, eight)
        var bestLabel = 0
        var bestSize = 0
        for (label in 1 until sizes.size) {
            if (sizes[label] > bestSize) {
                bestSize = sizes[label]
                bestLabel = label
            }
        }
        if (bestLabel == 0) return false
        for (i in mask.indices) {
            if (mask[i] && labels[i] != bestLabel) mask[i] = false
        }
        return true
    }

    /**
     * Multi-source breadth-first flood fill over [allowed]. Seeds are the
     * non-zero labels in [labels]. Every allowed cell reachable from a seed
     * gets the label of its nearest seed. Returns the number of labelled cells.
     */
    fun floodFillLabels(
        labels: IntArray,
        allowed: BooleanArray,
        nx: Int,
        nz: Int
    ): Int {
        val queue = IntArray(allowed.size)
        var head = 0
        var tail = 0
        var labelled = 0
        for (i in allowed.indices) {
            if (allowed[i] && labels[i] != 0) queue[tail++] = i
        }
        labelled = tail
        while (head < tail) {
            val idx = queue[head++]
            val label = labels[idx]
            val ix = idx % nx
            val iz = idx / nx
            if (ix > 0) {
                val n = idx - 1
                if (allowed[n] && labels[n] == 0) { labels[n] = label; queue[tail++] = n; labelled++ }
            }
            if (ix < nx - 1) {
                val n = idx + 1
                if (allowed[n] && labels[n] == 0) { labels[n] = label; queue[tail++] = n; labelled++ }
            }
            if (iz > 0) {
                val n = idx - nx
                if (allowed[n] && labels[n] == 0) { labels[n] = label; queue[tail++] = n; labelled++ }
            }
            if (iz < nz - 1) {
                val n = idx + nx
                if (allowed[n] && labels[n] == 0) { labels[n] = label; queue[tail++] = n; labelled++ }
            }
        }
        return labelled
    }
}
