# PhotonShare — Initial Independent Verification Scope

**Verification Date:** 2026-12-29  
**Method:** Independent code, manifest, lockfile, hash, and CVE inspection — **zero blind trust in prior reports or docs.**

## 1. Repository Scope Inspected
- **Platforms:** Android (`android/`, Kotlin + XML + CameraX + ZXing-C++ + Room + WebRTC + RaptorQ) & Web PWA (`web/`, React + TypeScript + Vite PWA + local WASM)
- **Backend / Cloud:** None found in repo
- **Network Mechanisms Inspected:**
  - Android Wi-Fi Direct DNS-SD (`RadarLinkManager.kt`, `_photonshare._tcp`)
  - Android optional BLE advertising/scan (`BleRadarHelper.kt`, `0000F07A-5053-4831-8000-00805F9B34FB`)
  - Android `LocalOnlyHotspot` + `WifiNetworkSpecifier` (`LocalLinkManager.kt`, `WifiJoiner.kt`)
  - Android TCP transport & multi-stream lanes (`TurboTcpTransport.kt`, `MultiStreamTurbo.kt`)
  - Android & Web WebRTC DataChannel (`TurboWebRtcTransport.kt`, `web/src/engine/webrtcTurbo.ts`)
  - Optical RaptorQ animated QR (`OpticalQrEngine.kt`, `web/src/components/OpticalFlow.tsx`)
- **Manifests & Lockfiles:** `android/app/build.gradle.kts`, `android/app/src/main/AndroidManifest.xml`, `web/package.json`, `web/package-lock.json`, `SBOM.json`
- **Legal & Compliance Docs:** `legal/*.md` (6 files), `THIRD_PARTY_NOTICES.md`, `docs/compliance/*.md`, `docs/security/*.md`, bundled copies in `android/app/src/main/assets/legal/`, `web/public/legal/`, `web/dist/legal/`
- **CI/CD Workflows:** **None existed prior to this audit** (now added at `.github/workflows/compliance-and-ci.yml`)

## 2. Independent Checks Executed
1. Regex scan across all `.kt`, `.java`, `.ts`, `.tsx`, `.xml` under `android/app/src/main` & `web/src` for trackers, analytics, crash reporters, ad SDKs, remote URLs, STUN/TURN, GPS/Contacts/SMS/IMEI/ANDROID_ID.
2. Separate Web scan for `fetch(`, `XMLHttpRequest`, `WebSocket`, `iceServers`, `RTCPeerConnection`, `localStorage`, `navigator.geolocation`, `console.log`.
3. Live **`npm audit --omit=dev --json`** production vulnerability scan.
4. SHA-256 byte-for-byte parity check between `legal/*.md` + `THIRD_PARTY_NOTICES.md` and bundled copies in `android/app/src/main/assets/legal/`, `web/public/legal/`, and `web/dist/legal/`.
5. Licence audit of all **60** production components in `SBOM.json`.
6. Independent verification of `Privacy Policy` claims vs live source code.
