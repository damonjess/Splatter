package com.example.splatter.processor.space

import com.example.splatter.processor.DepthIntrinsics
import com.example.splatter.processor.mesh.TriangleMesh
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * One captured photo view prepared for atlas baking. Intrinsics are in the
 * [imgWidth] x [imgHeight] pixel space. The optional depth map (at
 * [depthWidth] x [depthHeight]) is used for occlusion rejection.
 */
class AtlasViewMeta(
    val pose: FloatArray,
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    val imgWidth: Int,
    val imgHeight: Int,
    val depthMm: ShortArray? = null,
    val depthWidth: Int = 0,
    val depthHeight: Int = 0,
    val gainR: Float = 1f,
    val gainG: Float = 1f,
    val gainB: Float = 1f
)

/** Result of atlasing a Space mesh with its baked photo texture. */
class TextureAtlasResult(
    val width: Int,
    val height: Int,
    val pixels: IntArray,
    /** Six floats per triangle: u0,v0,u1,v1,u2,v2 with v=0 at the top. */
    val cornerUvs: FloatArray,
    val paintedTriangles: Int,
    val totalTriangles: Int,
    val chartCount: Int,
    val valid: Boolean,
    val paintedTexels: Int = 0,
    /** Sum of triangle areas in atlas texels, before chart padding. */
    val chartTriangleTexels: Float = 0f,
    val assignedViewCount: Int = 0
)

/**
 * Bakes captured photos into one UV texture atlas for a [TriangleMesh].
 *
 * Pipeline:
 *  1. Split triangles into connected, normal-coherent charts (capped in size)
 *     and project each chart onto its own plane.
 *  2. Shelf-pack the charts into an atlas at an even texel density.
 *  3. Assign every triangle to its best photo view (facing angle, distance,
 *     depth occlusion). A whole chart uses one view when that view sees it,
 *     which keeps colours continuous; problem triangles pick their own view.
 *  4. The caller streams decoded photos one at a time. Each triangle is
 *     rasterised into the atlas with a perspective-correct projection of its
 *     pixels through the selected photo. No photos are held in memory at once.
 *  5. Chart padding is dilated so bilinear filtering and JPEG compression do
 *     not pull in black seams, and vertex colours are accumulated from the
 *     same samples.
 *
 * Pure Kotlin (no Android APIs); unit tested on synthetic meshes.
 */
class SpaceTextureAtlas private constructor(
    private val mesh: TriangleMesh,
    private val views: List<AtlasViewMeta>,
    private val atlasSize: Int,
    private val charts: Array<Chart>,
    private val triChart: IntArray,
    private val triByView: IntArray,
    private val viewOffsets: IntArray,
    private val cornersUvs: FloatArray,
    private val pixels: IntArray,
    private val written: BooleanArray,
    private val colorSumR: FloatArray,
    private val colorSumG: FloatArray,
    private val colorSumB: FloatArray,
    private val colorWeight: FloatArray
) {

    private class Chart(
        val tris: IntArray,
        val nx: Float, val ny: Float, val nz: Float,
        val ux: Float, val uy: Float, val uz: Float,
        val vx: Float, val vy: Float, val vz: Float,
        val minU: Float, val minV: Float, val maxU: Float, val maxV: Float,
        var rectX: Int = 0,
        var rectY: Int = 0,
        var rectW: Int = 0,
        var rectH: Int = 0,
        var density: Float = 0f,
        var bestView: Int = -1,
        var meanSampleScore: Float = 0f
    )

    private val pos = mesh.positions
    private val tri = mesh.triangles
    private val vertexCount = mesh.vertexCount
    private val triangleCount = mesh.triangleCount
    private var paintedTriangles = 0
    private var paintedTexels = 0

    /** Views that have at least one triangle assigned; decode only these. */
    fun viewsNeeded(): IntArray {
        val out = ArrayList<Int>(views.size)
        for (v in views.indices) {
            if (viewOffsets[v + 1] > viewOffsets[v]) out.add(v)
        }
        return out.toIntArray()
    }

    /**
     * Rasterises every triangle assigned to [viewIndex] into the atlas from
     * the decoded pixels of that photo. Intrinsics are rescaled to the actual
     * decoded bitmap size. Safe to call once per needed view, in any order.
     */
    fun rasterizeView(viewIndex: Int, pixelsIn: IntArray, width: Int, height: Int) {
        if (viewIndex !in views.indices) return
        val start = viewOffsets[viewIndex]
        val end = viewOffsets[viewIndex + 1]
        if (start >= end) return
        val meta = views[viewIndex]
        if (width <= 0 || height <= 0 || pixelsIn.size < width * height) return
        if (meta.imgWidth <= 0 || meta.imgHeight <= 0) return

        val sx = width.toFloat() / meta.imgWidth
        val sy = height.toFloat() / meta.imgHeight
        val fx = meta.fx * sx
        val fy = meta.fy * sy
        val cx = meta.cx * sx
        val cy = meta.cy * sy
        val m = meta.pose
        val camX = m[12]; val camY = m[13]; val camZ = m[14]

        // Fast per-channel gain lookup tables.
        val lutR = IntArray(256) { ((it * meta.gainR).roundToInt()).coerceIn(0, 255) }
        val lutG = IntArray(256) { ((it * meta.gainG).roundToInt()).coerceIn(0, 255) }
        val lutB = IntArray(256) { ((it * meta.gainB).roundToInt()).coerceIn(0, 255) }
        fun applyGain(color: Int): Int {
            val r = lutR[(color ushr 16) and 0xFF]
            val g = lutG[(color ushr 8) and 0xFF]
            val b = lutB[color and 0xFF]
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        val atlasS = atlasSize
        val outPixels = pixels
        val outWritten = written
        // Per-texel occlusion check against the frame's depth map. The view
        // score already rejects occluded triangle centres; this also stops an
        // occluder from bleeding colour onto the visible parts of a triangle.
        val depthMap = meta.depthMm
        val hasDepth = depthMap != null && meta.depthWidth > 0 && meta.depthHeight > 0
        val depthW = meta.depthWidth
        val depthH = meta.depthHeight

        fun projectToView(wx: Float, wy: Float, wz: Float): Long {
            val dx = wx - camX; val dy = wy - camY; val dz = wz - camZ
            val vx = m[0] * dx + m[1] * dy + m[2] * dz
            val vy = m[4] * dx + m[5] * dy + m[6] * dz
            val vz = m[8] * dx + m[9] * dy + m[10] * dz
            if (vz <= 0.05f) return Long.MIN_VALUE
            val u = (fx * vx / vz + cx).toInt()
            val v = (fy * vy / vz + cy).toInt()
            if (u !in 0 until width || v !in 0 until height) return Long.MIN_VALUE
            return (u.toLong() shl 32) or (v.toLong() and 0xFFFFFFFFL)
        }

        for (k in start until end) {
            val f = triByView[k]
            val cId = triChart[f]
            if (cId < 0) continue
            val chart = charts[cId]
            val ia = tri[f * 3]; val ib = tri[f * 3 + 1]; val ic = tri[f * 3 + 2]
            val p0x = pos[ia * 3]; val p0y = pos[ia * 3 + 1]; val p0z = pos[ia * 3 + 2]
            val p1x = pos[ib * 3]; val p1y = pos[ib * 3 + 1]; val p1z = pos[ib * 3 + 2]
            val p2x = pos[ic * 3]; val p2y = pos[ic * 3 + 1]; val p2z = pos[ic * 3 + 2]

            // Chart pixel coordinates of the three corners.
            val aU = p0x * chart.ux + p0y * chart.uy + p0z * chart.uz
            val aV = p0x * chart.vx + p0y * chart.vy + p0z * chart.vz
            val bU = p1x * chart.ux + p1y * chart.uy + p1z * chart.uz
            val bV = p1x * chart.vx + p1y * chart.vy + p1z * chart.vz
            val cU = p2x * chart.ux + p2y * chart.uy + p2z * chart.uz
            val cV = p2x * chart.vx + p2y * chart.vy + p2z * chart.vz
            val pxA = chart.rectX + PAD + (aU - chart.minU) * chart.density
            val pyA = chart.rectY + PAD + (aV - chart.minV) * chart.density
            val pxB = chart.rectX + PAD + (bU - chart.minU) * chart.density
            val pyB = chart.rectY + PAD + (bV - chart.minV) * chart.density
            val pxC = chart.rectX + PAD + (cU - chart.minU) * chart.density
            val pyC = chart.rectY + PAD + (cV - chart.minV) * chart.density

            // Camera-space corners for perspective projection.
            val daX = p0x - camX; val daY = p0y - camY; val daZ = p0z - camZ
            val dbX = p1x - camX; val dbY = p1y - camY; val dbZ = p1z - camZ
            val dcX = p2x - camX; val dcY = p2y - camY; val dcZ = p2z - camZ
            val caX = m[0] * daX + m[1] * daY + m[2] * daZ
            val caY = m[4] * daX + m[5] * daY + m[6] * daZ
            val caZ = m[8] * daX + m[9] * daY + m[10] * daZ
            val cbX = m[0] * dbX + m[1] * dbY + m[2] * dbZ
            val cbY = m[4] * dbX + m[5] * dbY + m[6] * dbZ
            val cbZ = m[8] * dbX + m[9] * dbY + m[10] * dbZ
            val ccX = m[0] * dcX + m[1] * dcY + m[2] * dcZ
            val ccY = m[4] * dcX + m[5] * dcY + m[6] * dcZ
            val ccZ = m[8] * dcX + m[9] * dcY + m[10] * dcZ
            val e1x = cbX - caX; val e1y = cbY - caY; val e1z = cbZ - caZ
            val e2x = ccX - caX; val e2y = ccY - caY; val e2z = ccZ - caZ

            val ex1 = pxB - pxA; val ey1 = pyB - pyA
            val ex2 = pxC - pxA; val ey2 = pyC - pyA
            val det = ex1 * ey2 - ex2 * ey1
            if (abs(det) < 1e-6f) continue
            val invDet = 1f / det
            val dl1dx = ey2 * invDet
            val dl1dy = -ex2 * invDet
            val dl2dx = -ey1 * invDet
            val dl2dy = ex1 * invDet

            // Camera-space change per atlas pixel step.
            val dxX = e1x * dl1dx + e2x * dl2dx
            val dxY = e1y * dl1dx + e2y * dl2dx
            val dxZ = e1z * dl1dx + e2z * dl2dx
            val dyX = e1x * dl1dy + e2x * dl2dy
            val dyY = e1y * dl1dy + e2y * dl2dy
            val dyZ = e1z * dl1dy + e2z * dl2dy

            val minPx = floor(min(pxA, min(pxB, pxC))).toInt().coerceAtLeast(chart.rectX + PAD)
            val maxPx = ceil(max(pxA, max(pxB, pxC))).toInt().coerceAtMost(chart.rectX + chart.rectW - PAD - 1)
            val minPy = floor(min(pyA, min(pyB, pyC))).toInt().coerceAtLeast(chart.rectY + PAD)
            val maxPy = ceil(max(pyA, max(pyB, pyC))).toInt().coerceAtMost(chart.rectY + chart.rectH - PAD - 1)
            if (minPx > maxPx || minPy > maxPy) continue

            var wroteAny = false
            var iy = minPy
            while (iy <= maxPy) {
                val py = iy + 0.5f
                val ry = py - pyA
                var ix = minPx
                while (ix <= maxPx) {
                    val px = ix + 0.5f
                    val rx = px - pxA
                    val l1 = rx * dl1dx + ry * dl1dy
                    val l2 = rx * dl2dx + ry * dl2dy
                    if (l1 >= -1e-4f && l2 >= -1e-4f && l1 + l2 <= 1.0001f) {
                        val vz = caZ + e1z * l1 + e2z * l2
                        if (vz > 0.05f) {
                            val vx = caX + e1x * l1 + e2x * l2
                            val vy = caY + e1y * l1 + e2y * l2
                            val u = (fx * vx / vz + cx).toInt()
                            val v = (fy * vy / vz + cy).toInt()
                            if (u in 0 until width && v in 0 until height) {
                                var occluded = false
                                if (hasDepth && depthMap != null) {
                                    // Map colour pixels to the depth crop. Pixels
                                    // outside the crop have no depth sample and
                                    // must not clamp to an unrelated border row.
                                    val depthIdx = DepthIntrinsics.depthIndexForImagePixel(
                                        u.toFloat(), v.toFloat(), width, height, depthW, depthH
                                    )
                                    if (depthIdx >= 0) {
                                        val dmm = depthMap[depthIdx].toInt() and 0xFFFF
                                        if (dmm > 0) {
                                            val depthM = dmm / 1000f
                                            val tol = max(0.07f, 0.045f * vz)
                                            // Reject both a point behind the
                                            // observed surface and a point far
                                            // in front of it: the photo then
                                            // shows another surface, not this
                                            // foreground triangle.
                                            if (abs(vz - depthM) > tol) occluded = true
                                        }
                                    }
                                }
                                if (!occluded) {
                                    val aIdx = iy * atlasS + ix
                                    outPixels[aIdx] = applyGain(pixelsIn[v * width + u])
                                    if (!outWritten[aIdx]) {
                                        outWritten[aIdx] = true
                                        paintedTexels++
                                    }
                                    wroteAny = true
                                }
                            }
                        }
                    }
                    ix++
                }
                iy++
            }
            if (wroteAny) paintedTriangles++

            // Accumulate vertex colours from photo samples at triangle corners.
            accumulateVertexColor(ia, p0x, p0y, p0z, pixelsIn, width, height, fx, fy, cx, cy, m, camX, camY, camZ, lutR, lutG, lutB)
            accumulateVertexColor(ib, p1x, p1y, p1z, pixelsIn, width, height, fx, fy, cx, cy, m, camX, camY, camZ, lutR, lutG, lutB)
            accumulateVertexColor(ic, p2x, p2y, p2z, pixelsIn, width, height, fx, fy, cx, cy, m, camX, camY, camZ, lutR, lutG, lutB)
        }
    }

    private fun accumulateVertexColor(
        vertex: Int,
        wx: Float, wy: Float, wz: Float,
        pixelsIn: IntArray, width: Int, height: Int,
        fx: Float, fy: Float, cx: Float, cy: Float,
        m: FloatArray, camX: Float, camY: Float, camZ: Float,
        lutR: IntArray, lutG: IntArray, lutB: IntArray
    ) {
        val dx = wx - camX; val dy = wy - camY; val dz = wz - camZ
        val vx = m[0] * dx + m[1] * dy + m[2] * dz
        val vy = m[4] * dx + m[5] * dy + m[6] * dz
        val vz = m[8] * dx + m[9] * dy + m[10] * dz
        if (vz <= 0.05f) return
        val u = (fx * vx / vz + cx).toInt()
        val v = (fy * vy / vz + cy).toInt()
        if (u !in 0 until width || v !in 0 until height) return
        val c = pixelsIn[v * width + u]
        colorSumR[vertex] += lutR[(c ushr 16) and 0xFF] / 255f
        colorSumG[vertex] += lutG[(c ushr 8) and 0xFF] / 255f
        colorSumB[vertex] += lutB[c and 0xFF] / 255f
        colorWeight[vertex] += 1f
    }

    /**
     * Dilates chart padding, writes vertex colours to the mesh and returns the
     * atlas. If too few triangles were painted the result is marked invalid so
     * the caller can fall back to per-vertex photo baking.
     */
    fun finish(): TextureAtlasResult {
        val S = atlasSize
        // Dilate colours into the padding around every chart (4 passes).
        repeat(4) {
            for (chart in charts) {
                val x0 = (chart.rectX).coerceAtLeast(0)
                val y0 = (chart.rectY).coerceAtLeast(0)
                val x1 = (chart.rectX + chart.rectW - 1).coerceAtMost(S - 1)
                val y1 = (chart.rectY + chart.rectH - 1).coerceAtMost(S - 1)
                val updates = ArrayList<Long>()
                for (iy in y0..y1) {
                    for (ix in x0..x1) {
                        val idx = iy * S + ix
                        if (written[idx]) continue
                        var sumR = 0; var sumG = 0; var sumB = 0; var n = 0
                        for (dy in -1..1) {
                            val yy = iy + dy
                            if (yy < y0 || yy > y1) continue
                            for (dx in -1..1) {
                                if (dx == 0 && dy == 0) continue
                                val xx = ix + dx
                                if (xx < x0 || xx > x1) continue
                                val nIdx = yy * S + xx
                                if (!written[nIdx]) continue
                                val c = pixels[nIdx]
                                sumR += (c ushr 16) and 0xFF
                                sumG += (c ushr 8) and 0xFF
                                sumB += c and 0xFF
                                n++
                            }
                        }
                        if (n > 0) {
                            val color = (0xFF shl 24) or
                                ((sumR / n) shl 16) or ((sumG / n) shl 8) or (sumB / n)
                            updates.add((idx.toLong() shl 32) or (color.toLong() and 0xFFFFFFFFL))
                        }
                    }
                }
                if (updates.isEmpty()) return@repeat
                for (u in updates) {
                    val idx = (u ushr 32).toInt()
                    val color = u.toInt()
                    pixels[idx] = color
                    written[idx] = true
                }
            }
        }

        // Vertex colours from the same photo samples. Unseen vertices keep a
        // neutral clay tone instead of black.
        val colors = mesh.colors
        for (i in 0 until vertexCount) {
            val w = colorWeight[i]
            if (w > 1e-6f) {
                colors[i * 3] = (colorSumR[i] / w).coerceIn(0f, 1f)
                colors[i * 3 + 1] = (colorSumG[i] / w).coerceIn(0f, 1f)
                colors[i * 3 + 2] = (colorSumB[i] / w).coerceIn(0f, 1f)
            } else {
                colors[i * 3] = 0.62f
                colors[i * 3 + 1] = 0.63f
                colors[i * 3 + 2] = 0.66f
            }
        }

        // Keep at least half the mesh photo-textured; below that, the vertex
        // colour baker gives a more even result than a mostly gray atlas.
        val valid = paintedTexels > 0 && paintedTriangles >= max(1, (triangleCount * 0.50f).toInt())
        var chartTriTexels = 0.0
        for (f in 0 until triangleCount) {
            val uv0 = f * 6
            val ax = cornersUvs[uv0] * S; val ay = cornersUvs[uv0 + 1] * S
            val bx = cornersUvs[uv0 + 2] * S; val by = cornersUvs[uv0 + 3] * S
            val cx = cornersUvs[uv0 + 4] * S; val cy = cornersUvs[uv0 + 5] * S
            chartTriTexels += abs((bx - ax) * (cy - ay) - (cx - ax) * (by - ay)) * 0.5
        }
        var assignedViews = 0
        for (v in views.indices) if (viewOffsets[v + 1] > viewOffsets[v]) assignedViews++
        return TextureAtlasResult(
            width = S,
            height = S,
            pixels = pixels,
            cornerUvs = cornersUvs,
            paintedTriangles = paintedTriangles,
            totalTriangles = triangleCount,
            chartCount = charts.size,
            valid = valid,
            paintedTexels = paintedTexels,
            chartTriangleTexels = chartTriTexels.toFloat(),
            assignedViewCount = assignedViews
        )
    }

    companion object {
        private const val PAD = 3
        private const val MAX_ATLAS_TRIANGLES = SpaceLimits.MAX_TRIANGLES
        private const val MAX_CHART_TRIS = 24_000
        private const val MAX_CHART_SPAN_M = 4.2f
        /** Grouping uses smoothed face normals to survive depth noise. */
        private const val CHART_SMOOTH_DOT = 0.60f
        /** Raw face normals much more oblique than the seed are not projected. */
        private const val CHART_FACE_DOT = 0.20f
        /** Re-evaluate a triangle's own best view below this share of the chart score. */
        private const val CHART_KEEP_SCORE_FRACTION = 0.15f

        /**
         * Charts and packs [mesh] and chooses a photo view for every triangle.
         * Returns null if there is nothing to bake or the triangle cap is hit.
         */
        fun prepare(mesh: TriangleMesh, views: List<AtlasViewMeta>, maxSize: Int = 2048): SpaceTextureAtlas? {
            val triangleCount = mesh.triangleCount
            val vertexCount = mesh.vertexCount
            if (triangleCount < 1 || vertexCount < 3 || views.isEmpty()) return null
            if (triangleCount > MAX_ATLAS_TRIANGLES) return null
            val S = maxSize.coerceIn(256, 4096)
            val pos = mesh.positions
            val tri = mesh.triangles
            if (pos.size < vertexCount * 3 || tri.size < triangleCount * 3) return null

            // ---- face normals and centroids ----
            val faceN = FloatArray(triangleCount * 3)
            val smoothN = FloatArray(triangleCount * 3)
            val centroids = FloatArray(triangleCount * 3)
            val validTri = BooleanArray(triangleCount)
            val vertexNormals = mesh.normals
            val hasVertexNormals = vertexNormals.size >= vertexCount * 3
            for (f in 0 until triangleCount) {
                val ia = tri[f * 3]; val ib = tri[f * 3 + 1]; val ic = tri[f * 3 + 2]
                if (ia !in 0 until vertexCount || ib !in 0 until vertexCount || ic !in 0 until vertexCount) continue
                val ax = pos[ia * 3]; val ay = pos[ia * 3 + 1]; val az = pos[ia * 3 + 2]
                val bx = pos[ib * 3]; val by = pos[ib * 3 + 1]; val bz = pos[ib * 3 + 2]
                val cx = pos[ic * 3]; val cy = pos[ic * 3 + 1]; val cz = pos[ic * 3 + 2]
                val e1x = bx - ax; val e1y = by - ay; val e1z = bz - az
                val e2x = cx - ax; val e2y = cy - ay; val e2z = cz - az
                val nx = e1y * e2z - e1z * e2y
                val ny = e1z * e2x - e1x * e2z
                val nz = e1x * e2y - e1y * e2x
                val len = sqrt(nx * nx + ny * ny + nz * nz)
                if (len < 1e-9f || !len.isFinite()) continue
                val fnx = nx / len; val fny = ny / len; val fnz = nz / len
                faceN[f * 3] = fnx; faceN[f * 3 + 1] = fny; faceN[f * 3 + 2] = fnz
                // Smooth normal for chart grouping only: one noisy face normal
                // must not fragment a flat wall into hundreds of tiny charts.
                var snx = fnx; var sny = fny; var snz = fnz
                if (hasVertexNormals) {
                    var sx = vertexNormals[ia * 3] + vertexNormals[ib * 3] + vertexNormals[ic * 3]
                    var sy = vertexNormals[ia * 3 + 1] + vertexNormals[ib * 3 + 1] + vertexNormals[ic * 3 + 1]
                    var sz = vertexNormals[ia * 3 + 2] + vertexNormals[ib * 3 + 2] + vertexNormals[ic * 3 + 2]
                    val sl = sqrt(sx * sx + sy * sy + sz * sz)
                    if (sl > 1e-6f && sl.isFinite()) {
                        sx /= sl; sy /= sl; sz /= sl
                        // Keep the signed side of the geometric face normal.
                        if (sx * fnx + sy * fny + sz * fnz > 0f) {
                            snx = sx; sny = sy; snz = sz
                        } else {
                            snx = -sx; sny = -sy; snz = -sz
                        }
                    }
                }
                smoothN[f * 3] = snx; smoothN[f * 3 + 1] = sny; smoothN[f * 3 + 2] = snz
                centroids[f * 3] = (ax + bx + cx) / 3f
                centroids[f * 3 + 1] = (ay + by + cy) / 3f
                centroids[f * 3 + 2] = (az + bz + cz) / 3f
                validTri[f] = true
            }

            // ---- vertex -> triangle adjacency (CSR) ----
            val vCount = IntArray(vertexCount)
            for (f in 0 until triangleCount) {
                if (!validTri[f]) continue
                vCount[tri[f * 3]]++; vCount[tri[f * 3 + 1]]++; vCount[tri[f * 3 + 2]]++
            }
            val vOff = IntArray(vertexCount + 1)
            for (i in 0 until vertexCount) vOff[i + 1] = vOff[i] + vCount[i]
            val vTris = IntArray(vOff[vertexCount])
            val vCur = vOff.copyOf()
            for (f in 0 until triangleCount) {
                if (!validTri[f]) continue
                vTris[vCur[tri[f * 3]]++] = f
                vTris[vCur[tri[f * 3 + 1]]++] = f
                vTris[vCur[tri[f * 3 + 2]]++] = f
            }

            // ---- connected, normal-coherent charts ----
            val visited = BooleanArray(triangleCount)
            val triChart = IntArray(triangleCount) { -1 }
            val chartList = ArrayList<Chart>(256)
            val queue = IntArray(MAX_CHART_TRIS + 8)

            fun dotSmoothN(f: Int, nx: Float, ny: Float, nz: Float): Float =
                smoothN[f * 3] * nx + smoothN[f * 3 + 1] * ny + smoothN[f * 3 + 2] * nz
            fun dotFaceN(f: Int, nx: Float, ny: Float, nz: Float): Float =
                faceN[f * 3] * nx + faceN[f * 3 + 1] * ny + faceN[f * 3 + 2] * nz

            fun basis(nx: Float, ny: Float, nz: Float): FloatArray {
                // u = normalize(ref x n), v = n x u
                var rx = 0f; var ry = 1f; var rz = 0f
                if (abs(ny) > 0.9f) { rx = 1f; ry = 0f; rz = 0f }
                var ux = ry * nz - rz * ny
                var uy = rz * nx - rx * nz
                var uz = rx * ny - ry * nx
                val ul = sqrt(ux * ux + uy * uy + uz * uz)
                if (ul < 1e-6f) { ux = 1f; uy = 0f; uz = 0f } else { ux /= ul; uy /= ul; uz /= ul }
                val vx = ny * uz - nz * uy
                val vy = nz * ux - nx * uz
                val vz = nx * uy - ny * ux
                return floatArrayOf(ux, uy, uz, vx, vy, vz)
            }

            for (seed in 0 until triangleCount) {
                if (!validTri[seed] || visited[seed]) continue
                val nx = smoothN[seed * 3]; val ny = smoothN[seed * 3 + 1]; val nz = smoothN[seed * 3 + 2]
                val b = basis(nx, ny, nz)
                val ux = b[0]; val uy = b[1]; val uz = b[2]
                val vx = b[3]; val vy = b[4]; val vz = b[5]
                var minU = Float.MAX_VALUE; var maxU = -Float.MAX_VALUE
                var minV = Float.MAX_VALUE; var maxV = -Float.MAX_VALUE
                fun includeTri(f: Int): Boolean {
                    var tMinU = Float.MAX_VALUE; var tMaxU = -Float.MAX_VALUE
                    var tMinV = Float.MAX_VALUE; var tMaxV = -Float.MAX_VALUE
                    for (c in 0..2) {
                        val vi = tri[f * 3 + c]
                        val x = pos[vi * 3]; val y = pos[vi * 3 + 1]; val z = pos[vi * 3 + 2]
                        val u = x * ux + y * uy + z * uz
                        val v = x * vx + y * vy + z * vz
                        if (u < tMinU) tMinU = u; if (u > tMaxU) tMaxU = u
                        if (v < tMinV) tMinV = v; if (v > tMaxV) tMaxV = v
                    }
                    val nMinU = min(minU, tMinU); val nMaxU = max(maxU, tMaxU)
                    val nMinV = min(minV, tMinV); val nMaxV = max(maxV, tMaxV)
                    if (nMaxU - nMinU > MAX_CHART_SPAN_M || nMaxV - nMinV > MAX_CHART_SPAN_M) return false
                    minU = nMinU; maxU = nMaxU; minV = nMinV; maxV = nMaxV
                    return true
                }
                // Seed.
                visited[seed] = true
                includeTri(seed)
                var head = 0
                var tail = 0
                queue[tail++] = seed
                while (head < tail && tail < MAX_CHART_TRIS) {
                    val f = queue[head++]
                    for (c in 0..2) {
                        val vi = tri[f * 3 + c]
                        val from = vOff[vi]
                        val to = vOff[vi + 1]
                        for (k in from until to) {
                            if (tail >= MAX_CHART_TRIS) break
                            val adj = vTris[k]
                            if (visited[adj]) continue
                            if (dotSmoothN(adj, nx, ny, nz) < CHART_SMOOTH_DOT) continue
                            if (dotFaceN(adj, nx, ny, nz) < CHART_FACE_DOT) continue
                            if (!includeTri(adj)) continue
                            visited[adj] = true
                            queue[tail++] = adj
                        }
                    }
                }
                if (tail <= 0) continue
                val chartId = chartList.size
                val tris = queue.copyOf(tail)
                for (t in tris) triChart[t] = chartId
                chartList.add(
                    Chart(
                        tris = tris,
                        nx = nx, ny = ny, nz = nz,
                        ux = ux, uy = uy, uz = uz,
                        vx = vx, vy = vy, vz = vz,
                        minU = minU, minV = minV, maxU = maxU, maxV = maxV
                    )
                )
            }
            if (chartList.isEmpty()) return null

            // ---- pack charts into the atlas ----
            val totalArea = chartList.sumOf { c ->
                val w = max(1e-4f, c.maxU - c.minU)
                val h = max(1e-4f, c.maxV - c.minV)
                (w * h).toDouble()
            }.toFloat().coerceAtLeast(1e-4f)
            var density = min(900f, max(16f, sqrt(0.56f * S * S / totalArea)))
            var packed = false
            var attempts = 0
            var order: List<Int> = emptyList()
            while (!packed && attempts < 10) {
                val widths = IntArray(chartList.size)
                val heights = IntArray(chartList.size)
                var fits = true
                for (i in chartList.indices) {
                    val c = chartList[i]
                    val w = ceil(max(1e-4f, c.maxU - c.minU) * density).toInt() + 2 * PAD
                    val h = ceil(max(1e-4f, c.maxV - c.minV) * density).toInt() + 2 * PAD
                    widths[i] = w; heights[i] = h
                    if (w > S || h > S) { fits = false; break }
                }
                if (!fits) { density *= 0.82f; attempts++; continue }
                order = chartList.indices.sortedWith(
                    compareByDescending<Int> { heights[it] }.thenByDescending { widths[it] }
                )
                var cursorX = 0
                var cursorY = 0
                var shelfH = 0
                val rects = arrayOfNulls<IntArray>(chartList.size)
                var ok = true
                for (i in order) {
                    val w = widths[i]; val h = heights[i]
                    if (cursorX + w > S) {
                        cursorX = 0
                        cursorY += shelfH
                        shelfH = 0
                    }
                    if (cursorY + h > S) { ok = false; break }
                    rects[i] = intArrayOf(cursorX, cursorY, w, h)
                    cursorX += w
                    if (h > shelfH) shelfH = h
                }
                if (!ok) { density *= 0.82f; attempts++; continue }
                for (i in chartList.indices) {
                    val r = rects[i]!!
                    val c = chartList[i]
                    c.rectX = r[0]; c.rectY = r[1]; c.rectW = r[2]; c.rectH = r[3]
                    c.density = density
                }
                packed = true
            }
            if (!packed) return null

            val charts = chartList.toTypedArray()
            val cornerUvs = FloatArray(triangleCount * 6)
            val fallbackU = 0.5f / S
            for (i in cornerUvs.indices) {
                cornerUvs[i] = fallbackU
            }
            for (chart in charts) {
                for (f in chart.tris) {
                    for (c in 0..2) {
                        val vi = tri[f * 3 + c]
                        val x = pos[vi * 3]; val y = pos[vi * 3 + 1]; val z = pos[vi * 3 + 2]
                        val u = x * chart.ux + y * chart.uy + z * chart.uz
                        val v = x * chart.vx + y * chart.vy + z * chart.vz
                        val px = chart.rectX + PAD + (u - chart.minU) * chart.density
                        val py = chart.rectY + PAD + (v - chart.minV) * chart.density
                        cornerUvs[f * 6 + c * 2] = (px / S).coerceIn(0f, 1f)
                        cornerUvs[f * 6 + c * 2 + 1] = (py / S).coerceIn(0f, 1f)
                    }
                }
            }

            // ---- view selection ----
            val viewCount = views.size
            val metaOk = BooleanArray(viewCount) { i ->
                val v = views[i]
                v.pose.size >= 16 && v.imgWidth > 0 && v.imgHeight > 0 && v.fx > 0f && v.fy > 0f
            }
            fun scoreView(viewIdx: Int, px: Float, py: Float, pz: Float, nx: Float, ny: Float, nz: Float): Float {
                if (!metaOk[viewIdx]) return 0f
                val v = views[viewIdx]
                val m = v.pose
                val dx = px - m[12]; val dy = py - m[13]; val dz = pz - m[14]
                val dist2 = dx * dx + dy * dy + dz * dz
                if (dist2 < 0.04f) return 0f
                val dist = sqrt(dist2)
                val camZ = m[8] * dx + m[9] * dy + m[10] * dz
                if (camZ < 0.12f || camZ > 14f) return 0f
                val camX = m[0] * dx + m[1] * dy + m[2] * dz
                val camY = m[4] * dx + m[5] * dy + m[6] * dz
                val u = v.fx * camX / camZ + v.cx
                val vv = v.fy * camY / camZ + v.cy
                if (u < 0f || u >= v.imgWidth || vv < 0f || vv >= v.imgHeight) return 0f
                // Signed facing: the camera must see the front side of the
                // triangle. Using abs() let a camera on the other side of a
                // wall texture it with photos of the opposite room.
                val facing = -(nx * dx + ny * dy + nz * dz) / dist
                if (facing < 0.08f) return 0f
                val depth = v.depthMm
                if (depth != null && v.depthWidth > 0 && v.depthHeight > 0) {
                    val depthIdx = DepthIntrinsics.depthIndexForImagePixel(
                        u, vv, v.imgWidth, v.imgHeight, v.depthWidth, v.depthHeight
                    )
                    if (depthIdx >= 0) {
                        val dmm = depth[depthIdx].toInt() and 0xFFFF
                        if (dmm > 0) {
                            val depthM = dmm / 1000f
                            val tol = max(0.06f, 0.04f * camZ)
                            if (abs(depthM - camZ) > tol) return 0f
                        }
                    }
                }
                return (facing * facing * facing) / (dist2 * dist2 + 0.05f)
            }

            // Pick a chart view from up to 8 sample triangles.
            for (chart in charts) {
                val sampleCount = min(8, chart.tris.size)
                val samples = IntArray(sampleCount) { k ->
                    chart.tris[(k.toLong() * chart.tris.size / sampleCount).toInt()]
                }
                var bestView = -1
                var bestScore = 0f
                for (v in 0 until viewCount) {
                    if (!metaOk[v]) continue
                    var sum = 0f
                    var valid = 0
                    for (k in 0 until sampleCount) {
                        val f = samples[k]
                        val s = scoreView(
                            v,
                            centroids[f * 3], centroids[f * 3 + 1], centroids[f * 3 + 2],
                            faceN[f * 3], faceN[f * 3 + 1], faceN[f * 3 + 2]
                        )
                        if (s > 0f) { sum += s; valid++ }
                    }
                    if (valid >= max(1, (sampleCount + 1) / 2) && sum > bestScore) {
                        bestScore = sum
                        bestView = v
                        chart.meanSampleScore = sum / valid.coerceAtLeast(1)
                    }
                }
                chart.bestView = bestView
            }

            // Assign each triangle: chart view if it sees it, else the best
            // nearby view. Camera positions are bucketed on a 2 m XZ grid so
            // a fallback triangle only tests views in its 3x3 neighbourhood
            // instead of every view (large scans have 300+ views).
            val gridCell = 2f
            val viewBuckets = HashMap<Long, ArrayList<Int>>()
            fun bucketKey(cellX: Int, cellZ: Int): Long =
                (cellX.toLong() shl 32) xor (cellZ.toLong() and 0xFFFFFFFFL)
            for (v in 0 until viewCount) {
                if (!metaOk[v]) continue
                val px = views[v].pose[12]; val pz = views[v].pose[14]
                if (!px.isFinite() || !pz.isFinite()) continue
                val key = bucketKey(floor(px / gridCell).toInt(), floor(pz / gridCell).toInt())
                viewBuckets.getOrPut(key) { ArrayList(4) }.add(v)
            }
            val candidates = IntArray(viewCount)
            val counts = IntArray(viewCount)
            val triAssigned = IntArray(triangleCount) { -1 }
            var assignedTotal = 0
            for (f in 0 until triangleCount) {
                if (!validTri[f]) continue
                val cx = centroids[f * 3]; val cy = centroids[f * 3 + 1]; val cz = centroids[f * 3 + 2]
                val nx = faceN[f * 3]; val ny = faceN[f * 3 + 1]; val nz = faceN[f * 3 + 2]
                var chosen = -1
                val chart = charts[triChart[f]]
                val chartView = chart.bestView
                val chartScore = if (chartView >= 0) scoreView(chartView, cx, cy, cz, nx, ny, nz) else 0f
                val keepChartView = chartView >= 0 && chartScore > 0f &&
                    chartScore >= chart.meanSampleScore * CHART_KEEP_SCORE_FRACTION
                if (keepChartView) {
                    chosen = chartView
                } else {
                    var best = 0f
                    val cellX = floor(cx / gridCell).toInt()
                    val cellZ = floor(cz / gridCell).toInt()
                    var candCount = 0
                    for (dx in -1..1) {
                        for (dz in -1..1) {
                            val list = viewBuckets[bucketKey(cellX + dx, cellZ + dz)] ?: continue
                            for (v in list) {
                                if (candCount < candidates.size) candidates[candCount++] = v
                            }
                        }
                    }
                    for (i in 0 until candCount) {
                        val v = candidates[i]
                        if (v == chartView) continue
                        val s = scoreView(v, cx, cy, cz, nx, ny, nz)
                        if (s > best) { best = s; chosen = v }
                    }
                    if (chosen < 0) {
                        // Nothing close sees it (for example a tall outdoor
                        // wall): test every view before giving up.
                        for (v in 0 until viewCount) {
                            if (v == chartView) continue
                            val s = scoreView(v, cx, cy, cz, nx, ny, nz)
                            if (s > best) { best = s; chosen = v }
                        }
                    }
                    if (chosen < 0 && chartScore > 0f) chosen = chartView
                }
                triAssigned[f] = chosen
                if (chosen >= 0) {
                    counts[chosen]++
                    assignedTotal++
                }
            }
            if (assignedTotal == 0) return null
            val viewOffsets = IntArray(viewCount + 1)
            for (v in 0 until viewCount) viewOffsets[v + 1] = viewOffsets[v] + counts[v]
            val cursor = viewOffsets.copyOf()
            val triByView = IntArray(assignedTotal)
            for (f in 0 until triangleCount) {
                val v = triAssigned[f]
                if (v >= 0) triByView[cursor[v]++] = f
            }

            val atlasPixels = IntArray(S * S) { 0xFF808080.toInt() }
            val written = BooleanArray(S * S)
            return SpaceTextureAtlas(
                mesh = mesh,
                views = views,
                atlasSize = S,
                charts = charts,
                triChart = triChart,
                triByView = triByView,
                viewOffsets = viewOffsets,
                cornersUvs = cornerUvs,
                pixels = atlasPixels,
                written = written,
                colorSumR = FloatArray(vertexCount),
                colorSumG = FloatArray(vertexCount),
                colorSumB = FloatArray(vertexCount),
                colorWeight = FloatArray(vertexCount)
            )
        }
    }
}
