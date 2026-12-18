package com.example.splatter.ui.screens

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.splatter.model.ScanSession
import com.example.splatter.processor.MeshExporter
import com.example.splatter.processor.mesh.TriangleMesh
import com.example.splatter.processor.space.SpaceCaptureStats
import com.example.splatter.processor.space.SpaceCaptureStatsStore
import com.example.splatter.processor.space.SpaceConfidence
import com.example.splatter.processor.space.SpaceLayout
import com.example.splatter.processor.space.SpaceMeasurementLine
import com.example.splatter.processor.space.SpaceMeasurementsStore
import com.example.splatter.processor.space.SpaceMetadata
import com.example.splatter.processor.space.SpaceRayPicker
import com.example.splatter.processor.space.SpaceReconstructor
import com.example.splatter.processor.space.SpaceUvStore
import com.example.splatter.ui.theme.Amber
import com.example.splatter.ui.theme.Fog
import com.example.splatter.ui.theme.Ink
import com.example.splatter.ui.theme.InkContainer
import com.example.splatter.ui.theme.InkElevated
import com.example.splatter.ui.theme.Mint
import com.example.splatter.ui.theme.Mist
import com.example.splatter.ui.theme.OnMint
import com.example.splatter.ui.theme.Periwinkle
import com.example.splatter.ui.theme.Snow
import com.example.splatter.ui.viewer.MeshView
import com.example.splatter.util.RoomPlanExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

private const val SPACE_TAB_VIEW = 0
private const val SPACE_TAB_PLAN = 1
private const val SPACE_TAB_STATS = 2
private const val SPACE_TAB_EXPORT = 3
private val SPACE_TABS = listOf("View", "Plan", "Stats", "Export")

private data class SpaceLoaded(
    val meta: SpaceMetadata?,
    val layout: SpaceLayout?,
    val stats: SpaceCaptureStats?,
    val lines: List<SpaceMeasurementLine>,
    val uvs: FloatArray?,
    val atlas: Bitmap?
)

private fun meshBounds(mesh: TriangleMesh): FloatArray {
    var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var minZ = Float.MAX_VALUE
    var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
    val p = mesh.positions
    var i = 0
    while (i + 2 < p.size) {
        val x = p[i]; val y = p[i + 1]; val z = p[i + 2]
        if (x < minX) minX = x; if (x > maxX) maxX = x
        if (y < minY) minY = y; if (y > maxY) maxY = y
        if (z < minZ) minZ = z; if (z > maxZ) maxZ = z
        i += 3
    }
    if (minX > maxX) return floatArrayOf(-1f, 0f, -1f, 1f, 2.5f, 1f)
    return floatArrayOf(minX, minY, minZ, maxX, maxY, maxZ)
}

/** Height above which geometry is hidden when the ceiling cutaway is on. */
private fun ceilingCutYFor(layout: SpaceLayout?, bounds: FloatArray): Float {
    val ceiling = layout?.takeIf { it.hasCeiling }?.ceilingY ?: bounds[4]
    return (ceiling - 0.15f).coerceAtLeast(bounds[1] + 0.5f)
}

private fun fmtMeters(value: Float, decimals: Int = 2): String =
    String.format(Locale.US, "%.${decimals}f m", value)

private fun fmtArea(value: Float): String = String.format(Locale.US, "%.1f m²", value)

private fun fmtVolume(value: Float): String = String.format(Locale.US, "%.1f m³", value)

private fun fileSizeLine(dir: File, name: String): String? {
    val file = File(dir, name)
    if (!file.isFile) return null
    val kb = file.length() / 1024f
    val size = if (kb < 1024f) "%.0f KB".format(Locale.US, kb) else "%.1f MB".format(Locale.US, kb / 1024f)
    return "$name · $size"
}

@Composable
private fun SpaceChip(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (active) Mint else Snow.copy(alpha = 0.08f),
            contentColor = if (active) OnMint else Snow
        ),
        shape = RoundedCornerShape(11.dp),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 7.dp),
        modifier = modifier
    ) {
        Text(label, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun SpaceActionButton(
    label: String,
    container: Color,
    content: Color,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(
            containerColor = container,
            contentColor = content,
            disabledContainerColor = InkContainer,
            disabledContentColor = Mist
        ),
        shape = RoundedCornerShape(11.dp),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
        modifier = modifier.height(40.dp)
    ) {
        Text(label, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
private fun SpaceSection(title: String, rows: List<Pair<String, String>>) {
    Text(
        title.uppercase(Locale.US),
        color = Fog,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.3.sp
    )
    Spacer(Modifier.height(6.dp))
    rows.forEach { (key, value) ->
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
            verticalAlignment = Alignment.Top
        ) {
            Text(key, color = Mist, fontSize = 12.sp, modifier = Modifier.weight(0.52f))
            Text(
                value,
                color = Snow,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(0.48f)
            )
        }
    }
    Spacer(Modifier.height(10.dp))
}

/**
 * Dedicated viewer for completed Space captures: orbit / pinch / pan, view
 * presets, first-person walkthrough, photo / clay / wire styles, ceiling
 * cutaway, point-to-point measurements and a plan, stats and export sheet.
 */
@Composable
fun SpaceViewerScreen(
    session: ScanSession,
    mesh: TriangleMesh,
    onBackClicked: () -> Unit
) {
    val context = LocalContext.current
    val dir = remember(session.datasetDirPath) { File(session.datasetDirPath) }
    val bounds = remember(mesh) { meshBounds(mesh) }
    val scope = rememberCoroutineScope()

    var metadata by remember { mutableStateOf<SpaceMetadata?>(null) }
    var layout by remember { mutableStateOf<SpaceLayout?>(null) }
    var stats by remember { mutableStateOf<SpaceCaptureStats?>(null) }
    var atlas by remember { mutableStateOf<Bitmap?>(null) }
    var cornerUvs by remember { mutableStateOf<FloatArray?>(null) }
    var loading by remember { mutableStateOf(true) }

    var tab by remember { mutableIntStateOf(SPACE_TAB_VIEW) }
    var renderStyle by remember { mutableIntStateOf(0) }
    var cutaway by remember { mutableStateOf(true) }
    var spin by remember { mutableStateOf(false) }
    var walk by remember { mutableStateOf(false) }
    var measureMode by remember { mutableStateOf(false) }
    var pendingPoint by remember { mutableStateOf<FloatArray?>(null) }
    var lines by remember { mutableStateOf<List<SpaceMeasurementLine>>(emptyList()) }
    var pickNote by remember { mutableStateOf<String?>(null) }
    var meshViewRef by remember { mutableStateOf<MeshView?>(null) }

    LaunchedEffect(dir, mesh) {
        val loaded = withContext(Dispatchers.IO) {
            val meta = SpaceMetadata.load(File(dir, SpaceMetadata.FILENAME))
            val lay = try {
                val f = File(dir, SpaceLayout.FILENAME)
                if (f.isFile) SpaceLayout.fromText(f.readText()) else null
            } catch (_: Exception) {
                null
            }
            val st = SpaceCaptureStatsStore.load(dir)
            val saved = SpaceMeasurementsStore.load(dir)
            val uv = SpaceUvStore.load(dir, mesh.triangleCount)
            var bmp: Bitmap? = null
            if (uv != null) {
                val tex = File(dir, SpaceReconstructor.TEXTURE_FILENAME)
                if (tex.isFile) {
                    bmp = try {
                        BitmapFactory.decodeFile(tex.absolutePath)?.let { b ->
                            if (b.width > 0 && b.height > 0) b else {
                                b.recycle(); null
                            }
                        }
                    } catch (_: OutOfMemoryError) {
                        System.gc(); null
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            SpaceLoaded(meta, lay, st, saved, if (bmp != null) uv else null, bmp)
        }
        metadata = loaded.meta
        layout = loaded.layout
        stats = loaded.stats
        lines = loaded.lines
        cornerUvs = loaded.uvs
        atlas = loaded.atlas
        pendingPoint = null
        pickNote = null
        loading = false
    }

    fun saveLines(newLines: List<SpaceMeasurementLine>) {
        lines = newLines
        scope.launch(Dispatchers.IO) { SpaceMeasurementsStore.save(dir, newLines) }
    }

    fun handlePick(px: Float, py: Float) {
        if (!measureMode) return
        val view = meshViewRef ?: return
        val w = view.width
        val h = view.height
        if (w <= 0 || h <= 0) return
        val viewM = FloatArray(16)
        val projM = FloatArray(16)
        val camPos = FloatArray(3)
        if (!view.copyCamera(viewM, projM, camPos)) return
        val ndcX = 2f * px / w - 1f
        val ndcY = 1f - 2f * py / h
        val ray = SpaceRayPicker.rayFromNdc(ndcX, ndcY, viewM, projM, camPos) ?: return
        val ignoreY = if (cutaway) ceilingCutYFor(layout, bounds) else null
        val hit = SpaceRayPicker.pick(
            mesh = mesh,
            origin = floatArrayOf(ray[0], ray[1], ray[2]),
            direction = floatArrayOf(ray[3], ray[4], ray[5]),
            ignoreAboveY = ignoreY
        )
        if (hit == null) {
            pickNote = "No surface at that spot. Tap on the model."
            return
        }
        val first = pendingPoint
        if (first == null) {
            pendingPoint = hit
            pickNote = "First point set. Tap the second point."
        } else {
            val line = SpaceMeasurementLine(first.copyOf(), hit.copyOf())
            pendingPoint = null
            pickNote = "Distance ≈ ${line.formatted()}"
            saveLines(lines + line)
        }
    }

    LaunchedEffect(meshViewRef, atlas, cornerUvs) {
        val view = meshViewRef ?: return@LaunchedEffect
        val bmp = atlas
        val uv = cornerUvs
        if (bmp != null && uv != null && !bmp.isRecycled) {
            view.setPhotoTexture(bmp, uv)
        }
    }
    LaunchedEffect(meshViewRef, renderStyle) {
        meshViewRef?.setRenderStyle(renderStyle)
    }
    LaunchedEffect(meshViewRef, cutaway, layout) {
        meshViewRef?.setCeilingCutaway(cutaway, ceilingCutYFor(layout, bounds))
    }
    LaunchedEffect(meshViewRef, measureMode) {
        meshViewRef?.measureMode = measureMode
    }
    LaunchedEffect(meshViewRef, lines, pendingPoint) {
        val pts = ArrayList<FloatArray>(lines.size * 2 + 1)
        for (l in lines) {
            pts.add(l.a)
            pts.add(l.b)
        }
        pendingPoint?.let { pts.add(it) }
        meshViewRef?.setMeasureOverlay(pts)
    }
    LaunchedEffect(tab) {
        if (tab != SPACE_TAB_VIEW && measureMode) measureMode = false
    }

    fun exitWalk(view: MeshView) {
        if (walk) {
            walk = false
            view.setWalkMode(false, 0f, 0f, 0f)
        }
    }

    fun stopSpin(view: MeshView) {
        if (spin) {
            spin = false
            view.setAutoRotate(false)
        }
    }

    val confidence = layout?.confidence ?: metadata?.confidence ?: SpaceConfidence.LOW
    val coverage = stats?.coveragePercent?.takeIf { it > 0 } ?: metadata?.coveragePercent ?: 0
    val depthConfidence = stats?.depthConfidencePercent?.takeIf { it > 0 } ?: metadata?.depthConfidencePercent ?: 0
    val durationMs = metadata?.durationMs?.takeIf { it > 0 } ?: stats?.durationMs ?: 0L

    Box(modifier = Modifier.fillMaxSize().background(Ink)) {
        AndroidView(
            factory = { ctx ->
                MeshView(ctx).also { view ->
                    view.setMesh(mesh)
                    view.onPickRequest = { x, y -> handlePick(x, y) }
                    meshViewRef = view
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // Top bar.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 44.dp, start = 12.dp, end = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Ink.copy(alpha = 0.82f)),
                shape = CircleShape,
                onClick = onBackClicked
            ) {
                Text(
                    "← Back",
                    color = Snow,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp)
                )
            }
            Column(
                horizontalAlignment = Alignment.End,
                modifier = Modifier.padding(start = 10.dp)
            ) {
                Text(
                    session.title,
                    color = Snow,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    buildString {
                        append(if (session.isSpace) "Space" else "Space capture")
                        layout?.rooms?.size?.takeIf { it > 0 }?.let {
                            append(" · $it ${if (it == 1) "room" else "rooms"}")
                        }
                        append(" · %,d tris".format(Locale.US, mesh.triangleCount))
                    },
                    color = Fog,
                    fontSize = 10.sp,
                    maxLines = 1
                )
            }
        }

        // Bottom control sheet.
        Card(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(8.dp),
            colors = CardDefaults.cardColors(containerColor = InkElevated.copy(alpha = 0.97f)),
            shape = RoundedCornerShape(20.dp)
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SPACE_TABS.forEachIndexed { index, label ->
                        SpaceChip(label, tab == index, Modifier.weight(1f)) {
                            tab = index
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 400.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    when (tab) {
                        SPACE_TAB_VIEW -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                SpaceChip("Home", false, Modifier.weight(1f)) {
                                    meshViewRef?.let { view ->
                                        stopSpin(view)
                                        exitWalk(view)
                                        view.resetCamera()
                                    }
                                }
                                SpaceChip("Top", false, Modifier.weight(1f)) {
                                    meshViewRef?.let { view ->
                                        stopSpin(view)
                                        exitWalk(view)
                                        view.presetTopDown()
                                    }
                                }
                                SpaceChip("Floor", false, Modifier.weight(1f)) {
                                    meshViewRef?.let { view ->
                                        stopSpin(view)
                                        exitWalk(view)
                                        view.presetFloorLevel()
                                    }
                                }
                                SpaceChip("Walk", walk, Modifier.weight(1f)) {
                                    val view = meshViewRef ?: return@SpaceChip
                                    if (walk) {
                                        exitWalk(view)
                                    } else {
                                        stopSpin(view)
                                        view.setAutoRotate(false)
                                        measureMode = false
                                        cutaway = false
                                        val room = layout?.rooms?.maxByOrNull { it.areaM2 }
                                        val sx = room?.centerX ?: ((bounds[0] + bounds[3]) * 0.5f)
                                        val sz = room?.centerZ ?: ((bounds[2] + bounds[5]) * 0.5f)
                                        val floorY = room?.floorY ?: layout?.floorY ?: bounds[1]
                                        walk = true
                                        view.setWalkMode(true, sx, floorY + 1.55f, sz, 0f)
                                    }
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                SpaceChip(
                                    when (renderStyle) {
                                        1 -> "Clay"
                                        2 -> "Wire"
                                        else -> "Photo"
                                    },
                                    renderStyle != 0,
                                    Modifier.weight(1f)
                                ) {
                                    renderStyle = when (renderStyle) {
                                        0 -> 1
                                        1 -> 2
                                        else -> 0
                                    }
                                }
                                SpaceChip("Ceiling", cutaway, Modifier.weight(1f)) {
                                    cutaway = !cutaway
                                }
                                SpaceChip("Spin", spin, Modifier.weight(1f)) {
                                    val view = meshViewRef ?: return@SpaceChip
                                    if (!spin) exitWalk(view)
                                    spin = !spin
                                    view.setAutoRotate(spin)
                                }
                                SpaceChip("Measure", measureMode, Modifier.weight(1f)) {
                                    measureMode = !measureMode
                                    if (measureMode) {
                                        pickNote = null
                                        meshViewRef?.let { view ->
                                            stopSpin(view)
                                            exitWalk(view)
                                        }
                                    } else {
                                        pendingPoint = null
                                        pickNote = null
                                    }
                                }
                            }

                            if (loading) {
                                Spacer(Modifier.height(8.dp))
                                Text("Loading Space details…", color = Fog, fontSize = 11.sp)
                            } else if (renderStyle == 0 && atlas == null) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    "No photo atlas is saved for this capture. Showing vertex colours.",
                                    color = Fog,
                                    fontSize = 10.sp
                                )
                            }

                            if (walk) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    "WALKTHROUGH · drag to look around, use the arrows to move",
                                    color = Fog,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 1.1.sp
                                )
                                Spacer(Modifier.height(6.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    SpaceChip("↑ Forward", false, Modifier.weight(1f)) {
                                        meshViewRef?.moveWalk(1f, 0f, 0.4f)
                                    }
                                    SpaceChip("← Left", false, Modifier.weight(1f)) {
                                        meshViewRef?.moveWalk(0f, -1f, 0.4f)
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    SpaceChip("↓ Back", false, Modifier.weight(1f)) {
                                        meshViewRef?.moveWalk(-1f, 0f, 0.4f)
                                    }
                                    SpaceChip("→ Right", false, Modifier.weight(1f)) {
                                        meshViewRef?.moveWalk(0f, 1f, 0.4f)
                                    }
                                }
                            }

                            if (measureMode) {
                                Spacer(Modifier.height(8.dp))
                                Card(
                                    colors = CardDefaults.cardColors(containerColor = InkContainer),
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(Modifier.padding(10.dp)) {
                                        Text(
                                            if (pendingPoint == null) "Tap the first point on the model"
                                            else "Tap the second point on the model",
                                            color = Snow,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        pickNote?.let { note ->
                                            Spacer(Modifier.height(3.dp))
                                            Text(
                                                note,
                                                color = if (note.startsWith("No surface")) Amber else Mint,
                                                fontSize = 11.sp
                                            )
                                        }
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            "${confidence.label} · ${confidence.detail}",
                                            color = Fog,
                                            fontSize = 10.sp,
                                            lineHeight = 13.sp
                                        )

                                        if (lines.isNotEmpty()) {
                                            Spacer(Modifier.height(8.dp))
                                            Text(
                                                "SAVED MEASUREMENTS (${lines.size})",
                                                color = Fog,
                                                fontSize = 9.sp,
                                                fontWeight = FontWeight.Bold,
                                                letterSpacing = 1.1.sp
                                            )
                                            Spacer(Modifier.height(3.dp))
                                            lines.forEachIndexed { index, line ->
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Text(
                                                        "${index + 1}.  ≈ ${line.formatted()}",
                                                        color = Snow,
                                                        fontSize = 12.sp,
                                                        modifier = Modifier.weight(1f)
                                                    )
                                                    Text(
                                                        "✕",
                                                        color = Mist,
                                                        fontSize = 12.sp,
                                                        modifier = Modifier
                                                            .clickable {
                                                                saveLines(lines.filterIndexed { i, _ -> i != index })
                                                            }
                                                            .padding(horizontal = 6.dp, vertical = 4.dp)
                                                    )
                                                }
                                            }
                                            Spacer(Modifier.height(4.dp))
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                SpaceChip("Undo", false, Modifier.weight(1f)) {
                                                    if (pendingPoint != null) {
                                                        pendingPoint = null
                                                        pickNote = null
                                                    } else if (lines.isNotEmpty()) {
                                                        saveLines(lines.dropLast(1))
                                                        pickNote = null
                                                    }
                                                }
                                                SpaceChip("Clear", false, Modifier.weight(1f)) {
                                                    pendingPoint = null
                                                    pickNote = null
                                                    saveLines(emptyList())
                                                }
                                            }
                                        }
                                    }
                                }
                            } else if (lines.isNotEmpty()) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    "${lines.size} saved measurement${if (lines.size == 1) "" else "s"} · last ≈ ${lines.last().formatted()}",
                                    color = Fog,
                                    fontSize = 10.sp
                                )
                            }
                        }

                        SPACE_TAB_PLAN -> {
                            val lay = layout
                            if (lay == null || !lay.isUsable) {
                                Text(
                                    "No room plan was measured for this capture. The 3D model is still complete.",
                                    color = Fog,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp
                                )
                            } else {
                                SpacePlanCanvas(
                                    layout = lay,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(250.dp)
                                        .background(Ink.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                                )
                                Spacer(Modifier.height(8.dp))
                                SpaceSection(
                                    "Measured layout",
                                    listOf(
                                        "Rooms" to "${lay.rooms.size}",
                                        "Openings" to "${lay.doorways.size}",
                                        "Total floor area" to fmtArea(lay.totalAreaM2),
                                        "Footprint" to fmtArea(lay.footprintAreaM2),
                                        "Ceiling height" to (
                                            fmtMeters(lay.ceilingHeightM) +
                                                if (lay.hasCeiling) "" else " (estimated)"
                                            ),
                                        "Volume" to if (lay.totalVolumeM3 > 0f) fmtVolume(lay.totalVolumeM3) else "Not measured",
                                        "Total wall length" to fmtMeters(lay.totalWallLengthM(), 1),
                                        "Confidence" to lay.confidence.label
                                    )
                                )
                                lay.rooms.forEachIndexed { index, room ->
                                    Card(
                                        colors = CardDefaults.cardColors(containerColor = InkContainer),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)
                                    ) {
                                        Column(Modifier.padding(10.dp)) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Text(
                                                    room.name.ifBlank { "Room ${index + 1}" },
                                                    color = Snow,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                                Text(fmtArea(room.areaM2), color = Mint, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                            }
                                            Spacer(Modifier.height(3.dp))
                                            Text(
                                                "${fmtMeters(room.widthM)} × ${fmtMeters(room.depthM)} · " +
                                                    "${fmtMeters(room.heightM)} high · " +
                                                    (if (room.volumeM3 > 0f) fmtVolume(room.volumeM3) else "volume not measured"),
                                                color = Fog,
                                                fontSize = 10.sp
                                            )
                                            val doors = lay.doorwaysForRoom(room.id)
                                            if (doors.isNotEmpty()) {
                                                Text(
                                                    "Openings: " + doors.joinToString(", ") { "≈ ${fmtMeters(it.widthM)}" },
                                                    color = Amber,
                                                    fontSize = 10.sp
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        SPACE_TAB_STATS -> {
                            val dateText = remember(session.timestamp) {
                                try {
                                    SimpleDateFormat("d MMM yyyy · HH:mm", Locale.getDefault())
                                        .format(Date(session.timestamp))
                                } catch (_: Exception) {
                                    "—"
                                }
                            }
                            SpaceSection(
                                "Capture",
                                listOf(
                                    "Type" to (metadata?.scanType?.displayName ?: "Space"),
                                    "Date" to dateText,
                                    "Duration" to SpaceMetadata.formatDuration(durationMs),
                                    "Capture coverage" to "$coverage%",
                                    "Depth confidence" to "$depthConfidence%",
                                    "Confidence grade" to confidence.label,
                                    "Rooms" to "${layout?.rooms?.size ?: metadata?.roomCount ?: 0}",
                                    "Openings" to "${layout?.doorways?.size ?: metadata?.doorwayCount ?: 0}"
                                )
                            )
                            SpaceSection(
                                "Reconstruction",
                                listOfNotNull(
                                    "Frames captured" to "${metadata?.frameCount ?: session.frameCount}",
                                    "Depth frames fused" to "${metadata?.geometryFrames ?: 0}",
                                    "Photo views baked" to "${metadata?.colorViews ?: 0}",
                                    "Triangles" to "%,d".format(Locale.US, mesh.triangleCount),
                                    "Vertices" to "%,d".format(Locale.US, mesh.vertexCount),
                                    "Photo texture atlas" to if (metadata?.hasTextureAtlas == true || atlas != null) "Yes" else "No",
                                    "Textured GLB" to if (metadata?.hasTexturedGlb == true) "Yes" else "No",
                                    "Textured OBJ" to if (metadata?.hasTexturedObj == true) "Yes" else "No",
                                    "Ceiling detected" to if (layout?.hasCeiling == true) "Yes" else "No"
                                )
                            )
                            val fileLines = listOfNotNull(
                                fileSizeLine(dir, SpaceReconstructor.GLB_FILENAME),
                                fileSizeLine(dir, SpaceReconstructor.PLY_FILENAME),
                                fileSizeLine(dir, SpaceReconstructor.OBJ_FILENAME),
                                fileSizeLine(dir, SpaceReconstructor.MTL_FILENAME),
                                fileSizeLine(dir, SpaceReconstructor.TEXTURE_FILENAME),
                                fileSizeLine(dir, SpaceLayout.SVG_FILENAME),
                                fileSizeLine(dir, SpaceLayout.FILENAME),
                                fileSizeLine(dir, SpaceMetadata.FILENAME),
                                fileSizeLine(dir, SpaceMeasurementsStore.FILENAME)
                            )
                            if (fileLines.isNotEmpty()) {
                                Text(
                                    "SAVED FILES",
                                    color = Fog,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 1.3.sp
                                )
                                Spacer(Modifier.height(6.dp))
                                fileLines.forEach { line ->
                                    Text(line, color = Mist, fontSize = 10.sp, modifier = Modifier.padding(vertical = 1.dp))
                                }
                                Spacer(Modifier.height(8.dp))
                            }
                            Text(
                                "${confidence.label}: ${confidence.detail}. Space measurements are on-device depth estimates, not survey measurements.",
                                color = Fog,
                                fontSize = 10.sp,
                                lineHeight = 14.sp
                            )
                        }

                        SPACE_TAB_EXPORT -> {
                            val glb = File(dir, SpaceReconstructor.GLB_FILENAME)
                            val ply = File(dir, SpaceReconstructor.PLY_FILENAME)
                            val obj = File(dir, SpaceReconstructor.OBJ_FILENAME)
                            val svg = File(dir, SpaceLayout.SVG_FILENAME)
                            val glbReady = glb.isFile
                            val plyReady = ply.isFile
                            val objReady = obj.isFile
                            val svgReady = svg.isFile
                            var bundleBusy by remember { mutableStateOf(false) }

                            Text(
                                "Textured 3D exports reopen in Blender, 3D viewers and other scan apps. The OBJ bundle is a zip with the OBJ, MTL and atlas JPEG.",
                                color = Fog,
                                fontSize = 10.sp,
                                lineHeight = 14.sp
                            )
                            Spacer(Modifier.height(10.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                SpaceActionButton("Save GLB", Mint, OnMint, glbReady, Modifier.weight(1f)) {
                                    val ok = MeshExporter.exportFileToDownloads(context, glb, session.title)
                                    Toast.makeText(
                                        context,
                                        if (ok) "Saved ${session.title}.glb to Downloads/Splatter3D" else "Failed to save GLB",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                                SpaceActionButton("Share GLB", Periwinkle, Ink, glbReady, Modifier.weight(1f)) {
                                    MeshExporter.shareFile(context, glb, session.title)
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                SpaceActionButton(
                                    if (bundleBusy) "Building…" else "Save OBJ zip",
                                    Mint, OnMint, objReady && !bundleBusy, Modifier.weight(1f)
                                ) {
                                    bundleBusy = true
                                    scope.launch {
                                        val zip = File(context.cacheDir, "space_obj_${session.id}.zip")
                                        val ok = MeshExporter.writeObjBundle(dir, zip)
                                        if (ok) {
                                            val saved = withContext(Dispatchers.IO) {
                                                MeshExporter.exportFileToDownloads(context, zip, session.title)
                                            }
                                            Toast.makeText(
                                                context,
                                                if (saved) "Saved OBJ bundle to Downloads/Splatter3D" else "Failed to save OBJ bundle",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        } else {
                                            Toast.makeText(context, "Could not build the OBJ bundle", Toast.LENGTH_SHORT).show()
                                        }
                                        bundleBusy = false
                                    }
                                }
                                SpaceActionButton(
                                    "Share OBJ zip",
                                    Periwinkle, Ink, objReady && !bundleBusy, Modifier.weight(1f)
                                ) {
                                    bundleBusy = true
                                    scope.launch {
                                        val zip = File(context.cacheDir, "space_obj_${session.id}.zip")
                                        val ok = MeshExporter.writeObjBundle(dir, zip)
                                        if (ok) MeshExporter.shareFile(context, zip, "${session.title}_space")
                                        else Toast.makeText(context, "Could not build the OBJ bundle", Toast.LENGTH_SHORT).show()
                                        bundleBusy = false
                                    }
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                SpaceActionButton("Save PLY", Amber, Ink, plyReady, Modifier.weight(1f)) {
                                    val ok = MeshExporter.exportFileToDownloads(context, ply, session.title)
                                    Toast.makeText(
                                        context,
                                        if (ok) "Saved ${ply.name} to Downloads/Splatter3D" else "Failed to save PLY",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                                SpaceActionButton("Save plan SVG", Periwinkle, Ink, svgReady, Modifier.weight(1f)) {
                                    val ok = RoomPlanExporter.saveSvgToDownloads(context, svg, "${session.title}_space")
                                    Toast.makeText(
                                        context,
                                        if (ok) "Saved plan SVG to Downloads/Splatter3D" else "Failed to save plan SVG",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                SpaceActionButton("Share plan SVG", Snow.copy(alpha = 0.10f), Snow, svgReady, Modifier.weight(1f)) {
                                    RoomPlanExporter.shareSvg(context, svg, "${session.title}_space")
                                }
                                Spacer(Modifier.weight(1f))
                            }
                            if (!glbReady || !objReady || !svgReady) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    "Some export formats are not available for this capture. The scan was saved without them.",
                                    color = Fog,
                                    fontSize = 10.sp,
                                    lineHeight = 14.sp
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SpacePlanCanvas(layout: SpaceLayout, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val bounds = layout.bounds() ?: return@Canvas
        val pad = 0.6f
        val worldW = bounds.width + pad * 2f
        val worldD = bounds.depth + pad * 2f
        val scale = min(size.width / worldW, size.height / worldD).coerceAtLeast(1f)
        val midX = (bounds.minX + bounds.maxX) * 0.5f
        val midZ = (bounds.minZ + bounds.maxZ) * 0.5f

        fun project(x: Float, z: Float): Offset = Offset(
            size.width * 0.5f + (x - midX) * scale,
            size.height * 0.5f + (z - midZ) * scale
        )

        // 1 m grid.
        val gridColor = Color.White.copy(alpha = 0.07f)
        var gx = floor(bounds.minX.toDouble()).toFloat()
        while (gx <= ceil(bounds.maxX.toDouble()).toFloat()) {
            drawLine(gridColor, project(gx, bounds.minZ), project(gx, bounds.maxZ), strokeWidth = 1f)
            gx += 1f
        }
        var gz = floor(bounds.minZ.toDouble()).toFloat()
        while (gz <= ceil(bounds.maxZ.toDouble()).toFloat()) {
            drawLine(gridColor, project(bounds.minX, gz), project(bounds.maxX, gz), strokeWidth = 1f)
            gz += 1f
        }

        val fills = listOf(
            Color(0xFF6EE7B7), Color(0xFF93B4FF), Color(0xFFFBBF77),
            Color(0xFFC4A1FF), Color(0xFF7DD3FC), Color(0xFFFDA4AF)
        )
        for ((index, room) in layout.rooms.withIndex()) {
            if (room.outline.size < 3) continue
            val path = Path()
            room.outline.forEachIndexed { i, p ->
                val s = project(p.x, p.z)
                if (i == 0) path.moveTo(s.x, s.y) else path.lineTo(s.x, s.y)
            }
            path.close()
            drawPath(path, color = fills[index % fills.size].copy(alpha = 0.26f))
            drawPath(
                path,
                color = Snow.copy(alpha = 0.9f),
                style = Stroke(width = 2.dp.toPx(), join = StrokeJoin.Round)
            )
        }

        // Doorway / opening markers.
        for (door in layout.doorways) {
            val c = project(door.x, door.z)
            drawCircle(Amber, radius = 5.dp.toPx(), center = c)
            drawCircle(Ink, radius = 2.dp.toPx(), center = c)
        }

        // Labels.
        val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = 12.sp.toPx()
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#B8C2D4")
            textSize = 10.sp.toPx()
            textAlign = Paint.Align.CENTER
        }
        for ((index, room) in layout.rooms.withIndex()) {
            if (room.outline.size < 3) continue
            val c = project(room.centerX, room.centerZ)
            val name = room.name.ifBlank { "Room ${index + 1}" }
            drawContext.canvas.nativeCanvas.drawText(name, c.x, c.y - 2.dp.toPx(), namePaint)
            drawContext.canvas.nativeCanvas.drawText(
                String.format(Locale.US, "%.1f m²", room.areaM2),
                c.x,
                c.y + 11.dp.toPx(),
                subPaint
            )
        }
    }
}
