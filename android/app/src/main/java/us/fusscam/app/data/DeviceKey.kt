package us.fusscam.app.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 30-day sign-in without a long-lived token.
 *
 * At sign-in the app creates a P-256 key inside the Android Keystore and registers its public half with
 * the server. Sessions still last 24 hours; when one expires the app signs a one-time server challenge
 * with the key and receives a new session. The private half cannot be exported, so nothing that lasts
 * longer than a day can be copied off the device.
 */
object DeviceKeyProtocol {
    const val ALG = "ECDSA_P256"

    /** What the key signs to prove, at sign-in, that the device really holds it. */
    fun enrollMessage(spkiB64u: String): String = "fuss-cam-device-key:$spkiB64u"

    /** What the key signs to renew a session. The challenge comes from the server and works once. */
    fun refreshMessage(keyId: String, challenge: String): String = "fuss-cam-device-refresh:$keyId:$challenge"

    fun b64u(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /**
     * Converts an ECDSA signature from the DER form Java produces (a SEQUENCE of two INTEGERs) to the fixed
     * r||s form the server verifies. A DER INTEGER is as short as its value allows and gains a zero byte when
     * its top bit is set, so each number is padded or trimmed to exactly [partLen] bytes.
     */
    fun derToP1363(der: ByteArray, partLen: Int = 32): ByteArray {
        var pos = 0
        fun malformed(): Nothing = throw IllegalArgumentException("Malformed ECDSA signature")
        fun readByte(): Int {
            if (pos >= der.size) malformed()
            return der[pos++].toInt() and 0xFF
        }
        fun readLength(): Int {
            val first = readByte()
            if (first < 0x80) return first
            val count = first and 0x7F
            if (count == 0 || count > 2) malformed()
            var length = 0
            repeat(count) { length = (length shl 8) or readByte() }
            return length
        }
        val out = ByteArray(partLen * 2)
        fun readInteger(offset: Int) {
            if (readByte() != 0x02) malformed()
            var length = readLength()
            if (length == 0 || length > partLen + 1 || pos + length > der.size) malformed()
            var start = pos
            pos += length
            if (length == partLen + 1) {
                // The only byte allowed beyond partLen is the zero DER puts in front of a set top bit.
                if (der[start].toInt() != 0) malformed()
                start++
                length--
            }
            System.arraycopy(der, start, out, offset + partLen - length, length)
        }
        if (readByte() != 0x30) malformed()
        // Read the length first: it moves pos, and the body must then run exactly to the end.
        val bodyLength = readLength()
        if (pos + bodyLength != der.size) malformed()
        readInteger(0)
        readInteger(partLen)
        if (pos != der.size) malformed()
        return out
    }

    /**
     * True when the server's answer means this device's key is finished: it is unknown, it has expired, or
     * its signature was refused. The app then forgets the key and asks for a new sign-in. Every other
     * failure (no network, a server error, a challenge that timed out) keeps the key for another try.
     */
    fun isDefinitiveRejection(errorCode: String): Boolean =
        errorCode.trim().lowercase(Locale.US) in DEFINITIVE_REJECTIONS

    private val DEFINITIVE_REJECTIONS = setOf("unknown_device_key", "device_key_expired", "invalid_device_signature")

    /** The line under the server address on the Account screen. [note] says why there is no 30-day key. */
    fun signedInCaption(expiresAtMs: Long, note: String, zone: TimeZone = TimeZone.getDefault()): String {
        if (expiresAtMs > 0) return "Stays signed in on this device until ${day(expiresAtMs, zone)}"
        val reason = note.trim().take(MAX_NOTE_CHARS)
        return if (reason.isEmpty()) "This device signs out after 24 hours" else "This device signs out after 24 hours ($reason)"
    }

    fun signedOutEverywhereMessage(passkeysLeft: Int, passkeysRemoved: Int): String {
        fun count(n: Int) = if (n == 1) "1 passkey" else "$n passkeys"
        val text = StringBuilder("Signed out on all devices.")
        if (passkeysRemoved > 0) text.append(" ${count(passkeysRemoved)} removed.")
        if (passkeysLeft > 0) {
            text.append(" ${count(passkeysLeft)} ${if (passkeysLeft == 1) "remains" else "remain"} on this account.")
        }
        return text.toString()
    }

    /** One row of the signed-in devices list. The server only knows the kind of device, never its name. */
    fun deviceLine(device: SignedInDevice, zone: TimeZone = TimeZone.getDefault()): String {
        val kind = when (device.kind) {
            "android" -> "Android app"
            "ios" -> "iOS app"
            "web" -> "Web browser"
            else -> "Device"
        }
        return if (device.current) "$kind · this device" else "$kind · last active ${day(device.lastUsedAtMs, zone)}"
    }

    private fun day(ms: Long, zone: TimeZone): String =
        SimpleDateFormat("d MMM yyyy", Locale.US).apply { timeZone = zone }.format(Date(ms))

    private const val MAX_NOTE_CHARS = 48
}

/** A device registered for 30-day sign-in, as the server lists it. Times are milliseconds since 1970. */
data class SignedInDevice(
    val id: String,
    val kind: String,
    val createdAtMs: Long,
    val lastUsedAtMs: Long,
    val expiresAtMs: Long,
    val current: Boolean,
)

/** The key that proves "this is the same device". Faked in unit tests; on a device it is the Android Keystore. */
interface DeviceSigner {
    /** Makes a new key, replacing any earlier one, and returns its public half as base64url SPKI. */
    fun create(): String

    /** Signs [message] and returns base64url of the raw r||s signature. Throws when there is no usable key. */
    fun sign(message: String): String

    fun delete()
}

/** A P-256 key generated inside the Android Keystore. It can sign, and it can be deleted; it cannot be read. */
class KeystoreDeviceSigner(private val alias: String = "fusscam_device_key_v1") : DeviceSigner {
    override fun create(): String {
        val keyStore = keyStore()
        if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        generator.initialize(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build()
        )
        return DeviceKeyProtocol.b64u(generator.generateKeyPair().public.encoded)
    }

    override fun sign(message: String): String {
        val key = keyStore().getKey(alias, null) as? PrivateKey
            ?: throw IllegalStateException("No device key on this device")
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(message.toByteArray(Charsets.UTF_8))
            sign()
        }
        return DeviceKeyProtocol.b64u(DeviceKeyProtocol.derToP1363(der))
    }

    override fun delete() {
        runCatching { keyStore().deleteEntry(alias) }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
    }
}

/** What [FussCamApi] needs from storage. [SessionStore] is the real one; unit tests use one held in memory. */
interface SessionState {
    var token: String
    var userHash: String
    var emailHint: String
    val serverUrl: String

    /** False when secrets live in memory for this run only. A device key is then not worth registering. */
    val isSecureStorageAvailable: Boolean

    /** The id the server gave this device's key at sign-in; blank when there is none. */
    var deviceKeyId: String

    /** When the key stops renewing sessions (milliseconds since 1970); 0 when there is none. */
    var deviceKeyExpiresAtMs: Long

    /** Why this device has no 30-day key, as a short code for the Account screen; blank when it has one. */
    var deviceKeyNote: String

    fun getOrCreateDeviceFp(): String

    /** Forgets the session and the three device-key values. */
    fun clearSession()
}

/** Which of the app's top-level screens to show. */
enum class RootScreen { SIGN_IN, RESTORING, LAN, MAIN }

object SessionRestore {
    /**
     * A saved session whose profile has not loaded yet means "the server has not answered", not "signed out".
     * Showing the sign-in form there would look like the daily sign-out this whole feature removes, because the
     * daily renewal usually happens on exactly that first call.
     */
    fun screenFor(hasProfile: Boolean, hasStoredSession: Boolean, offlineLanMode: Boolean): RootScreen = when {
        hasProfile -> RootScreen.MAIN
        offlineLanMode -> RootScreen.LAN
        hasStoredSession -> RootScreen.RESTORING
        else -> RootScreen.SIGN_IN
    }
}
