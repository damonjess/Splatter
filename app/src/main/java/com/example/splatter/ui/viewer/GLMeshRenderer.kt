package com.example.splatter.ui.viewer

import android.graphics.Bitmap
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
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

    // ---- Space viewer extensions -------------------------------------------
    /** 0 = photo (texture; vertex colours fallback), 1 = clay, 2 = wireframe. */
    @Volatile
    var renderStyle = 0

    private var clayHandle = 0
    private var cutawayHandle = 0
    private var cutYHandle = 0
    private var cutawayEnabled = false
    private var cutawayY = Float.MAX_VALUE

    // Textured photo-atlas program and geometry.
    private var texProgram = 0
    private var texMvpHandle = 0
    private var texSamplerHandle = 0
    private var texCutawayHandle = 0
    private var texCutYHandle = 0
    private var texPosHandle = 0
    private var texUvHandle = 0
    private var glTextureId = 0
    private var atlasBitmap: Bitmap? = null
    private var cornerUvs: FloatArray? = null
    private var textureDirty = false
    private var textureReady = false
    private var texturedPosBuffer: FloatBuffer? = null
    private var texturedUvBuffer: FloatBuffer? = null
    private var texturedVertexCount = 0
    private var texturedSourceMesh: TriangleMesh? = null
    private var texturedSourceUvs: FloatArray? = null

    // First-person walkthrough camera.
    @Volatile
    var walkMode = false
    @Volatile
    private var walkX = 0f
    @Volatile
    private var walkY = 1.55f
    @Volatile
    private var walkZ = 0f
    @Volatile
    private var walkYawDeg = 0f
    @Volatile
    private var walkPitchDeg = 0f

    // Measurement markers / lines.
    private var measurePosBuffer: FloatBuffer? = null
    private var measureLineBuffer: FloatBuffer? = null
    private var measurePointCount = 0
    private var measureLineCount = 0

    // Latest camera matrices for screen-ray picking.
    private val cameraLock = Any()
    private val viewSnapshot = FloatArray(16)
    private val projSnapshot = FloatArray(16)
    private val camPosSnapshot = FloatArray(3)
    private var hasCameraSnapshot = false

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
        clearPhotoTexture()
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

    /** Drops expanded textured buffers (the atlas bitmap is kept). */
    private fun freeTexturedBuffers() {
        texturedPosBuffer = null
        texturedUvBuffer = null
        texturedVertexCount = 0
        texturedSourceMesh = null
        texturedSourceUvs = null
        textureReady = false
    }

    /** Frees the photo atlas bitmap and GL texture. Runs on the GL thread. */
    @Synchronized
    fun clearPhotoTexture() {
        freeTexturedBuffers()
        // The caller owns the bitmap; only the GL copy is released here.
        atlasBitmap = null
        cornerUvs = null
        textureDirty = false
        if (glTextureId != 0) {
            try {
                GLES30.glDeleteTextures(1, intArrayOf(glTextureId), 0)
            } catch (_: Exception) {
            }
            glTextureId = 0
        }
    }

    /**
     * Supplies the baked photo atlas (UVs: six floats per triangle, v=0 at
     * the top). Runs on the GL thread; texture upload and corner expansion
     * happen lazily on the next draw so the call itself is cheap.
     */
    @Synchronized
    fun setPhotoTexture(bitmap: Bitmap, uvs: FloatArray) {
        atlasBitmap = bitmap
        cornerUvs = uvs
        textureDirty = true
        freeTexturedBuffers()
    }

    @Synchronized
    fun setCeilingCutaway(enabled: Boolean, cutY: Float) {
        cutawayEnabled = enabled
        cutawayY = cutY
    }

    @Synchronized
    fun setMeasureOverlay(points: List<FloatArray>) {
        if (points.isEmpty()) {
            measurePosBuffer = null
            measureLineBuffer = null
            measurePointCount = 0
            measureLineCount = 0
            return
        }
        val pos = FloatArray(points.size * 3)
        for (i in points.indices) {
            val p = points[i]
            pos[i * 3] = p[0]; pos[i * 3 + 1] = p[1]; pos[i * 3 + 2] = p[2]
        }
        measurePosBuffer = toFloatBuffer(pos)
        measurePointCount = points.size
        val pairs = points.size / 2
        if (pairs > 0) {
            val lines = FloatArray(pairs * 6)
            var w = 0
            for (k in 0 until pairs) {
                for (end in 0..1) {
                    val p = points[k * 2 + end]
                    lines[w++] = p[0]; lines[w++] = p[1]; lines[w++] = p[2]
                }
            }
            measureLineBuffer = toFloatBuffer(lines)
            measureLineCount = pairs * 2
        } else {
            measureLineBuffer = null
            measureLineCount = 0
        }
    }

    @Synchronized
    fun setWalkthrough(enabled: Boolean, x: Float, y: Float, z: Float, yawDeg: Float = 0f) {
        walkMode = enabled
        if (enabled) {
            walkX = x; walkY = y; walkZ = z
            walkYawDeg = yawDeg
            walkPitchDeg = 0f
        }
    }

    @Synchronized
    fun moveWalk(forward: Float, strafe: Float, distance: Float) {
        val yaw = Math.toRadians(walkYawDeg.toDouble())
        val s = kotlin.math.sin(yaw).toFloat()
        val c = kotlin.math.cos(yaw).toFloat()
        // Forward at yaw 0 is -Z; right is +X.
        val fx = s; val fz = -c
        val rx = c; val rz = s
        walkX += (fx * forward + rx * strafe) * distance
        walkZ += (fz * forward + rz * strafe) * distance
    }

    @Synchronized
    fun rotateWalk(deltaYawDeg: Float, deltaPitchDeg: Float) {
        walkYawDeg = (walkYawDeg + deltaYawDeg) % 360f
        walkPitchDeg = (walkPitchDeg + deltaPitchDeg).coerceIn(-75f, 75f)
    }

    /** Top-down plan view. */
    @Synchronized
    fun presetTopDown() {
        walkMode = false
        pitchDegrees = 82f
        yawDegrees = 0f
        targetX = homeX; targetY = homeY; targetZ = homeZ
        cameraDistance = homeDistance * 0.95f
    }

    /** Low camera looking across the floor. */
    @Synchronized
    fun presetFloorLevel() {
        walkMode = false
        pitchDegrees = 3f
        yawDegrees = 25f
        targetX = homeX; targetY = homeY; targetZ = homeZ
        cameraDistance = homeDistance * 0.85f
    }

    /** Copies the last rendered camera matrices for ray picking. */
    fun copyCameraSnapshot(viewOut: FloatArray, projOut: FloatArray): Boolean {
        synchronized(cameraLock) {
            if (!hasCameraSnapshot) return false
            System.arraycopy(viewSnapshot, 0, viewOut, 0, 16)
            System.arraycopy(projSnapshot, 0, projOut, 0, 16)
            return true
        }
    }

    fun copyCameraPosition(out: FloatArray) {
        synchronized(cameraLock) {
            System.arraycopy(camPosSnapshot, 0, out, 0, 3)
        }
    }

    /** Copies view, projection and eye position from the same frame. */
    fun copyCamera(viewOut: FloatArray, projOut: FloatArray, posOut: FloatArray): Boolean {
        synchronized(cameraLock) {
            if (!hasCameraSnapshot) return false
            System.arraycopy(viewSnapshot, 0, viewOut, 0, 16)
            System.arraycopy(projSnapshot, 0, projOut, 0, 16)
            System.arraycopy(camPosSnapshot, 0, posOut, 0, 3)
            return true
        }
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
        if (enabled) {
            renderStyle = 2
            if (lineIndexBuffer == null) buildWireframeBuffer()
        } else if (renderStyle == 2) {
            renderStyle = 0
        }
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

    @Synchronized
    fun applyRenderStyle(style: Int) {
        renderStyle = style.coerceIn(0, 2)
        wireframeMode = renderStyle == 2
        if (wireframeMode && lineIndexBuffer == null) buildWireframeBuffer()
    }

    /** Restore the framing captured from the model bounds. */
    fun resetView() {
        walkMode = false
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
            out float v_WorldY;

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
                v_WorldY = a_Position.y;
            }
        """.trimIndent()

        val fragmentShaderCode = """
            #version 300 es
            precision highp float;
            in vec3 v_Color;
            in vec3 v_Normal;
            in float v_WorldY;
            uniform float u_Wireframe;
            uniform float u_PointMode;
            uniform float u_ClayMode;
            uniform float u_Cutaway;
            uniform float u_CutY;
            out vec4 fragColor;

            void main() {
                if (u_Cutaway > 0.5 && v_WorldY > u_CutY) discard;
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
                vec3 base = mix(v_Color, vec3(0.74, 0.76, 0.80), u_ClayMode);
                vec3 shaded = base * (0.92 + 0.28 * diff);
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
        clayHandle = GLES30.glGetUniformLocation(programHandle, "u_ClayMode")
        cutawayHandle = GLES30.glGetUniformLocation(programHandle, "u_Cutaway")
        cutYHandle = GLES30.glGetUniformLocation(programHandle, "u_CutY")
        posAttribHandle = GLES30.glGetAttribLocation(programHandle, "a_Position")
        colorAttribHandle = GLES30.glGetAttribLocation(programHandle, "a_Color")
        normalAttribHandle = GLES30.glGetAttribLocation(programHandle, "a_Normal")

        // Textured photo-atlas program (position + UV, unlit baked photo).
        val texVertexShader = """
            #version 300 es
            uniform mat4 u_MVPMatrix;
            in vec3 a_Position;
            in vec2 a_TexCoord;
            out vec2 v_TexCoord;
            out float v_WorldY;
            void main() {
                gl_Position = u_MVPMatrix * vec4(a_Position, 1.0);
                v_TexCoord = a_TexCoord;
                v_WorldY = a_Position.y;
            }
        """.trimIndent()
        val texFragmentShader = """
            #version 300 es
            precision highp float;
            uniform sampler2D u_Texture;
            uniform float u_Cutaway;
            uniform float u_CutY;
            in vec2 v_TexCoord;
            in float v_WorldY;
            out vec4 fragColor;
            void main() {
                if (u_Cutaway > 0.5 && v_WorldY > u_CutY) discard;
                fragColor = texture(u_Texture, v_TexCoord);
            }
        """.trimIndent()
        val tvShader = loadShader(GLES30.GL_VERTEX_SHADER, texVertexShader)
        val tfShader = loadShader(GLES30.GL_FRAGMENT_SHADER, texFragmentShader)
        texProgram = GLES30.glCreateProgram().apply {
            GLES30.glAttachShader(this, tvShader)
            GLES30.glAttachShader(this, tfShader)
            GLES30.glLinkProgram(this)
        }
        val texLinkStatus = IntArray(1)
        GLES30.glGetProgramiv(texProgram, GLES30.GL_LINK_STATUS, texLinkStatus, 0)
        if (texLinkStatus[0] == 0) {
            Log.w(TAG, "Photo atlas shader link failed; using vertex colours")
            GLES30.glDeleteProgram(texProgram)
            texProgram = 0
        } else {
            texMvpHandle = GLES30.glGetUniformLocation(texProgram, "u_MVPMatrix")
            texSamplerHandle = GLES30.glGetUniformLocation(texProgram, "u_Texture")
            texCutawayHandle = GLES30.glGetUniformLocation(texProgram, "u_Cutaway")
            texCutYHandle = GLES30.glGetUniformLocation(texProgram, "u_CutY")
            texPosHandle = GLES30.glGetAttribLocation(texProgram, "a_Position")
            texUvHandle = GLES30.glGetAttribLocation(texProgram, "a_TexCoord")
        }

        // A new EGL context invalidates the old GL texture name.
        glTextureId = 0
        if (atlasBitmap != null) textureDirty = true
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
        val aspectRatio = width.toFloat() / height.coerceAtLeast(1)
        Matrix.perspectiveM(projectionMatrix, 0, 45f, aspectRatio, 0.05f, 200f)
    }

    /** Uploads the atlas bitmap to the GL texture and builds mip maps. */
    private fun ensureGlTexture() {
        if (!textureDirty) return
        val bmp = atlasBitmap ?: run { textureDirty = false; return }
        try {
            if (glTextureId == 0) {
                val ids = IntArray(1)
                GLES30.glGenTextures(1, ids, 0)
                glTextureId = ids[0]
            }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, glTextureId)
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE
            )
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            textureDirty = false
        } catch (t: Throwable) {
            Log.w(TAG, "Photo atlas upload failed; using vertex colours", t)
            textureDirty = false
            textureReady = false
        }
    }

    /** Expands the indexed mesh to texture-coordinate vertices on first use. */
    private fun ensureTexturedGeometry() {
        val mesh = lastMesh ?: return
        val uvs = cornerUvs ?: return
        val tris = mesh.triangleCount
        if (tris <= 0 || indexCount == 0) return
        if (uvs.size < tris * 6) return
        if (texturedSourceMesh === mesh && texturedSourceUvs === uvs && texturedVertexCount > 0) return
        if (tris > 1_500_000) return
        try {
            val corners = tris * 3
            val pos = ByteBuffer.allocateDirect(corners * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val uv = ByteBuffer.allocateDirect(corners * 2 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val p = mesh.positions
            val tri = mesh.triangles
            val vc = mesh.vertexCount
            for (f in 0 until tris) {
                for (k in 0..2) {
                    val vi = tri[f * 3 + k]
                    if (vi !in 0 until vc) {
                        pos.put(0f); pos.put(0f); pos.put(0f)
                    } else {
                        pos.put(p[vi * 3]); pos.put(p[vi * 3 + 1]); pos.put(p[vi * 3 + 2])
                    }
                    uv.put(uvs[f * 6 + k * 2])
                    uv.put(uvs[f * 6 + k * 2 + 1])
                }
            }
            pos.position(0)
            uv.position(0)
            texturedPosBuffer = pos
            texturedUvBuffer = uv
            texturedVertexCount = corners
            texturedSourceMesh = mesh
            texturedSourceUvs = uvs
            textureReady = true
        } catch (_: OutOfMemoryError) {
            texturedPosBuffer = null
            texturedUvBuffer = null
            texturedVertexCount = 0
            textureReady = false
        }
    }

    private fun drawTexturedMesh(mvp: FloatArray) {
        if (texProgram == 0 || glTextureId == 0 || texturedPosBuffer == null || texturedUvBuffer == null) return
        GLES30.glUseProgram(texProgram)
        GLES30.glUniformMatrix4fv(texMvpHandle, 1, false, mvp, 0)
        GLES30.glUniform1f(texCutawayHandle, if (cutawayEnabled) 1f else 0f)
        GLES30.glUniform1f(texCutYHandle, cutawayY)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, glTextureId)
        GLES30.glUniform1i(texSamplerHandle, 0)
        texturedPosBuffer?.let {
            it.position(0)
            GLES30.glEnableVertexAttribArray(texPosHandle)
            GLES30.glVertexAttribPointer(texPosHandle, 3, GLES30.GL_FLOAT, false, 0, it)
        }
        texturedUvBuffer?.let {
            it.position(0)
            GLES30.glEnableVertexAttribArray(texUvHandle)
            GLES30.glVertexAttribPointer(texUvHandle, 2, GLES30.GL_FLOAT, false, 0, it)
        }
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, texturedVertexCount)
        GLES30.glDisableVertexAttribArray(texPosHandle)
        GLES30.glDisableVertexAttribArray(texUvHandle)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClearColor(bgR, bgG, bgB, 1.0f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        val drawCloud = showPointCloud && cloudVertexBuffer != null && cloudPointCount > 0
        val drawMesh = !drawCloud && vertexBuffer != null
        if (!drawCloud && !drawMesh) return

        var camX: Float
        var camY: Float
        var camZ: Float
        if (walkMode) {
            val yawRad = Math.toRadians(walkYawDeg.toDouble()).toFloat()
            val pitchRad = Math.toRadians(walkPitchDeg.toDouble()).toFloat()
            val cp = kotlin.math.cos(pitchRad)
            val fx = kotlin.math.sin(yawRad) * cp
            val fy = kotlin.math.sin(pitchRad)
            val fz = -kotlin.math.cos(yawRad) * cp
            camX = walkX
            camY = walkY
            camZ = walkZ
            Matrix.setLookAtM(
                viewMatrix, 0, camX, camY, camZ,
                camX + fx, camY + fy, camZ + fz, 0f, 1f, 0f
            )
        } else {
            val pitchRad = Math.toRadians(pitchDegrees.toDouble()).toFloat()
            val yawRad = Math.toRadians(yawDegrees.toDouble()).toFloat()
            camX = targetX + cameraDistance * kotlin.math.cos(pitchRad) * kotlin.math.sin(yawRad)
            camY = targetY + cameraDistance * kotlin.math.sin(pitchRad)
            camZ = targetZ + cameraDistance * kotlin.math.cos(pitchRad) * kotlin.math.cos(yawRad)
            Matrix.setLookAtM(viewMatrix, 0, camX, camY, camZ, targetX, targetY, targetZ, 0f, 1f, 0f)
        }
        System.arraycopy(viewMatrix, 0, mvMatrix, 0, 16)
        Matrix.multiplyMM(mvpMatrix, 0, projectionMatrix, 0, viewMatrix, 0)

        synchronized(cameraLock) {
            System.arraycopy(viewMatrix, 0, viewSnapshot, 0, 16)
            System.arraycopy(projectionMatrix, 0, projSnapshot, 0, 16)
            camPosSnapshot[0] = camX; camPosSnapshot[1] = camY; camPosSnapshot[2] = camZ
            hasCameraSnapshot = true
        }

        if (drawMesh) {
            ensureTexturedGeometry()
            ensureGlTexture()
        }
        val drawWire = renderStyle == 2 || wireframeMode
        if (drawMesh && drawWire && indexCount > 0 && lineIndexBuffer == null) buildWireframeBuffer()
        val useTexture = drawMesh && renderStyle == 0 && textureReady &&
            glTextureId != 0 && texProgram != 0 && texturedVertexCount > 0

        GLES30.glUseProgram(programHandle)

        GLES30.glUniformMatrix4fv(mvpMatrixHandle, 1, false, mvpMatrix, 0)
        GLES30.glUniformMatrix4fv(mvMatrixHandle, 1, false, mvMatrix, 0)
        GLES30.glUniform1f(wireframeHandle, 0f)
        GLES30.glUniform1f(pointModeHandle, if (drawCloud) 1f else 0f)
        GLES30.glUniform1f(pointSizeHandle, if (drawCloud) lidarPointSize else 5.0f)
        GLES30.glUniform1f(clayHandle, if (renderStyle == 1) 1f else 0f)
        val cut = drawMesh && cutawayEnabled
        GLES30.glUniform1f(cutawayHandle, if (cut) 1f else 0f)
        GLES30.glUniform1f(cutYHandle, cutawayY)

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
            if (indexCount == 0) {
                // Sparse point cloud (SfM fallback): draw its coloured points.
                GLES30.glDrawArrays(GLES30.GL_POINTS, 0, pointCount)
            } else {
                if (useTexture) {
                    drawTexturedMesh(mvpMatrix)
                } else if (!drawWire) {
                    indexBuffer?.let { idx ->
                        idx.position(0)
                        GLES30.glDrawElements(GLES30.GL_TRIANGLES, indexCount, GLES30.GL_UNSIGNED_INT, idx)
                    }
                }
                // Wireframe: draw mesh edges as cyan lines (no fill underneath,
                // so no z-fighting).
                if (drawWire && lineIndexCount > 0) {
                    GLES30.glUseProgram(programHandle)
                    GLES30.glUniformMatrix4fv(mvpMatrixHandle, 1, false, mvpMatrix, 0)
                    GLES30.glUniformMatrix4fv(mvMatrixHandle, 1, false, mvMatrix, 0)
                    GLES30.glUniform1f(wireframeHandle, 1f)
                    GLES30.glUniform1f(pointModeHandle, 0f)
                    GLES30.glUniform1f(cutawayHandle, if (cut) 1f else 0f)
                    GLES30.glUniform1f(cutYHandle, cutawayY)
                    GLES30.glLineWidth(2f)
                    lineIndexBuffer?.let { idx ->
                        idx.position(0)
                        GLES30.glDrawElements(GLES30.GL_LINES, lineIndexCount, GLES30.GL_UNSIGNED_INT, idx)
                    }
                }
            }
        }

        // Measurement markers and lines (drawn on top of the model).
        if (drawMesh && (measurePointCount > 0 || measureLineCount > 0)) {
            GLES30.glUseProgram(programHandle)
            GLES30.glUniformMatrix4fv(mvpMatrixHandle, 1, false, mvpMatrix, 0)
            GLES30.glUniformMatrix4fv(mvMatrixHandle, 1, false, mvMatrix, 0)
            GLES30.glUniform1f(wireframeHandle, 0f)
            GLES30.glUniform1f(clayHandle, 0f)
            GLES30.glUniform1f(cutawayHandle, 0f)
            GLES30.glUniform1f(cutYHandle, 0f)
            GLES30.glUniform1f(pointModeHandle, 1f)
            GLES30.glUniform1f(pointSizeHandle, 9.0f)
            GLES30.glDisableVertexAttribArray(normalAttribHandle)
            GLES30.glDisableVertexAttribArray(colorAttribHandle)
            GLES30.glVertexAttrib4f(colorAttribHandle, 0.25f, 0.95f, 0.9f, 1f)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDepthMask(false)
            measurePosBuffer?.let {
                it.position(0)
                GLES30.glEnableVertexAttribArray(posAttribHandle)
                GLES30.glVertexAttribPointer(posAttribHandle, 3, GLES30.GL_FLOAT, false, 0, it)
                GLES30.glDrawArrays(GLES30.GL_POINTS, 0, measurePointCount)
            }
            GLES30.glDisableVertexAttribArray(posAttribHandle)
            if (measureLineCount > 0) {
                GLES30.glUniform1f(pointModeHandle, 0f)
                GLES30.glUniform1f(wireframeHandle, 1f)
                GLES30.glLineWidth(4f)
                measureLineBuffer?.let {
                    it.position(0)
                    GLES30.glEnableVertexAttribArray(posAttribHandle)
                    GLES30.glVertexAttribPointer(posAttribHandle, 3, GLES30.GL_FLOAT, false, 0, it)
                    GLES30.glDrawArrays(GLES30.GL_LINES, 0, measureLineCount)
                }
                GLES30.glDisableVertexAttribArray(posAttribHandle)
            }
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
            GLES30.glDepthMask(true)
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
