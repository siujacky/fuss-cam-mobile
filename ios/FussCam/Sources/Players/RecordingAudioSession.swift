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

/// Shares the app's one audio session between live WebRTC audio and recorded clips.
///
/// While any recording is on screen, WebRTC's audio is suspended (live sound is muted then anyway),
/// so WebRTC never sets the session up under a clip. While a clip plays unmuted, the session is
/// `.playback`. WebRTC is stopped before a clip takes the session, and a clip lets go of the
/// session before WebRTC comes back. Use from the main thread.
final class RecordingAudioSession {
    static let shared = RecordingAudioSession(backend: WebRTCRecordingAudioBackend())

    private let backend: RecordingAudioBackend
    private var recordingOwners = Set<ObjectIdentifier>()
    private var audibleOwners = Set<ObjectIdentifier>()
    private var liveAudioSuspended = false
    private var clipPlaybackActive = false

    init(backend: RecordingAudioBackend) {
        self.backend = backend
    }

    /// Records whether `owner` shows a recording, and whether its clip plays with sound.
    func update(owner: ObjectIdentifier, recordingOnScreen: Bool, clipAudible: Bool) {
        if recordingOnScreen {
            recordingOwners.insert(owner)
        } else {
            recordingOwners.remove(owner)
        }
        if recordingOnScreen && clipAudible {
            audibleOwners.insert(owner)
        } else {
            audibleOwners.remove(owner)
        }
        apply()
    }

    func release(owner: ObjectIdentifier) {
        update(owner: owner, recordingOnScreen: false, clipAudible: false)
    }

    private func apply() {
        let wantLiveSuspended = !recordingOwners.isEmpty
        let wantClipPlayback = !audibleOwners.isEmpty
        if clipPlaybackActive && !wantClipPlayback {
            backend.deactivateClipPlayback()
            clipPlaybackActive = false
        }
        if liveAudioSuspended && !wantLiveSuspended {
            backend.resumeLiveAudio()
            liveAudioSuspended = false
        }
        if !liveAudioSuspended && wantLiveSuspended {
            backend.suspendLiveAudio()
            liveAudioSuspended = true
        }
        if !clipPlaybackActive && wantClipPlayback {
            backend.activateClipPlayback()
            clipPlaybackActive = true
        }
    }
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
