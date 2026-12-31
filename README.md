# PhotonShare

<p align="left">
  <img src="assets/brand/logo.svg" alt="PhotonShare logo" width="72" height="72" />
</p>

**PhotonShare** is an offline, server-less file transfer project with an **Android app** (Kotlin) and a **Web PWA** (React + TypeScript). There is no internet dependency, no backend server, and no STUN/TURN infrastructure.

---

## Transfer Modes

Users always choose the mode explicitly. PhotonShare displays file size and estimated time and may recommend a mode, but **never switches silently**.

| Mode | Use For | Transport | Encryption |
|---|---|---|---|
| **Turbo** | Larger files | **PC / Browser ↔ Android (default):** temporary bidirectional **Local Browser Link** (`LocalBrowserLinkServer.kt`, `http://<phone-ip>:8080/<6-char-token>`) on a shared Wi-Fi/Ethernet router or phone hotspot — no Send/Receive or file selection upfront, no webcam or PC app install needed. **Android ↔ Android:** ShareMe-style Wi-Fi Direct DNS-SD **Radar** (`_photonshare._tcp`, 5 GHz preferred, `LocalOnlyHotspot`/QR fallback) + optional **Bluetooth LE Radar boost** (`BleRadarHelper`), SMUFF-inspired adaptive pipelined TCP (`2 MiB` socket buffers, reusable AES-256-GCM `Cipher`, pooled `1 MiB` buffers, batched flush, single-handle preallocated `FileChannel` writer, `CTRL:` receiver feedback, thermal adaptation, `15 s` active timeout + `"HB"` keepalives, small-file coalescing + `Semaphore(4)` prep, optional 3-lane parallel TCP for files ≥ `32 MiB`). **Secondary encrypted browser option:** ordered WebRTC `RTCDataChannel` (`iceServers: []`) with Offer QR + Reply QR. | **Radar & WebRTC QR:** Always on — ephemeral ECDH P-256 + fresh 128-bit nonce/QR secret → HKDF-SHA256 → AES-256-GCM (`S2R1`/`R2S1` & `L1S2`/`L2S2`) + mutual 6-digit SAS gate. **Browser Link:** trusted LAN/hotspot HTTP protected by constant-time 6-char `SecureRandom` token, rate limit (`15`), **per-device one-tap Allow/Block**, `FilenameSanitizer`, `CSP`/`nosniff`/`no-store`, and SHA-256 check *(not app-layer AES-256-GCM)*. |
| **Optical** | Smaller files, or when radios are off or prohibited | Animated QR codes carrying RFC 6330 **RaptorQ** fountain-coded packets (`[SBN:1B][ESI:3B BE][symbol:T bytes]`; `Safe` `512 B · M · 8 FPS · 1 QR`, `Balanced` `1400 B · L · 10 FPS · 2 QR vertical`, `Fast` `2953 B · L · 25 FPS · 2 QR vertical`, experimental `SuperFast` `2068 B (v33 149×149) · L · 30 FPS · 4 QR`). | **Mandatory (no unencrypted path).** Typed passphrase → Argon2id (23-byte KDF header) → HKDF-SHA256 domain-separated keys → AES-256-GCM for both manifest and segments. Wrong passphrases are reported only after scanning. |

---

## Repository Structure

```text
PhotonShare/
├── assets/brand/logo.svg         # Source logo SVG (unmodified)
├── THIRD_PARTY_NOTICES.md        # Open-source licence attributions & RFC 6330 patent disclosure
├── SBOM.json                     # CycloneDX 1.5 Software Bill of Materials (60 prod components)
├── .github/workflows/
│   └── compliance-and-ci.yml     # CI gate: legal-doc sync, privacy scan, npm audit, tests & transitive deps
├── legal/                        # Privacy Policy, ToS, AUP, Copyright/IP, Security & Grievance policies
├── compliance/reports/           # Independent compliance verification scope & report
├── docs/
│   ├── protocol.md               # Formal PhotonShare v1 Protocol Specification
│   ├── java-to-kotlin-guide.md   # Plain-English guide mapping PhotonShare Kotlin + XML to Java
│   ├── benchmark-results.json    # Repeatable software codec & QR matrix benchmarks
│   ├── compliance/               # IP, trademark, copyright, licence, DPDP, Play Store & final compliance reports
│   ├── security/                 # Security audit, threat model, incident response & vulnerability disclosure
│   └── code-quality/             # Codebase inventory, cleanup, dependency, architecture & health reports
├── spec/
│   ├── generate-vectors.mjs      # Deterministic vector generator
│   └── test-vectors.json         # Shared vectors tested by both TypeScript & Kotlin
├── scripts/
│   └── generate-icons.mjs        # Generates favicon, PWA 192/512/maskable, and Android adaptive icons
├── web/                          # React + TypeScript + Vite PWA
│   ├── public/wasm/              # Locally bundled raptorq.wasm, zstd.wasm, zxing_reader.wasm
│   ├── public/                   # Generated favicon, PWA 192/512/maskable icons, logo.svg
│   ├── scripts/bench-protocol.mjs
│   └── src/
│       ├── protocol/             # Shared wire protocol, CRC-32C, manifest, crypto, state machine, filename sanitiser
│       ├── engine/               # RaptorQ WASM, zstd WASM, ZXing-WASM QR engine, WebRTC Turbo, OPFS/IDB storage, AIMD, logger, benchmark
│       ├── workers/              # Dedicated QR decode Web Worker
│       ├── components/           # OpticalFlow, TurboFlow, HistorySettings
│       ├── styles/app.css        # Brand-themed dark/light/system UI tokens & crisp QR grid rules
│       └── __tests__/            # Vitest tests (cross-platform vectors incl. RaptorQ, recovery, manifest, AIMD)
└── android/                      # Kotlin + CameraX + ZXing-C++ + Room + Coroutines + WebRTC
    └── app/src/
        ├── main/java/app/photonshare/
        │   ├── protocol/         # Mirror of v1 protocol (CRC-32C, packets, manifest, crypto, state machine, sanitiser)
        │   ├── data/             # Room database (resumable sessions & completion history)
        │   ├── engine/           # RaptorQCodec (RFC 6330), AppPrefs, StorageHelper, AIMD, zstd, logger
        │   ├── service/          # TransferForegroundService (partial wake lock + WifiLock + persistent notification)
                │   ├── turbo/            # LocalBrowserLinkServer, RadarLinkManager, BleRadarHelper, AdaptiveTransferController, MultiStreamTurbo, TurboBenchmark, LocalLinkManager, WifiJoiner, TurboTcpTransport, TurboWebRtcTransport
        │   ├── optical/          # QrBitmapGenerator & CameraQrAnalyzer (CameraX + ZXing-C++)
        │   ├── ui/               # MainActivity (Browser Link default for PCs, Radar for Android, Optical), RadarView & XML-inflating UiKit
        │   └── ../res/layout/    # activity_main.xml + 19 screen_*.xml (incl. screen_browser_link.xml & screen_turbo_radar.xml) + 13 item_*.xml layouts
        └── test/java/app/photonshare/
            ├── ProtocolVectorsTest.kt     # 13 JUnit tests (vectors, RaptorQ, ECDH, QR v40, streaming SHA-256/rollback)
            ├── TurboAdaptiveEngineTest.kt # 10 JUnit tests (AIMD, thermal, BLE codec, MultiStream, writeAt, benchmark, loopback replay)
            └── BrowserLinkServerTest.kt   # 2 JUnit tests (token, per-device approval, dynamic bidirectional DL/UL, deny block)
```

---

## Verified Libraries, Licences & Patent Disclosure

| Component | Package / Artifact | Version | Licence |
|---|---|---|---|
| RaptorQ (Web WASM) | `@raptorqr/raptorq-wasm` (Rust `raptorq` crate) | `0.1.1` | MIT (upstream crate: Apache-2.0) |
| RaptorQ (Android) | `io.github.andreypfau:raptorq-kotlin-android` | `1.0.0` | Apache-2.0 |
| QR Decoding (Web) | `zxing-wasm` | `3.1.9` | MIT wrapper (`zxing-cpp`: Apache-2.0) |
| QR Decoding (Android) | `io.github.zxing-cpp:android` | `3.2.2` | Apache-2.0 |
| QR Encoding (Web / Android) | `qrcode` / `com.google.zxing:core` | `1.5.4` / `3.5.3` | MIT / Apache-2.0 |
| Zstandard (Web) | `@bokuweb/zstd-wasm` | `0.0.28` | MIT (`zstd`: BSD-3-Clause) |
| Zstandard (Android) | `com.github.luben:zstd-jni` | `1.5.7-2@aar` | BSD-2-Clause |
| Argon2id (Web) | `hash-wasm` | `4.13.0` | MIT |
| Argon2id (Android) | `org.bouncycastle:bcprov-jdk18on` | `1.87` | Bouncy Castle (MIT-style) |
| WebRTC (Android) | `io.getstream:stream-webrtc-android` | `1.3.10` | Apache-2.0 (WebRTC: BSD-style) |
| CameraX / Room (Android) | `androidx.camera:*` / `androidx.room:*` | `1.5.1` / `2.8.5` | Apache-2.0 |
| Web PWA / Icons / Fonts | `vite-plugin-pwa`, `lucide-react`, `@fontsource/*` | `2.0.0`, `1.96.0` | MIT / ISC / OFL |

> **Patent Disclosure (RFC 6330 / RaptorQ):** Open-source licences cover only the contributors' code and patent claims. The underlying **RaptorQ (RFC 6330)** algorithm has IPR declarations filed with the IETF (notably by Qualcomm). Review the current IETF RFC 6330 IPR declarations and consult legal counsel before commercial or patent-sensitive deployment. Full attribution notices (no GPL/LGPL/AGPL dependencies) are in [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md).

---

## Setup & Commands

### 1. Protocol Vectors & Brand Icons

```bash
node spec/generate-vectors.mjs
node scripts/generate-icons.mjs
```

### 2. Web PWA

```bash
cd web
npm install
npm test        # Runs Vitest (cross-platform vectors + RaptorQ loss/reorder recovery + AIMD + manifest checks)
npm run build   # TypeScript type-check + Vite PWA bundle (precaches JS, CSS, fonts, icons & local WASM)
npm run preview       # Serve built PWA over localhost (secure context for camera/OPFS/SW)
npm run preview:https # Serve web/dist/ over local HTTPS (auto-generates self-signed LAN dev cert via openssl)
npm run bench         # Re-runs codec & QR matrix benchmarks and writes docs/benchmark-results.json
```

> **HTTPS requirement & hosting:** Serve `web/dist/` over HTTPS for first load so the browser enables Camera API, WebCrypto, Service Worker caching, and PWA installation. After first load, all assets and WASM binaries are cached locally for fully offline use.
> - **Local LAN phone testing:** run `npm run preview:https` inside `web/` (writes gitignored dev certs to `web/.certs/` and prints LAN `https://<ip>:4173` URLs; self-signed certs show a one-time warning — use `mkcert` for trusted local certs).
> - **Cloudflare Pages / Netlify:** deploy `web/dist/` directly — [`web/public/_headers`](web/public/_headers) and [`web/public/_redirects`](web/public/_redirects) are copied into `web/dist/` automatically with CSP, COOP/COEP, `no-cache` for `sw.js`/`index.html`, and SPA fallback.

### 3. Android App

Open `android/` in Android Studio or run Gradle from `android/` (requires JDK 17+ / Android Studio JBR and Android SDK platform 36):

```bash
cd android
gradle testDebugUnitTest          # Runs JUnit ProtocolVectorsTest against spec/test-vectors.json
gradle assembleDebug              # Builds debug APK
gradle assembleRelease bundleRelease # Builds R8-minified, resource-shrunk APK & AAB (unsigned unless keys set)
```

> **Signed release builds:** Copy [`android/keystore.properties.example`](android/keystore.properties.example) to `android/keystore.properties` (gitignored) **or** set `PS_KEYSTORE_PATH`, `PS_KEYSTORE_PASSWORD`, `PS_KEY_ALIAS`, and `PS_KEY_PASSWORD` in your environment. Never commit `.jks`/`.keystore` files or passwords. When signing credentials are absent, `assembleRelease`/`bundleRelease` still verify R8 and produce unsigned artifacts.

#### Android Permissions

- `CAMERA` — scan Optical RaptorQ QR frames and Turbo pairing QR codes.
- `NEARBY_WIFI_DEVICES` (`neverForLocation`, Android 13+) / `ACCESS_FINE_LOCATION` (Android ≤ 12) — create/join Wi-Fi Direct Radar or `LocalOnlyHotspot` for Turbo TCP mode.
- `BLUETOOTH_ADVERTISE`, `BLUETOOTH_SCAN` (`neverForLocation`, Android 12+) / `BLUETOOTH`, `BLUETOOTH_ADMIN` (Android ≤ 11) — **optional** Bluetooth LE Radar boost (`Settings → Bluetooth LE Radar boost`); Wi-Fi Direct Radar works normally if denied or turned off.
- `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE`, `INTERNET` — local peer socket / WebRTC LAN transport only (no remote servers used).
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS`, `WAKE_LOCK` — keep active transfers uninterrupted when screen locks or app is backgrounded (`WifiLock` held in Turbo mode).

---

## Measured Software Benchmarks

Measured on **Node v24.19.0 (win32/x64)** via `node web/scripts/bench-protocol.mjs` (full JSON in [`docs/benchmark-results.json`](docs/benchmark-results.json)):

- **CRC-32C (1 MiB):** `133.6 MB/s` (`7.48 ms`)
- **SHA-256 (1 MiB, WebCrypto):** `196.2 MB/s` (`5.10 ms`)
- **RaptorQ WASM (64 KiB segment, 15% source loss + reversed arrival, 100% exact SHA-256 recovery):**
  - `128 B` symbol: encode `1.78 MB/s`, decode `1.59 MB/s` (`529/688` packets)
  - `256 B` symbol: encode `7.22 MB/s`, decode `9.84 MB/s` (`261/340` packets)
  - `512 B` symbol: encode `9.30 MB/s`, decode `5.32 MB/s` (`130/169` packets)
  - `1024 B` symbol: encode `20.34 MB/s`, decode `25.53 MB/s` (`65/85` packets)
  - `1400 B` symbol: encode `28.40 MB/s`, decode `14.73 MB/s` (`47/62` packets)
- **QR v40 Capacity Walls Observed:**
  - `1400 B` @ ECC `H` — exceeds QR v40 capacity
  - `1800 B` & `2048 B` @ ECC `Q`/`H` — exceed QR v40 capacity
  - `1024 B` @ ECC `L` — Version 23 (`109×109` modules, `~9.18 ms`)

---

## Supported Platforms & Known Limitations / Untested Items

### What is verified here
- Shared protocol specification (`docs/protocol.md`) and cross-platform vector suite (`spec/test-vectors.json`, 6,016 bytes), including an RFC 6330 RaptorQ wire vector (`[SBN:1B][ESI:3B BE][symbol:T bytes]`).
- Web TypeScript engine tests (`vitest`: **15/15 passed**, including QR v40 `2952 B` matrix check, streaming multi-segment bundle I/O, resume prefix SHA-256 verification, source-change detection, corruption rollback, zstd bomb guard, unsafe Argon2id KDF rejection, malformed pairing URI rejection, and RaptorQ vector recovery), strict unused check (`tsc --noEmit --noUnusedLocals --noUnusedParameters`: **0 errors**), `npm audit --omit=dev` (**0 CVEs**), and production PWA build (`tsc -b && vite build`: **85 precached entries, 3,049.43 KiB** in `dist/sw.js`, updated with the 4-step **Browser Link** guide and synced `legal/PRIVACY_POLICY.md`).
- Android Kotlin Gradle build & JUnit tests (`gradle testDebugUnitTest assembleDebug`: **BUILD SUCCESSFUL**):
  - `ProtocolVectorsTest`: **13 / 13 passed** (`0` failures, `0` errors)
  - `TurboAdaptiveEngineTest`: **10 / 10 passed** (`0` failures, `0` errors — covers AIMD receiver-disk backpressure & scaling, thermal throttling, `BleRadarPayload` UTF-8/magic/RSSI, `ByteBufferPool`, `MultiStreamConfig` + `RangeWatermark` incl. overflow/negative guards, `TurboStreamWriter` + positional `writeAt`, `TurboBenchmark`, and batched-flush TCP loopback + replay rejection)
  - `BrowserLinkServerTest`: **2 / 2 passed** (`0` failures, `0` errors — covers constant-time token `403`, waiting HTML + security headers, hidden file list before per-device approval, blocked DL/UL before approval, dynamic bidirectional DL + traversal-sanitized UL with SHA-256 match, and denied-device blocking)
  - `app-debug.apk`: **64,792,516 bytes (61.79 MB)**, built `2026-12-31 14:01:56`, SHA-256 `5D89C6AC31C9B10D010AD8CADC20B4ADD0A1615112AD612D67EE2DA591F5AE35` — includes bidirectional **Browser Link** (default PC/browser flow with per-device one-tap Allow/Block), `StructuredLogger` JVM-test guard, `TransferForegroundService` `startForeground` guard, all 6 security/bug audit fixes, offline **Help → Legal, privacy & licences** viewer, and dead-code cleanup. Installed & cold-launched on `motorola moto g85 5G` (`ZA222MSTTZ`, `Status: ok`, `2176 ms`).
- Compliance & legal readiness (`READY FOR LEGAL REVIEW`): **22/22** legal, compliance, security & SBOM deliverables created ([`docs/compliance/FINAL_COMPLIANCE_REPORT.md`](docs/compliance/FINAL_COMPLIANCE_REPORT.md), [`compliance/reports/INDEPENDENT_VERIFICATION_REPORT.md`](compliance/reports/INDEPENDENT_VERIFICATION_REPORT.md)); continuous CI/compliance gate added at [`.github/workflows/compliance-and-ci.yml`](.github/workflows/compliance-and-ci.yml). `legal/PRIVACY_POLICY.md` updated for **Browser Link** and synced byte-for-byte (`Mismatches: 0`) across `legal/`, `android/app/src/main/assets/legal/`, and `web/public/legal/`. Open human/legal items: `[PLACEHOLDER]` operator details, HTTPS Privacy Policy URL, `Photon - file share` Play Store overlap, and RFC 6330 patent review before commercial monetization.
- Code cleanup reports: [`docs/code-quality/FINAL_PROJECT_HEALTH.md`](docs/code-quality/FINAL_PROJECT_HEALTH.md) and [`docs/code-quality/BEFORE_AFTER_COMPARISON.md`](docs/code-quality/BEFORE_AFTER_COMPARISON.md).
- Android signed R8 release build (`gradle assembleRelease bundleRelease`: **BUILD SUCCESSFUL in 11m 9s**, `isMinifyEnabled = true`, `isShrinkResources = true`, `lintVitalRelease` passed, `LocalBrowserLinkServer` verified in R8 `mapping.txt`, updated `assets/legal/PRIVACY_POLICY.md` & Help Website/GitHub links bundled, `apksigner verify` passed with release cert):
  - `app-release.apk` / `PhotonShare-v1.0.0.apk`: **51,786,647 bytes (49.39 MB)**, built `2026-12-31 20:16:06`, SHA-256 `A51F3EEC682AB9FC8943A4EC5C4616F4E1725DF06396AE99C4A1966FB6B38669`
  - `app-release.aab`: **27,056,040 bytes (25.80 MB)**, built `2026-12-31 20:16:35`, SHA-256 `DF0FCE4D3D5DB6D04D45CEEDBE3001FB7AD88482DF80540D60A694562EFD931C`
- Web local HTTPS preview (`npm run preview:https`) smoke-tested over TLS with `200 OK` on `/`, `/sw.js`, and `/wasm/raptorq.wasm` (`application/wasm`), CSP/COOP/COEP headers, `no-cache` on `sw.js`/`index.html`, and path traversal blocked (`404`); static deploy files `_headers` and `_redirects` verified in `web/dist/`.
- Android UI extracted to **18** `screen_*.xml` layouts (including `screen_turbo_radar.xml`), `activity_main.xml`, `13` `item_*.xml` layouts, `6` `drawable/bg_*.xml` drawables, and `values/styles.xml`, documented in [`docs/java-to-kotlin-guide.md`](docs/java-to-kotlin-guide.md).
- Real-device Optical QR verification reported by user: `Fast` (`2 QR`, `15 FPS` earlier build) transferred successfully between real devices before the `2× v40` / `4× v33 SuperFast` upgrades; CameraX `ImageAnalysis` was confirmed via `dumpsys media.camera` on `ZA222MSTTZ` and raised from `640×480` default to `1440×1080`.
- Android `RaptorQCodec` includes a workaround for an upstream `startIndex`/`endIndex` copy bug in `raptorq-kotlin` `1.0.0` (`Decoder.kt:60`) by passing a 0-based symbol slice.
- Software codec & QR matrix benchmarks (`docs/benchmark-results.json`).
- Exact SVG-derived favicon, PWA 192/512/maskable icons, and Android adaptive/legacy mipmap icons.

### Real-Device Benchmark Table (Fill In After Two-Phone Field Test)

| Metric | Device(s) | Measured Value | Status |
|---|---|---|---|
| **Diagnostics → Run Turbo self-test** (12 MB) | `motorola moto g85 5G` (`ZA222MSTTZ`, Android 16 / API 36, `arm64-v8a`) | Disk write / AES-256-GCM / TCP loopback MB/s | **Pending user run in app** |
| **BLE + Wi-Fi Direct Radar discovery latency** | Two Android phones (note OEMs) | Time to BLE sighting / Wi-Fi Direct lock | **Untested** (only 1 device attached via USB) |
| **Turbo Radar (1-lane vs 3-lane) goodput** | Two Android phones, 100–500 MB video | Band (`5 GHz`/`2.4 GHz`), PHY Mbps, MB/s, bottleneck | **Untested** (only 1 device attached via USB) |
| **ShareMe side-by-side baseline** | Same two phones & file | MB/s | **Untested** (only 1 device attached via USB) |
| **Optical `Balanced` / `Fast` (2× v40) / `SuperFast` (4× v33)** | Two phones / laptop display | Effective KB/s & decode reliability | **Untested** since latest preset upgrade |

### Known limitations & **untested on real devices**
- **Browser Turbo limitation:** Browsers cannot create Wi-Fi hotspots or use Wi-Fi Direct. Web↔Web and Android↔Web Turbo mode require both devices to join a shared local Wi-Fi or hotspot first.
- **Multi-GB streaming & cross-restart Turbo resume on real hardware:** Streaming SHA-256, bounded chunking, prefix verification, and rollback-on-mismatch are verified in JVM/Node unit tests. Live multi-GB Android↔Android, Web↔Web, and Android↔Web transfers interrupted mid-flight and resumed across app/tab restarts are **untested on physical devices**.
- **Android XML layout visual rendering:** All 18 `screen_*.xml` layouts compile cleanly via ViewBinding/AAPT, but visual appearance across screen sizes, font scales, and dark/light themes is **untested on physical devices**.
- **Reverse direction RaptorQ (Kotlin encoder → Rust WASM decoder):** Rust WASM → Kotlin decoder wire compatibility with source packet loss and out-of-order arrival is verified in `ProtocolVectorsTest`. Reverse live optical testing (Android screen → Web camera) and **field** cross-platform transfers are **untested**.
- **Physical optical camera-to-screen throughput, glare, rolling shutter, focus distance, battery & thermal throttling:** **Untested** in this environment (no Android device was attached to `adb` during final verification). Speeds depend on screen size, brightness, camera autofocus, and ambient lighting; no universal speed is guaranteed.
- **Android↔Android `LocalOnlyHotspot` / `WifiNetworkSpecifier` & on-device WebRTC transfers:** **Untested** on physical hardware (including the prior launch-crash fix from `Theme.Material3.DayNight.NoActionBar`).
- **Browser↔Browser WebRTC over isolated hotspots (AP client isolation):** **Untested** on physical networks; networks with AP isolation enabled block peer-to-peer LAN traffic.
- **Interactive Web folder replacement (`showDirectoryPicker`):** Web saves verified outputs via manual browser Downloads (browser handles name conflicts); direct overwrite/replace prompts are implemented on Android `MediaStore`.
- **R8 release runtime:** `assembleRelease` and `bundleRelease` compile, shrink, and sign cleanly (`apksigner verify` passed), but full runtime testing of the minified release APK (Room, WebRTC, ZXing-C++, Zstd, Bouncy Castle, RaptorQ, and live Browser Link) is **pending on physical devices**. Note that R8 printed Kotlin metadata parsing warnings because Kotlin `2.4.20` is newer than AGP `9.0.1`'s bundled R8 parser.
- **Public HTTPS deployment & real-device benchmarks:** `web/dist/` is ready to deploy with `_headers`/`_redirects` (including `/legal/PRIVACY_POLICY.md`), but is **not** deployed to a public HTTPS host yet, and two-phone/PC throughput, battery, and thermal measurements remain **untested**.

---

## Disclaimer (Use at Your Own Risk)

PhotonShare is provided **"as is"** and used **at your own risk**. To the maximum extent permitted by applicable law (without waiving non-waivable statutory consumer rights), the developer is not responsible for data loss, failed/interrupted transfers, lost passphrases, or user-transferred content. Always keep backups of important files and verify received files before opening them. See [`legal/TERMS_OF_SERVICE.md`](legal/TERMS_OF_SERVICE.md) for full terms.
