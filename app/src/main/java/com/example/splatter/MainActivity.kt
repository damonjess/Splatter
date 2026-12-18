package com.example.splatter

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.Image
import android.net.Uri
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.splatter.model.ScanMode
import com.example.splatter.model.ScanQualityState
import com.example.splatter.model.ScanSession
import com.example.splatter.model.SpaceScanType
import com.example.splatter.model.SplatPoint
import com.example.splatter.processor.CameraPose
import com.example.splatter.processor.FrameProcessor
import com.example.splatter.processor.GaussianSplatTrainer
import com.example.splatter.processor.MeshExporter
import com.example.splatter.processor.ModelCleanup
import com.example.splatter.processor.imports.ImportPlanner
import com.example.splatter.processor.panorama.PanoramaCoverage
import com.example.splatter.processor.panorama.PanoramaProcessor
import com.example.splatter.processor.PhotogrammetryProcessor
import com.example.splatter.processor.SfmProcessor
import com.example.splatter.processor.PlyExporter
import com.example.splatter.processor.room.CapturedPlane
import com.example.splatter.processor.room.RoomPlan
import com.example.splatter.processor.room.RoomPlanBuilder
import com.example.splatter.processor.room.RoomPlaneFile
import com.example.splatter.processor.room.RoomSceneMeshBuilder
import com.example.splatter.processor.RoomReconstructionProcessor
import com.example.splatter.processor.mesh.TriangleMesh
import com.example.splatter.processor.space.SpaceCaptureStats
import com.example.splatter.processor.space.SpaceCaptureStatsStore
import com.example.splatter.processor.space.SpaceConfigStore
import com.example.splatter.processor.space.SpaceConfigs
import com.example.splatter.processor.space.SpaceDepthSample
import com.example.splatter.processor.space.SpaceLiveSnapshot
import com.example.splatter.processor.space.SpaceLiveTracker
import com.example.splatter.processor.space.SpaceMetadata
import com.example.splatter.processor.space.SpaceReconstructor
import com.example.splatter.repository.ScanRepository
import com.example.splatter.ui.screens.GalleryScreen
import com.example.splatter.ui.screens.PanoramaScreen
import com.example.splatter.ui.screens.RoomMapScreen
import com.example.splatter.ui.space.SpaceLiveOverlayView
import com.example.splatter.ui.theme.SplatterTheme
import com.example.splatter.ui.screens.ProcessingScreen
import com.example.splatter.ui.screens.ScanScreen
import com.example.splatter.ui.screens.SpaceViewerScreen
import com.example.splatter.ui.screens.ViewerScreen
import com.example.splatter.util.CaptureContext
import com.example.splatter.util.FrameSaver
import com.example.splatter.util.MediaImporter
import com.example.splatter.util.RoomPlaneCapture
import com.example.splatter.util.ScanQualityEvaluator
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.sqrt

enum class AppScreen {
    GALLERY,
    SCAN,
    PROCESSING,
    VIEWER,
    SPACE_VIEWER,
    PANORAMA,
    ROOM_MAP
}

class MainActivity : ComponentActivity() {

    private companion object {
        private const val TAG = "MainActivity"
    }

    private var session: Session? = null
    private var glSurfaceView: GLSurfaceView? = null
    private var arCameraRenderer: ARCameraRenderer? = null
    // The Activity remains resumed during Compose navigation, so the preview
    // needs its own visibility state and cannot rely only on Activity callbacks.
    @Volatile
    private var isARPreviewActive = false
    private var isActivityResumed = false
    private var userRequestedInstall = true

    private lateinit var repository: ScanRepository

    // State indicators
    private val isRecordingState = mutableStateOf(false)
    private val frameCountState = mutableStateOf(0)
    private val trackingStatusText = mutableStateOf("Initializing AR...")
    private val scanQualityState = mutableStateOf(ScanQualityState())
    // 12 yaw columns × 3 pitch bands (up / level / down) = 36 cells.
    private val panoramaCoverageCellsState = mutableStateOf<Set<Int>>(emptySet())
    private val panoramaCurrentCellState = mutableIntStateOf(-1)
    private var panoramaReferenceYawDeg: Float? = null
    private var lastSavedPanoramaDir: FloatArray? = null
    private val pendingManualCapture = AtomicBoolean(false)

    private var currentActiveSession: ScanSession? = null
    private var lastCameraPosition: FloatArray? = null
    private var scanStartedAtMs: Long = 0L

    private var lastSavedTimestampMs = 0L
    private val captureIntervalMs = 100L
    private var lastRoomPlaneSnapshotMs = 0L

    // ---- live Space capture state ----
    private val spaceSnapshotState = mutableStateOf(
        SpaceLiveSnapshot.empty(SpaceConfigs.forType(SpaceScanType.SPACE))
    )
    private val spaceScanTypeState = mutableStateOf(SpaceScanType.SPACE)
    private val spaceDurationState = mutableStateOf(0L)
    @Volatile
    private var activeSpaceType: SpaceScanType = SpaceScanType.SPACE
    private var spaceTracker: SpaceLiveTracker? = null
    private val spaceTrackerBusy = AtomicBoolean(false)
    private val spaceTrackerGeneration = AtomicInteger(0)
    private val spaceTrackerExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var spaceOverlayView: SpaceLiveOverlayView? = null
    @Volatile
    private var lastSpaceTrackMs = 0L
    private var lastSpaceStatsSaveMs = 0L
    @Volatile
    private var lastOverlayCameraMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        repository = ScanRepository(applicationContext)

        setContent {
            SplatterTheme {
            var currentScreen by remember { mutableStateOf(AppScreen.GALLERY) }
            var scanSessions by remember { mutableStateOf<List<ScanSession>>(emptyList()) }
            var activeSession by remember { mutableStateOf<ScanSession?>(null) }
            var activeSplatPoints by remember { mutableStateOf<List<SplatPoint>>(emptyList()) }
            var activeMesh by remember { mutableStateOf<TriangleMesh?>(null) }
            var activeRoomPlan by remember { mutableStateOf<RoomPlan?>(null) }
            var activeRoomPhotoTextured by remember { mutableStateOf(false) }
            var scanPendingName by remember { mutableStateOf<ScanSession?>(null) }
            var selectedScanMode by remember { mutableStateOf(ScanMode.OBJECT) }

            var processingStepText by remember { mutableStateOf("Initializing...") }
            var processingPercent by remember { mutableIntStateOf(0) }
            var processingPointCount by remember { mutableIntStateOf(0) }
            var trainingPhase by remember { mutableStateOf(false) }
            var trainingIteration by remember { mutableIntStateOf(0) }
            var trainingTotalIterations by remember { mutableIntStateOf(0) }
            var trainingLoss by remember { mutableStateOf(0f) }
            var processingIsPhotoMode by remember { mutableStateOf(false) }
            var processingIsPanorama by remember { mutableStateOf(false) }
            var processingIsImport by remember { mutableStateOf(false) }
            var processingImportIsVideo by remember { mutableStateOf(false) }
            var processingIsSpace by remember { mutableStateOf(false) }

            // One-line summary produced by the pipeline that just ran (which
            // pose source it used, why it fell back) — stored with the scan so
            // the gallery and viewer can explain it.
            var processingNote by remember { mutableStateOf<String?>(null) }

            var hasCameraPermission by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED
                )
            }
            var hasLocationPermission by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                        == PackageManager.PERMISSION_GRANTED ||
                        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
                            == PackageManager.PERMISSION_GRANTED
                )
            }

            // Camera is required; location is optional and only used to write GPS
            // tags into a 360° panorama so Google Maps can place it.
            val permissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestMultiplePermissions()
            ) { granted ->
                hasCameraPermission = granted[Manifest.permission.CAMERA]
                    ?: hasCameraPermission
                hasLocationPermission = granted[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                    granted[Manifest.permission.ACCESS_COARSE_LOCATION] == true || hasLocationPermission
            }

            LaunchedEffect(Unit) {
                if (!hasCameraPermission || !hasLocationPermission) {
                    permissionLauncher.launch(buildList {
                        if (!hasCameraPermission) add(Manifest.permission.CAMERA)
                        if (!hasLocationPermission) {
                            add(Manifest.permission.ACCESS_FINE_LOCATION)
                            add(Manifest.permission.ACCESS_COARSE_LOCATION)
                        }
                    }.toTypedArray())
                }
                scanSessions = repository.getScanSessions()
            }

            fun refreshGallery() {
                lifecycleScope.launch {
                    scanSessions = repository.getScanSessions()
                }
            }

            /** Mirrors a pipeline progress update into the UI, remembering any
             *  summary the pipeline attached (e.g. which pose source it used). */
            /** Best-effort: store the pipeline's own summary on the scan. */
            fun persistNote(session: ScanSession, fallbackBody: String) {
                val note = processingNote ?: fallbackBody
                processingNote = null
                lifecycleScope.launch { repository.setProcessingNote(session, note) }
            }

            fun applyProgress(progress: FrameProcessor.ProcessingProgress) {
                progress.note?.let { processingNote = it }
                runOnUiThread {
                    processingStepText = progress.currentStep
                    processingPercent = progress.progressPercent
                    processingPointCount = progress.pointCount
                }
            }

            /**
             * Last-resort reconstruction path. Whatever went wrong upstream,
             * the captured RGB frames and their AR poses are unprojected into
             * a coloured point cloud, so a scan that can't produce a mesh is
             * still viewable instead of dead-ending on an error toast.
             */
            fun fallBackToPointCloud(session: ScanSession, reason: String) {
                lifecycleScope.launch(Dispatchers.Default) {
                    val datasetDir = File(session.datasetDirPath)
                    val points = FrameProcessor.processDataset(
                        datasetDir = datasetDir,
                        scanMode = session.scanMode,
                        onProgress = { progress -> applyProgress(progress) }
                    )

                    if (points.isEmpty()) {
                        runOnUiThread {
                            currentScreen = AppScreen.GALLERY
                            scanPendingName = null
                            processingIsPhotoMode = false
                            trainingPhase = false
                            Toast.makeText(this@MainActivity, reason, Toast.LENGTH_LONG).show()
                            refreshGallery()
                        }
                        return@launch
                    }

                    val cleaned = ModelCleanup.removeOutliers(
                        points,
                        neighbourRadiusMeters = session.scanMode.voxelSizeMeters * 2f
                    )

                    val plyFile = File(session.datasetDirPath, "model.ply")
                    PlyExporter.exportToPly(cleaned, plyFile)
                    val splatFile = File(session.datasetDirPath, "model.splat")
                    PlyExporter.exportToSplat(cleaned, splatFile)

                    makeThumbnail(datasetDir)?.let { thumbFile ->
                        session.thumbnailPath = thumbFile.absolutePath
                    }
                    session.plyFilePath = plyFile.absolutePath
                    session.splatFilePath = splatFile.absolutePath
                    session.pointCount = cleaned.size
                    persistNote(session, reason)

                    runOnUiThread {
                        activeSplatPoints = cleaned
                        activeMesh = null
                        activeSession = session
                        currentScreen = AppScreen.VIEWER
                        scanPendingName = session
                        processingIsPhotoMode = false
                        trainingPhase = false
                        Toast.makeText(this@MainActivity, reason, Toast.LENGTH_LONG).show()
                        refreshGallery()
                    }
                }
            }

            /**
             * Stitches a 360° capture into its equirectangular JPEG and opens it.
             *
             * Shared by the end-of-recording path and by re-processing an older
             * 360 capture from the gallery, so a stored sweep always comes back
             * as a panorama instead of being funnelled into the point-cloud
             * pipeline.
             */
            fun stitchPanorama(session: ScanSession) {
                processingIsPanorama = true
                lifecycleScope.launch(Dispatchers.Default) {
                    val datasetDir = File(session.datasetDirPath)
                    val heading = CaptureContext.readHeading(datasetDir)
                    val panorama = PanoramaProcessor.process(
                        datasetDir = datasetDir,
                        headingDegrees = heading,
                        onProgress = { progress -> applyProgress(progress) }
                    )

                    if (panorama == null) {
                        runOnUiThread {
                            currentScreen = AppScreen.GALLERY
                            scanPendingName = null
                            processingIsPhotoMode = false
                            processingIsPanorama = false
                            Toast.makeText(
                                this@MainActivity,
                                "Not enough of the 360° covered — stand in one spot and sweep all the way around",
                                Toast.LENGTH_LONG
                            ).show()
                            refreshGallery()
                        }
                        return@launch
                    }

                    makeThumbnail(datasetDir)?.let { thumbFile ->
                        session.thumbnailPath = thumbFile.absolutePath
                    }
                    session.panoramaFilePath = panorama.absolutePath
                    // A panorama only stitches cleanly from one spot: report how
                    // far the camera actually travelled, so a walking capture
                    // explains its own smearing instead of looking like a bug.
                    val drift = PanoramaProcessor.captureFootprint(datasetDir)
                    val footprint = if (drift > 1.5f) " — camera moved %.1f m".format(drift) else ""
                    persistNote(
                        session,
                        "Stitched the capture into a 360° panorama (%.1f MB, %s)%s".format(
                            panorama.length() / (1024f * 1024f),
                            if (heading != null) "oriented" else "no compass reading",
                            footprint
                        )
                    )

                    runOnUiThread {
                        activeSession = session
                        activeMesh = null
                        activeSplatPoints = emptyList()
                        currentScreen = AppScreen.PANORAMA
                        scanPendingName = session
                        processingIsPhotoMode = false
                        processingIsPanorama = false
                        refreshGallery()
                    }
                }
            }

            /**
             * Room Map pipeline: depth cloud -> splats + ARCore plane snapshot ->
             * measured 2D floor plan + 3D room shell. Falls back to the splat
             * viewer when no usable floor outline could be measured.
             */
            fun processRoomSession(target: ScanSession) {
                val datasetDir = File(target.datasetDirPath)
                processingIsPanorama = false
                processingIsImport = false
                processingIsPhotoMode = false
                processingIsSpace = false
                processingNote = null
                lifecycleScope.launch(Dispatchers.Default) {
                    val points = FrameProcessor.processDataset(
                        datasetDir = datasetDir,
                        scanMode = target.scanMode,
                        onProgress = { progress -> applyProgress(progress) }
                    )
                    runOnUiThread { trainingPhase = true }
                    val trainedPoints = try {
                        GaussianSplatTrainer.trainOnDevice(
                            initialPoints = points,
                            datasetDir = datasetDir,
                            scanMode = target.scanMode,
                            onProgress = { progress ->
                                runOnUiThread {
                                    processingStepText = progress.currentStep
                                    processingPercent = progress.progressPercent
                                    processingPointCount = progress.pointCount
                                    trainingIteration = progress.iteration
                                    trainingTotalIterations = progress.totalIterations
                                    trainingLoss = progress.loss
                                }
                            }
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "Room training failed, using untrained points", e)
                        points.toList()
                    } finally {
                        runOnUiThread { trainingPhase = false }
                    }

                    val cleaned = ModelCleanup.removeOutliers(
                        trainedPoints,
                        neighbourRadiusMeters = target.scanMode.voxelSizeMeters * 2f
                    )
                    val plyFile = File(datasetDir, "model.ply")
                    PlyExporter.exportToPly(cleaned, plyFile)
                    val splatFile = File(datasetDir, "model.splat")
                    PlyExporter.exportToSplat(cleaned, splatFile)

                    val planes = RoomPlaneFile.load(File(datasetDir, RoomPlaneFile.FILENAME))

                    // Build the photo-coloured room contents (furniture, floor
                    // and walls) from the captured RGB-D frames first: the
                    // fused mesh is also the cleanest 3D capture to measure the
                    // floor plan from.
                    applyProgress(FrameProcessor.ProcessingProgress("Building photo-textured 3D room...", 91, cleaned.size))
                    val scanMesh = try {
                        PhotogrammetryProcessor.process(
                            datasetDir = datasetDir,
                            scanMode = target.scanMode,
                            maxGeometryFrames = 600,
                            maxColorViews = 320,
                            maxTriangles = 2_000_000,
                            voxelSizeMeters = 0.015f,
                            confidenceThreshold = 20,
                            depthToleranceFactor = 0.10f,
                            smoothingIterations = 1,
                            smoothingAlpha = 0.4f,
                            sharpColors = true,
                            onProgress = { progress ->
                                val mapped = 91 + (progress.progressPercent * 5 / 100)
                                applyProgress(
                                    FrameProcessor.ProcessingProgress(
                                        progress.currentStep,
                                        mapped,
                                        progress.pointCount
                                    )
                                )
                            }
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "Room photo mesh failed; using the measured shell", e)
                        null
                    }

                    applyProgress(FrameProcessor.ProcessingProgress("Measuring room floor plan...", 96, cleaned.size))
                    val planPoints: List<SplatPoint> = if (scanMesh != null && scanMesh.vertexCount > 0) {
                        val pos = scanMesh.positions
                        val col = scanMesh.colors
                        val hasColor = col.size >= scanMesh.vertexCount * 3
                        // A few hundred thousand vertices are plenty for the
                        // footprint; avoid allocating a SplatPoint per vertex.
                        val step = maxOf(1, scanMesh.vertexCount / 250_000)
                        val sampled = ArrayList<SplatPoint>(scanMesh.vertexCount / step + 1)
                        var i = 0
                        while (i < scanMesh.vertexCount) {
                            val p = i * 3
                            sampled.add(
                                SplatPoint(
                                    x = pos[p], y = pos[p + 1], z = pos[p + 2],
                                    r = if (hasColor) col[p] else 0.7f,
                                    g = if (hasColor) col[p + 1] else 0.7f,
                                    b = if (hasColor) col[p + 2] else 0.7f
                                )
                            )
                            i += step
                        }
                        sampled
                    } else cleaned
                    val plan = RoomPlanBuilder.build(planes, planPoints)

                    if (plan.isUsable) {
                        val planFile = File(datasetDir, RoomPlan.PLAN_FILENAME)
                        planFile.writeText(plan.toText())
                        val svgFile = File(datasetDir, RoomPlan.SVG_FILENAME)
                        svgFile.writeText(plan.toSvg(target.title))

                        applyProgress(
                            FrameProcessor.ProcessingProgress(
                                "Building 3D room model...",
                                97,
                                scanMesh?.vertexCount ?: cleaned.size
                            )
                        )
                        val scene = RoomSceneMeshBuilder.buildScene(plan, scanMesh)
                        val roomMesh = scene?.mesh
                        val meshPlyFile = if (roomMesh != null) {
                            MeshExporter.exportMeshFiles(roomMesh, datasetDir)
                        } else null
                        val hasRoomMesh = roomMesh != null && meshPlyFile != null
                        val photoRoom = hasRoomMesh && (scene?.photoTriangles ?: 0) > 0
                        try {
                            val status = if (photoRoom) {
                                RoomSceneMeshBuilder.MARKER_PHOTO
                            } else {
                                RoomSceneMeshBuilder.MARKER_SHELL
                            }
                            File(datasetDir, RoomSceneMeshBuilder.SCENE_MARKER).writeText(status)
                        } catch (_: Exception) { }
                        makeThumbnail(datasetDir)?.let { target.thumbnailPath = it.absolutePath }

                        target.plyFilePath = plyFile.absolutePath
                        target.splatFilePath = splatFile.absolutePath
                        target.roomPlanFilePath = planFile.absolutePath
                        target.meshFilePath = meshPlyFile?.absolutePath
                        target.pointCount = cleaned.size
                        val source = when {
                            photoRoom && plan.usedPointFallback -> "floor from depth + photo room"
                            photoRoom -> "ARCore planes + photo room"
                            plan.usedPointFallback -> "floor from depth, shell only"
                            else -> "ARCore planes, shell only"
                        }
                        val note = "Room map: %.2f × %.2f m · %.1f m² · %.2f m ceiling · %d walls (%s)".format(
                            Locale.US, plan.widthM, plan.depthM, plan.floorAreaM2,
                            plan.heightM, plan.walls.size, source
                        )
                        persistNote(target, note)

                        runOnUiThread {
                            activeSession = target
                            activeRoomPlan = plan
                            activeRoomPhotoTextured = photoRoom
                            activeMesh = roomMesh
                            activeSplatPoints = cleaned
                            currentScreen = AppScreen.ROOM_MAP
                            scanPendingName = target
                            refreshGallery()
                        }
                    } else {
                        // Remove any old room outputs so this scan cannot reopen
                        // as a stale Room Map after a failed rebuild.
                        for (name in listOf(
                            RoomPlan.PLAN_FILENAME,
                            RoomPlan.SVG_FILENAME,
                            MeshExporter.MESH_PLY_FILENAME,
                            MeshExporter.MESH_OBJ_FILENAME,
                            MeshExporter.MESH_GLB_FILENAME,
                            RoomSceneMeshBuilder.SCENE_MARKER
                        )) {
                            try {
                                File(datasetDir, name).delete()
                            } catch (_: Exception) { }
                        }
                        makeThumbnail(datasetDir)?.let { target.thumbnailPath = it.absolutePath }
                        target.plyFilePath = plyFile.absolutePath
                        target.splatFilePath = splatFile.absolutePath
                        target.meshFilePath = null
                        target.roomPlanFilePath = null
                        target.pointCount = cleaned.size
                        val note = "Room map couldn't find enough floor — showing the 3D point cloud instead. " +
                            "Walk slowly around the room with the floor in view."
                        persistNote(target, note)
                        runOnUiThread {
                            activeSession = target
                            activeRoomPlan = null
                            activeRoomPhotoTextured = false
                            activeMesh = null
                            activeSplatPoints = cleaned
                            currentScreen = AppScreen.VIEWER
                            scanPendingName = target
                            Toast.makeText(this@MainActivity, note, Toast.LENGTH_LONG).show()
                            refreshGallery()
                        }
                    }
                }
            }

            /**
             * Dedicated Space pipeline: fused ARCore depth mesh from all
             * keyframes, multi-view photo texture atlas, measured rooms and
             * doorways, textured GLB/OBJ/MTL and saved metadata. Falls back to
             * the raw point cloud if geometry cannot be fused at all.
             */
            fun processSpaceSession(target: ScanSession) {
                val datasetDir = File(target.datasetDirPath)
                processingIsPanorama = false
                processingIsPhotoMode = false
                processingIsImport = false
                processingIsSpace = true
                processingNote = null
                lifecycleScope.launch(Dispatchers.Default) {
                    val scanType = SpaceConfigStore.load(datasetDir)
                    val stats = SpaceCaptureStatsStore.load(datasetDir)
                    val result = try {
                        SpaceReconstructor.process(
                            datasetDir = datasetDir,
                            scanType = scanType,
                            durationMs = stats?.durationMs ?: 0L,
                            onProgress = { progress -> applyProgress(progress) }
                        )
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Space reconstruction failed", e)
                        null
                    }
                    if (result == null) {
                        runOnUiThread { processingIsSpace = false }
                        fallBackToPointCloud(
                            target,
                            "Space reconstruction failed — showing the raw point cloud instead"
                        )
                        return@launch
                    }
                    val metadata = result.metadata
                    val meshPly = File(datasetDir, SpaceReconstructor.PLY_FILENAME)
                    makeThumbnail(datasetDir)?.let { thumb -> target.thumbnailPath = thumb.absolutePath }
                    target.meshFilePath = meshPly.absolutePath
                    target.pointCount = result.mesh.vertexCount
                    target.spaceMetaFilePath = File(datasetDir, SpaceMetadata.FILENAME).absolutePath
                    val summary = buildString {
                        append("Space: ")
                        if (metadata.roomCount > 0) {
                            append("${metadata.roomCount} ${if (metadata.roomCount == 1) "room" else "rooms"} · ")
                        }
                        if (metadata.totalAreaM2 > 0f) {
                            append("%.1f m² · ".format(Locale.US, metadata.totalAreaM2))
                        }
                        append("%,d triangles · ".format(Locale.US, metadata.triangleCount))
                        append(
                            if (metadata.hasTextureAtlas) "photo texture atlas"
                            else "vertex colours only"
                        )
                    }
                    persistNote(target, summary)
                    runOnUiThread {
                        activeSession = target
                        activeMesh = result.mesh
                        activeSplatPoints = emptyList()
                        activeRoomPlan = null
                        activeRoomPhotoTextured = false
                        processingIsSpace = false
                        scanPendingName = target
                        currentScreen = AppScreen.SPACE_VIEWER
                        refreshGallery()
                    }
                }
            }

            /**
             * Shared SfM path for AR-captured Photo SfM, Space photo imports
             * and imported video. Imported datasets have no AR poses, so SfM
             * must solve the camera path itself (or fail with a useful note).
             */
            fun processSfmSession(target: ScanSession, imported: Boolean, isVideo: Boolean = false) {
                val datasetDir = File(target.datasetDirPath)
                processingIsPanorama = false
                processingIsPhotoMode = true
                processingIsImport = imported
                processingImportIsVideo = isVideo
                processingIsSpace = false
                processingNote = null
                lifecycleScope.launch(Dispatchers.Default) {
                    val mesh = SfmProcessor.process(
                        datasetDir = datasetDir,
                        scanMode = target.scanMode,
                        onProgress = { progress -> applyProgress(progress) }
                    )
                    if (mesh == null) {
                        val reason = if (imported) {
                            if (target.scanMode == ScanMode.PHOTOS) {
                                "Could not build this model — pick ${ImportPlanner.SPACE_MIN_PHOTOS}+ sharp photos of one room with about 70% overlap."
                            } else {
                                "Could not solve these frames — use 8+ sharp, overlapping photos taken from different angles."
                            }
                        } else {
                            "Photo geometry couldn't be solved — showing the raw point cloud instead"
                        }
                        if (!imported) {
                            fallBackToPointCloud(target, reason)
                            return@launch
                        }
                        repository.setProcessingNote(target, reason)
                        runOnUiThread {
                            processingIsPhotoMode = false
                            processingIsImport = false
                            trainingPhase = false
                            currentScreen = AppScreen.GALLERY
                            scanPendingName = null
                            Toast.makeText(this@MainActivity, reason, Toast.LENGTH_LONG).show()
                            refreshGallery()
                        }
                        return@launch
                    }

                    val meshPlyFile = MeshExporter.exportMeshFiles(mesh, datasetDir)
                    makeThumbnail(datasetDir, rotateLandscape = !imported)?.let { thumbFile ->
                        target.thumbnailPath = thumbFile.absolutePath
                    }
                    target.meshFilePath = meshPlyFile?.absolutePath
                    target.pointCount = mesh.vertexCount
                    val fallbackNote = when {
                        mesh.triangleCount == 0 && target.scanMode == ScanMode.PHOTOS ->
                            "Space built ${mesh.vertexCount} sparse 3D points from ${target.frameCount} photos"
                        mesh.triangleCount == 0 ->
                            "Photo SfM built ${mesh.vertexCount} sparse 3D points from ${target.frameCount} frames"
                        target.scanMode == ScanMode.PHOTOS ->
                            "3D space built from ${target.frameCount} photos"
                        else -> "Mesh built from ${target.frameCount} captured frames"
                    }
                    persistNote(target, fallbackNote)

                    runOnUiThread {
                        activeMesh = mesh
                        activeSplatPoints = emptyList()
                        activeRoomPlan = null
                        activeSession = target
                        currentScreen = AppScreen.VIEWER
                        scanPendingName = target
                        processingIsPhotoMode = false
                        processingIsImport = false
                        trainingPhase = false
                        refreshGallery()
                    }
                }
            }

            /** Polycam Space-style import: room photos -> SfM -> photo-textured 3D space. */
            fun startPhotoImport(uris: List<Uri>) {
                if (uris.size < ImportPlanner.SPACE_MIN_PHOTOS) {
                    Toast.makeText(
                        this@MainActivity,
                        "Photos → 3D needs at least ${ImportPlanner.SPACE_MIN_PHOTOS} photos of one room — pick 20–60 sharp photos with about 70% overlap",
                        Toast.LENGTH_LONG
                    ).show()
                    return
                }
                deactivateARPreview()
                isRecordingState.value = false
                currentActiveSession = null
                activeRoomPlan = null
                currentScreen = AppScreen.PROCESSING
                processingIsPhotoMode = true
                processingIsPanorama = false
                processingIsImport = true
                processingImportIsVideo = false
                processingNote = null
                trainingPhase = false
                processingStepText = "Preparing photos..."
                processingPercent = 2
                processingPointCount = 0

                lifecycleScope.launch {
                    val session = repository.createNewScanSession(ScanMode.PHOTOS, "Photos → 3D ·")
                    activeSession = session
                    val summary = MediaImporter.importPhotos(
                        context = applicationContext,
                        uris = uris,
                        datasetDir = File(session.datasetDirPath),
                        onProgress = { done, total ->
                            runOnUiThread {
                                processingStepText = "Importing photos $done/$total..."
                                processingPercent = 3 + (done * 14 / total.coerceAtLeast(1))
                            }
                        }
                    )
                    if (summary.frameCount < ImportPlanner.SPACE_MIN_PHOTOS) {
                        val reason = "Only ${summary.frameCount} usable photos were found — Photos → 3D needs at least ${ImportPlanner.SPACE_MIN_PHOTOS} sharp photos of one room"
                        repository.setProcessingNote(session, reason)
                        if (summary.frameCount == 0) repository.deleteScanSession(session)
                        currentScreen = AppScreen.GALLERY
                        processingIsPhotoMode = false
                        processingIsImport = false
                        trainingPhase = false
                        Toast.makeText(this@MainActivity, reason, Toast.LENGTH_LONG).show()
                        refreshGallery()
                        return@launch
                    }
                    session.frameCount = summary.frameCount
                    processSfmSession(session, imported = true, isVideo = false)
                }
            }

            /** Polycam-style import: gallery video -> sharp frames -> SfM -> 3D model. */
            fun startVideoImport(uri: Uri) {
                deactivateARPreview()
                isRecordingState.value = false
                currentActiveSession = null
                activeRoomPlan = null
                currentScreen = AppScreen.PROCESSING
                processingIsPhotoMode = true
                processingIsPanorama = false
                processingIsImport = true
                processingImportIsVideo = true
                processingNote = null
                trainingPhase = false
                processingStepText = "Reading video..."
                processingPercent = 2
                processingPointCount = 0

                lifecycleScope.launch {
                    val session = repository.createNewScanSession(ScanMode.VIDEO, "Video ·")
                    activeSession = session
                    val summary = MediaImporter.importVideo(
                        context = applicationContext,
                        uri = uri,
                        datasetDir = File(session.datasetDirPath),
                        onProgress = { done, total ->
                            runOnUiThread {
                                processingStepText = "Extracting video frames $done/$total..."
                                processingPercent = 3 + (done * 18 / total.coerceAtLeast(1))
                            }
                        }
                    )
                    if (summary.frameCount < ImportPlanner.MIN_FRAMES_FOR_SFM) {
                        val reason = "This clip gave only ${summary.frameCount} usable frames — use a steady 5–20 second orbit video"
                        repository.setProcessingNote(session, reason)
                        if (summary.frameCount == 0) repository.deleteScanSession(session)
                        currentScreen = AppScreen.GALLERY
                        processingIsPhotoMode = false
                        processingIsImport = false
                        trainingPhase = false
                        Toast.makeText(this@MainActivity, reason, Toast.LENGTH_LONG).show()
                        refreshGallery()
                        return@launch
                    }
                    session.frameCount = summary.frameCount
                    processSfmSession(session, imported = true, isVideo = true)
                }
            }

            fun finishAndProcessScan() {
                isRecordingState.value = false
                val recordingSession = currentActiveSession ?: return
                val capturedCount = frameCountState.value
                recordingSession.frameCount = capturedCount

                if (capturedCount == 0) {
                    Toast.makeText(this@MainActivity, "No photos captured yet!", Toast.LENGTH_SHORT).show()
                    return
                }

                if (recordingSession.scanMode == ScanMode.SPACE) {
                    // Persist live coverage / depth confidence / floor-ceiling
                    // hints + scan type so processing and the viewer can use
                    // them without the tracker still running.
                    val datasetDir = File(recordingSession.datasetDirPath)
                    val duration = if (scanStartedAtMs > 0L) {
                        (System.currentTimeMillis() - scanStartedAtMs).coerceAtLeast(0L)
                    } else spaceDurationState.value
                    spaceDurationState.value = duration
                    try {
                        SpaceCaptureStatsStore.save(
                            datasetDir,
                            buildSpaceCaptureStats(spaceSnapshotState.value, duration)
                        )
                        SpaceConfigStore.save(datasetDir, activeSpaceType)
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not save Space capture stats: ${e.message}")
                    }
                }

                if (recordingSession.scanMode == ScanMode.PHOTO_SFM && capturedCount < 6) {
                    Toast.makeText(
                        this@MainActivity,
                        "Photo SfM requires at least 6 photos (captured $capturedCount). Snap a few more with 60%+ overlap!",
                        Toast.LENGTH_LONG
                    ).show()
                    return
                }

                deactivateARPreview()
                currentScreen = AppScreen.PROCESSING
                val photoMode = recordingSession.scanMode == ScanMode.PHOTO
                val photoSfmMode = recordingSession.scanMode == ScanMode.PHOTO_SFM
                val panoramaMode = recordingSession.scanMode == ScanMode.PANORAMA
                processingIsPhotoMode = photoMode || photoSfmMode
                processingIsImport = false
                processingIsSpace = false
                processingNote = null

                if (recordingSession.scanMode == ScanMode.SPACE) {
                    processSpaceSession(recordingSession)
                    return
                }

                if (recordingSession.scanMode == ScanMode.ROOM) {
                    processRoomSession(recordingSession)
                    return
                }

                if (panoramaMode) {
                    stitchPanorama(recordingSession)
                } else if (photoSfmMode) {
                    lifecycleScope.launch(Dispatchers.Default) {
                        val datasetDir = File(recordingSession.datasetDirPath)
                        val mesh = SfmProcessor.process(
                            datasetDir = datasetDir,
                            scanMode = recordingSession.scanMode,
                            onProgress = { progress -> applyProgress(progress) }
                        )

                        if (mesh == null) {
                            fallBackToPointCloud(
                                recordingSession,
                                "Photo geometry couldn't be solved — showing the raw point cloud instead"
                            )
                            return@launch
                        }

                        val meshPlyFile = MeshExporter.exportMeshFiles(mesh, datasetDir)
                        makeThumbnail(datasetDir)?.let { thumbFile ->
                            recordingSession.thumbnailPath = thumbFile.absolutePath
                        }

                        recordingSession.meshFilePath = meshPlyFile?.absolutePath
                        recordingSession.pointCount = mesh.vertexCount
                        persistNote(
                            recordingSession,
                            "Mesh built from ${recordingSession.frameCount} captured frames"
                        )

                        runOnUiThread {
                            activeMesh = mesh
                            activeSplatPoints = emptyList()
                            activeSession = recordingSession
                            currentScreen = AppScreen.VIEWER
                            scanPendingName = recordingSession
                            processingIsPhotoMode = false
                        }
                    }
                } else if (photoMode) {
                    lifecycleScope.launch(Dispatchers.Default) {
                        val datasetDir = File(recordingSession.datasetDirPath)
                        val mesh = PhotogrammetryProcessor.process(
                            datasetDir = datasetDir,
                            scanMode = recordingSession.scanMode,
                            onProgress = { progress -> applyProgress(progress) }
                        )

                        if (mesh == null) {
                            fallBackToPointCloud(
                                recordingSession,
                                "Not enough usable depth — showing the raw point cloud instead"
                            )
                            return@launch
                        }

                        val meshPlyFile = MeshExporter.exportMeshFiles(mesh, datasetDir)
                        makeThumbnail(datasetDir)?.let { thumbFile ->
                            recordingSession.thumbnailPath = thumbFile.absolutePath
                        }

                        recordingSession.meshFilePath = meshPlyFile?.absolutePath
                        recordingSession.pointCount = mesh.vertexCount
                        persistNote(
                            recordingSession,
                            "Mesh built from ${recordingSession.frameCount} captured frames"
                        )

                        runOnUiThread {
                            activeMesh = mesh
                            activeSplatPoints = emptyList()
                            activeSession = recordingSession
                            currentScreen = AppScreen.VIEWER
                            scanPendingName = recordingSession
                            processingIsPhotoMode = false
                        }
                    }
                } else {
                    lifecycleScope.launch(Dispatchers.Default) {
                        val points = FrameProcessor.processDataset(
                            datasetDir = File(recordingSession.datasetDirPath),
                            scanMode = recordingSession.scanMode,
                            onProgress = { progress -> applyProgress(progress) }
                        )

                        runOnUiThread { trainingPhase = true }
                        val trainedPoints = try {
                            GaussianSplatTrainer.trainOnDevice(
                                initialPoints = points,
                                datasetDir = File(recordingSession.datasetDirPath),
                                scanMode = recordingSession.scanMode,
                                onProgress = { progress ->
                                    runOnUiThread {
                                        processingStepText = progress.currentStep
                                        processingPercent = progress.progressPercent
                                        processingPointCount = progress.pointCount
                                        trainingIteration = progress.iteration
                                        trainingTotalIterations = progress.totalIterations
                                        trainingLoss = progress.loss
                                    }
                                }
                            )
                        } catch (e: Exception) {
                            Log.e("MainActivity", "Training failed, using untrained points", e)
                            points.toList()
                        } finally {
                            runOnUiThread { trainingPhase = false }
                        }

                        // Kill floating speckle (depth noise, specular highlights)
                        // before export so the model reads as one clean object.
                        val cleanedPoints = ModelCleanup.removeOutliers(
                            trainedPoints,
                            neighbourRadiusMeters = recordingSession.scanMode.voxelSizeMeters * 2f
                        )

                        val plyFile = File(recordingSession.datasetDirPath, "model.ply")
                        PlyExporter.exportToPly(cleanedPoints, plyFile)

                        val splatFile = File(recordingSession.datasetDirPath, "model.splat")
                        PlyExporter.exportToSplat(cleanedPoints, splatFile)

                        val reconstructedPlanes = RoomReconstructionProcessor.extractPlanes(cleanedPoints)
                        val planeObj = File(recordingSession.datasetDirPath, "room_planes.obj")
                        planeObj.writeText(RoomReconstructionProcessor.exportPlanesAsObj(reconstructedPlanes))

                        val datasetDir = File(recordingSession.datasetDirPath)
                        makeThumbnail(datasetDir)?.let { thumbFile ->
                            recordingSession.thumbnailPath = thumbFile.absolutePath
                        }

                        recordingSession.plyFilePath = plyFile.absolutePath
                        recordingSession.splatFilePath = splatFile.absolutePath
                        recordingSession.pointCount = cleanedPoints.size
                        persistNote(
                            recordingSession,
                            "Splat scene built from ${recordingSession.frameCount} frames into ${cleanedPoints.size} points"
                        )

                        runOnUiThread {
                            activeSplatPoints = cleanedPoints
                            activeMesh = null
                            activeSession = recordingSession
                            currentScreen = AppScreen.VIEWER
                            scanPendingName = recordingSession
                        }
                    }
                }
            }

            fun processExistingSession(session: ScanSession) {
                val datasetDir = File(session.datasetDirPath)
                val rgbCount = datasetDir.listFiles { _, name -> name.startsWith("rgb_") && name.endsWith(".jpg") }?.size ?: 0
                if (rgbCount == 0) {
                    Toast.makeText(this@MainActivity, "No captured frame data found for this scan", Toast.LENGTH_SHORT).show()
                    return
                }
                if (session.scanMode == ScanMode.PHOTOS && rgbCount < ImportPlanner.SPACE_MIN_PHOTOS) {
                    Toast.makeText(
                        this@MainActivity,
                        "Photos → 3D needs at least ${ImportPlanner.SPACE_MIN_PHOTOS} overlapping photos — this scan has $rgbCount",
                        Toast.LENGTH_LONG
                    ).show()
                    return
                }

                activeSession = session
                currentScreen = AppScreen.PROCESSING
                val photoMode = session.scanMode == ScanMode.PHOTO
                val photoSfmMode = session.scanMode == ScanMode.PHOTO_SFM
                processingIsPhotoMode = photoMode || photoSfmMode || session.scanMode == ScanMode.PHOTOS || session.scanMode == ScanMode.VIDEO
                processingIsImport = session.scanMode == ScanMode.PHOTOS || session.scanMode == ScanMode.VIDEO
                processingIsSpace = false
                processingNote = null

                // Route each stored mode to its own pipeline before the legacy
                // point-cloud branch below.
                if (session.scanMode == ScanMode.SPACE) {
                    processSpaceSession(session)
                    return
                }
                if (session.scanMode == ScanMode.ROOM) {
                    processRoomSession(session)
                    return
                }
                if (session.scanMode == ScanMode.PHOTOS || session.scanMode == ScanMode.VIDEO) {
                    processSfmSession(
                        session,
                        imported = true,
                        isVideo = session.scanMode == ScanMode.VIDEO
                    )
                    return
                }

                // A stored 360 sweep re-stitches into a panorama; it has no
                // geometry to reconstruct, so it must not reach the point-cloud
                // path below.
                if (session.scanMode == ScanMode.PANORAMA) {
                    stitchPanorama(session)
                } else if (photoSfmMode) {
                    lifecycleScope.launch(Dispatchers.Default) {
                        val mesh = SfmProcessor.process(
                            datasetDir = datasetDir,
                            scanMode = session.scanMode,
                            onProgress = { progress -> applyProgress(progress) }
                        )

                        if (mesh == null) {
                            fallBackToPointCloud(
                                session,
                                "Photo geometry couldn't be solved — showing the raw point cloud instead"
                            )
                            return@launch
                        }

                        val meshPlyFile = MeshExporter.exportMeshFiles(mesh, datasetDir)
                        makeThumbnail(datasetDir)?.let { thumbFile ->
                            session.thumbnailPath = thumbFile.absolutePath
                        }
                        session.meshFilePath = meshPlyFile?.absolutePath
                        session.pointCount = mesh.vertexCount
                        persistNote(session, "Mesh built from ${session.frameCount} captured frames")

                        runOnUiThread {
                            activeMesh = mesh
                            activeSplatPoints = emptyList()
                            activeSession = session
                            currentScreen = AppScreen.VIEWER
                            processingIsPhotoMode = false
                            refreshGallery()
                        }
                    }
                } else if (photoMode) {
                    lifecycleScope.launch(Dispatchers.Default) {
                        val mesh = PhotogrammetryProcessor.process(
                            datasetDir = datasetDir,
                            scanMode = session.scanMode,
                            onProgress = { progress -> applyProgress(progress) }
                        )

                        if (mesh == null) {
                            fallBackToPointCloud(
                                session,
                                "Not enough usable depth — showing the raw point cloud instead"
                            )
                            return@launch
                        }

                        val meshPlyFile = MeshExporter.exportMeshFiles(mesh, datasetDir)
                        makeThumbnail(datasetDir)?.let { thumbFile ->
                            session.thumbnailPath = thumbFile.absolutePath
                        }
                        session.meshFilePath = meshPlyFile?.absolutePath
                        session.pointCount = mesh.vertexCount
                        persistNote(session, "Mesh built from ${session.frameCount} captured frames")

                        runOnUiThread {
                            activeMesh = mesh
                            activeSplatPoints = emptyList()
                            activeSession = session
                            currentScreen = AppScreen.VIEWER
                            processingIsPhotoMode = false
                            refreshGallery()
                        }
                    }
                } else {
                    lifecycleScope.launch(Dispatchers.Default) {
                        val points = FrameProcessor.processDataset(
                            datasetDir = datasetDir,
                            scanMode = session.scanMode,
                            onProgress = { progress -> applyProgress(progress) }
                        )

                        runOnUiThread { trainingPhase = true }
                        val trainedPoints = try {
                            GaussianSplatTrainer.trainOnDevice(
                                initialPoints = points,
                                datasetDir = datasetDir,
                                scanMode = session.scanMode,
                                onProgress = { progress ->
                                    runOnUiThread {
                                        processingStepText = progress.currentStep
                                        processingPercent = progress.progressPercent
                                        processingPointCount = progress.pointCount
                                        trainingIteration = progress.iteration
                                        trainingTotalIterations = progress.totalIterations
                                        trainingLoss = progress.loss
                                    }
                                }
                            )
                        } catch (e: Exception) {
                            Log.e("MainActivity", "Training failed, using untrained points", e)
                            points.toList()
                        } finally {
                            runOnUiThread { trainingPhase = false }
                        }

                        val cleanedPoints = ModelCleanup.removeOutliers(
                            trainedPoints,
                            neighbourRadiusMeters = session.scanMode.voxelSizeMeters * 2f
                        )

                        val plyFile = File(session.datasetDirPath, "model.ply")
                        PlyExporter.exportToPly(cleanedPoints, plyFile)

                        val splatFile = File(session.datasetDirPath, "model.splat")
                        PlyExporter.exportToSplat(cleanedPoints, splatFile)

                        makeThumbnail(datasetDir)?.let { thumbFile ->
                            session.thumbnailPath = thumbFile.absolutePath
                        }
                        session.plyFilePath = plyFile.absolutePath
                        session.splatFilePath = splatFile.absolutePath
                        session.pointCount = cleanedPoints.size
                        persistNote(
                            session,
                            "Splat scene built from ${session.frameCount} frames into ${cleanedPoints.size} points"
                        )

                        runOnUiThread {
                            activeSplatPoints = cleanedPoints
                            activeMesh = null
                            activeSession = session
                            currentScreen = AppScreen.VIEWER
                            refreshGallery()
                        }
                    }
                }
            }

            val photoImportLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.PickMultipleVisualMedia(ImportPlanner.MAX_PHOTOS)
            ) { uris ->
                if (uris.isNotEmpty()) startPhotoImport(uris)
            }
            val videoImportLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.PickVisualMedia()
            ) { uri ->
                if (uri != null) startVideoImport(uri)
            }

            when (currentScreen) {
                AppScreen.GALLERY -> {
                    GalleryScreen(
                        sessions = scanSessions,
                        onStartMode = { mode ->
                            selectedScanMode = mode
                            if (mode == ScanMode.SPACE) {
                                prepareSpaceTracker(spaceScanTypeState.value)
                            } else {
                                clearSpaceOverlay()
                            }
                            lifecycleScope.launch {
                                val newSession = repository.createNewScanSession(
                                    scanMode = mode,
                                    titlePrefix = if (mode == ScanMode.SPACE) "Space" else null
                                )
                                if (mode == ScanMode.SPACE) {
                                    SpaceConfigStore.save(File(newSession.datasetDirPath), spaceScanTypeState.value)
                                }
                                currentActiveSession = newSession
                                activeSession = newSession
                                activeRoomPlan = null
                                frameCountState.value = 0
                                isRecordingState.value = false
                                panoramaCoverageCellsState.value = emptySet()
                                panoramaCurrentCellState.intValue = -1
                                panoramaReferenceYawDeg = null
                                lastSavedPanoramaDir = null
                                activateARPreview()
                                checkAndInitAR()
                                currentScreen = AppScreen.SCAN
                            }
                        },
                        onImportPhotos = {
                            photoImportLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        onImportVideo = {
                            videoImportLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                            )
                        },
                        onOpenSession = { selectedSession ->
                            val panoramaFile = selectedSession.getPanoramaFile()
                            val roomPlanFile = selectedSession.getRoomPlanFile()
                            val meshFile = selectedSession.getMeshFile()
                            val roomSceneReady = File(selectedSession.datasetDirPath, RoomSceneMeshBuilder.SCENE_MARKER).exists()
                            val roomHasFrames = selectedSession.getDatasetDir()
                                .listFiles { _, name -> name.startsWith("rgb_") && name.endsWith(".jpg") }
                                ?.isNotEmpty() == true
                            if (selectedSession.scanMode == ScanMode.SPACE && meshFile != null && meshFile.exists()) {
                                // Saved Space capture: reopen the textured model, plan,
                                // stats and measurements without reconstructing again.
                                activeSession = selectedSession
                                activeRoomPlan = null
                                processingIsPhotoMode = true
                                currentScreen = AppScreen.PROCESSING
                                processingStepText = "Loading Space..."
                                processingPercent = 40
                                processingPointCount = selectedSession.pointCount
                                lifecycleScope.launch(Dispatchers.Default) {
                                    val mesh = MeshExporter.loadMeshPly(meshFile)
                                    runOnUiThread {
                                        if (mesh != null) {
                                            activeMesh = mesh
                                            activeSplatPoints = emptyList()
                                            currentScreen = AppScreen.SPACE_VIEWER
                                        } else {
                                            currentScreen = AppScreen.GALLERY
                                            Toast.makeText(this@MainActivity, "Failed to load Space mesh", Toast.LENGTH_SHORT).show()
                                        }
                                        processingIsPhotoMode = false
                                    }
                                }
                            } else if (roomPlanFile != null && roomPlanFile.exists() && !roomSceneReady && roomHasFrames) {
                                // Older Room Maps stored only the white shell. Rebuild
                                // once from the stored frames to add the room contents.
                                processExistingSession(selectedSession)
                            } else if (roomPlanFile != null && roomPlanFile.exists()) {
                                // Room Map: load the measured plan and its 3D room.
                                activeSession = selectedSession
                                processingIsPhotoMode = false
                                currentScreen = AppScreen.PROCESSING
                                processingStepText = "Loading room map..."
                                processingPercent = 40
                                processingPointCount = selectedSession.pointCount
                                lifecycleScope.launch(Dispatchers.Default) {
                                    val plan = try {
                                        RoomPlan.fromText(roomPlanFile.readText())
                                    } catch (_: Exception) {
                                        null
                                    }
                                    val mesh = if (meshFile != null && meshFile.exists()) {
                                        MeshExporter.loadMeshPly(meshFile)
                                    } else null
                                    val points = selectedSession.getPlyFile()
                                        ?.takeIf { it.exists() }
                                        ?.let { PlyExporter.loadPlyFile(it) }
                                        ?: emptyList()
                                    val markerStatus = try {
                                        File(selectedSession.datasetDirPath, RoomSceneMeshBuilder.SCENE_MARKER)
                                            .readText().trim()
                                    } catch (_: Exception) {
                                        ""
                                    }
                                    val photoTextured = markerStatus == RoomSceneMeshBuilder.MARKER_PHOTO && mesh != null
                                    runOnUiThread {
                                        if (plan != null) {
                                            activeRoomPlan = plan
                                            activeRoomPhotoTextured = photoTextured
                                            activeMesh = mesh
                                            activeSplatPoints = points
                                            currentScreen = AppScreen.ROOM_MAP
                                        } else {
                                            activeRoomPlan = null
                                            activeRoomPhotoTextured = false
                                            currentScreen = AppScreen.GALLERY
                                            Toast.makeText(this@MainActivity, "Failed to load room map", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            } else if (panoramaFile != null && panoramaFile.exists()) {
                                // A 360 capture has no mesh or point cloud behind it:
                                // what was produced is the stitched JPEG.
                                activeSession = selectedSession
                                activeMesh = null
                                activeRoomPlan = null
                                activeSplatPoints = emptyList()
                                currentScreen = AppScreen.PANORAMA
                            } else if (meshFile != null && meshFile.exists()) {
                                activeSession = selectedSession
                                activeRoomPlan = null
                                processingIsPhotoMode = true
                                currentScreen = AppScreen.PROCESSING
                                processingStepText = "Loading Photo Mesh..."
                                processingPercent = 40
                                processingPointCount = selectedSession.pointCount

                                lifecycleScope.launch(Dispatchers.Default) {
                                    val mesh = MeshExporter.loadMeshPly(meshFile)
                                    runOnUiThread {
                                        if (mesh != null) {
                                            activeMesh = mesh
                                            activeSplatPoints = emptyList()
                                            currentScreen = AppScreen.VIEWER
                                        } else {
                                            currentScreen = AppScreen.GALLERY
                                            Toast.makeText(this@MainActivity, "Failed to load mesh", Toast.LENGTH_SHORT).show()
                                        }
                                        processingIsPhotoMode = false
                                    }
                                }
                            } else {
                                val plyFile = selectedSession.getPlyFile()
                                if (plyFile != null && plyFile.exists()) {
                                    activeSession = selectedSession
                                    activeRoomPlan = null
                                    processingIsPhotoMode = false
                                    activeMesh = null
                                    currentScreen = AppScreen.PROCESSING
                                    processingStepText = "Loading 3D Gaussian Splat model..."
                                    processingPercent = 40
                                    processingPointCount = selectedSession.pointCount

                                    lifecycleScope.launch(Dispatchers.Default) {
                                        val points = PlyExporter.loadPlyFile(plyFile)
                                        activeSplatPoints = points
                                        runOnUiThread {
                                            currentScreen = AppScreen.VIEWER
                                        }
                                    }
                                } else {
                                    processExistingSession(selectedSession)
                                }
                            }
                        },
                        onDeleteSession = { sessionToDelete ->
                            lifecycleScope.launch {
                                repository.deleteScanSession(sessionToDelete)
                                refreshGallery()
                            }
                        },
                        onRenameSession = { sessionToRename, newTitle ->
                            lifecycleScope.launch {
                                repository.renameScanSession(sessionToRename, newTitle)
                                refreshGallery()
                            }
                        },
                        onToggleFavorite = { sessionToFav ->
                            lifecycleScope.launch {
                                repository.setFavorite(sessionToFav, !sessionToFav.isFavorite)
                                refreshGallery()
                            }
                        }
                    )
                }

                AppScreen.SCAN -> {
                    ScanScreen(
                        selectedMode = selectedScanMode,
                        onModeSelected = { mode ->
                            selectedScanMode = mode
                            panoramaCoverageCellsState.value = emptySet()
                            panoramaCurrentCellState.intValue = -1
                            panoramaReferenceYawDeg = null
                            lastSavedPanoramaDir = null
                            if (mode == ScanMode.SPACE) {
                                prepareSpaceTracker(spaceScanTypeState.value)
                            } else {
                                clearSpaceOverlay()
                            }
                            currentActiveSession?.let { current ->
                                current.scanMode = mode
                                lifecycleScope.launch(Dispatchers.IO) {
                                    File(current.datasetDirPath, "mode.txt").writeText(mode.id)
                                    if (mode == ScanMode.SPACE) {
                                        SpaceConfigStore.save(File(current.datasetDirPath), spaceScanTypeState.value)
                                    }
                                }
                            }
                        },
                        isRecording = isRecordingState.value,
                        frameCount = frameCountState.value,
                        statusText = trackingStatusText.value,
                        scanQuality = scanQualityState.value,
                        panoramaCoverageCells = panoramaCoverageCellsState.value,
                        panoramaCurrentCell = panoramaCurrentCellState.intValue,
                        spaceSnapshot = spaceSnapshotState.value,
                        spaceScanType = spaceScanTypeState.value,
                        spaceSelectedType = spaceScanTypeState.value,
                        spaceDurationMs = spaceDurationState.value,
                        onSpaceScanTypeSelected = { type ->
                            spaceScanTypeState.value = type
                            if (selectedScanMode == ScanMode.SPACE) {
                                prepareSpaceTracker(type)
                                currentActiveSession?.let { current ->
                                    if (frameCountState.value == 0) {
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            SpaceConfigStore.save(File(current.datasetDirPath), type)
                                        }
                                    }
                                }
                            }
                        },
                        spaceOverlayProvider = { getOrCreateSpaceOverlayView() },
                        onTakeSinglePhoto = {
                            lifecycleScope.launch {
                                if (currentActiveSession == null) {
                                    val newSession = repository.createNewScanSession(scanMode = selectedScanMode)
                                    currentActiveSession = newSession
                                    activeSession = newSession
                                    frameCountState.value = 0
                                    isRecordingState.value = false
                                    scanStartedAtMs = System.currentTimeMillis()
                                    lastCameraPosition = null
                                    activateARPreview()
                                    scanQualityState.value = ScanQualityState(frameCount = 0)
                                    checkAndInitAR()
                                }
                                pendingManualCapture.set(true)
                            }
                        },
                        onToggleRecording = {
                            val willRecord = !isRecordingState.value
                            if (willRecord) {
                                val spaceType = spaceScanTypeState.value
                                if (currentActiveSession == null) {
                                    if (selectedScanMode == ScanMode.SPACE) prepareSpaceTracker(spaceType)
                                    lifecycleScope.launch {
                                        val newSession = repository.createNewScanSession(
                                            scanMode = selectedScanMode,
                                            titlePrefix = if (selectedScanMode == ScanMode.SPACE) "Space" else null
                                        )
                                        if (selectedScanMode == ScanMode.SPACE) {
                                            SpaceConfigStore.save(File(newSession.datasetDirPath), spaceType)
                                        }
                                        currentActiveSession = newSession
                                        activeSession = newSession
                                        frameCountState.value = 0
                                        scanStartedAtMs = System.currentTimeMillis()
                                        lastCameraPosition = null
                                        if (selectedScanMode == ScanMode.PANORAMA) {
                                            panoramaCoverageCellsState.value = emptySet()
                                            panoramaCurrentCellState.intValue = -1
                                            panoramaReferenceYawDeg = null
                                            lastSavedPanoramaDir = null
                                        }
                                        scanQualityState.value = ScanQualityState(frameCount = 0)
                                        isRecordingState.value = true
                                        activateARPreview()
                                        checkAndInitAR()
                                        recordPanoramaContext(newSession)
                                    }
                                } else {
                                    if (currentActiveSession?.scanMode == ScanMode.SPACE && frameCountState.value == 0) {
                                        prepareSpaceTracker(spaceType)
                                        currentActiveSession?.let {
                                            SpaceConfigStore.save(File(it.datasetDirPath), spaceType)
                                        }
                                    }
                                    scanStartedAtMs = System.currentTimeMillis()
                                    if (currentActiveSession?.scanMode == ScanMode.PANORAMA) {
                                        panoramaCoverageCellsState.value = emptySet()
                                        panoramaCurrentCellState.intValue = -1
                                        panoramaReferenceYawDeg = null
                                        lastSavedPanoramaDir = null
                                    }
                                    isRecordingState.value = true
                                    currentActiveSession?.let { recordPanoramaContext(it) }
                                }
                            } else {
                                finishAndProcessScan()
                            }
                        },
                        onFinishScan = {
                            finishAndProcessScan()
                        },
                        onBackClicked = {
                            val abandoned = currentActiveSession
                            val hadFrames = frameCountState.value
                            isRecordingState.value = false
                            deactivateARPreview()
                            currentActiveSession = null
                            currentScreen = AppScreen.GALLERY
                            if (abandoned != null && hadFrames == 0) {
                                // Don't leave an empty scan card behind when the
                                // user opens the camera and backs straight out.
                                lifecycleScope.launch {
                                    repository.deleteScanSession(abandoned)
                                    refreshGallery()
                                }
                            } else {
                                refreshGallery()
                            }
                        },
                        glSurfaceViewProvider = { getOrCreateGLSurfaceView() }
                    )
                }

                AppScreen.PROCESSING -> {
                    ProcessingScreen(
                        currentStep = processingStepText,
                        progressPercent = processingPercent,
                        pointCount = processingPointCount,
                        isTraining = trainingPhase,
                        trainingIteration = trainingIteration,
                        trainingTotalIterations = trainingTotalIterations,
                        trainingLoss = trainingLoss,
                        titleText = when {
                            processingIsPanorama -> "Stitching 360° Photo"
                            processingIsSpace -> "Building 3D Space"
                            processingIsImport -> if (processingImportIsVideo) "Building 3D from Video" else "Building Photos → 3D"
                            processingIsPhotoMode -> "Building Photo Mesh"
                            else -> "Processing 3D Model"
                        },
                        pointCountLabel = when {
                            processingIsPanorama -> "Sphere"
                            processingIsSpace -> "Vertices"
                            processingIsPhotoMode -> "Vertices"
                            else -> "Gaussians"
                        }
                    )
                }

                AppScreen.VIEWER -> {
                    val sessionToView = activeSession
                    if (sessionToView != null) {
                        ViewerScreen(
                            session = sessionToView,
                            points = activeSplatPoints,
                            mesh = activeMesh,
                            onBackClicked = {
                                currentScreen = AppScreen.GALLERY
                                refreshGallery()
                            }
                        )
                    } else {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("Error: Session not found")
                        }
                    }
                }

                AppScreen.SPACE_VIEWER -> {
                    val sessionToView = activeSession
                    val meshToView = activeMesh
                    if (sessionToView != null && meshToView != null) {
                        SpaceViewerScreen(
                            session = sessionToView,
                            mesh = meshToView,
                            onBackClicked = {
                                currentScreen = AppScreen.GALLERY
                                refreshGallery()
                            }
                        )
                    } else {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("Error: Space model not found")
                        }
                    }
                }

                AppScreen.PANORAMA -> {
                    val sessionToView = activeSession
                    if (sessionToView != null) {
                        PanoramaScreen(
                            session = sessionToView,
                            onBackClicked = {
                                currentScreen = AppScreen.GALLERY
                                refreshGallery()
                            }
                        )
                    } else {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("Error: Session not found")
                        }
                    }
                }

                AppScreen.ROOM_MAP -> {
                    val sessionToView = activeSession
                    val planToView = activeRoomPlan
                    if (sessionToView != null && planToView != null) {
                        RoomMapScreen(
                            session = sessionToView,
                            plan = planToView,
                            mesh = activeMesh,
                            photoTextured = activeRoomPhotoTextured,
                            points = activeSplatPoints,
                            onBackClicked = {
                                currentScreen = AppScreen.GALLERY
                                refreshGallery()
                            }
                        )
                    } else {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("Error: Room map not found")
                        }
                    }
                }
            }

            scanPendingName?.let { sessionToName ->
                var text by remember(sessionToName.id) { mutableStateOf("") }
                AlertDialog(
                    onDismissRequest = { scanPendingName = null },
                    title = { Text("Name this scan") },
                    text = {
                        OutlinedTextField(
                            value = text,
                            onValueChange = { text = it },
                            placeholder = { Text(sessionToName.title) },
                            singleLine = true
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            if (text.isNotBlank()) {
                                lifecycleScope.launch {
                                    repository.renameScanSession(sessionToName, text.trim())
                                    refreshGallery()
                                }
                            }
                            scanPendingName = null
                        }) { Text("Save") }
                    },
                    dismissButton = {
                        TextButton(onClick = { scanPendingName = null }) { Text("Skip") }
                    }
                )
            }
            }
        }
    }

    /**
     * Records where and which way the phone was pointing when a 360° sweep
     * starts. ARCore's world frame is arbitrary — it has no idea where north
     * is — so without a compass reading taken from the same spot there is no
     * way to write `GPano:PoseHeadingDegrees`, which Google Maps needs to
     * display the panorama facing the right way; without the location there is
     * no EXIF GPS, which the Street View Publish API rejects the photo for.
     *
     * The sensor read blocks for up to a quarter of a second, so it runs off the
     * main thread and only for 360 captures. Any failure is cosmetic: the
     * panorama still stitches, it just arrives without a heading or position.
     */
    private fun recordPanoramaContext(session: ScanSession) {
        if (session.scanMode != ScanMode.PANORAMA) return
        lifecycleScope.launch(Dispatchers.IO) {
            val datasetDir = File(session.datasetDirPath)
            val heading = CaptureContext.readCompassHeading(this@MainActivity)
            val location = CaptureContext.readCurrentLocation(this@MainActivity)
            CaptureContext.save(datasetDir, heading, location)
            Log.i(
                "MainActivity",
                "360 capture context: heading=${heading ?: "none"}, location=${location ?: "none"}"
            )
        }
    }

    /** Creates thumbnail.jpg from the first captured RGB frame; returns null on failure. */
    private fun makeThumbnail(datasetDir: File, rotateLandscape: Boolean = true): File? {
        return try {
            val firstRgbFile = datasetDir.listFiles { _, name -> name.startsWith("rgb_") && name.endsWith(".jpg") }
                ?.minByOrNull { it.name.removePrefix("rgb_").removeSuffix(".jpg").toLongOrNull() ?: Long.MAX_VALUE }
                ?: return null

            val thumbFile = File(datasetDir, "thumbnail.jpg")
            val bitmap = BitmapFactory.decodeFile(firstRgbFile.absolutePath) ?: return null
            val orientedBmp = if (rotateLandscape && bitmap.width > bitmap.height) {
                val matrix = Matrix().apply { postRotate(90f) }
                val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                bitmap.recycle()
                rotated
            } else {
                bitmap
            }

            val targetWidth = 320
            val targetHeight = (targetWidth.toFloat() * orientedBmp.height / orientedBmp.width).toInt()
            val scaled = Bitmap.createScaledBitmap(orientedBmp, targetWidth, targetHeight, true)
            if (scaled != orientedBmp) orientedBmp.recycle()

            FileOutputStream(thumbFile).use { out -> scaled.compress(Bitmap.CompressFormat.JPEG, 85, out) }
            scaled.recycle()
            thumbFile
        } catch (e: Exception) {
            Log.w(TAG, "Failed to create thumbnail: ${e.message}")
            null
        }
    }

    private fun checkAndInitAR() {
        try {
            if (session == null) {
                when (ArCoreApk.getInstance().requestInstall(this, userRequestedInstall)) {
                    ArCoreApk.InstallStatus.INSTALL_REQUESTED -> {
                        userRequestedInstall = false
                        return
                    }
                    ArCoreApk.InstallStatus.INSTALLED -> {
                        initARSession()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "ARCore installation or initialization failed", e)
            Toast.makeText(this, "ARCore Error: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
        }
    }

    private fun initARSession() {
        if (session != null) return
        try {
            val arSession = Session(this)
            val config = Config(arSession).apply {
                depthMode = when {
                    arSession.isDepthModeSupported(Config.DepthMode.RAW_DEPTH_ONLY) -> Config.DepthMode.RAW_DEPTH_ONLY
                    arSession.isDepthModeSupported(Config.DepthMode.AUTOMATIC) -> Config.DepthMode.AUTOMATIC
                    else -> Config.DepthMode.DISABLED
                }
                planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                focusMode = try {
                    Config.FocusMode.AUTO
                } catch (_: Exception) {
                    Config.FocusMode.FIXED
                }
                updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
            }
            arSession.configure(config)
            if (isARPreviewActive && isActivityResumed) arSession.resume()
            session = arSession
            arCameraRenderer?.resetTextureBinding()
            Log.i(TAG, "AR Session created successfully with depthMode: ${config.depthMode}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create AR session: ${e.message}", e)
            trackingStatusText.value = "Failed: ${e.message}"
        }
    }

    private fun getOrCreateGLSurfaceView(): GLSurfaceView {
        if (glSurfaceView == null) {
            val renderer = ARCameraRenderer().also { arCameraRenderer = it }
            glSurfaceView = GLSurfaceView(this).apply {
                setEGLContextClientVersion(2)
                setRenderer(renderer)
                renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            }
        }
        (glSurfaceView?.parent as? ViewGroup)?.removeView(glSurfaceView)
        return glSurfaceView!!
    }

    /** Start the AR camera when entering Scan without relying on Activity callbacks. */
    private fun activateARPreview() {
        isARPreviewActive = true
        if (!isActivityResumed) return
        try {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                session?.resume()
            }
            // Camera textures belong to the GL context; rebind after the view
            // is detached and later reused from Compose.
            arCameraRenderer?.resetTextureBinding()
            glSurfaceView?.onResume()
        } catch (e: Exception) {
            Log.e(TAG, "Error starting AR preview: ${e.message}", e)
        }
    }

    /** Release the camera and stop the GL thread while Scan is off-screen. */
    private fun deactivateARPreview() {
        isARPreviewActive = false
        try {
            glSurfaceView?.onPause()
            session?.pause()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping AR preview: ${e.message}", e)
        }
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        try {
            if (isARPreviewActive && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                session?.resume()
                arCameraRenderer?.resetTextureBinding()
                glSurfaceView?.onResume()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error resuming session: ${e.message}", e)
        }
    }

    override fun onPause() {
        isActivityResumed = false
        super.onPause()
        glSurfaceView?.onPause()
        session?.pause()
    }

    override fun onDestroy() {
        spaceTrackerExecutor.shutdownNow()
        spaceOverlayView?.release()
        spaceOverlayView = null
        super.onDestroy()
        session?.close()
        session = null
    }

    private fun getOrCreateSpaceOverlayView(): SpaceLiveOverlayView {
        if (spaceOverlayView == null) {
            spaceOverlayView = SpaceLiveOverlayView(this).also {
                it.updateSnapshot(spaceSnapshotState.value)
            }
        }
        return spaceOverlayView!!
    }

    /** Starts a fresh live tracker for [type] and clears the previous scan. */
    private fun prepareSpaceTracker(type: SpaceScanType) {
        spaceTrackerGeneration.incrementAndGet()
        activeSpaceType = type
        val config = SpaceConfigs.forType(type)
        spaceTracker = SpaceLiveTracker(config = config)
        val empty = SpaceLiveSnapshot.empty(config)
        spaceSnapshotState.value = empty
        spaceDurationState.value = 0L
        lastSpaceTrackMs = 0L
        lastSpaceStatsSaveMs = 0L
        spaceTrackerBusy.set(false)
        spaceOverlayView?.updateSnapshot(empty)
        spaceOverlayView?.clearCamera()
    }

    private fun clearSpaceOverlay() {
        spaceOverlayView?.updateSnapshot(null)
        spaceOverlayView?.clearCamera()
    }

    private fun buildSpaceCaptureStats(snapshot: SpaceLiveSnapshot?, durationMs: Long): SpaceCaptureStats {
        val s = snapshot ?: return SpaceCaptureStats(durationMs = durationMs)
        return SpaceCaptureStats(
            coveragePercent = s.coveragePercent.coerceIn(0, 100),
            depthConfidencePercent = s.depthConfidencePercent.coerceIn(0, 100),
            floorY = if (s.floorKnown) s.floorY else null,
            ceilingY = if (s.ceilingKnown) s.ceilingY else null,
            floorAreaM2 = s.floorAreaM2,
            roomName = s.currentRoomName,
            durationMs = durationMs
        )
    }

    /**
     * Copies the current raw depth grid (row padding stripped) and depth
     * confidence, scales intrinsics to depth resolution, and captures ARCore
     * plane floor/ceiling hints. Runs on the GL thread; the tracker does all
     * unprojection and map work on its own background thread.
     */
    private fun buildSpaceDepthSample(
        frame: Frame,
        nowMs: Long,
        trackedPlanes: List<Plane>
    ): SpaceDepthSample? {
        var depthImage: Image? = null
        var confidenceImage: Image? = null
        return try {
            depthImage = frame.acquireRawDepthImage16Bits()
            val dw = depthImage.width
            val dh = depthImage.height
            val plane = depthImage.planes[0]
            val buffer = plane.buffer.order(ByteOrder.LITTLE_ENDIAN)
            val limit = buffer.limit()
            val base = buffer.position()
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val depth = ShortArray(dw * dh)
            for (row in 0 until dh) {
                val rowStart = row * rowStride
                val outRow = row * dw
                for (col in 0 until dw) {
                    val idx = rowStart + col * pixelStride
                    depth[outRow + col] = if (idx + 1 < limit) buffer.getShort(base + idx) else 0
                }
            }

            val intrinsics = frame.camera.imageIntrinsics
            val focal = intrinsics.focalLength
            val principal = intrinsics.principalPoint
            val imageDims = intrinsics.imageDimensions
            val depthIntrinsics = com.example.splatter.processor.DepthIntrinsics.fromImage(
                focal[0], focal[1], principal[0], principal[1],
                imageDims[0], imageDims[1], dw, dh
            )
            val fx = depthIntrinsics?.fx ?: (focal[0] * dw / imageDims[0].coerceAtLeast(1))
            val fy = depthIntrinsics?.fy ?: (focal[1] * dh / imageDims[1].coerceAtLeast(1))
            val cx = depthIntrinsics?.cx ?: (principal[0] * dw / imageDims[0].coerceAtLeast(1))
            val cy = depthIntrinsics?.cy ?: (principal[1] * dh / imageDims[1].coerceAtLeast(1))

            // Mean confidence 0..100 over the depth grid (sampled every 2 px).
            var confidencePercent = -1
            try {
                confidenceImage = frame.acquireRawDepthConfidenceImage()
                val conf = confidenceImage
                val confPlane = conf.planes[0]
                val confBuf = confPlane.buffer
                val confLimit = confBuf.limit()
                val confBase = confBuf.position()
                val cRowStride = confPlane.rowStride
                val cPixelStride = confPlane.pixelStride
                val cw = conf.width
                val ch = conf.height
                var sum = 0L
                var n = 0
                var row = 0
                while (row < ch) {
                    var col = 0
                    while (col < cw) {
                        val idx = row * cRowStride + col * cPixelStride
                        if (idx < confLimit) {
                            sum += (confBuf.get(confBase + idx).toInt() and 0xFF)
                            n++
                        }
                        col += 2
                    }
                    row += 2
                }
                if (n > 0) confidencePercent = (sum * 100L / (n * 255L)).toInt().coerceIn(0, 100)
            } catch (_: Exception) {
                confidencePercent = -1
            } finally {
                try {
                    confidenceImage?.close()
                } catch (_: Exception) {
                }
                confidenceImage = null
            }

            val rawPose = FloatArray(16)
            frame.camera.pose.toMatrix(rawPose, 0)
            val pipelinePose = CameraPose.toPipelineSpace(rawPose)

            var floorHint: Float? = null
            var ceilingHint: Float? = null
            var bestFloorArea = 0f
            var bestCeilArea = 0f
            for (p in trackedPlanes) {
                val area = try {
                    p.extentX * p.extentZ
                } catch (_: Exception) {
                    0f
                }
                when (p.type) {
                    Plane.Type.HORIZONTAL_UPWARD_FACING -> if (area > bestFloorArea) {
                        bestFloorArea = area
                        floorHint = p.centerPose.ty()
                    }
                    Plane.Type.HORIZONTAL_DOWNWARD_FACING -> if (area > bestCeilArea) {
                        bestCeilArea = area
                        ceilingHint = p.centerPose.ty()
                    }
                    else -> Unit
                }
            }

            SpaceDepthSample(
                timestampMs = nowMs,
                depthMm = depth,
                width = dw,
                height = dh,
                posePipeline = pipelinePose,
                fx = fx,
                fy = fy,
                cx = cx,
                cy = cy,
                cameraX = rawPose[12],
                cameraY = rawPose[13],
                cameraZ = rawPose[14],
                floorYHint = floorHint,
                ceilingYHint = ceilingHint,
                depthConfidencePercent = confidencePercent,
                validDepthPercent = -1,
                sampleStep = 3
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not build Space depth sample: ${e.message}")
            null
        } finally {
            try {
                depthImage?.close()
            } catch (_: Exception) {
            }
        }
    }

    private inner class ARCameraRenderer : GLSurfaceView.Renderer {
        private var textureId = -1
        @Volatile
        private var isTextureBoundToSession = false
        private var quadProgram = 0
        private var positionAttrib = 0
        private var texCoordAttrib = 0
        private var texUniform = -1

        // If activeSession.update() throws on every single frame (camera
        // conflict, thermal event, or the exhausted-buffer-pool state the
        // acquireXImage() leak above could cause), the old code just logged
        // a warning and kept retrying forever — nothing ever reset the
        // session, so the preview stayed black for the rest of that scan
        // (checkAndInitAR() is a no-op whenever `session` is non-null, no
        // matter how broken it is). Track consecutive failures and force a
        // full session recreation once it's clearly stuck rather than
        // transient.
        private var consecutiveUpdateFailures = 0
        private val maxConsecutiveFailuresBeforeReset = 60 // ~1-2s of frames

        fun resetTextureBinding() {
            isTextureBoundToSession = false
        }

        private val vertices = floatArrayOf(
            -1f, -1f,  1f, -1f,
            -1f,  1f,  1f,  1f
        )

        private val vertexBuffer = ByteBuffer.allocateDirect(vertices.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(vertices); position(0) }
        private val transformedTexCoordBuffer = ByteBuffer.allocateDirect(vertices.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            textureId = textures[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

            val vShader = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER).apply {
                GLES20.glShaderSource(this, "attribute vec4 p; attribute vec2 t; varying vec2 v; void main(){ gl_Position=p; v=t; }")
                GLES20.glCompileShader(this)
            }

            val fShader = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER).apply {
                GLES20.glShaderSource(this, "#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 v; uniform samplerExternalOES tex; void main(){ gl_FragColor=texture2D(tex, v); }")
                GLES20.glCompileShader(this)
            }

            quadProgram = GLES20.glCreateProgram().apply {
                GLES20.glAttachShader(this, vShader)
                GLES20.glAttachShader(this, fShader)
                GLES20.glLinkProgram(this)
            }

            positionAttrib = GLES20.glGetAttribLocation(quadProgram, "p")
            texCoordAttrib = GLES20.glGetAttribLocation(quadProgram, "t")
            texUniform = GLES20.glGetUniformLocation(quadProgram, "tex")
            isTextureBoundToSession = false
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            GLES20.glViewport(0, 0, width, height)
            @Suppress("DEPRECATION")
            val displayRotation = windowManager.defaultDisplay.rotation
            session?.setDisplayGeometry(displayRotation, width, height)
        }

        override fun onDrawFrame(gl: GL10?) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
            val activeSession = session ?: return

            if (!isTextureBoundToSession && textureId != -1) {
                try {
                    activeSession.setCameraTextureName(textureId)
                    isTextureBoundToSession = true
                    Log.i(TAG, "Camera texture bound to AR session successfully.")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed binding camera texture: ${e.message}")
                    return
                }
            }

            try {
                val frame = activeSession.update()
                consecutiveUpdateFailures = 0

                // Crucial fix: rewind FloatBuffer positions before transformCoordinates2d
                vertexBuffer.position(0)
                transformedTexCoordBuffer.position(0)

                frame.transformCoordinates2d(
                    Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
                    vertexBuffer,
                    Coordinates2d.TEXTURE_NORMALIZED,
                    transformedTexCoordBuffer
                )

                // Rewind FloatBuffers after transformation so glVertexAttribPointer reads from index 0!
                vertexBuffer.position(0)
                transformedTexCoordBuffer.position(0)

                GLES20.glUseProgram(quadProgram)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
                if (texUniform != -1) {
                    GLES20.glUniform1i(texUniform, 0)
                }

                GLES20.glEnableVertexAttribArray(positionAttrib)
                GLES20.glVertexAttribPointer(positionAttrib, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

                GLES20.glEnableVertexAttribArray(texCoordAttrib)
                GLES20.glVertexAttribPointer(texCoordAttrib, 2, GLES20.GL_FLOAT, false, 0, transformedTexCoordBuffer)

                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                GLES20.glDisableVertexAttribArray(positionAttrib)
                GLES20.glDisableVertexAttribArray(texCoordAttrib)

                val trackingState = frame.camera.trackingState
                val trackedPlanes = try {
                    activeSession.getAllTrackables(Plane::class.java).filter {
                        it.trackingState == TrackingState.TRACKING && it.subsumedBy == null
                    }
                } catch (_: Exception) {
                    emptyList()
                }
                val planeCount = trackedPlanes.size
                val floorPlanes = trackedPlanes.count { it.type == Plane.Type.HORIZONTAL_UPWARD_FACING }
                val wallPlanes = trackedPlanes.count { it.type == Plane.Type.VERTICAL }
                val ceilingPlanes = trackedPlanes.count { it.type == Plane.Type.HORIZONTAL_DOWNWARD_FACING }

                val depthCoveragePercent = estimateDepthCoveragePercent(frame)
                val brightness = estimateBrightness(frame)
                val distanceMeters = estimateDistanceMeters(frame)
                val currentPose = frame.camera.pose.translation
                val motionMetersPerFrame = if (lastCameraPosition != null) {
                    val dx = currentPose[0] - lastCameraPosition!![0]
                    val dy = currentPose[1] - lastCameraPosition!![1]
                    val dz = currentPose[2] - lastCameraPosition!![2]
                    sqrt((dx * dx + dy * dy + dz * dz).toDouble()).toFloat()
                } else 0f
                lastCameraPosition = currentPose.clone()

                val activeMode = currentActiveSession?.scanMode ?: ScanMode.OBJECT
                val poseMatrix = FloatArray(16)
                frame.camera.pose.toMatrix(poseMatrix, 0)
                val forwardX = -poseMatrix[8]
                val forwardY = -poseMatrix[9]
                val forwardZ = -poseMatrix[10]

                // ARCore's world heading is arbitrary, but relative rotation
                // from the first direction is stable and shows which part of
                // the 360 ring is still missing.
                if (isRecordingState.value && activeMode == ScanMode.PANORAMA &&
                    trackingState == TrackingState.TRACKING
                ) {
                    val (yawDeg, pitchDeg) = PanoramaCoverage.yawPitchDegrees(forwardX, forwardY, forwardZ)
                    val reference = panoramaReferenceYawDeg ?: yawDeg.also {
                        panoramaReferenceYawDeg = it
                    }
                    val delta = PanoramaCoverage.yawDeltaDegrees(reference, yawDeg)
                    val cell = PanoramaCoverage.cellFor(delta, pitchDeg)
                    if (cell != panoramaCurrentCellState.intValue || cell !in panoramaCoverageCellsState.value) {
                        runOnUiThread {
                            panoramaCoverageCellsState.value = panoramaCoverageCellsState.value + cell
                            panoramaCurrentCellState.intValue = cell
                        }
                    }
                }

                val quality = ScanQualityEvaluator.evaluateLive(
                    trackingState = trackingState,
                    motionMetersPerFrame = motionMetersPerFrame,
                    distanceMeters = distanceMeters,
                    depthCoveragePercent = depthCoveragePercent,
                    brightness = brightness,
                    frameCount = frameCountState.value,
                    elapsedRecordingMs = System.currentTimeMillis() - scanStartedAtMs,
                    scanMode = activeMode,
                    storageLow = false,
                    previouslyScannedAreaDetected = false
                )

                runOnUiThread {
                    trackingStatusText.value = when (trackingState) {
                        TrackingState.TRACKING -> {
                            if (isRecordingState.value) {
                                val modeName = activeMode.displayName
                                when {
                                    activeMode == ScanMode.SPACE ->
                                        "Scanning ${spaceSnapshotState.value.currentRoomName} — ${spaceSnapshotState.value.coveragePercent}% covered"
                                    activeMode == ScanMode.ROOM ->
                                        "Capturing Room Map — floor $floorPlanes · walls $wallPlanes"
                                    planeCount > 0 -> "Capturing $modeName ($planeCount planes tracked)"
                                    else -> "Capturing $modeName..."
                                }
                            } else if (frameCountState.value > 0) {
                                "Captured ${frameCountState.value} photos"
                            } else {
                                if (planeCount > 0) "Ready ($planeCount floor/wall planes detected)" else "Ready (Tracking Locked)"
                            }
                        }
                        TrackingState.PAUSED -> "Searching for features... (Move slowly)"
                        TrackingState.STOPPED -> "Tracking Stopped"
                    }
                    scanQualityState.value = quality.copy(
                        frameCount = frameCountState.value,
                        pointCount = (quality.pointCount.coerceAtLeast(0)),
                        floorPlaneCount = floorPlanes,
                        wallPlaneCount = wallPlanes,
                        ceilingPlaneCount = ceilingPlanes
                    )
                    if (activeMode == ScanMode.SPACE && isRecordingState.value) {
                        spaceDurationState.value = (System.currentTimeMillis() - scanStartedAtMs)
                            .coerceAtLeast(0L)
                    }
                }

                val now = System.currentTimeMillis()

                // Feed the live Space overlay the ARCore camera matrices used
                // for rendering virtual objects over the preview.
                if (activeMode == ScanMode.SPACE && now - lastOverlayCameraMs >= 66L) {
                    lastOverlayCameraMs = now
                    val overlay = spaceOverlayView
                    if (overlay != null) {
                        try {
                            val viewM = FloatArray(16)
                            val projM = FloatArray(16)
                            frame.camera.getViewMatrix(viewM, 0)
                            frame.camera.getProjectionMatrix(projM, 0, 0.1f, 100f)
                            overlay.updateCameraMatrices(viewM, projM)
                        } catch (_: Exception) {
                        }
                    }
                }

                // Throttled live depth samples for Space: copy on the GL
                // thread, unproject/build the live maps on a worker thread.
                val spaceConfig = if (activeMode == ScanMode.SPACE) {
                    SpaceConfigs.forType(activeSpaceType)
                } else null
                if (spaceConfig != null && isRecordingState.value &&
                    trackingState == TrackingState.TRACKING &&
                    now - lastSpaceTrackMs >= spaceConfig.liveTrackIntervalMs
                ) {
                    lastSpaceTrackMs = now
                    val tracker = spaceTracker
                    val generation = spaceTrackerGeneration.get()
                    if (tracker != null && spaceTrackerBusy.compareAndSet(false, true)) {
                        val sample = buildSpaceDepthSample(frame, now, trackedPlanes)
                        val datasetDirPath = currentActiveSession?.datasetDirPath
                        if (sample != null) {
                            try {
                                spaceTrackerExecutor.execute {
                                    try {
                                        val snap = tracker.addSample(sample)
                                        runOnUiThread {
                                            if (generation == spaceTrackerGeneration.get()) {
                                                spaceSnapshotState.value = snap
                                                spaceOverlayView?.updateSnapshot(snap)
                                                if (datasetDirPath != null &&
                                                    snap.timestampMs - lastSpaceStatsSaveMs >= 2000L
                                                ) {
                                                    lastSpaceStatsSaveMs = snap.timestampMs
                                                    SpaceCaptureStatsStore.save(
                                                        File(datasetDirPath),
                                                        buildSpaceCaptureStats(snap, spaceDurationState.value)
                                                    )
                                                }
                                            }
                                        }
                                    } catch (t: Throwable) {
                                        Log.w(TAG, "Space live tracker error: ${t.message}")
                                    } finally {
                                        spaceTrackerBusy.set(false)
                                    }
                                }
                            } catch (_: Exception) {
                                spaceTrackerBusy.set(false)
                            }
                        } else {
                            spaceTrackerBusy.set(false)
                        }
                    }
                }

                val isManual = pendingManualCapture.compareAndSet(true, false)
                val elapsedSinceSave = now - lastSavedTimestampMs
                val isPanorama = activeMode == ScanMode.PANORAMA
                val angleSinceLastPano = lastSavedPanoramaDir?.let { prev ->
                    PanoramaCoverage.angleBetweenDegrees(prev[0], prev[1], prev[2], forwardX, forwardY, forwardZ)
                } ?: 360f
                val saveIntervalForMode = spaceConfig?.captureIntervalMs ?: captureIntervalMs
                val isAutoRec = isRecordingState.value && PanoramaCoverage.shouldAutoCapture(
                    isPanorama = isPanorama,
                    elapsedMs = elapsedSinceSave,
                    angleSinceLastFrameDeg = angleSinceLastPano,
                    captureIntervalMs = saveIntervalForMode
                )

                if ((isManual || isAutoRec) && trackingState == TrackingState.TRACKING) {
                    lastSavedTimestampMs = now
                    currentActiveSession?.let { activeScan ->
                        val targetDir = File(activeScan.datasetDirPath)
                        val saved = FrameSaver.saveFrameData(frame, now, targetDir)
                        if (saved) {
                            if (isPanorama) {
                                lastSavedPanoramaDir = floatArrayOf(forwardX, forwardY, forwardZ)
                            }
                            if (activeScan.scanMode == ScanMode.ROOM && now - lastRoomPlaneSnapshotMs >= 300L) {
                                lastRoomPlaneSnapshotMs = now
                                val snapshot = RoomPlaneCapture.snapshot(activeSession)
                                if (snapshot.isNotEmpty()) {
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        RoomPlaneCapture.writeSnapshot(targetDir, snapshot)
                                    }
                                }
                            }
                            runOnUiThread {
                                frameCountState.value += 1
                                activeScan.frameCount = frameCountState.value
                                if (isManual) {
                                    Toast.makeText(this@MainActivity, "📸 Photo ${frameCountState.value} captured!", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                consecutiveUpdateFailures++
                Log.w(TAG, "Frame render loop skipped (${e.javaClass.simpleName}, $consecutiveUpdateFailures in a row): ${e.message}")
                if (consecutiveUpdateFailures >= maxConsecutiveFailuresBeforeReset) {
                    consecutiveUpdateFailures = 0
                    Log.e(TAG, "AR session stuck for too many frames — forcing a full session reset")
                    runOnUiThread {
                        try {
                            session?.pause()
                            session?.close()
                        } catch (closeEx: Exception) {
                            Log.w(TAG, "Error closing stuck session: ${closeEx.message}")
                        }
                        session = null
                        isTextureBoundToSession = false
                        trackingStatusText.value = "Camera lost — reconnecting..."
                        Toast.makeText(this@MainActivity, "Camera lost — reconnecting...", Toast.LENGTH_SHORT).show()
                        checkAndInitAR()
                    }
                }
            }
        }
    }

    private fun estimateDepthCoveragePercent(frame: Frame): Int {
        // Every acquireXImage() call hands out a buffer from ARCore's small,
        // fixed-size image pool (often only 2-4 buffers). The old code only
        // called .close() on the success path — ANY exception between the
        // acquire and the close (a device-specific plane/format quirk, an
        // arithmetic edge case, anything) leaked that buffer forever. This
        // runs on every GL draw frame, so a handful of leaks over a scan is
        // enough to exhaust the pool; once exhausted, every further
        // acquireCameraImage()/acquireRawDepthImage16Bits() call starts
        // failing — and on some camera HALs that back-pressure stalls the
        // whole capture pipeline, which is consistent with the live preview
        // going black and frozen mid-scan while pose tracking (a separate
        // path) keeps reporting "Good". try/finally guarantees the buffer
        // is always returned to the pool, leak or no leak.
        var depthImage: Image? = null
        return try {
            depthImage = frame.acquireRawDepthImage16Bits()
            val depthBuffer = depthImage.planes[0].buffer
            val totalPixels = depthImage.width * depthImage.height
            val shortBuffer = depthBuffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var validPixels = 0
            for (i in 0 until shortBuffer.remaining()) {
                val depthMm = shortBuffer.get(i).toInt() and 0xFFFF
                if (depthMm > 0) validPixels++
            }
            ((validPixels.toFloat() / totalPixels.toFloat()) * 100f).toInt().coerceIn(0, 100)
        } catch (_: Exception) {
            0
        } finally {
            depthImage?.close()
        }
    }

    private fun estimateBrightness(frame: Frame): Float {
        var cameraImage: Image? = null
        return try {
            cameraImage = frame.acquireCameraImage()
            val plane = cameraImage.planes[0].buffer
            var totalBrightness = 0L
            val pixelCount = plane.remaining()
            val sampleStep = maxOf(1, pixelCount / 1000)
            var samples = 0
            var i = 0
            while (i < pixelCount) {
                totalBrightness += (plane.get(i).toInt() and 0xFF)
                samples++
                i += sampleStep
            }
            if (samples > 0) (totalBrightness.toFloat() / samples.toFloat()) else 128f
        } catch (_: Exception) {
            128f
        } finally {
            cameraImage?.close()
        }
    }

    private fun estimateDistanceMeters(frame: Frame): Float {
        var depthImage: Image? = null
        return try {
            depthImage = frame.acquireRawDepthImage16Bits()
            val depthBuffer = depthImage.planes[0].buffer
            val shortBuffer = depthBuffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var sumDepthMm = 0L
            var validPixels = 0
            val pixelCount = shortBuffer.remaining()
            val sampleStep = maxOf(1, pixelCount / 1000)
            var i = 0
            while (i < pixelCount) {
                val depthMm = shortBuffer.get(i).toInt() and 0xFFFF
                if (depthMm in 1..9999) {
                    sumDepthMm += depthMm
                    validPixels++
                }
                i += sampleStep
            }
            if (validPixels > 0) (sumDepthMm.toFloat() / validPixels) / 1000f else 1.5f
        } catch (_: Exception) {
            1.5f
        } finally {
            depthImage?.close()
        }
    }
}
