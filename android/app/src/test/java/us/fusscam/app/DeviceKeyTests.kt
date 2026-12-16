package us.fusscam.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import us.fusscam.app.data.DeviceKeyProtocol
import us.fusscam.app.data.RootScreen
import us.fusscam.app.data.SessionRestore
import us.fusscam.app.data.SignedInDevice
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.TimeZone

class DeviceKeyTests {
    private val utc: TimeZone = TimeZone.getTimeZone("UTC")

    /** A DER INTEGER: tag 0x02, one length byte, the bytes. */
    private fun derInt(bytes: ByteArray): ByteArray = byteArrayOf(0x02, bytes.size.toByte()) + bytes

    /** A DER SEQUENCE of two INTEGERs, which is what an ECDSA signature is. */
    private fun derSignature(r: ByteArray, s: ByteArray): ByteArray {
        val body = derInt(r) + derInt(s)
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    private fun assertMalformed(der: ByteArray, what: String) {
        try {
            DeviceKeyProtocol.derToP1363(der)
            fail("accepted $what")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun derToP1363MatchesTheJdkVerifierForRandomSignatures() {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val message = "fuss-cam-device-refresh:k1:c9".toByteArray(Charsets.UTF_8)
        val signer = Signature.getInstance("SHA256withECDSA")
        val verifier = Signature.getInstance("SHA256withECDSAinP1363Format")
        repeat(2000) {
            signer.initSign(pair.private)
            signer.update(message)
            val raw = DeviceKeyProtocol.derToP1363(signer.sign())
            assertEquals(64, raw.size)
            verifier.initVerify(pair.public)
            verifier.update(message)
            assertTrue(verifier.verify(raw))
        }
    }

    @Test
    fun derToP1363PadsShortAndStripsPaddedIntegers() {
        // r one byte short of 32, s carrying the extra zero DER adds when the top bit is set.
        val r31 = ByteArray(31) { 0x11 }
        val s32 = byteArrayOf(0x80.toByte()) + ByteArray(31) { 0x33 }
        val out = DeviceKeyProtocol.derToP1363(derSignature(r31, byteArrayOf(0x00) + s32))
        assertArrayEquals(byteArrayOf(0x00) + r31 + s32, out)

        // r a single byte: 31 zero bytes are put in front of it.
        val sFull = ByteArray(32) { 0x22 }
        val tiny = DeviceKeyProtocol.derToP1363(derSignature(byteArrayOf(0x05), sFull))
        assertArrayEquals(ByteArray(31) + byteArrayOf(0x05) + sFull, tiny)
    }

    @Test
    fun derToP1363RejectsMalformedInput() {
        val good = derSignature(ByteArray(32) { 0x11 }, ByteArray(32) { 0x22 })
        assertMalformed(ByteArray(0), "an empty signature")
        assertMalformed(byteArrayOf(0x31) + good.copyOfRange(1, good.size), "a first byte that is not 0x30")
        assertMalformed(good.copyOfRange(0, good.size - 1), "a truncated signature")
        assertMalformed(derSignature(ByteArray(34) { 0x11 }, ByteArray(32) { 0x22 }), "an integer longer than 33 bytes")
        assertMalformed(
            derSignature(byteArrayOf(0x01) + ByteArray(32) { 0x11 }, ByteArray(32) { 0x22 }),
            "a 33-byte integer that does not start with zero",
        )
        assertMalformed(good + byteArrayOf(0x00), "bytes after the signature")
    }

    @Test
    fun deviceKeyMessagesMatchTheServer() {
        assertEquals("fuss-cam-device-key:AbC", DeviceKeyProtocol.enrollMessage("AbC"))
        assertEquals("fuss-cam-device-refresh:k1:c9", DeviceKeyProtocol.refreshMessage("k1", "c9"))
        assertEquals("ECDSA_P256", DeviceKeyProtocol.ALG)
    }

    @Test
    fun b64uIsUrlSafeWithoutPadding() {
        assertEquals("-__-", DeviceKeyProtocol.b64u(byteArrayOf(-5, -1, -2)))
        assertEquals("AQ", DeviceKeyProtocol.b64u(byteArrayOf(1)))
    }

    @Test
    fun definitiveRejectionsAreOnlyTheKeyIsFinishedCodes() {
        for (code in listOf("unknown_device_key", "device_key_expired", "invalid_device_signature")) {
            assertTrue(code, DeviceKeyProtocol.isDefinitiveRejection(code))
        }
        for (code in listOf("invalid_or_expired_device_challenge", "http_500", "", "otp_invalid", "session_renewal_failed")) {
            assertFalse(code, DeviceKeyProtocol.isDefinitiveRejection(code))
        }
    }

    @Test
    fun signedInCaptionShowsTheDateOrThe24HourFallback() {
        assertEquals(
            "Stays signed in on this device until 15 Jan 2027",
            DeviceKeyProtocol.signedInCaption(1_800_000_000_000L, "", utc),
        )
        assertEquals("This device signs out after 24 hours", DeviceKeyProtocol.signedInCaption(0L, "", utc))
        assertEquals(
            "This device signs out after 24 hours (invalid_device_key)",
            DeviceKeyProtocol.signedInCaption(0L, "invalid_device_key", utc),
        )
    }

    @Test
    fun signedOutEverywhereMessageCountsPasskeys() {
        assertEquals("Signed out on all devices.", DeviceKeyProtocol.signedOutEverywhereMessage(0, 0))
        assertEquals(
            "Signed out on all devices. 1 passkey remains on this account.",
            DeviceKeyProtocol.signedOutEverywhereMessage(1, 0),
        )
        assertEquals(
            "Signed out on all devices. 2 passkeys removed.",
            DeviceKeyProtocol.signedOutEverywhereMessage(0, 2),
        )
        assertEquals(
            "Signed out on all devices. 1 passkey removed. 3 passkeys remain on this account.",
            DeviceKeyProtocol.signedOutEverywhereMessage(3, 1),
        )
    }

    @Test
    fun deviceLineNamesTheKindAndMarksThisDevice() {
        fun device(kind: String, current: Boolean) =
            SignedInDevice("0123456789abcdef", kind, 1_700_000_000_000L, 1_800_000_000_000L, 1_900_000_000_000L, current)
        assertEquals("Android app · this device", DeviceKeyProtocol.deviceLine(device("android", true), utc))
        assertEquals("Web browser · last active 15 Jan 2027", DeviceKeyProtocol.deviceLine(device("web", false), utc))
        assertTrue(DeviceKeyProtocol.deviceLine(device("ios", false), utc).startsWith("iOS app"))
        assertTrue(DeviceKeyProtocol.deviceLine(device("fridge", false), utc).startsWith("Device"))
    }

    @Test
    fun aStoredSessionShowsTheReconnectScreenNotTheSignInForm() {
        // A saved session whose profile has not loaded: the server could not be reached, nobody signed out.
        assertEquals(RootScreen.RESTORING, SessionRestore.screenFor(hasProfile = false, hasStoredSession = true, offlineLanMode = false))
        assertEquals(RootScreen.SIGN_IN, SessionRestore.screenFor(hasProfile = false, hasStoredSession = false, offlineLanMode = false))
        // The LAN wall can be opened from either of those two.
        assertEquals(RootScreen.LAN, SessionRestore.screenFor(hasProfile = false, hasStoredSession = true, offlineLanMode = true))
        assertEquals(RootScreen.LAN, SessionRestore.screenFor(hasProfile = false, hasStoredSession = false, offlineLanMode = true))
        for (stored in listOf(true, false)) {
            for (lan in listOf(true, false)) {
                assertEquals(RootScreen.MAIN, SessionRestore.screenFor(hasProfile = true, hasStoredSession = stored, offlineLanMode = lan))
            }
        }
    }
}
