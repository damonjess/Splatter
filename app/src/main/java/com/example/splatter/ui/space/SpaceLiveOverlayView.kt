package com.example.splatter.ui.space

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.example.splatter.processor.space.SpaceCoverageFlags
import com.example.splatter.processor.space.SpaceLiveSnapshot
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Live Space overlay drawn on top of the AR camera preview:
 *  - projects the throttled live depth point cloud into the current camera
 *    view with the ARCore view/projection matrices (scanned surface indicators),
 *  - shows a top-down coverage map with floor / wall / ceiling / gaps /
 *    frontier and the current camera arrow (mesh coverage overlay and
 *    unscanned-area hints),
 *  - marks room sections.
 *
 * Drawing is GPU-friendly: the plan is rendered once per tracker snapshot
 * into a small cached bitmap; only points are redrawn when the camera moves.
 */
class SpaceLiveOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: android.util.AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val planPx = (148f * density).toInt()
    private val planBmpSize = 180
    private val planMargin = 14f * density
    private val topOffset = 96f * density

    private var snapshot: SpaceLiveSnapshot? = null
    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)
    private val mvp = FloatArray(16)
    @Volatile
    private var hasCamera = false

    private var planBitmap: Bitmap? = null
    private val planCanvas by lazy { Canvas() }
    private var planMinX = -5f
    private var planMaxX = 5f
    private var planMinZ = -5f
    private var planMaxZ = 5f
    private var planScale = 1f
    private var planOffX = 0f
    private var planOffY = 0f
    private var planValid = false

    private val planPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isFilterBitmap = true
        alpha = 235
    }
    private val cellPaint = Paint().apply { style = Paint.Style.FILL }
    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 12, 16, 23)
        style = Paint.Style.FILL
    }
    private val panelStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(60, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val cameraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 193, 86)
        style = Paint.Style.FILL
    }
    private val cameraLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 193, 86)
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val roomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val cameraCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(16, 20, 28)
        style = Paint.Style.FILL
    }
    private val pointPaints = arrayOf(
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(205, 79, 227, 193); strokeWidth = 5.2f * density
            strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE
        },
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(205, 120, 183, 255); strokeWidth = 5.2f * density
            strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE
        },
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(195, 255, 197, 107); strokeWidth = 5.2f * density
            strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE
        },
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(190, 230, 236, 245); strokeWidth = 5.2f * density
            strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE
        }
    )
    private val bucketCapacity = 650
    private val buckets = Array(4) { FloatArray(bucketCapacity * 2) }
    private val bucketCounts = IntArray(4)
    private val panelRect = RectF()
    private val dstRect = RectF()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 255, 255, 255)
        textSize = 9f * density
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        letterSpacing = 0.08f
    }

    /** Called on the UI thread with a new tracker snapshot. */
    fun updateSnapshot(value: SpaceLiveSnapshot?) {
        snapshot = value
        rebuildPlan(value)
        invalidate()
    }

    /** Called with the ARCore camera view and projection matrices. */
    fun updateCameraMatrices(view: FloatArray, projection: FloatArray) {
        if (view.size < 16 || projection.size < 16) return
        System.arraycopy(view, 0, viewMatrix, 0, 16)
        System.arraycopy(projection, 0, projMatrix, 0, 16)
        hasCamera = true
        postInvalidate()
    }

    fun clearCamera() {
        hasCamera = false
        postInvalidate()
    }

    fun release() {
        planBitmap?.recycle()
        planBitmap = null
    }

    private fun rebuildPlan(s: SpaceLiveSnapshot?) {
        planValid = false
        if (s == null || s.coverageFlags.isEmpty() || s.gridCells <= 0) return
        val n = s.gridCells
        val flags = s.coverageFlags
        var minIx = Int.MAX_VALUE; var maxIx = -Int.MAX_VALUE
        var minIz = Int.MAX_VALUE; var maxIz = -Int.MAX_VALUE
        for (iz in 0 until n) {
            val row = iz * n
            for (ix in 0 until n) {
                val f = flags[row + ix].toInt()
                if ((f and SpaceCoverageFlags.FOOTPRINT) != 0) {
                    if (ix < minIx) minIx = ix
                    if (ix > maxIx) maxIx = ix
                    if (iz < minIz) minIz = iz
                    if (iz > maxIz) maxIz = iz
                }
            }
        }
        if (minIx > maxIx || minIz > maxIz) return
        val cell = s.gridCellM
        val margin = 1.4f
        planMinX = s.gridOriginX + minIx * cell - margin
        planMaxX = s.gridOriginX + (maxIx + 1) * cell + margin
        planMinZ = s.gridOriginZ + minIz * cell - margin
        planMaxZ = s.gridOriginZ + (maxIz + 1) * cell + margin
        val spanX = max(2f, planMaxX - planMinX)
        val spanZ = max(2f, planMaxZ - planMinZ)
        val maxSpan = max(spanX, spanZ)
        // Square world window around the footprint so the map keeps aspect.
        val cx = (planMinX + planMaxX) * 0.5f
        val cz = (planMinZ + planMaxZ) * 0.5f
        planMinX = cx - maxSpan * 0.5f
        planMaxX = cx + maxSpan * 0.5f
        planMinZ = cz - maxSpan * 0.5f
        planMaxZ = cz + maxSpan * 0.5f
        planScale = planBmpSize / maxSpan
        planOffX = 0f
        planOffY = 0f

        var bmp = planBitmap
        if (bmp == null) {
            bmp = Bitmap.createBitmap(planBmpSize, planBmpSize, Bitmap.Config.ARGB_8888)
            planBitmap = bmp
        } else {
            bmp.eraseColor(Color.TRANSPARENT)
        }
        planCanvas.setBitmap(bmp)
        val pxPerCell = cell * planScale
        val drawSize = max(1f, pxPerCell)
        for (iz in 0 until n) {
            val row = iz * n
            val py = planOffY + (s.gridOriginZ + iz * cell - planMinZ) * planScale
            for (ix in 0 until n) {
                val f = flags[row + ix].toInt()
                if (f == 0) continue
                val px = planOffX + (s.gridOriginX + ix * cell - planMinX) * planScale
                val color = when {
                    (f and SpaceCoverageFlags.FLOOR) != 0 -> Color.argb(215, 52, 199, 170)
                    (f and SpaceCoverageFlags.WALL) != 0 -> Color.argb(220, 94, 158, 255)
                    (f and SpaceCoverageFlags.CEILING) != 0 -> Color.argb(165, 227, 163, 58)
                    (f and SpaceCoverageFlags.GAP) != 0 -> Color.argb(190, 232, 76, 84)
                    (f and SpaceCoverageFlags.FRONTIER) != 0 -> Color.argb(42, 255, 255, 255)
                    else -> continue
                }
                cellPaint.color = color
                planCanvas.drawRect(px, py, px + drawSize, py + drawSize, cellPaint)
            }
        }
        planCanvas.setBitmap(null)
        planValid = true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val s = snapshot ?: return
        if (s.samples <= 0) return

        // 1. Live reconstructed points projected into the camera image.
        if (hasCamera && s.livePoints.count > 0) {
            drawProjectedPoints(canvas, s)
        }

        // 2. Top-down coverage map panel.
        if (planValid && planBitmap != null) {
            val left = width - planMargin - planPx
            val top = topOffset
            panelRect.set(left, top, left + planPx, top + planPx)
            canvas.drawRoundRect(panelRect, 14f * density, 14f * density, panelPaint)
            canvas.drawRoundRect(panelRect, 14f * density, 14f * density, panelStroke)
            val inset = 5f * density
            dstRect.set(left + inset, top + inset, left + planPx - inset, top + planPx - inset)
            planBitmap?.let { canvas.drawBitmap(it, null, dstRect, planPaint) }
            canvas.drawText("LIVE MAP", left + 10f * density, top + 15f * density, textPaint)
            drawPlanMarkers(canvas, s, dstRect)
        }
    }

    private fun drawProjectedPoints(canvas: Canvas, s: SpaceLiveSnapshot) {
        // MVP = projection * view (column-major 4x4).
        for (c in 0 until 4) {
            for (r in 0 until 4) {
                var sum = 0f
                for (k in 0 until 4) {
                    sum += projMatrix[k * 4 + r] * viewMatrix[c * 4 + k]
                }
                mvp[c * 4 + r] = sum
            }
        }
        java.util.Arrays.fill(bucketCounts, 0)
        val pts = s.livePoints.positions
        val cols = s.livePoints.colors
        val count = s.livePoints.count
        val stride = max(1, ceil(count / 900f).toInt())
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w * 0.5f
        val cy = h * 0.5f
        var i = 0
        while (i < count) {
            val p = i * 3
            val x = pts[p]; val y = pts[p + 1]; val z = pts[p + 2]
            val clipX = mvp[0] * x + mvp[4] * y + mvp[8] * z + mvp[12]
            val clipY = mvp[1] * x + mvp[5] * y + mvp[9] * z + mvp[13]
            val clipW = mvp[3] * x + mvp[7] * y + mvp[11] * z + mvp[15]
            if (clipW > 0.05f) {
                val ndcX = clipX / clipW
                val ndcY = clipY / clipW
                if (ndcX > -1.05f && ndcX < 1.05f && ndcY > -1.05f && ndcY < 1.05f) {
                    val r = cols[p]; val g = cols[p + 1]; val b = cols[p + 2]
                    val bucket = when {
                        r > 0.9f && g < 0.86f && b < 0.62f -> 2 // ceiling
                        g > r + 0.12f && g >= b - 0.05f -> 0 // floor
                        b > r + 0.15f -> 1 // wall
                        else -> 3 // objects
                    }
                    val n = bucketCounts[bucket]
                    if (n < bucketCapacity) {
                        val arr = buckets[bucket]
                        arr[n * 2] = cx + ndcX * cx
                        arr[n * 2 + 1] = cy - ndcY * cy
                        bucketCounts[bucket] = n + 1
                    }
                }
            }
            i += stride
        }
        for (bucket in 0 until 4) {
            val n = bucketCounts[bucket]
            if (n > 0) {
                canvas.drawPoints(buckets[bucket], 0, n * 2, pointPaints[bucket])
            }
        }
    }

    private fun drawPlanMarkers(canvas: Canvas, s: SpaceLiveSnapshot, dst: RectF) {
        if (planMaxX - planMinX <= 0f || planMaxZ - planMinZ <= 0f) return
        val sx = dst.width() / (planMaxX - planMinX)
        val sz = dst.height() / (planMaxZ - planMinZ)
        fun px(x: Float) = dst.left + (x - planMinX) * sx
        fun pz(z: Float) = dst.top + (z - planMinZ) * sz

        // Room section markers when more than one room exists.
        if (s.roomCount > 1) {
            for (room in s.rooms) {
                canvas.drawCircle(px(room.centerX), pz(room.centerZ), 3.2f * density, roomPaint)
            }
        }
        // Current camera and forward arrow.
        val camPx = px(s.cameraX)
        val camPz = pz(s.cameraZ)
        val yaw = Math.toRadians(s.cameraYawDegrees.toDouble())
        val len = 15f * density
        val fx = sin(yaw).toFloat()
        val fz = cos(yaw).toFloat()
        canvas.drawLine(camPx, camPz, camPx + fx * len, camPz + fz * len, cameraLinePaint)
        canvas.drawCircle(camPx, camPz, 4.2f * density, cameraPaint)
        canvas.drawCircle(camPx, camPz, 1.6f * density, cameraCorePaint)
    }
}
