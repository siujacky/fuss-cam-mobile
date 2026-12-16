import XCTest
@testable import FussCam

/// How the app picks the moments it asks the NVR for, and shares the audio session, when it plays
/// recordings. The NVR lists span starts cut down to whole seconds: footage listed at 10:00:00 may
/// really begin at 10:00:00.271695, and asking for 10:00:00 then gets "no footage".
final class RecordingPlaybackTests: XCTestCase {
    private func ms(_ iso: String) -> Int64 {
        guard let value = RecProtocol.parseIso8601UtcMs(iso) else {
            XCTFail("unreadable time \(iso)")
            return 0
        }
        return value
    }

    private func span(_ startIso: String, _ durationSec: Double) -> RecordingSpan {
        RecordingSpan(startIso: startIso, durationSec: durationSec, tier: "ssd", startEpochMs: ms(startIso))
    }

    // 10:00:00 to 10:10:00, and 12:00:00 to 12:05:00
    private var morning: RecordingSpan { span("2026-12-15T10:00:00Z", 600.0) }
    private var noon: RecordingSpan { span("2026-12-15T12:00:00Z", 300.0) }

    // MARK: Safe start

    func testSafeStartNeverAsksForTheListedStartOfARecording() {
        XCTAssertEqual(RecProtocol.safeStartMs(requestedMs: ms("2026-12-15T10:00:00Z"), spans: [morning]), ms("2026-12-15T10:00:01Z"))
        XCTAssertEqual(RecProtocol.safeStartMs(requestedMs: ms("2026-12-15T10:00:00.700Z"), spans: [morning]), ms("2026-12-15T10:00:01Z"))
    }

    func testSafeStartKeepsTheRequestedSecondInsideARecording() {
        XCTAssertEqual(RecProtocol.safeStartMs(requestedMs: ms("2026-12-15T10:04:31.900Z"), spans: [morning]), ms("2026-12-15T10:04:31Z"))
        XCTAssertEqual(RecProtocol.safeStartMs(requestedMs: ms("2026-12-15T10:00:01Z"), spans: [morning]), ms("2026-12-15T10:00:01Z"))
    }

    func testSafeStartMovesAMomentInAGapToOneSecondIntoTheNextRecording() {
        let spans = [noon, morning]
        XCTAssertEqual(RecProtocol.safeStartMs(requestedMs: ms("2026-12-15T11:30:00Z"), spans: spans), ms("2026-12-15T12:00:01Z"))
        XCTAssertEqual(RecProtocol.safeStartMs(requestedMs: ms("2026-12-15T06:00:00Z"), spans: spans), ms("2026-12-15T10:00:01Z"))
    }

    func testSafeStartIsNilWhenNothingIsRecordedAtOrAfterTheMoment() {
        XCTAssertNil(RecProtocol.safeStartMs(requestedMs: ms("2026-12-15T12:05:00Z"), spans: [morning, noon]))
        XCTAssertNil(RecProtocol.safeStartMs(requestedMs: ms("2026-12-15T10:00:00Z"), spans: []))
    }

    func testSafeStartSkipsARecordingTooShortToStartInSafely() {
        let blip = span("2026-12-15T09:59:00Z", 0.8)
        XCTAssertEqual(RecProtocol.safeStartMs(requestedMs: ms("2026-12-15T09:59:00Z"), spans: [blip, morning]), ms("2026-12-15T10:00:01Z"))
    }

    func testSafeStartKeepsAMarginAfterAStartWithMilliseconds() {
        // A span cut at the edge of the share's recording window starts at an exact moment.
        let clipped = span("2026-12-15T10:00:00.271Z", 60.0)
        XCTAssertEqual(RecProtocol.safeStartMs(requestedMs: ms("2026-12-15T10:00:00.271Z"), spans: [clipped]), ms("2026-12-15T10:00:01.271Z"))
    }

    // MARK: Next piece

    func testNextPieceFollowsStraightOnInsideARecording() {
        XCTAssertEqual(
            RecProtocol.nextPieceStartMs(pieceStartMs: ms("2026-12-15T10:00:01Z"), pieceDurationSec: 20.0, spans: [morning]),
            ms("2026-12-15T10:00:21Z")
        )
    }

    func testNextPieceJumpsAGapToOneSecondIntoTheNextRecording() {
        XCTAssertEqual(
            RecProtocol.nextPieceStartMs(pieceStartMs: ms("2026-12-15T10:09:50Z"), pieceDurationSec: 20.0, spans: [morning, noon]),
            ms("2026-12-15T12:00:01Z")
        )
    }

    func testNextPieceIsNilAfterTheLastRecording() {
        XCTAssertNil(RecProtocol.nextPieceStartMs(pieceStartMs: ms("2026-12-15T12:04:50Z"), pieceDurationSec: 20.0, spans: [morning, noon]))
    }

    func testNextPieceAlwaysMovesForward() {
        // A piece reported as lasting under a second, or with no length, must not be asked for again.
        let start = ms("2026-12-15T10:00:01Z")
        XCTAssertEqual(RecProtocol.nextPieceStartMs(pieceStartMs: start, pieceDurationSec: 0.4, spans: [morning]), ms("2026-12-15T10:00:02Z"))
        XCTAssertEqual(RecProtocol.nextPieceStartMs(pieceStartMs: start, pieceDurationSec: .nan, spans: [morning]), ms("2026-12-15T10:00:02Z"))
        // An absurd length from the NVR must not wrap around to the start of the day.
        XCTAssertNil(RecProtocol.nextPieceStartMs(pieceStartMs: start, pieceDurationSec: 1e300, spans: [morning, noon]))
    }

    func testPiecesLastAtMostTwentySecondsForTheNvrsCurrentLinkProgram() {
        // It reads a whole clip under one 25 s limit, so longer pieces get cut off.
        XCTAssertEqual(RecProtocol.defaultPlayDurationSec, 20.0)
        XCTAssertEqual(RecProtocol.autoAdvanceDurationSec, 20.0)
    }

    // MARK: A clip that will not play

    func testAClipWithSoundThatWillNotPlayIsFetchedOnceMoreWithoutSound() {
        var fallback = ClipSoundFallback()
        XCTAssertTrue(fallback.withSound)
        XCTAssertTrue(fallback.shouldRetryWithoutSound(failedClipHadSound: true))
        // The clip without sound fails too: that is final, and sound was not the cause.
        XCTAssertFalse(fallback.shouldRetryWithoutSound(failedClipHadSound: false))
        XCTAssertTrue(fallback.withSound)
    }

    func testLaterPiecesSkipSoundOnceAClipPlayedOnlyWithoutIt() {
        var fallback = ClipSoundFallback()
        XCTAssertTrue(fallback.shouldRetryWithoutSound(failedClipHadSound: true))
        fallback.clipPlaying(hadSound: false)
        XCTAssertFalse(fallback.withSound)
        XCTAssertFalse(fallback.shouldRetryWithoutSound(failedClipHadSound: false))
        fallback.reset()
        XCTAssertTrue(fallback.withSound)
    }

    func testSoundStaysOnWhenNoClipWithSoundHasFailed() {
        var fallback = ClipSoundFallback()
        fallback.clipPlaying(hadSound: true)
        fallback.clipPlaying(hadSound: false)
        XCTAssertTrue(fallback.withSound)
    }

    func testAFailedClipSaysSoInsteadOfLeavingABlackScreen() {
        XCTAssertEqual(
            RecProtocol.clipFailedMessage("Cannot Open"),
            "This recording could not be played (Cannot Open). Pick another moment, or go live."
        )
        XCTAssertEqual(
            RecProtocol.clipFailedMessage("  "),
            "This recording could not be played. Pick another moment, or go live."
        )
    }

    // MARK: Audio session

    func testARecordingStopsLiveAudioBeforeItsClipTakesTheSession() {
        let backend = FakeRecordingAudioBackend()
        let session = RecordingAudioSession(backend: backend)
        let tile = NSObject()
        session.update(owner: ObjectIdentifier(tile), recordingOnScreen: true, clipAudible: false)
        XCTAssertEqual(backend.steps, ["suspend live"])
        session.update(owner: ObjectIdentifier(tile), recordingOnScreen: true, clipAudible: true)
        XCTAssertEqual(backend.steps, ["suspend live", "clip on"])
        // The next piece changes nothing.
        session.update(owner: ObjectIdentifier(tile), recordingOnScreen: true, clipAudible: true)
        XCTAssertEqual(backend.steps, ["suspend live", "clip on"])
    }

    func testAClipThatAppearsWithSoundStillStopsLiveAudioFirst() {
        let backend = FakeRecordingAudioBackend()
        let session = RecordingAudioSession(backend: backend)
        let tile = NSObject()
        session.update(owner: ObjectIdentifier(tile), recordingOnScreen: true, clipAudible: true)
        XCTAssertEqual(backend.steps, ["suspend live", "clip on"])
    }

    func testGoingLiveEndsTheClipSessionBeforeLiveAudioResumes() {
        let backend = FakeRecordingAudioBackend()
        let session = RecordingAudioSession(backend: backend)
        let tile = NSObject()
        session.update(owner: ObjectIdentifier(tile), recordingOnScreen: true, clipAudible: true)
        backend.steps.removeAll()
        session.update(owner: ObjectIdentifier(tile), recordingOnScreen: false, clipAudible: false)
        XCTAssertEqual(backend.steps, ["clip off", "resume live"])
    }

    func testMutingAClipGivesUpTheSessionButKeepsLiveAudioStopped() {
        let backend = FakeRecordingAudioBackend()
        let session = RecordingAudioSession(backend: backend)
        let tile = NSObject()
        session.update(owner: ObjectIdentifier(tile), recordingOnScreen: true, clipAudible: true)
        backend.steps.removeAll()
        session.update(owner: ObjectIdentifier(tile), recordingOnScreen: true, clipAudible: false)
        XCTAssertEqual(backend.steps, ["clip off"])
    }

    func testNoClipSessionWithoutARecordingOnScreen() {
        let backend = FakeRecordingAudioBackend()
        let session = RecordingAudioSession(backend: backend)
        let tile = NSObject()
        session.update(owner: ObjectIdentifier(tile), recordingOnScreen: false, clipAudible: true)
        XCTAssertEqual(backend.steps, [])
    }

    func testReleasingATileGivesLiveAudioBack() {
        let backend = FakeRecordingAudioBackend()
        let session = RecordingAudioSession(backend: backend)
        let tile = NSObject()
        session.update(owner: ObjectIdentifier(tile), recordingOnScreen: true, clipAudible: true)
        backend.steps.removeAll()
        session.release(owner: ObjectIdentifier(tile))
        XCTAssertEqual(backend.steps, ["clip off", "resume live"])
        session.release(owner: ObjectIdentifier(tile))
        XCTAssertEqual(backend.steps, ["clip off", "resume live"])
    }

    func testLiveAudioStaysStoppedWhileAnotherTileStillShowsARecording() {
        let backend = FakeRecordingAudioBackend()
        let session = RecordingAudioSession(backend: backend)
        let first = NSObject()
        let second = NSObject()
        session.update(owner: ObjectIdentifier(first), recordingOnScreen: true, clipAudible: false)
        session.update(owner: ObjectIdentifier(second), recordingOnScreen: true, clipAudible: false)
        session.release(owner: ObjectIdentifier(first))
        XCTAssertEqual(backend.steps, ["suspend live"])
        session.release(owner: ObjectIdentifier(second))
        XCTAssertEqual(backend.steps, ["suspend live", "resume live"])
    }
}

private final class FakeRecordingAudioBackend: RecordingAudioBackend {
    var steps: [String] = []

    func suspendLiveAudio() { steps.append("suspend live") }
    func resumeLiveAudio() { steps.append("resume live") }
    func activateClipPlayback() { steps.append("clip on") }
    func deactivateClipPlayback() { steps.append("clip off") }
}
