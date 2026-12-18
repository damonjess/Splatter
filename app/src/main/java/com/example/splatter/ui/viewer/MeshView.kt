package com.example.splatter.ui.viewer

import android.content.Context
import android.opengl.GLSurfaceView
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import com.example.splatter.model.SplatPoint
import com.example.splatter.processor.mesh.TriangleMesh
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.tan

/**
 * Orbit-controlled 3D mesh viewport with Polycam-style interactions:
 *  - one-finger orbit
 *  - two-finger drag to move the model in the view plane
 *  - pinch to zoom
 *  - turntable auto-rotate ([setAutoRotate]) that pauses on touch
 *  - flick inertia after a fast orbit
 *  - double-tap to reset the view
 *
 * Touch handling is done pointer-by-pointer so changing the number of
 * fingers (pinch start/end) never makes the camera jump.
 */
class MeshView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GLSurfaceView(context, attrs) {

    val renderer = GLMeshRenderer()

    // ---- Space viewer hooks ----
    /** When true, single taps are sent to [onPickRequest] instead of orbiting/double-tap reset. */
    @Volatile
    var measureMode = false
    /** Called on the UI thread with viewport pixel coordinates for a single tap. */
    var onPickRequest: ((Float, Float) -> Unit)? = null
    /** Called on the UI thread when a touch or mode change stops turntable spin. */
    var onSpinStopped: (() -> Unit)? = null

    // ---- turntable ----
    private var autoRotate = false
    private val turntableTicker = object : Runnable {
        override fun run() {
            if (!autoRotate) return
            renderer.yawDegrees = (renderer.yawDegrees + 0.35f) % 360f
            requestRender()
            postDelayed(this, 16)
        }
    }

    // ---- flick inertia ----
    private var inertia = false
    private var inertiaVelocity = 0f
    private val inertiaTicker = object : Runnable {
        override fun run() {
            if (!inertia) return
            renderer.yawDegrees = (renderer.yawDegrees + inertiaVelocity * 0.02f) % 360f
            inertiaVelocity *= 0.93f
            requestRender()
            if (abs(inertiaVelocity) > 8f) {
                postDelayed(this, 16)
            } else {
                inertia = false
            }
        }
    }

    // ---- touch state ----
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var lastX = 0f
    private var lastY = 0f
    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private var lastPinchSpan = 0f
    private var usedMultiTouch = false
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var lastTapTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var velocityTracker: VelocityTracker? = null

    init {
        setEGLContextClientVersion(3)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun setMesh(mesh: TriangleMesh, reframe: Boolean = true) {
        queueEvent {
            renderer.setMesh(mesh, reframe)
            requestRender()
        }
    }

    /** Switches the viewport to the LiDAR-style coloured point cloud. */
    fun setPointCloud(points: List<SplatPoint>, reframe: Boolean = false) {
        queueEvent {
            renderer.setPointCloud(points, reframe)
            requestRender()
        }
    }

    fun setPointCloud(positions: FloatArray, colors: FloatArray, count: Int, reframe: Boolean = false) {
        queueEvent {
            renderer.setPointCloud(positions, colors, count, reframe)
            requestRender()
        }
    }

    /** Closer, higher dollhouse framing used by the Room Map views. */
    fun setDollhouseFraming() {
        queueEvent {
            renderer.setFraming(pitch = 28f, distanceFactor = 1.3f)
            requestRender()
        }
    }

    fun setPointSize(px: Float) {
        queueEvent {
            renderer.lidarPointSize = px
            requestRender()
        }
    }

    fun setWireframe(enabled: Boolean) {
        queueEvent {
            renderer.setWireframeEnabled(enabled)
            requestRender()
        }
    }

    /** 0 = photo / vertex colour, 1 = clay, 2 = wireframe. */
    fun setRenderStyle(style: Int) {
        queueEvent {
            renderer.applyRenderStyle(style)
            requestRender()
        }
    }

    fun setPhotoTexture(bitmap: android.graphics.Bitmap, cornerUvs: FloatArray) {
        queueEvent {
            renderer.setPhotoTexture(bitmap, cornerUvs)
            requestRender()
        }
    }

    fun clearPhotoTexture() {
        queueEvent {
            renderer.clearPhotoTexture()
            requestRender()
        }
    }

    fun setCeilingCutaway(enabled: Boolean, cutY: Float) {
        queueEvent {
            renderer.setCeilingCutaway(enabled, cutY)
            requestRender()
        }
    }

    fun setMeasureOverlay(points: List<FloatArray>) {
        val copy = points.map { it.copyOf() }
        queueEvent {
            renderer.setMeasureOverlay(copy)
            requestRender()
        }
    }

    fun setWalkMode(enabled: Boolean, x: Float, y: Float, z: Float, yawDeg: Float = 0f) {
        if (enabled) stopMotion()
        queueEvent {
            renderer.setWalkthrough(enabled, x, y, z, yawDeg)
            requestRender()
        }
    }

    /** Moves the first-person camera in its horizontal plane. */
    fun moveWalk(forward: Float, strafe: Float, distance: Float = 0.4f) {
        renderer.moveWalk(forward, strafe, distance)
        requestRender()
    }

    fun presetTopDown() {
        stopMotion()
        queueEvent {
            renderer.presetTopDown()
            requestRender()
        }
    }

    fun presetFloorLevel() {
        stopMotion()
        queueEvent {
            renderer.presetFloorLevel()
            requestRender()
        }
    }

    fun copyCamera(viewOut: FloatArray, projOut: FloatArray, posOut: FloatArray): Boolean =
        renderer.copyCamera(viewOut, projOut, posOut)

    /** Turntable spin. Any touch pauses it; toggle again to resume. */
    fun setAutoRotate(enabled: Boolean) {
        autoRotate = enabled
        if (enabled) {
            inertia = false
            removeCallbacks(inertiaTicker)
            removeCallbacks(turntableTicker)
            postDelayed(turntableTicker, 16)
        } else {
            removeCallbacks(turntableTicker)
        }
    }

    fun resetCamera() {
        queueEvent {
            // Re-frame the whole model using the bounds captured at upload time,
            // not the AR world origin.
            renderer.resetView()
            requestRender()
        }
    }

    /** Set the viewport clear colour. `variant`: 0 = studio dark, 1 = neutral grey, 2 = white. */
    fun setBackground(variant: Int) {
        queueEvent {
            when (variant) {
                1 -> renderer.setBackgroundColor(0.20f, 0.21f, 0.24f)
                2 -> renderer.setBackgroundColor(0.93f, 0.94f, 0.96f)
                else -> renderer.setBackgroundColor(0.04f, 0.043f, 0.058f)
            }
            requestRender()
        }
    }

    private fun stopMotion() {
        val wasRotating = autoRotate
        autoRotate = false
        inertia = false
        removeCallbacks(turntableTicker)
        removeCallbacks(inertiaTicker)
        if (wasRotating) onSpinStopped?.invoke()
    }

    override fun onDetachedFromWindow() {
        stopMotion()
        velocityTracker?.recycle()
        velocityTracker = null
        super.onDetachedFromWindow()
    }

    /**
     * Moves the orbit target so the model follows two fingers in the screen
     * plane. The step is scaled by camera distance so the model stays under
     * the fingers at any zoom level.
     */
    private fun panByScreen(dxF: Float, dyF: Float) {
        if (dxF == 0f && dyF == 0f) return
        val viewHeight = height.coerceAtLeast(1).toFloat()
        val worldPerPx = (2f * renderer.cameraDistance * tan(Math.toRadians(45.0 / 2.0)).toFloat()) / viewHeight
        val yaw = Math.toRadians(renderer.yawDegrees.toDouble()).toFloat()
        val pitch = Math.toRadians(renderer.pitchDegrees.toDouble()).toFloat()
        val rightX = cos(yaw)
        val rightZ = -sin(yaw)
        val upX = -sin(yaw) * sin(pitch)
        val upY = cos(pitch)
        val upZ = -cos(yaw) * sin(pitch)
        renderer.targetX += (-rightX * dxF + upX * dyF) * worldPerPx
        renderer.targetY += (upY * dyF) * worldPerPx
        renderer.targetZ += (-rightZ * dxF + upZ * dyF) * worldPerPx
    }

    private fun startMultiTouch(event: MotionEvent) {
        if (event.pointerCount < 2) return
        val x0 = event.getX(0); val y0 = event.getY(0)
        val x1 = event.getX(1); val y1 = event.getY(1)
        lastFocusX = (x0 + x1) * 0.5f
        lastFocusY = (y0 + y1) * 0.5f
        lastPinchSpan = hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat().coerceAtLeast(1f)
        usedMultiTouch = true
        inertia = false
        removeCallbacks(inertiaTicker)
        velocityTracker?.clear()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopMotion()
                activePointerId = event.getPointerId(0)
                lastX = event.x
                lastY = event.y
                downX = event.x
                downY = event.y
                downTime = event.eventTime
                usedMultiTouch = false
                lastPinchSpan = 0f
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                startMultiTouch(event)
            }

            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                if (event.pointerCount >= 2) {
                    if (lastPinchSpan <= 0f) startMultiTouch(event)
                    val x0 = event.getX(0); val y0 = event.getY(0)
                    val x1 = event.getX(1); val y1 = event.getY(1)
                    val focusX = (x0 + x1) * 0.5f
                    val focusY = (y0 + y1) * 0.5f
                    val span = hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat().coerceAtLeast(1f)
                    val dFocusX = focusX - lastFocusX
                    val dFocusY = focusY - lastFocusY
                    val scale = (span / lastPinchSpan).coerceIn(0.5f, 2f)
                    // Moving fingers apart zooms in (smaller orbit distance).
                    renderer.cameraDistance = (renderer.cameraDistance / scale).coerceIn(0.25f, 80f)
                    panByScreen(dFocusX, dFocusY)
                    lastFocusX = focusX
                    lastFocusY = focusY
                    lastPinchSpan = span
                    requestRender()
                } else if (event.pointerCount == 1) {
                    val index = event.findPointerIndex(activePointerId)
                    if (index < 0) {
                        activePointerId = event.getPointerId(0)
                        lastX = event.getX(0)
                        lastY = event.getY(0)
                    } else {
                        val x = event.getX(index)
                        val y = event.getY(index)
                        if (usedMultiTouch) {
                            // Finger lifted from a pinch: continue from here, no jump.
                            lastX = x
                            lastY = y
                            usedMultiTouch = false
                        } else {
                            val dx = x - lastX
                            val dy = y - lastY
                            if (renderer.walkMode) {
                                renderer.rotateWalk(dx * 0.18f, dy * 0.18f)
                            } else {
                                renderer.yawDegrees = (renderer.yawDegrees - dx * 0.3f) % 360f
                                renderer.pitchDegrees = (renderer.pitchDegrees + dy * 0.3f).coerceIn(-85f, 85f)
                            }
                            lastX = x
                            lastY = y
                            requestRender()
                        }
                    }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val upIndex = event.actionIndex
                val upId = event.getPointerId(upIndex)
                if (upId == activePointerId) {
                    val newIndex = if (upIndex == 0) 1 else 0
                    if (newIndex < event.pointerCount) {
                        activePointerId = event.getPointerId(newIndex)
                        lastX = event.getX(newIndex)
                        lastY = event.getY(newIndex)
                    }
                } else {
                    val idx = event.findPointerIndex(activePointerId)
                    if (idx >= 0) {
                        lastX = event.getX(idx)
                        lastY = event.getY(idx)
                    }
                }
                // Keep usedMultiTouch set so the next single-finger move does
                // not orbit from a stale baseline.
                usedMultiTouch = true
                lastPinchSpan = 0f
                velocityTracker?.clear()
            }

            MotionEvent.ACTION_UP -> {
                val duration = event.eventTime - downTime
                val moved = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble())
                val wasTap = duration < 350 && moved < dp(16f)
                if (wasTap) {
                    if (measureMode) {
                        onPickRequest?.invoke(event.x, event.y)
                    } else if (!renderer.walkMode) {
                        val now = event.eventTime
                        val tapDist = hypot((event.x - lastTapX).toDouble(), (event.y - lastTapY).toDouble())
                        if (now - lastTapTime < 300 && tapDist < dp(48f)) {
                            lastTapTime = 0L
                            resetCamera()
                        } else {
                            lastTapTime = now
                            lastTapX = event.x
                            lastTapY = event.y
                        }
                    }
                } else if (!usedMultiTouch && !renderer.walkMode && velocityTracker != null && event.pointerCount == 1) {
                    velocityTracker?.addMovement(event)
                    velocityTracker?.computeCurrentVelocity(1000)
                    val vx = velocityTracker?.xVelocity ?: 0f
                    val vy = velocityTracker?.yVelocity ?: 0f
                    if (abs(vx) > 350f && abs(vx) > abs(vy)) {
                        inertia = true
                        inertiaVelocity = -vx * 0.02f
                        postDelayed(inertiaTicker, 16)
                    }
                }
                activePointerId = MotionEvent.INVALID_POINTER_ID
                usedMultiTouch = false
                lastPinchSpan = 0f
                velocityTracker?.recycle()
                velocityTracker = null
            }

            MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                usedMultiTouch = false
                lastPinchSpan = 0f
                velocityTracker?.recycle()
                velocityTracker = null
            }
        }
        return true
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
