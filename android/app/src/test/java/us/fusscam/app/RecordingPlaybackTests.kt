package us.fusscam.app

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import us.fusscam.app.data.ClipSoundFallback
import us.fusscam.app.data.ClipSoundSettings
import us.fusscam.app.data.RecProtocol
import us.fusscam.app.data.RecordingSpan
import us.fusscam.app.ui.clipPausedBySystem

/**
 * How the app picks the moments it asks the NVR for when playing recordings.
 * The NVR lists span starts cut down to whole seconds: footage listed at 10:00:00 may really begin
 * at 10:00:00.271695, and asking for 10:00:00 then gets "no footage".
 */
class RecordingPlaybackTests {
    private fun ms(iso: String): Long = RecProtocol.parseIso8601UtcMs(iso)!!

    private fun span(startIso: String, durationSec: Double) =
        RecordingSpan(startIso = startIso, durationSec = durationSec, tier = "ssd", startEpochMs = ms(startIso))

    // 10:00:00 to 10:10:00, and 12:00:00 to 12:05:00
    private val morning = span("2026-12-15T10:00:00Z", 600.0)
    private val noon = span("2026-12-15T12:00:00Z", 300.0)

    @Test
    fun safeStartNeverAsksForTheListedStartOfARecording() {
        assertEquals(ms("2026-12-15T10:00:01Z"), RecProtocol.safeStartMs(ms("2026-12-15T10:00:00Z"), listOf(morning)))
        assertEquals(ms("2026-12-15T10:00:01Z"), RecProtocol.safeStartMs(ms("2026-12-15T10:00:00.700Z"), listOf(morning)))
    }

    @Test
    fun safeStartKeepsTheRequestedSecondInsideARecording() {
        assertEquals(ms("2026-12-15T10:04:31Z"), RecProtocol.safeStartMs(ms("2026-12-15T10:04:31.900Z"), listOf(morning)))
        assertEquals(ms("2026-12-15T10:00:01Z"), RecProtocol.safeStartMs(ms("2026-12-15T10:00:01Z"), listOf(morning)))
    }

    @Test
    fun safeStartMovesAMomentInAGapToOneSecondIntoTheNextRecording() {
        val spans = listOf(noon, morning)
        assertEquals(ms("2026-12-15T12:00:01Z"), RecProtocol.safeStartMs(ms("2026-12-15T11:30:00Z"), spans))
        assertEquals(ms("2026-12-15T10:00:01Z"), RecProtocol.safeStartMs(ms("2026-12-15T06:00:00Z"), spans))
    }

    @Test
    fun safeStartIsNullWhenNothingIsRecordedAtOrAfterTheMoment() {
        assertNull(RecProtocol.safeStartMs(ms("2026-12-15T12:05:00Z"), listOf(morning, noon)))
        assertNull(RecProtocol.safeStartMs(ms("2026-12-15T10:00:00Z"), emptyList()))
    }

    @Test
    fun safeStartSkipsARecordingTooShortToStartInSafely() {
        val blip = span("2026-12-15T09:59:00Z", 0.8)
        assertEquals(ms("2026-12-15T10:00:01Z"), RecProtocol.safeStartMs(ms("2026-12-15T09:59:00Z"), listOf(blip, morning)))
    }

    @Test
    fun safeStartKeepsAMarginAfterAStartWithMilliseconds() {
        // A span cut at the edge of the share's recording window starts at an exact moment.
        val clipped = span("2026-12-15T10:00:00.271Z", 60.0)
        assertEquals(ms("2026-12-15T10:00:01.271Z"), RecProtocol.safeStartMs(ms("2026-12-15T10:00:00.271Z"), listOf(clipped)))
    }

    @Test
    fun nextPieceFollowsStraightOnInsideARecording() {
        assertEquals(ms("2026-12-15T10:00:21Z"), RecProtocol.nextPieceStartMs(ms("2026-12-15T10:00:01Z"), 20.0, listOf(morning)))
    }

    @Test
    fun nextPieceJumpsAGapToOneSecondIntoTheNextRecording() {
        assertEquals(
            ms("2026-12-15T12:00:01Z"),
            RecProtocol.nextPieceStartMs(ms("2026-12-15T10:09:50Z"), 20.0, listOf(morning, noon)),
        )
    }

    @Test
    fun nextPieceIsNullAfterTheLastRecording() {
        assertNull(RecProtocol.nextPieceStartMs(ms("2026-12-15T12:04:50Z"), 20.0, listOf(morning, noon)))
    }

    @Test
    fun piecesLastAtMostTwentySecondsForTheNvrsCurrentLinkProgram() {
        // It reads a whole clip under one 25 s limit, so longer pieces get cut off.
        assertEquals(20.0, RecProtocol.DEFAULT_PLAY_DURATION_SEC, 0.0)
        assertEquals(20.0, RecProtocol.AUTO_ADVANCE_DURATION_SEC, 0.0)
    }

    @Test
    fun nextPieceAlwaysMovesForward() {
        // A piece reported as lasting under a second, or with no length, must not be asked for again.
        val start = ms("2026-12-15T10:00:01Z")
        assertEquals(ms("2026-12-15T10:00:02Z"), RecProtocol.nextPieceStartMs(start, 0.4, listOf(morning)))
        assertEquals(ms("2026-12-15T10:00:02Z"), RecProtocol.nextPieceStartMs(start, Double.NaN, listOf(morning)))
        // An absurd length from the NVR must not wrap around to the start of the day.
        assertNull(RecProtocol.nextPieceStartMs(start, 1e300, listOf(morning, noon)))
    }

    @Test
    fun aClipWithSoundThatWillNotPlayIsFetchedOnceMoreWithoutSound() {
        val fallback = ClipSoundFallback()
        assertTrue(fallback.withSound)
        assertTrue(fallback.shouldRetryWithoutSound(failedClipHadSound = true))
        // The clip without sound fails too: that is final, and sound was not the cause.
        assertFalse(fallback.shouldRetryWithoutSound(failedClipHadSound = false))
        assertTrue(fallback.withSound)
    }

    @Test
    fun laterPiecesSkipSoundOnceAClipPlayedOnlyWithoutIt() {
        val fallback = ClipSoundFallback()
        assertTrue(fallback.shouldRetryWithoutSound(failedClipHadSound = true))
        fallback.clipPlaying(hadSound = false)
        assertFalse(fallback.withSound)
        assertFalse(fallback.shouldRetryWithoutSound(failedClipHadSound = false))
        fallback.reset()
        assertTrue(fallback.withSound)
    }

    @Test
    fun soundStaysOnWhenNoClipWithSoundHasFailed() {
        val fallback = ClipSoundFallback()
        fallback.clipPlaying(hadSound = true)
        fallback.clipPlaying(hadSound = false)
        assertTrue(fallback.withSound)
    }

    @Test
    fun aClipWithSoundTakesAudioFocusAndAMutedOneLeavesOtherAppsAlone() {
        assertEquals(ClipSoundSettings(volume = 1f, takesAudioFocus = true), RecProtocol.clipSoundSettings(muted = false))
        assertEquals(ClipSoundSettings(volume = 0f, takesAudioFocus = false), RecProtocol.clipSoundSettings(muted = true))
    }

    @Test
    fun thePauseButtonFollowsAPauseByTheSystem() {
        assertTrue(clipPausedBySystem(playWhenReady = false, reason = Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS))
        assertTrue(clipPausedBySystem(playWhenReady = false, reason = Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY))
        assertFalse(clipPausedBySystem(playWhenReady = false, reason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST))
        assertFalse(clipPausedBySystem(playWhenReady = true, reason = Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS))
    }

    @Test
    fun aFailedClipSaysSoInsteadOfLeavingABlackScreen() {
        assertEquals(
            "This recording could not be played (ERROR_CODE_DECODING_FAILED). Pick another moment, or go live.",
            RecProtocol.clipFailedMessage("ERROR_CODE_DECODING_FAILED"),
        )
        assertEquals(
            "This recording could not be played. Pick another moment, or go live.",
            RecProtocol.clipFailedMessage("  "),
        )
    }
}
