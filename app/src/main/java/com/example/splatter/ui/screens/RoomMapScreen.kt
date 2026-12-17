package com.example.splatter.ui.screens

import android.graphics.Paint
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.splatter.model.ScanSession
import com.example.splatter.model.SplatPoint
import com.example.splatter.processor.MeshExporter
import com.example.splatter.processor.mesh.TriangleMesh
import com.example.splatter.processor.room.RoomPlan
import com.example.splatter.processor.room.Vec2
import com.example.splatter.ui.theme.Amber
import com.example.splatter.ui.theme.Fog
import com.example.splatter.ui.theme.Ink
import com.example.splatter.ui.theme.InkContainer
import com.example.splatter.ui.theme.InkElevated
import com.example.splatter.ui.theme.InkHairline
import com.example.splatter.ui.theme.Mint
import com.example.splatter.ui.theme.Mist
import com.example.splatter.ui.theme.OnMint
import com.example.splatter.ui.theme.Periwinkle
import com.example.splatter.ui.theme.Snow
import com.example.splatter.ui.viewer.MeshView
import com.example.splatter.util.RoomPlanExporter
import java.io.File
import java.util.Locale
import kotlin.math.min

private enum class RoomViewMode { PLAN, ROOM_3D, POINT_CLOUD }

/** Larger dots for the dense photo-coloured room view so it reads as a solid dollhouse. */
private const val DENSE_DOT_SIZE = 6.0f

/**
 * Room Map: interactive 2D floor plan, photo-textured 3D dollhouse of the
 * room, and a LiDAR-style coloured point-cloud view. Includes area,
 * dimensions, ceiling height, wall count and plan/model exports.
 */
@Composable
fun RoomMapScreen(
    session: ScanSession,
    plan: RoomPlan,
    mesh: TriangleMesh?,
    photoTextured: Boolean,
    points: List<SplatPoint>,
    onBackClicked: () -> Unit
) {
    val context = LocalContext.current
    val hasPhotoRoom = mesh != null && photoTextured
    var viewMode by remember(session.id) { mutableStateOf(RoomViewMode.PLAN) }
    var autoRotate by remember(session.id) { mutableStateOf(false) }
    var dotSize by remember(session.id) { mutableFloatStateOf(4.5f) }
    var zoom by remember(session.id) { mutableFloatStateOf(1f) }
    var pan by remember(session.id) { mutableStateOf(Offset.Zero) }
    var meshViewRef by remember(session.id) { mutableStateOf<MeshView?>(null) }

    // Dense photo-coloured cloud for the dollhouse view, built from the
    // cleaned RGB-D capture points (the photo mesh vertices are the fallback
    // when no points were saved). Keep only points around the measured room:
    // this removes stray depth fragments, the hallway seen through an open
    // door and the ceiling, so the room reads as an open-top dollhouse.
    val roomCloud = remember(session.id, mesh, photoTextured, points, plan) {
        val b = plan.bounds()
        val margin = 0.25f
        val yMin = plan.floorY - 0.15f
        val yMax = plan.floorY + plan.heightM - 0.15f
        val loops = plan.floorLoops
        fun keep(x: Float, y: Float, z: Float): Boolean {
            if (b != null) {
                if (x < b.minX - margin || x > b.maxX + margin ||
                    z < b.minZ - margin || z > b.maxZ + margin ||
                    y < yMin || y > yMax
                ) return false
                if (loops.isNotEmpty() && !pointInOrNearLoops(loops, x, z, margin)) return false
            }
            return true
        }
        val meshPos = mesh?.positions
        val meshCol = mesh?.colors
        val meshN = mesh?.vertexCount ?: 0
        if (points.isNotEmpty()) {
            val outPos = FloatArray(points.size * 3)
            val outCol = FloatArray(points.size * 3)
            var k = 0
            for (p in points) {
                if (keep(p.x, p.y, p.z)) {
                    outPos[k] = p.x; outPos[k + 1] = p.y; outPos[k + 2] = p.z
                    outCol[k] = p.r.coerceIn(0f, 1f)
                    outCol[k + 1] = p.g.coerceIn(0f, 1f)
                    outCol[k + 2] = p.b.coerceIn(0f, 1f)
                    k += 3
                }
            }
            RoomCloud(outPos, outCol, k / 3)
        } else if (hasPhotoRoom && meshPos != null && meshCol != null &&
            meshN > 0 && meshPos.size >= meshN * 3 && meshCol.size >= meshN * 3
        ) {
            val outPos = FloatArray(meshN * 3)
            val outCol = FloatArray(meshN * 3)
            var k = 0
            var i = 0
            while (i < meshN) {
                val p = i * 3
                val x = meshPos[p]; val y = meshPos[p + 1]; val z = meshPos[p + 2]
                if (keep(x, y, z)) {
                    outPos[k] = x; outPos[k + 1] = y; outPos[k + 2] = z
                    outCol[k] = meshCol[p].coerceIn(0f, 1f)
                    outCol[k + 1] = meshCol[p + 1].coerceIn(0f, 1f)
                    outCol[k + 2] = meshCol[p + 2].coerceIn(0f, 1f)
                    k += 3
                }
                i++
            }
            RoomCloud(outPos, outCol, k / 3)
        } else {
            RoomCloud(FloatArray(0), FloatArray(0), 0)
        }
    }
    val denseCloud = hasPhotoRoom && roomCloud.count > 0
    // The LiDAR tab shows a sparser sample so the dots read as individual
    // laser points, while 3D Room keeps the full dense photo cloud.
    val lidarCloud = remember(roomCloud) {
        if (roomCloud.count > 450_000) {
            val n = (roomCloud.count + 2) / 3
            val pos = FloatArray(n * 3)
            val col = FloatArray(n * 3)
            var k = 0
            var i = 0
            while (i < roomCloud.count) {
                val p = i * 3
                pos[k] = roomCloud.positions[p]
                pos[k + 1] = roomCloud.positions[p + 1]
                pos[k + 2] = roomCloud.positions[p + 2]
                col[k] = roomCloud.colors[p]
                col[k + 1] = roomCloud.colors[p + 1]
                col[k + 2] = roomCloud.colors[p + 2]
                k += 3
                i += 3
            }
            RoomCloud(pos, col, k / 3)
        } else {
            roomCloud
        }
    }

    LaunchedEffect(viewMode, mesh, roomCloud, lidarCloud, denseCloud) {
        val view = meshViewRef ?: return@LaunchedEffect
        when (viewMode) {
            RoomViewMode.POINT_CLOUD -> {
                view.setPointCloud(lidarCloud.positions, lidarCloud.colors, lidarCloud.count, reframe = false)
                view.setPointSize(dotSize)
            }
            RoomViewMode.ROOM_3D -> when {
                denseCloud -> {
                    view.setPointCloud(roomCloud.positions, roomCloud.colors, roomCloud.count, reframe = false)
                    view.setPointSize(DENSE_DOT_SIZE)
                }
                mesh != null -> view.setMesh(mesh, reframe = false)
            }
            RoomViewMode.PLAN -> Unit
        }
    }

    val svgFile = remember(session.id) { File(session.datasetDirPath, RoomPlan.SVG_FILENAME) }
    val glbFile = remember(session.id) { File(session.datasetDirPath, MeshExporter.MESH_GLB_FILENAME) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Ink)
    ) {
        // ---- Header ----
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 16.dp, top = 30.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = InkElevated),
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
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = session.title,
                    color = Snow,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = session.processingNote ?: "Measured room map",
                    color = Fog,
                    fontSize = 10.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Box(
                modifier = Modifier
                    .background(InkContainer, RoundedCornerShape(10.dp))
                    .padding(horizontal = 9.dp, vertical = 5.dp)
            ) {
                Text("🗺 ROOM MAP", color = Periwinkle, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }
        }

        // ---- Plan / 3D room / point cloud toggle ----
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SegmentButton("▱ 2D Plan", viewMode == RoomViewMode.PLAN, Modifier.weight(1f)) {
                viewMode = RoomViewMode.PLAN
            }
            SegmentButton(
                label = "◈ 3D Room",
                selected = viewMode == RoomViewMode.ROOM_3D,
                modifier = Modifier.weight(1f),
                enabled = mesh != null
            ) {
                if (mesh != null) viewMode = RoomViewMode.ROOM_3D
            }
            SegmentButton(
                label = "⁙ Point Cloud",
                selected = viewMode == RoomViewMode.POINT_CLOUD,
                modifier = Modifier.weight(1f),
                enabled = lidarCloud.count > 0
            ) {
                if (lidarCloud.count > 0) viewMode = RoomViewMode.POINT_CLOUD
            }
        }

        // ---- Viewer ----
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .background(InkContainer, RoundedCornerShape(18.dp))
                .border(1.dp, InkHairline, RoundedCornerShape(18.dp))
        ) {
            if (viewMode != RoomViewMode.PLAN) {
                AndroidView(
                    factory = { ctx ->
                        MeshView(ctx).also { view ->
                            meshViewRef = view
                            view.setDollhouseFraming()
                            when {
                                viewMode == RoomViewMode.POINT_CLOUD -> {
                                    view.setPointCloud(lidarCloud.positions, lidarCloud.colors, lidarCloud.count, reframe = true)
                                    view.setPointSize(dotSize)
                                }
                                viewMode == RoomViewMode.ROOM_3D && denseCloud -> {
                                    view.setPointCloud(roomCloud.positions, roomCloud.colors, roomCloud.count, reframe = true)
                                    view.setPointSize(DENSE_DOT_SIZE)
                                }
                                mesh != null -> {
                                    view.setMesh(mesh, reframe = true)
                                    view.setPointSize(dotSize)
                                }
                            }
                            view.setAutoRotate(autoRotate)
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (viewMode == RoomViewMode.POINT_CLOUD) {
                        MiniChip("Dots −") {
                            dotSize = (dotSize - 1f).coerceAtLeast(2f)
                            meshViewRef?.setPointSize(dotSize)
                        }
                        MiniChip("Dots +") {
                            dotSize = (dotSize + 1f).coerceAtMost(12f)
                            meshViewRef?.setPointSize(dotSize)
                        }
                    }
                    MiniChip(if (autoRotate) "⏸ Pause" else "⟳ Spin") {
                        autoRotate = !autoRotate
                        meshViewRef?.setAutoRotate(autoRotate)
                    }
                    MiniChip("⟲ Reset") {
                        autoRotate = false
                        meshViewRef?.setAutoRotate(false)
                        meshViewRef?.resetCamera()
                    }
                }
                Text(
                    text = when {
                        viewMode == RoomViewMode.POINT_CLOUD ->
                            "LiDAR dots · drag to orbit · pinch to zoom"
                        hasPhotoRoom ->
                            "Photo-coloured room · drag to orbit · pinch to zoom"
                        else ->
                            "Measured room shell (photo mesh unavailable) · drag to orbit · pinch to zoom"
                    },
                    color = Snow.copy(alpha = 0.72f),
                    fontSize = 10.sp,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(12.dp)
                )
            } else {
                PlanCanvas(
                    plan = plan,
                    zoom = zoom,
                    pan = pan,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(session.id) {
                            detectTransformGestures { centroid, panChange, zoomChange, _ ->
                                val newZoom = (zoom * zoomChange).coerceIn(0.6f, 4.5f)
                                val rel = centroid - Offset(size.width * 0.5f, size.height * 0.5f)
                                // Zoom around the pinch centre so the plan does
                                // not slide away while pinching, then follow the drag.
                                pan = (pan - rel) * (newZoom / zoom) + rel + panChange
                                zoom = newZoom
                            }
                        }
                )
                Text(
                    "Drag to pan · pinch to zoom",
                    color = Fog,
                    fontSize = 10.sp,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(12.dp)
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                ) {
                    MiniChip("⟲ Fit") {
                        zoom = 1f
                        pan = Offset.Zero
                    }
                }
            }
        }

        // ---- Measurements ----
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StatTile("AREA", "%.1f m²".format(Locale.US, plan.floorAreaM2), Modifier.weight(1f))
            StatTile("SIZE", "%.2f × %.2f m".format(Locale.US, plan.widthM, plan.depthM), Modifier.weight(1.3f))
            StatTile("CEILING", "%.2f m".format(Locale.US, plan.heightM), Modifier.weight(1f))
            StatTile("WALLS", "${plan.walls.size}", Modifier.weight(0.75f))
        }

        // ---- Source + accuracy note ----
        val sourceLine = buildString {
            append(
                when {
                    hasPhotoRoom -> "Photo-coloured 3D room"
                    mesh != null -> "Measured 3D room shell (no photo mesh)"
                    else -> "Measured 2D floor plan only"
                }
            )
            append("  ·  ${session.frameCount} frames  ·  ${roomCloud.count} point-cloud dots")
            append(if (plan.usedPointFallback) "  ·  floor from depth" else "  ·  ${plan.wallPlaneCount} ARCore wall planes")
            if (plan.totalWallLengthM > 0f) append("  ·  wall length %.1f m".format(Locale.US, plan.totalWallLengthM))
        }
        Text(
            text = sourceLine,
            color = Mist,
            fontSize = 10.sp,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)
        )

        // ---- Export actions ----
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ActionTile(
                    label = "Save 3D GLB",
                    accent = Amber,
                    modifier = Modifier.weight(1f),
                    enabled = glbFile.exists()
                ) {
                    if (glbFile.exists()) {
                        val ok = MeshExporter.exportFileToDownloads(context, glbFile, session.title)
                        Toast.makeText(
                            context,
                            if (ok) "Saved 3D room to Downloads/Splatter3D" else "Could not save GLB",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(context, "3D room file not found", Toast.LENGTH_SHORT).show()
                    }
                }
                ActionTile(
                    label = "Share 3D GLB",
                    accent = Mint,
                    modifier = Modifier.weight(1f),
                    enabled = glbFile.exists()
                ) {
                    if (glbFile.exists()) MeshExporter.shareFile(context, glbFile, session.title)
                    else Toast.makeText(context, "3D room file not found", Toast.LENGTH_SHORT).show()
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ActionTile(
                    label = "Save Plan SVG",
                    accent = Periwinkle,
                    modifier = Modifier.weight(1f),
                    enabled = svgFile.exists()
                ) {
                    val ok = RoomPlanExporter.saveSvgToDownloads(context, svgFile, session.title)
                    Toast.makeText(
                        context,
                        if (ok) "Saved floor plan to Downloads/Splatter3D" else "Could not save floor plan",
                        Toast.LENGTH_LONG
                    ).show()
                }
                ActionTile(
                    label = "Share Plan SVG",
                    accent = Periwinkle,
                    modifier = Modifier.weight(1f),
                    enabled = svgFile.exists()
                ) {
                    RoomPlanExporter.shareSvg(context, svgFile, session.title)
                }
            }
        }

        Text(
            text = if (hasPhotoRoom) {
                "Photo-coloured 3D room built on-device from the captured depth and photos. " +
                    "Check key dimensions on site before cutting or drilling."
            } else {
                "Measured room shell from ARCore planes; the photo mesh could not be built from the captured frames. " +
                    "Rescan slowly around the room to capture furniture and wall colours. " +
                    "Check key dimensions on site before cutting or drilling."
            },
            color = Mist,
            fontSize = 9.sp,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 9.dp)
        )
    }
}

@Composable
private fun SegmentButton(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .background(
                if (selected) Mint else InkElevated,
                RoundedCornerShape(12.dp)
            )
            .border(
                1.dp,
                if (selected) Mint else InkHairline,
                RoundedCornerShape(12.dp)
            )
            .clickable(enabled = enabled) { onClick() }
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = when {
                !enabled -> Mist
                selected -> OnMint
                else -> Snow
            },
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun MiniChip(label: String, onClick: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = Ink.copy(alpha = 0.82f)),
        shape = RoundedCornerShape(10.dp),
        onClick = onClick
    ) {
        Text(
            label,
            color = Snow,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun StatTile(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .background(InkElevated, RoundedCornerShape(12.dp))
            .border(1.dp, InkHairline, RoundedCornerShape(12.dp))
            .padding(horizontal = 9.dp, vertical = 8.dp)
    ) {
        Text(label, color = Fog, fontSize = 8.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp)
        Spacer(Modifier.height(2.dp))
        Text(value, color = Snow, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
private fun ActionTile(
    label: String,
    accent: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(
            containerColor = accent,
            contentColor = if (accent == Mint) OnMint else Ink,
            disabledContainerColor = InkContainer,
            disabledContentColor = Mist
        ),
        shape = RoundedCornerShape(12.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 9.dp),
        modifier = modifier.height(42.dp)
    ) {
        Text(label, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
private fun PlanCanvas(
    plan: RoomPlan,
    zoom: Float,
    pan: Offset,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val bounds = plan.bounds() ?: return@Canvas
        val padM = 0.9f
        val worldW = bounds.width + padM * 2f
        val worldD = bounds.depth + padM * 2f
        val baseScale = min(size.width / worldW, size.height / worldD).coerceAtLeast(1f)
        val scale = baseScale * zoom
        val midX = (bounds.minX + bounds.maxX) * 0.5f
        val midZ = (bounds.minZ + bounds.maxZ) * 0.5f
        val cx = size.width * 0.5f + pan.x
        val cy = size.height * 0.5f + pan.y

        fun project(x: Float, z: Float): Offset =
            Offset(cx + (x - midX) * scale, cy + (z - midZ) * scale)

        // 1 m grid aligned to whole metres.
        val gridColor = Color.White.copy(alpha = 0.06f)
        var gx = kotlin.math.floor(bounds.minX.toDouble()).toFloat() - 1f
        while (gx <= bounds.maxX + 1f) {
            val a = project(gx, bounds.minZ - 1f)
            val b = project(gx, bounds.maxZ + 1f)
            drawLine(gridColor, a, b, strokeWidth = 1f)
            gx += 1f
        }
        var gz = kotlin.math.floor(bounds.minZ.toDouble()).toFloat() - 1f
        while (gz <= bounds.maxZ + 1f) {
            val a = project(bounds.minX - 1f, gz)
            val b = project(bounds.maxX + 1f, gz)
            drawLine(gridColor, a, b, strokeWidth = 1f)
            gz += 1f
        }

        // Floor polygons.
        for ((index, loop) in plan.floorLoops.withIndex()) {
            if (loop.size < 3) continue
            val path = Path()
            loop.forEachIndexed { i, p ->
                val s = project(p.x, p.z)
                if (i == 0) path.moveTo(s.x, s.y) else path.lineTo(s.x, s.y)
            }
            path.close()
            drawPath(path, color = Mint.copy(alpha = if (index == 0) 0.20f else 0.12f))
            drawPath(
                path = path,
                color = Snow,
                style = Stroke(width = 2.5.dp.toPx(), join = StrokeJoin.Round)
            )
        }

        // Wall plane lines (periwinkle) over the outline.
        for (wall in plan.walls) {
            if (!wall.fromPlane) continue
            val a = project(wall.x1, wall.z1)
            val b = project(wall.x2, wall.z2)
            drawLine(
                color = Periwinkle,
                start = a,
                end = b,
                strokeWidth = 4.5.dp.toPx(),
                cap = StrokeCap.Round
            )
        }

        // Dimension labels.
        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#C9D1E0")
            textSize = 13.sp.toPx()
            textAlign = Paint.Align.CENTER
        }
        val pLeft = project(bounds.minX, bounds.maxZ)
        val pRight = project(bounds.maxX, bounds.maxZ)
        val dimLineY = (pLeft.y + 20.dp.toPx()).coerceAtMost(size.height - 22.dp.toPx())
        drawLine(
            Fog.copy(alpha = 0.6f),
            Offset(pLeft.x, dimLineY),
            Offset(pRight.x, dimLineY),
            strokeWidth = 1.dp.toPx()
        )
        drawContext.canvas.nativeCanvas.drawText(
            "%.2f m".format(Locale.US, plan.widthM),
            (pLeft.x + pRight.x) * 0.5f,
            (dimLineY + 16.dp.toPx()).coerceAtMost(size.height - 4.dp.toPx()),
            labelPaint
        )
        val pTop = project(bounds.maxX, bounds.minZ)
        val pBottom = project(bounds.maxX, bounds.maxZ)
        val sideX = (pBottom.x + 26.dp.toPx()).coerceAtMost(size.width - 62.dp.toPx())
        drawLine(
            Fog.copy(alpha = 0.6f),
            Offset(sideX, pTop.y),
            Offset(sideX, pBottom.y),
            strokeWidth = 1.dp.toPx()
        )
        val depthLabelPaint = Paint(labelPaint).apply {
            textAlign = Paint.Align.LEFT
        }
        drawContext.canvas.nativeCanvas.drawText(
            "%.2f m".format(Locale.US, plan.depthM),
            (sideX + 7.dp.toPx()).coerceAtMost(size.width - 58.dp.toPx()),
            (pTop.y + pBottom.y) * 0.5f + 4.dp.toPx(),
            depthLabelPaint
        )

        // Scale bar (1 m).
        val barStart = Offset(16.dp.toPx(), size.height - 34.dp.toPx())
        val barEnd = Offset(barStart.x + scale, barStart.y)
        drawLine(Snow.copy(alpha = 0.75f), barStart, barEnd, strokeWidth = 2.dp.toPx())
        drawLine(Snow.copy(alpha = 0.75f), Offset(barStart.x, barStart.y - 4.dp.toPx()), Offset(barStart.x, barStart.y + 4.dp.toPx()), strokeWidth = 2.dp.toPx())
        drawLine(Snow.copy(alpha = 0.75f), Offset(barEnd.x, barEnd.y - 4.dp.toPx()), Offset(barEnd.x, barEnd.y + 4.dp.toPx()), strokeWidth = 2.dp.toPx())
        val barPaint = Paint(labelPaint).apply {
            textAlign = Paint.Align.LEFT
            textSize = 10.sp.toPx()
        }
        drawContext.canvas.nativeCanvas.drawText("1 m", barStart.x, barStart.y - 8.dp.toPx(), barPaint)
    }
}

/** Packed xyz positions and rgb colours (0..1) for the Room Map point cloud. */
private class RoomCloud(val positions: FloatArray, val colors: FloatArray, val count: Int)

/** True when (x, z) is inside any floor loop or within [margin] of its outline. */
private fun pointInOrNearLoops(loops: List<List<Vec2>>, x: Float, z: Float, margin: Float): Boolean {
    val marginSq = margin * margin
    for (loop in loops) {
        if (loop.size < 3) continue
        var inside = false
        var j = loop.size - 1
        for (i in loop.indices) {
            val a = loop[i]
            val b = loop[j]
            if ((a.z > z) != (b.z > z) &&
                x < (b.x - a.x) * (z - a.z) / (b.z - a.z + 1e-12f) + a.x
            ) {
                inside = !inside
            }
            if (distToSegmentSq(x, z, a, b) <= marginSq) return true
            j = i
        }
        if (inside) return true
    }
    return false
}

private fun distToSegmentSq(x: Float, z: Float, a: Vec2, b: Vec2): Float {
    val dx = b.x - a.x
    val dz = b.z - a.z
    val lenSq = dx * dx + dz * dz
    if (lenSq < 1e-9f) {
        val px = x - a.x
        val pz = z - a.z
        return px * px + pz * pz
    }
    val t = (((x - a.x) * dx + (z - a.z) * dz) / lenSq).coerceIn(0f, 1f)
    val px = x - (a.x + dx * t)
    val pz = z - (a.z + dz * t)
    return px * px + pz * pz
}
