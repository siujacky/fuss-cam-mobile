package us.fusscam.app.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import us.fusscam.app.data.LanRtspProfile
import us.fusscam.app.data.RtspTransport
import us.fusscam.app.data.WallStateLogic

data class RtspTileState(
    val status: String = "Connecting…",
    val playing: Boolean = false,
    val resolution: String = "",
    val transport: RtspTransport = RtspTransport.TCP,
    val error: String? = null,
)

/**
 * Isolated per-tile Media3 ExoPlayer RTSP controller.
 * - Independent coroutine & bounded exponential backoff retry per tile so one unreachable camera
 *   never blocks exiting the wall or stalls sibling tiles.
 * - Tuned low-latency buffers for CCTV streams and clean release on exit/background.
 */
@OptIn(UnstableApi::class)
class RtspTilePlayer(
    context: Context,
    private val profile: LanRtspProfile,
    preferHd: Boolean,
    initialMuted: Boolean,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(RtspTileState(transport = profile.transport))
    val state: StateFlow<RtspTileState> = _state.asStateFlow()

    private var retryAttempt = 0
    private var retryJob: Job? = null
    private var released = false
    private var currentHd = preferHd
    private var fallbackToSub = false

    val player: ExoPlayer = ExoPlayer.Builder(
        context.applicationContext,
        DefaultRenderersFactory(context.applicationContext)
            .setEnableDecoderFallback(true),
    )
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    MIN_BUFFER_MS,
                    MAX_BUFFER_MS,
                    BUFFER_FOR_PLAYBACK_MS,
                    BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
                )
                .build()
        )
        .build()
        .apply {
            volume = if (initialMuted) 0f else 1f
            playWhenReady = true
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    when (playbackState) {
                        Player.STATE_BUFFERING -> {
                            _state.value = _state.value.copy(status = "Buffering…", playing = false)
                        }
                        Player.STATE_READY -> {
                            retryAttempt = 0
                            _state.value = _state.value.copy(status = "Live", playing = true, error = null)
                        }
                        Player.STATE_ENDED -> {
                            scheduleReconnect("Stream ended")
                        }
                        else -> {}
                    }
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        _state.value = _state.value.copy(
                            resolution = "${videoSize.width}×${videoSize.height}",
                        )
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    val isDecoderErr = error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED
                    if (isDecoderErr && currentHd && !fallbackToSub &&
                        profile.mainUrl.isNotBlank() && profile.subUrl != profile.mainUrl
                    ) {
                        fallbackToSub = true
                        start(preferHd = false)
                        return
                    }
                    scheduleReconnect(error.errorCodeName)
                }
            })
        }

    fun start(preferHd: Boolean = currentHd) {
        if (released) return
        currentHd = preferHd && !fallbackToSub
        retryJob?.cancel()
        val url = profile.urlFor(currentHd)
        if (!WallStateLogic.isValidRtspUrl(url)) {
            _state.value = _state.value.copy(
                status = "Invalid RTSP URL",
                playing = false,
                error = "URL must start with rtsp:// or rtsps://",
            )
            return
        }
        _state.value = _state.value.copy(status = "Connecting…", playing = false, error = null)
        runCatching {
            val source = RtspMediaSource.Factory()
                .setForceUseRtpTcp(profile.transport == RtspTransport.TCP)
                .setTimeoutMs(8000L)
                .createMediaSource(MediaItem.fromUri(url))
            player.setMediaSource(source)
            player.prepare()
            player.playWhenReady = true
        }.onFailure { err ->
            scheduleReconnect(err.message ?: "RTSP error")
        }
    }

    fun pause() {
        if (released) return
        retryJob?.cancel()
        retryJob = null
        runCatching {
            player.playWhenReady = false
            player.stop()
        }
        _state.value = _state.value.copy(status = "Paused", playing = false)
    }

    fun setMuted(muted: Boolean) {
        if (!released) player.volume = if (muted) 0f else 1f
    }

    private fun scheduleReconnect(reason: String) {
        if (released) return
        val backoff = WallStateLogic.boundedBackoffMs(retryAttempt++)
        _state.value = _state.value.copy(
            status = "Retrying (${backoff / 1000}s)…",
            playing = false,
            error = reason,
        )
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(backoff)
            if (!released) start(currentHd)
        }
    }

    fun release() {
        released = true
        retryJob?.cancel()
        scope.cancel()
        runCatching {
            player.stop()
            player.release()
        }
    }

    companion object {
        const val MIN_BUFFER_MS = 600
        const val MAX_BUFFER_MS = 2000
        const val BUFFER_FOR_PLAYBACK_MS = 250
        const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 500
    }
}
