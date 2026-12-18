package com.example.splatter.ui.screens

import android.opengl.GLSurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.splatter.model.ScanMode
import com.example.splatter.model.ScanQualityState
import com.example.splatter.model.SpaceScanType
import com.example.splatter.processor.panorama.PanoramaCoverage
import com.example.splatter.processor.space.SpaceConfigs
import com.example.splatter.processor.space.SpaceLiveSnapshot
import com.example.splatter.processor.space.SpaceMetadata
import com.example.splatter.ui.theme.Amber
import com.example.splatter.ui.theme.Coral
import com.example.splatter.ui.theme.Fog
import com.example.splatter.ui.theme.InkContainer
import com.example.splatter.ui.theme.Mint
import com.example.splatter.ui.theme.OnMint
import com.example.splatter.ui.theme.Periwinkle
import com.example.splatter.ui.theme.Snow

@Composable
fun ScanScreen(
    selectedMode: ScanMode,
    onModeSelected: (ScanMode) -> Unit,
    isRecording: Boolean,
    frameCount: Int,
    statusText: String,
    scanQuality: ScanQualityState,
    panoramaCoverageCells: Set<Int> = emptySet(),
    panoramaCurrentCell: Int = -1,
    spaceSnapshot: SpaceLiveSnapshot? = null,
    spaceScanType: SpaceScanType = SpaceScanType.SPACE,
    spaceSelectedType: SpaceScanType = SpaceScanType.SPACE,
    spaceDurationMs: Long = 0L,
    onSpaceScanTypeSelected: (SpaceScanType) -> Unit = {},
    spaceOverlayProvider: (() -> android.view.View?)? = null,
    onToggleRecording: () -> Unit,
    onTakeSinglePhoto: () -> Unit,
    onFinishScan: () -> Unit,
    onBackClicked: () -> Unit,
    glSurfaceViewProvider: () -> GLSurfaceView
) {
    Box(modifier = Modifier.fillMaxSize()) {
        // Live AR camera feed fills the viewport.
        AndroidView(
            factory = { glSurfaceViewProvider() },
            modifier = Modifier.fillMaxSize()
        )
        // Live Space reconstruction overlay: projected surface points +
        // top-down coverage/frontier map.
        if (selectedMode == ScanMode.SPACE && spaceOverlayProvider != null) {
            AndroidView(
                factory = { ctx -> spaceOverlayProvider.invoke() ?: android.view.View(ctx) },
                modifier = Modifier.fillMaxSize()
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // ---- Top bar: back + live status ----
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 20.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color.Black.copy(alpha = 0.62f)),
                    shape = CircleShape,
                    onClick = onBackClicked
                ) {
                    Text(
                        text = "← Back",
                        color = Color.White,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp)
                    )
                }

                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (isRecording) Coral.copy(alpha = 0.92f) else Color.Black.copy(alpha = 0.65f)
                    ),
                    shape = CircleShape
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .background(if (isRecording) Color.White else Mint, CircleShape)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = when {
                                isRecording && selectedMode == ScanMode.SPACE ->
                                    "REC · $frameCount · ${SpaceMetadata.formatDuration(spaceDurationMs)}"
                                isRecording -> "REC · $frameCount frames"
                                frameCount > 0 -> "$frameCount CAPTURED"
                                else -> statusText
                            },
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // ---- Bottom control sheet ----
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color.Black.copy(alpha = 0.86f)),
                shape = RoundedCornerShape(24.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (!isRecording && frameCount == 0) {
                        ModePicker(selectedMode = selectedMode, onModeSelected = onModeSelected)
                        if (selectedMode == ScanMode.SPACE) {
                            Spacer(Modifier.height(9.dp))
                            SpaceTypePicker(
                                selectedType = spaceSelectedType,
                                onTypeSelected = onSpaceScanTypeSelected
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color.White.copy(alpha = 0.07f), RoundedCornerShape(12.dp))
                                .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp, vertical = 9.dp)
                        ) {
                            Text(
                                text = if (selectedMode == ScanMode.SPACE) {
                                    "${spaceSelectedType.displayName}: ${spaceSelectedType.detail}"
                                } else selectedMode.description,
                                color = Color.White.copy(alpha = 0.86f),
                                fontSize = 10.sp,
                                lineHeight = 14.sp,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier
                                .background(Mint.copy(alpha = 0.16f), RoundedCornerShape(12.dp))
                                .border(1.dp, Mint.copy(alpha = 0.8f), RoundedCornerShape(12.dp))
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (selectedMode == ScanMode.SPACE) {
                                    "${modeEmoji(selectedMode)} SPACE · ${spaceScanType.shortName.uppercase()} · $frameCount"
                                } else {
                                    "${modeEmoji(selectedMode)} ${selectedMode.displayName.uppercase()} · $frameCount"
                                },
                                color = Mint,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    if (selectedMode == ScanMode.SPACE && (isRecording || frameCount > 0)) {
                        SpaceLiveHud(
                            snapshot = spaceSnapshot,
                            scanType = spaceScanType,
                            quality = scanQuality,
                            isRecording = isRecording,
                            durationMs = spaceDurationMs
                        )
                    } else {
                        // Contextual guidance
                        Text(
                            text = guidanceText(selectedMode, isRecording, frameCount, panoramaCoverageCells),
                            color = Color.White.copy(alpha = 0.9f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            lineHeight = 16.sp
                        )
                    }

                    // Mode-specific live panels
                    if (selectedMode == ScanMode.PANORAMA && (isRecording || frameCount > 0)) {
                        Spacer(Modifier.height(10.dp))
                        PanoramaCoverageMap(
                            coveredCells = panoramaCoverageCells,
                            currentCell = panoramaCurrentCell
                        )
                    }
                    if (selectedMode == ScanMode.ROOM && (isRecording || frameCount > 0 || scanQuality.floorPlaneCount + scanQuality.wallPlaneCount > 0)) {
                        Spacer(Modifier.height(10.dp))
                        RoomScanChecklist(quality = scanQuality)
                    }

                    // Compact live quality strip
                    if (isRecording || frameCount > 0) {
                        Spacer(Modifier.height(10.dp))
                        LiveQualityStrip(selectedMode = selectedMode, quality = scanQuality, frameCount = frameCount)
                    }

                    Spacer(Modifier.height(12.dp))

                    // Controls
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (!isRecording && selectedMode != ScanMode.SPACE) {
                            Button(
                                onClick = onTakeSinglePhoto,
                                colors = ButtonDefaults.buttonColors(containerColor = Mint, contentColor = OnMint),
                                shape = CircleShape,
                                modifier = Modifier.size(66.dp)
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("📸", fontSize = 21.sp)
                                    Text("PHOTO", fontSize = 8.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }

                        Button(
                            onClick = onToggleRecording,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isRecording) Coral else Snow,
                                contentColor = if (isRecording) Color.White else Color.Black
                            ),
                            shape = CircleShape,
                            modifier = Modifier.size(70.dp)
                        ) {
                            Text(
                                text = if (isRecording) "STOP" else "REC",
                                color = if (isRecording) Color.White else Color.Black,
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp
                            )
                        }

                        if (frameCount > 0 && !isRecording) {
                            Button(
                                onClick = onFinishScan,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Periwinkle,
                                    contentColor = Color(0xFF10121A)
                                ),
                                shape = CircleShape,
                                modifier = Modifier.size(66.dp)
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("✓", color = Color(0xFF10121A), fontWeight = FontWeight.Bold, fontSize = 19.sp)
                                    Text("DONE", color = Color(0xFF10121A), fontWeight = FontWeight.Bold, fontSize = 9.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun guidanceText(
    mode: ScanMode,
    isRecording: Boolean,
    frameCount: Int,
    covered: Set<Int>
): String = when {
    mode == ScanMode.SPACE && isRecording ->
        "Walk slowly. Sweep walls at eye level, tilt down for the floor and up for the ceiling. Watch the map to fill gaps."
    mode == ScanMode.SPACE ->
        "Pick a scan type, tap REC, then walk slowly through the space. Splatter builds a textured 3D environment as you move."
    mode == ScanMode.PANORAMA && isRecording -> PanoramaCoverage.guidance(covered)
    mode == ScanMode.PANORAMA ->
        "Stand in one spot. Tap REC and turn slowly through a full circle. Hold the phone level for the ring, then tilt up and down for the poles."
    mode == ScanMode.ROOM && isRecording ->
        "Walk slowly around the room. Point at the sink, toilet, furniture, floor and walls. Hold each view for a moment so the photo texture sticks."
    mode == ScanMode.ROOM ->
        "Stand near a corner, tap REC, then walk the room slowly. Splatter builds a photo-textured 3D room, a LiDAR point-cloud view and a measured floor plan."
    mode == ScanMode.PHOTO_SFM && isRecording ->
        "Orbit slowly with 60%+ overlap. The camera path comes from the photos alone."
    mode == ScanMode.PHOTO_SFM ->
        "For shiny, dark or thin objects. Tap PHOTO for 8–30 overlapping shots from different angles, or tap REC."
    mode == ScanMode.PHOTO && isRecording ->
        "Orbit slowly around the subject. Keep every part in view from several sides."
    mode == ScanMode.PHOTO ->
        "Orbit the object and snap photos or tap REC. Builds a clean textured mesh."
    isRecording -> "Move slowly around the subject. Tap STOP when done."
    frameCount > 0 -> "Snap more photos from different angles, then tap DONE."
    else -> "Point at the object, then snap photos or tap REC."
}

@Composable
private fun ModePicker(selectedMode: ScanMode, onModeSelected: (ScanMode) -> Unit) {
    Text(
        text = "CAPTURE MODE",
        color = Color.White.copy(alpha = 0.55f),
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.2.sp,
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(8.dp))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        for (mode in ScanMode.liveModes) {
            ModeChip(
                mode = mode,
                selected = mode == selectedMode,
                onClick = { onModeSelected(mode) }
            )
        }
    }
}

@Composable
private fun ModeChip(mode: ScanMode, selected: Boolean, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .width(106.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) Mint else InkContainer)
            .border(
                1.dp,
                if (selected) Mint else Color.White.copy(alpha = 0.10f),
                RoundedCornerShape(14.dp)
            )
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 9.dp)
    ) {
        Text(
            text = "${modeEmoji(mode)} ${shortName(mode)}",
            color = if (selected) OnMint else Snow,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = modeHint(mode),
            color = if (selected) OnMint.copy(alpha = 0.72f) else Fog,
            fontSize = 9.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun LiveQualityStrip(selectedMode: ScanMode, quality: ScanQualityState, frameCount: Int) {
    val trackingColor = if (quality.tracking == "Good") Mint else Amber
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.White.copy(alpha = 0.06f), RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("● ${quality.tracking}", color = trackingColor, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Text(
                text = when (selectedMode) {
                    ScanMode.PANORAMA -> "Auto-saves every 4° turn"
                    ScanMode.SPACE ->
                        "ARCore Depth ${quality.depthCoveragePercent}% · ${"%.1f".format(quality.distanceMeters)} m"
                    ScanMode.OBJECT, ScanMode.ROOM, ScanMode.PHOTO ->
                        "Depth ${quality.depthCoveragePercent}% · ${"%.1f".format(quality.distanceMeters)} m"
                    else -> "Depth-free · 60%+ overlap"
                },
                color = Snow,
                fontSize = 11.sp
            )
        }
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Motion: ${quality.motion}", color = Fog, fontSize = 10.sp)
            Text("Frames: $frameCount", color = Fog, fontSize = 10.sp)
        }
        if (quality.warnings.isNotEmpty()) {
            Spacer(Modifier.height(5.dp))
            Text(
                text = quality.warnings.joinToString(" • "),
                color = Amber,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun RoomScanChecklist(quality: ScanQualityState) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Periwinkle.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
            .border(1.dp, Periwinkle.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Text(
            text = "ROOM CHECK",
            color = Periwinkle,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp
        )
        Spacer(Modifier.height(5.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CheckBadge(
                label = "Floor",
                value = if (quality.floorPlaneCount > 0) "✓ found" else "needed",
                ok = quality.floorPlaneCount > 0,
                modifier = Modifier.weight(1f)
            )
            CheckBadge(
                label = "Walls",
                value = if (quality.wallPlaneCount > 0) "✓ ${quality.wallPlaneCount}" else "needed",
                ok = quality.wallPlaneCount > 0,
                modifier = Modifier.weight(1f)
            )
            CheckBadge(
                label = "Ceiling",
                value = if (quality.ceilingPlaneCount > 0) "✓ found" else "optional",
                ok = quality.ceilingPlaneCount > 0,
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(Modifier.height(5.dp))
        Text(
            text = "Point at the sink, toilet and furniture so the 3D room shows them with real colours.",
            color = Color.White.copy(alpha = 0.72f),
            fontSize = 9.sp
        )
    }
}

@Composable
private fun CheckBadge(label: String, value: String, ok: Boolean, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .background(Color.White.copy(alpha = 0.06f), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp)
    ) {
        Text(label, color = Color.White.copy(alpha = 0.65f), fontSize = 9.sp)
        Text(value, color = if (ok) Mint else Amber, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
private fun PanoramaCoverageMap(coveredCells: Set<Int>, currentCell: Int) {
    val columns = PanoramaCoverage.COLUMNS
    val rows = PanoramaCoverage.ROWS
    val ring = coveredCells.count { it in PanoramaCoverage.RING_CELLS }
    val up = coveredCells.count { it in PanoramaCoverage.UP_CELLS }
    val down = coveredCells.count { it in PanoramaCoverage.DOWN_CELLS }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
            .border(1.dp, Mint.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("360° SWEEP", color = Mint, fontSize = 9.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
            Text("Ring $ring/$columns  ·  Up $up  ·  Down $down", color = Snow, fontSize = 10.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(6.dp))
        val labels = listOf("UP", "TURN", "DOWN")
        for (row in 0 until rows) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(labels[row], color = Fog, fontSize = 8.sp, modifier = Modifier.width(32.dp))
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    for (column in 0 until columns) {
                        val cell = row * columns + column
                        val required = row == 1
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(13.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(
                                    when {
                                        cell == currentCell -> Amber
                                        cell in coveredCells -> Mint
                                        required -> Color.White.copy(alpha = 0.22f)
                                        else -> Color.White.copy(alpha = 0.09f)
                                    }
                                )
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(
            text = "Green = captured · amber = you are here · bright row = required full turn",
            color = Color.White.copy(alpha = 0.75f),
            fontSize = 9.sp
        )
    }
}

private fun modeEmoji(mode: ScanMode): String = when (mode) {
    ScanMode.SPACE -> "🧊"
    ScanMode.OBJECT -> "📦"
    ScanMode.ROOM -> "🏠"
    ScanMode.PHOTO -> "📷"
    ScanMode.PHOTO_SFM -> "🔭"
    ScanMode.PHOTOS -> "🖼"
    ScanMode.VIDEO -> "🎬"
    ScanMode.PANORAMA -> "🌐"
}

private fun shortName(mode: ScanMode): String = when (mode) {
    ScanMode.SPACE -> "Space"
    ScanMode.OBJECT -> "Object"
    ScanMode.ROOM -> "Room Map"
    ScanMode.PHOTO -> "Photo Mesh"
    ScanMode.PHOTO_SFM -> "Photo SfM"
    ScanMode.PHOTOS -> "Photos → 3D"
    ScanMode.VIDEO -> "Video → 3D"
    ScanMode.PANORAMA -> "360 Photo"
}

private fun modeHint(mode: ScanMode): String = when (mode) {
    ScanMode.SPACE -> "live 3D environment"
    ScanMode.OBJECT -> "0.3–2.5 m · splats"
    ScanMode.ROOM -> "photo room + dots"
    ScanMode.PHOTO -> "textured mesh"
    ScanMode.PHOTO_SFM -> "depth-free mesh"
    ScanMode.PHOTOS -> "photos → 3D mesh"
    ScanMode.VIDEO -> "from a clip"
    ScanMode.PANORAMA -> "one spot · 360°"
}

@Composable
private fun SpaceTypePicker(selectedType: SpaceScanType, onTypeSelected: (SpaceScanType) -> Unit) {
    Text(
        text = "SPACE SCAN TYPE",
        color = Color.White.copy(alpha = 0.55f),
        fontSize = 9.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.1.sp,
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(6.dp))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        for (type in SpaceScanType.entries) {
            val selected = type == selectedType
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (selected) Periwinkle else InkContainer)
                    .border(
                        1.dp,
                        if (selected) Periwinkle else Color.White.copy(alpha = 0.10f),
                        RoundedCornerShape(12.dp)
                    )
                    .clickable { onTypeSelected(type) }
                    .padding(horizontal = 11.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${spaceTypeEmoji(type)} ${type.shortName}",
                    color = if (selected) Color(0xFF10121A) else Snow,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
        }
    }
}

private fun spaceTypeEmoji(type: SpaceScanType): String = when (type) {
    SpaceScanType.SPACE -> "🧊"
    SpaceScanType.ROOM -> "🛋"
    SpaceScanType.MULTI_ROOM -> "🚪"
    SpaceScanType.OUTDOOR -> "🌳"
}

@Composable
private fun SpaceLiveHud(
    snapshot: SpaceLiveSnapshot?,
    scanType: SpaceScanType,
    quality: ScanQualityState,
    isRecording: Boolean,
    durationMs: Long
) {
    val snap = snapshot ?: return
    val coverage = snap.coveragePercent.coerceIn(0, 100)
    val tips = spaceGuidanceTips(snap, quality, scanType, isRecording)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.White.copy(alpha = 0.06f), RoundedCornerShape(12.dp))
            .border(1.dp, Mint.copy(alpha = 0.28f), RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "COVERAGE $coverage%",
                color = Mint,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "${SpaceMetadata.formatDuration(durationMs)} · ${snap.currentRoomName}" +
                    if (snap.roomCount > 1) " (${snap.roomCount} rooms)" else "",
                color = Snow,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.height(5.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color.White.copy(alpha = 0.12f))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(coverage / 100f)
                    .height(6.dp)
                    .background(if (coverage >= 70) Mint else Periwinkle)
            )
        }
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            HudStat("FLOOR", if (snap.hasFloor) "${snap.floorCoveredPercent}%" else "—")
            HudStat("WALLS", if (snap.hasWalls) "${snap.wallCoveredPercent}%" else "—")
            if (scanType != SpaceScanType.OUTDOOR) {
                HudStat("CEILING", if (snap.hasCeiling) "${snap.ceilingCoveredPercent}%" else "—")
            }
            HudStat("DEPTH", if (snap.samples > 0) "${quality.depthCoveragePercent}%" else "—")
            HudStat("AREA", if (snap.floorAreaM2 > 0.05f) "%.1f m²".format(snap.floorAreaM2) else "—")
        }
        if (snap.ceilingKnown && scanType != SpaceScanType.OUTDOOR) {
            Spacer(Modifier.height(5.dp))
            Text(
                text = "Height %.2f m · depth confidence %d%% · gaps %d".format(
                    snap.ceilingHeightM, snap.depthConfidencePercent, snap.unscannedGapCells
                ),
                color = Fog,
                fontSize = 9.sp
            )
        } else if (snap.samples > 0) {
            Spacer(Modifier.height(5.dp))
            Text(
                text = "Depth confidence ${snap.depthConfidencePercent}% · gaps ${snap.unscannedGapCells} · frontier ${snap.frontierCells}",
                color = Fog,
                fontSize = 9.sp
            )
        }
        if (tips.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            for (tip in tips.take(2)) {
                Text(
                    text = "• $tip",
                    color = if (snap.readyToFinish && tip.contains("STOP")) Mint else Amber,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    lineHeight = 13.sp
                )
            }
        }
    }
}

@Composable
private fun HudStat(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, color = Color.White.copy(alpha = 0.55f), fontSize = 8.sp, fontWeight = FontWeight.Bold)
        Text(value, color = Snow, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

private fun spaceGuidanceTips(
    snap: SpaceLiveSnapshot?,
    quality: ScanQualityState,
    scanType: SpaceScanType,
    isRecording: Boolean
): List<String> {
    val tips = ArrayList<String>()
    if (!isRecording) {
        tips += if (scanType == SpaceScanType.MULTI_ROOM) {
            "Tap REC, then sweep each room and walk through open doorways."
        } else {
            "Tap REC, then walk slowly and sweep the whole space."
        }
        return tips
    }
    when (quality.tracking) {
        "Lost", "Searching" -> tips += "Tracking lost — hold still and point at a textured surface."
        "Limited" -> tips += "Tracking is limited — move slower and keep the view steady."
    }
    if (quality.warnings.any { it.contains("Low light", ignoreCase = true) }) {
        tips += "Low light — add light or slow down for better surfaces."
    }
    if (quality.motion == "Too fast" || quality.motion == "Fast") {
        tips += "Moving too fast — slow down and hold each view briefly."
    }
    if (snap == null || snap.samples < 3) {
        tips += "Move slowly side to side so the 3D scan starts."
        return tips
    }
    if (quality.tracking != "Good" || tips.isNotEmpty()) {
        // Keep safety tips first; surface hints follow when there is room.
    }
    if (!snap.hasFloor) tips += "Tilt down and sweep the floor."
    if (!snap.hasWalls) tips += "Sweep the walls at eye level."
    if (scanType != SpaceScanType.OUTDOOR && snap.hasFloor && !snap.hasCeiling) {
        if (scanType != SpaceScanType.SPACE || snap.coveragePercent >= 25) {
            tips += "Tilt up to capture the ceiling."
        }
    }
    val footprintCells = if (snap.gridCellM > 0f) {
        (snap.floorAreaM2 / (snap.gridCellM * snap.gridCellM)).toInt()
    } else 0
    if (footprintCells > 0 && snap.unscannedGapCells * 100 / footprintCells >= 8) {
        tips += "Fill the red gaps on the live map — point at those spots."
    }
    if (scanType == SpaceScanType.MULTI_ROOM && snap.roomCount >= 1 && snap.coveragePercent >= 45) {
        tips += if (snap.roomCount > 1) {
            "${snap.roomCount} rooms found — walk through open doors to scan the next room."
        } else {
            "Look for open doorways and walk into connected rooms."
        }
    }
    if (snap.coveragePercent < 55 && tips.size < 2) {
        tips += "Keep sweeping slowly — coverage ${snap.coveragePercent}%."
    }
    if (snap.readyToFinish) {
        tips += if (scanType == SpaceScanType.MULTI_ROOM) {
            "Surfaces look covered — add rooms through doors, or tap STOP to build."
        } else {
            "Main surfaces look covered — tap STOP to build the 3D space."
        }
    }
    if (tips.isEmpty()) tips += "Keep sweeping slowly. Watch the live map for unscanned edges."
    return tips
}
