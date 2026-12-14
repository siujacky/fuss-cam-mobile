package us.fusscam.app

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import us.fusscam.app.data.AnubisPowSolver
import us.fusscam.app.data.ApiException
import us.fusscam.app.data.AuthProtocol
import us.fusscam.app.data.CameraItem
import us.fusscam.app.data.LanRtspProfile
import us.fusscam.app.data.NvrChannel
import us.fusscam.app.data.PtzDirection
import us.fusscam.app.data.PtzProtocol
import us.fusscam.app.data.PtzSpeed
import us.fusscam.app.data.PtzUiState
import us.fusscam.app.data.RecProtocol
import us.fusscam.app.data.RecWindow
import us.fusscam.app.data.RecordingSpan
import us.fusscam.app.data.ShareDuration
import us.fusscam.app.data.ShareScope
import us.fusscam.app.data.UdcpProtocol
import us.fusscam.app.data.WallStateLogic
import us.fusscam.app.player.RtspTilePlayer
import us.fusscam.app.ui.extractYPlaneTight
import java.nio.ByteBuffer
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
    fun qrCodeParserHandlesValidClaimShareRawAndRejectsUntrustedOrigins() {
        assertEquals("claim" to "ABCD-2345", WallStateLogic.parseQrCode("https://fuss-cam.us/#claim=ABCD-2345"))
        assertEquals("share" to "WXYZ-6789", WallStateLogic.parseQrCode("https://fuss-cam.us/#share=WXYZ-6789&utm=1"))
        assertEquals("claim" to "ABCD-2345", WallStateLogic.parseQrCode("https://fuss-cam.us/#claim=ABCD%2D2345"))
        assertEquals("raw" to "PQRS-4567", WallStateLogic.parseQrCode("PQRS-4567"))

        // Reject untrusted origins, non-HTTPS, spoofing, and malformed payloads
        assertEquals("invalid" to "", WallStateLogic.parseQrCode("http://fuss-cam.us/#claim=ABCD-2345"))
        assertEquals("invalid" to "", WallStateLogic.parseQrCode("https://evil.example/#share=WXYZ-6789"))
        assertEquals("invalid" to "", WallStateLogic.parseQrCode("https://fuss-cam.us.evil.example/#claim=ABCD-2345"))
        assertEquals("invalid" to "", WallStateLogic.parseQrCode("javascript:alert(1)"))
        assertEquals("invalid" to "", WallStateLogic.parseQrCode("abc"))
    }

    @Test
    fun idAndUrlValidationEnforcesStrictSecurityRules() {
        assertTrue(WallStateLogic.isValidCamId("0123456789abcdef"))
        assertFalse(WallStateLogic.isValidCamId("../admin"))
        assertFalse(WallStateLogic.isValidCamId("0123456789ABCDEF"))

        assertTrue(WallStateLogic.isValidShareId("0123456789ab"))
        assertFalse(WallStateLogic.isValidShareId("short"))
        assertFalse(WallStateLogic.isValidShareId("0123456789ab/../../x"))

        assertTrue(WallStateLogic.isValidServerUrl("https://fuss-cam.us"))
        assertFalse(WallStateLogic.isValidServerUrl("http://fuss-cam.us", allowHttpForDebug = false))
        assertTrue(WallStateLogic.isValidServerUrl("http://10.0.2.2:8787", allowHttpForDebug = true))

        assertTrue(WallStateLogic.isValidRtspUrl("rtsp://192.168.1.10:554/cam1"))
        assertTrue(WallStateLogic.isValidRtspUrl("rtsps://admin:pass@192.168.1.10:322/cam1"))
        assertTrue(WallStateLogic.isValidRtspUrl("", allowEmpty = true))
        assertFalse(WallStateLogic.isValidRtspUrl("", allowEmpty = false))
        assertFalse(WallStateLogic.isValidRtspUrl("file:///etc/passwd"))
        assertFalse(WallStateLogic.isValidRtspUrl("http://192.168.1.10/cam1"))
        assertFalse(WallStateLogic.isValidRtspUrl("rtsp://"))
    }

    @Test
    fun rtspPasswordMaskingRedactsCredentialsSafely() {
        assertEquals(
            "rtsp://admin:••••@192.168.1.10:554/cam1",
            WallStateLogic.maskRtspPassword("rtsp://admin:secret123@192.168.1.10:554/cam1"),
        )
        assertEquals(
            "rtsps://user:••••@10.0.0.5:322/stream?ch=1",
            WallStateLogic.maskRtspPassword("rtsps://user:p@ss:word@10.0.0.5:322/stream?ch=1"),
        )
        assertEquals(
            "rtsp://192.168.1.10:554/cam1",
            WallStateLogic.maskRtspPassword("rtsp://192.168.1.10:554/cam1"),
        )
    }

    @Test
    fun extractYPlaneTightHandlesPaddedRowStrideAndLastRowWithoutOverflow() {
        // 3x2 image with rowStride=5 (2 padding bytes per row, last row truncated to 3 bytes)
        val raw = byteArrayOf(
            1, 2, 3, 99, 99,
            4, 5, 6,
        )
        val packed = extractYPlaneTight(ByteBuffer.wrap(raw), width = 3, height = 2, rowStride = 5, pixelStride = 1)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), packed)

        // 2x2 image with pixelStride=2, rowStride=6
        val rawPx2 = byteArrayOf(
            10, 0, 20, 0, 99, 99,
            30, 0, 40,
        )
        val packedPx2 = extractYPlaneTight(ByteBuffer.wrap(rawPx2), width = 2, height = 2, rowStride = 6, pixelStride = 2)
        assertArrayEquals(byteArrayOf(10, 20, 30, 40), packedPx2)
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

    @Test
    fun ptzScopeAndCameraPermissionsCoverAllFiveScopes() {
        assertTrue(ShareScope.allowsPtz("owner", "owner"))
        assertFalse(ShareScope.allowsPtz("view", "shared"))
        assertFalse(ShareScope.allowsPtz("view_audio", "shared"))
        assertTrue(ShareScope.allowsPtz("view_ptz", "shared"))
        assertTrue(ShareScope.allowsPtz("view_audio_ptz", "shared"))

        assertEquals("Video Only", ShareScope.displayLabel("view"))
        assertEquals("Video + Audio", ShareScope.displayLabel("view_audio"))
        assertEquals("Video + PTZ", ShareScope.displayLabel("view_ptz"))
        assertEquals("Video + Audio + PTZ", ShareScope.displayLabel("view_audio_ptz"))
        assertEquals(ShareScope.VIEW_PTZ, ShareScope.fromWire("view_ptz"))
        assertEquals(ShareScope.VIEW_AUDIO_PTZ, ShareScope.fromWire("view_audio_ptz"))

        // Fallback when can_ptz is absent from JSON
        val ownerCam = PtzProtocol.parseCameraItem(
            JSONObject("""{"cam_id":"0123456789abcdef","label":"Home NVR","role":"owner","scope":"owner","stream_modes":"webrtc,nvr","online":true}""")
        )
        assertNotNull(ownerCam)
        assertTrue(ownerCam!!.isOwner)
        assertTrue(ownerCam.canPtz)

        val sharedViewCam = PtzProtocol.parseCameraItem(
            JSONObject("""{"cam_id":"0123456789abcdef","label":"Front","role":"shared","scope":"view","online":true}""")
        )
        assertNotNull(sharedViewCam)
        assertFalse(sharedViewCam!!.isOwner)
        assertFalse(sharedViewCam.canPtz)

        val sharedAudioCam = PtzProtocol.parseCameraItem(
            JSONObject("""{"cam_id":"0123456789abcdef","label":"Front","role":"shared","scope":"view_audio","online":true}""")
        )
        assertFalse(sharedAudioCam!!.canPtz)

        val sharedPtzCam = PtzProtocol.parseCameraItem(
            JSONObject("""{"cam_id":"0123456789abcdef","label":"Driveway","role":"shared","scope":"view_ptz","online":true}""")
        )
        assertFalse(sharedPtzCam!!.isOwner)
        assertTrue(sharedPtzCam.canPtz)

        val sharedAudioPtzCam = PtzProtocol.parseCameraItem(
            JSONObject("""{"cam_id":"0123456789abcdef","label":"Backyard","role":"shared","scope":"view_audio_ptz","can_ptz":true,"online":true}""")
        )
        assertFalse(sharedAudioPtzCam!!.isOwner)
        assertTrue(sharedAudioPtzCam.canPtz)

        // Explicit can_ptz=false overrides scope fallback
        val explicitDenied = PtzProtocol.parseCameraItem(
            JSONObject("""{"cam_id":"0123456789abcdef","label":"Locked","role":"shared","scope":"view_ptz","can_ptz":false,"online":true}""")
        )
        assertFalse(explicitDenied!!.canPtz)

        // CameraItem constructor default fallback
        val constructed = CameraItem(
            camId = "0123456789abcdef",
            label = "Direct",
            role = "shared",
            scope = "view_audio_ptz",
            streamModes = "webrtc",
            allowedChannels = "*",
            online = true,
        )
        assertTrue(constructed.canPtz)
        assertFalse(constructed.isOwner)
    }

    @Test
    fun ptzCommandSerializationMatchesLockedWireContract() {
        val moveNvr = PtzProtocol.buildCommandJson(
            action = "move",
            reqId = "m17331001",
            channel = "cam1_sub",
            dir = PtzDirection.LEFT,
            speed = PtzSpeed.NORMAL.value,
            timeoutMs = 1800,
        )
        assertEquals("ptz", moveNvr.getString("type"))
        assertEquals("m17331001", moveNvr.getString("req_id"))
        assertEquals("cam1_sub", moveNvr.getString("channel"))
        assertEquals("move", moveNvr.getString("action"))
        assertEquals("left", moveNvr.getString("dir"))
        assertEquals(0.6, moveNvr.getDouble("speed"), 0.001)
        assertEquals(1800, moveNvr.getInt("timeout_ms"))

        // Single cam omits channel when blank/null
        val moveSingle = PtzProtocol.buildCommandJson(
            action = "move",
            reqId = "m17331002",
            channel = "",
            dir = PtzDirection.UP_RIGHT,
            speed = PtzSpeed.FAST.value,
            timeoutMs = 5000, // clamped to 2500
        )
        assertFalse(moveSingle.has("channel"))
        assertEquals("up_right", moveSingle.getString("dir"))
        assertEquals(1.0, moveSingle.getDouble("speed"), 0.001)
        assertEquals(2500, moveSingle.getInt("timeout_ms"))

        val stopCmd = PtzProtocol.buildCommandJson(action = "stop", reqId = "m17331003", channel = "cam1")
        assertEquals("ptz", stopCmd.getString("type"))
        assertEquals("stop", stopCmd.getString("action"))
        assertEquals("cam1", stopCmd.getString("channel"))
        assertFalse(stopCmd.has("dir"))

        val presetGoto = PtzProtocol.buildCommandJson(
            action = "preset_goto",
            reqId = "m17331004",
            channel = "cam1_sub",
            token = 3,
            speed = 0.8,
        )
        assertEquals("preset_goto", presetGoto.getString("action"))
        assertEquals(3, presetGoto.getInt("token"))
        assertEquals(0.8, presetGoto.getDouble("speed"), 0.001)

        val presetSet = PtzProtocol.buildCommandJson(action = "preset_set", reqId = "m17331005", token = 2)
        assertEquals(2, presetSet.getInt("token"))

        val presetRemove = PtzProtocol.buildCommandJson(action = "preset_remove", reqId = "m17331006", token = 8)
        assertEquals(8, presetRemove.getInt("token"))

        val absCmd = PtzProtocol.buildCommandJson(
            action = "abs",
            reqId = "m17331007",
            pan = 1.5, // clamped to 1.0
            tilt = -2.0, // clamped to -1.0
            speed = 0.01, // clamped to 0.1
        )
        assertEquals(1.0, absCmd.getDouble("pan"), 0.001)
        assertEquals(-1.0, absCmd.getDouble("tilt"), 0.001)
        assertEquals(0.1, absCmd.getDouble("speed"), 0.001)

        val calCmd = PtzProtocol.buildCommandJson(action = "calibrate", reqId = "m17331008")
        assertEquals("calibrate", calCmd.getString("action"))

        val abortCmd = PtzProtocol.buildCommandJson(action = "calibrate_abort", reqId = "m17331009")
        assertEquals("calibrate_abort", abortCmd.getString("action"))

        val statusCmd = PtzProtocol.buildCommandJson(action = "status", reqId = "m17331010")
        assertEquals("status", statusCmd.getString("action"))

        assertTrue(runCatching { PtzProtocol.buildCommandJson(action = "invalid_op", reqId = "x") }.isFailure)
        assertTrue(runCatching { PtzProtocol.buildCommandJson(action = "preset_goto", reqId = "x", token = 9) }.isFailure)
    }

    @Test
    fun ptzCapsAndNvrChannelsCapabilityParsingAndResolution() {
        val rawChannels = JSONArray(
            """
            [
              {"name":"cam1","res":"2560x1920","online":true,"audio":true,"ptz":true,"ptz_presets":true,"ptz_cal":true},
              {"name":"cam1_sub","res":"960x720","online":true,"audio":true,"ptz":true,"ptz_presets":true,"ptz_cal":false},
              {"name":"cam2","res":"1920x1080","online":true,"audio":false,"ptz":false}
            ]
            """
        )
        val channels = PtzProtocol.parseNvrChannels(rawChannels)
        assertEquals(3, channels.size)
        assertTrue(channels[0].ptz)
        assertTrue(channels[0].ptzPresets)
        assertTrue(channels[0].ptzCal)
        assertTrue(channels[1].ptz)
        assertFalse(channels[1].ptzCal)
        assertFalse(channels[2].ptz)

        val capsCam1 = PtzProtocol.resolveEffectiveCaps(channels, "cam1", directCaps = null)
        assertTrue(capsCam1.supported)
        assertEquals(8, capsCam1.presetsCount)
        assertTrue(capsCam1.home)
        assertTrue(capsCam1.setHome)
        assertTrue(capsCam1.calibrate)

        val capsCam2 = PtzProtocol.resolveEffectiveCaps(channels, "cam2", directCaps = null)
        assertFalse(capsCam2.supported)
        assertEquals(0, capsCam2.presetsCount)

        // Direct IP Cam ptz_caps message
        val directMsg = JSONObject(
            """{"type":"ptz_caps","ptz":true,"presets":8,"home":true,"set_home":true,"calibrate":true,"abs_rel":true}"""
        )
        val directCaps = PtzProtocol.parsePtzCaps(directMsg)
        assertTrue(directCaps.ptz)
        assertEquals(8, directCaps.presets)
        assertTrue(directCaps.home)
        assertTrue(directCaps.setHome)
        assertTrue(directCaps.calibrate)
        assertTrue(directCaps.absRel)

        val resolvedDirect = PtzProtocol.resolveEffectiveCaps(emptyList(), "", directCaps)
        assertTrue(resolvedDirect.supported)
        assertEquals(8, resolvedDirect.presetsCount)
        assertTrue(resolvedDirect.calibrate)

        val disabledCaps = PtzProtocol.parsePtzCaps(JSONObject("""{"type":"ptz_caps","ptz":false}"""))
        assertFalse(PtzProtocol.resolveEffectiveCaps(emptyList(), "", disabledCaps).supported)
    }

    @Test
    fun ptzResultParsingHandlesStatusPresetsErrorsAndPositionFormat() {
        val statusMsg = JSONObject(
            """
            {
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
                {"token": 3, "name": "Gate", "pan": -0.30, "tilt": 0.10},
                {"token": 1, "name": "Old 1", "pan": 0.10, "tilt": 0.00},
                {"token": 1, "name": "Preset 1", "pan": 0.45, "tilt": -0.10},
                {"token": 99, "name": "Invalid", "pan": 0.0, "tilt": 0.0}
              ]
            }
            """
        )
        val parsed = PtzProtocol.parsePtzResult(statusMsg)
        assertTrue(parsed.ok)
        assertEquals("m17331001", parsed.reqId)
        assertEquals("cam1_sub", parsed.channel)
        assertEquals("status", parsed.action)
        assertEquals(0.125, parsed.pan!!, 0.0001)
        assertEquals(-0.050, parsed.tilt!!, 0.0001)
        assertEquals(false, parsed.calibrating)
        assertNotNull(parsed.presets)
        assertEquals(2, parsed.presets!!.size)
        assertEquals(1, parsed.presets!![0].token)
        assertEquals("Preset 1", parsed.presets!![0].name)
        assertEquals(3, parsed.presets!![1].token)
        assertEquals("Gate", parsed.presets!![1].name)

        // Move result without presets keeps presets == null so existing list is preserved
        val moveRes = PtzProtocol.parsePtzResult(
            JSONObject("""{"type":"ptz_result","req_id":"m2","action":"move","ok":true,"pan":0.2,"tilt":0.1}""")
        )
        assertTrue(moveRes.ok)
        assertNull(moveRes.presets)
        assertNull(moveRes.calibrating)

        // Error replies & friendly formatting
        val errRes = PtzProtocol.parsePtzResult(
            JSONObject("""{"type":"ptz_result","req_id":"m3","action":"move","ok":false,"error":"calibrating"}""")
        )
        assertFalse(errRes.ok)
        assertEquals("calibrating", errRes.error)
        assertEquals("Camera is calibrating…", PtzProtocol.friendlyError(errRes.error, errRes.msg))
        assertEquals("PTZ permission denied", PtzProtocol.friendlyError("ptz_forbidden"))
        assertEquals("Camera unreachable", PtzProtocol.friendlyError("camera_unreachable"))
        assertEquals("Too fast — rate limited", PtzProtocol.friendlyError("rate_limited"))

        // Position formatting
        val uiState = PtzUiState(pan = 0.12, tilt = -0.05)
        assertEquals("Pan +0.12 · Tilt -0.05", uiState.formattedPosition())
        assertNull(PtzUiState().formattedPosition())
    }

    @Test
    fun recWindowAndShareDurationMatchLockedWireContract() {
        assertEquals("none", RecWindow.NONE.wireValue)
        assertEquals(0, RecWindow.NONE.hours)
        assertFalse(RecWindow.NONE.allowRecordings)
        assertEquals("Off (Live only)", RecWindow.NONE.label)
        assertEquals("Off", RecWindow.NONE.shortLabel)

        assertEquals("24h", RecWindow.HOURS_24.wireValue)
        assertEquals(24, RecWindow.HOURS_24.hours)
        assertTrue(RecWindow.HOURS_24.allowRecordings)
        assertEquals("24 hours", RecWindow.HOURS_24.label)
        assertEquals("24h", RecWindow.HOURS_24.shortLabel)

        assertEquals("7d", RecWindow.DAYS_7.wireValue)
        assertEquals(168, RecWindow.DAYS_7.hours)
        assertTrue(RecWindow.DAYS_7.allowRecordings)
        assertEquals("1 week", RecWindow.DAYS_7.label)
        assertEquals("1 week", RecWindow.DAYS_7.shortLabel)

        assertEquals("30d", RecWindow.DAYS_30.wireValue)
        assertEquals(720, RecWindow.DAYS_30.hours)
        assertTrue(RecWindow.DAYS_30.allowRecordings)
        assertEquals("1 month", RecWindow.DAYS_30.label)
        assertEquals("1 month", RecWindow.DAYS_30.shortLabel)

        assertEquals("all", RecWindow.ALL.wireValue)
        assertEquals(-1, RecWindow.ALL.hours)
        assertTrue(RecWindow.ALL.allowRecordings)
        assertEquals("All recordings", RecWindow.ALL.label)
        assertEquals("All", RecWindow.ALL.shortLabel)

        // Filter options clamped to viewer's allowed window
        assertEquals(emptyList<RecWindow>(), RecWindow.filterOptionsFor(RecWindow.NONE))
        assertEquals(listOf(RecWindow.HOURS_24), RecWindow.filterOptionsFor(RecWindow.HOURS_24))
        assertEquals(listOf(RecWindow.HOURS_24, RecWindow.DAYS_7), RecWindow.filterOptionsFor(RecWindow.DAYS_7))
        assertEquals(
            listOf(RecWindow.HOURS_24, RecWindow.DAYS_7, RecWindow.DAYS_30),
            RecWindow.filterOptionsFor(RecWindow.DAYS_30),
        )
        assertEquals(
            listOf(RecWindow.HOURS_24, RecWindow.DAYS_7, RecWindow.DAYS_30, RecWindow.ALL),
            RecWindow.filterOptionsFor(RecWindow.ALL),
        )

        // ShareDuration options
        assertNull(ShareDuration.FOREVER.expiresInHours)
        assertEquals("All (Until revoked)", ShareDuration.FOREVER.label)
        assertEquals(24, ShareDuration.HOURS_24.expiresInHours)
        assertEquals("24 hours", ShareDuration.HOURS_24.label)
        assertEquals(168, ShareDuration.DAYS_7.expiresInHours)
        assertEquals("1 week", ShareDuration.DAYS_7.label)
        assertEquals(720, ShareDuration.DAYS_30.expiresInHours)
        assertEquals("1 month", ShareDuration.DAYS_30.label)
    }

    @Test
    fun cameraAndShareAndNvrChannelParsingCoverRecordingFieldsAndFallbacks() {
        // Owner without rec_window defaults to ALL (-1)
        val ownerNvr = PtzProtocol.parseCameraItem(
            JSONObject("""{"cam_id":"0123456789abcdef","label":"Home NVR","role":"owner","scope":"owner","stream_modes":"webrtc,nvr","online":true}""")
        )!!
        assertTrue(ownerNvr.allowRecordings)
        assertEquals(RecWindow.ALL, ownerNvr.recWindow)
        assertEquals(-1, ownerNvr.recWindowHours)
        assertTrue(ownerNvr.canAccessRecordings)

        // Shared NVR with explicit 7d recording window
        val shared7d = PtzProtocol.parseCameraItem(
            JSONObject("""{"cam_id":"0123456789abcdef","label":"Home NVR","role":"shared","scope":"view_audio","stream_modes":"webrtc,nvr","allow_recordings":true,"rec_window":"7d","rec_window_hours":168,"online":true}""")
        )!!
        assertTrue(shared7d.allowRecordings)
        assertEquals(RecWindow.DAYS_7, shared7d.recWindow)
        assertEquals(168, shared7d.recWindowHours)
        assertTrue(shared7d.canAccessRecordings)

        // Shared with allow_recordings=true but absent rec_window falls back to ALL (-1)
        val sharedLegacyAllow = PtzProtocol.parseCameraItem(
            JSONObject("""{"cam_id":"0123456789abcdef","label":"Cam","role":"shared","scope":"view","stream_modes":"webrtc,rec","allow_recordings":true,"online":true}""")
        )!!
        assertTrue(sharedLegacyAllow.allowRecordings)
        assertEquals(RecWindow.ALL, sharedLegacyAllow.recWindow)
        assertEquals(-1, sharedLegacyAllow.recWindowHours)
        assertTrue(sharedLegacyAllow.canAccessRecordings)

        // Shared NVR without allow_recordings defaults to NONE (0) and no recording access
        val sharedLiveOnly = PtzProtocol.parseCameraItem(
            JSONObject("""{"cam_id":"0123456789abcdef","label":"NVR","role":"shared","scope":"view","stream_modes":"webrtc,nvr","online":true}""")
        )!!
        assertFalse(sharedLiveOnly.allowRecordings)
        assertEquals(RecWindow.NONE, sharedLiveOnly.recWindow)
        assertEquals(0, sharedLiveOnly.recWindowHours)
        assertFalse(sharedLiveOnly.canAccessRecordings)

        // Non-NVR without "rec" mode cannot access recordings even if owner
        val standaloneCam = PtzProtocol.parseCameraItem(
            JSONObject("""{"cam_id":"0123456789abcdef","label":"Doorbell","role":"owner","scope":"owner","stream_modes":"webrtc","online":true}""")
        )!!
        assertFalse(standaloneCam.canAccessRecordings)

        // NvrChannel parses recording & stream_role
        val nvrCh = PtzProtocol.parseNvrChannels(
            JSONArray("""[{"name":"cam1","res":"1920x1080","online":true,"audio":true,"ptz":false,"recording":true,"stream_role":"hd"}]""")
        )
        assertEquals(1, nvrCh.size)
        assertTrue(nvrCh[0].recording)
        assertEquals("hd", nvrCh[0].streamRole)

        // ShareItem parsing with rec_window & expires_at
        val shareObj = JSONObject(
            """
            {
              "share_id":"0123456789ab",
              "recipient_hint":"f***@example.com",
              "claimed":true,
              "scope":"view_audio_ptz",
              "allowed_channels":"cam1",
              "allow_owner_vip":false,
              "allow_recordings":true,
              "rec_window":"30d",
              "rec_window_hours":720,
              "expires_at":1800000000000
            }
            """
        )
        val parsedShare = RecProtocol.parseShareItem(shareObj)!!
        assertTrue(parsedShare.allowRecordings)
        assertEquals(RecWindow.DAYS_30, parsedShare.recWindow)
        assertEquals(720, parsedShare.recWindowHours)
        assertEquals(1_800_000_000_000L, parsedShare.expiresAtMs)

        val neverExpiresShare = RecProtocol.parseShareItem(
            JSONObject("""{"share_id":"0123456789cd","scope":"view","allow_recordings":false,"rec_window":"none","rec_window_hours":0,"expires_at":null}""")
        )!!
        assertFalse(neverExpiresShare.allowRecordings)
        assertEquals(RecWindow.NONE, neverExpiresShare.recWindow)
        assertNull(neverExpiresShare.expiresAtMs)
        assertEquals("Until revoked", RecProtocol.formatExpirySummary(neverExpiresShare.expiresAtMs))
        assertEquals("Expired", RecProtocol.formatExpirySummary(1000L, nowMs = 2000L))
        assertEquals("Expires in 12h", RecProtocol.formatExpirySummary(1_000_000L + 12L * 3_600_000L, nowMs = 1_000_000L))
    }

    @Test
    fun recProtocolJsonSerializationParsingAndFriendlyErrorsMatchWireContract() {
        val daysReq = RecProtocol.buildRecDaysJson(reqId = "r1", channel = "cam1", tzOffsetMin = -360)
        assertEquals("rec_days", daysReq.getString("type"))
        assertEquals("r1", daysReq.getString("req_id"))
        assertEquals("cam1", daysReq.getString("channel"))
        assertEquals(-360, daysReq.getInt("tz_offset_min"))

        val daysRes = RecProtocol.parseRecDaysResult(
            JSONObject("""{"type":"rec_days_result","req_id":"r1","channel":"cam1","ok":true,"dates":["2026-11-30","2026-12-01","bad-date"],"tz_offset":"-06:00","total_spans":38,"error":""}""")
        )
        assertTrue(daysRes.ok)
        assertEquals("r1", daysRes.reqId)
        assertEquals(listOf("2026-12-01", "2026-11-30"), daysRes.dates)
        assertEquals(38, daysRes.totalSpans)

        val tlReq = RecProtocol.buildRecTimelineJson(reqId = "r2", channel = "cam1", date = "2026-12-01", tzOffsetMin = -360)
        assertEquals("rec_timeline", tlReq.getString("type"))
        assertEquals("2026-12-01", tlReq.getString("date"))
        assertEquals(-360, tlReq.getInt("tz_offset_min"))

        val tlRes = RecProtocol.parseRecTimelineResult(
            JSONObject(
                """
                {
                  "type":"rec_timeline_result",
                  "req_id":"r2",
                  "channel":"cam1",
                  "date":"2026-12-01",
                  "ok":true,
                  "tz_offset":"-06:00",
                  "spans":[
                    {"start":"2026-12-01T15:00:00Z","duration":1800.0,"tier":"hdd"},
                    {"start":"2026-12-01T14:00:00Z","duration":3600.0,"tier":"ssd"}
                  ],
                  "error":""
                }
                """
            )
        )
        assertTrue(tlRes.ok)
        assertEquals(2, tlRes.spans.size)
        assertEquals("ssd", tlRes.spans[0].tier)
        assertEquals(3600.0, tlRes.spans[0].durationSec, 0.001)
        assertEquals("hdd", tlRes.spans[1].tier)
        assertTrue(tlRes.spans[0].startEpochMs < tlRes.spans[1].startEpochMs)

        val playReq = RecProtocol.buildRecPlayJson(
            reqId = "p1",
            channel = "cam1",
            startIso = "2026-12-01T14:05:00Z",
            durationSec = 30.0,
            audio = true,
            download = false,
        )
        assertEquals("rec_play", playReq.getString("type"))
        assertEquals("p1", playReq.getString("req_id"))
        assertEquals("cam1", playReq.getString("channel"))
        assertEquals("2026-12-01T14:05:00Z", playReq.getString("start"))
        assertEquals(30, playReq.getInt("duration"))
        assertTrue(playReq.getBoolean("audio"))
        assertFalse(playReq.getBoolean("download"))

        val abortReq = RecProtocol.buildRecAbortJson("p1")
        assertEquals("rec_abort", abortReq.getString("type"))
        assertEquals("p1", abortReq.getString("req_id"))

        val meta = RecProtocol.parseRecMeta(
            JSONObject("""{"type":"rec_meta","req_id":"p1","channel":"cam1","start":"2026-12-01T14:05:00Z","duration":30,"mime":"video/mp4","has_audio":true,"download":false,"chunk_size":16384}""")
        )
        assertEquals("p1", meta.reqId)
        assertEquals("video/mp4", meta.mime)
        assertTrue(meta.hasAudio)
        assertEquals(16384, meta.chunkSize)

        assertEquals("Outside your allowed recording history window", RecProtocol.friendlyError("rec_window_exceeded"))
        assertEquals("Recording access not permitted on this share", RecProtocol.friendlyError("rec_forbidden"))
        assertEquals("Channel not permitted", RecProtocol.friendlyError("channel_not_allowed"))
        assertEquals("NVR offline", RecProtocol.friendlyError("publisher_offline"))
        assertEquals("Recordings unavailable on this device", RecProtocol.friendlyError("recordings_unsupported"))
        assertEquals("Too fast — please wait a moment", RecProtocol.friendlyError("rate_limited"))
    }

    @Test
    fun frpbBinaryFrameParserHandlesValidAndMalformedEdgeCases() {
        val reqId = "p42"
        val mp4Payload = byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70)
        val valid = byteArrayOf(0x46, 0x52, 0x50, 0x42, reqId.length.toByte()) +
            reqId.toByteArray(Charsets.US_ASCII) +
            mp4Payload
        val parsed = RecProtocol.parseFrpbFrame(valid)
        assertNotNull(parsed)
        assertEquals("p42", parsed!!.reqId)
        assertArrayEquals(mp4Payload, parsed.payload)

        // Valid empty payload with max 48-char reqId
        val maxId = "a".repeat(48)
        val maxFrame = byteArrayOf(0x46, 0x52, 0x50, 0x42, 48.toByte()) + maxId.toByteArray(Charsets.US_ASCII)
        val parsedMax = RecProtocol.parseFrpbFrame(maxFrame)
        assertNotNull(parsedMax)
        assertEquals(maxId, parsedMax!!.reqId)
        assertEquals(0, parsedMax.payload.size)

        // Reject invalid magic, too short, reqIdLen=0, reqIdLen>48, truncated reqId
        assertNull(RecProtocol.parseFrpbFrame(byteArrayOf(0x46, 0x52, 0x50, 0x42)))
        assertNull(RecProtocol.parseFrpbFrame(byteArrayOf(0x46, 0x52, 0x45, 0x43, 2, 'p'.code.toByte(), '1'.code.toByte())))
        assertNull(RecProtocol.parseFrpbFrame(byteArrayOf(0x46, 0x52, 0x50, 0x42, 0, 1, 2)))
        assertNull(RecProtocol.parseFrpbFrame(byteArrayOf(0x46, 0x52, 0x50, 0x42, 49) + ByteArray(50) { 'x'.code.toByte() }))
        assertNull(RecProtocol.parseFrpbFrame(byteArrayOf(0x46, 0x52, 0x50, 0x42, 10, 'p'.code.toByte(), '1'.code.toByte())))
    }

    @Test
    fun recProtocolDateWindowFilteringSpanClippingAndTimezoneMath() {
        // CST (-360): local midnight 2026-12-01 00:00-06:00 == 2026-12-01T06:00:00Z
        val cstBounds = RecProtocol.localDayBoundsEpochMs("2026-12-01", -360)!!
        assertEquals("2026-12-01T06:00:00Z", RecProtocol.formatIso8601Utc(cstBounds.first))
        assertEquals("2026-12-02T06:00:00Z", RecProtocol.formatIso8601Utc(cstBounds.second))

        // JST (+540): local midnight 2026-12-01 00:00+09:00 == 2026-11-30T15:00:00Z
        val jstBounds = RecProtocol.localDayBoundsEpochMs("2026-12-01", 540)!!
        assertEquals("2026-11-30T15:00:00Z", RecProtocol.formatIso8601Utc(jstBounds.first))

        // Now = 2026-12-01T18:00:00Z (12:00 CST)
        val nowMs = RecProtocol.parseIso8601UtcMs("2026-12-01T18:00:00Z")!!
        val allDates = listOf("2026-12-01", "2026-11-30", "2026-11-25", "2026-11-20", "2026-10-15")

        // 24h window from 12:00 CST Dec 1 starts at 12:00 CST Nov 30 -> includes Dec 1 and Nov 30
        assertEquals(
            listOf("2026-12-01", "2026-11-30"),
            RecProtocol.filterDatesForWindow(allDates, RecWindow.HOURS_24, nowMs = nowMs, tzOffsetMin = -360),
        )
        // 7d window starts Nov 24 12:00 CST -> includes Dec 1, Nov 30, Nov 25
        assertEquals(
            listOf("2026-12-01", "2026-11-30", "2026-11-25"),
            RecProtocol.filterDatesForWindow(allDates, RecWindow.DAYS_7, nowMs = nowMs, tzOffsetMin = -360),
        )
        // 30d window includes Nov 20 too, excludes Oct 15
        assertEquals(
            listOf("2026-12-01", "2026-11-30", "2026-11-25", "2026-11-20"),
            RecProtocol.filterDatesForWindow(allDates, RecWindow.DAYS_30, nowMs = nowMs, tzOffsetMin = -360),
        )
        // ALL includes everything, NONE includes nothing
        assertEquals(allDates, RecProtocol.filterDatesForWindow(allDates, RecWindow.ALL, nowMs = nowMs, tzOffsetMin = -360))
        assertTrue(RecProtocol.filterDatesForWindow(allDates, RecWindow.NONE, nowMs = nowMs, tzOffsetMin = -360).isEmpty())

        // Span clipping at 24h boundary (earliest = 2026-11-30T18:00:00Z)
        val oldSpanStart = RecProtocol.parseIso8601UtcMs("2026-11-30T16:00:00Z")!!
        val straddleStart = RecProtocol.parseIso8601UtcMs("2026-11-30T17:30:00Z")!!
        val freshStart = RecProtocol.parseIso8601UtcMs("2026-12-01T10:00:00Z")!!
        val spans = listOf(
            RecordingSpan("2026-11-30T16:00:00Z", 3600.0, "hdd", oldSpanStart), // ends 17:00 -> dropped
            RecordingSpan("2026-11-30T17:30:00Z", 3600.0, "ssd", straddleStart), // 17:30..18:30 -> clipped to 18:00..18:30 (1800s)
            RecordingSpan("2026-12-01T10:00:00Z", 1800.0, "ssd", freshStart),
        )
        val clipped = RecProtocol.filterSpansForWindow(spans, RecWindow.HOURS_24, nowMs = nowMs)
        assertEquals(2, clipped.size)
        assertEquals("2026-11-30T18:00:00Z", clipped[0].startIso)
        assertEquals(1800.0, clipped[0].durationSec, 0.001)
        assertEquals("2026-12-01T10:00:00Z", clipped[1].startIso)

        // Effective window always picks the stricter of allowed vs filter
        assertEquals(RecWindow.DAYS_7, RecProtocol.effectiveWindow(RecWindow.DAYS_7, RecWindow.ALL))
        assertEquals(RecWindow.HOURS_24, RecProtocol.effectiveWindow(RecWindow.ALL, RecWindow.HOURS_24))
        assertNull(RecProtocol.clampEpochMsToWindow(freshStart, RecWindow.NONE, nowMs))
        assertEquals(
            RecProtocol.parseIso8601UtcMs("2026-11-30T18:00:00Z"),
            RecProtocol.clampEpochMsToWindow(oldSpanStart, RecWindow.HOURS_24, nowMs),
        )
    }

    @Test
    fun udcpV1DeviceCapsStateCtrlAndEventsParsing() {
        val caps = UdcpProtocol.parseDeviceCaps(
            JSONObject(
                """
                {
                  "type": "device_caps",
                  "proto": "udcp/1",
                  "channel": "front_door",
                  "device_class": "doorbell",
                  "platform": "ax513ce",
                  "model": "AX513CE Doorbell",
                  "firmware": "ax513-fuss v1.1",
                  "features": ["video", "chime", "ai_person", "battery"],
                  "controls": {"chime": true, "siren": true, "floodlight": false, "ir_mode": ["auto", "on", "off"], "ai_detect": true, "reboot": true}
                }
                """
            )
        )
        assertEquals("udcp/1", caps.proto)
        assertEquals("doorbell", caps.deviceClass)
        assertEquals("Doorbell", UdcpProtocol.deviceClassLabel(caps.deviceClass))
        assertTrue(caps.controls.chime)
        assertFalse(caps.controls.floodlight)
        assertEquals(listOf("auto", "on", "off"), caps.controls.irMode)

        val res = UdcpProtocol.parseCtrlResult(
            JSONObject(
                """
                {
                  "type": "device_ctrl_result",
                  "req_id": "dc1",
                  "channel": "front_door",
                  "action": "chime",
                  "ok": true,
                  "error": "",
                  "msg": "Chime triggered",
                  "state": {"channel": "front_door", "ts": 1765065600, "battery_pct": 94, "charging": true, "ai_detect": true}
                }
                """
            )
        )
        assertTrue(res.ok)
        assertEquals(94, res.state?.batteryPct)
        assertEquals(true, res.state?.charging)

        val ev = UdcpProtocol.parseCamEvent(
            JSONObject("""{"type":"cam_event","id":"ax-1","ts":1765065600,"channel":"front_door","event":"doorbell","detail":"Ring"}""")
        )
        assertEquals("doorbell", ev.event)
        assertEquals("Ring", ev.detail)

        val cmd = UdcpProtocol.buildCtrlCommandJson("floodlight", "r9", "yard", mapOf("on" to true))
        assertEquals("device_ctrl", cmd.getString("type"))
        assertEquals("floodlight", cmd.getString("action"))
        assertTrue(cmd.getJSONObject("params").getBoolean("on"))
    }

    @Test
    fun udcpCtrlCommandOmitsChannelWhenBlank() {
        val noChannel = UdcpProtocol.buildCtrlCommandJson("siren", "r1", "", mapOf("on" to true))
        assertFalse(noChannel.has("channel"))
        // What sendDeviceControl passes when no channel is active must not become a channel of spaces either.
        assertFalse(UdcpProtocol.buildCtrlCommandJson("siren", "r3", "   ").has("channel"))
        val withChannel = UdcpProtocol.buildCtrlCommandJson("siren", "r2", "yard")
        assertEquals("yard", withChannel.getString("channel"))
    }

    @Test
    fun authFriendlyErrorExplainsOutdatedAppAndNeverEchoesBareCode() {
        assertTrue(AuthProtocol.friendlyError("missing_form_token").contains("update", ignoreCase = true))
        assertTrue(AuthProtocol.friendlyError("").isNotBlank())
        assertNotEquals("some_future_code", AuthProtocol.friendlyError("some_future_code", "some_future_code"))
    }

    /** A reply from the server: the bare code arrives as both errorCode and message. */
    private fun serverError(code: String, status: Int = 403): String = AuthProtocol.friendlyError(code, code, status)

    /** The sentence shown for a server reply, without the trailing "(code)". */
    private fun advice(code: String, status: Int = 403): String = serverError(code, status).substringBeforeLast(" (")

    @Test
    fun authFriendlyErrorTellsAnOutdatedAppToUpdate() {
        for (code in listOf("missing_form_token", "human_verification_required")) {
            assertTrue(code, advice(code).contains("out of date", ignoreCase = true))
        }
        // Replies the app itself could not make sense of are the same situation, whatever words it had for them.
        assertTrue(
            AuthProtocol.friendlyError("missing_form_token", "Failed to obtain security form token")
                .contains("out of date", ignoreCase = true)
        )
        assertTrue(
            AuthProtocol.friendlyError("invalid_gate", "Invalid Anubis gate response")
                .contains("out of date", ignoreCase = true)
        )
        // An unknown code only hints at updating; it is not declared to be an outdated app.
        val unknown = serverError("some_future_code")
        assertFalse(unknown.contains("out of date", ignoreCase = true))
        assertTrue(unknown.contains("update", ignoreCase = true))
    }

    @Test
    fun authFriendlyErrorAlwaysKeepsTheServerCodeVisible() {
        val codes = listOf(
            "missing_form_token", "form_token_expired", "otp_invalid", "otp_locked", "otp_cooldown_active",
            "ip_rate_limited", "email_daily_limit_reached", "monthly_hard_cap_reached", "domain_no_mx",
            "automated_client_blocked", "internal_error", "some_future_code",
        )
        for (code in codes) {
            assertTrue(code, serverError(code).endsWith(" ($code)"))
            assertTrue(code, advice(code).length > 20)
        }
        assertEquals("Sign-in failed. Please try again.", AuthProtocol.friendlyError(""))
        // A hostile or broken reply must not flood the screen, with or without spaces in it.
        assertTrue(serverError("x".repeat(5000)).length < 200)
        assertTrue(serverError("x y".repeat(2000)).length < 200)
        // An error field that is a phrase is still a code: it gets advice and stays visible.
        assertTrue(serverError("email and code required", 400).endsWith(" (email and code required)"))
        // A written message can quote a reason taken from the reply, so it is capped as well.
        val longReason = "r".repeat(5000)
        assertTrue(
            AuthProtocol.friendlyError(longReason, "Email delivery failed ($longReason). Please try again later.", 502)
                .length < 300
        )
    }

    @Test
    fun authFriendlyErrorGroupsServerCodesByWhatThePersonShouldDo() {
        val redo = advice("form_token_expired")
        assertEquals(redo, advice("pow_ip_mismatch"))
        assertEquals(redo, advice("pow_replayed", 409))
        assertTrue(redo.contains("try again", ignoreCase = true))

        val wait = advice("ip_rate_limited", 429)
        assertEquals(wait, advice("subnet_rate_limited", 429))
        assertEquals(wait, advice("ip_verify_locked", 429))
        assertTrue(wait.contains("15 minutes"))
        // The server's day is the UTC day, so the wait is given as a length of time, not as "tomorrow".
        val daily = advice("email_daily_limit_reached", 429)
        assertEquals(daily, advice("device_daily_limit_reached", 429))
        assertTrue(daily.contains("24 hours", ignoreCase = true))
        assertFalse(daily.contains("tomorrow", ignoreCase = true))

        val wrongCode = advice("otp_invalid", 401)
        assertEquals(wrongCode, advice("otp_not_found", 401))
        assertTrue(wrongCode.contains("wrong or has expired"))

        assertTrue(advice("domain_no_mx", 400).contains("email address"))
        assertTrue(advice("automated_client_blocked").contains("another network"))
    }

    @Test
    fun authFriendlyErrorGivesAdviceThatFitsWhatTheServerDid() {
        // After the fifth wrong entry the server deletes the code: waiting cannot help, a new code can.
        val locked = advice("otp_locked", 429)
        assertTrue(locked.contains("request a new code", ignoreCase = true))
        assertFalse(locked.contains("wait", ignoreCase = true))

        // A code was asked for moments ago: the person should look for it. The server does not know
        // whether it arrived or is still unused, so the sentence must not claim that one was sent.
        val cooldown = advice("otp_cooldown_active", 429)
        assertTrue(cooldown.contains("already requested", ignoreCase = true))
        assertTrue(cooldown.contains("check your email", ignoreCase = true))
        assertTrue(cooldown.contains("wait", ignoreCase = true))
        assertFalse(cooldown.contains("sent", ignoreCase = true))

        // Service-wide email limits are not the person's doing.
        val paused = advice("monthly_hard_cap_reached", 429)
        assertEquals(paused, advice("global_daily_email_cap_reached", 429))
        assertEquals(paused, advice("email_otp_disabled", 503))
        assertTrue(paused.contains("paused", ignoreCase = true))
        assertFalse(paused.contains("Too many", ignoreCase = true))

        // The server failing is not a reason to update the app.
        val broken = advice("internal_error", 500)
        assertTrue(broken.contains("server", ignoreCase = true))
        assertFalse(broken.contains("update", ignoreCase = true))
    }

    @Test
    fun authFriendlyErrorPrefersAWrittenMessageOverACodeItCannotImprove() {
        val delivery = "Email delivery failed (http_429). Please try again later."
        assertEquals(delivery, AuthProtocol.friendlyError("http_429", delivery, 502))
        val sendFailed = "Email delivery failed (send_failed). Please try again later."
        assertEquals(sendFailed, AuthProtocol.friendlyError("send_failed", sendFailed, 502))

        // A refused address is the exception: "try again later" is wrong advice for it.
        val rejected = AuthProtocol.friendlyError(
            "recipient_rejected", "Email delivery failed (recipient_rejected). Please try again later.", 502,
        )
        assertEquals(advice("domain_no_mx", 400), rejected.substringBeforeLast(" ("))
        assertTrue(rejected.endsWith(" (recipient_rejected)"))

        // "HTTP 502" is the client's stand-in for a reply with no JSON body, not a written message.
        val bare = AuthProtocol.friendlyError("http_502", "HTTP 502", 502)
        assertTrue(bare.contains("server", ignoreCase = true))
        assertTrue(bare.endsWith(" (http_502)"))
    }

    @Test
    fun authFriendlyErrorReadsABodylessReplyByItsStatus() {
        fun bare(status: Int) = AuthProtocol.describe(ApiException(status, "http_$status", "HTTP $status"), "Failed to send OTP")

        // Only a 5xx is the server failing.
        assertTrue(bare(503).contains("server had a problem", ignoreCase = true))
        // A block page or a rate limit from in front of the server is not a reason to retry shortly.
        assertEquals(advice("automated_client_blocked"), bare(403).substringBeforeLast(" ("))
        assertEquals(advice("ip_rate_limited", 429), bare(429).substringBeforeLast(" ("))
        for (status in listOf(301, 400, 401, 404)) {
            assertFalse("$status", bare(status).contains("server had a problem", ignoreCase = true))
            assertTrue("$status", bare(status).endsWith(" (http_$status)"))
        }
        // The status is read from the code itself, so it does not depend on the caller passing it.
        assertTrue(AuthProtocol.friendlyError("http_502").contains("server had a problem", ignoreCase = true))
    }

    @Test
    fun authCooldownIsRecognisedSoTheCodeFieldCanBeShown() {
        assertTrue(AuthProtocol.isCooldown(ApiException(429, "otp_cooldown_active", "otp_cooldown_active")))
        assertFalse(AuthProtocol.isCooldown(ApiException(429, "email_rate_limited", "email_rate_limited")))
        assertFalse(AuthProtocol.isCooldown(java.io.IOException("otp_cooldown_active")))
    }

    @Test
    fun otpInputKeepsOnlyDigitsAndTurnsThemIntoAsciiDigits() {
        assertEquals("123456", AuthProtocol.normalizeOtpInput("123456"))
        assertEquals("123456", AuthProtocol.normalizeOtpInput(" 12-34 56 78"))
        assertEquals("", AuthProtocol.normalizeOtpInput("abc"))
        // Persian and Arabic-Indic keypads: the server compares the code as typed, and it only issues ASCII digits.
        assertEquals("123456", AuthProtocol.normalizeOtpInput("\u06F1\u06F2\u06F3\u06F4\u06F5\u06F6"))
        assertEquals("123456", AuthProtocol.normalizeOtpInput("\u0661\u0662\u0663\u0664\u0665\u0666"))
    }

    @Test
    fun authDescribeSendsApiErrorsThroughFriendlyErrorAndKeepsOtherMessages() {
        assertEquals(
            AuthProtocol.friendlyError("otp_invalid", "otp_invalid", 401),
            AuthProtocol.describe(ApiException(401, "otp_invalid", "otp_invalid"), "Verification failed"),
        )
        // The HTTP status travels with the error: a 500 reads as a server problem, not as a rejection.
        val serverDown = AuthProtocol.describe(ApiException(500, "internal_error", "internal_error"), "Failed to send OTP")
        assertEquals(AuthProtocol.friendlyError("internal_error", "internal_error", 500), serverDown)
        assertNotEquals(AuthProtocol.friendlyError("internal_error", "internal_error"), serverDown)

        // Code and message differ here, so this fails if describe() ever passes them the wrong way round.
        val delivery = "Email delivery failed (send_failed). Please try again later."
        assertEquals(delivery, AuthProtocol.describe(ApiException(502, "send_failed", delivery), "Failed to send OTP"))
        assertTrue(
            AuthProtocol.describe(ApiException(0, "invalid_gate", "Invalid Anubis gate response"), "Failed to send OTP")
                .contains("out of date", ignoreCase = true)
        )

        assertEquals("timeout", AuthProtocol.describe(java.io.IOException("timeout"), "Failed to send OTP"))
        assertEquals("Failed to send OTP", AuthProtocol.describe(RuntimeException(), "Failed to send OTP"))
        // A blank message is no message.
        assertEquals("Failed to send OTP", AuthProtocol.describe(java.io.IOException("  "), "Failed to send OTP"))
    }
}
