# iOS Signed TestFlight / Ad-Hoc Build Setup (GitHub Actions)

The workflow [`.github/workflows/ios.yml`](../.github/workflows/ios.yml) runs on GitHub-hosted `macos-15` Apple Silicon runners with Xcode.

- **Without signing secrets**: runs XcodeGen, CocoaPods, iOS Simulator `xcodebuild test`, and builds a verified `iphoneos` Release archive packaged as `FussCam-unsigned.ipa`.
- **With signing secrets below**: creates a temporary ephemeral Keychain on the runner, signs `FussCam.xcarchive`, exports a signed **`FussCam.ipa`** (TestFlight or Ad-Hoc), optionally uploads directly to TestFlight, and destroys the temporary Keychain in `if: always()`.

## Required GitHub Repository Secrets (`Settings → Secrets and variables → Actions`)

| Secret | Description |
|---|---|
| `APPLE_CERT_P12_BASE64` | Base64-encoded Apple Distribution certificate `.p12` (exported with private key from Keychain Access) |
| `APPLE_CERT_PASSWORD` | Export password for the `.p12` certificate |
| `APPLE_PROVISION_PROFILE_BASE64` | Base64-encoded `.mobileprovision` for App ID **`us.fusscam.app`** (App Store / TestFlight or Ad-Hoc) |
| `APPLE_TEAM_ID` | Your 10-character Apple Developer Team ID (e.g. `ABCDE12345`) |
| `APPLE_EXPORT_METHOD` | `app-store-connect` (TestFlight / App Store) or `ad-hoc` |

## Optional Secrets for Automatic TestFlight Upload

| Secret | Description |
|---|---|
| `ASC_KEY_ID` | App Store Connect API Key ID |
| `ASC_ISSUER_ID` | App Store Connect Issuer UUID |
| `ASC_PRIVATE_KEY_BASE64` | Base64-encoded `AuthKey_<KEY_ID>.p8` private key |

## Quick Base64 Encoding Commands

**Windows (PowerShell):**
```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("distribution.p12")) | Set-Clipboard
[Convert]::ToBase64String([IO.File]::ReadAllBytes("FussCam_AppStore.mobileprovision")) | Set-Clipboard
```

**macOS / Linux:**
```bash
base64 -i distribution.p12 | pbcopy
base64 -i FussCam_AppStore.mobileprovision | pbcopy
```
