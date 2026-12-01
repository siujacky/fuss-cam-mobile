package us.fusscam.app

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import us.fusscam.app.data.AnubisPowSolver
import us.fusscam.app.data.LanRtspProfile
import us.fusscam.app.data.NvrChannel
import us.fusscam.app.data.WallStateLogic
import us.fusscam.app.player.RtspTilePlayer
import java.security.MessageDigest

class FussCamUnitTests {
    @Test
    fun anubisPowSolverFindsValidNonce() = runTest {
        val challenge = "unit-test-challenge-12345"
        val difficulty = 12
        val nonce = AnubisPowSolver.solve(challenge, difficulty)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$challenge:$nonce".toByteArray(Charsets.UTF_8))
        val bits = AnubisPowSolver.countLeadingZeroBits(digest)
        assertTrue("Expected >= $difficulty leading zero bits, got $bits", bits >= difficulty)
    }

    @Test
    fun wallPrefersSubstreamInGridAndHdWhenFocused() {
        val channels = listOf(
            NvrChannel("cam1", "2560x1920", online = true),
            NvrChannel("cam1_sub", "960x720", online = true),
        )
        assertEquals("cam1_sub", WallStateLogic.preferredChannel(channels, preferHd = false))
        assertEquals("cam1", WallStateLogic.preferredChannel(channels, preferHd = true))
        assertEquals("cam1_sub", WallStateLogic.preferredChannel(channels, preferHd = true, requested = "cam1_sub"))
    }

    @Test
    fun lanRtspProfileSwitchesBetweenSubAndMain() {
        val p = LanRtspProfile(
            name = "Front",
            subUrl = "rtsp://192.0.2.10:554/cam1_sub",
            mainUrl = "rtsp://192.0.2.10:554/cam1",
        )
        assertEquals("rtsp://192.0.2.10:554/cam1_sub", p.urlFor(preferHd = false))
        assertEquals("rtsp://192.0.2.10:554/cam1", p.urlFor(preferHd = true))
    }

    @Test
    fun qrCodeParserHandlesClaimShareAndRawOtp() {
        assertEquals("claim" to "ABCD-2345", WallStateLogic.parseQrCode("https://fuss-cam.us/#claim=ABCD-2345"))
        assertEquals("share" to "WXYZ-6789", WallStateLogic.parseQrCode("https://fuss-cam.us/#share=WXYZ-6789"))
        assertEquals("raw" to "PQRS-4567", WallStateLogic.parseQrCode("PQRS-4567"))
    }

    @Test
    fun backoffIsBoundedPerTile() {
        assertEquals(2_000L, WallStateLogic.boundedBackoffMs(0))
        assertEquals(4_000L, WallStateLogic.boundedBackoffMs(1))
        assertEquals(20_000L, WallStateLogic.boundedBackoffMs(10))
    }

    @Test
    fun rtspBufferDurationsSatisfyMedia3LoadControlContract() {
        assertTrue(RtspTilePlayer.BUFFER_FOR_PLAYBACK_MS > 0)
        assertTrue(RtspTilePlayer.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS >= RtspTilePlayer.BUFFER_FOR_PLAYBACK_MS)
        assertTrue(RtspTilePlayer.MIN_BUFFER_MS >= RtspTilePlayer.BUFFER_FOR_PLAYBACK_MS)
        assertTrue(RtspTilePlayer.MIN_BUFFER_MS >= RtspTilePlayer.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
        assertTrue(RtspTilePlayer.MAX_BUFFER_MS >= RtspTilePlayer.MIN_BUFFER_MS)
    }
}
