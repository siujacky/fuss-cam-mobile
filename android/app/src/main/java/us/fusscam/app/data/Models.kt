package us.fusscam.app.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.math.roundToInt

enum class RecWindow(
    val wireValue: String,
    val hours: Int,
    val allowRecordings: Boolean,
    val label: String,
    val shortLabel: String,
    val compactLabel: String,
    val historyBadge: String,
) {
    NONE("none", 0, false, "Off (Live only)", "Off", "Off", "Live only"),
    HOURS_24("24h", 24, true, "24 hours", "24h", "24h", "Last 24h"),
    DAYS_7("7d", 168, true, "1 week", "1 week", "1w", "Last 1w"),
    DAYS_30("30d", 720, true, "1 month", "1 month", "1m", "Last 1m"),
    ALL("all", -1, true, "All recordings", "All", "All", "All History"),
    ;

    val rank: Int
        get() = when (this) {
            NONE -> 0
            HOURS_24 -> 1
            DAYS_7 -> 2
            DAYS_30 -> 3
            ALL -> 4
        }

    companion object {
        fun fromWireOrNull(raw: String?): RecWindow? = when (raw?.trim()?.lowercase(Locale.US)) {
            "none", "off" -> NONE
            "24h", "1d" -> HOURS_24
            "7d", "1w" -> DAYS_7
            "30d", "1m" -> DAYS_30
            "all" -> ALL
            else -> null
        }

        fun fromHoursOrNull(hours: Int?): RecWindow? = when {
            hours == null -> null
            hours < 0 -> ALL
            hours == 0 -> NONE
            hours <= 24 -> HOURS_24
            hours <= 168 -> DAYS_7
            hours <= 720 -> DAYS_30
            else -> ALL
        }

        fun resolve(
            rawWindow: String?,
            rawHours: Int?,
            allowRecordings: Boolean?,
            isOwner: Boolean = false,
        ): RecWindow {
            if (allowRecordings == false) return NONE
            fromWireOrNull(rawWindow)?.let { return it }
            fromHoursOrNull(rawHours)?.let { return it }
            return when {
                isOwner -> ALL
                allowRecordings == true -> ALL
                else -> NONE
            }
        }

        fun filterOptionsFor(allowed: RecWindow): List<RecWindow> = when (allowed) {
            NONE -> emptyList()
            HOURS_24 -> listOf(HOURS_24)
            DAYS_7 -> listOf(HOURS_24, DAYS_7)
            DAYS_30 -> listOf(HOURS_24, DAYS_7, DAYS_30)
            ALL -> listOf(HOURS_24, DAYS_7, DAYS_30, ALL)
        }
    }
}

enum class ShareDuration(
    val expiresInHours: Int?,
    val label: String,
    val shortLabel: String,
) {
    FOREVER(null, "All (Until revoked)", "Until revoked"),
    HOURS_24(24, "24 hours", "24 hours"),
    DAYS_7(168, "1 week", "1 week"),
    DAYS_30(720, "1 month", "1 month"),
    ;
}

enum class RecZoomLevel(
    val label: String,
    val windowSec: Double,
) {
    HOURS_24("24h", 24 * 3600.0),
    HOURS_6("6h", 6 * 3600.0),
    HOUR_1("1h", 3600.0),
    MIN_15("15m", 15 * 60.0),
    ;
}

enum class RecTransportMode(val label: String) {
    P2P_DC("P2P $0"),
    VIP_RELAY("VIP Relay"),
    CONNECTING("Connecting…"),
}

data class RecordingSpan(
    val startIso: String,
    val durationSec: Double,
    val tier: String,
    val startEpochMs: Long,
) {
    val endEpochMs: Long
        get() = startEpochMs + (durationSec * 1000.0).toLong()
}

data class RecDaysResult(
    val reqId: String = "",
    val channel: String = "",
    val ok: Boolean = false,
    val dates: List<String> = emptyList(),
    val tzOffset: String = "",
    val totalSpans: Int = 0,
    val error: String = "",
)

data class RecTimelineResult(
    val reqId: String = "",
    val channel: String = "",
    val date: String = "",
    val ok: Boolean = false,
    val tzOffset: String = "",
    val spans: List<RecordingSpan> = emptyList(),
    val error: String = "",
)

data class RecMeta(
    val reqId: String = "",
    val channel: String = "",
    val startIso: String = "",
    val durationSec: Double = 0.0,
    val mime: String = "video/mp4",
    val hasAudio: Boolean = false,
    val download: Boolean = false,
    val chunkSize: Int = 16384,
)

data class FrpbFrame(
    val reqId: String,
    val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FrpbFrame) return false
        return reqId == other.reqId && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int = 31 * reqId.hashCode() + payload.contentHashCode()
}

/**
 * Whether recorded clips are fetched with sound after one would not play on this phone.
 *
 * A clip with sound that fails is fetched once more without sound, since the phone may not play
 * the camera's sound format. If that copy plays, sound was the cause, and later pieces skip sound
 * so that each one does not fail first. A clip without sound that fails is final.
 */
class ClipSoundFallback {
    var withSound: Boolean = true
        private set
    private var retryingWithoutSound = false

    /** True when the clip that failed should be fetched again, without sound. */
    fun shouldRetryWithoutSound(failedClipHadSound: Boolean): Boolean {
        retryingWithoutSound = failedClipHadSound
        return failedClipHadSound
    }

    fun clipPlaying(hadSound: Boolean) {
        if (retryingWithoutSound && !hadSound) withSound = false
        retryingWithoutSound = false
    }

    /** Back to sound, e.g. after going live or switching channel. */
    fun reset() {
        withSound = true
        retryingWithoutSound = false
    }
}

/**
 * How a recorded clip uses sound. A clip with sound takes the audio focus, so other apps pause or
 * lower their sound and a phone call pauses the clip; a muted clip leaves other apps alone.
 */
data class ClipSoundSettings(val volume: Float, val takesAudioFocus: Boolean)

data class RecTimelineUiState(
    val loadingDays: Boolean = false,
    val loadingTimeline: Boolean = false,
    val loadingClip: Boolean = false,
    val exportingClip: Boolean = false,
    val availableDates: List<String> = emptyList(),
    val selectedDate: String? = null,
    val spans: List<RecordingSpan> = emptyList(),
    val totalSpans: Int = 0,
    val isPlayingRecording: Boolean = false,
    val activeClipPath: String? = null,
    val activeClipStartIso: String? = null,
    val activeClipStartEpochMs: Long? = null,
    val activeClipDurationSec: Double = 0.0,
    val activeClipHasAudio: Boolean = false,
    val activeClipSeq: Long = 0L,
    val downloadProgressBytes: Long = 0L,
    val exportedClipPath: String? = null,
    val exportSeq: Long = 0L,
    val dataChannelOpen: Boolean = false,
    val transportMode: RecTransportMode = RecTransportMode.CONNECTING,
    val statusNotice: String? = null,
    val noticeIsError: Boolean = false,
    val noticeSeq: Long = 0L,
)

object RecProtocol {
    const val DATA_CHANNEL_LABEL = "fuss-rec"
    const val MAX_CLIP_BYTES = 32L * 1024L * 1024L
    // The link program on the NVR reads a whole clip under one 25 s limit, so playback pieces stay
    // at 20 s or less until every NVR runs the updated one.
    const val DEFAULT_PLAY_DURATION_SEC = 20.0
    const val AUTO_ADVANCE_DURATION_SEC = 20.0
    const val EXPORT_CLIP_DURATION_SEC = 30.0

    /** Footage can begin up to this long after a span's listed start (see [safeStartMs]). */
    const val SAFE_START_MARGIN_MS = 1_000L

    private val DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val SHORT_DATE_FMT = DateTimeFormatter.ofPattern("MMM d", Locale.US)

    fun localTzOffsetMin(nowMs: Long = System.currentTimeMillis()): Int {
        return TimeZone.getDefault().getOffset(nowMs) / 60_000
    }

    fun parseIso8601UtcMs(iso: String?): Long? {
        val trimmed = iso?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrNull()
    }

    fun formatIso8601Utc(epochMs: Long): String {
        return DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(epochMs))
    }

    fun localDayBoundsEpochMs(dateStr: String, tzOffsetMin: Int): Pair<Long, Long>? {
        if (!DATE_REGEX.matches(dateStr.trim())) return null
        val localDate = runCatching { LocalDate.parse(dateStr.trim()) }.getOrNull() ?: return null
        val utcMidnightMs = localDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val startMs = utcMidnightMs - tzOffsetMin.toLong() * 60_000L
        return startMs to (startMs + 86_400_000L)
    }

    fun formatLocalTimeHms(epochMs: Long, tzOffsetMin: Int): String {
        val zone = ZoneOffset.ofTotalSeconds(tzOffsetMin * 60)
        val dt = Instant.ofEpochMilli(epochMs).atOffset(zone)
        return String.format(Locale.US, "%02d:%02d:%02d", dt.hour, dt.minute, dt.second)
    }

    fun formatLocalTimeHm(epochMs: Long, tzOffsetMin: Int): String {
        val zone = ZoneOffset.ofTotalSeconds(tzOffsetMin * 60)
        val dt = Instant.ofEpochMilli(epochMs).atOffset(zone)
        return String.format(Locale.US, "%02d:%02d", dt.hour, dt.minute)
    }

    fun formatDateChipLabel(dateStr: String, nowMs: Long = System.currentTimeMillis(), tzOffsetMin: Int = localTzOffsetMin(nowMs)): String {
        val parsed = runCatching { LocalDate.parse(dateStr.trim()) }.getOrNull() ?: return dateStr
        val zone = ZoneOffset.ofTotalSeconds(tzOffsetMin * 60)
        val today = Instant.ofEpochMilli(nowMs).atOffset(zone).toLocalDate()
        return when (parsed) {
            today -> "Today"
            today.minusDays(1) -> "Yesterday"
            else -> parsed.format(SHORT_DATE_FMT)
        }
    }

    fun earliestAllowedEpochMs(window: RecWindow, nowMs: Long = System.currentTimeMillis()): Long? = when (window) {
        RecWindow.ALL -> null
        RecWindow.NONE -> Long.MAX_VALUE
        else -> nowMs - window.hours.toLong() * 3_600_000L
    }

    fun effectiveWindow(allowed: RecWindow, selectedFilter: RecWindow): RecWindow {
        return if (selectedFilter.rank <= allowed.rank) selectedFilter else allowed
    }

    fun filterDatesForWindow(
        dates: List<String>,
        window: RecWindow,
        nowMs: Long = System.currentTimeMillis(),
        tzOffsetMin: Int = localTzOffsetMin(nowMs),
    ): List<String> {
        val valid = dates.filter { DATE_REGEX.matches(it.trim()) }.map { it.trim() }.distinct()
        if (window == RecWindow.NONE) return emptyList()
        val earliest = earliestAllowedEpochMs(window, nowMs) ?: return valid
        return valid.filter { dateStr ->
            val bounds = localDayBoundsEpochMs(dateStr, tzOffsetMin) ?: return@filter false
            bounds.second > earliest
        }
    }

    fun filterSpansForWindow(
        spans: List<RecordingSpan>,
        window: RecWindow,
        nowMs: Long = System.currentTimeMillis(),
    ): List<RecordingSpan> {
        if (window == RecWindow.NONE) return emptyList()
        val earliest = earliestAllowedEpochMs(window, nowMs) ?: return spans
        return spans.mapNotNull { span ->
            val endMs = span.endEpochMs
            if (endMs <= earliest) return@mapNotNull null
            if (span.startEpochMs >= earliest) {
                span
            } else {
                val clippedDur = ((endMs - earliest).coerceAtLeast(1000L)) / 1000.0
                span.copy(
                    startIso = formatIso8601Utc(earliest),
                    durationSec = clippedDur,
                    startEpochMs = earliest,
                )
            }
        }
    }

    fun clampEpochMsToWindow(
        epochMs: Long,
        window: RecWindow,
        nowMs: Long = System.currentTimeMillis(),
    ): Long? {
        if (window == RecWindow.NONE) return null
        val earliest = earliestAllowedEpochMs(window, nowMs) ?: return epochMs
        return epochMs.coerceAtLeast(earliest)
    }

    /**
     * The moment to ask the NVR for when playback should begin at [requestedMs].
     *
     * The NVR lists span starts cut down to whole seconds, so footage listed at 10:00:00 may only
     * begin at 10:00:00.27, and asking for an earlier moment gets "no footage". So this is the later
     * of the requested second and one second after the start of the span that holds it; a moment in
     * a gap moves to one second into the next span. Spans too short for that are skipped.
     * Returns null when nothing is recorded at or after [requestedMs].
     */
    fun safeStartMs(requestedMs: Long, spans: List<RecordingSpan>): Long? {
        val requestedSecondMs = Math.floorDiv(requestedMs, 1000L) * 1000L
        for (span in spans.sortedBy { it.startEpochMs }) {
            val earliestSafeMs = span.startEpochMs + SAFE_START_MARGIN_MS
            if (earliestSafeMs >= span.endEpochMs || requestedMs >= span.endEpochMs) continue
            return maxOf(requestedSecondMs, earliestSafeMs)
        }
        return null
    }

    /**
     * Where the piece after one that started at [pieceStartMs] and lasted [pieceDurationSec] should
     * start: straight after it while the recording goes on, else one second into the next span.
     * Always at least a second later than [pieceStartMs], so playback never asks for the same piece
     * again. Returns null when nothing is recorded after it.
     */
    fun nextPieceStartMs(pieceStartMs: Long, pieceDurationSec: Double, spans: List<RecordingSpan>): Long? {
        // At most a day, so a nonsense length cannot overflow the sum.
        val stepMs = (pieceDurationSec * 1000.0).toLong().coerceIn(1000L, 86_400_000L)
        return safeStartMs(pieceStartMs + stepMs, spans)
    }

    fun findSpanAtOrAfter(spans: List<RecordingSpan>, targetMs: Long): RecordingSpan? {
        if (spans.isEmpty()) return null
        val sorted = spans.sortedBy { it.startEpochMs }
        sorted.firstOrNull { targetMs >= it.startEpochMs && targetMs < it.endEpochMs }?.let { return it }
        sorted.firstOrNull { it.startEpochMs >= targetMs }?.let { return it }
        return sorted.last()
    }

    fun buildRecDaysJson(
        reqId: String,
        channel: String,
        tzOffsetMin: Int = localTzOffsetMin(),
    ): JSONObject {
        val obj = JSONObject()
            .put("type", "rec_days")
            .put("req_id", reqId.trim())
            .put("tz_offset_min", tzOffsetMin)
        val cleanCh = channel.trim()
        if (cleanCh.isNotEmpty()) obj.put("channel", cleanCh)
        return obj
    }

    fun buildRecTimelineJson(
        reqId: String,
        channel: String,
        date: String,
        tzOffsetMin: Int = localTzOffsetMin(),
    ): JSONObject {
        val obj = JSONObject()
            .put("type", "rec_timeline")
            .put("req_id", reqId.trim())
            .put("date", date.trim())
            .put("tz_offset_min", tzOffsetMin)
        val cleanCh = channel.trim()
        if (cleanCh.isNotEmpty()) obj.put("channel", cleanCh)
        return obj
    }

    fun buildRecPlayJson(
        reqId: String,
        channel: String,
        startIso: String,
        durationSec: Double = DEFAULT_PLAY_DURATION_SEC,
        audio: Boolean = true,
        download: Boolean = false,
    ): JSONObject {
        val clampedDur = durationSec.coerceIn(1.0, 300.0)
        val obj = JSONObject()
            .put("type", "rec_play")
            .put("req_id", reqId.trim())
            .put("start", startIso.trim())
            .put("audio", audio)
            .put("download", download)
        if (clampedDur == clampedDur.toInt().toDouble()) {
            obj.put("duration", clampedDur.toInt())
        } else {
            obj.put("duration", (clampedDur * 100.0).roundToInt() / 100.0)
        }
        val cleanCh = channel.trim()
        if (cleanCh.isNotEmpty()) obj.put("channel", cleanCh)
        return obj
    }

    fun buildRecAbortJson(reqId: String): JSONObject {
        return JSONObject()
            .put("type", "rec_abort")
            .put("req_id", reqId.trim())
    }

    fun parseRecDaysResult(msg: JSONObject): RecDaysResult {
        val datesArr = msg.optJSONArray("dates")
        val dates = mutableListOf<String>()
        if (datesArr != null) {
            for (i in 0 until datesArr.length()) {
                if (!datesArr.isNull(i)) {
                    val d = datesArr.optString(i, "").trim()
                    if (DATE_REGEX.matches(d)) dates.add(d)
                }
            }
        }
        return RecDaysResult(
            reqId = if (msg.isNull("req_id")) "" else msg.optString("req_id", "").trim(),
            channel = if (msg.isNull("channel")) "" else msg.optString("channel", "").trim(),
            ok = msg.optBoolean("ok", false),
            dates = dates.distinct().sortedDescending(),
            tzOffset = if (msg.isNull("tz_offset")) "" else msg.optString("tz_offset", "").trim(),
            totalSpans = msg.optInt("total_spans", 0),
            error = if (msg.isNull("error")) "" else msg.optString("error", "").trim(),
        )
    }

    fun parseRecTimelineResult(msg: JSONObject): RecTimelineResult {
        val spansArr = msg.optJSONArray("spans")
        val spans = mutableListOf<RecordingSpan>()
        if (spansArr != null) {
            for (i in 0 until spansArr.length()) {
                val s = spansArr.optJSONObject(i) ?: continue
                val startIso = if (s.isNull("start")) "" else s.optString("start", "").trim()
                val startMs = parseIso8601UtcMs(startIso) ?: continue
                val dur = s.optDouble("duration", 0.0)
                if (!dur.isFinite() || dur <= 0.0) continue
                val tier = (if (s.isNull("tier")) "" else s.optString("tier", "ssd"))
                    .trim()
                    .lowercase(Locale.US)
                    .ifBlank { "ssd" }
                spans.add(
                    RecordingSpan(
                        startIso = startIso,
                        durationSec = dur,
                        tier = tier,
                        startEpochMs = startMs,
                    )
                )
            }
        }
        spans.sortBy { it.startEpochMs }
        return RecTimelineResult(
            reqId = if (msg.isNull("req_id")) "" else msg.optString("req_id", "").trim(),
            channel = if (msg.isNull("channel")) "" else msg.optString("channel", "").trim(),
            date = if (msg.isNull("date")) "" else msg.optString("date", "").trim(),
            ok = msg.optBoolean("ok", false),
            tzOffset = if (msg.isNull("tz_offset")) "" else msg.optString("tz_offset", "").trim(),
            spans = spans,
            error = if (msg.isNull("error")) "" else msg.optString("error", "").trim(),
        )
    }

    fun parseRecMeta(msg: JSONObject): RecMeta {
        return RecMeta(
            reqId = if (msg.isNull("req_id")) "" else msg.optString("req_id", "").trim(),
            channel = if (msg.isNull("channel")) "" else msg.optString("channel", "").trim(),
            startIso = if (msg.isNull("start")) "" else msg.optString("start", "").trim(),
            durationSec = msg.optDouble("duration", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
            mime = (if (msg.isNull("mime")) "" else msg.optString("mime", "video/mp4")).ifBlank { "video/mp4" },
            hasAudio = msg.optBoolean("has_audio", false),
            download = msg.optBoolean("download", false),
            chunkSize = msg.optInt("chunk_size", 16384).coerceAtLeast(1024),
        )
    }

    /**
     * Parses a binary FRPB clip chunk frame:
     * bytes[0..3] = 'F','R','P','B' (0x46, 0x52, 0x50, 0x42)
     * bytes[4]    = reqIdLen (unsigned 1..48)
     * bytes[5..5+reqIdLen-1] = ASCII reqId
     * bytes[5+reqIdLen..end] = raw MP4 chunk payload
     */
    fun parseFrpbFrame(data: ByteArray): FrpbFrame? {
        if (data.size < 6) return null
        if (data[0] != 0x46.toByte() ||
            data[1] != 0x52.toByte() ||
            data[2] != 0x50.toByte() ||
            data[3] != 0x42.toByte()
        ) {
            return null
        }
        val reqIdLen = data[4].toInt() and 0xFF
        if (reqIdLen !in 1..48) return null
        val payloadOffset = 5 + reqIdLen
        if (payloadOffset > data.size) return null
        val reqId = String(data, 5, reqIdLen, Charsets.US_ASCII)
        if (reqId.isBlank()) return null
        val payload = data.copyOfRange(payloadOffset, data.size)
        return FrpbFrame(reqId = reqId, payload = payload)
    }

    fun parseShareItem(s: JSONObject): ShareItem? {
        val shareId = if (s.has("share_id") && !s.isNull("share_id")) s.optString("share_id", "") else ""
        if (shareId.isBlank()) return null
        val explicitAllowRec = if (s.has("allow_recordings") && !s.isNull("allow_recordings")) {
            s.opt("allow_recordings") as? Boolean
        } else null
        val rawRecWindow = if (s.has("rec_window") && !s.isNull("rec_window")) s.optString("rec_window", "") else null
        val rawRecHours = if (s.has("rec_window_hours") && !s.isNull("rec_window_hours")) {
            (s.opt("rec_window_hours") as? Number)?.toInt()
        } else null
        val resolvedWindow = RecWindow.resolve(
            rawWindow = rawRecWindow,
            rawHours = rawRecHours,
            allowRecordings = explicitAllowRec,
            isOwner = false,
        )
        val allowRec = explicitAllowRec ?: resolvedWindow.allowRecordings
        val resolvedHours = rawRecHours ?: resolvedWindow.hours
        val expiresAtMs = if (s.has("expires_at") && !s.isNull("expires_at")) {
            (s.opt("expires_at") as? Number)?.toLong()?.takeIf { it > 0L }
        } else null
        return ShareItem(
            shareId = shareId,
            recipientPrefix = if (s.isNull("recipient_prefix")) "" else s.optString("recipient_prefix", ""),
            recipientHint = if (s.isNull("recipient_hint")) "" else s.optString("recipient_hint", ""),
            claimed = s.optBoolean("claimed", false),
            claimedPrefix = if (s.has("claimed_prefix") && !s.isNull("claimed_prefix")) s.optString("claimed_prefix", "").takeIf { it.isNotEmpty() } else null,
            claimedHint = if (s.isNull("claimed_hint")) "" else s.optString("claimed_hint", ""),
            scope = (if (s.isNull("scope")) "" else s.optString("scope", "view")).ifBlank { "view" },
            allowedChannels = (if (s.isNull("allowed_channels")) "" else s.optString("allowed_channels", "*")).ifBlank { "*" },
            allowOwnerVip = s.optBoolean("allow_owner_vip", false),
            allowRecordings = allowRec && resolvedWindow != RecWindow.NONE,
            recWindow = if (allowRec) resolvedWindow else RecWindow.NONE,
            recWindowHours = if (allowRec) resolvedHours else 0,
            expiresAtMs = expiresAtMs,
        )
    }

    fun formatExpirySummary(expiresAtMs: Long?, nowMs: Long = System.currentTimeMillis()): String {
        if (expiresAtMs == null || expiresAtMs <= 0L) return "Until revoked"
        val diffMs = expiresAtMs - nowMs
        if (diffMs <= 0L) return "Expired"
        val totalHours = (diffMs + 3_599_999L) / 3_600_000L
        return when {
            totalHours < 24L -> "Expires in ${totalHours}h"
            totalHours < 24L * 31L -> "Expires in ${(totalHours + 23L) / 24L}d"
            else -> {
                val zone = ZoneOffset.ofTotalSeconds(localTzOffsetMin(nowMs) * 60)
                val dt = Instant.ofEpochMilli(expiresAtMs).atOffset(zone).toLocalDate()
                "Expires ${dt.format(SHORT_DATE_FMT)}"
            }
        }
    }

    fun clipSoundSettings(muted: Boolean): ClipSoundSettings =
        if (muted) ClipSoundSettings(volume = 0f, takesAudioFocus = false) else ClipSoundSettings(volume = 1f, takesAudioFocus = true)

    /** Shown over the player, in place of a black picture, when a fetched clip cannot be played. */
    fun clipFailedMessage(reason: String): String {
        val detail = reason.trim().take(80)
        val what = if (detail.isEmpty()) "This recording could not be played" else "This recording could not be played ($detail)"
        return "$what. Pick another moment, or go live."
    }

    fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }

    fun friendlyError(errorCode: String, fallbackMsg: String = ""): String {
        return when (errorCode.trim().lowercase(Locale.US)) {
            "rec_window_exceeded" -> "Outside your allowed recording history window"
            "rec_forbidden" -> "Recording access not permitted on this share"
            "channel_not_allowed" -> "Channel not permitted"
            "publisher_offline" -> "NVR offline"
            "recordings_unsupported" -> "Recordings unavailable on this device"
            "rate_limited" -> "Too fast — please wait a moment"
            else -> fallbackMsg.trim().ifBlank {
                errorCode.trim().replace('_', ' ').replaceFirstChar { it.uppercase() }
                    .ifBlank { "Recording request failed" }
            }
        }
    }
}

enum class ShareScope(
    val wireValue: String,
    val label: String,
    val allowsAudio: Boolean,
    val allowsPtz: Boolean,
) {
    VIEW("view", "Video Only", allowsAudio = false, allowsPtz = false),
    VIEW_AUDIO("view_audio", "Video + Audio", allowsAudio = true, allowsPtz = false),
    VIEW_PTZ("view_ptz", "Video + PTZ", allowsAudio = false, allowsPtz = true),
    VIEW_AUDIO_PTZ("view_audio_ptz", "Video + Audio + PTZ", allowsAudio = true, allowsPtz = true),
    ;

    companion object {
        fun fromWire(raw: String?): ShareScope = when (raw?.trim()) {
            "view_audio" -> VIEW_AUDIO
            "view_ptz" -> VIEW_PTZ
            "view_audio_ptz" -> VIEW_AUDIO_PTZ
            else -> VIEW
        }

        fun displayLabel(scope: String?): String = when (scope?.trim()) {
            "owner" -> "Owner"
            "view_audio" -> VIEW_AUDIO.label
            "view_ptz" -> VIEW_PTZ.label
            "view_audio_ptz" -> VIEW_AUDIO_PTZ.label
            else -> VIEW.label
        }

        fun allowsPtz(scope: String?, role: String? = null): Boolean {
            return role == "owner" || scope == "owner" || scope == "view_ptz" || scope == "view_audio_ptz"
        }
    }
}

enum class PtzDirection(val wireValue: String) {
    LEFT("left"),
    RIGHT("right"),
    UP("up"),
    DOWN("down"),
    UP_LEFT("up_left"),
    UP_RIGHT("up_right"),
    DOWN_LEFT("down_left"),
    DOWN_RIGHT("down_right"),
}

enum class PtzSpeed(val label: String, val value: Double) {
    SLOW("Slow", 0.3),
    NORMAL("Normal", 0.6),
    FAST("Fast", 1.0),
}

data class PtzCaps(
    val ptz: Boolean = false,
    val presets: Int = 0,
    val home: Boolean = true,
    val setHome: Boolean = false,
    val calibrate: Boolean = false,
    val absRel: Boolean = false,
)

data class PtzPreset(
    val token: Int,
    val name: String,
    val pan: Double = 0.0,
    val tilt: Double = 0.0,
)

data class PtzResult(
    val reqId: String = "",
    val channel: String = "",
    val action: String = "",
    val ok: Boolean = false,
    val error: String = "",
    val msg: String = "",
    val pan: Double? = null,
    val tilt: Double? = null,
    val calibrating: Boolean? = null,
    val token: Int? = null,
    val presets: List<PtzPreset>? = null,
)

data class EffectivePtzCaps(
    val supported: Boolean = false,
    val presetsCount: Int = 0,
    val home: Boolean = false,
    val setHome: Boolean = false,
    val calibrate: Boolean = false,
    val absRel: Boolean = false,
)

data class PtzUiState(
    val pan: Double? = null,
    val tilt: Double? = null,
    val calibrating: Boolean = false,
    val presets: List<PtzPreset> = emptyList(),
    val activeDir: PtzDirection? = null,
    val statusNotice: String? = null,
    val noticeIsError: Boolean = false,
    val noticeSeq: Long = 0L,
) {
    fun formattedPosition(): String? {
        val p = pan ?: return null
        val t = tilt ?: return null
        return String.format(Locale.US, "Pan %+.2f · Tilt %+.2f", p, t)
    }
}

object PtzProtocol {
    const val DEFAULT_MOVE_TIMEOUT_MS = 1800
    const val MOVE_HEARTBEAT_INTERVAL_MS = 900L
    const val MAX_PRESETS = 8

    private val VALID_ACTIONS = setOf(
        "move",
        "stop",
        "home",
        "set_home",
        "abs",
        "rel",
        "preset_list",
        "preset_goto",
        "preset_set",
        "preset_remove",
        "status",
        "calibrate",
        "calibrate_abort",
    )

    private fun JSONObject.safeString(key: String, fallback: String = ""): String {
        if (!has(key) || isNull(key)) return fallback
        return optString(key, fallback)
    }

    private fun JSONObject.safeDoubleOrNull(key: String): Double? {
        if (!has(key) || isNull(key)) return null
        val raw = opt(key)
        val num = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.toDoubleOrNull()
            else -> null
        }
        return num?.takeIf { it.isFinite() }
    }

    private fun JSONObject.safeBoolOrNull(key: String): Boolean? {
        if (!has(key) || isNull(key)) return null
        return opt(key) as? Boolean
    }

    private fun JSONObject.safeIntOrNull(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        val raw = opt(key)
        return when (raw) {
            is Int -> raw
            is Long -> raw.toInt()
            is Number -> {
                val d = raw.toDouble()
                if (d.isFinite() && d == d.toInt().toDouble()) d.toInt() else null
            }
            else -> null
        }
    }

    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0
    private fun round3(v: Double): Double = (v * 1000.0).roundToInt() / 1000.0

    fun resolveCanPtz(role: String, scope: String, explicitCanPtz: Boolean? = null): Boolean {
        return explicitCanPtz ?: ShareScope.allowsPtz(scope, role)
    }

    fun parseCameraItem(c: JSONObject): CameraItem? {
        val camId = c.safeString("cam_id").takeIf { it.isNotEmpty() } ?: return null
        val role = c.safeString("role", "owner").ifBlank { "owner" }
        val scope = c.safeString("scope", if (role == "owner") "owner" else "view")
            .ifBlank { if (role == "owner") "owner" else "view" }
        val isOwner = role == "owner" || scope == "owner"
        val explicitCanPtz = c.safeBoolOrNull("can_ptz")
        val explicitAllowRec = c.safeBoolOrNull("allow_recordings")
        val rawRecWindow = c.safeString("rec_window").takeIf { it.isNotBlank() }
        val rawRecHours = c.safeIntOrNull("rec_window_hours")
        val resolvedWindow = RecWindow.resolve(
            rawWindow = rawRecWindow,
            rawHours = rawRecHours,
            allowRecordings = explicitAllowRec,
            isOwner = isOwner,
        )
        val allowRec = (explicitAllowRec ?: (isOwner || resolvedWindow.allowRecordings)) &&
            resolvedWindow != RecWindow.NONE
        val resolvedHours = if (!allowRec) 0 else (rawRecHours ?: resolvedWindow.hours)
        return CameraItem(
            camId = camId,
            label = c.safeString("label", "Camera").ifBlank { "Camera" },
            role = role,
            scope = scope,
            streamModes = c.safeString("stream_modes", "webrtc").ifBlank { "webrtc" },
            allowedChannels = c.safeString("allowed_channels", "*").ifBlank { "*" },
            online = c.optBoolean("online", false),
            canPtz = resolveCanPtz(role, scope, explicitCanPtz),
            allowRecordings = allowRec,
            recWindow = if (allowRec) resolvedWindow else RecWindow.NONE,
            recWindowHours = resolvedHours,
        )
    }

    fun parseNvrChannels(arr: JSONArray?): List<NvrChannel> {
        if (arr == null) return emptyList()
        val parsed = mutableListOf<NvrChannel>()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            val name = c.safeString("name").trim()
            if (name.isBlank()) continue
            parsed.add(
                NvrChannel(
                    name = name,
                    res = c.safeString("res"),
                    online = c.optBoolean("online", true),
                    audio = c.optBoolean("audio", false),
                    ptz = c.optBoolean("ptz", false),
                    ptzPresets = c.optBoolean("ptz_presets", false),
                    ptzCal = c.optBoolean("ptz_cal", false),
                    recording = c.optBoolean("recording", false),
                    streamRole = c.safeString("stream_role").trim(),
                )
            )
        }
        return parsed
    }

    fun parsePtzCaps(msg: JSONObject): PtzCaps {
        val presets = (msg.safeIntOrNull("presets") ?: 0).coerceIn(0, 32)
        val home = if (msg.has("home") && !msg.isNull("home")) msg.optBoolean("home", true) else true
        return PtzCaps(
            ptz = msg.optBoolean("ptz", false),
            presets = presets,
            home = home,
            setHome = msg.optBoolean("set_home", false),
            calibrate = msg.optBoolean("calibrate", false),
            absRel = msg.optBoolean("abs_rel", false),
        )
    }

    fun parsePtzResult(msg: JSONObject): PtzResult {
        val presetsArr = msg.optJSONArray("presets")
        val presets = if (presetsArr != null) {
            val byToken = LinkedHashMap<Int, PtzPreset>()
            for (i in 0 until presetsArr.length()) {
                val p = presetsArr.optJSONObject(i) ?: continue
                val tok = p.safeIntOrNull("token") ?: continue
                if (tok !in 1..MAX_PRESETS) continue
                val name = p.safeString("name").trim().ifBlank { "Preset $tok" }
                val pan = p.safeDoubleOrNull("pan") ?: 0.0
                val tilt = p.safeDoubleOrNull("tilt") ?: 0.0
                byToken[tok] = PtzPreset(token = tok, name = name, pan = pan, tilt = tilt)
                if (byToken.size >= MAX_PRESETS) break
            }
            byToken.values.sortedBy { it.token }
        } else {
            null
        }
        val tok = msg.safeIntOrNull("token")?.takeIf { it in 1..MAX_PRESETS }
        return PtzResult(
            reqId = msg.safeString("req_id").trim(),
            channel = msg.safeString("channel").trim(),
            action = msg.safeString("action").trim(),
            ok = msg.optBoolean("ok", false),
            error = msg.safeString("error").trim(),
            msg = msg.safeString("msg").trim(),
            pan = msg.safeDoubleOrNull("pan"),
            tilt = msg.safeDoubleOrNull("tilt"),
            calibrating = msg.safeBoolOrNull("calibrating"),
            token = tok,
            presets = presets,
        )
    }

    fun resolveEffectiveCaps(
        channels: List<NvrChannel>,
        activeChannel: String,
        directCaps: PtzCaps?,
    ): EffectivePtzCaps {
        if (channels.isNotEmpty()) {
            val ch = channels.firstOrNull { it.name == activeChannel } ?: return EffectivePtzCaps()
            if (!ch.ptz) return EffectivePtzCaps()
            return EffectivePtzCaps(
                supported = true,
                presetsCount = if (ch.ptzPresets) MAX_PRESETS else 0,
                home = true,
                setHome = true,
                calibrate = ch.ptzCal,
                absRel = true,
            )
        }
        val c = directCaps ?: return EffectivePtzCaps()
        if (!c.ptz) return EffectivePtzCaps()
        return EffectivePtzCaps(
            supported = true,
            presetsCount = c.presets.coerceIn(0, MAX_PRESETS),
            home = c.home,
            setHome = c.setHome,
            calibrate = c.calibrate,
            absRel = c.absRel,
        )
    }

    fun buildCommandJson(
        action: String,
        reqId: String,
        channel: String? = null,
        dir: PtzDirection? = null,
        speed: Double? = null,
        timeoutMs: Int? = null,
        token: Int? = null,
        pan: Double? = null,
        tilt: Double? = null,
        dx: Double? = null,
        dy: Double? = null,
    ): JSONObject {
        require(action in VALID_ACTIONS) { "Unsupported PTZ action: $action" }
        val obj = JSONObject()
            .put("type", "ptz")
            .put("action", action)
        val cleanReqId = reqId.trim()
        if (cleanReqId.isNotEmpty()) {
            obj.put("req_id", cleanReqId)
        }
        val cleanChannel = channel?.trim().orEmpty()
        if (cleanChannel.isNotEmpty()) {
            obj.put("channel", cleanChannel)
        }
        when (action) {
            "move" -> {
                requireNotNull(dir) { "PTZ move requires direction" }
                obj.put("dir", dir.wireValue)
                obj.put("speed", round2((speed ?: PtzSpeed.NORMAL.value).coerceIn(0.1, 1.0)))
                obj.put("timeout_ms", (timeoutMs ?: DEFAULT_MOVE_TIMEOUT_MS).coerceIn(300, 2500))
            }
            "home" -> {
                obj.put("speed", round2((speed ?: 0.8).coerceIn(0.1, 1.0)))
            }
            "abs" -> {
                requireNotNull(pan) { "PTZ abs requires pan" }
                requireNotNull(tilt) { "PTZ abs requires tilt" }
                obj.put("pan", round3(pan.coerceIn(-1.0, 1.0)))
                obj.put("tilt", round3(tilt.coerceIn(-1.0, 1.0)))
                obj.put("speed", round2((speed ?: 0.8).coerceIn(0.1, 1.0)))
            }
            "rel" -> {
                requireNotNull(dx) { "PTZ rel requires dx" }
                requireNotNull(dy) { "PTZ rel requires dy" }
                obj.put("dx", round3(dx.coerceIn(-1.0, 1.0)))
                obj.put("dy", round3(dy.coerceIn(-1.0, 1.0)))
                obj.put("speed", round2((speed ?: PtzSpeed.NORMAL.value).coerceIn(0.1, 1.0)))
            }
            "preset_goto" -> {
                val tok = requireNotNull(token) { "PTZ preset_goto requires token" }
                require(tok in 1..MAX_PRESETS) { "Preset token must be 1..$MAX_PRESETS" }
                obj.put("token", tok)
                obj.put("speed", round2((speed ?: 0.8).coerceIn(0.1, 1.0)))
            }
            "preset_remove" -> {
                val tok = requireNotNull(token) { "PTZ preset_remove requires token" }
                require(tok in 1..MAX_PRESETS) { "Preset token must be 1..$MAX_PRESETS" }
                obj.put("token", tok)
            }
            "preset_set" -> {
                if (token != null) {
                    require(token in 1..MAX_PRESETS) { "Preset token must be 1..$MAX_PRESETS" }
                    obj.put("token", token)
                }
            }
        }
        return obj
    }

    fun friendlyError(errorCode: String, fallbackMsg: String = ""): String {
        return when (errorCode.trim().lowercase(Locale.US)) {
            "calibrating" -> "Camera is calibrating…"
            "ptz_forbidden" -> "PTZ permission denied"
            "owner_only" -> "Owner permission required"
            "camera_unreachable" -> "Camera unreachable"
            "publisher_offline" -> "Camera offline"
            "rate_limited" -> "Too fast — rate limited"
            "channel_not_allowed" -> "Channel not permitted"
            "invalid_token" -> "Invalid preset slot"
            "preset_not_found" -> "Preset slot is empty"
            "unsupported", "ptz_unsupported" -> "PTZ unsupported on this channel"
            else -> fallbackMsg.trim().ifBlank {
                errorCode.trim().replace('_', ' ').replaceFirstChar { it.uppercase() }
                    .ifBlank { "PTZ command failed" }
            }
        }
    }
}

data class OtpGateResult(
    val challenge: String,
    val difficulty: Int,
    val turnstileSiteKey: String? = null,
    val spikeActive: Boolean = false,
)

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
    val canPtz: Boolean = ShareScope.allowsPtz(scope, role),
    val allowRecordings: Boolean = (role == "owner" || scope == "owner"),
    val recWindow: RecWindow = if (role == "owner" || scope == "owner") RecWindow.ALL else RecWindow.NONE,
    val recWindowHours: Int = recWindow.hours,
) {
    val isOwner: Boolean get() = role == "owner" || scope == "owner"
    val isNvr: Boolean get() = streamModes.contains("nvr")
    val supportsWebRtc: Boolean get() = streamModes.contains("webrtc")
    val supportsRecordingsDevice: Boolean get() = isNvr || streamModes.contains("rec")
    val canAccessRecordings: Boolean
        get() = supportsRecordingsDevice && (isOwner || (allowRecordings && recWindow != RecWindow.NONE))
}

data class NvrChannel(
    val name: String,
    val res: String = "",
    val online: Boolean = true,
    val audio: Boolean = false,
    val ptz: Boolean = false,
    val ptzPresets: Boolean = false,
    val ptzCal: Boolean = false,
    val recording: Boolean = false,
    val streamRole: String = "",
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
    val allowRecordings: Boolean = false,
    val recWindow: RecWindow = RecWindow.NONE,
    val recWindowHours: Int = 0,
    val expiresAtMs: Long? = null,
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

    private val CAM_ID_REGEX = Regex("^[0-9a-f]{16,64}$")
    private val SHARE_ID_REGEX = Regex("^[0-9a-f]{12,64}$")
    private val OTP_CODE_REGEX = Regex("^[A-Za-z0-9-]{6,24}$")

    fun isValidCamId(camId: String): Boolean = CAM_ID_REGEX.matches(camId)

    fun isValidShareId(shareId: String): Boolean = SHARE_ID_REGEX.matches(shareId)

    fun isValidServerUrl(raw: String, allowHttpForDebug: Boolean = false): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.code < 0x20 }) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val schemeOk = scheme == "https" || (allowHttpForDebug && scheme == "http")
        return schemeOk && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.query == null && uri.fragment == null
    }

    fun isValidRtspUrl(raw: String, allowEmpty: Boolean = false): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return allowEmpty
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 }) return false
        val lower = trimmed.lowercase()
        val afterScheme = when {
            lower.startsWith("rtsp://") -> trimmed.substring(7)
            lower.startsWith("rtsps://") -> trimmed.substring(8)
            else -> return false
        }
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        val hostPort = authority.substringAfterLast('@')
        if (hostPort.isEmpty()) return false
        val host = if (hostPort.startsWith("[")) {
            val end = hostPort.indexOf(']')
            if (end <= 1) return false
            hostPort.substring(1, end)
        } else {
            hostPort.substringBefore(':')
        }
        return host.isNotBlank()
    }

    /**
     * Masks RTSP credentials in UI display strings (rtsp://user:pass@host/path -> rtsp://user:••••@host/path).
     */
    fun maskRtspPassword(raw: String): String {
        val trimmed = raw.trim()
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep < 0) return trimmed
        val afterSchemeIdx = schemeSep + 3
        val rest = trimmed.substring(afterSchemeIdx)
        val pathStart = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val authority = if (pathStart >= 0) rest.substring(0, pathStart) else rest
        val suffix = if (pathStart >= 0) rest.substring(pathStart) else ""
        val atIdx = authority.lastIndexOf('@')
        if (atIdx < 0) return trimmed
        val userInfo = authority.substring(0, atIdx)
        val hostPart = authority.substring(atIdx + 1)
        val colonIdx = userInfo.indexOf(':')
        val maskedUserInfo = if (colonIdx >= 0) {
            userInfo.substring(0, colonIdx + 1) + "••••"
        } else {
            userInfo
        }
        return trimmed.substring(0, afterSchemeIdx) + maskedUserInfo + "@" + hostPart + suffix
    }

    /**
     * Parses a Fuss-Cam QR payload or raw OTP into (kind, code).
     * Strictly requires https://fuss-cam.us origin for URL payloads (percent-decoded, split before '&'),
     * or a raw OTP matching ^[A-Za-z0-9-]{6,24}$. Returns ("invalid", "") for anything else.
     */
    fun parseQrCode(raw: String): Pair<String, String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "invalid" to ""

        if (trimmed.contains("://")) {
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return "invalid" to ""
            if (!uri.scheme.equals("https", ignoreCase = true)) return "invalid" to ""
            if (!uri.host.equals("fuss-cam.us", ignoreCase = true)) return "invalid" to ""
            if (uri.port != -1 && uri.port != 443) return "invalid" to ""

            val rawFrag = uri.rawFragment ?: return "invalid" to ""
            val (kind, rawVal) = when {
                rawFrag.startsWith("claim=") -> "claim" to rawFrag.substring(6)
                rawFrag.startsWith("share=") -> "share" to rawFrag.substring(6)
                else -> return "invalid" to ""
            }
            val beforeAmp = rawVal.substringBefore('&')
            val decoded = runCatching { URLDecoder.decode(beforeAmp, "UTF-8") }.getOrNull()?.trim()
                ?: return "invalid" to ""
            if (!OTP_CODE_REGEX.matches(decoded)) return "invalid" to ""
            return kind to decoded
        }

        return if (OTP_CODE_REGEX.matches(trimmed)) {
            "raw" to trimmed
        } else {
            "invalid" to ""
        }
    }

    fun boundedBackoffMs(attempt: Int): Long {
        val clamped = attempt.coerceIn(0, 4)
        return (2000L shl clamped).coerceAtMost(20_000L)
    }
}

// ── UDCP v1 Unified Device Control Protocol Models ───────────────────────────

data class UdcpControls(
    val chime: Boolean = false,
    val siren: Boolean = false,
    val floodlight: Boolean = false,
    val irMode: List<String> = emptyList(),
    val frontLed: List<String> = emptyList(),
    val aiDetect: Boolean = false,
    val speakIp: Boolean = false,
    val ptz: Boolean = false,
    val talk: Boolean = false,
    val bleSetup: Boolean = false,
    val snapshot: Boolean = false,
    val otaStatus: Boolean = false,
    val reboot: Boolean = false,
    val factoryReset: Boolean = false,
)

data class UdcpDeviceCaps(
    val proto: String = "udcp/1",
    val channel: String = "",
    val deviceClass: String = "camera",
    val platform: String = "",
    val model: String = "",
    val firmware: String = "",
    val features: List<String> = emptyList(),
    val controls: UdcpControls = UdcpControls(),
)

data class UdcpDeviceState(
    val channel: String = "",
    val ts: Long = 0L,
    val deviceClass: String? = null,
    val irMode: String? = null,
    val frontLed: String? = null,
    val floodlight: Boolean? = null,
    val siren: Boolean? = null,
    val aiDetect: Boolean? = null,
    val speakIp: Boolean? = null,
    val bleSetup: Boolean? = null,
    val batteryPct: Int? = null,
    val charging: Boolean? = null,
    val wifiRssi: Int? = null,
    val lteRssi: Int? = null,
    val lteCarrier: String? = null,
    val storagePct: Int? = null,
    val uptimeSec: Long? = null,
)

data class UdcpCtrlResult(
    val reqId: String = "",
    val channel: String = "",
    val action: String = "",
    val ok: Boolean = false,
    val error: String = "",
    val msg: String = "",
    val state: UdcpDeviceState? = null,
)

data class UdcpCamEvent(
    val id: String = "",
    val ts: Long = 0L,
    val iso: String = "",
    val channel: String = "",
    val event: String = "",
    val detail: String = "",
    val clipHint: String = "",
)

object UdcpProtocol {
    const val PROTO_VERSION = "udcp/1"

    private fun parseStrList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val v = arr.optString(i, "").trim()
            if (v.isNotEmpty()) out.add(v)
        }
        return out
    }

    fun parseDeviceCaps(msg: JSONObject): UdcpDeviceCaps {
        val c = msg.optJSONObject("controls") ?: JSONObject()
        return UdcpDeviceCaps(
            proto = msg.optString("proto", PROTO_VERSION),
            channel = msg.optString("channel", "").trim(),
            deviceClass = msg.optString("device_class", "camera").trim().lowercase(Locale.US),
            platform = msg.optString("platform", "").trim(),
            model = msg.optString("model", "").trim(),
            firmware = msg.optString("firmware", "").trim(),
            features = parseStrList(msg.optJSONArray("features")),
            controls = UdcpControls(
                chime = c.optBoolean("chime", false),
                siren = c.optBoolean("siren", false),
                floodlight = c.optBoolean("floodlight", false),
                irMode = parseStrList(c.optJSONArray("ir_mode")),
                frontLed = parseStrList(c.optJSONArray("front_led")),
                aiDetect = c.optBoolean("ai_detect", false),
                speakIp = c.optBoolean("speak_ip", false),
                ptz = c.optBoolean("ptz", false),
                talk = c.optBoolean("talk", false),
                bleSetup = c.optBoolean("ble_setup", false),
                snapshot = c.optBoolean("snapshot", false),
                otaStatus = c.optBoolean("ota_status", false),
                reboot = c.optBoolean("reboot", false),
                factoryReset = c.optBoolean("factory_reset", false),
            ),
        )
    }

    fun parseDeviceState(msg: JSONObject): UdcpDeviceState = UdcpDeviceState(
        channel = msg.optString("channel", "").trim(),
        ts = msg.optLong("ts", 0L),
        deviceClass = msg.optString("device_class", "").ifBlank { null },
        irMode = msg.optString("ir_mode", "").ifBlank { null },
        frontLed = msg.optString("front_led", "").ifBlank { null },
        floodlight = if (msg.has("floodlight") && !msg.isNull("floodlight")) msg.optBoolean("floodlight") else null,
        siren = if (msg.has("siren") && !msg.isNull("siren")) msg.optBoolean("siren") else null,
        aiDetect = if (msg.has("ai_detect") && !msg.isNull("ai_detect")) msg.optBoolean("ai_detect") else null,
        speakIp = if (msg.has("speak_ip") && !msg.isNull("speak_ip")) msg.optBoolean("speak_ip") else null,
        bleSetup = if (msg.has("ble_setup") && !msg.isNull("ble_setup")) msg.optBoolean("ble_setup") else null,
        batteryPct = if (msg.has("battery_pct") && !msg.isNull("battery_pct")) msg.optInt("battery_pct") else null,
        charging = if (msg.has("charging") && !msg.isNull("charging")) msg.optBoolean("charging") else null,
        wifiRssi = if (msg.has("wifi_rssi") && !msg.isNull("wifi_rssi")) msg.optInt("wifi_rssi") else null,
        lteRssi = if (msg.has("lte_rssi") && !msg.isNull("lte_rssi")) msg.optInt("lte_rssi") else null,
        lteCarrier = msg.optString("lte_carrier", "").ifBlank { null },
        storagePct = if (msg.has("storage_pct") && !msg.isNull("storage_pct")) msg.optInt("storage_pct") else null,
        uptimeSec = if (msg.has("uptime_sec") && !msg.isNull("uptime_sec")) msg.optLong("uptime_sec") else null,
    )

    fun parseCtrlResult(msg: JSONObject): UdcpCtrlResult = UdcpCtrlResult(
        reqId = msg.optString("req_id", ""),
        channel = msg.optString("channel", "").trim(),
        action = msg.optString("action", ""),
        ok = msg.optBoolean("ok", false),
        error = msg.optString("error", ""),
        msg = msg.optString("msg", ""),
        state = msg.optJSONObject("state")?.let { parseDeviceState(it) },
    )

    fun parseCamEvent(msg: JSONObject): UdcpCamEvent = UdcpCamEvent(
        id = msg.optString("id", ""),
        ts = msg.optLong("ts", 0L),
        iso = msg.optString("iso", ""),
        channel = msg.optString("channel", "").trim(),
        event = msg.optString("event", "").trim(),
        detail = msg.optString("detail", "").trim(),
        clipHint = msg.optString("clip_hint", "").trim(),
    )

    fun buildCtrlCommandJson(
        action: String,
        reqId: String,
        channel: String = "",
        params: Map<String, Any> = emptyMap(),
    ): JSONObject {
        val obj = JSONObject()
            .put("type", "device_ctrl")
            .put("req_id", reqId)
            .put("action", action)
        if (channel.isNotBlank()) obj.put("channel", channel)
        val p = JSONObject()
        for ((k, v) in params) p.put(k, v)
        obj.put("params", p)
        return obj
    }

    fun deviceClassLabel(deviceClass: String): String = when (deviceClass.lowercase(Locale.US)) {
        "doorbell" -> "Doorbell"
        "lightbulb" -> "4G Bulb"
        "nvr" -> "NVR Hub"
        else -> "Camera"
    }

    fun friendlyError(error: String, fallbackMsg: String = ""): String = when (error) {
        "ctrl_forbidden" -> "Control permission not enabled on this share"
        "owner_only" -> "Owner permission required"
        "ctrl_unsupported" -> "Control not supported on this device"
        "confirm_required" -> "Explicit RESET confirmation required"
        "channel_not_allowed" -> "Channel not permitted on this share"
        "rate_limited" -> "Too fast — control rate limited"
        "publisher_offline" -> "Device is currently offline"
        "camera_unreachable" -> "Device did not respond"
        else -> fallbackMsg.ifBlank { "Control failed" }
    }
}

object AuthProtocol {
    /**
     * Turns a sign-in error into a sentence a person can act on, followed by the machine code in
     * parentheses so the failure can still be traced.
     *
     * [errorCode] is the machine code: the `error` field of a fuss-cam.us reply (for example
     * `missing_form_token`, `otp_invalid`, `ip_rate_limited`) or a client-side code from [FussCamApi].
     * [fallbackMsg] is the exception's message. For server replies it only repeats the code.
     * [statusCode] is the HTTP status, or 0 for an error raised by the app itself.
     *
     * The sentences are default wording, grouped by what the server did (see the worker's
     * `index.ts`, `abuse.ts` and `registry_do.ts`). The wording has not been reviewed by the owner.
     */
    fun friendlyError(errorCode: String, fallbackMsg: String = "", statusCode: Int = 0): String {
        val code = errorCode.trim().lowercase(Locale.US)
        if (code.isEmpty()) {
            return fallbackMsg.trim().take(MAX_SHOWN_MESSAGE_CHARS).ifEmpty { "Sign-in failed. Please try again." }
        }
        // Not a sentence if it only repeats the code: "missing_form_token", or "HTTP 502" for http_502.
        // Both sides are compared with spaces folded, so a code that itself contains spaces still counts as a repeat.
        val written = fallbackMsg.trim()
            .takeIf { it.isNotEmpty() && it.lowercase(Locale.US).replace(' ', '_') != code.replace(' ', '_') }
        // "http_NNN" stands for a reply with no JSON body, so its status is the only meaning it has.
        val bareStatus = if (code.startsWith("http_")) code.substring(5).toIntOrNull() else null
        val advice = when {
            code in APP_OUTDATED_CODES ->
                "This version of Fuss-Cam is out of date. Please update the app, then sign in again."
            // The mail server refused the address. Trying again cannot help, and the server pauses a whole
            // domain after three such failures, so this must not read as "try again later".
            code == "recipient_rejected" -> EMAIL_PROBLEM_ADVICE
            written != null -> return written.take(MAX_SHOWN_MESSAGE_CHARS)
            code in REDO_CHECK_CODES ->
                "The security check needs to be redone. Please try again."
            code in WRONG_CODE_CODES ->
                "That code is wrong or has expired. Use the newest email, or request a new code."
            code == "otp_locked" ->
                "Too many wrong codes. Please request a new code."
            // The server only knows that a code was asked for: it may never have arrived, or may be used up already.
            code == "otp_cooldown_active" ->
                "A code was already requested for this address. Check your email for it, or wait a few minutes before asking for another."
            // The suffix is the meaning here, so a rate limit the server adds later still reads correctly.
            // A 429 with no JSON body is a rate limit applied in front of the worker.
            code.endsWith("_rate_limited") || code == "ip_verify_locked" || bareStatus == 429 ->
                "Too many attempts. Please wait about 15 minutes before trying again."
            // The server counts by UTC day, so "tomorrow" can come before the limit lifts. A full day is always enough.
            code.endsWith("_daily_limit_reached") ->
                "The daily sign-in limit has been reached. Please try again in 24 hours."
            code in EMAILS_PAUSED_CODES ->
                "Sign-in emails are paused right now. Please try again later."
            code in EMAIL_PROBLEM_CODES -> EMAIL_PROBLEM_ADVICE
            // A 403 with no JSON body is a block page from in front of the worker.
            code in BLOCKED_CODES || bareStatus == 403 ->
                "Sign-in was blocked by the security check. Try again later or from another network."
            // Only a 5xx is the server failing. Any other reply without a JSON body is a refusal, like an unknown code.
            statusCode in 500..599 || bareStatus in 500..599 ->
                "The Fuss-Cam server had a problem. Please try again shortly."
            // An unknown rejection most likely means the server is newer than this app.
            else -> "Sign-in was rejected. If this keeps happening, update the app."
        }
        return "$advice (${code.take(MAX_SHOWN_CODE_CHARS)})"
    }

    private const val EMAIL_PROBLEM_ADVICE =
        "That email address can't receive sign-in codes. Check it, or use a different address."

    /** A reply can carry anything in its error field; this keeps it from flooding the screen. */
    private const val MAX_SHOWN_CODE_CHARS = 48

    /** The same limit for a written message, which can quote a reason taken from the reply. */
    private const val MAX_SHOWN_MESSAGE_CHARS = 240

    /**
     * The server expects something this build does not send, or answered in a shape this build
     * cannot read (the last two are raised by [FussCamApi] itself): only a newer app can fix it.
     */
    private val APP_OUTDATED_CODES = setOf(
        "missing_form_token", "human_verification_required", "anubis_pow_required", "missing_pow_solution",
        "invalid_gate", "invalid_verify",
    )

    /** One-off failures of the form token or proof-of-work; a fresh attempt fetches new ones. */
    private val REDO_CHECK_CODES = setOf(
        "form_token_expired", "form_token_ip_mismatch", "form_token_replayed", "form_submitted_too_fast",
        "invalid_form_token", "invalid_form_token_signature",
        "pow_challenge_expired", "pow_ip_mismatch", "pow_replayed", "pow_difficulty_insufficient",
        "pow_insufficient_work", "invalid_pow_challenge", "invalid_pow_signature", "invalid_pow_solution",
    )

    private val WRONG_CODE_CODES = setOf("otp_invalid", "otp_expired", "otp_not_found")

    /** Service-wide switches and email caps: nothing the person did, and nothing they can change. */
    private val EMAILS_PAUSED_CODES = setOf(
        "monthly_hard_cap_reached", "global_daily_email_cap_reached", "email_otp_disabled",
    )

    private val EMAIL_PROBLEM_CODES = setOf(
        "invalid_email", "invalid_email_domain", "disposable_email_not_allowed",
        "email_domain_no_mx", "email_domain_temporarily_paused",
        "domain_nxdomain", "domain_no_mx", "domain_null_mx",
    )

    private val BLOCKED_CODES = setOf("automated_client_blocked", "high_risk_blocked", "bot_honeypot_triggered")

    /**
     * True when the server refused to send a code because one was requested for this address moments
     * ago. That earlier code can still be valid, so the screen has to offer the field to enter it.
     */
    fun isCooldown(err: Throwable): Boolean =
        err is ApiException && err.errorCode.trim().lowercase(Locale.US) == "otp_cooldown_active"

    /**
     * What the code field keeps of what was typed: decimal digits only, as ASCII digits, at most six.
     * A keypad set to Persian or Arabic digits produces characters the server does not recognise as the code.
     */
    fun normalizeOtpInput(raw: String): String =
        raw.mapNotNull { it.digitToIntOrNull()?.digitToChar() }.take(6).joinToString("")

    /** What the sign-in screen shows for a failure: API errors are translated, anything else keeps its own message. */
    fun describe(err: Throwable, fallback: String): String = when (err) {
        is ApiException -> friendlyError(err.errorCode, err.message.orEmpty(), err.statusCode)
        // A blank message would leave the error line empty, as if nothing had gone wrong.
        else -> err.message?.trim()?.take(MAX_SHOWN_MESSAGE_CHARS)?.ifEmpty { null } ?: fallback
    }
}

/**
 * Readable text for what the server answers outside sign-in: pairing, sharing, starting a stream.
 * Like [AuthProtocol], it says what the person can do and keeps the server's code in brackets, so that a
 * message read out over the phone can still be traced to the line that produced it.
 */
object ApiErrors {
    fun friendly(errorCode: String, fallbackMsg: String = "", statusCode: Int = 0): String {
        val code = errorCode.trim().lowercase(Locale.US)
        if (code.isEmpty()) {
            return fallbackMsg.trim().take(MAX_SHOWN_MESSAGE_CHARS).ifEmpty { "The request failed. Please try again." }
        }
        // A message that only repeats the code is not a sentence. A real one from the server is used as it is.
        val written = fallbackMsg.trim()
            .takeIf { it.isNotEmpty() && it.lowercase(Locale.US).replace(' ', '_') != code.replace(' ', '_') }
        if (written != null) return written.take(MAX_SHOWN_MESSAGE_CHARS)
        // "http_NNN" stands for a reply with no JSON body, so its status is the only meaning it has.
        val bareStatus = if (code.startsWith("http_")) code.substring(5).toIntOrNull() else null
        val advice = when {
            code in CODE_NOT_RECOGNISED -> "That code was not recognised. Check it, or ask for a new one."
            code in CODE_EXPIRED -> "That code has expired. Ask for a new one."
            code == "share_revoked" -> "That invitation was withdrawn by the camera's owner."
            code == "recipient_hash_mismatch" ->
                "That invitation was sent to a different email address. Sign in with that address."
            code in NO_LONGER_THERE ->
                "That camera or share no longer exists, or belongs to someone else. Refresh the list."
            code == "no_camera_access" -> "You no longer have access to this camera."
            code in RELAY_NOT_AVAILABLE -> "Relay streaming is not available for this account. Direct connection only."
            code == "daily_quota_exhausted" -> "Today's relay minutes are used up. Direct connection still works."
            code == "monthly_hard_cap_reached" -> "Relay streaming is paused for the rest of this month."
            code in TOO_MANY_VIEWERS -> "Too many viewers are connected right now. Try again in a moment."
            code in CHANNEL_NOT_SHARED -> "That channel is not shared with you."
            code == "invalid_or_expired_ticket" -> "The connection took too long to start. Please try again."
            code in EMAIL_ADDRESS_PROBLEM -> "That email address can't receive mail. Check it, or use a different address."
            code.endsWith("_rate_limited") || bareStatus == 429 -> "Too many attempts. Please wait a little and try again."
            // Only a 5xx is the server failing. Any other reply it did not explain is a refusal.
            statusCode in 500..599 || bareStatus in 500..599 -> "The Fuss-Cam server had a problem. Please try again shortly."
            else -> "The request was refused."
        }
        return "$advice (${code.take(MAX_SHOWN_CODE_CHARS)})"
    }

    /** [fallback] is the caller's own description, used when the failure is neither a server answer nor the network. */
    fun describe(err: Throwable, fallback: String): String = when (err) {
        is ApiException -> friendly(err.errorCode, err.message.orEmpty(), err.statusCode)
        // Java's own text for a network failure ("Unable to resolve host…") helps nobody.
        is IOException -> "Can't reach Fuss-Cam. Check your connection."
        else -> fallback
    }

    private const val MAX_SHOWN_CODE_CHARS = 48
    private const val MAX_SHOWN_MESSAGE_CHARS = 240

    // The server's "error" field is sometimes a phrase ("pair_code required"); it is matched as it comes.
    private val CODE_NOT_RECOGNISED = setOf("pair_code_not_found", "invite_not_found", "pair_code required", "invite_code required")
    private val CODE_EXPIRED = setOf("pair_code_expired", "invite_expired", "share_expired")
    private val NO_LONGER_THERE = setOf("camera_not_found", "camera_not_found_or_not_owner", "share_not_found")
    private val RELAY_NOT_AVAILABLE = setOf(
        "not_vip", "vip_relay_denied", "global_ws_fmp4_disabled", "global_ws_direct_disabled", "global_turn_disabled",
    )
    private val TOO_MANY_VIEWERS = setOf("max_concurrent_reached", "room_viewer_limit_reached")
    private val CHANNEL_NOT_SHARED = setOf("channel_not_allowed", "invalid_channel")
    private val EMAIL_ADDRESS_PROBLEM = setOf(
        "invalid_friend_email", "invalid_email", "invalid_email_domain", "disposable_email_not_allowed",
        "email_domain_no_mx", "domain_nxdomain", "domain_no_mx", "domain_null_mx",
    )
}
