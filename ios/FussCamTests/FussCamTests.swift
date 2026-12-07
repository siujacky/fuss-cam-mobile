import CryptoKit
import XCTest
@testable import FussCam

final class FussCamTests: XCTestCase {
    func testAnubisPowSolverFindsValidNonce() async throws {
        let challenge = "ios-xctest-challenge-9876"
        let difficulty = 12
        let nonce = try await AnubisPowSolver.solve(challenge: challenge, difficulty: difficulty)
        let digest = SHA256.hash(data: Data("\(challenge):\(nonce)".utf8))
        let bits = AnubisPowSolver.countLeadingZeroBits(digest)
        XCTAssertGreaterThanOrEqual(bits, difficulty)
    }

    func testAnubisPowSolverThrowsOnCancellation() async {
        let task = Task {
            try await AnubisPowSolver.solve(challenge: "cancel-test", difficulty: 24)
        }
        task.cancel()
        do {
            _ = try await task.value
            XCTFail("Expected CancellationError")
        } catch is CancellationError {
            // Expected
        } catch {
            XCTFail("Unexpected error: \(error)")
        }
    }

    func testWallPrefersSubstreamInGridAndHdWhenFocused() {
        let channels = [
            NvrChannel(name: "cam1", res: "2560x1920", online: true),
            NvrChannel(name: "cam1_sub", res: "960x720", online: true),
        ]
        XCTAssertEqual(WallStateLogic.preferredChannel(channels: channels, preferHd: false), "cam1_sub")
        XCTAssertEqual(WallStateLogic.preferredChannel(channels: channels, preferHd: true), "cam1")
        XCTAssertEqual(WallStateLogic.preferredChannel(channels: channels, preferHd: true, requested: "cam1_sub"), "cam1_sub")
    }

    func testLanRtspProfileSwitchesSubAndMain() {
        let p = LanRtspProfile(
            name: "Yard",
            subUrl: "rtsp://192.0.2.10:554/cam1_sub",
            mainUrl: "rtsp://192.0.2.10:554/cam1"
        )
        XCTAssertEqual(p.url(preferHd: false), "rtsp://192.0.2.10:554/cam1_sub")
        XCTAssertEqual(p.url(preferHd: true), "rtsp://192.0.2.10:554/cam1")
    }

    func testQrCodeParserHandlesClaimShareRawAndRejectsUntrustedOrigins() {
        let claim = WallStateLogic.parseQrCode("https://fuss-cam.us/#claim=ABCD-2345")
        XCTAssertEqual(claim.kind, "claim")
        XCTAssertEqual(claim.code, "ABCD-2345")

        let share = WallStateLogic.parseQrCode("https://fuss-cam.us/#share=WXYZ-6789&utm=1")
        XCTAssertEqual(share.kind, "share")
        XCTAssertEqual(share.code, "WXYZ-6789")

        let encoded = WallStateLogic.parseQrCode("https://fuss-cam.us/#claim=ABCD%2D2345")
        XCTAssertEqual(encoded.kind, "claim")
        XCTAssertEqual(encoded.code, "ABCD-2345")

        let raw = WallStateLogic.parseQrCode("PQRS-4567")
        XCTAssertEqual(raw.kind, "raw")
        XCTAssertEqual(raw.code, "PQRS-4567")

        XCTAssertEqual(WallStateLogic.parseQrCode("http://fuss-cam.us/#claim=ABCD-2345").kind, "invalid")
        XCTAssertEqual(WallStateLogic.parseQrCode("https://evil.example/#share=WXYZ-6789").kind, "invalid")
        XCTAssertEqual(WallStateLogic.parseQrCode("https://fuss-cam.us.evil.example/#claim=ABCD-2345").kind, "invalid")
        XCTAssertEqual(WallStateLogic.parseQrCode("abc").kind, "invalid")
    }

    func testIdUrlValidationAndRtspPasswordMasking() {
        XCTAssertTrue(WallStateLogic.isValidCamId("0123456789abcdef"))
        XCTAssertFalse(WallStateLogic.isValidCamId("../bad"))
        XCTAssertTrue(WallStateLogic.isValidShareId("0123456789ab"))
        XCTAssertFalse(WallStateLogic.isValidShareId("bad"))

        XCTAssertTrue(WallStateLogic.isValidServerUrl("https://fuss-cam.us"))
        XCTAssertFalse(WallStateLogic.isValidServerUrl("http://fuss-cam.us"))

        XCTAssertTrue(WallStateLogic.isValidRtspUrl("rtsp://192.168.1.10:554/cam1"))
        XCTAssertTrue(WallStateLogic.isValidRtspUrl("rtsps://admin:pass@192.168.1.10:322/cam1"))
        XCTAssertTrue(WallStateLogic.isValidRtspUrl("", allowEmpty: true))
        XCTAssertFalse(WallStateLogic.isValidRtspUrl("file:///etc/passwd"))
        XCTAssertFalse(WallStateLogic.isValidRtspUrl("http://192.168.1.10/cam1"))

        XCTAssertEqual(
            WallStateLogic.maskRtspPassword("rtsp://admin:secret123@192.168.1.10:554/cam1"),
            "rtsp://admin:••••@192.168.1.10:554/cam1"
        )
        XCTAssertEqual(
            WallStateLogic.maskRtspPassword("rtsps://user:p@ss:word@10.0.0.5:322/stream?ch=1"),
            "rtsps://user:••••@10.0.0.5:322/stream?ch=1"
        )
        XCTAssertEqual(
            WallStateLogic.maskRtspPassword("rtsp://192.168.1.10:554/cam1"),
            "rtsp://192.168.1.10:554/cam1"
        )
    }

    func testBoundedBackoffCapsAtTwentySeconds() {
        XCTAssertEqual(WallStateLogic.boundedBackoffSeconds(attempt: 0), 2.0)
        XCTAssertEqual(WallStateLogic.boundedBackoffSeconds(attempt: 1), 4.0)
        XCTAssertEqual(WallStateLogic.boundedBackoffSeconds(attempt: 10), 20.0)
    }

    func testPtzScopeAndCameraPermissionsCoverAllFiveScopes() {
        XCTAssertTrue(ShareScope.allowsPtz(scope: "owner", role: "owner"))
        XCTAssertFalse(ShareScope.allowsPtz(scope: "view", role: "shared"))
        XCTAssertFalse(ShareScope.allowsPtz(scope: "view_audio", role: "shared"))
        XCTAssertTrue(ShareScope.allowsPtz(scope: "view_ptz", role: "shared"))
        XCTAssertTrue(ShareScope.allowsPtz(scope: "view_audio_ptz", role: "shared"))

        XCTAssertEqual(ShareScope.displayLabel("view"), "Video Only")
        XCTAssertEqual(ShareScope.displayLabel("view_audio"), "Video + Audio")
        XCTAssertEqual(ShareScope.displayLabel("view_ptz"), "Video + PTZ")
        XCTAssertEqual(ShareScope.displayLabel("view_audio_ptz"), "Video + Audio + PTZ")
        XCTAssertEqual(ShareScope.fromWire("view_ptz"), .viewPtz)
        XCTAssertEqual(ShareScope.fromWire("view_audio_ptz"), .viewAudioPtz)

        // Fallback when can_ptz is absent
        let ownerCam = PtzProtocol.parseCameraItem([
            "cam_id": "0123456789abcdef",
            "label": "Home NVR",
            "role": "owner",
            "scope": "owner",
            "stream_modes": "webrtc,nvr",
            "online": true,
        ])
        XCTAssertNotNil(ownerCam)
        XCTAssertTrue(ownerCam?.isOwner == true)
        XCTAssertTrue(ownerCam?.canPtz == true)

        let sharedViewCam = PtzProtocol.parseCameraItem([
            "cam_id": "0123456789abcdef",
            "label": "Front",
            "role": "shared",
            "scope": "view",
            "online": true,
        ])
        XCTAssertFalse(sharedViewCam?.isOwner == true)
        XCTAssertFalse(sharedViewCam?.canPtz == true)

        let sharedAudioCam = PtzProtocol.parseCameraItem([
            "cam_id": "0123456789abcdef",
            "label": "Front",
            "role": "shared",
            "scope": "view_audio",
            "online": true,
        ])
        XCTAssertFalse(sharedAudioCam?.canPtz == true)

        let sharedPtzCam = PtzProtocol.parseCameraItem([
            "cam_id": "0123456789abcdef",
            "label": "Driveway",
            "role": "shared",
            "scope": "view_ptz",
            "online": true,
        ])
        XCTAssertFalse(sharedPtzCam?.isOwner == true)
        XCTAssertTrue(sharedPtzCam?.canPtz == true)

        let sharedAudioPtzCam = PtzProtocol.parseCameraItem([
            "cam_id": "0123456789abcdef",
            "label": "Backyard",
            "role": "shared",
            "scope": "view_audio_ptz",
            "can_ptz": true,
            "online": true,
        ])
        XCTAssertFalse(sharedAudioPtzCam?.isOwner == true)
        XCTAssertTrue(sharedAudioPtzCam?.canPtz == true)

        let explicitDenied = PtzProtocol.parseCameraItem([
            "cam_id": "0123456789abcdef",
            "label": "Locked",
            "role": "shared",
            "scope": "view_ptz",
            "can_ptz": false,
            "online": true,
        ])
        XCTAssertFalse(explicitDenied?.canPtz == true)

        let constructed = CameraItem(
            camId: "0123456789abcdef",
            label: "Direct",
            role: "shared",
            scope: "view_audio_ptz",
            streamModes: "webrtc",
            allowedChannels: "*",
            online: true
        )
        XCTAssertTrue(constructed.canPtz)
        XCTAssertFalse(constructed.isOwner)
    }

    func testPtzCommandSerializationMatchesLockedWireContract() throws {
        let moveNvr = try XCTUnwrap(PtzProtocol.buildCommandPayload(
            action: "move",
            reqId: "m17331001",
            channel: "cam1_sub",
            dir: .left,
            speed: PtzSpeed.normal.rawValue,
            timeoutMs: 1800
        ))
        XCTAssertEqual(moveNvr["type"] as? String, "ptz")
        XCTAssertEqual(moveNvr["req_id"] as? String, "m17331001")
        XCTAssertEqual(moveNvr["channel"] as? String, "cam1_sub")
        XCTAssertEqual(moveNvr["action"] as? String, "move")
        XCTAssertEqual(moveNvr["dir"] as? String, "left")
        XCTAssertEqual((moveNvr["speed"] as? Double) ?? 0.0, 0.6, accuracy: 0.001)
        XCTAssertEqual(moveNvr["timeout_ms"] as? Int, 1800)

        // Single cam omits channel
        let moveSingle = try XCTUnwrap(PtzProtocol.buildCommandPayload(
            action: "move",
            reqId: "m17331002",
            channel: "",
            dir: .upRight,
            speed: PtzSpeed.fast.rawValue,
            timeoutMs: 5000
        ))
        XCTAssertNil(moveSingle["channel"])
        XCTAssertEqual(moveSingle["dir"] as? String, "up_right")
        XCTAssertEqual((moveSingle["speed"] as? Double) ?? 0.0, 1.0, accuracy: 0.001)
        XCTAssertEqual(moveSingle["timeout_ms"] as? Int, 2500)

        let stopCmd = try XCTUnwrap(PtzProtocol.buildCommandPayload(
            action: "stop",
            reqId: "m17331003",
            channel: "cam1"
        ))
        XCTAssertEqual(stopCmd["action"] as? String, "stop")
        XCTAssertEqual(stopCmd["channel"] as? String, "cam1")
        XCTAssertNil(stopCmd["dir"])

        let presetGoto = try XCTUnwrap(PtzProtocol.buildCommandPayload(
            action: "preset_goto",
            reqId: "m17331004",
            channel: "cam1_sub",
            speed: 0.8,
            token: 3
        ))
        XCTAssertEqual(presetGoto["token"] as? Int, 3)
        XCTAssertEqual((presetGoto["speed"] as? Double) ?? 0.0, 0.8, accuracy: 0.001)

        let presetSet = try XCTUnwrap(PtzProtocol.buildCommandPayload(action: "preset_set", reqId: "m17331005", token: 2))
        XCTAssertEqual(presetSet["token"] as? Int, 2)

        let presetRemove = try XCTUnwrap(PtzProtocol.buildCommandPayload(action: "preset_remove", reqId: "m17331006", token: 8))
        XCTAssertEqual(presetRemove["token"] as? Int, 8)

        let absCmd = try XCTUnwrap(PtzProtocol.buildCommandPayload(
            action: "abs",
            reqId: "m17331007",
            speed: 0.01,
            pan: 1.5,
            tilt: -2.0
        ))
        XCTAssertEqual((absCmd["pan"] as? Double) ?? 0.0, 1.0, accuracy: 0.001)
        XCTAssertEqual((absCmd["tilt"] as? Double) ?? 0.0, -1.0, accuracy: 0.001)
        XCTAssertEqual((absCmd["speed"] as? Double) ?? 0.0, 0.1, accuracy: 0.001)

        XCTAssertNotNil(PtzProtocol.buildCommandPayload(action: "calibrate", reqId: "m17331008"))
        XCTAssertNotNil(PtzProtocol.buildCommandPayload(action: "calibrate_abort", reqId: "m17331009"))
        XCTAssertNotNil(PtzProtocol.buildCommandPayload(action: "status", reqId: "m17331010"))

        XCTAssertNil(PtzProtocol.buildCommandPayload(action: "invalid_op", reqId: "x"))
        XCTAssertNil(PtzProtocol.buildCommandPayload(action: "preset_goto", reqId: "x", token: 9))
    }

    func testPtzCapsAndNvrChannelsCapabilityResolution() {
        let channels = PtzProtocol.parseNvrChannels([
            ["name": "cam1", "res": "2560x1920", "online": true, "audio": true, "ptz": true, "ptz_presets": true, "ptz_cal": true],
            ["name": "cam1_sub", "res": "960x720", "online": true, "audio": true, "ptz": true, "ptz_presets": true, "ptz_cal": false],
            ["name": "cam2", "res": "1920x1080", "online": true, "audio": false, "ptz": false],
        ])
        XCTAssertEqual(channels.count, 3)
        XCTAssertTrue(channels[0].ptz)
        XCTAssertTrue(channels[0].ptzPresets)
        XCTAssertTrue(channels[0].ptzCal)
        XCTAssertFalse(channels[1].ptzCal)
        XCTAssertFalse(channels[2].ptz)

        let capsCam1 = PtzProtocol.resolveEffectiveCaps(channels: channels, activeChannel: "cam1", directCaps: nil)
        XCTAssertTrue(capsCam1.supported)
        XCTAssertEqual(capsCam1.presetsCount, 8)
        XCTAssertTrue(capsCam1.home)
        XCTAssertTrue(capsCam1.setHome)
        XCTAssertTrue(capsCam1.calibrate)

        let capsCam2 = PtzProtocol.resolveEffectiveCaps(channels: channels, activeChannel: "cam2", directCaps: nil)
        XCTAssertFalse(capsCam2.supported)
        XCTAssertEqual(capsCam2.presetsCount, 0)

        let directCaps = PtzProtocol.parsePtzCaps([
            "type": "ptz_caps",
            "ptz": true,
            "presets": 8,
            "home": true,
            "set_home": true,
            "calibrate": true,
            "abs_rel": true,
        ])
        XCTAssertTrue(directCaps.ptz)
        XCTAssertEqual(directCaps.presets, 8)
        XCTAssertTrue(directCaps.setHome)
        XCTAssertTrue(directCaps.calibrate)
        XCTAssertTrue(directCaps.absRel)

        let resolvedDirect = PtzProtocol.resolveEffectiveCaps(channels: [], activeChannel: "", directCaps: directCaps)
        XCTAssertTrue(resolvedDirect.supported)
        XCTAssertEqual(resolvedDirect.presetsCount, 8)

        let disabledCaps = PtzProtocol.parsePtzCaps(["type": "ptz_caps", "ptz": false])
        XCTAssertFalse(PtzProtocol.resolveEffectiveCaps(channels: [], activeChannel: "", directCaps: disabledCaps).supported)
    }

    func testPtzResultParsingHandlesStatusPresetsErrorsAndPositionFormat() {
        let parsed = PtzProtocol.parsePtzResult([
            "type": "ptz_result",
            "req_id": "m17331001",
            "channel": "cam1_sub",
            "action": "status",
            "ok": true,
            "error": "",
            "msg": "",
            "pan": 0.125,
            "tilt": -0.050,
            "calibrating": false,
            "presets": [
                ["token": 3, "name": "Gate", "pan": -0.30, "tilt": 0.10],
                ["token": 1, "name": "Old 1", "pan": 0.10, "tilt": 0.00],
                ["token": 1, "name": "Preset 1", "pan": 0.45, "tilt": -0.10],
                ["token": 99, "name": "Invalid", "pan": 0.0, "tilt": 0.0],
            ],
        ])
        XCTAssertTrue(parsed.ok)
        XCTAssertEqual(parsed.reqId, "m17331001")
        XCTAssertEqual(parsed.channel, "cam1_sub")
        XCTAssertEqual(parsed.action, "status")
        XCTAssertEqual(parsed.pan ?? 0.0, 0.125, accuracy: 0.0001)
        XCTAssertEqual(parsed.tilt ?? 0.0, -0.050, accuracy: 0.0001)
        XCTAssertEqual(parsed.calibrating, false)
        XCTAssertEqual(parsed.presets?.count, 2)
        XCTAssertEqual(parsed.presets?[0].token, 1)
        XCTAssertEqual(parsed.presets?[0].name, "Preset 1")
        XCTAssertEqual(parsed.presets?[1].token, 3)
        XCTAssertEqual(parsed.presets?[1].name, "Gate")

        // Move result without presets keeps presets == nil
        let moveRes = PtzProtocol.parsePtzResult([
            "type": "ptz_result",
            "req_id": "m2",
            "action": "move",
            "ok": true,
            "pan": 0.2,
            "tilt": 0.1,
        ])
        XCTAssertTrue(moveRes.ok)
        XCTAssertNil(moveRes.presets)
        XCTAssertNil(moveRes.calibrating)

        // Error replies & friendly formatting
        let errRes = PtzProtocol.parsePtzResult([
            "type": "ptz_result",
            "req_id": "m3",
            "action": "move",
            "ok": false,
            "error": "calibrating",
        ])
        XCTAssertFalse(errRes.ok)
        XCTAssertEqual(errRes.error, "calibrating")
        XCTAssertEqual(PtzProtocol.friendlyError(errRes.error, fallbackMsg: errRes.msg), "Camera is calibrating…")
        XCTAssertEqual(PtzProtocol.friendlyError("ptz_forbidden"), "PTZ permission denied")
        XCTAssertEqual(PtzProtocol.friendlyError("camera_unreachable"), "Camera unreachable")
        XCTAssertEqual(PtzProtocol.friendlyError("rate_limited"), "Too fast — rate limited")

        // Position formatting
        let uiState = PtzUIState(pan: 0.12, tilt: -0.05)
        XCTAssertEqual(uiState.formattedPosition, "Pan +0.12 · Tilt -0.05")
        XCTAssertNil(PtzUIState().formattedPosition)
    }

    func testRecWindowAndShareDurationMatchLockedWireContract() {
        XCTAssertEqual(RecWindow.none.wireValue, "none")
        XCTAssertEqual(RecWindow.none.hours, 0)
        XCTAssertFalse(RecWindow.none.allowRecordings)
        XCTAssertEqual(RecWindow.none.label, "Off (Live only)")
        XCTAssertEqual(RecWindow.none.shortLabel, "Off")

        XCTAssertEqual(RecWindow.hours24.wireValue, "24h")
        XCTAssertEqual(RecWindow.hours24.hours, 24)
        XCTAssertTrue(RecWindow.hours24.allowRecordings)
        XCTAssertEqual(RecWindow.hours24.label, "24 hours")
        XCTAssertEqual(RecWindow.hours24.shortLabel, "24h")

        XCTAssertEqual(RecWindow.days7.wireValue, "7d")
        XCTAssertEqual(RecWindow.days7.hours, 168)
        XCTAssertTrue(RecWindow.days7.allowRecordings)
        XCTAssertEqual(RecWindow.days7.label, "1 week")
        XCTAssertEqual(RecWindow.days7.shortLabel, "1 week")

        XCTAssertEqual(RecWindow.days30.wireValue, "30d")
        XCTAssertEqual(RecWindow.days30.hours, 720)
        XCTAssertTrue(RecWindow.days30.allowRecordings)
        XCTAssertEqual(RecWindow.days30.label, "1 month")
        XCTAssertEqual(RecWindow.days30.shortLabel, "1 month")

        XCTAssertEqual(RecWindow.all.wireValue, "all")
        XCTAssertEqual(RecWindow.all.hours, -1)
        XCTAssertTrue(RecWindow.all.allowRecordings)
        XCTAssertEqual(RecWindow.all.label, "All recordings")
        XCTAssertEqual(RecWindow.all.shortLabel, "All")

        XCTAssertEqual(RecWindow.filterOptions(for: .none), [])
        XCTAssertEqual(RecWindow.filterOptions(for: .hours24), [.hours24])
        XCTAssertEqual(RecWindow.filterOptions(for: .days7), [.hours24, .days7])
        XCTAssertEqual(RecWindow.filterOptions(for: .days30), [.hours24, .days7, .days30])
        XCTAssertEqual(RecWindow.filterOptions(for: .all), [.hours24, .days7, .days30, .all])

        XCTAssertNil(ShareDuration.forever.expiresInHours)
        XCTAssertEqual(ShareDuration.forever.label, "All (Until revoked)")
        XCTAssertEqual(ShareDuration.hours24.expiresInHours, 24)
        XCTAssertEqual(ShareDuration.hours24.label, "24 hours")
        XCTAssertEqual(ShareDuration.days7.expiresInHours, 168)
        XCTAssertEqual(ShareDuration.days7.label, "1 week")
        XCTAssertEqual(ShareDuration.days30.expiresInHours, 720)
        XCTAssertEqual(ShareDuration.days30.label, "1 month")
    }

    func testCameraShareAndNvrChannelRecordingFieldsAndFallbacks() throws {
        let ownerNvr = try XCTUnwrap(PtzProtocol.parseCameraItem([
            "cam_id": "0123456789abcdef",
            "label": "Home NVR",
            "role": "owner",
            "scope": "owner",
            "stream_modes": "webrtc,nvr",
            "online": true,
        ]))
        XCTAssertTrue(ownerNvr.allowRecordings)
        XCTAssertEqual(ownerNvr.recWindow, .all)
        XCTAssertEqual(ownerNvr.recWindowHours, -1)
        XCTAssertTrue(ownerNvr.canAccessRecordings)

        let shared7d = try XCTUnwrap(PtzProtocol.parseCameraItem([
            "cam_id": "0123456789abcdef",
            "label": "Home NVR",
            "role": "shared",
            "scope": "view_audio",
            "stream_modes": "webrtc,nvr",
            "allow_recordings": true,
            "rec_window": "7d",
            "rec_window_hours": 168,
            "online": true,
        ]))
        XCTAssertTrue(shared7d.allowRecordings)
        XCTAssertEqual(shared7d.recWindow, .days7)
        XCTAssertEqual(shared7d.recWindowHours, 168)
        XCTAssertTrue(shared7d.canAccessRecordings)

        let sharedLegacyAllow = try XCTUnwrap(PtzProtocol.parseCameraItem([
            "cam_id": "0123456789abcdef",
            "label": "Cam",
            "role": "shared",
            "scope": "view",
            "stream_modes": "webrtc,rec",
            "allow_recordings": true,
            "online": true,
        ]))
        XCTAssertTrue(sharedLegacyAllow.allowRecordings)
        XCTAssertEqual(sharedLegacyAllow.recWindow, .all)
        XCTAssertEqual(sharedLegacyAllow.recWindowHours, -1)
        XCTAssertTrue(sharedLegacyAllow.canAccessRecordings)

        let sharedLiveOnly = try XCTUnwrap(PtzProtocol.parseCameraItem([
            "cam_id": "0123456789abcdef",
            "label": "NVR",
            "role": "shared",
            "scope": "view",
            "stream_modes": "webrtc,nvr",
            "online": true,
        ]))
        XCTAssertFalse(sharedLiveOnly.allowRecordings)
        XCTAssertEqual(sharedLiveOnly.recWindow, .none)
        XCTAssertEqual(sharedLiveOnly.recWindowHours, 0)
        XCTAssertFalse(sharedLiveOnly.canAccessRecordings)

        let standaloneCam = try XCTUnwrap(PtzProtocol.parseCameraItem([
            "cam_id": "0123456789abcdef",
            "label": "Doorbell",
            "role": "owner",
            "scope": "owner",
            "stream_modes": "webrtc",
            "online": true,
        ]))
        XCTAssertFalse(standaloneCam.canAccessRecordings)

        let channels = PtzProtocol.parseNvrChannels([
            ["name": "cam1", "res": "1920x1080", "online": true, "audio": true, "ptz": false, "recording": true, "stream_role": "hd"],
        ])
        XCTAssertEqual(channels.count, 1)
        XCTAssertTrue(channels[0].recording)
        XCTAssertEqual(channels[0].streamRole, "hd")

        let share = try XCTUnwrap(RecProtocol.parseShareItem([
            "share_id": "0123456789ab",
            "recipient_hint": "f***@example.com",
            "claimed": true,
            "scope": "view_audio_ptz",
            "allowed_channels": "cam1",
            "allow_owner_vip": false,
            "allow_recordings": true,
            "rec_window": "30d",
            "rec_window_hours": 720,
            "expires_at": Int64(1_800_000_000_000),
        ]))
        XCTAssertTrue(share.allowRecordings)
        XCTAssertEqual(share.recWindow, .days30)
        XCTAssertEqual(share.recWindowHours, 720)
        XCTAssertEqual(share.expiresAtMs, 1_800_000_000_000)

        let noExpiryShare = try XCTUnwrap(RecProtocol.parseShareItem([
            "share_id": "0123456789cd",
            "scope": "view",
            "allow_recordings": false,
            "rec_window": "none",
            "rec_window_hours": 0,
        ]))
        XCTAssertFalse(noExpiryShare.allowRecordings)
        XCTAssertEqual(noExpiryShare.recWindow, .none)
        XCTAssertNil(noExpiryShare.expiresAtMs)
        XCTAssertEqual(RecProtocol.formatExpirySummary(noExpiryShare.expiresAtMs), "Until revoked")
        XCTAssertEqual(RecProtocol.formatExpirySummary(1000, nowMs: 2000), "Expired")
        XCTAssertEqual(RecProtocol.formatExpirySummary(1_000_000 + 12 * 3_600_000, nowMs: 1_000_000), "Expires in 12h")
    }

    func testRecProtocolJsonAndFriendlyErrorsMatchWireContract() {
        let daysReq = RecProtocol.buildRecDaysPayload(reqId: "r1", channel: "cam1", tzOffsetMin: -360)
        XCTAssertEqual(daysReq["type"] as? String, "rec_days")
        XCTAssertEqual(daysReq["req_id"] as? String, "r1")
        XCTAssertEqual(daysReq["channel"] as? String, "cam1")
        XCTAssertEqual(daysReq["tz_offset_min"] as? Int, -360)

        let daysRes = RecProtocol.parseRecDaysResult([
            "type": "rec_days_result",
            "req_id": "r1",
            "channel": "cam1",
            "ok": true,
            "dates": ["2026-11-30", "2026-12-01", "invalid"],
            "tz_offset": "-06:00",
            "total_spans": 38,
            "error": "",
        ])
        XCTAssertTrue(daysRes.ok)
        XCTAssertEqual(daysRes.dates, ["2026-12-01", "2026-11-30"])
        XCTAssertEqual(daysRes.totalSpans, 38)

        let tlReq = RecProtocol.buildRecTimelinePayload(reqId: "r2", channel: "cam1", date: "2026-12-01", tzOffsetMin: -360)
        XCTAssertEqual(tlReq["type"] as? String, "rec_timeline")
        XCTAssertEqual(tlReq["date"] as? String, "2026-12-01")
        XCTAssertEqual(tlReq["tz_offset_min"] as? Int, -360)

        let tlRes = RecProtocol.parseRecTimelineResult([
            "type": "rec_timeline_result",
            "req_id": "r2",
            "channel": "cam1",
            "date": "2026-12-01",
            "ok": true,
            "tz_offset": "-06:00",
            "spans": [
                ["start": "2026-12-01T15:00:00Z", "duration": 1800.0, "tier": "hdd"],
                ["start": "2026-12-01T14:00:00Z", "duration": 3600.0, "tier": "ssd"],
            ],
            "error": "",
        ])
        XCTAssertTrue(tlRes.ok)
        XCTAssertEqual(tlRes.spans.count, 2)
        XCTAssertEqual(tlRes.spans[0].tier, "ssd")
        XCTAssertEqual(tlRes.spans[1].tier, "hdd")
        XCTAssertLessThan(tlRes.spans[0].startEpochMs, tlRes.spans[1].startEpochMs)

        let playReq = RecProtocol.buildRecPlayPayload(
            reqId: "p1",
            channel: "cam1",
            startIso: "2026-12-01T14:05:00Z",
            durationSec: 30.0,
            audio: true,
            download: false
        )
        XCTAssertEqual(playReq["type"] as? String, "rec_play")
        XCTAssertEqual(playReq["req_id"] as? String, "p1")
        XCTAssertEqual(playReq["channel"] as? String, "cam1")
        XCTAssertEqual(playReq["start"] as? String, "2026-12-01T14:05:00Z")
        XCTAssertEqual(playReq["duration"] as? Int, 30)
        XCTAssertEqual(playReq["audio"] as? Bool, true)
        XCTAssertEqual(playReq["download"] as? Bool, false)

        let abortReq = RecProtocol.buildRecAbortPayload(reqId: "p1")
        XCTAssertEqual(abortReq["type"] as? String, "rec_abort")
        XCTAssertEqual(abortReq["req_id"] as? String, "p1")

        let meta = RecProtocol.parseRecMeta([
            "type": "rec_meta",
            "req_id": "p1",
            "channel": "cam1",
            "start": "2026-12-01T14:05:00Z",
            "duration": 30,
            "mime": "video/mp4",
            "has_audio": true,
            "download": false,
            "chunk_size": 16384,
        ])
        XCTAssertEqual(meta.reqId, "p1")
        XCTAssertEqual(meta.mime, "video/mp4")
        XCTAssertTrue(meta.hasAudio)
        XCTAssertEqual(meta.chunkSize, 16384)

        XCTAssertEqual(RecProtocol.friendlyError("rec_window_exceeded"), "Outside your allowed recording history window")
        XCTAssertEqual(RecProtocol.friendlyError("rec_forbidden"), "Recording access not permitted on this share")
        XCTAssertEqual(RecProtocol.friendlyError("channel_not_allowed"), "Channel not permitted")
        XCTAssertEqual(RecProtocol.friendlyError("publisher_offline"), "NVR offline")
        XCTAssertEqual(RecProtocol.friendlyError("recordings_unsupported"), "Recordings unavailable on this device")
        XCTAssertEqual(RecProtocol.friendlyError("rate_limited"), "Too fast — please wait a moment")
    }

    func testFrpbBinaryFrameParserHandlesValidAndMalformedCases() throws {
        let reqId = "p42"
        let payload = Data([0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70])
        var frame = Data([0x46, 0x52, 0x50, 0x42, UInt8(reqId.count)])
        frame.append(Data(reqId.utf8))
        frame.append(payload)

        let parsed = try XCTUnwrap(RecProtocol.parseFrpbFrame(frame))
        XCTAssertEqual(parsed.reqId, "p42")
        XCTAssertEqual(parsed.payload, payload)

        // Max 48-byte reqId with empty payload
        let maxId = String(repeating: "a", count: 48)
        var maxFrame = Data([0x46, 0x52, 0x50, 0x42, 48])
        maxFrame.append(Data(maxId.utf8))
        let parsedMax = try XCTUnwrap(RecProtocol.parseFrpbFrame(maxFrame))
        XCTAssertEqual(parsedMax.reqId, maxId)
        XCTAssertTrue(parsedMax.payload.isEmpty)

        // Invalid magic, too short, len 0, len 49, truncated
        XCTAssertNil(RecProtocol.parseFrpbFrame(Data([0x46, 0x52, 0x50, 0x42])))
        XCTAssertNil(RecProtocol.parseFrpbFrame(Data([0x46, 0x52, 0x45, 0x43, 2, 0x70, 0x31])))
        XCTAssertNil(RecProtocol.parseFrpbFrame(Data([0x46, 0x52, 0x50, 0x42, 0, 1, 2])))
        XCTAssertNil(RecProtocol.parseFrpbFrame(Data([0x46, 0x52, 0x50, 0x42, 49]) + Data(repeating: 0x78, count: 50)))
        XCTAssertNil(RecProtocol.parseFrpbFrame(Data([0x46, 0x52, 0x50, 0x42, 10, 0x70, 0x31])))
    }

    func testRecProtocolDateWindowFilteringSpanClippingAndTimezoneMath() throws {
        let cstBounds = try XCTUnwrap(RecProtocol.localDayBoundsEpochMs(dateStr: "2026-12-01", tzOffsetMin: -360))
        XCTAssertEqual(RecProtocol.formatIso8601Utc(cstBounds.startMs), "2026-12-01T06:00:00Z")
        XCTAssertEqual(RecProtocol.formatIso8601Utc(cstBounds.endMs), "2026-12-02T06:00:00Z")

        let jstBounds = try XCTUnwrap(RecProtocol.localDayBoundsEpochMs(dateStr: "2026-12-01", tzOffsetMin: 540))
        XCTAssertEqual(RecProtocol.formatIso8601Utc(jstBounds.startMs), "2026-11-30T15:00:00Z")

        let nowMs = try XCTUnwrap(RecProtocol.parseIso8601UtcMs("2026-12-01T18:00:00Z"))
        let allDates = ["2026-12-01", "2026-11-30", "2026-11-25", "2026-11-20", "2026-10-15"]

        XCTAssertEqual(
            RecProtocol.filterDates(allDates, window: .hours24, nowMs: nowMs, tzOffsetMin: -360),
            ["2026-12-01", "2026-11-30"]
        )
        XCTAssertEqual(
            RecProtocol.filterDates(allDates, window: .days7, nowMs: nowMs, tzOffsetMin: -360),
            ["2026-12-01", "2026-11-30", "2026-11-25"]
        )
        XCTAssertEqual(
            RecProtocol.filterDates(allDates, window: .days30, nowMs: nowMs, tzOffsetMin: -360),
            ["2026-12-01", "2026-11-30", "2026-11-25", "2026-11-20"]
        )
        XCTAssertEqual(
            RecProtocol.filterDates(allDates, window: .all, nowMs: nowMs, tzOffsetMin: -360),
            allDates
        )
        XCTAssertTrue(RecProtocol.filterDates(allDates, window: .none, nowMs: nowMs, tzOffsetMin: -360).isEmpty)

        let oldStart = try XCTUnwrap(RecProtocol.parseIso8601UtcMs("2026-11-30T16:00:00Z"))
        let straddleStart = try XCTUnwrap(RecProtocol.parseIso8601UtcMs("2026-11-30T17:30:00Z"))
        let freshStart = try XCTUnwrap(RecProtocol.parseIso8601UtcMs("2026-12-01T10:00:00Z"))
        let spans = [
            RecordingSpan(startIso: "2026-11-30T16:00:00Z", durationSec: 3600.0, tier: "hdd", startEpochMs: oldStart),
            RecordingSpan(startIso: "2026-11-30T17:30:00Z", durationSec: 3600.0, tier: "ssd", startEpochMs: straddleStart),
            RecordingSpan(startIso: "2026-12-01T10:00:00Z", durationSec: 1800.0, tier: "ssd", startEpochMs: freshStart),
        ]
        let clipped = RecProtocol.filterSpans(spans, window: .hours24, nowMs: nowMs)
        XCTAssertEqual(clipped.count, 2)
        XCTAssertEqual(clipped[0].startIso, "2026-11-30T18:00:00Z")
        XCTAssertEqual(clipped[0].durationSec, 1800.0, accuracy: 0.001)
        XCTAssertEqual(clipped[1].startIso, "2026-12-01T10:00:00Z")

        XCTAssertEqual(RecProtocol.effectiveWindow(allowed: .days7, selectedFilter: .all), .days7)
        XCTAssertEqual(RecProtocol.effectiveWindow(allowed: .all, selectedFilter: .hours24), .hours24)
        XCTAssertNil(RecProtocol.clampEpochMs(freshStart, window: .none, nowMs: nowMs))
        XCTAssertEqual(
            RecProtocol.clampEpochMs(oldStart, window: .hours24, nowMs: nowMs),
            RecProtocol.parseIso8601UtcMs("2026-11-30T18:00:00Z")
        )
    }

    func testUdcpV1DeviceCapsStateCtrlAndEventsParsing() {
        let caps = UdcpProtocol.parseDeviceCaps([
            "type": "device_caps",
            "proto": "udcp/1",
            "channel": "front_door",
            "device_class": "doorbell",
            "platform": "ax513ce",
            "model": "AX513CE Doorbell",
            "firmware": "ax513-fuss v1.1",
            "features": ["video", "chime", "ai_person", "battery"],
            "controls": ["chime": true, "siren": true, "floodlight": false, "ir_mode": ["auto", "on", "off"], "ai_detect": true, "reboot": true],
        ])
        XCTAssertEqual(caps.proto, "udcp/1")
        XCTAssertEqual(caps.deviceClass, "doorbell")
        XCTAssertEqual(UdcpProtocol.deviceClassLabel(caps.deviceClass), "Doorbell")
        XCTAssertTrue(caps.controls.chime)
        XCTAssertFalse(caps.controls.floodlight)
        XCTAssertEqual(caps.controls.irMode, ["auto", "on", "off"])

        let res = UdcpProtocol.parseCtrlResult([
            "type": "device_ctrl_result",
            "req_id": "dc1",
            "channel": "front_door",
            "action": "chime",
            "ok": true,
            "error": "",
            "msg": "Chime triggered",
            "state": ["channel": "front_door", "ts": 1765065600, "battery_pct": 94, "charging": true, "ai_detect": true],
        ])
        XCTAssertTrue(res.ok)
        XCTAssertEqual(res.state?.batteryPct, 94)
        XCTAssertEqual(res.state?.charging, true)

        let ev = UdcpProtocol.parseCamEvent([
            "type": "cam_event", "id": "ax-1", "ts": 1765065600,
            "channel": "front_door", "event": "doorbell", "detail": "Ring",
        ])
        XCTAssertEqual(ev.event, "doorbell")
        XCTAssertEqual(ev.detail, "Ring")

        let cmd = UdcpProtocol.buildCtrlPayload(action: "floodlight", reqId: "r9", channel: "yard", params: ["on": true])
        XCTAssertEqual(cmd["type"] as? String, "device_ctrl")
        XCTAssertEqual(cmd["action"] as? String, "floodlight")
    }
}
