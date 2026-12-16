package us.fusscam.app.ui

import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.ControlCamera
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import us.fusscam.app.data.AspectMode
import us.fusscam.app.data.ClipSoundFallback
import us.fusscam.app.data.FussCamApi
import us.fusscam.app.data.RecProtocol
import us.fusscam.app.data.RecordingSpan
import us.fusscam.app.data.WallLayout
import us.fusscam.app.data.WallSource
import us.fusscam.app.player.RtspTilePlayer
import us.fusscam.app.player.WebRtcCameraClient
import us.fusscam.app.player.WebRtcRuntime

/**
 * Multi-camera CCTV Wall + True Immersive Full-Screen Viewer.
 * Clean native UX design:
 * - True immersive mode hides app chrome + Android status/nav bars (restored on exit/Back).
 * - FLAG_KEEP_SCREEN_ON enabled strictly during active playback & cleared on background/exit.
 * - Aspect ratio (Fit vs Fill/Crop) stays independent of immersive mode (never stretched).
 * - Audio muted by default in multi-tile walls; large touch-friendly overlay Back/Grid/Audio/Fit controls.
 * - Substreams used in multi-tile wall; focused tile upgrades cleanly to HD main stream.
 */
@Composable
fun WallPlayerScreen(
    api: FussCamApi,
    sources: List<WallSource>,
    initialLayout: WallLayout,
    initialAspect: AspectMode,
    startImmersive: Boolean = false,
    onAspectChanged: (AspectMode) -> Unit,
    onLayoutChanged: (WallLayout) -> Unit,
    onUnauthorized: () -> Unit = {},
    onExit: () -> Unit,
) {
    var layout by remember { mutableStateOf(if (sources.size <= 1) WallLayout.SINGLE else initialLayout) }
    var aspectMode by remember { mutableStateOf(initialAspect) }
    var focusedId by remember { mutableStateOf<String?>(if (sources.size == 1) sources.first().id else null) }
    var immersive by remember { mutableStateOf(startImmersive) }
    var showOverlay by remember { mutableStateOf(true) }
    var muted by remember { mutableStateOf(true) }
    var reconnectNonce by remember { mutableIntStateOf(0) }
    var lifecycleActive by remember { mutableStateOf(true) }
    var ptzOpen by remember { mutableStateOf(false) }
    var activeTilePtzAvailable by remember { mutableStateOf(false) }
    var timelineOpen by remember { mutableStateOf(false) }
    var activeTileRecAvailable by remember { mutableStateOf(false) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME -> lifecycleActive = true
                Lifecycle.Event.ON_STOP -> lifecycleActive = false
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    ImmersivePlaybackEffect(
        immersiveFullscreen = immersive,
        keepScreenOn = lifecycleActive && sources.isNotEmpty(),
    )

    // Layered Back navigation: exit immersive -> close Timeline -> close PTZ -> unfocus tile to wall -> exit player
    BackHandler {
        when {
            immersive -> {
                immersive = false
                showOverlay = true
            }
            timelineOpen -> {
                timelineOpen = false
            }
            ptzOpen -> {
                ptzOpen = false
            }
            focusedId != null && sources.size > 1 -> {
                focusedId = null
            }
            else -> onExit()
        }
    }

    val visibleSources = remember(sources, focusedId, layout) {
        val f = focusedId
        if (f != null) {
            sources.filter { it.id == f }.ifEmpty { sources.take(1) }
        } else {
            sources.take(layout.maxTiles)
        }
    }
    val effectiveCols = if (focusedId != null || visibleSources.size <= 1) 1 else layout.cols
    val isSingleView = visibleSources.size <= 1
    val singleSourceId = if (isSingleView) visibleSources.firstOrNull()?.id else null
    LaunchedEffect(singleSourceId) {
        ptzOpen = false
        timelineOpen = false
        if (singleSourceId == null || visibleSources.firstOrNull() !is WallSource.CloudWebRtc) {
            activeTilePtzAvailable = false
            activeTileRecAvailable = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .then(if (!immersive) Modifier.navigationBarsPadding() else Modifier)
        ) {
            // Standard (non-immersive) header bar
            if (!immersive) {
                Surface(
                    color = Color(0xFF12151E),
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = {
                            if (focusedId != null && sources.size > 1) focusedId = null else onExit()
                        }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
                        }
                        Text(
                            text = if (isSingleView && visibleSources.isNotEmpty()) visibleSources.first().title else "Camera Wall (${visibleSources.size})",
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 16.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (sources.size > 1 && focusedId == null) {
                            FilledTonalButton(
                                onClick = {
                                    val next = when (layout) {
                                        WallLayout.SINGLE -> WallLayout.QUAD
                                        WallLayout.QUAD -> WallLayout.NINE
                                        WallLayout.NINE -> WallLayout.SIXTEEN
                                        WallLayout.SIXTEEN -> WallLayout.SINGLE
                                    }
                                    layout = next
                                    onLayoutChanged(next)
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = Color(0xFF252A3A),
                                    contentColor = Color.White,
                                ),
                            ) {
                                Icon(Icons.Default.GridView, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(layout.label, fontSize = 12.sp)
                            }
                            Spacer(Modifier.width(6.dp))
                        }
                        if (isSingleView && activeTileRecAvailable) {
                            FilledTonalButton(
                                onClick = {
                                    val next = !timelineOpen
                                    timelineOpen = next
                                    if (next) ptzOpen = false
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                shape = RoundedCornerShape(50),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = if (timelineOpen) AppleBlueDark else Color(0xFF252A3A),
                                    contentColor = Color.White,
                                ),
                            ) {
                                Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Timeline", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Spacer(Modifier.width(4.dp))
                        }
                        if (isSingleView && activeTilePtzAvailable) {
                            FilledTonalButton(
                                onClick = {
                                    val next = !ptzOpen
                                    ptzOpen = next
                                    if (next) timelineOpen = false
                                },
                                contentPadding = PaddingValues(horizontal = 11.dp, vertical = 4.dp),
                                shape = RoundedCornerShape(50),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = if (ptzOpen) AppleBlueDark else Color(0xFF252A3A),
                                    contentColor = Color.White,
                                ),
                            ) {
                                Icon(Icons.Default.ControlCamera, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("PTZ", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Spacer(Modifier.width(4.dp))
                        }
                        IconButton(onClick = {
                            val next = if (aspectMode == AspectMode.FIT) AspectMode.FILL else AspectMode.FIT
                            aspectMode = next
                            onAspectChanged(next)
                        }) {
                            Icon(Icons.Default.AspectRatio, contentDescription = "Fit/Fill", tint = Color.White)
                        }
                        IconButton(onClick = { muted = !muted }) {
                            Icon(
                                if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                                contentDescription = "Audio",
                                tint = if (muted) Color(0xFF9AA3B5) else AppleGreen,
                            )
                        }
                        IconButton(onClick = { reconnectNonce++ }) {
                            Icon(Icons.Default.Refresh, contentDescription = "Reconnect", tint = Color.White)
                        }
                        IconButton(onClick = {
                            immersive = true
                            showOverlay = false
                        }) {
                            Icon(Icons.Default.Fullscreen, contentDescription = "Immersive Fullscreen", tint = Color.White)
                        }
                    }
                }
            }

            // Video Grid Area
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        if (immersive) showOverlay = !showOverlay
                    }
            ) {
                val rows = visibleSources.chunked(effectiveCols)
                Column(modifier = Modifier.fillMaxSize()) {
                    for (rowItems in rows) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        ) {
                            for (src in rowItems) {
                                key(src.id) {
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxSize()
                                            .border(0.5.dp, Color(0xFF232836))
                                            .clickable {
                                                if (immersive) {
                                                    showOverlay = !showOverlay
                                                } else if (sources.size > 1 && focusedId == null) {
                                                    focusedId = src.id
                                                } else {
                                                    showOverlay = !showOverlay
                                                }
                                            }
                                    ) {
                                        when (src) {
                                            is WallSource.CloudWebRtc -> CloudWebRtcTile(
                                                api = api,
                                                source = src,
                                                active = lifecycleActive,
                                                preferHd = isSingleView,
                                                aspectMode = aspectMode,
                                                muted = muted || !isSingleView,
                                                reconnectNonce = reconnectNonce,
                                                showChannelBar = isSingleView && (!immersive || showOverlay),
                                                isSingleView = isSingleView,
                                                ptzOpen = ptzOpen && isSingleView,
                                                onPtzOpenChange = { open ->
                                                    ptzOpen = open
                                                    if (open) timelineOpen = false
                                                },
                                                onPtzAvailabilityChanged = { available ->
                                                    if (isSingleView) activeTilePtzAvailable = available
                                                },
                                                timelineOpen = timelineOpen && isSingleView,
                                                onTimelineOpenChange = { open ->
                                                    timelineOpen = open
                                                    if (open) ptzOpen = false
                                                },
                                                onRecAvailabilityChanged = { available ->
                                                    if (isSingleView) activeTileRecAvailable = available
                                                },
                                                onUnauthorized = onUnauthorized,
                                            )
                                            is WallSource.LocalRtsp -> LocalRtspTile(
                                                source = src,
                                                active = lifecycleActive,
                                                preferHd = isSingleView,
                                                aspectMode = aspectMode,
                                                muted = muted || !isSingleView,
                                                reconnectNonce = reconnectNonce,
                                            )
                                        }
                                    }
                                }
                            }
                            repeat(effectiveCols - rowItems.size) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxSize()
                                        .background(Color(0xFF0A0C10))
                                )
                            }
                        }
                    }
                }

                // Floating Immersive Apple Glassmorphic Overlay Controls
                if (immersive && showOverlay) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        AppleGlassPillButton(
                            onClick = {
                                immersive = false
                                showOverlay = true
                            },
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", modifier = Modifier.size(18.dp))
                            Text("Back", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (isSingleView && activeTileRecAvailable) {
                                AppleGlassPillButton(
                                    onClick = {
                                        val next = !timelineOpen
                                        timelineOpen = next
                                        if (next) ptzOpen = false
                                    },
                                    tint = if (timelineOpen) AppleBlueDark else Color.White,
                                ) {
                                    Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(17.dp))
                                    Text("Timeline", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                            if (isSingleView && activeTilePtzAvailable) {
                                AppleGlassPillButton(
                                    onClick = {
                                        val next = !ptzOpen
                                        ptzOpen = next
                                        if (next) timelineOpen = false
                                    },
                                    tint = if (ptzOpen) AppleBlueDark else Color.White,
                                ) {
                                    Icon(Icons.Default.ControlCamera, contentDescription = null, modifier = Modifier.size(17.dp))
                                    Text("PTZ", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                            if (sources.size > 1) {
                                AppleGlassPillButton(
                                    onClick = {
                                        if (focusedId != null) {
                                            focusedId = null
                                        } else {
                                            val next = when (layout) {
                                                WallLayout.SINGLE -> WallLayout.QUAD
                                                WallLayout.QUAD -> WallLayout.NINE
                                                WallLayout.NINE -> WallLayout.SIXTEEN
                                                WallLayout.SIXTEEN -> WallLayout.SINGLE
                                            }
                                            layout = next
                                            onLayoutChanged(next)
                                        }
                                    },
                                ) {
                                    Icon(Icons.Default.GridView, contentDescription = null, modifier = Modifier.size(17.dp))
                                    Text(if (focusedId != null) "Wall" else layout.label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                            AppleGlassPillButton(
                                onClick = {
                                    val next = if (aspectMode == AspectMode.FIT) AspectMode.FILL else AspectMode.FIT
                                    aspectMode = next
                                    onAspectChanged(next)
                                },
                            ) {
                                Icon(Icons.Default.AspectRatio, contentDescription = null, modifier = Modifier.size(17.dp))
                                Text(aspectMode.label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            }
                            AppleGlassPillButton(
                                onClick = { muted = !muted },
                                tint = if (muted) Color.White else AppleGreen,
                            ) {
                                Icon(
                                    if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                                    contentDescription = "Audio",
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                            AppleGlassPillButton(
                                onClick = {
                                    immersive = false
                                    showOverlay = true
                                },
                            ) {
                                Icon(Icons.Default.FullscreenExit, contentDescription = "Exit Fullscreen", modifier = Modifier.size(17.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class VideoPaneRenderArgs(
    val aspectMode: AspectMode,
    val tileState: us.fusscam.app.player.WebRtcTileState,
    val showChannels: Boolean,
    val muted: Boolean,
    val playbackSpeed: Float,
    val clipPaused: Boolean,
    val playheadEpochMs: Long?,
    val clipFailure: String?,
)

@Composable
private fun CloudWebRtcTile(
    api: FussCamApi,
    source: WallSource.CloudWebRtc,
    active: Boolean,
    preferHd: Boolean,
    aspectMode: AspectMode,
    muted: Boolean,
    reconnectNonce: Int,
    showChannelBar: Boolean,
    isSingleView: Boolean,
    ptzOpen: Boolean,
    onPtzOpenChange: (Boolean) -> Unit,
    onPtzAvailabilityChanged: (Boolean) -> Unit,
    timelineOpen: Boolean,
    onTimelineOpenChange: (Boolean) -> Unit,
    onRecAvailabilityChanged: (Boolean) -> Unit,
    onUnauthorized: () -> Unit,
) {
    val context = LocalContext.current
    val client = remember(source.id) {
        WebRtcCameraClient(
            context = context,
            api = api,
            camera = source.camera,
            initialPreferHd = preferHd,
            initialChannel = source.initialChannel,
            initialMuted = muted,
            onUnauthorized = onUnauthorized,
        )
    }
    val tileState by client.state.collectAsState()
    val effectivePtzCaps = tileState.effectivePtzCaps
    val ptzAvailable = isSingleView && source.camera.canPtz && effectivePtzCaps.supported
    val recAvailable = isSingleView && source.camera.canAccessRecordings

    var playbackSpeed by remember(source.id) { mutableFloatStateOf(1f) }
    var clipPaused by remember(source.id) { mutableStateOf(false) }
    var clipPlayOffsetMs by remember(source.id) { mutableLongStateOf(0L) }
    var lastRequestedEpochMs by remember(source.id) { mutableStateOf<Long?>(null) }
    var lastPlayDurationSec by remember(source.id) { mutableDoubleStateOf(RecProtocol.DEFAULT_PLAY_DURATION_SEC) }
    var lastSharedExportSeq by remember(source.id) { mutableLongStateOf(0L) }
    var clipFailure by remember(source.id) { mutableStateOf<String?>(null) }
    val soundFallback = remember(source.id) { ClipSoundFallback() }

    val recState = tileState.recState
    val playheadEpochMs = remember(recState.activeClipStartEpochMs, clipPlayOffsetMs, lastRequestedEpochMs) {
        val base = recState.activeClipStartEpochMs ?: lastRequestedEpochMs
        if (base != null) base + clipPlayOffsetMs else null
    }

    fun allowedSpans(): List<RecordingSpan> = RecProtocol.filterSpansForWindow(recState.spans, source.camera.recWindow)

    // Never ask the NVR for a moment before a recording really starts; it answers "no footage".
    // When the spans don't cover the moment, ask for it as it is and let the NVR say.
    fun safeStartFor(targetEpochMs: Long): Long = RecProtocol.safeStartMs(targetEpochMs, allowedSpans()) ?: targetEpochMs

    fun requestPiece(startMs: Long, durationSec: Double, withSound: Boolean = soundFallback.withSound) {
        lastRequestedEpochMs = startMs
        lastPlayDurationSec = durationSec
        clipPlayOffsetMs = 0L
        clipPaused = false
        clipFailure = null
        client.playRecording(
            startIso = RecProtocol.formatIso8601Utc(startMs),
            durationSec = durationSec,
            withAudio = withSound,
            download = false,
        )
    }

    fun startRecordingAt(targetEpochMs: Long, durationSec: Double = RecProtocol.DEFAULT_PLAY_DURATION_SEC) {
        requestPiece(safeStartFor(targetEpochMs), durationSec)
    }

    fun advanceToNextSegment() {
        val currentStart = recState.activeClipStartEpochMs ?: lastRequestedEpochMs ?: return
        val durSec = if (recState.activeClipDurationSec > 0.0) recState.activeClipDurationSec else RecProtocol.DEFAULT_PLAY_DURATION_SEC
        val nextStartMs = RecProtocol.nextPieceStartMs(currentStart, durSec, allowedSpans())
        if (nextStartMs != null) {
            requestPiece(nextStartMs, RecProtocol.AUTO_ADVANCE_DURATION_SEC)
        } else {
            clipPaused = true
        }
    }

    // The player reports on the clip on screen, so these read the client's current state.
    fun onRecordedClipFailed(reason: String) {
        val rec = client.state.value.recState
        if (rec.loadingClip) return // a newer piece is on its way and replaces this one
        val startMs = lastRequestedEpochMs ?: rec.activeClipStartEpochMs ?: return
        if (soundFallback.shouldRetryWithoutSound(failedClipHadSound = rec.activeClipHasAudio)) {
            requestPiece(startMs, lastPlayDurationSec, withSound = false)
            client.postRecordingNotice("This clip would not play with sound, so it is loading again without sound.", isError = false)
        } else {
            clipFailure = RecProtocol.clipFailedMessage(reason)
        }
    }

    fun onRecordedClipPlaying() {
        soundFallback.clipPlaying(hadSound = client.state.value.recState.activeClipHasAudio)
    }

    fun leaveRecordings() {
        clipPaused = false
        clipPlayOffsetMs = 0L
        clipFailure = null
        soundFallback.reset()
        client.stopRecordingPlayback()
    }

    DisposableEffect(client) {
        onDispose {
            onPtzAvailabilityChanged(false)
            onRecAvailabilityChanged(false)
            client.close()
        }
    }
    LaunchedEffect(active) {
        if (active) {
            client.resume()
        } else {
            client.pause()
        }
    }
    LaunchedEffect(preferHd) {
        client.updatePreferHd(preferHd)
    }
    // Mute live WebRTC audio while recorded clip playback is active so streams never mix
    LaunchedEffect(muted, recState.isPlayingRecording) {
        client.setMuted(muted || recState.isPlayingRecording)
    }
    LaunchedEffect(reconnectNonce) {
        if (reconnectNonce > 0 && active) client.start()
    }
    LaunchedEffect(ptzAvailable, isSingleView) {
        if (isSingleView) {
            onPtzAvailabilityChanged(ptzAvailable)
            if (!ptzAvailable && ptzOpen) {
                onPtzOpenChange(false)
            }
        }
    }
    LaunchedEffect(recAvailable, isSingleView) {
        if (isSingleView) {
            onRecAvailabilityChanged(recAvailable)
            if (!recAvailable && timelineOpen) {
                leaveRecordings()
                onTimelineOpenChange(false)
            }
        }
    }
    LaunchedEffect(ptzOpen, ptzAvailable, tileState.activeChannel, tileState.connected, active) {
        if (ptzOpen && ptzAvailable && active) {
            client.requestPtzStatus()
        } else {
            client.stopPtzMove(forceSendStop = false)
        }
    }
    LaunchedEffect(timelineOpen, recAvailable, tileState.activeChannel, active) {
        if (timelineOpen && recAvailable && active) {
            client.requestRecDays()
        } else if (!timelineOpen && recState.isPlayingRecording) {
            leaveRecordings()
        }
    }
    // Another channel may carry another sound format, so give sound another chance there.
    LaunchedEffect(tileState.activeChannel) {
        soundFallback.reset()
    }
    LaunchedEffect(tileState.connected) {
        if (tileState.connected && timelineOpen && recAvailable && active && recState.availableDates.isEmpty()) {
            client.requestRecDays()
        }
    }
    LaunchedEffect(recState.activeClipSeq) {
        if (recState.activeClipSeq > 0L) {
            clipPlayOffsetMs = 0L
            clipPaused = false
            clipFailure = null
        }
    }
    LaunchedEffect(recState.exportSeq, recState.exportedClipPath) {
        val path = recState.exportedClipPath
        if (recState.exportSeq > lastSharedExportSeq && !path.isNullOrBlank()) {
            lastSharedExportSeq = recState.exportSeq
            shareExportedClipFile(context, path)
        }
    }

    // The video pane is remembered once, so its player callbacks go through State to reach the
    // functions of the latest composition, which see the current spans and clip.
    val onPieceEnded by rememberUpdatedState<() -> Unit>({ advanceToNextSegment() })
    val onPiecePlaying by rememberUpdatedState<() -> Unit>({ onRecordedClipPlaying() })
    val onPieceFailed by rememberUpdatedState<(String) -> Unit>({ reason -> onRecordedClipFailed(reason) })

    val videoPane = remember(client) {
        movableContentOf { args: VideoPaneRenderArgs ->
            val currentState = args.tileState
            val currentRec = currentState.recState
            val clipPath = currentRec.activeClipPath
            val showingRecordedClip = currentRec.isPlayingRecording && !clipPath.isNullOrBlank()
            val tzOffsetMin = RecProtocol.localTzOffsetMin()

            Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        SurfaceViewRenderer(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            init(WebRtcRuntime.eglContext(ctx), null)
                            setEnableHardwareScaler(true)
                            setMirror(false)
                            setScalingType(
                                if (args.aspectMode == AspectMode.FILL) RendererCommon.ScalingType.SCALE_ASPECT_FILL
                                else RendererCommon.ScalingType.SCALE_ASPECT_FIT
                            )
                            client.attachSink(this)
                        }
                    },
                    update = { view ->
                        client.attachSink(view)
                        view.visibility = if (showingRecordedClip) View.GONE else View.VISIBLE
                        view.setScalingType(
                            if (args.aspectMode == AspectMode.FILL) RendererCommon.ScalingType.SCALE_ASPECT_FILL
                            else RendererCommon.ScalingType.SCALE_ASPECT_FIT
                        )
                    },
                    onRelease = { view ->
                        client.attachSink(null)
                        runCatching { view.release() }
                    },
                )

                // Recorded MP4 Clip Playback via Media3 ExoPlayer
                if (currentRec.isPlayingRecording && !clipPath.isNullOrBlank()) {
                    RecordedClipPlayerView(
                        clipPath = clipPath,
                        clipSeq = currentRec.activeClipSeq,
                        aspectMode = args.aspectMode,
                        muted = args.muted,
                        playbackSpeed = args.playbackSpeed,
                        isPaused = args.clipPaused,
                        onPositionChangedMs = { posMs -> clipPlayOffsetMs = posMs },
                        onClipEnded = { onPieceEnded() },
                        onClipPlaying = { onPiecePlaying() },
                        onClipFailed = { reason -> onPieceFailed(reason) },
                        onPausedBySystem = { clipPaused = true },
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                // A clip the phone could not play: say so instead of leaving the picture black.
                val failure = args.clipFailure
                if (showingRecordedClip && failure != null) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 24.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xCC1C1C1E))
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Text(failure, color = Color(0xFFFF6961), fontSize = 13.sp)
                    }
                }

                // Recording Playback Status Pill (top-left over video stage)
                if (currentRec.isPlayingRecording) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(10.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Color(0xCC14161D))
                            .border(0.5.dp, Color(0x40FFFFFF), RoundedCornerShape(50))
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (currentRec.loadingClip) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(12.dp),
                                strokeWidth = 1.8.dp,
                                color = AppleBlueDark,
                            )
                            val progText = if (currentRec.downloadProgressBytes > 0L) {
                                "Loading clip… ${RecProtocol.formatBytes(currentRec.downloadProgressBytes)}"
                            } else {
                                "Loading clip…"
                            }
                            Text(progText, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(AppleRedDark)
                            )
                            val timeStr = args.playheadEpochMs?.let {
                                RecProtocol.formatLocalTimeHms(it, tzOffsetMin)
                            } ?: ""
                            Text(
                                text = if (timeStr.isNotBlank()) "REC · $timeStr" else "RECORDING",
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }

                // Bottom HUD: Camera label, transport badge, live FPS/resolution/kbps
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .background(Color(0x99000000))
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = buildString {
                            append(source.title)
                            if (currentState.activeChannel.isNotBlank()) append(" · ${currentState.activeChannel}")
                        },
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = if (currentRec.isPlayingRecording) {
                            "${currentRec.transportMode.label} · Recording"
                        } else {
                            listOf(currentState.transportBadge, currentState.statsBadge.ifBlank { currentState.status })
                                .filter { it.isNotBlank() }
                                .joinToString(" · ")
                        },
                        color = when {
                            currentRec.isPlayingRecording -> AppleBlueDark
                            currentState.connected -> AppleGreen
                            else -> Color(0xFFFFD60A)
                        },
                        fontSize = 11.sp,
                        maxLines = 1,
                    )
                }

                // NVR Multi-Channel Picker Pill Bar
                if (args.showChannels && currentState.channels.size > 1) {
                    LazyRow(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 34.dp, start = 8.dp, end = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(currentState.channels) { ch ->
                            val activeCh = ch.name == currentState.activeChannel
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(if (activeCh) AppleBlue else Color(0xCC1E2330))
                                    .clickable { client.switchChannel(ch.name) }
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = buildString {
                                        append(if (ch.res.isNotBlank()) "${ch.name} · ${ch.res}" else ch.name)
                                        if (ch.recording) append(" · REC")
                                        if (ch.ptz && source.camera.canPtz) append(" · PTZ")
                                    },
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = if (activeCh) FontWeight.Bold else FontWeight.Normal,
                                )
                            }
                        }
                    }
                }

                currentState.error?.let { err ->
                    if (!showingRecordedClip) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xCC1C1C1E))
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text(err, color = Color(0xFFFF6961), fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }

    val showTimelineDock = timelineOpen && recAvailable
    val showPtzDock = ptzOpen && ptzAvailable && !showTimelineDock
    val paneArgs = VideoPaneRenderArgs(
        aspectMode = aspectMode,
        tileState = tileState,
        showChannels = showChannelBar && !showTimelineDock,
        muted = muted,
        playbackSpeed = playbackSpeed,
        clipPaused = clipPaused,
        playheadEpochMs = playheadEpochMs,
        clipFailure = clipFailure,
    )

    // One definition for both layouts below, so the bar cannot be left out of either of them.
    val deviceControlsBar: @Composable () -> Unit = {
        if (isSingleView && (tileState.effectiveDeviceCaps != null || tileState.liveEvents.isNotEmpty())) {
            DeviceControlsBar(
                caps = tileState.effectiveDeviceCaps,
                state = tileState.effectiveDeviceState,
                liveEvents = tileState.liveEvents,
                canControl = source.camera.canPtz,
                isOwner = source.camera.isOwner,
                notice = tileState.ctrlNotice,
                noticeIsError = tileState.ctrlNoticeIsError,
                onSendControl = { action, params -> client.sendDeviceControl(action, params) },
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        val isLandscapeDock = maxWidth >= 600.dp && maxWidth > maxHeight
        if (isLandscapeDock && showPtzDock) {
            Row(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        videoPane(paneArgs)
                    }
                    deviceControlsBar()
                }
                PtzControlDock(
                    caps = effectivePtzCaps,
                    ptzState = tileState.ptzState,
                    isOwner = source.camera.isOwner,
                    isLandscapeDock = true,
                    onStartMove = { dir, spd -> client.startPtzMove(dir, spd) },
                    onStopMove = { client.stopPtzMove(forceSendStop = true) },
                    onStopMoveIfActive = { client.stopPtzMove(forceSendStop = false) },
                    onHome = { spd -> client.ptzHome(spd) },
                    onSetHome = { client.ptzSetHome() },
                    onPresetGoto = { tok, spd -> client.ptzPresetGoto(tok, spd) },
                    onPresetSet = { tok -> client.ptzPresetSet(tok) },
                    onPresetRemove = { tok -> client.ptzPresetRemove(tok) },
                    onCalibrate = { client.ptzCalibrate() },
                    onCalibrateAbort = { client.ptzCalibrateAbort() },
                    onClose = { onPtzOpenChange(false) },
                    modifier = Modifier.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {},
                )
            }
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    videoPane(paneArgs)
                }
                deviceControlsBar()
                if (showTimelineDock) {
                    TimelineControlDock(
                        allowedWindow = source.camera.recWindow,
                        recState = recState,
                        playheadEpochMs = playheadEpochMs,
                        playbackSpeed = playbackSpeed,
                        isPaused = clipPaused,
                        isCompactLandscape = isLandscapeDock,
                        onSelectDate = { dateStr -> client.requestRecTimeline(dateStr) },
                        onRefreshDays = { client.requestRecDays() },
                        onSeekAndPlay = { targetMs -> startRecordingAt(targetMs) },
                        onGoLive = { leaveRecordings() },
                        onTogglePause = { clipPaused = !clipPaused },
                        onSpeedChange = { playbackSpeed = it },
                        onExportClip = { startMs ->
                            client.playRecording(
                                startIso = RecProtocol.formatIso8601Utc(safeStartFor(startMs)),
                                durationSec = RecProtocol.EXPORT_CLIP_DURATION_SEC,
                                withAudio = true,
                                download = true,
                            )
                        },
                        onClose = {
                            leaveRecordings()
                            onTimelineOpenChange(false)
                        },
                        modifier = Modifier.clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {},
                    )
                } else if (showPtzDock) {
                    PtzControlDock(
                        caps = effectivePtzCaps,
                        ptzState = tileState.ptzState,
                        isOwner = source.camera.isOwner,
                        isLandscapeDock = false,
                        onStartMove = { dir, spd -> client.startPtzMove(dir, spd) },
                        onStopMove = { client.stopPtzMove(forceSendStop = true) },
                        onStopMoveIfActive = { client.stopPtzMove(forceSendStop = false) },
                        onHome = { spd -> client.ptzHome(spd) },
                        onSetHome = { client.ptzSetHome() },
                        onPresetGoto = { tok, spd -> client.ptzPresetGoto(tok, spd) },
                        onPresetSet = { tok -> client.ptzPresetSet(tok) },
                        onPresetRemove = { tok -> client.ptzPresetRemove(tok) },
                        onCalibrate = { client.ptzCalibrate() },
                        onCalibrateAbort = { client.ptzCalibrateAbort() },
                        onClose = { onPtzOpenChange(false) },
                        modifier = Modifier.clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {},
                    )
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun LocalRtspTile(
    source: WallSource.LocalRtsp,
    active: Boolean,
    preferHd: Boolean,
    aspectMode: AspectMode,
    muted: Boolean,
    reconnectNonce: Int,
) {
    val context = LocalContext.current
    val rtspPlayer = remember(source.id) {
        RtspTilePlayer(
            context = context,
            profile = source.profile,
            preferHd = preferHd,
            initialMuted = muted,
        )
    }
    val tileState by rtspPlayer.state.collectAsState()

    DisposableEffect(rtspPlayer) {
        onDispose { rtspPlayer.release() }
    }
    LaunchedEffect(active, preferHd, reconnectNonce) {
        if (active) {
            rtspPlayer.start(preferHd)
        } else {
            rtspPlayer.pause()
        }
    }
    LaunchedEffect(muted) {
        rtspPlayer.setMuted(muted)
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                PlayerView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    useController = false
                    player = rtspPlayer.player
                    resizeMode = if (aspectMode == AspectMode.FILL) {
                        AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    } else {
                        AspectRatioFrameLayout.RESIZE_MODE_FIT
                    }
                }
            },
            update = { view ->
                if (view.player !== rtspPlayer.player) {
                    view.player = rtspPlayer.player
                }
                view.resizeMode = if (aspectMode == AspectMode.FILL) {
                    AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                } else {
                    AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
            },
            onRelease = { view -> view.player = null },
        )

        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(Color(0x99000000))
                .padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = source.title,
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = listOf(
                    "RTSP ${tileState.transport.label}",
                    tileState.resolution,
                    tileState.status,
                ).filter { it.isNotBlank() }.joinToString(" · "),
                color = if (tileState.playing) AppleGreen else Color(0xFFFFD60A),
                fontSize = 11.sp,
                maxLines = 1,
            )
        }

        tileState.error?.let { err ->
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xCC1C1C1E))
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Text(err, color = Color(0xFFFF6961), fontSize = 13.sp)
            }
        }
    }
}
