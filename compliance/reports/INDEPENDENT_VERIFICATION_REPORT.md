# PhotonShare — Independent Compliance Verification Report

**Verification Date:** 2026-12-29  
**Note:** Verified strictly from live source code, lockfiles, SHA-256 hashes, and tool output — prior reports were re-checked independently.

---

## 1. Evidence-Based Privacy Policy Claim Verification

| Privacy Policy Claim | Independent Verification Result | Evidence |
|---|---|---|
| **No cloud storage / no backend server** | **PASS** | 0 `fetch()`, 0 `XMLHttpRequest`, 0 `WebSocket`, 0 `http://`/`https://` endpoints across `android/app/src/main` & `web/src` |
| **No analytics / ads / crash reporting SDKs** | **PASS** | 0 matches for `firebase`, `analytics`, `crashlytics`, `sentry`, `bugsnag`, `mixpanel`, `amplitude`, `admob`, `googleads` |
| **No STUN/TURN servers (local WebRTC only)** | **PASS** | `new RTCPeerConnection({ iceServers: [] })` (`webrtcTurbo.ts:155`) & `RTCConfiguration(emptyList())` (`TurboWebRtcTransport.kt:49`) |
| **No GPS / contacts / SMS / IMEI / ANDROID_ID** | **PASS** | 0 matches for `getLastKnownLocation`, `requestLocationUpdates`, `READ_CONTACTS`, `READ_SMS`, `IMEI`, `getDeviceId`, `ANDROID_ID`, `navigator.geolocation`; `ACCESS_COARSE_LOCATION` capped at `maxSdkVersion="32"` |
| **No user accounts required** | **PASS** | No auth/account tables, login screens, or remote tokens |
| **End-to-end encryption on both modes** | **PASS (code-verified)** | Turbo: ECDH P-256 + secret/nonce → HKDF-SHA256 → AES-256-GCM + mutual 6-digit SAS (`ProtocolCrypto.kt`, `webrtcTurbo.ts`). Optical: mandatory Argon2id → HKDF → AES-256-GCM |
| **Android `allowBackup="false"` & `usesCleartextTraffic="false"`** | **PASS** | Confirmed in `android/app/src/main/AndroidManifest.xml` |
| **Bundled legal docs match master copies** | **PASS (7/7 SHA-256 identical)** | Every file in `legal/*.md` (6) + `THIRD_PARTY_NOTICES.md` matched byte-for-byte in `android/app/src/main/assets/legal/`, `web/public/legal/`, and `web/dist/legal/` |

## 2. Dependency Vulnerability & Licence Verification
- **`npm audit --omit=dev` (Web production dependencies, live run 2026-12-29):**
  - `{"info":0,"low":0,"moderate":0,"high":0,"critical":0,"total":0}` — **0 known production CVEs.**
- **SBOM (`SBOM.json`, CycloneDX 1.5, 60 prod components):**
  - `MIT`: 33 · `Apache-2.0`: 16 · `ISC`: 8 · `OFL-1.1`: 2 · `BSD-2-Clause`: 1
  - **0 GPL / AGPL / LGPL / UNKNOWN.**
- **Audit Gap Remaining:** Transitive **Android Gradle** runtime POMs were not dumped locally (added automated `:app:dependencies --configuration releaseRuntimeClasspath` artifact upload to `.github/workflows/compliance-and-ci.yml`).

## 3. Continuous Monitoring Added (Gap Fixed!)
- Prior state: **No `.github/workflows/` CI/CD existed** (`Test-Path ".github/workflows"` returned `False`).
- Added **[`.github/workflows/compliance-and-ci.yml`](../../.github/workflows/compliance-and-ci.yml)** covering:
  1. Byte-for-byte legal doc sync check (`legal/*.md` + `THIRD_PARTY_NOTICES.md` vs Android assets & Web public)
  2. Static privacy gate blocking accidental `firebase`/`admob`/`sentry`/`stun:`/`turn:` regressions
  3. Production `npm audit --omit=dev --audit-level=high` + `npm test` + `npm run build`
  4. Android `testDebugUnitTest assembleDebug` + transitive `releaseRuntimeClasspath` dependency capture

## 4. Remaining Honest Blockers & Unverified Items
1. **Trademark conflict (`P1`):** `Photon - file share (FOSS)` (`com.abhiandroid.photon`) is live on Google Play — official IP India Class 9/42 search & lawyer opinion required.
2. **Patent disclosures (`P1` Commercial):** IETF RFC 6330 / RaptorQ has Qualcomm IPR disclosures (`#2554`, `#1958`, etc.) — patent-attorney review required before monetization.
3. **Human placeholders & release signing (`P1`):** Fill `[PLACEHOLDER]` fields in `legal/*.md` (CI gate will catch forgetting to re-copy!), create `.jks` keystore, rebuild **signed R8 release APK/AAB** (which will also include the offline Android Legal viewer dialog), and host Privacy Policy over HTTPS.
4. **Two-phone runtime verification (`P1`):** Device discovery spoofing resistance, multi-stream throughput, BLE timing, and R8 release runtime remain untested until run on two physical devices.

*Verdict remains: **`READY FOR LEGAL REVIEW`** (not yet ready for commercial publication without human/legal actions above).*
