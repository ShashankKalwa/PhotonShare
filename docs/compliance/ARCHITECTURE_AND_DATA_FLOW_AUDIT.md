# PhotonShare — Architecture and Data Flow Audit

**Audit Date:** 2026-12-29  
**Repository:** `PhotonShare` (Android app + React/TypeScript Web PWA)  
**Backend / Cloud Infrastructure:** **None.** Zero remote servers, zero analytics SDKs, zero crash reporters, zero ad SDKs, zero user accounts.

---

## 1. Component Architecture

| Layer | Implementation Files | Purpose |
|---|---|---|
| **Android UI** | `android/app/src/main/java/app/photonshare/ui/MainActivity.kt`, `UiKit.kt`, `RadarView.kt`, 18 `screen_*.xml`, 13 `item_*.xml` | Event-driven flows for Turbo (Radar / WebRTC fallback) and Optical (RaptorQ QR) |
| **Android Turbo Transport** | `RadarLinkManager.kt`, `BleRadarHelper.kt`, `LocalLinkManager.kt`, `WifiJoiner.kt`, `TurboTcpTransport.kt`, `TurboWebRtcTransport.kt`, `AdaptiveTransferController.kt`, `MultiStreamTurbo.kt`, `TurboBenchmark.kt` | Offline Wi-Fi Direct DNS-SD Radar (`_photonshare._tcp`), optional BLE advertising/scan boost, `LocalOnlyHotspot` fallback, adaptive pipelined TCP (1–3 lanes), and local WebRTC (`iceServers = emptyList()`) |
| **Android Optical Engine** | `optical/OpticalQrEngine.kt`, `engine/RaptorQCodec.kt`, `engine/CompressionEngine.kt` | Animated QR RaptorQ fountain encoding/decoding with CameraX + ZXing-C++ |
| **Android Protocol & Crypto** | `protocol/ProtocolConstants.kt`, `ProtocolCrypto.kt`, `ProtocolPackets.kt`, `TransferManifest.kt`, `FilenameSanitizer.kt`, `Crc32c.kt`, `TransferStateMachine.kt` | Shared `PTF1`/`PSH1` v1 binary protocol, ECDH P-256, HKDF-SHA256, Argon2id, AES-256-GCM, SHA-256 |
| **Android Storage & Service** | `data/PhotonShareDatabase.kt` (Room), `engine/StorageHelper.kt`, `engine/AppPrefs.kt`, `engine/StructuredLogger.kt`, `service/TransferForegroundService.kt` | App-private temp sessions, `MediaStore.Downloads` verified output, foreground `WakeLock` + `WifiLock`, in-memory ring-buffer logs |
| **Web PWA** | `web/src/components/OpticalFlow.tsx`, `TurboFlow.tsx`, `HistorySettings.tsx`, `web/src/engine/*`, `web/src/protocol/*`, `web/src/workers/*` | Offline-cached React PWA (`vite-plugin-pwa`, 85 precached entries, local WASM for RaptorQ/zstd/ZXing), OPFS/IndexedDB storage, WebRTC DataChannel (`iceServers: []`) |

---

## 2. Data Flows (Every Case Where Data Leaves a Device)

| Mechanism | What Leaves the Device | Transport & Security | External Servers? |
|---|---|---|---|
| **Wi-Fi Direct DNS-SD Radar** (Android Receiver → Sender) | Device model label (`n`), protocol version (`v`), port (`p`), 5 GHz flag (`b5`) | Local radio broadcast (`_photonshare._tcp`) only while Radar screen is open | **None** |
| **Optional BLE Radar Boost** (Android Receiver → Sender) | Service UUID `0000F07A-5053-4831-8000-00805F9B34FB`, magic `'P','S'`, version `1`, 5 GHz flag, truncated UTF-8 display name (`<= 22 B`) | Unencrypted local BLE advertisement (only while Radar is open; **no keys, passphrases, Transfer IDs, or filenames**) | **None** |
| **Turbo Pairing (Android ↔ Android Radar)** | Ephemeral ECDH P-256 public key (65 B), random 128-bit Transfer ID, receiver 128-bit nonce, device model name, feature flags | Local Wi-Fi Direct WPA2 group (`SecureRandom` 16-char PSK); mutual **6-digit SAS** confirmation required before metadata/files | **None** |
| **Turbo Pairing (Web / Android ↔ Web)** | SDP offer/answer (local ICE candidates only, `iceServers: []`), ephemeral ECDH P-256 key, QR secret | Exchanged visually via QR codes (user-controlled) | **None** |
| **Turbo Bulk Transfer** | Encrypted manifest (names, MIME, sizes, hashes) + encrypted file chunks + `CTRL:` buffer telemetry + `"HB"` keepalives | `AES-256-GCM` with HKDF-SHA256 key & disjoint directional nonces (`S2R1`/`R2S1`/`L1S2`/`L2S2`) | **None** |
| **Optical Transfer** | Encrypted manifest fragments + RaptorQ encoding symbols (`PSH1`) + optional reverse completion QR | Visual screen-to-camera; mandatory passphrase → Argon2id (64 MiB, 2 iter) → HKDF-SHA256 → `AES-256-GCM` | **None** |
| **Web PWA First Load** | Static HTML/JS/CSS/WASM/fonts downloaded from host | HTTPS static hosting; cached locally in Service Worker afterward | Static host only (no API calls) |

**Never transmitted off-device:** Analytics, telemetry, advertising IDs, crash reports, contacts, GPS coordinates, or file contents to any developer server or third party.

---

## 3. Permissions Inventory

### Android (`android/app/src/main/AndroidManifest.xml`)
- `CAMERA` — Optical QR scanning and WebRTC/fallback QR pairing (`required="false"`).
- `NEARBY_WIFI_DEVICES` (`usesPermissionFlags="neverForLocation"`, API 33+) — Wi-Fi Direct Radar & `LocalOnlyHotspot` without inferring physical location.
- `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION` (`maxSdkVersion="32"`) — Required by Android OS ≤ 12 for Wi-Fi Direct discovery APIs; not used by PhotonShare to read GPS location.
- `BLUETOOTH_ADVERTISE`, `BLUETOOTH_SCAN` (`usesPermissionFlags="neverForLocation"`, API 31+) — Optional BLE Radar boost; `BLUETOOTH`/`BLUETOOTH_ADMIN` (`maxSdkVersion="30"`). App works fully if denied.
- `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `CHANGE_NETWORK_STATE` — Required by Android OS to open local TCP/WebRTC peer sockets (no remote servers contacted).
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS`, `WAKE_LOCK` — Keep active transfers alive with persistent notification and `WifiLock`.

### Release & Backup Controls Verified
- `android:allowBackup="false"` — prevents automatic cloud backup of temp sessions/history.
- `android:usesCleartextTraffic="false"` — blocks accidental plaintext HTTP traffic.
- Only `MainActivity` is `exported="true"` (launcher + `ACTION_SEND`/`SEND_MULTIPLE` share sheet); `TransferForegroundService` and `FileProvider` are `exported="false"`.
- No Google Analytics, Firebase, Sentry, Crashlytics, AdMob, or remote SDKs present in `android/app/build.gradle.kts` or `web/package.json`.

---

## 4. Storage & Retention
- **Android temp sessions:** App-private `filesDir/sessions/<safeTid>/` (`turbo.part`, `seg_*.bin`, `tx_*.bin`), deleted upon verified completion or explicit user cancellation.
- **Android verified outputs:** Saved to `MediaStore.Downloads/PhotonShare` (or app-private `received/` fallback on API 26–28) **only after SHA-256 verification matches**.
- **Android Room DB:** Unfinished session metadata & transfer history (default retention configurable `1–30` days in Settings; default `7` days; no file contents stored).
- **Android logs:** `StructuredLogger` keeps a local in-memory ring buffer of structured events without file contents, passphrases, or keys; copied only when the user taps `Copy logs`.
- **Web storage:** OPFS / IndexedDB isolated by Transfer ID (user can delete partial transfers in app or clear browser site data).
