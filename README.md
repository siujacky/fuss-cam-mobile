# Fuss-Cam Mobile (Native Android & iOS)

Native, ad-free, zero-PII **Android** (Kotlin + Jetpack Compose) and **iOS** (Swift + SwiftUI) CCTV & multi-channel NVR viewer for **[`https://fuss-cam.us`](https://fuss-cam.us)** and **Direct LAN RTSP** cameras.

## Key Features
- **Passwordless Email + 6-Digit OTP** with native multi-core **Anubis SHA-256 PoW** solver (zero passwords, zero plaintext email stored on server, zero Google Play Services required).
- **Unified Cameras & Multi-Channel NVR (`https://fuss-cam.us`)**:
  - Direct P2P WebRTC (STUN by default, zero video relay) + automatic hand-picked **VIP TURN** fallback.
  - Dynamic NVR channel picker (`cam1_sub` 720p ↔ `cam1` 3K HD) discovered live from your OpenWrt/MediaMTX NVR.
  - QR code & 8-char OTP pairing, Friend Shares with optional per-channel allowlists, and **Live Viewers ("Who's Watching What")** with 1-click viewer disconnect.
  - **Unified Device Controls (`UDCP v1`) & Live Events:** Automatically adapts controls per connected camera, doorbell, 4G lightbulb, or NVR channel (`device_caps` / `device_ctrl` / `device_state` / `cam_event`) — rendering **Ring Chime**, **Floodlight**, **Siren**, **IR Night Mode**, **AI Person Detect**, **Speak IP**, **BLE Setup**, **Battery % / 4G LTE / Wi-Fi RSSI telemetry**, **Reboot**, and live event banners in `DeviceControlsBar` (Android Jetpack Compose) and `DeviceControlsBarView` (iOS SwiftUI).
- **Local LAN Direct RTSP Wall** (inspired by clean multi-camera wall UX lessons):
  - Native hardware-decoded RTSP (Android: AndroidX Media3 ExoPlayer RTSP; iOS: VideoLAN `MobileVLCKit`) with selectable TCP/UDP transport.
  - `1×1`, `2×2`, `3×3`, `4×4` wall grids using substreams in multi-tile view and upgrading to HD on focus.
  - **True Immersive Full-Screen** (hides app chrome + OS status/navigation bars; restores cleanly on Back/Exit).
  - **Playback-Scoped Keep-Screen-On** (active only while video plays; cleared immediately on exit/background).
  - **Explicit Fit vs Fill/Crop** aspect-ratio toggle (never stretches video), audio muted by default in multi-tile wall, and per-tile fault/retry isolation.
- **100% Ad-Free & Zero Tracking**: Runs natively on Amazon Fire HD 10 tablets (API 28 `armeabi-v7a` & API 30 `arm64-v8a`), Android phones, iPhones, and iPads.

## Project Structure
- `android/` — Native Kotlin + Jetpack Compose + `stream-webrtc-android` + AndroidX `media3-exoplayer-rtsp` (`minSdk 26`, `targetSdk 35`, `armeabi-v7a` + `arm64-v8a`)
- `ios/` — Native Swift + SwiftUI + `stasel/WebRTC` (SwiftPM) + `MobileVLCKit` (CocoaPods) + `XcodeGen` (`project.yml`, `iOS 15.0+`)
- `.github/workflows/android.yml` — Automated Android unit tests & universal/ABI-split APK builds (`ubuntu-latest`)
- `.github/workflows/ios.yml` — Automated iOS Simulator XCTest & signed TestFlight / Ad-Hoc `.ipa` builds (`macos-15` Xcode)

## iOS Code Signing (TestFlight / Ad-Hoc)
See [docs/IOS_SIGNING.md](docs/IOS_SIGNING.md) for the exact GitHub Repository Secrets to enable signed `.ipa` export & optional automatic TestFlight upload. Without signing secrets, `.github/workflows/ios.yml` automatically builds and tests an unsigned verification `.ipa`.
