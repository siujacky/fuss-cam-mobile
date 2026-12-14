package us.fusscam.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import us.fusscam.app.BuildConfig
import java.io.IOException
import java.util.concurrent.TimeUnit

class ApiException(
    val statusCode: Int,
    val errorCode: String,
    message: String = errorCode.ifBlank { "HTTP $statusCode" },
) : IOException(message)

private fun JSONObject.optStringOrNull(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return optString(key, "").takeIf { it.isNotEmpty() }
}

private fun JSONObject.optStringSafe(key: String, fallback: String = ""): String {
    return optStringOrNull(key) ?: fallback
}

class FussCamApi(private val store: SessionStore) {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val userAgent = "FussCamApp/1.1 (Android; Mobile)"

    fun getOrCreateDeviceFp(): String = store.getOrCreateDeviceFp()

    private fun baseHttpUrl(): HttpUrl {
        val raw = store.serverUrl.trim().trimEnd('/')
        require(WallStateLogic.isValidServerUrl(raw, allowHttpForDebug = BuildConfig.DEBUG)) {
            "Server URL must use https://"
        }
        val parsed = raw.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid server URL")
        if (!BuildConfig.DEBUG && !parsed.isHttps) {
            throw IllegalArgumentException("Server URL must use https://")
        }
        return parsed
    }

    private fun requireValidCamId(camId: String) {
        if (!WallStateLogic.isValidCamId(camId)) {
            throw IllegalArgumentException("Invalid camera ID")
        }
    }

    private fun requireValidShareId(shareId: String) {
        if (!WallStateLogic.isValidShareId(shareId)) {
            throw IllegalArgumentException("Invalid share ID")
        }
    }

    fun buildSignalWsUrl(camId: String, ticket: String): String {
        requireValidCamId(camId)
        val httpUrl = baseHttpUrl().newBuilder()
            .addPathSegment("v1")
            .addPathSegment("signal")
            .addPathSegment(camId)
            .addQueryParameter("ticket", ticket)
            .build()
            .toString()
        return when {
            httpUrl.startsWith("https://") -> "wss://" + httpUrl.removePrefix("https://")
            BuildConfig.DEBUG && httpUrl.startsWith("http://") -> "ws://" + httpUrl.removePrefix("http://")
            else -> throw IllegalArgumentException("Signaling URL must use wss://")
        }
    }

    fun buildRelayWsUrl(camId: String, ticket: String, channel: String = ""): String {
        requireValidCamId(camId)
        val builder = baseHttpUrl().newBuilder()
            .addPathSegment("v1")
            .addPathSegment("relay")
            .addPathSegment(camId)
            .addQueryParameter("ticket", ticket)
        val cleanCh = channel.trim()
        if (cleanCh.isNotEmpty()) {
            builder.addQueryParameter("channel", cleanCh)
        }
        val httpUrl = builder.build().toString()
        return when {
            httpUrl.startsWith("https://") -> "wss://" + httpUrl.removePrefix("https://")
            BuildConfig.DEBUG && httpUrl.startsWith("http://") -> "ws://" + httpUrl.removePrefix("http://")
            else -> throw IllegalArgumentException("Relay URL must use wss://")
        }
    }

    private suspend fun requestJson(
        method: String,
        pathSegments: List<String>,
        queryParams: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
        auth: Boolean = true,
    ): JSONObject = withContext(Dispatchers.IO) {
        val urlBuilder = baseHttpUrl().newBuilder()
        for (seg in pathSegments) {
            urlBuilder.addPathSegment(seg)
        }
        for ((k, v) in queryParams) {
            urlBuilder.addQueryParameter(k, v)
        }

        val builder = Request.Builder()
            .url(urlBuilder.build())
            .header("User-Agent", userAgent)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Accept", "application/json")

        if (auth && store.token.isNotBlank()) {
            builder.header("Authorization", "Bearer ${store.token}")
        }

        val reqBody = body?.toString()?.toRequestBody(jsonMedia)
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> if (reqBody != null) builder.delete(reqBody) else builder.delete()
            "PUT" -> builder.put(reqBody ?: "{}".toRequestBody(jsonMedia))
            else -> builder.post(reqBody ?: "{}".toRequestBody(jsonMedia))
        }

        http.newCall(builder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val obj = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
            if (!resp.isSuccessful) {
                val errCode = obj.optStringSafe("error", "http_${resp.code}")
                val msg = obj.optStringOrNull("error") ?: "HTTP ${resp.code}"
                throw ApiException(resp.code, errCode, msg)
            }
            obj
        }
    }

    suspend fun fetchFormToken(): String {
        val o = requestJson("GET", listOf("v1", "auth", "form-token"), auth = false)
        return o.optStringOrNull("form_token")
            ?: throw ApiException(0, "missing_form_token", "Failed to obtain security form token")
    }

    suspend fun emailOtpGate(fp: String): OtpGateResult {
        val o = requestJson(
            method = "POST",
            pathSegments = listOf("v1", "auth", "email-otp", "gate"),
            body = JSONObject().put("fp", fp),
            auth = false,
        )
        val challenge = o.optStringOrNull("challenge")
            ?: throw ApiException(0, "invalid_gate", "Invalid Anubis gate response")
        return OtpGateResult(
            challenge = challenge,
            difficulty = o.optInt("difficulty", 16),
            turnstileSiteKey = o.optStringOrNull("turnstile_site_key"),
            spikeActive = o.optBoolean("spike_active", false),
        )
    }

    suspend fun startEmailOtp(
        email: String,
        powNonce: String,
        powChallenge: String,
        formToken: String,
        fp: String,
        elapsedMs: Long,
    ): Int {
        val clientSignals = JSONObject()
            .put("fp", fp)
            .put("elapsed_ms", elapsedMs)
            .put("webdriver", false)
            .put("headless_markers", false)
            .put("has_subtle", true)
            .put("viewport_ok", true)
            .put("honeypot", "")
        val payload = JSONObject()
            .put("email", email.trim())
            .put("pow_challenge", powChallenge)
            .put("pow_nonce", powNonce)
            .put("form_token", formToken)
            .put("website", "")
            .put("client_signals", clientSignals)
        val res = requestJson(
            method = "POST",
            pathSegments = listOf("v1", "auth", "email-otp", "start"),
            body = payload,
            auth = false,
        )
        val delivery = res.optJSONObject("delivery")
        if (delivery != null && !delivery.optBoolean("delivered", false)) {
            val reason = delivery.optStringOrNull("reason") ?: "delivery_failed"
            throw ApiException(502, reason, "Email delivery failed ($reason). Please try again later.")
        }
        return res.optInt("cooldown_sec", 60)
    }

    suspend fun verifyEmailOtp(email: String, code: String): UserProfile {
        val payload = JSONObject()
            .put("email", email.trim())
            .put("code", code.trim())
        val res = requestJson(
            method = "POST",
            pathSegments = listOf("v1", "auth", "email-otp", "verify"),
            body = payload,
            auth = false,
        )
        val token = res.optStringOrNull("token")
            ?: throw ApiException(0, "invalid_verify", "Missing session token")
        val userHash = res.optStringOrNull("user_hash")
            ?: throw ApiException(0, "invalid_verify", "Missing user hash")
        store.token = token
        store.userHash = userHash
        store.emailHint = res.optStringSafe("email_hint", "")
        // The code is spent once the server accepts it. If the profile cannot be loaded right now (timeout, 5xx),
        // sign-in has still succeeded: failing here would send the person back to verify a code that no longer
        // exists. The caller reloads the profile (MainActivity.refreshCloud). A rejected token stays an error.
        return try {
            getMe()
        } catch (e: IOException) {
            if (e is ApiException && e.statusCode == 401) throw e
            UserProfile(
                userHash = userHash,
                emailHint = store.emailHint,
                isVip = false,
                isOwner = false,
                allowTurn = false,
                allowWsFmp4 = false,
                dailyMinutesLimit = 0,
                usedSecToday = 0,
                remainingSecToday = 0,
            )
        }
    }

    suspend fun getMe(): UserProfile {
        val o = requestJson("GET", listOf("v1", "me"))
        val vip = o.optJSONObject("vip")
        val q = o.optJSONObject("quota_today")
        val hint = o.optStringSafe("email_hint", store.emailHint)
        if (hint.isNotBlank()) store.emailHint = hint
        return UserProfile(
            userHash = o.optStringSafe("user_hash", store.userHash),
            emailHint = hint,
            isVip = o.optBoolean("is_vip", false),
            isOwner = o.optBoolean("is_owner", false),
            allowTurn = vip?.optBoolean("allow_turn", false) == true,
            allowWsFmp4 = vip?.optBoolean("allow_ws_fmp4", false) == true,
            dailyMinutesLimit = vip?.optInt("daily_minutes_limit", 0) ?: 0,
            usedSecToday = q?.optInt("used_sec", 0) ?: 0,
            remainingSecToday = q?.optInt("remaining_sec", 0) ?: 0,
        )
    }

    suspend fun listCameras(): List<CameraItem> {
        val o = requestJson("GET", listOf("v1", "cams"))
        val arr = o.optJSONArray("cameras") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { i ->
            val c = arr.optJSONObject(i) ?: return@mapNotNull null
            PtzProtocol.parseCameraItem(c)
        }
    }

    suspend fun claimCamera(pairCode: String, label: String? = null): String {
        val body = JSONObject().put("pair_code", pairCode.trim())
        if (!label.isNullOrBlank()) body.put("label", label.trim())
        val res = requestJson("POST", listOf("v1", "cams", "pair", "claim"), body = body)
        return res.optStringSafe("label", "Camera")
    }

    suspend fun unlinkCamera(camId: String) {
        requireValidCamId(camId)
        requestJson("DELETE", listOf("v1", "cams", camId))
    }

    suspend fun fetchIceServers(camId: String): IceConfig {
        requireValidCamId(camId)
        val o = requestJson("POST", listOf("v1", "cams", camId, "ice"), body = JSONObject())
        val arr = o.optJSONArray("iceServers") ?: JSONArray()
        val list = (0 until arr.length()).mapNotNull { i ->
            val e = arr.optJSONObject(i) ?: return@mapNotNull null
            val urls = mutableListOf<String>()
            val uArr = e.optJSONArray("urls")
            if (uArr != null) {
                for (j in 0 until uArr.length()) {
                    if (!uArr.isNull(j)) {
                        val u = uArr.optString(j, "")
                        if (u.isNotBlank()) urls.add(u)
                    }
                }
            } else {
                val single = e.optStringOrNull("urls")
                if (!single.isNullOrBlank()) urls.add(single)
            }
            if (urls.isEmpty()) return@mapNotNull null
            IceServerEntry(
                urls = urls,
                username = e.optStringOrNull("username"),
                credential = e.optStringOrNull("credential"),
            )
        }
        return IceConfig(
            mode = o.optStringSafe("mode", "stun_only"),
            vipTurn = o.optBoolean("vip_turn", false),
            remainingSec = o.optInt("remaining_sec", 0),
            iceServers = list.ifEmpty { listOf(IceServerEntry(listOf("stun:stun.cloudflare.com:3478"))) },
        )
    }

    suspend fun mintSignalTicket(camId: String): String {
        requireValidCamId(camId)
        val o = requestJson(
            method = "POST",
            pathSegments = listOf("v1", "cams", camId, "ticket"),
            body = JSONObject().put("plane", "signal"),
        )
        return o.optStringOrNull("ticket")
            ?: throw ApiException(0, "invalid_ticket", "Missing signaling ticket")
    }

    suspend fun mintRelayTicket(camId: String, channel: String = ""): String {
        requireValidCamId(camId)
        val body = JSONObject()
            .put("plane", "relay")
            .put("mode", "ws_fmp4")
        val cleanCh = channel.trim()
        if (cleanCh.isNotEmpty()) {
            body.put("channel", cleanCh)
        }
        val o = requestJson(
            method = "POST",
            pathSegments = listOf("v1", "cams", camId, "ticket"),
            body = body,
        )
        return o.optStringOrNull("ticket")
            ?: throw ApiException(0, "invalid_ticket", "Missing relay ticket")
    }

    suspend fun listWatchers(): List<LiveWatcher> {
        val o = requestJson("GET", listOf("v1", "cams", "watchers"))
        val arr = o.optJSONArray("watchers") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { i ->
            val w = arr.optJSONObject(i) ?: return@mapNotNull null
            val camId = w.optStringOrNull("cam_id") ?: return@mapNotNull null
            val peerId = w.optStringOrNull("peer_id") ?: return@mapNotNull null
            LiveWatcher(
                camId = camId,
                camLabel = w.optStringSafe("cam_label", "Camera"),
                isNvr = w.optBoolean("is_nvr", false),
                peerId = peerId,
                viewerHashPrefix = w.optStringSafe("viewer_hash_prefix", ""),
                viewerHint = w.optStringSafe("viewer_hint", ""),
                isOwner = w.optBoolean("is_owner", false),
                plane = w.optStringSafe("plane", "signal"),
                mode = w.optStringSafe("mode", "webrtc_p2p"),
                channel = w.optStringSafe("channel", ""),
                connectedAtMs = w.optLong("connected_at", System.currentTimeMillis()),
            )
        }
    }

    suspend fun kickViewer(camId: String, peerId: String) {
        requireValidCamId(camId)
        requestJson("POST", listOf("v1", "cams", camId, "kick-viewer"), body = JSONObject().put("peer_id", peerId))
    }

    suspend fun createShare(
        camId: String,
        friendEmail: String?,
        scope: String,
        allowedChannels: String?,
        expiresHours: Int?,
        allowOwnerVip: Boolean,
        recWindow: RecWindow = RecWindow.NONE,
    ): ShareCreateResult {
        requireValidCamId(camId)
        val body = JSONObject()
            .put("scope", scope)
            .put("allow_owner_vip", allowOwnerVip)
            .put("allow_recordings", recWindow.allowRecordings)
            .put("rec_window", recWindow.wireValue)
            .put("rec_window_hours", recWindow.hours)
        if (!friendEmail.isNullOrBlank()) body.put("friend_email", friendEmail.trim())
        if (!allowedChannels.isNullOrBlank()) body.put("allowed_channels", allowedChannels.trim())
        if (expiresHours != null && expiresHours > 0) body.put("expires_in_hours", expiresHours)
        val o = requestJson("POST", listOf("v1", "cams", camId, "shares"), body = body)
        val d = o.optJSONObject("email_delivery")
        return ShareCreateResult(
            shareId = o.optStringSafe("share_id", ""),
            inviteCode = o.optStringSafe("invite_code", ""),
            inviteUrl = o.optStringSafe("invite_url", ""),
            delivered = d?.optBoolean("delivered", false) == true,
            provider = d?.optStringSafe("provider", "manual_link") ?: "manual_link",
        )
    }

    suspend fun listShares(camId: String): List<ShareItem> {
        requireValidCamId(camId)
        val o = requestJson("GET", listOf("v1", "cams", camId, "shares"))
        val arr = o.optJSONArray("shares") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { i ->
            val s = arr.optJSONObject(i) ?: return@mapNotNull null
            RecProtocol.parseShareItem(s)
        }
    }

    suspend fun revokeShare(camId: String, shareId: String) {
        requireValidCamId(camId)
        requireValidShareId(shareId)
        requestJson("DELETE", listOf("v1", "cams", camId, "shares", shareId))
    }

    suspend fun acceptShare(inviteCode: String) {
        requestJson("POST", listOf("v1", "shares", "accept"), body = JSONObject().put("invite_code", inviteCode.trim()))
    }
}
