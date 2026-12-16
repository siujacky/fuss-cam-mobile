import AVFoundation
import WebRTC

/// The steps taken on the app's one audio session while recordings are on screen.
protocol RecordingAudioBackend: AnyObject {
    /// Stops WebRTC's own audio, so it does not set the session up while a recording shows.
    func suspendLiveAudio()
    /// Lets WebRTC set the session up again and restart live audio.
    func resumeLiveAudio()
    /// A `.playback` session for the clip, so the silent switch does not mute it.
    func activateClipPlayback()
    /// Ends the clip's session and lets other apps' audio come back.
    func deactivateClipPlayback()
}

final class RecordingAudioSession {
    private let backend: RecordingAudioBackend

    init(backend: RecordingAudioBackend) {
        self.backend = backend
    }

    func update(owner: ObjectIdentifier, recordingOnScreen: Bool, clipAudible: Bool) {}

    func release(owner: ObjectIdentifier) {}
}

/// The real steps, through WebRTC's `RTCAudioSession`. It wraps the shared AVAudioSession, and
/// WebRTC's audio unit takes the same lock, so the two never change the session at the same time.
final class WebRTCRecordingAudioBackend: RecordingAudioBackend {
    private var savedCategory: AVAudioSession.Category?
    private var savedMode: AVAudioSession.Mode = .default
    private var savedOptions: AVAudioSession.CategoryOptions = []

    func suspendLiveAudio() {
        let rtc = RTCAudioSession.sharedInstance()
        // With manual audio on and audio off, WebRTC stops its audio unit and releases the session.
        rtc.isAudioEnabled = false
        rtc.useManualAudio = true
    }

    func resumeLiveAudio() {
        // WebRTC then sets the session up again, and restarts its audio unit if a call has audio.
        RTCAudioSession.sharedInstance().useManualAudio = false
    }

    func activateClipPlayback() {
        let rtc = RTCAudioSession.sharedInstance()
        rtc.lockForConfiguration()
        defer { rtc.unlockForConfiguration() }
        savedCategory = AVAudioSession.Category(rawValue: rtc.category)
        savedMode = AVAudioSession.Mode(rawValue: rtc.mode)
        savedOptions = rtc.categoryOptions
        do {
            try rtc.setCategory(.playback, mode: .moviePlayback, options: [])
            try rtc.setActive(true)
        } catch {
            NSLog("FussCam: no playback audio session for the recording: %@", error.localizedDescription)
        }
    }

    func deactivateClipPlayback() {
        let rtc = RTCAudioSession.sharedInstance()
        rtc.lockForConfiguration()
        defer { rtc.unlockForConfiguration() }
        do {
            try rtc.setActive(false)
        } catch {
            NSLog("FussCam: the recording's audio session did not end: %@", error.localizedDescription)
        }
        if let category = savedCategory {
            try? rtc.setCategory(category, mode: savedMode, options: savedOptions)
        }
        savedCategory = nil
    }
}
