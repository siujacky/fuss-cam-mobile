package us.fusscam.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import us.fusscam.app.data.AspectMode
import us.fusscam.app.data.RecProtocol
import us.fusscam.app.data.RecTimelineUiState
import us.fusscam.app.data.RecTransportMode
import us.fusscam.app.data.RecWindow
import us.fusscam.app.data.RecZoomLevel
import us.fusscam.app.data.RecordingSpan
import java.io.File

private val TimelineDockSurface = Color(0xEE14161D)
private val TimelineCardSurface = Color(0xFF1F222C)
private val TimelineTrackBg = Color(0xFF1A1D27)
private val TimelineHairline = Color(0x28FFFFFF)
private val TimelineSecondaryText = Color(0xFFA2A7B5)
private val TimelineSsdBlue = Color(0xFF0A84FF)
private val TimelineHddPurple = Color(0xFFBF5AF2)
private val TimelinePlayheadRed = Color(0xFFFF453A)
private val TimelineAmber = Color(0xFFFFD60A)

private val PLAYBACK_SPEEDS = listOf(0.5f, 1f, 2f, 4f)

private fun speedLabel(speed: Float): String = when (speed) {
    0.5f -> "0.5×"
    1f -> "1×"
    2f -> "2×"
    4f -> "4×"
    else -> "${speed}×"
}

/**
 * Shares an exported MP4 clip file via Android FileProvider & ACTION_SEND chooser.
 */
fun shareExportedClipFile(context: Context, filePath: String): Boolean {
    return runCatching {
        val file = File(filePath)
        if (!file.exists() || file.length() <= 0L) return false
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(shareIntent, "Export MP4 Clip").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
        true
    }.getOrDefault(false)
}

/**
 * True when Android, not the user, paused the clip: another app took the audio focus for good,
 * or headphones were unplugged. The pause button then has to show the clip as paused.
 */
internal fun clipPausedBySystem(playWhenReady: Boolean, reason: Int): Boolean =
    !playWhenReady && (
        reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
            reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY
        )

/**
 * Native Media3 ExoPlayer surface for playing downloaded NVR MP4 recording segments.
 */
@OptIn(UnstableApi::class)
@Composable
fun RecordedClipPlayerView(
    clipPath: String,
    clipSeq: Long,
    aspectMode: AspectMode,
    muted: Boolean,
    playbackSpeed: Float,
    isPaused: Boolean,
    onPositionChangedMs: (Long) -> Unit,
    onClipEnded: () -> Unit,
    onClipPlaying: () -> Unit,
    onClipFailed: (reason: String) -> Unit,
    onPausedBySystem: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val latestOnClipEnded by rememberUpdatedState(onClipEnded)
    val latestOnPosChanged by rememberUpdatedState(onPositionChangedMs)
    val latestOnClipPlaying by rememberUpdatedState(onClipPlaying)
    val latestOnClipFailed by rememberUpdatedState(onClipFailed)
    val latestOnPausedBySystem by rememberUpdatedState(onPausedBySystem)

    val exoPlayer = remember(context) {
        ExoPlayer.Builder(context.applicationContext)
            .setHandleAudioBecomingNoisy(true)
            .build()
    }
    val clipAudio = remember {
        AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_READY -> latestOnClipPlaying()
                    Player.STATE_ENDED -> latestOnClipEnded()
                }
            }

            // Without this a clip the phone cannot play just stays black.
            override fun onPlayerError(error: PlaybackException) {
                latestOnClipFailed(error.errorCodeName)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (clipPausedBySystem(playWhenReady, reason)) latestOnPausedBySystem()
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            runCatching { exoPlayer.stop() }
            runCatching { exoPlayer.release() }
        }
    }

    LaunchedEffect(clipPath, clipSeq) {
        val file = File(clipPath)
        if (file.exists() && file.length() > 0L) {
            exoPlayer.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            exoPlayer.playbackParameters = PlaybackParameters(playbackSpeed)
            exoPlayer.volume = RecProtocol.clipSoundSettings(muted).volume
            exoPlayer.prepare()
            exoPlayer.playWhenReady = !isPaused
        }
    }

    LaunchedEffect(playbackSpeed) {
        exoPlayer.playbackParameters = PlaybackParameters(playbackSpeed)
    }

    LaunchedEffect(muted) {
        val sound = RecProtocol.clipSoundSettings(muted)
        exoPlayer.volume = sound.volume
        exoPlayer.setAudioAttributes(clipAudio, /* handleAudioFocus = */ sound.takesAudioFocus)
    }

    LaunchedEffect(isPaused) {
        exoPlayer.playWhenReady = !isPaused
    }

    LaunchedEffect(exoPlayer, clipSeq, isPaused) {
        while (true) {
            if (!isPaused && exoPlayer.playbackState == Player.STATE_READY) {
                latestOnPosChanged(exoPlayer.currentPosition.coerceAtLeast(0L))
            }
            delay(250L)
        }
    }

    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { ctx ->
            PlayerView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                useController = false
                player = exoPlayer
                resizeMode = if (aspectMode == AspectMode.FILL) {
                    AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                } else {
                    AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
            }
        },
        update = { view ->
            if (view.player !== exoPlayer) {
                view.player = exoPlayer
            }
            view.resizeMode = if (aspectMode == AspectMode.FILL) {
                AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            } else {
                AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
        },
        onRelease = { view ->
            view.player = null
        },
    )
}

/**
 * Apple HIG dark-glass Recording Timeline Studio dock matching PtzControlDock.
 */
@Composable
fun TimelineControlDock(
    allowedWindow: RecWindow,
    recState: RecTimelineUiState,
    playheadEpochMs: Long?,
    playbackSpeed: Float,
    isPaused: Boolean,
    isCompactLandscape: Boolean,
    onSelectDate: (String) -> Unit,
    onRefreshDays: () -> Unit,
    onSeekAndPlay: (Long) -> Unit,
    onGoLive: () -> Unit,
    onTogglePause: () -> Unit,
    onSpeedChange: (Float) -> Unit,
    onExportClip: (Long) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val rangeOptions = remember(allowedWindow) { RecWindow.filterOptionsFor(allowedWindow) }
    var selectedRange by remember(allowedWindow) { mutableStateOf(allowedWindow) }
    var zoomLevel by remember { mutableStateOf(RecZoomLevel.HOURS_24) }
    var scrubEpochMs by remember { mutableStateOf<Long?>(null) }

    val effectiveFilter = remember(allowedWindow, selectedRange) {
        RecProtocol.effectiveWindow(allowedWindow, selectedRange)
    }
    val nowMs = remember(recState.availableDates, recState.spans, selectedRange) {
        System.currentTimeMillis()
    }
    val tzOffsetMin = remember(nowMs) { RecProtocol.localTzOffsetMin(nowMs) }

    val filteredDates = remember(recState.availableDates, effectiveFilter, nowMs, tzOffsetMin) {
        RecProtocol.filterDatesForWindow(recState.availableDates, effectiveFilter, nowMs, tzOffsetMin)
    }
    val filteredSpans = remember(recState.spans, effectiveFilter, nowMs) {
        RecProtocol.filterSpansForWindow(recState.spans, effectiveFilter, nowMs)
    }

    // If range filter narrows out currently selected date, auto-select newest visible date
    LaunchedEffect(filteredDates, recState.selectedDate) {
        val sel = recState.selectedDate
        if (filteredDates.isNotEmpty() && (sel == null || sel !in filteredDates)) {
            onSelectDate(filteredDates.first())
        }
    }

    val dayBounds = remember(recState.selectedDate, tzOffsetMin) {
        recState.selectedDate?.let { RecProtocol.localDayBoundsEpochMs(it, tzOffsetMin) }
    }

    val defaultCursorMs = remember(filteredSpans, dayBounds) {
        val lastSpan = filteredSpans.lastOrNull()
        when {
            lastSpan != null -> (lastSpan.endEpochMs - 30_000L).coerceAtLeast(lastSpan.startEpochMs)
            dayBounds != null -> dayBounds.first + 43_200_000L
            else -> System.currentTimeMillis()
        }
    }

    val displayCursorMs = scrubEpochMs ?: playheadEpochMs ?: defaultCursorMs

    val viewWindow = remember(dayBounds, zoomLevel, playheadEpochMs, defaultCursorMs) {
        if (dayBounds == null) {
            val end = System.currentTimeMillis()
            (end - (zoomLevel.windowSec * 1000.0).toLong()) to end
        } else if (zoomLevel == RecZoomLevel.HOURS_24) {
            dayBounds
        } else {
            val anchor = playheadEpochMs ?: defaultCursorMs
            val winMs = (zoomLevel.windowSec * 1000.0).toLong()
            val maxStart = (dayBounds.second - winMs).coerceAtLeast(dayBounds.first)
            val start = (anchor - winMs / 2L).coerceIn(dayBounds.first, maxStart)
            start to (start + winMs).coerceAtMost(dayBounds.second)
        }
    }

    val earliestAllowedMs = remember(effectiveFilter, nowMs) {
        RecProtocol.earliestAllowedEpochMs(effectiveFilter, nowMs)
    }

    fun resolveSeekTarget(rawMs: Long): Long {
        val clamped = RecProtocol.clampEpochMsToWindow(rawMs, effectiveFilter, System.currentTimeMillis()) ?: rawMs
        if (filteredSpans.isEmpty()) return clamped
        val inside = filteredSpans.firstOrNull { clamped >= it.startEpochMs && clamped < it.endEpochMs }
        if (inside != null) return clamped
        val nearest = filteredSpans.minByOrNull { span ->
            when {
                clamped < span.startEpochMs -> span.startEpochMs - clamped
                else -> clamped - span.endEpochMs
            }
        } ?: return clamped
        return if (clamped < nearest.startEpochMs) {
            nearest.startEpochMs
        } else {
            (nearest.endEpochMs - 15_000L).coerceAtLeast(nearest.startEpochMs)
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = TimelineDockSurface,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        border = BorderStroke(0.5.dp, TimelineHairline),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = if (isCompactLandscape) 8.dp else 11.dp),
            verticalArrangement = Arrangement.spacedBy(if (isCompactLandscape) 6.dp else 9.dp),
        ) {
            // 1. Header Row: Title + Window Badge + Transport Pill + Go Live + Close
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Recording Timeline",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                // Allowed window badge
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(TimelineSsdBlue.copy(alpha = 0.2f))
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = allowedWindow.historyBadge,
                        color = TimelineSsdBlue,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }

                // Transport pill
                val transportColor = when (recState.transportMode) {
                    RecTransportMode.P2P_DC -> AppleGreenDark
                    RecTransportMode.VIP_RELAY -> TimelineHddPurple
                    RecTransportMode.CONNECTING -> TimelineAmber
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(transportColor.copy(alpha = 0.18f))
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = recState.transportMode.label,
                        color = transportColor,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }

                Spacer(Modifier.weight(1f))

                if (recState.isPlayingRecording) {
                    Surface(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onGoLive()
                        },
                        shape = RoundedCornerShape(50),
                        color = AppleRedDark.copy(alpha = 0.24f),
                        border = BorderStroke(0.75.dp, AppleRedDark.copy(alpha = 0.7f)),
                        contentColor = Color(0xFFFF6961),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(AppleRedDark)
                            )
                            Text("Go Live", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                IconButton(
                    onClick = onRefreshDays,
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Refresh timeline",
                        tint = TimelineSecondaryText,
                        modifier = Modifier.size(16.dp),
                    )
                }

                IconButton(
                    onClick = onClose,
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close timeline",
                        tint = TimelineSecondaryText,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }

            // 2. Inline Notice / Error Banner
            AnimatedVisibility(visible = !recState.statusNotice.isNullOrBlank()) {
                val notice = recState.statusNotice.orEmpty()
                val bg = if (recState.noticeIsError) Color(0x36FF453A) else Color(0x2E30D158)
                val fg = if (recState.noticeIsError) Color(0xFFFF6961) else AppleGreenDark
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(bg)
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = notice,
                        color = fg,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // 3. History Range Filter Chips + Scrollable Date Chips
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (rangeOptions.size > 1) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF232631))
                            .padding(2.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        for (opt in rangeOptions) {
                            val active = effectiveFilter == opt
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (active) TimelineSsdBlue else Color.Transparent)
                                    .clickable { selectedRange = opt }
                                    .padding(horizontal = 7.dp, vertical = 4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = opt.compactLabel,
                                    color = if (active) Color.White else TimelineSecondaryText,
                                    fontSize = 11.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                )
                            }
                        }
                    }
                }

                if (recState.loadingDays) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = TimelineSsdBlue,
                        )
                        Text("Loading dates…", color = TimelineSecondaryText, fontSize = 11.sp)
                    }
                } else if (filteredDates.isEmpty()) {
                    Text(
                        text = "No recordings in selected window",
                        color = TimelineSecondaryText,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    LazyRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        contentPadding = PaddingValues(end = 4.dp),
                    ) {
                        items(filteredDates, key = { it }) { dateStr ->
                            val selected = dateStr == recState.selectedDate
                            val label = RecProtocol.formatDateChipLabel(dateStr, nowMs, tzOffsetMin)
                            Surface(
                                onClick = { onSelectDate(dateStr) },
                                shape = RoundedCornerShape(50),
                                color = if (selected) TimelineSsdBlue else TimelineCardSurface,
                                border = BorderStroke(0.75.dp, if (selected) TimelineSsdBlue else TimelineHairline),
                                contentColor = Color.White,
                            ) {
                                Text(
                                    text = label,
                                    fontSize = 11.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }
            }

            // 4. Time Readout + Tier Legend + Zoom Segmented Bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF252936))
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = RecProtocol.formatLocalTimeHms(displayCursorMs, tzOffsetMin),
                        color = if (scrubEpochMs != null) TimelinePlayheadRed else Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }

                // SSD / HDD legend
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    LegendDot(color = TimelineSsdBlue, label = "SSD")
                    LegendDot(color = TimelineHddPurple, label = "HDD")
                }

                Spacer(Modifier.weight(1f))

                // Zoom pills
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(Color(0xFF232631))
                        .padding(2.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    for (z in RecZoomLevel.entries) {
                        val active = zoomLevel == z
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (active) Color(0xFF3A3F52) else Color.Transparent)
                                .clickable { zoomLevel = z }
                                .padding(horizontal = 7.dp, vertical = 3.dp),
                        ) {
                            Text(
                                text = z.label,
                                color = if (active) Color.White else TimelineSecondaryText,
                                fontSize = 10.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            )
                        }
                    }
                }
            }

            // 5. Interactive Canvas Timeline Scrubber Bar
            TimelineCanvasBar(
                viewStartMs = viewWindow.first,
                viewEndMs = viewWindow.second,
                spans = filteredSpans,
                cursorMs = displayCursorMs,
                earliestAllowedMs = earliestAllowedMs,
                loadingTimeline = recState.loadingTimeline,
                tzOffsetMin = tzOffsetMin,
                onScrubPreview = { previewMs -> scrubEpochMs = previewMs },
                onScrubCommit = { commitMs ->
                    scrubEpochMs = null
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSeekAndPlay(resolveSeekTarget(commitMs))
                },
            )

            // 6. Transport Controls Row (-15s, Play/Pause, +15s, Speed, Export MP4)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TimelineSmallPill(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        val target = resolveSeekTarget(displayCursorMs - 15_000L)
                        onSeekAndPlay(target)
                    },
                ) {
                    Icon(Icons.Default.FastRewind, contentDescription = "-15s", modifier = Modifier.size(14.dp))
                    Text("-15s", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }

                if (recState.activeClipPath != null) {
                    Surface(
                        onClick = onTogglePause,
                        shape = CircleShape,
                        color = TimelineSsdBlue,
                        contentColor = Color.White,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                                contentDescription = if (isPaused) "Play" else "Pause",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }

                TimelineSmallPill(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        val target = resolveSeekTarget(displayCursorMs + 15_000L)
                        onSeekAndPlay(target)
                    },
                ) {
                    Text("+15s", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    Icon(Icons.Default.FastForward, contentDescription = "+15s", modifier = Modifier.size(14.dp))
                }

                // Speed selector
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(Color(0xFF232631))
                        .padding(2.dp),
                    horizontalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    for (spd in PLAYBACK_SPEEDS) {
                        val active = playbackSpeed == spd
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (active) TimelineSsdBlue else Color.Transparent)
                                .clickable { onSpeedChange(spd) }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = speedLabel(spd),
                                color = if (active) Color.White else TimelineSecondaryText,
                                fontSize = 10.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            )
                        }
                    }
                }

                Spacer(Modifier.weight(1f))

                // Export MP4 button
                Surface(
                    onClick = {
                        if (!recState.exportingClip) {
                            onExportClip(resolveSeekTarget(displayCursorMs))
                        }
                    },
                    enabled = !recState.exportingClip && filteredSpans.isNotEmpty(),
                    shape = RoundedCornerShape(50),
                    color = TimelineCardSurface,
                    border = BorderStroke(0.75.dp, TimelineHairline),
                    contentColor = if (filteredSpans.isNotEmpty()) Color.White else TimelineSecondaryText,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (recState.exportingClip) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(13.dp),
                                strokeWidth = 2.dp,
                                color = TimelineSsdBlue,
                            )
                        } else {
                            Icon(Icons.Default.Download, contentDescription = "Export MP4", modifier = Modifier.size(14.dp))
                        }
                        Text("MP4", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(color)
        )
        Text(label, color = TimelineSecondaryText, fontSize = 10.sp)
    }
}

@Composable
private fun TimelineSmallPill(
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        color = TimelineCardSurface,
        border = BorderStroke(0.75.dp, TimelineHairline),
        contentColor = Color.White,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            content()
        }
    }
}

@Composable
private fun TimelineCanvasBar(
    viewStartMs: Long,
    viewEndMs: Long,
    spans: List<RecordingSpan>,
    cursorMs: Long,
    earliestAllowedMs: Long?,
    loadingTimeline: Boolean,
    tzOffsetMin: Int,
    onScrubPreview: (Long) -> Unit,
    onScrubCommit: (Long) -> Unit,
) {
    val latestViewStart by rememberUpdatedState(viewStartMs)
    val latestViewEnd by rememberUpdatedState(viewEndMs)
    val latestOnPreview by rememberUpdatedState(onScrubPreview)
    val latestOnCommit by rememberUpdatedState(onScrubCommit)

    val durationMs = (viewEndMs - viewStartMs).coerceAtLeast(60_000L)

    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(TimelineTrackBg)
                .border(0.5.dp, TimelineHairline, RoundedCornerShape(10.dp))
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        // Freeze viewport window for the duration of this drag gesture
                        val startMs = latestViewStart
                        val endMs = latestViewEnd
                        val spanMs = (endMs - startMs).coerceAtLeast(60_000L)
                        val widthPx = size.width.toFloat().coerceAtLeast(1f)

                        fun xToEpochMs(x: Float): Long {
                            val frac = (x / widthPx).coerceIn(0f, 1f)
                            return startMs + (frac.toDouble() * spanMs.toDouble()).toLong()
                        }

                        var currentMs = xToEpochMs(down.position.x)
                        latestOnPreview(currentMs)

                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            currentMs = xToEpochMs(change.position.x)
                            if (change.pressed) {
                                change.consume()
                                latestOnPreview(currentMs)
                            } else {
                                change.consume()
                                break
                            }
                        }
                        latestOnCommit(currentMs)
                    }
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val durD = durationMs.toDouble()

                fun msToX(ms: Long): Float {
                    return (((ms - viewStartMs).toDouble() / durD) * w.toDouble()).toFloat()
                }

                // Restricted (outside recWindow) dim region
                if (earliestAllowedMs != null && earliestAllowedMs > viewStartMs) {
                    val restrictedRight = msToX(earliestAllowedMs.coerceAtMost(viewEndMs)).coerceIn(0f, w)
                    if (restrictedRight > 0f) {
                        drawRect(
                            color = Color(0x66000000),
                            topLeft = Offset.Zero,
                            size = Size(restrictedRight, h),
                        )
                    }
                }

                // Subtle vertical grid lines (4 intervals)
                val gridSteps = 4
                for (i in 1 until gridSteps) {
                    val gx = w * (i.toFloat() / gridSteps.toFloat())
                    drawLine(
                        color = Color(0x1CFFFFFF),
                        start = Offset(gx, 0f),
                        end = Offset(gx, h),
                        strokeWidth = 1f,
                    )
                }

                // Recording spans (SSD = blue #0A84FF, HDD = purple #BF5AF2)
                val barTop = h * 0.22f
                val barHeight = h * 0.56f
                val minWidthPx = 2.5.dp.toPx()
                val radiusPx = 3.dp.toPx()

                for (span in spans) {
                    val sMs = span.startEpochMs
                    val eMs = span.endEpochMs
                    if (eMs <= viewStartMs || sMs >= viewEndMs) continue
                    val x0 = msToX(sMs.coerceAtLeast(viewStartMs)).coerceIn(0f, w)
                    val x1 = msToX(eMs.coerceAtMost(viewEndMs)).coerceIn(0f, w)
                    val segW = (x1 - x0).coerceAtLeast(minWidthPx).coerceAtMost(w - x0)
                    val color = if (span.tier == "hdd") TimelineHddPurple else TimelineSsdBlue
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(x0, barTop),
                        size = Size(segW, barHeight),
                        cornerRadius = CornerRadius(radiusPx, radiusPx),
                    )
                }

                // Red playhead needle + handle dot
                if (cursorMs in viewStartMs..viewEndMs) {
                    val px = msToX(cursorMs).coerceIn(2f, w - 2f)
                    drawLine(
                        color = TimelinePlayheadRed,
                        start = Offset(px, 2f),
                        end = Offset(px, h - 2f),
                        strokeWidth = 2.dp.toPx(),
                    )
                    drawCircle(
                        color = TimelinePlayheadRed,
                        radius = 4.dp.toPx(),
                        center = Offset(px, 6.dp.toPx()),
                    )
                }
            }

            if (loadingTimeline) {
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xCC14161D))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 1.8.dp,
                            color = TimelineSsdBlue,
                        )
                        Text("Loading spans…", color = Color.White, fontSize = 11.sp)
                    }
                }
            }
        }

        // Time axis labels (5 crisp ticks across visible window)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            for (i in 0..4) {
                val tickMs = viewStartMs + (durationMs * i) / 4L
                Text(
                    text = RecProtocol.formatLocalTimeHm(tickMs, tzOffsetMin),
                    color = TimelineSecondaryText,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}
