import CryptoKit
import XCTest
@testable import FussCam

final class FussCamTests: XCTestCase {
    func testAnubisPowSolverFindsValidNonce() async {
        let challenge = "ios-xctest-challenge-9876"
        let difficulty = 12
        let nonce = await AnubisPowSolver.solve(challenge: challenge, difficulty: difficulty)
        let digest = SHA256.hash(data: Data("\(challenge):\(nonce)".utf8))
        let bits = AnubisPowSolver.countLeadingZeroBits(digest)
        XCTAssertGreaterThanOrEqual(bits, difficulty)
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

    func testQrCodeParserHandlesClaimShareAndRawOtp() {
        let claim = WallStateLogic.parseQrCode("https://fuss-cam.us/#claim=ABCD-2345")
        XCTAssertEqual(claim.kind, "claim")
        XCTAssertEqual(claim.code, "ABCD-2345")

        let share = WallStateLogic.parseQrCode("https://fuss-cam.us/#share=WXYZ-6789")
        XCTAssertEqual(share.kind, "share")
        XCTAssertEqual(share.code, "WXYZ-6789")

        let raw = WallStateLogic.parseQrCode("PQRS-4567")
        XCTAssertEqual(raw.kind, "raw")
        XCTAssertEqual(raw.code, "PQRS-4567")
    }

    func testBoundedBackoffCapsAtTwentySeconds() {
        XCTAssertEqual(WallStateLogic.boundedBackoffSeconds(attempt: 0), 2.0)
        XCTAssertEqual(WallStateLogic.boundedBackoffSeconds(attempt: 1), 4.0)
        XCTAssertEqual(WallStateLogic.boundedBackoffSeconds(attempt: 10), 20.0)
    }
}
