package us.fusscam.app.data

import java.util.UUID

data class UserProfile(
    val userHash: String,
    val emailHint: String,
    val isVip: Boolean,
    val isOwner: Boolean,
    val allowTurn: Boolean,
    val allowWsFmp4: Boolean,
    val dailyMinutesLimit: Int,
    val usedSecToday: Int,
    val remainingSecToday: Int,
)

data class CameraItem(
    val camId: String,
    val label: String,
    val role: String, // "owner" | "shared"
    val scope: String,
    val streamModes: String,
    val allowedChannels: String,
    val online: Boolean,
) {
    val isNvr: Boolean get() = streamModes.contains("nvr")
    val supportsWebRtc: Boolean get() = streamModes.contains("webrtc")
}

data class NvrChannel(
    val name: String,
    val res: String = "",
    val online: Boolean = true,
    val audio: Boolean = false,
)

data class IceConfig(
    val mode: String,
    val vipTurn: Boolean,
    val remainingSec: Int,
    val iceServers: List<IceServerEntry>,
)

data class IceServerEntry(
    val urls: List<String>,
    val username: String? = null,
    val credential: String? = null,
)

data class LiveWatcher(
    val camId: String,
    val camLabel: String,
    val isNvr: Boolean,
    val peerId: String,
    val viewerHashPrefix: String,
    val viewerHint: String,
    val isOwner: Boolean,
    val plane: String,
    val mode: String,
    val channel: String,
    val connectedAtMs: Long,
)

data class ShareItem(
    val shareId: String,
    val recipientPrefix: String,
    val recipientHint: String,
    val claimed: Boolean,
    val claimedPrefix: String?,
    val claimedHint: String,
    val scope: String,
    val allowedChannels: String,
    val allowOwnerVip: Boolean,
)

data class ShareCreateResult(
    val shareId: String,
    val inviteCode: String,
    val inviteUrl: String,
    val delivered: Boolean,
    val provider: String,
)

enum class RtspTransport(val label: String) {
    TCP("TCP"),
    UDP("UDP"),
}

data class LanRtspProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val subUrl: String,
    val mainUrl: String = "",
    val transport: RtspTransport = RtspTransport.TCP,
    val enabledOnWall: Boolean = true,
) {
    fun urlFor(preferHd: Boolean): String {
        return if (preferHd && mainUrl.isNotBlank()) mainUrl.trim() else subUrl.trim()
    }
}

enum class WallLayout(val cols: Int, val maxTiles: Int, val label: String) {
    SINGLE(1, 1, "1×1"),
    QUAD(2, 4, "2×2"),
    NINE(3, 9, "3×3"),
    SIXTEEN(4, 16, "4×4"),
}

enum class AspectMode(val label: String) {
    FIT("Fit"),
    FILL("Fill"),
}

sealed class WallSource {
    abstract val id: String
    abstract val title: String

    data class CloudWebRtc(
        val camera: CameraItem,
        val initialChannel: String = "",
    ) : WallSource() {
        override val id: String get() = "cloud:${camera.camId}"
        override val title: String get() = camera.label
    }

    data class LocalRtsp(
        val profile: LanRtspProfile,
    ) : WallSource() {
        override val id: String get() = "rtsp:${profile.id}"
        override val title: String get() = profile.name
    }
}

object WallStateLogic {
    /**
     * Selects the best channel name for multi-tile walls (prefers *_sub) vs focused HD view.
     */
    fun preferredChannel(channels: List<NvrChannel>, preferHd: Boolean, requested: String = ""): String {
        if (requested.isNotBlank() && channels.any { it.name == requested }) return requested
        val online = channels.filter { it.online }.ifEmpty { channels }
        if (online.isEmpty()) return requested
        return if (preferHd) {
            online.firstOrNull { !it.name.endsWith("_sub", ignoreCase = true) }?.name
                ?: online.first().name
        } else {
            online.firstOrNull { it.name.endsWith("_sub", ignoreCase = true) }?.name
                ?: online.first().name
        }
    }

    /**
     * Parses a Fuss-Cam QR payload or raw 8-char OTP into (kind, code).
     * Supports https://fuss-cam.us/#claim=XXXX-XXXX, #share=XXXX-XXXX, or raw OTP.
     */
    fun parseQrCode(raw: String): Pair<String, String> {
        val trimmed = raw.trim()
        val claimIdx = trimmed.indexOf("#claim=")
        if (claimIdx >= 0) return "claim" to trimmed.substring(claimIdx + 7).trim()
        val shareIdx = trimmed.indexOf("#share=")
        if (shareIdx >= 0) return "share" to trimmed.substring(shareIdx + 7).trim()
        return "raw" to trimmed
    }

    fun boundedBackoffMs(attempt: Int): Long {
        val clamped = attempt.coerceIn(0, 4)
        return (2000L shl clamped).coerceAtMost(20_000L)
    }
}
