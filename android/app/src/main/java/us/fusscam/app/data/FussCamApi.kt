package us.fusscam.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import java.util.Locale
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

/** What "Sign Out All Devices" reports back: passkeys are only removed when asked. */
data class SignOutAllResult(val passkeysLeft: Int, val passkeysRemoved: Int)

class FussCamApi(
    private val store: SessionState,
    private val signer: DeviceSigner = KeystoreDeviceSigner(),
) {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val userAgent = "FussCamApp/1.1 (Android; Mobile)"

    private val sessionSaved = MutableStateFlow(store.token.isNotBlank())

    /**
     * Whether a session is saved on this device. The screens watch this to choose between the sign-in form
     * and the reconnect screen. The saved token itself cannot be watched, so a screen that read it directly
     * would not notice it being cleared and would stay where it was.
     */
    val hasSession: StateFlow<Boolean> = sessionSaved.asStateFlow()

    /** To be called after anything that writes or clears the saved token. */
    private fun sessionChanged() {
        sessionSaved.value = store.token.isNotBlank()
    }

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

    /**
     * A call to the server. With [auth] it carries the session, and a 401 is answered by renewing the session
     * with this device's key and sending the call once more. Callers therefore only see a 401 when the
     * session is really over.
     */
    private suspend fun requestJson(
        method: String,
        pathSegments: List<String>,
        queryParams: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
        auth: Boolean = true,
    ): JSONObject =
        if (auth) sendWithSession(method, pathSegments, queryParams, body, lockHeld = false)
        else sendJson(method, pathSegments, queryParams, body)

    /** [lockHeld] says the caller already holds [renewLock], which cannot be taken twice. */
    private suspend fun sendWithSession(
        method: String,
        pathSegments: List<String>,
        queryParams: Map<String, String>,
        body: JSONObject?,
        lockHeld: Boolean,
        callTimeoutMs: Long = 0,
    ): JSONObject {
        val used = store.token
        try {
            return sendJson(method, pathSegments, queryParams, body, used, callTimeoutMs)
        } catch (e: ApiException) {
            if (e.statusCode != 401 || used.isBlank()) throw e
            val fresh = (if (lockHeld) tokenAfterUnauthorized(used) else renewLock.withLock { tokenAfterUnauthorized(used) })
                ?: throw e
            return sendJson(method, pathSegments, queryParams, body, fresh, callTimeoutMs)
        }
    }

    /** One HTTP exchange. [bearer] is sent exactly as given; nothing here knows about renewing a session. */
    private suspend fun sendJson(
        method: String,
        pathSegments: List<String>,
        queryParams: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
        bearer: String? = null,
        callTimeoutMs: Long = 0,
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

        if (!bearer.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $bearer")
        }

        val reqBody = body?.toString()?.toRequestBody(jsonMedia)
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> if (reqBody != null) builder.delete(reqBody) else builder.delete()
            "PUT" -> builder.put(reqBody ?: "{}".toRequestBody(jsonMedia))
            else -> builder.post(reqBody ?: "{}".toRequestBody(jsonMedia))
        }

        val call = http.newCall(builder.build())
        if (callTimeoutMs > 0) call.timeout().timeout(callTimeoutMs, TimeUnit.MILLISECONDS)
        call.execute().use { resp ->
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

    // ── 30-day sign-in: renewing the session with this device's key ──────────────────────────────────────────

    /** Held while the session is renewed or ended, so the two can never overlap. */
    private val renewLock = Mutex()

    private sealed interface Renewal {
        data class Token(val token: String) : Renewal

        /** The key is of no more use: the server does not know it, it has expired, or it cannot sign. */
        data class Finished(val code: String, val tryAgain: Boolean) : Renewal

        /** Nothing is known about the key: the server or the network did not cooperate. */
        data class Unavailable(val tryAgain: Boolean) : Renewal
    }

    /**
     * Called with [renewLock] held, after [failed] was answered with a 401. Returns the session to send the
     * call again with, or null when the caller has to report the 401: there is nothing to renew with, the
     * person signed out meanwhile, or the key turned out to be finished.
     */
    private suspend fun tokenAfterUnauthorized(failed: String): String? {
        val current = store.token
        if (current.isBlank()) return null
        // Another call was refused at the same moment and has renewed already.
        if (current != failed) return current
        if (store.deviceKeyId.isBlank()) return null
        return when (val outcome = renewWithDeviceKey()) {
            is Renewal.Token -> {
                // Only replace the session that failed. If it is gone, somebody signed out; if it changed,
                // somebody signed in again. Either way this renewal must not overwrite it.
                if (store.token == failed) store.token = outcome.token
                sessionChanged()
                store.token.ifBlank { null }
            }
            is Renewal.Finished -> {
                forgetDeviceKey(outcome.code)
                null
            }
            is Renewal.Unavailable -> throw ApiException(503, "session_renewal_failed", RENEWAL_FAILED_MESSAGE)
        }
    }

    /** One renewal: at most two tries. A second try is only worth it when the first failure could be a fluke. */
    private suspend fun renewWithDeviceKey(): Renewal {
        val keyId = store.deviceKeyId
        val first = renewOnce(keyId)
        val again = when (first) {
            is Renewal.Token -> false
            is Renewal.Finished -> first.tryAgain
            is Renewal.Unavailable -> first.tryAgain
        }
        return if (again) renewOnce(keyId) else first
    }

    private suspend fun renewOnce(keyId: String): Renewal {
        val challenge = try {
            sendJson("POST", DEVICE_KEY_PATH + "challenge", body = JSONObject().put("key_id", keyId))
                .optStringOrNull("challenge") ?: return Renewal.Unavailable(tryAgain = false)
        } catch (e: ApiException) {
            return classifyRenewalFailure(e)
        } catch (_: IOException) {
            return Renewal.Unavailable(tryAgain = false)
        }
        val signature = withContext(Dispatchers.IO) {
            runCatching { signer.sign(DeviceKeyProtocol.refreshMessage(keyId, challenge)) }.getOrNull()
        } ?: return Renewal.Finished("keystore_error", tryAgain = true)
        return try {
            val body = JSONObject().put("key_id", keyId).put("challenge", challenge).put("signature", signature)
            sendJson("POST", DEVICE_KEY_PATH + "refresh", body = body).optStringOrNull("token")
                ?.let { Renewal.Token(it) } ?: Renewal.Unavailable(tryAgain = false)
        } catch (e: ApiException) {
            classifyRenewalFailure(e)
        } catch (_: IOException) {
            Renewal.Unavailable(tryAgain = false)
        }
    }

    private fun classifyRenewalFailure(e: ApiException): Renewal {
        val code = e.errorCode.trim().lowercase(Locale.US)
        return when {
            // A refused signature can be one unlucky signature; a second refusal is the key itself.
            code == "invalid_device_signature" -> Renewal.Finished(code, tryAgain = true)
            DeviceKeyProtocol.isDefinitiveRejection(code) -> Renewal.Finished(code, tryAgain = false)
            // The challenge timed out, or another request replaced it: ask for a new one, once.
            code == "invalid_or_expired_device_challenge" -> Renewal.Unavailable(tryAgain = true)
            else -> Renewal.Unavailable(tryAgain = false)
        }
    }

    private fun forgetDeviceKey(note: String) {
        runCatching { signer.delete() }
        store.deviceKeyId = ""
        store.deviceKeyExpiresAtMs = 0L
        store.deviceKeyNote = note
    }

    /**
     * Makes the key this sign-in will offer. A new sign-in first abandons any earlier key, so that a failed
     * attempt can never leave a stored key id pointing at a different private key.
     * Returns null, with the reason noted, when this device cannot have a 30-day key.
     */
    private suspend fun prepareDeviceKey(): JSONObject? = withContext(Dispatchers.IO) {
        forgetDeviceKey("")
        if (!store.isSecureStorageAvailable) {
            // The session would not survive a restart anyway; a registered key would only be an orphan.
            store.deviceKeyNote = "secure_storage_unavailable"
            return@withContext null
        }
        runCatching {
            val spki = signer.create()
            JSONObject()
                .put("alg", DeviceKeyProtocol.ALG)
                .put("pubkey_spki", spki)
                .put("proof_sig", signer.sign(DeviceKeyProtocol.enrollMessage(spki)))
        }.getOrElse {
            runCatching { signer.delete() }
            store.deviceKeyNote = "keystore_unavailable"
            null
        }
    }

    /** Stores what the server said about the key offered at sign-in, then proves the key once. Never throws. */
    private suspend fun adoptDeviceKey(res: JSONObject) {
        val accepted = res.optJSONObject("device_key")
        val keyId = accepted?.optStringOrNull("key_id")
        if (accepted == null || keyId == null) {
            forgetDeviceKey(res.optStringSafe("device_key_error", ""))
            return
        }
        store.deviceKeyId = keyId
        store.deviceKeyExpiresAtMs =
            System.currentTimeMillis() + accepted.optLong("expires_in_sec", DEFAULT_DEVICE_KEY_SEC) * 1000L
        store.deviceKeyNote = ""
        // Prove the key now, while the person is still looking at the screen, instead of finding out tomorrow.
        // The session this check returns is thrown away: the one from the email code stays in use, because a
        // renewed session is never allowed to add a passkey.
        renewLock.withLock {
            val outcome = try {
                renewWithDeviceKey()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Renewal.Unavailable(tryAgain = false)
            }
            if (outcome is Renewal.Finished) forgetDeviceKey(outcome.code)
        }
    }

    /** Forgets the session and this device's key, here only. Nothing is sent to the server. */
    fun clearLocalSession() {
        runCatching { signer.delete() }
        store.clearSession()
        sessionChanged()
    }

    /**
     * Signs this device out. The server is told first, so it cancels the session and drops this device from
     * its list; if that fails the device is signed out all the same. An expired session is renewed once for
     * the purpose. Never throws.
     */
    suspend fun signOut() {
        renewLock.withLock {
            try {
                if (store.token.isNotBlank()) {
                    sendWithSession("POST", LOGOUT_PATH, emptyMap(), null, lockHeld = true, callTimeoutMs = SIGN_OUT_TIMEOUT_MS)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Signing out here matters more than telling the server.
            } finally {
                clearLocalSession()
            }
        }
    }

    /**
     * Signs every device of the account out, this one included. Throws, and leaves this device signed in,
     * when the server could not be told: "all devices" must not be reported unless it happened.
     */
    suspend fun signOutEverywhere(removePasskeys: Boolean): SignOutAllResult = renewLock.withLock {
        val body = JSONObject().put("remove_passkeys", removePasskeys)
        val res = sendWithSession("POST", listOf("v1", "auth", "logout-all"), emptyMap(), body, lockHeld = true)
        clearLocalSession()
        SignOutAllResult(passkeysLeft = res.optInt("passkeys", 0), passkeysRemoved = res.optInt("passkeys_removed", 0))
    }

    suspend fun listDevices(): List<SignedInDevice> {
        val arr = requestJson("GET", listOf("v1", "auth", "devices")).optJSONArray("devices") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { i ->
            val d = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = d.optStringOrNull("id") ?: return@mapNotNull null
            SignedInDevice(
                id = id,
                kind = d.optStringSafe("kind", ""),
                createdAtMs = d.optLong("created_at", 0L),
                lastUsedAtMs = d.optLong("last_used_at", 0L),
                expiresAtMs = d.optLong("expires_at", 0L),
                current = d.optBoolean("current", false),
            )
        }
    }

    /** Signs another device of this account out. This device stays signed in. */
    suspend fun signOutDevice(id: String) {
        require(DEVICE_ID_REGEX.matches(id)) { "Invalid device ID" }
        renewLock.withLock {
            sendWithSession("DELETE", listOf("v1", "auth", "devices", id), emptyMap(), null, lockHeld = true)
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
        // The key for 30-day sign-in travels with the code: the server only registers a key inside a sign-in.
        val offeredKey = renewLock.withLock { prepareDeviceKey() }
        val payload = JSONObject()
            .put("email", email.trim())
            .put("code", code.trim())
        if (offeredKey != null) payload.put("device_key", offeredKey)
        val res = try {
            requestJson(
                method = "POST",
                pathSegments = listOf("v1", "auth", "email-otp", "verify"),
                body = payload,
                auth = false,
            )
        } catch (e: Throwable) {
            // The key made for this attempt was never registered.
            if (offeredKey != null) runCatching { signer.delete() }
            throw e
        }
        val token = res.optStringOrNull("token")
            ?: throw ApiException(0, "invalid_verify", "Missing session token")
        val userHash = res.optStringOrNull("user_hash")
            ?: throw ApiException(0, "invalid_verify", "Missing user hash")
        store.token = token
        store.userHash = userHash
        store.emailHint = res.optStringSafe("email_hint", "")
        // A session is saved from here on, but it is announced (sessionChanged) only when this call ends,
        // whichever way it ends. The sign-in screen is waiting for this call. Telling the root screen any
        // earlier would replace that screen, which cancels this very call, and nobody would be left to hand
        // the profile over. Announcing it even when the call is cancelled or fails means a sign-in the server
        // accepted is never lost: the root screen then loads the profile itself.
        try {
            if (offeredKey != null) adoptDeviceKey(res)
            // The code is spent once the server accepts it. If the profile cannot be loaded right now (timeout,
            // 5xx), sign-in has still succeeded: failing here would send the person back to verify a code that
            // no longer exists. The caller reloads the profile (MainActivity.refreshCloud). A rejected token
            // stays an error.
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
        } finally {
            sessionChanged()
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

    private companion object {
        val DEVICE_KEY_PATH = listOf("v1", "auth", "device-key")
        val LOGOUT_PATH = listOf("v1", "auth", "logout")
        val DEVICE_ID_REGEX = Regex("^[0-9a-f]{16}$")

        /** Signing out must not hang on a dead connection. */
        const val SIGN_OUT_TIMEOUT_MS = 4_000L
        const val DEFAULT_DEVICE_KEY_SEC = 2_592_000L

        // Screens outside sign-in show an exception's message as it is, so this has to be a sentence.
        const val RENEWAL_FAILED_MESSAGE = "Could not refresh your sign-in. Check your connection and try again."
    }
}
