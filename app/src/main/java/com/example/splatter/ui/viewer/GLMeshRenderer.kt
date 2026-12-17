package com.example.splatter.ui.viewer

import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.util.Log
import com.example.splatter.model.SplatPoint
import com.example.splatter.processor.mesh.TriangleMesh
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Renders either a [TriangleMesh] with per-vertex photo colours and simple
 * headlight shading, or a dense coloured point cloud in the "LiDAR" style
 * (crisp glowing dots on a dark background). Both use the same orbit camera,
 * so the Room Map can switch between the photo-textured dollhouse view and
 * the point-cloud view without moving the view.
 */
class GLMeshRenderer : GLSurfaceView.Renderer {

    private var programHandle = 0
    private var mvpMatrixHandle = 0
    private var mvMatrixHandle = 0
    private var wireframeHandle = 0
    private var pointModeHandle = 0
    private var pointSizeHandle = 0
    private var posAttribHandle = 0
    private var colorAttribHandle = 0
    private var normalAttribHandle = 0

    private val mvpMatrix = FloatArray(16)
    private val mvMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val projectionMatrix = FloatArray(16)

    // Camera orbit controls (mirrors GLSplatRenderer)
    var pitchDegrees = 20f
    var yawDegrees = 45f
    var cameraDistance = 2.5f
    var targetX = 0f
    var targetY = 0f
    var targetZ = 0f

    /** When true, draws only a wireframe instead of the shaded surface. */
    var wireframeMode = false

    /** Size of a LiDAR point in pixels before distance scaling. */
    var lidarPointSize = 4.5f
        set(value) {
            field = value.coerceIn(1.5f, 24f)
        }

    // Background colour used for the viewport clear (RGBA).
    private var bgR = 0.04f
    private var bgG = 0.043f
    private var bgB = 0.058f

    // "Home" framing captured from the model bounds so Reset View can return
    // to a view that actually frames the room.
    private var homeX = 0f
    private var homeY = 0f
    private var homeZ = 0f
    private var homeDistance = 2.5f
    private var hasFraming = false
    private var defaultPitchDegrees = 20f
    private var framingDistanceFactor = 1.8f

    // Mesh buffers
    private var vertexBuffer: FloatBuffer? = null
    private var colorBuffer: FloatBuffer? = null
    private var normalBuffer: FloatBuffer? = null
    private var indexBuffer: IntBuffer? = null
    private var lineIndexBuffer: IntBuffer? = null
    private var lineIndexCount = 0
    private var indexCount = 0
    private var pointCount = 0
    private var triangleSource: IntArray? = null

    // LiDAR point cloud buffers
    private var cloudVertexBuffer: FloatBuffer? = null
    private var cloudColorBuffer: FloatBuffer? = null
    private var cloudPointCount = 0
    private var cloudBounds: FloatArray? = null
    private var lastCloudPositions: FloatArray? = null
    private var showPointCloud = false

    // Cheap guards against re-uploading the same model during recomposition.
    private var lastMesh: TriangleMesh? = null
    private var lastPoints: List<SplatPoint>? = null

    @Synchronized
    fun setMesh(mesh: TriangleMesh, reframe: Boolean = true) {
        if (lastMesh === mesh && vertexBuffer != null) {
            // Mesh is already on the GPU; release any point-cloud buffers.
            freePointCloudBuffers()
            showPointCloud = false
            if (reframe) frameOnBounds(mesh.boundingBox())
            return
        }
        // Only one model is kept on the GPU at a time so a large room mesh
        // and a large point cloud do not both sit in memory.
        freePointCloudBuffers()
        showPointCloud = false
        val vertexCount = mesh.vertexCount
        if (vertexCount == 0) {
            freeMeshBuffers()
            return
        }

        val bb = mesh.boundingBox()
        if (reframe || !hasFraming) {
            frameOnBounds(bb)
        }

        vertexBuffer = toFloatBuffer(mesh.positions)
        colorBuffer = toFloatBuffer(mesh.colors)
        normalBuffer = toFloatBuffer(mesh.normals)

        indexCount = mesh.triangles.size
        pointCount = vertexCount
        triangleSource = mesh.triangles
        indexBuffer = if (indexCount > 0) {
            ByteBuffer.allocateDirect(indexCount * 4)
                .order(ByteOrder.nativeOrder()).asIntBuffer().apply { put(mesh.triangles); position(0) }
        } else null
        lineIndexBuffer = null
        lineIndexCount = 0
        if (wireframeMode) buildWireframeBuffer()
        lastMesh = mesh

        Log.i(TAG, "Uploaded mesh: $vertexCount vertices, ${mesh.triangleCount} triangles")
    }

    /**
     * Uploads a dense coloured point cloud for the LiDAR-style view. By
     * default the camera framing is kept so toggling between the dollhouse
     * mesh and the point cloud does not jump to a new angle.
     */
    @Synchronized
    fun setPointCloud(points: List<SplatPoint>, reframe: Boolean = false) {
        showPointCloud = true
        if (lastPoints === points && cloudVertexBuffer != null) {
            freeMeshBuffers()
            if (reframe) cloudBounds?.let { frameOnBounds(it) }
            return
        }
        freeMeshBuffers()
        if (points.isEmpty()) {
            freePointCloudBuffers()
            return
        }

        val n = points.size
        val pos = FloatArray(n * 3)
        val col = FloatArray(n * 3)
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var minZ = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
        for (i in 0 until n) {
            val p = points[i]
            val p3 = i * 3
            pos[p3] = p.x; pos[p3 + 1] = p.y; pos[p3 + 2] = p.z
            col[p3] = p.r.coerceIn(0f, 1f)
            col[p3 + 1] = p.g.coerceIn(0f, 1f)
            col[p3 + 2] = p.b.coerceIn(0f, 1f)
            if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x
            if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y
            if (p.z < minZ) minZ = p.z; if (p.z > maxZ) maxZ = p.z
        }
        cloudVertexBuffer = toFloatBuffer(pos)
        cloudColorBuffer = toFloatBuffer(col)
        cloudPointCount = n
        lastPoints = points
        lastCloudPositions = null
        cloudBounds = floatArrayOf(minX, minY, minZ, maxX, maxY, maxZ)
        if (reframe || !hasFraming) {
            frameOnBounds(cloudBounds!!)
        }
        Log.i(TAG, "Uploaded $n LiDAR points")
    }

    /**
     * Uploads a point cloud from packed xyz positions and rgb colours (0..1).
     * Avoids allocating a SplatPoint per vertex for the dense Room Map cloud.
     */
    @Synchronized
    fun setPointCloud(
        positions: FloatArray,
        colors: FloatArray,
        count: Int,
        reframe: Boolean = false
    ) {
        showPointCloud = true
        if (lastCloudPositions === positions && cloudVertexBuffer != null) {
            freeMeshBuffers()
            if (reframe) cloudBounds?.let { frameOnBounds(it) }
            return
        }
        freeMeshBuffers()
        if (count <= 0 || positions.size < count * 3 || colors.size < count * 3) {
            freePointCloudBuffers()
            return
        }
        val n = count
        val pos = if (positions.size == n * 3) positions else positions.copyOf(n * 3)
        val col = if (colors.size == n * 3) colors else colors.copyOf(n * 3)
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var minZ = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
        var i = 0
        while (i < n * 3) {
            val x = pos[i]; val y = pos[i + 1]; val z = pos[i + 2]
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y
            if (z < minZ) minZ = z; if (z > maxZ) maxZ = z
            i += 3
        }
        cloudVertexBuffer = toFloatBuffer(pos)
        cloudColorBuffer = toFloatBuffer(col)
        cloudPointCount = n
        lastCloudPositions = positions
        lastPoints = null
        cloudBounds = floatArrayOf(minX, minY, minZ, maxX, maxY, maxZ)
        if (reframe || !hasFraming) {
            frameOnBounds(cloudBounds!!)
        }
        Log.i(TAG, "Uploaded $n LiDAR points")
    }

    /** Drops the mesh GPU buffers; it is re-uploaded when needed. */
    private fun freeMeshBuffers() {
        vertexBuffer = null
        colorBuffer = null
        normalBuffer = null
        indexBuffer = null
        lineIndexBuffer = null
        lineIndexCount = 0
        indexCount = 0
        pointCount = 0
        triangleSource = null
        lastMesh = null
    }

    /** Drops the point-cloud GPU buffers; it is re-uploaded when needed. */
    private fun freePointCloudBuffers() {
        cloudVertexBuffer = null
        cloudColorBuffer = null
        cloudPointCount = 0
        cloudBounds = null
        lastCloudPositions = null
        lastPoints = null
    }

    /** [bounds] is in [TriangleMesh.boundingBox] order: minX, minY, minZ, maxX, maxY, maxZ. */
    private fun frameOnBounds(bounds: FloatArray) {
        val minX = bounds[0]; val minY = bounds[1]; val minZ = bounds[2]
        val maxX = bounds[3]; val maxY = bounds[4]; val maxZ = bounds[5]
        targetX = (minX + maxX) * 0.5f
        targetY = (minY + maxY) * 0.5f
        targetZ = (minZ + maxZ) * 0.5f
        val sizeX = maxX - minX
        val sizeY = maxY - minY
        val sizeZ = maxZ - minZ
        val maxDim = maxOf(sizeX, sizeY, sizeZ).coerceAtLeast(0.05f)
        cameraDistance = maxDim * framingDistanceFactor

        homeX = targetX
        homeY = targetY
        homeZ = targetZ
        homeDistance = cameraDistance
        hasFraming = true
    }

    private fun toFloatBuffer(array: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(array.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(array); position(0) }

    fun setBackgroundColor(r: Float, g: Float, b: Float) {
        bgR = r; bgG = g; bgB = b
    }

    /** Enables or disables wireframe overlay; builds edge lines only when needed. */
    @Synchronized
    fun setWireframeEnabled(enabled: Boolean) {
        wireframeMode = enabled
        if (enabled && lineIndexBuffer == null) buildWireframeBuffer()
    }

    private fun buildWireframeBuffer() {
        val t = triangleSource ?: return
        val lines = IntArray((t.size / 3) * 6)
        var li = 0
        for (f in t.indices step 3) {
            val a = t[f]; val b = t[f + 1]; val c = t[f + 2]
            lines[li++] = a; lines[li++] = b
            lines[li++] = b; lines[li++] = c
            lines[li++] = c; lines[li++] = a
        }
        lineIndexCount = lines.size
        lineIndexBuffer = if (lines.isNotEmpty()) {
            ByteBuffer.allocateDirect(lines.size * 4)
                .order(ByteOrder.nativeOrder()).asIntBuffer().apply { put(lines); position(0) }
        } else null
    }

    /**
     * Sets the default framing used by [frameOnBounds] and [resetView].
     * Room Map uses a closer, higher dollhouse view; object viewers keep the
     * original 20 degree / 1.8x framing so models are not cropped.
     */
    @Synchronized
    fun setFraming(pitch: Float, distanceFactor: Float) {
        defaultPitchDegrees = pitch
        framingDistanceFactor = distanceFactor.coerceAtLeast(0.5f)
        pitchDegrees = pitch
    }

    /** Restore the framing captured from the model bounds. */
    fun resetView() {
        targetX = homeX
        targetY = homeY
        targetZ = homeZ
        cameraDistance = homeDistance
        pitchDegrees = defaultPitchDegrees
        yawDegrees = 45f
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(bgR, bgG, bgB, 1.0f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

        val vertexShaderCode = """
            #version 300 es
            uniform mat4 u_MVPMatrix;
            uniform mat4 u_MVMatrix;
            uniform float u_PointMode;
            uniform float u_PointSize;
            in vec3 a_Position;
            in vec3 a_Normal;
            in vec3 a_Color;
            out vec3 v_Color;
            out vec3 v_Normal;

            void main() {
                gl_Position = u_MVPMatrix * vec4(a_Position, 1.0);
                float dist = max(gl_Position.w, 0.1);
                if (u_PointMode > 0.5) {
                    gl_PointSize = clamp(u_PointSize * (6.0 / dist), 1.5, u_PointSize * 1.6);
                } else {
                    gl_PointSize = u_PointSize;
                }
                v_Normal = mat3(u_MVMatrix) * a_Normal;
                v_Color = a_Color;
            }
        """.trimIndent()

        val fragmentShaderCode = """
            #version 300 es
            precision highp float;
            in vec3 v_Color;
            in vec3 v_Normal;
            uniform float u_Wireframe;
            uniform float u_PointMode;
            out vec4 fragColor;

            void main() {
                if (u_PointMode > 0.5) {
                    // Round, slightly glowing LiDAR dot.
                    vec2 pc = gl_PointCoord - vec2(0.5);
                    float r = length(pc);
                    if (r > 0.5) discard;
                    float core = 1.0 - smoothstep(0.08, 0.5, r);
                    // Keep the real photo colour (light walls must not blow out to white).
                    vec3 glow = clamp(v_Color * 1.12 + 0.03, 0.0, 1.0);
                    fragColor = vec4(glow, 0.18 + 0.82 * core);
                    return;
                }
                if (u_Wireframe > 0.5) {
                    fragColor = vec4(0.15, 0.85, 0.85, 1.0);
                    return;
                }
                // Headlight shading in view space, double-sided, with a high
                // ambient term so photo colours stay close to the real photos.
                vec3 n = normalize(v_Normal);
                if (n.z < 0.0) n = -n;
                float diff = max(dot(n, normalize(vec3(0.25, 0.35, 0.9))), 0.0);
                vec3 shaded = v_Color * (0.92 + 0.28 * diff);
                fragColor = vec4(clamp(shaded, 0.0, 1.0), 1.0);
            }
        """.trimIndent()

        val vShader = loadShader(GLES30.GL_VERTEX_SHADER, vertexShaderCode)
        val fShader = loadShader(GLES30.GL_FRAGMENT_SHADER, fragmentShaderCode)

        programHandle = GLES30.glCreateProgram().apply {
            GLES30.glAttachShader(this, vShader)
            GLES30.glAttachShader(this, fShader)
            GLES30.glLinkProgram(this)
        }

        mvpMatrixHandle = GLES30.glGetUniformLocation(programHandle, "u_MVPMatrix")
        mvMatrixHandle = GLES30.glGetUniformLocation(programHandle, "u_MVMatrix")
        wireframeHandle = GLES30.glGetUniformLocation(programHandle, "u_Wireframe")
        pointModeHandle = GLES30.glGetUniformLocation(programHandle, "u_PointMode")
        pointSizeHandle = GLES30.glGetUniformLocation(programHandle, "u_PointSize")
        posAttribHandle = GLES30.glGetAttribLocation(programHandle, "a_Position")
        colorAttribHandle = GLES30.glGetAttribLocation(programHandle, "a_Color")
        normalAttribHandle = GLES30.glGetAttribLocation(programHandle, "a_Normal")
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
        val aspectRatio = width.toFloat() / height.coerceAtLeast(1)
        Matrix.perspectiveM(projectionMatrix, 0, 45f, aspectRatio, 0.05f, 200f)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClearColor(bgR, bgG, bgB, 1.0f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        val drawCloud = showPointCloud && cloudVertexBuffer != null && cloudPointCount > 0
        val drawMesh = !drawCloud && vertexBuffer != null
        if (!drawCloud && !drawMesh) return

        val pitchRad = Math.toRadians(pitchDegrees.toDouble()).toFloat()
        val yawRad = Math.toRadians(yawDegrees.toDouble()).toFloat()

        val camX = targetX + cameraDistance * kotlin.math.cos(pitchRad) * kotlin.math.sin(yawRad)
        val camY = targetY + cameraDistance * kotlin.math.sin(pitchRad)
        val camZ = targetZ + cameraDistance * kotlin.math.cos(pitchRad) * kotlin.math.cos(yawRad)

        Matrix.setLookAtM(viewMatrix, 0, camX, camY, camZ, targetX, targetY, targetZ, 0f, 1f, 0f)
        System.arraycopy(viewMatrix, 0, mvMatrix, 0, 16)
        Matrix.multiplyMM(mvpMatrix, 0, projectionMatrix, 0, viewMatrix, 0)

        GLES30.glUseProgram(programHandle)

        GLES30.glUniformMatrix4fv(mvpMatrixHandle, 1, false, mvpMatrix, 0)
        GLES30.glUniformMatrix4fv(mvMatrixHandle, 1, false, mvMatrix, 0)
        GLES30.glUniform1f(wireframeHandle, 0f)
        GLES30.glUniform1f(pointModeHandle, if (drawCloud) 1f else 0f)
        GLES30.glUniform1f(pointSizeHandle, if (drawCloud) lidarPointSize else 5.0f)

        if (drawCloud) {
            GLES30.glDisableVertexAttribArray(normalAttribHandle)
            cloudVertexBuffer?.let {
                GLES30.glEnableVertexAttribArray(posAttribHandle)
                GLES30.glVertexAttribPointer(posAttribHandle, 3, GLES30.GL_FLOAT, false, 0, it)
            }
            cloudColorBuffer?.let {
                GLES30.glEnableVertexAttribArray(colorAttribHandle)
                GLES30.glVertexAttribPointer(colorAttribHandle, 3, GLES30.GL_FLOAT, false, 0, it)
            }
            // No depth writes: the cloud reads as a translucent floating set
            // of laser dots, even where surfaces overlap.
            GLES30.glDepthMask(false)
            GLES30.glDrawArrays(GLES30.GL_POINTS, 0, cloudPointCount)
            GLES30.glDepthMask(true)
        } else {
            vertexBuffer?.let {
                GLES30.glEnableVertexAttribArray(posAttribHandle)
                GLES30.glVertexAttribPointer(posAttribHandle, 3, GLES30.GL_FLOAT, false, 0, it)
            }
            colorBuffer?.let {
                GLES30.glEnableVertexAttribArray(colorAttribHandle)
                GLES30.glVertexAttribPointer(colorAttribHandle, 3, GLES30.GL_FLOAT, false, 0, it)
            }
            normalBuffer?.let {
                GLES30.glEnableVertexAttribArray(normalAttribHandle)
                GLES30.glVertexAttribPointer(normalAttribHandle, 3, GLES30.GL_FLOAT, false, 0, it)
            }
            // Triangle mesh: shaded surface (skipped in wireframe-only mode).
            // Sparse point cloud (SfM fallback): draw its coloured points.
            if (indexCount == 0) {
                GLES30.glDrawArrays(GLES30.GL_POINTS, 0, pointCount)
            } else if (!wireframeMode) {
                indexBuffer?.let { idx ->
                    idx.position(0)
                    GLES30.glDrawElements(GLES30.GL_TRIANGLES, indexCount, GLES30.GL_UNSIGNED_INT, idx)
                }
            }

            // Wireframe mode: draw mesh edges as cyan lines (no fill underneath,
            // so no z-fighting).
            if (wireframeMode && indexCount > 0 && lineIndexCount > 0) {
                GLES30.glUniform1f(wireframeHandle, 1f)
                GLES30.glLineWidth(2f)
                lineIndexBuffer?.let { idx ->
                    idx.position(0)
                    GLES30.glDrawElements(GLES30.GL_LINES, lineIndexCount, GLES30.GL_UNSIGNED_INT, idx)
                }
            }
        }

        GLES30.glDisableVertexAttribArray(posAttribHandle)
        GLES30.glDisableVertexAttribArray(colorAttribHandle)
        GLES30.glDisableVertexAttribArray(normalAttribHandle)
    }

    private fun loadShader(type: Int, shaderCode: String): Int {
        return GLES30.glCreateShader(type).also { shader ->
            GLES30.glShaderSource(shader, shaderCode)
            GLES30.glCompileShader(shader)
        }
    }

    companion object {
        private const val TAG = "GLMeshRenderer"
    }
}
