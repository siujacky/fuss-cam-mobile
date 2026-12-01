package us.fusscam.app.ui

import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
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
import us.fusscam.app.data.FussCamApi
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

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> lifecycleActive = true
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

    // Layered Back navigation: exit immersive -> unfocus tile to wall -> exit player
    BackHandler {
        when {
            immersive -> {
                immersive = false
                showOverlay = true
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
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
                                            preferHd = isSingleView,
                                            aspectMode = aspectMode,
                                            muted = muted || !isSingleView,
                                            reconnectNonce = reconnectNonce,
                                            showChannelBar = isSingleView && (!immersive || showOverlay),
                                        )
                                        is WallSource.LocalRtsp -> LocalRtspTile(
                                            source = src,
                                            preferHd = isSingleView,
                                            aspectMode = aspectMode,
                                            muted = muted || !isSingleView,
                                            reconnectNonce = reconnectNonce,
                                        )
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

                // Floating Immersive Overlay Controls (large touch targets: Back, Layout, Fit/Fill, Audio, Exit Fullscreen)
                if (immersive && showOverlay) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .background(Color(0xAA000000))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        FilledTonalButton(
                            onClick = {
                                immersive = false
                                showOverlay = true
                            },
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = Color(0xCC242938),
                                contentColor = Color.White,
                            ),
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Back", fontWeight = FontWeight.SemiBold)
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (sources.size > 1) {
                                FilledTonalButton(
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
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = Color(0xCC242938),
                                        contentColor = Color.White,
                                    ),
                                ) {
                                    Icon(Icons.Default.GridView, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(if (focusedId != null) "Wall" else layout.label)
                                }
                            }
                            FilledTonalButton(
                                onClick = {
                                    val next = if (aspectMode == AspectMode.FIT) AspectMode.FILL else AspectMode.FIT
                                    aspectMode = next
                                    onAspectChanged(next)
                                },
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = Color(0xCC242938),
                                    contentColor = Color.White,
                                ),
                            ) {
                                Icon(Icons.Default.AspectRatio, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(aspectMode.label)
                            }
                            FilledTonalButton(
                                onClick = { muted = !muted },
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = Color(0xCC242938),
                                    contentColor = if (muted) Color.White else AppleGreen,
                                ),
                            ) {
                                Icon(
                                    if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                                    contentDescription = "Audio",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            FilledTonalButton(
                                onClick = {
                                    immersive = false
                                    showOverlay = true
                                },
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = Color(0xCC242938),
                                    contentColor = Color.White,
                                ),
                            ) {
                                Icon(Icons.Default.FullscreenExit, contentDescription = "Exit Fullscreen", modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CloudWebRtcTile(
    api: FussCamApi,
    source: WallSource.CloudWebRtc,
    preferHd: Boolean,
    aspectMode: AspectMode,
    muted: Boolean,
    reconnectNonce: Int,
    showChannelBar: Boolean,
) {
    val context = LocalContext.current
    val client = remember(source.id) {
        WebRtcCameraClient(
            context = context,
            api = api,
            camera = source.camera,
            preferHd = preferHd,
            initialChannel = source.initialChannel,
            initialMuted = muted,
        )
    }
    val tileState by client.state.collectAsState()

    DisposableEffect(client) {
        client.start()
        onDispose { client.close() }
    }
    LaunchedEffect(muted) { client.setMuted(muted) }
    LaunchedEffect(reconnectNonce) {
        if (reconnectNonce > 0) client.start()
    }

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
                        if (aspectMode == AspectMode.FILL) RendererCommon.ScalingType.SCALE_ASPECT_FILL
                        else RendererCommon.ScalingType.SCALE_ASPECT_FIT
                    )
                    client.attachSink(this)
                }
            },
            update = { view ->
                view.setScalingType(
                    if (aspectMode == AspectMode.FILL) RendererCommon.ScalingType.SCALE_ASPECT_FILL
                    else RendererCommon.ScalingType.SCALE_ASPECT_FIT
                )
            },
            onRelease = { view ->
                client.attachSink(null)
                runCatching { view.release() }
            },
        )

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
                    if (tileState.activeChannel.isNotBlank()) append(" · ${tileState.activeChannel}")
                },
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = listOf(tileState.transportBadge, tileState.statsBadge.ifBlank { tileState.status })
                    .filter { it.isNotBlank() }
                    .joinToString(" · "),
                color = if (tileState.connected) AppleGreen else Color(0xFFFFD60A),
                fontSize = 11.sp,
                maxLines = 1,
            )
        }

        // NVR Multi-Channel Picker Pill Bar (cam1 2560x1920 <-> cam1_sub 960x720)
        if (showChannelBar && tileState.channels.size > 1) {
            LazyRow(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 34.dp, start = 8.dp, end = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(tileState.channels) { ch ->
                    val active = ch.name == tileState.activeChannel
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(18.dp))
                            .background(if (active) AppleBlue else Color(0xCC1E2330))
                            .clickable { client.switchChannel(ch.name) }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = if (ch.res.isNotBlank()) "${ch.name} · ${ch.res}" else ch.name,
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                        )
                    }
                }
            }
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

@OptIn(UnstableApi::class)
@Composable
private fun LocalRtspTile(
    source: WallSource.LocalRtsp,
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
        rtspPlayer.start(preferHd)
        onDispose { rtspPlayer.release() }
    }
    LaunchedEffect(preferHd, reconnectNonce) {
        rtspPlayer.start(preferHd)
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
    }
}
