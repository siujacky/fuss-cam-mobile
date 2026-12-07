package us.fusscam.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import us.fusscam.app.data.EffectivePtzCaps
import us.fusscam.app.data.PtzDirection
import us.fusscam.app.data.PtzPreset
import us.fusscam.app.data.PtzSpeed
import us.fusscam.app.data.PtzUiState

private val PtzDockSurface = Color(0xEA14161D)
private val PtzCardSurface = Color(0xFF1F222C)
private val PtzHairline = Color(0x28FFFFFF)
private val PtzAmber = Color(0xFFFFD60A)
private val PtzSecondaryText = Color(0xFFA2A7B5)

/**
 * Apple HIG translucent frosted-glass PTZ dock.
 * - Landscape tablets: side-by-side vertical dock so live video is never occluded.
 * - Portrait phones: compact thumb-friendly bottom dock directly beneath the live video.
 * - Deadman safety: press-and-hold D-pad uses awaitEachGesture + try/finally so release,
 *   cancel, or disposal ALWAYS fires onStopMove().
 */
@Composable
fun PtzControlDock(
    caps: EffectivePtzCaps,
    ptzState: PtzUiState,
    isOwner: Boolean,
    isLandscapeDock: Boolean,
    onStartMove: (PtzDirection, Double) -> Unit,
    onStopMove: () -> Unit,
    onStopMoveIfActive: () -> Unit,
    onHome: (Double) -> Unit,
    onSetHome: () -> Unit,
    onPresetGoto: (Int, Double) -> Unit,
    onPresetSet: (Int) -> Unit,
    onPresetRemove: (Int) -> Unit,
    onCalibrate: () -> Unit,
    onCalibrateAbort: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var speed by remember { mutableStateOf(PtzSpeed.NORMAL) }
    var saveSlotMode by remember { mutableStateOf(false) }
    var deletePresetMode by remember { mutableStateOf(false) }
    var showCalibrateConfirm by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { onStopMoveIfActive() }
    }

    val shape = if (isLandscapeDock) {
        RoundedCornerShape(0.dp)
    } else {
        RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
    }

    Surface(
        modifier = modifier
            .then(
                if (isLandscapeDock) {
                    Modifier
                        .width(288.dp)
                        .fillMaxHeight()
                } else {
                    Modifier.fillMaxWidth()
                }
            ),
        color = PtzDockSurface,
        shape = shape,
        border = BorderStroke(0.5.dp, PtzHairline),
    ) {
        Column(
            modifier = Modifier
                .then(if (isLandscapeDock) Modifier.fillMaxHeight().verticalScroll(rememberScrollState()) else Modifier.fillMaxWidth())
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Header + Position / Calibration badge + Close
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "PTZ",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.2).sp,
                )

                val posText = ptzState.formattedPosition()
                if (ptzState.calibrating) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(PtzAmber.copy(alpha = 0.2f))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = "Calibrating…",
                            color = PtzAmber,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                } else if (posText != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(Color(0xFF252936))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = posText,
                            color = Color(0xFFD5DAE6),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Text(
                        text = "Hold to pan & tilt",
                        color = PtzSecondaryText,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(Modifier.weight(1f))

                IconButton(
                    onClick = {
                        onStopMoveIfActive()
                        onClose()
                    },
                    modifier = Modifier.size(30.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close PTZ",
                        tint = PtzSecondaryText,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            // Non-intrusive inline status / error toast
            AnimatedVisibility(visible = !ptzState.statusNotice.isNullOrBlank()) {
                val notice = ptzState.statusNotice.orEmpty()
                val bg = if (ptzState.noticeIsError) Color(0x36FF453A) else Color(0x2E30D158)
                val fg = if (ptzState.noticeIsError) Color(0xFFFF6961) else AppleGreenDark
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(bg)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = notice,
                        color = fg,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (isLandscapeDock) {
                // Landscape tablet sidebar: centered circular D-pad, Stop pill, Speed selector
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularPtzDPad(
                        size = 176.dp,
                        activeDir = ptzState.activeDir,
                        enabled = !ptzState.calibrating,
                        homeEnabled = caps.home && !ptzState.calibrating,
                        speed = speed,
                        onStartMove = { dir -> onStartMove(dir, speed.value) },
                        onStopMove = onStopMove,
                        onHome = { onHome(speed.value.coerceAtLeast(0.6)) },
                    )
                }

                PtzStopPill(
                    onClick = onStopMove,
                    modifier = Modifier.fillMaxWidth(),
                )

                PtzSpeedSegmentedBar(
                    selected = speed,
                    onSelect = { speed = it },
                )
            } else {
                // Portrait phone bottom dock: compact horizontal split to preserve live video height
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularPtzDPad(
                        size = 152.dp,
                        activeDir = ptzState.activeDir,
                        enabled = !ptzState.calibrating,
                        homeEnabled = caps.home && !ptzState.calibrating,
                        speed = speed,
                        onStartMove = { dir -> onStartMove(dir, speed.value) },
                        onStopMove = onStopMove,
                        onHome = { onHome(speed.value.coerceAtLeast(0.6)) },
                    )

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        PtzStopPill(
                            onClick = onStopMove,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = "Speed",
                            color = PtzSecondaryText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        PtzSpeedSegmentedBar(
                            selected = speed,
                            onSelect = { speed = it },
                        )
                    }
                }
            }

            // Horizontal Presets Strip (P1..P8)
            if (caps.presetsCount > 0) {
                PtzPresetsSection(
                    maxPresets = caps.presetsCount,
                    presets = ptzState.presets,
                    isOwner = isOwner,
                    enabled = !ptzState.calibrating,
                    saveSlotMode = saveSlotMode,
                    deletePresetMode = deletePresetMode,
                    onToggleSaveMode = {
                        saveSlotMode = !saveSlotMode
                        if (saveSlotMode) deletePresetMode = false
                    },
                    onToggleDeleteMode = {
                        deletePresetMode = !deletePresetMode
                        if (deletePresetMode) saveSlotMode = false
                    },
                    onGotoPreset = { token -> onPresetGoto(token, speed.value.coerceAtLeast(0.6)) },
                    onSavePreset = { token ->
                        saveSlotMode = false
                        onPresetSet(token)
                    },
                    onRemovePreset = { token ->
                        onPresetRemove(token)
                        if (ptzState.presets.size <= 1) deletePresetMode = false
                    },
                )
            }

            // Owner Controls: Set Home + Calibrate / Abort Cal
            if (isOwner && (caps.setHome || caps.calibrate)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (caps.setHome) {
                        PtzActionPill(
                            label = "Set Home",
                            icon = Icons.Default.MyLocation,
                            enabled = !ptzState.calibrating,
                            tint = Color.White,
                            container = PtzCardSurface,
                            onClick = onSetHome,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (caps.calibrate) {
                        if (ptzState.calibrating) {
                            PtzActionPill(
                                label = "Abort Cal",
                                icon = Icons.Default.Stop,
                                enabled = true,
                                tint = Color(0xFFFF6961),
                                container = Color(0x36FF453A),
                                onClick = onCalibrateAbort,
                                modifier = Modifier.weight(1f),
                            )
                        } else {
                            PtzActionPill(
                                label = "Calibrate",
                                icon = Icons.Default.Tune,
                                enabled = true,
                                tint = Color.White,
                                container = PtzCardSurface,
                                onClick = { showCalibrateConfirm = true },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }

    if (showCalibrateConfirm) {
        AlertDialog(
            onDismissRequest = { showCalibrateConfirm = false },
            title = { Text("Calibrate PTZ Motors?") },
            text = {
                Text("The camera will sweep its full pan and tilt range to recalibrate home limits. Manual control is paused until calibration completes.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showCalibrateConfirm = false
                        onCalibrate()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AppleBlueDark),
                ) {
                    Text("Calibrate")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCalibrateConfirm = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun CircularPtzDPad(
    size: Dp,
    activeDir: PtzDirection?,
    enabled: Boolean,
    homeEnabled: Boolean,
    speed: PtzSpeed,
    onStartMove: (PtzDirection) -> Unit,
    onStopMove: () -> Unit,
    onHome: () -> Unit,
) {
    val padSize = (size * 0.31f).coerceAtLeast(46.dp)
    val centerSize = (size * 0.30f).coerceAtLeast(44.dp)

    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(Color(0xE01C1E27))
            .border(1.dp, Color(0x30FFFFFF), CircleShape)
            .padding(6.dp),
        contentAlignment = Alignment.Center,
    ) {
        DPadDirectionButton(
            direction = PtzDirection.UP,
            icon = Icons.Default.KeyboardArrowUp,
            contentDescription = "Tilt Up",
            size = padSize,
            isActive = activeDir == PtzDirection.UP,
            enabled = enabled,
            speed = speed,
            onStartMove = onStartMove,
            onStopMove = onStopMove,
            modifier = Modifier.align(Alignment.TopCenter),
        )
        DPadDirectionButton(
            direction = PtzDirection.DOWN,
            icon = Icons.Default.KeyboardArrowDown,
            contentDescription = "Tilt Down",
            size = padSize,
            isActive = activeDir == PtzDirection.DOWN,
            enabled = enabled,
            speed = speed,
            onStartMove = onStartMove,
            onStopMove = onStopMove,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
        DPadDirectionButton(
            direction = PtzDirection.LEFT,
            icon = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
            contentDescription = "Pan Left",
            size = padSize,
            isActive = activeDir == PtzDirection.LEFT,
            enabled = enabled,
            speed = speed,
            onStartMove = onStartMove,
            onStopMove = onStopMove,
            modifier = Modifier.align(Alignment.CenterStart),
        )
        DPadDirectionButton(
            direction = PtzDirection.RIGHT,
            icon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = "Pan Right",
            size = padSize,
            isActive = activeDir == PtzDirection.RIGHT,
            enabled = enabled,
            speed = speed,
            onStartMove = onStartMove,
            onStopMove = onStopMove,
            modifier = Modifier.align(Alignment.CenterEnd),
        )

        // Center Home button
        val haptic = LocalHapticFeedback.current
        Box(
            modifier = Modifier
                .size(centerSize)
                .clip(CircleShape)
                .background(if (homeEnabled) Color(0xFF2B2F3D) else Color(0xFF1D202A))
                .border(0.75.dp, Color(0x38FFFFFF), CircleShape)
                .clickable(enabled = homeEnabled) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onHome()
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Default.Home,
                contentDescription = "PTZ Home",
                tint = if (homeEnabled) Color.White else Color(0xFF666B7A),
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun DPadDirectionButton(
    direction: PtzDirection,
    icon: ImageVector,
    contentDescription: String,
    size: Dp,
    isActive: Boolean,
    enabled: Boolean,
    speed: PtzSpeed,
    onStartMove: (PtzDirection) -> Unit,
    onStopMove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    var pressed by remember { mutableStateOf(false) }
    val highlighted = pressed || isActive
    val scale by animateFloatAsState(targetValue = if (highlighted) 0.90f else 1f, label = "dpadScale")

    Box(
        modifier = modifier
            .size(size)
            .scale(scale)
            .clip(CircleShape)
            .background(
                when {
                    !enabled -> Color.Transparent
                    highlighted -> AppleBlueDark
                    else -> Color(0x28FFFFFF)
                }
            )
            .pointerInput(direction, enabled, speed) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    pressed = true
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onStartMove(direction)
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        pressed = false
                        onStopMove()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) Color.White else Color(0xFF5A5F6E),
            modifier = Modifier.size(28.dp),
        )
    }
}

@Composable
private fun PtzStopPill(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    Surface(
        onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            onClick()
        },
        modifier = modifier.height(38.dp),
        shape = RoundedCornerShape(50),
        color = Color(0x38FF453A),
        border = BorderStroke(0.75.dp, Color(0x70FF453A)),
        contentColor = Color(0xFFFF6961),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(5.dp))
            Text("Stop", fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun PtzSpeedSegmentedBar(
    selected: PtzSpeed,
    onSelect: (PtzSpeed) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(11.dp))
            .background(Color(0xFF232631))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        for (option in PtzSpeed.entries) {
            val active = option == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (active) AppleBlueDark else Color.Transparent)
                    .clickable { onSelect(option) }
                    .padding(vertical = 6.dp, horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = option.label,
                    color = if (active) Color.White else PtzSecondaryText,
                    fontSize = 12.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun PtzPresetsSection(
    maxPresets: Int,
    presets: List<PtzPreset>,
    isOwner: Boolean,
    enabled: Boolean,
    saveSlotMode: Boolean,
    deletePresetMode: Boolean,
    onToggleSaveMode: () -> Unit,
    onToggleDeleteMode: () -> Unit,
    onGotoPreset: (Int) -> Unit,
    onSavePreset: (Int) -> Unit,
    onRemovePreset: (Int) -> Unit,
) {
    val presetByToken = remember(presets) { presets.associateBy { it.token } }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = if (saveSlotMode) "Save to Slot" else "Presets",
                color = PtzSecondaryText,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.weight(1f))
            if (isOwner) {
                Surface(
                    onClick = onToggleSaveMode,
                    enabled = enabled,
                    shape = RoundedCornerShape(50),
                    color = if (saveSlotMode) AppleBlueDark else Color(0xFF252936),
                    contentColor = Color.White,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(
                            imageVector = if (saveSlotMode) Icons.Default.Close else Icons.Default.Add,
                            contentDescription = null,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = if (saveSlotMode) "Cancel" else "Save",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                if (presets.isNotEmpty() && !saveSlotMode) {
                    Surface(
                        onClick = onToggleDeleteMode,
                        enabled = enabled,
                        shape = RoundedCornerShape(50),
                        color = if (deletePresetMode) Color(0x40FF453A) else Color(0xFF252936),
                        contentColor = if (deletePresetMode) Color(0xFFFF6961) else PtzSecondaryText,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete Preset", modifier = Modifier.size(13.dp))
                            if (deletePresetMode) {
                                Text("Done", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }

        if (saveSlotMode) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(vertical = 2.dp),
            ) {
                items((1..maxPresets).toList()) { slot ->
                    val occupied = presetByToken.containsKey(slot)
                    Surface(
                        onClick = { onSavePreset(slot) },
                        enabled = enabled,
                        shape = RoundedCornerShape(50),
                        color = if (occupied) AppleBlueDark.copy(alpha = 0.35f) else PtzCardSurface,
                        border = BorderStroke(0.75.dp, if (occupied) AppleBlueDark else PtzHairline),
                        contentColor = Color.White,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text("P$slot", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            if (occupied) {
                                Box(
                                    modifier = Modifier
                                        .size(5.dp)
                                        .clip(CircleShape)
                                        .background(AppleBlueDark)
                                )
                            }
                        }
                    }
                }
            }
        } else if (presets.isEmpty()) {
            Text(
                text = if (isOwner) "No presets yet — tap + Save to store P1–P$maxPresets" else "No presets saved",
                color = PtzSecondaryText,
                fontSize = 12.sp,
            )
        } else {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(vertical = 2.dp),
            ) {
                items(presets, key = { it.token }) { preset ->
                    val customLabel = preset.name.takeIf {
                        it.isNotBlank() && !it.equals("Preset ${preset.token}", ignoreCase = true)
                    }
                    val chipText = if (customLabel != null) "P${preset.token} · $customLabel" else "P${preset.token}"
                    Surface(
                        onClick = {
                            if (deletePresetMode) onRemovePreset(preset.token)
                            else onGotoPreset(preset.token)
                        },
                        enabled = enabled,
                        shape = RoundedCornerShape(50),
                        color = if (deletePresetMode) Color(0x36FF453A) else Color(0xFF262B38),
                        border = BorderStroke(
                            0.75.dp,
                            if (deletePresetMode) Color(0x80FF453A) else PtzHairline,
                        ),
                        contentColor = if (deletePresetMode) Color(0xFFFF6961) else Color.White,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = chipText,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (deletePresetMode) {
                                Icon(Icons.Default.Close, contentDescription = "Delete", modifier = Modifier.size(13.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PtzActionPill(
    label: String,
    icon: ImageVector,
    enabled: Boolean,
    tint: Color,
    container: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(36.dp),
        shape = RoundedCornerShape(50),
        color = if (enabled) container else Color(0xFF1A1D26),
        border = BorderStroke(0.5.dp, PtzHairline),
        contentColor = if (enabled) tint else Color(0xFF666B7A),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(5.dp))
            Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}
