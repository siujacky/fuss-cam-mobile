package us.fusscam.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import us.fusscam.app.data.ApiException
import us.fusscam.app.data.DeviceKeyProtocol
import us.fusscam.app.data.DeviceSigner
import us.fusscam.app.data.FussCamApi
import us.fusscam.app.data.SessionState
import us.fusscam.app.data.SignOutAllResult
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * The app's real network code, driven against a local server that plays fuss-cam.us.
 * The key store is played by an ordinary Java key, which produces the same formats the Android Keystore does.
 */
class FussCamApiSessionTests {

    private class MemoryState(override val serverUrl: String) : SessionState {
        override var token = ""
        override var userHash = ""
        override var emailHint = ""
        override var isSecureStorageAvailable = true
        override var deviceKeyId = ""
        override var deviceKeyExpiresAtMs = 0L
        override var deviceKeyNote = ""
        override fun getOrCreateDeviceFp() = "f".repeat(32)
        override fun clearSession() {
            token = ""
            userHash = ""
            emailHint = ""
            deviceKeyId = ""
            deviceKeyExpiresAtMs = 0L
            deviceKeyNote = ""
        }
    }

    private class JvmSigner : DeviceSigner {
        var pair: KeyPair? = null
        var creates = 0
        var deletes = 0
        var failCreate = false

        override fun create(): String {
            if (failCreate) throw IllegalStateException("no key store")
            creates++
            val made = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            pair = made
            return DeviceKeyProtocol.b64u(made.public.encoded)
        }

        override fun sign(message: String): String {
            val key = pair ?: throw IllegalStateException("no device key")
            val der = Signature.getInstance("SHA256withECDSA").run {
                initSign(key.private)
                update(message.toByteArray(Charsets.UTF_8))
                sign()
            }
            return DeviceKeyProtocol.b64u(DeviceKeyProtocol.derToP1363(der))
        }

        override fun delete() {
            deletes++
            pair = null
        }
    }

    private data class Seen(val method: String, val path: String, val bearer: String?, val body: JSONObject)

    private val server = MockWebServer()
    private val seen: MutableList<Seen> = Collections.synchronizedList(ArrayList())
    private lateinit var store: MemoryState
    private lateinit var signer: JvmSigner
    private lateinit var api: FussCamApi

    private val keyId = "ab".repeat(16)
    private val challenge = "c1".repeat(24)

    @Before
    fun setUp() {
        server.start()
        store = MemoryState(server.url("/").toString().trimEnd('/'))
        signer = JvmSigner()
        api = FussCamApi(store, signer)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setBody(body)
    private fun error(code: Int, name: String) = json(code, """{"error":"$name"}""")

    /** Plays the server. [handler] answers the routes a test cares about; anything else is a 404. */
    private fun serve(handler: (Seen) -> MockResponse?) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val text = request.body.readUtf8()
                val one = Seen(
                    method = request.method.orEmpty(),
                    path = request.path.orEmpty(),
                    bearer = request.getHeader("Authorization")?.removePrefix("Bearer "),
                    body = runCatching { JSONObject(text) }.getOrElse { JSONObject() },
                )
                seen.add(one)
                return handler(one) ?: error(404, "not_found")
            }
        }
    }

    private fun paths(): List<String> = synchronized(seen) { seen.map { it.path } }
    private fun count(path: String): Int = paths().count { it == path }

    private fun verifies(publicKeySpki: String, message: String, signatureB64u: String): Boolean {
        val key: PublicKey = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(Base64.getUrlDecoder().decode(publicKeySpki)))
        return Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initVerify(key)
            update(message.toByteArray(Charsets.UTF_8))
            verify(Base64.getUrlDecoder().decode(signatureB64u))
        }
    }

    private val verifyOk =
        """{"ok":true,"token":"t-otp","user_hash":"u1","email_hint":"a***b","device_key":{"key_id":"${"ab".repeat(16)}","device_id":"0123456789abcdef","expires_in_sec":2592000}}"""
    private val meOk = """{"user_hash":"u1","email_hint":"a***b"}"""
    private val challengeOk get() = """{"challenge":"$challenge","expires_in_sec":120}"""
    private fun refreshOk(token: String) = """{"ok":true,"user_hash":"u1","auth_kind":"device_key","token":"$token","expires_in_sec":86400}"""

    /** A device that signed in earlier: a session, a registered key, and the key itself. */
    private fun signedInWithKey(token: String = "t-old") {
        signer.create()
        store.token = token
        store.userHash = "u1"
        store.deviceKeyId = keyId
        store.deviceKeyExpiresAtMs = System.currentTimeMillis() + 1_000_000
    }

    /** /v1/me answers 401 to [stale] and 200 to anything else; the device-key routes renew to [fresh]. */
    private fun serveRenewal(stale: String, fresh: String, refresh: (Int) -> MockResponse = { json(200, refreshOk(fresh)) }) {
        var refreshes = 0
        serve { r ->
            when (r.path) {
                "/v1/me" -> if (r.bearer == stale) error(401, "invalid_or_expired_token") else json(200, meOk)
                "/v1/auth/device-key/challenge" -> json(200, challengeOk)
                "/v1/auth/device-key/refresh" -> refresh(synchronized(this) { ++refreshes })
                else -> null
            }
        }
    }

    private fun expectApiError(block: suspend () -> Unit): ApiException = runBlocking {
        try {
            block()
            fail("expected an ApiException")
            throw IllegalStateException()
        } catch (e: ApiException) {
            e
        }
    }

    @Test
    fun signInEnrollsADeviceKeyAndChecksItOnce() = runBlocking {
        serve { r ->
            when (r.path) {
                "/v1/auth/email-otp/verify" -> json(200, verifyOk)
                "/v1/auth/device-key/challenge" -> json(200, challengeOk)
                "/v1/auth/device-key/refresh" -> json(200, refreshOk("t-check"))
                "/v1/me" -> json(200, meOk)
                else -> null
            }
        }
        val profile = api.verifyEmailOtp("a@b.example", "123456")
        assertEquals("u1", profile.userHash)

        val verify = seen.first { it.path == "/v1/auth/email-otp/verify" }
        val offered = verify.body.getJSONObject("device_key")
        val spki = DeviceKeyProtocol.b64u(signer.pair!!.public.encoded)
        assertEquals("ECDSA_P256", offered.getString("alg"))
        assertEquals(spki, offered.getString("pubkey_spki"))
        assertTrue(verifies(spki, DeviceKeyProtocol.enrollMessage(spki), offered.getString("proof_sig")))
        assertNull(verify.bearer)

        // The key is proved once, straight away.
        val refresh = seen.first { it.path == "/v1/auth/device-key/refresh" }
        assertEquals(keyId, refresh.body.getString("key_id"))
        assertTrue(verifies(spki, DeviceKeyProtocol.refreshMessage(keyId, challenge), refresh.body.getString("signature")))
        assertEquals(1, count("/v1/auth/device-key/refresh"))

        // The session from the email code stays; the one the check returned is thrown away.
        assertEquals("t-otp", store.token)
        assertEquals(keyId, store.deviceKeyId)
        assertEquals("", store.deviceKeyNote)
        val expected = System.currentTimeMillis() + 2_592_000_000L
        assertTrue(kotlin.math.abs(store.deviceKeyExpiresAtMs - expected) < 5_000)
    }

    @Test
    fun signInWorksWhenTheServerDoesNotEnrollAKey() = runBlocking {
        serve { r ->
            when (r.path) {
                "/v1/auth/email-otp/verify" ->
                    json(200, """{"ok":true,"token":"t-otp","user_hash":"u1","device_key_error":"invalid_device_key"}""")
                "/v1/me" -> json(200, meOk)
                else -> null
            }
        }
        api.verifyEmailOtp("a@b.example", "123456")
        assertEquals("t-otp", store.token)
        assertEquals("", store.deviceKeyId)
        assertEquals(0L, store.deviceKeyExpiresAtMs)
        assertEquals("invalid_device_key", store.deviceKeyNote)
        assertNull(signer.pair)
        assertEquals(0, count("/v1/auth/device-key/challenge"))
    }

    @Test
    fun signInSkipsTheDeviceKeyWithoutAKeystoreOrSecureStorage() = runBlocking {
        serve { r ->
            when (r.path) {
                "/v1/auth/email-otp/verify" -> json(200, """{"ok":true,"token":"t-otp","user_hash":"u1"}""")
                "/v1/me" -> json(200, meOk)
                else -> null
            }
        }
        signer.failCreate = true
        api.verifyEmailOtp("a@b.example", "123456")
        assertFalse(seen.first { it.path == "/v1/auth/email-otp/verify" }.body.has("device_key"))
        assertEquals("keystore_unavailable", store.deviceKeyNote)
        assertEquals("t-otp", store.token)

        seen.clear()
        signer.failCreate = false
        store.clearSession()
        store.isSecureStorageAvailable = false
        api.verifyEmailOtp("a@b.example", "123456")
        assertFalse(seen.first { it.path == "/v1/auth/email-otp/verify" }.body.has("device_key"))
        assertEquals("secure_storage_unavailable", store.deviceKeyNote)
        assertEquals(0, signer.creates)
    }

    @Test
    fun signInSucceedsWhenTheDayZeroRenewalIsRejected() = runBlocking {
        serve { r ->
            when (r.path) {
                "/v1/auth/email-otp/verify" -> json(200, verifyOk)
                "/v1/auth/device-key/challenge" -> json(200, challengeOk)
                "/v1/auth/device-key/refresh" -> error(401, "invalid_device_signature")
                "/v1/me" -> json(200, meOk)
                else -> null
            }
        }
        val profile = api.verifyEmailOtp("a@b.example", "123456")
        assertEquals("u1", profile.userHash)
        assertEquals("t-otp", store.token)
        assertEquals("", store.deviceKeyId)
        assertEquals("invalid_device_signature", store.deviceKeyNote)
        assertEquals(2, count("/v1/auth/device-key/refresh"))
        assertNull(signer.pair)
    }

    @Test
    fun aFailedSignInLeavesNoStaleDeviceKey() {
        store.deviceKeyId = "cd".repeat(16)
        store.deviceKeyExpiresAtMs = 123L
        serve { r -> if (r.path == "/v1/auth/email-otp/verify") error(401, "otp_invalid") else null }
        val failure = expectApiError { api.verifyEmailOtp("a@b.example", "000000") }
        assertEquals("otp_invalid", failure.errorCode)
        assertEquals("", store.deviceKeyId)
        assertEquals(0L, store.deviceKeyExpiresAtMs)
        assertNull(signer.pair)
        assertEquals("", store.token)
    }

    @Test
    fun anExpiredSessionIsRenewedAndTheCallRetried() = runBlocking {
        signedInWithKey("t-old")
        serveRenewal(stale = "t-old", fresh = "t-new")
        assertEquals("u1", api.getMe().userHash)
        assertEquals("t-new", store.token)
        assertEquals(
            listOf("/v1/me", "/v1/auth/device-key/challenge", "/v1/auth/device-key/refresh", "/v1/me"),
            paths(),
        )
        assertEquals(listOf("t-old", null, null, "t-new"), synchronized(seen) { seen.map { it.bearer } })
    }

    @Test
    fun parallelUnauthorizedCallsRenewOnce() = runBlocking {
        signedInWithKey("t-old")
        serveRenewal(stale = "t-old", fresh = "t-new")
        val results = (1..4).map { async(Dispatchers.Default) { api.getMe().userHash } }.awaitAll()
        assertEquals(listOf("u1", "u1", "u1", "u1"), results)
        assertEquals(1, count("/v1/auth/device-key/refresh"))
        assertEquals("t-new", store.token)
    }

    @Test
    fun renewalKeepsTheSessionWhenTheServerCannotBeReached() {
        signedInWithKey("t-old")
        serveRenewal(stale = "t-old", fresh = "t-new", refresh = { error(500, "internal_error") })
        val failure = expectApiError { api.getMe() }
        assertEquals(503, failure.statusCode)
        assertEquals("session_renewal_failed", failure.errorCode)
        assertEquals("Could not refresh your sign-in. Check your connection and try again.", failure.message)
        assertEquals("t-old", store.token)
        assertEquals(keyId, store.deviceKeyId)
        assertTrue(signer.pair != null)
    }

    @Test
    fun aRejectedDeviceKeyIsForgottenAndTheCallerSeesUnauthorized() {
        signedInWithKey("t-old")
        serve { r ->
            when (r.path) {
                "/v1/me" -> error(401, "invalid_or_expired_token")
                "/v1/auth/device-key/challenge" -> error(404, "unknown_device_key")
                else -> null
            }
        }
        val failure = expectApiError { api.getMe() }
        assertEquals(401, failure.statusCode)
        assertEquals("", store.deviceKeyId)
        assertEquals("unknown_device_key", store.deviceKeyNote)
        assertNull(signer.pair)
        assertEquals(1, count("/v1/auth/device-key/challenge"))
    }

    @Test
    fun aRefusedSignatureIsTriedOnceMoreBeforeTheKeyIsForgotten() {
        // Refused once, accepted the second time: the key stays.
        signedInWithKey("t-old")
        serveRenewal(stale = "t-old", fresh = "t-new", refresh = { n ->
            if (n == 1) error(401, "invalid_device_signature") else json(200, refreshOk("t-new"))
        })
        runBlocking { assertEquals("u1", api.getMe().userHash) }
        assertEquals(keyId, store.deviceKeyId)
        assertEquals(2, count("/v1/auth/device-key/challenge"))

        // Refused twice: the key is finished.
        seen.clear()
        store.token = "t-old"
        serveRenewal(stale = "t-old", fresh = "t-new", refresh = { error(401, "invalid_device_signature") })
        val failure = expectApiError { api.getMe() }
        assertEquals(401, failure.statusCode)
        assertEquals("", store.deviceKeyId)
        assertEquals("invalid_device_signature", store.deviceKeyNote)
        assertEquals(2, count("/v1/auth/device-key/refresh"))
    }

    @Test
    fun unauthorizedWithoutADeviceKeyIsNotRetried() {
        store.token = "t-old"
        serve { r -> if (r.path == "/v1/me") error(401, "invalid_or_expired_token") else null }
        val failure = expectApiError { api.getMe() }
        assertEquals(401, failure.statusCode)
        assertEquals(1, seen.size)
        assertEquals("t-old", store.token)
    }

    @Test
    fun signOutTellsTheServerThenClearsEvenIfItFails() = runBlocking {
        // The server accepts.
        signedInWithKey("t-old")
        serve { r -> if (r.path == "/v1/auth/logout") json(200, """{"ok":true}""") else null }
        api.signOut()
        val logout = seen.single { it.path == "/v1/auth/logout" }
        assertEquals("POST", logout.method)
        assertEquals("t-old", logout.bearer)
        assertFalse(logout.body.has("key_id"))
        assertEquals("", store.token)
        assertEquals("", store.deviceKeyId)
        assertNull(signer.pair)

        // The server fails: this device is signed out all the same.
        seen.clear()
        signedInWithKey("t-old")
        serve { r -> if (r.path == "/v1/auth/logout") error(500, "internal_error") else null }
        api.signOut()
        assertEquals("", store.token)
        assertEquals("", store.deviceKeyId)

        // The session had expired: it is renewed once so the server can drop this device from its list.
        seen.clear()
        signedInWithKey("t-old")
        serve { r ->
            when (r.path) {
                "/v1/auth/logout" -> if (r.bearer == "t-old") error(401, "invalid_or_expired_token") else json(200, """{"ok":true}""")
                "/v1/auth/device-key/challenge" -> json(200, challengeOk)
                "/v1/auth/device-key/refresh" -> json(200, refreshOk("t-new"))
                else -> null
            }
        }
        api.signOut()
        assertEquals(listOf("t-old", "t-new"), synchronized(seen) { seen.filter { it.path == "/v1/auth/logout" }.map { it.bearer } })
        assertEquals("", store.token)
        assertEquals("", store.deviceKeyId)
    }

    @Test
    fun signOutEverywhereKeepsTheSessionWhenItFails() {
        signedInWithKey("t-old")
        serve { r -> if (r.path == "/v1/auth/logout-all") error(500, "internal_error") else null }
        val failure = expectApiError { api.signOutEverywhere(removePasskeys = false) }
        assertEquals(500, failure.statusCode)
        assertEquals("t-old", store.token)
        assertEquals(keyId, store.deviceKeyId)

        seen.clear()
        serve { r ->
            if (r.path == "/v1/auth/logout-all") json(200, """{"ok":true,"passkeys":2,"passkeys_removed":0}""") else null
        }
        val result = runBlocking { api.signOutEverywhere(removePasskeys = false) }
        assertEquals(SignOutAllResult(passkeysLeft = 2, passkeysRemoved = 0), result)
        val call = seen.single()
        assertEquals("t-old", call.bearer)
        assertEquals(false, call.body.getBoolean("remove_passkeys"))
        assertEquals("", store.token)
        assertEquals("", store.deviceKeyId)
        assertNull(signer.pair)
    }

    @Test
    fun signOutDuringARenewalStaysSignedOut() = runBlocking {
        signedInWithKey("t-old")
        serve { r ->
            when (r.path) {
                "/v1/me" -> if (r.bearer == "t-old") error(401, "invalid_or_expired_token") else json(200, meOk)
                "/v1/auth/device-key/challenge" -> json(200, challengeOk)
                "/v1/auth/device-key/refresh" -> json(200, refreshOk("t-new")).setBodyDelay(300, TimeUnit.MILLISECONDS)
                "/v1/auth/logout" -> json(200, """{"ok":true}""")
                else -> null
            }
        }
        val loading = async(Dispatchers.Default) { runCatching { api.getMe() } }
        delay(100)
        val leaving = async(Dispatchers.Default) { api.signOut() }
        loading.await()
        leaving.await()
        assertEquals("", store.token)
        assertEquals("", store.deviceKeyId)
    }

    @Test
    fun devicesAreListedAndOneCanBeSignedOut() = runBlocking {
        store.token = "t-old"
        serve { r ->
            when {
                r.path == "/v1/auth/devices" && r.method == "GET" -> json(
                    200,
                    """{"devices":[
                        {"id":"0123456789abcdef","kind":"android","created_at":1700000000000,"last_used_at":1800000000000,"expires_at":1900000000000,"current":true},
                        {"id":"fedcba9876543210","kind":"web","created_at":1700000000001,"last_used_at":1800000000001,"expires_at":1900000000001,"current":false}
                    ]}""",
                )
                r.path == "/v1/auth/devices/fedcba9876543210" && r.method == "DELETE" -> json(200, """{"ok":true}""")
                else -> null
            }
        }
        val devices = api.listDevices()
        assertEquals(2, devices.size)
        assertEquals("android", devices[0].kind)
        assertTrue(devices[0].current)
        assertEquals(1_800_000_000_000L, devices[0].lastUsedAtMs)
        assertEquals("fedcba9876543210", devices[1].id)
        assertFalse(devices[1].current)
        assertEquals(1_900_000_000_001L, devices[1].expiresAtMs)

        api.signOutDevice("fedcba9876543210")
        val delete = seen.last()
        assertEquals("DELETE", delete.method)
        assertEquals("t-old", delete.bearer)
        assertEquals("t-old", store.token)
    }

    @Test
    fun theApiReportsWhetherASessionIsSaved() {
        // The screens watch this to choose between the sign-in form and the reconnect screen. The saved token
        // itself cannot be watched, so a screen reading it directly would not notice it being cleared.
        assertFalse(api.hasSession.value)

        serve { r ->
            when (r.path) {
                "/v1/auth/email-otp/verify" -> json(200, verifyOk)
                "/v1/auth/device-key/challenge" -> json(200, challengeOk)
                "/v1/auth/device-key/refresh" -> json(200, refreshOk("t-check"))
                "/v1/me" -> json(200, meOk)
                "/v1/auth/logout-all" -> error(500, "internal_error")
                else -> null
            }
        }
        runBlocking { api.verifyEmailOtp("a@b.example", "123456") }
        assertTrue(api.hasSession.value)

        // "Sign out all" failed, so this device is still signed in.
        expectApiError { api.signOutEverywhere(removePasskeys = false) }
        assertTrue(api.hasSession.value)

        // What the screens call when the server refuses the session for good.
        api.clearLocalSession()
        assertFalse(api.hasSession.value)

        // A device that was signed in when the app started, and then signs out.
        signedInWithKey("t-old")
        val restarted = FussCamApi(store, signer)
        assertTrue(restarted.hasSession.value)
        runBlocking { restarted.signOut() }
        assertFalse(restarted.hasSession.value)
    }

    @Test
    fun theSessionIsAnnouncedOnlyWhenSignInHasFinished() = runBlocking {
        // The sign-in screen is waiting for verifyEmailOtp. If the root screen heard of the session before that
        // call returned, it would replace the sign-in screen, which cancels the call, and nobody would be left
        // to hand the profile over: the app would sit on "Connecting" after every sign-in.
        val announced = Collections.synchronizedList(ArrayList<Pair<String, Boolean>>())
        serve { r ->
            if (r.path != "/v1/auth/email-otp/verify") announced.add(r.path to api.hasSession.value)
            when (r.path) {
                "/v1/auth/email-otp/verify" -> json(200, verifyOk)
                "/v1/auth/device-key/challenge" -> json(200, challengeOk)
                "/v1/auth/device-key/refresh" -> json(200, refreshOk("t-check"))
                "/v1/me" -> json(200, meOk)
                else -> null
            }
        }
        api.verifyEmailOtp("a@b.example", "123456")
        assertEquals(
            listOf("/v1/auth/device-key/challenge", "/v1/auth/device-key/refresh", "/v1/me"),
            synchronized(announced) { announced.map { it.first } },
        )
        assertTrue("not announced while sign-in is still running", synchronized(announced) { announced.none { it.second } })
        assertTrue(api.hasSession.value)
    }

    @Test
    fun aSignInCancelledAfterTheServerAcceptedItIsNotLost() = runBlocking {
        // The code is spent and the session is saved. If the screen goes away now, the root screen must still
        // learn that there is a session, so that it loads the profile instead of asking for a new code.
        serve { r ->
            when (r.path) {
                "/v1/auth/email-otp/verify" -> json(200, verifyOk)
                "/v1/auth/device-key/challenge" -> json(200, challengeOk).setHeadersDelay(5, TimeUnit.SECONDS)
                else -> null
            }
        }
        val signIn = launch(Dispatchers.Default) { runCatching { api.verifyEmailOtp("a@b.example", "123456") } }
        for (i in 0 until 200) {
            if (count("/v1/auth/device-key/challenge") > 0) break
            delay(10)
        }
        assertEquals(1, count("/v1/auth/device-key/challenge"))
        assertFalse(api.hasSession.value)
        signIn.cancelAndJoin()
        assertEquals("t-otp", store.token)
        assertTrue(api.hasSession.value)
    }
}
