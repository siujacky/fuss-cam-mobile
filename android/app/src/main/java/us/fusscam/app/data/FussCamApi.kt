package us.fusscam.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class FussCamApi(private val store: SessionStore) {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val userAgent = "FussCamApp/1.0 (Android; Mobile)"

    fun baseUrl(): String = store.serverUrl.trimEnd('/')

    fun wsUrl(path: String): String {
        val b = baseUrl()
        val ws = when {
            b.startsWith("https://") -> "wss://" + b.removePrefix("https://")
            b.startsWith("http://") -> "ws://" + b.removePrefix("http://")
            else -> b
        }
        return ws + path
    }

    private suspend fun requestJson(
        method: String,
        path: String,
        body: JSONObject? = null,
        auth: Boolean = true,
    ): JSONObject = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(baseUrl() + path)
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
                val msg = obj.optString("error").ifBlank { "HTTP ${resp.code}" }
                throw IOException(msg)
            }
            obj
        }
    }

    suspend fun requestOtpGate(): Pair<String, Int> {
        val o = requestJson("POST", "/v1/auth/email-otp/gate", JSONObject(), auth = false)
        return o.getString("challenge") to o.optInt("difficulty", 16)
    }

    suspend fun startEmailOtp(email: String): Int {
        val (challenge, difficulty) = requestOtpGate()
        val nonce = AnubisPowSolver.solve(challenge, difficulty)
        val payload = JSONObject()
            .put("email", email.trim())
            .put("pow_challenge", challenge)
            .put("pow_nonce", nonce)
            .put("website", "")
        val res = requestJson("POST", "/v1/auth/email-otp/start", payload, auth = false)
        return res.optInt("cooldown_sec", 60)
    }

    suspend fun verifyEmailOtp(email: String, code: String): UserProfile {
        val payload = JSONObject()
            .put("email", email.trim())
            .put("code", code.trim())
        val res = requestJson("POST", "/v1/auth/email-otp/verify", payload, auth = false)
        store.token = res.getString("token")
        store.userHash = res.getString("user_hash")
        store.emailHint = res.optString("email_hint", "")
        return getMe()
    }

    suspend fun getMe(): UserProfile {
        val o = requestJson("GET", "/v1/me")
        val vip = o.optJSONObject("vip")
        val q = o.optJSONObject("quota_today")
        val hint = o.optString("email_hint", store.emailHint)
        if (hint.isNotBlank()) store.emailHint = hint
        return UserProfile(
            userHash = o.optString("user_hash", store.userHash),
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
        val o = requestJson("GET", "/v1/cams")
        val arr = o.optJSONArray("cameras") ?: JSONArray()
        return (0 until arr.length()).map { i ->
            val c = arr.getJSONObject(i)
            CameraItem(
                camId = c.getString("cam_id"),
                label = c.optString("label", "Camera"),
                role = c.optString("role", "owner"),
                scope = c.optString("scope", "owner"),
                streamModes = c.optString("stream_modes", "webrtc"),
                allowedChannels = c.optString("allowed_channels", "*"),
                online = c.optBoolean("online", false),
            )
        }
    }

    suspend fun claimCamera(pairCode: String, label: String? = null): String {
        val body = JSONObject().put("pair_code", pairCode.trim())
        if (!label.isNullOrBlank()) body.put("label", label.trim())
        val res = requestJson("POST", "/v1/cams/pair/claim", body)
        return res.optString("label", "Camera")
    }

    suspend fun unlinkCamera(camId: String) {
        requestJson("DELETE", "/v1/cams/$camId")
    }

    suspend fun fetchIceServers(camId: String): IceConfig {
        val o = requestJson("POST", "/v1/cams/$camId/ice", JSONObject())
        val arr = o.optJSONArray("iceServers") ?: JSONArray()
        val list = (0 until arr.length()).mapNotNull { i ->
            val e = arr.optJSONObject(i) ?: return@mapNotNull null
            val urls = mutableListOf<String>()
            val uArr = e.optJSONArray("urls")
            if (uArr != null) {
                for (j in 0 until uArr.length()) urls.add(uArr.getString(j))
            } else {
                val single = e.optString("urls", "")
                if (single.isNotBlank()) urls.add(single)
            }
            if (urls.isEmpty()) return@mapNotNull null
            IceServerEntry(
                urls = urls,
                username = e.optString("username").ifBlank { null },
                credential = e.optString("credential").ifBlank { null },
            )
        }
        return IceConfig(
            mode = o.optString("mode", "stun_only"),
            vipTurn = o.optBoolean("vip_turn", false),
            remainingSec = o.optInt("remaining_sec", 0),
            iceServers = list.ifEmpty { listOf(IceServerEntry(listOf("stun:stun.cloudflare.com:3478"))) },
        )
    }

    suspend fun mintSignalTicket(camId: String): String {
        val o = requestJson("POST", "/v1/cams/$camId/ticket", JSONObject().put("plane", "signal"))
        return o.getString("ticket")
    }

    suspend fun listWatchers(): List<LiveWatcher> {
        val o = requestJson("GET", "/v1/cams/watchers")
        val arr = o.optJSONArray("watchers") ?: JSONArray()
        return (0 until arr.length()).map { i ->
            val w = arr.getJSONObject(i)
            LiveWatcher(
                camId = w.getString("cam_id"),
                camLabel = w.optString("cam_label", "Camera"),
                isNvr = w.optBoolean("is_nvr", false),
                peerId = w.getString("peer_id"),
                viewerHashPrefix = w.optString("viewer_hash_prefix", ""),
                viewerHint = w.optString("viewer_hint", ""),
                isOwner = w.optBoolean("is_owner", false),
                plane = w.optString("plane", "signal"),
                mode = w.optString("mode", "webrtc_p2p"),
                channel = w.optString("channel", ""),
                connectedAtMs = w.optLong("connected_at", System.currentTimeMillis()),
            )
        }
    }

    suspend fun kickViewer(camId: String, peerId: String) {
        requestJson("POST", "/v1/cams/$camId/kick-viewer", JSONObject().put("peer_id", peerId))
    }

    suspend fun createShare(
        camId: String,
        friendEmail: String?,
        scope: String,
        allowedChannels: String?,
        expiresHours: Int?,
        allowOwnerVip: Boolean,
    ): ShareCreateResult {
        val body = JSONObject()
            .put("scope", scope)
            .put("allow_owner_vip", allowOwnerVip)
        if (!friendEmail.isNullOrBlank()) body.put("friend_email", friendEmail.trim())
        if (!allowedChannels.isNullOrBlank()) body.put("allowed_channels", allowedChannels.trim())
        if (expiresHours != null && expiresHours > 0) body.put("expires_in_hours", expiresHours)
        val o = requestJson("POST", "/v1/cams/$camId/shares", body)
        val d = o.optJSONObject("email_delivery")
        return ShareCreateResult(
            shareId = o.optString("share_id", ""),
            inviteCode = o.getString("invite_code"),
            inviteUrl = o.optString("invite_url", ""),
            delivered = d?.optBoolean("delivered", false) == true,
            provider = d?.optString("provider", "manual_link") ?: "manual_link",
        )
    }

    suspend fun listShares(camId: String): List<ShareItem> {
        val o = requestJson("GET", "/v1/cams/$camId/shares")
        val arr = o.optJSONArray("shares") ?: JSONArray()
        return (0 until arr.length()).map { i ->
            val s = arr.getJSONObject(i)
            ShareItem(
                shareId = s.getString("share_id"),
                recipientPrefix = s.optString("recipient_prefix", ""),
                recipientHint = s.optString("recipient_hint", ""),
                claimed = s.optBoolean("claimed", false),
                claimedPrefix = s.optString("claimed_prefix").ifBlank { null },
                claimedHint = s.optString("claimed_hint", ""),
                scope = s.optString("scope", "view"),
                allowedChannels = s.optString("allowed_channels", "*"),
                allowOwnerVip = s.optBoolean("allow_owner_vip", false),
            )
        }
    }

    suspend fun revokeShare(camId: String, shareId: String) {
        requestJson("DELETE", "/v1/cams/$camId/shares/$shareId")
    }

    suspend fun acceptShare(inviteCode: String) {
        requestJson("POST", "/v1/shares/accept", JSONObject().put("invite_code", inviteCode.trim()))
    }
}
