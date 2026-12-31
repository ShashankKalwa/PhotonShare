# PhotonShare — Codebase Inventory

**Audit Date:** 2026-12-29  
**Source Files Inspected:** **29** Android Kotlin files, **32** Android XML layouts, **34** Web TypeScript/JS/CSS/HTML files

## 1. Android (`android/app/src/main/java/app/photonshare/`)
| File | Lines | Responsibility |
|---|---|---|
| `ui/MainActivity.kt` | ~4,270 | Entry activity, event-driven state routing, Turbo/Optical flows, offline legal dialog |
| `turbo/RadarLinkManager.kt` | 606 | Wi-Fi Direct DNS-SD discovery (`_photonshare._tcp`), 5 GHz-preferred Group Owner, `SecureRandom` PSK, link PHY metrics |
| `engine/StorageHelper.kt` | 538 | `StatFs` check, app-private temp storage, `TurboStreamWriter` (`FileChannel` + `writeAt`), `MediaStore` verification |
| `turbo/BleRadarHelper.kt` | 375 | Optional BLE Radar boost (`BleRadarPayload` codec + advertise/scan) |
| `ui/UiKit.kt` | 323 | Programmatic Material 3 view builders |
| `turbo/TurboTcpTransport.kt` | 316 | Tuned TCP transport (`2 MiB` buffers, reusable AES-GCM `Cipher`, batched flush, extra lane accept) |
| `protocol/ProtocolPackets.kt` | 244 | `PSH1`/`PTF1` binary codec & AAD builders |
| `protocol/TransferManifest.kt` | 237 | Bundle manifest JSON parser/validator + Argon2id limits |
| `turbo/TurboWebRtcTransport.kt` | 234 | Local WebRTC DataChannel (`iceServers = emptyList()`) |
| `protocol/ProtocolCrypto.kt` | 217 | ECDH P-256, HKDF-SHA256, Argon2id (zeroized), AES-256-GCM |
| `turbo/AdaptiveTransferController.kt` | 202 | SMUFF-inspired AIMD window/chunk/thermal controller + `ByteBufferPool` |
| `ui/RadarView.kt` | 168 | Reduced-motion-safe Radar canvas |
| `service/TransferForegroundService.kt` | 167 | Foreground notification + `WakeLock` + `WifiLock` |
| `turbo/LocalLinkManager.kt` | ~110 | `LocalOnlyHotspot` QR fallback + private IPv4 discovery *(cleaned!)* |
| `optical/OpticalQrEngine.kt` | 165 | ZXing-C++ CameraX analyzer + bitmap QR encoder |
| `turbo/TurboBenchmark.kt` | 148 | On-device 12 MB disk / AES-GCM / loopback self-test |
| `engine/AppPrefs.kt` | 126 | Local `SharedPreferences` (presets, retention, theme, BLE toggle) |
| `turbo/MultiStreamTurbo.kt` | 112 | `4 MiB` stripe scheduler, disjoint nonce tags, overflow-guarded `RangeWatermark` |
| `protocol/ProtocolConstants.kt` | 110 | Shared v1 constants, limits, Optical presets, error codes |
| `data/PhotonShareDatabase.kt` | 105 | Room DB for resumable sessions & history |
| `protocol/TransferStateMachine.kt` | 101 | Formal transfer state transitions |
| `engine/RaptorQCodec.kt` | 98 | RFC 6330 RaptorQ bridge (with `raptorq-kotlin:1.0.0` slice workaround) |
| `engine/AimdController.kt` | 83 | Optical AIMD adaptation helper (mirrors Web `adaptation.ts`) |
| `turbo/WifiJoiner.kt` | 79 | Android 10+ `WifiNetworkSpecifier` joiner |
| `engine/StructuredLogger.kt` | 53 | In-memory privacy-safe diagnostic ring buffer |
| `engine/CompressionEngine.kt` | 53 | zstd compression helper |
| `protocol/FilenameSanitizer.kt` | 45 | Path-traversal / bidi / Windows reserved-name sanitizer |
| `PhotonShareApp.kt` | 33 | Application entry point (theme + Room DB init) |
| `protocol/Crc32c.kt` | 29 | Castagnoli CRC-32C |

## 2. Web PWA (`web/src/`)
- **Components:** `OpticalFlow.tsx` (1,627), `TurboFlow.tsx` (1,190), `HistorySettings.tsx` (812), `App.tsx` (491)
- **Engine:** `bundle.ts` (449), `webrtcTurbo.ts` (335), `storage.ts` (259), `qrEngine.ts` (153), `capabilities.ts` (127), `benchmark.ts` (124), `adaptation.ts` (107), `settings.ts` (91), `compression.ts` (91), `raptorq.ts` (89), `logger.ts` (64), `qrDecode.worker.ts` (47)
- **Protocol:** `packets.ts` (285), `manifest.ts` (247), `crypto.ts` (173), `constants.ts` (148), `bytes.ts` (135), `stateMachine.ts` (79), `filename.ts` (59), `crc32c.ts` (18)
- **Tests:** `protocolVectors.test.ts` (192), `raptorqAndEngine.test.ts` (243)

## 3. Preserved Non-Directly-Imported Items (Intentionally Kept!)
- `activity_main.xml` — inflated via ViewBinding (`ActivityMainBinding`)
- `item_*.xml` (13 files) — reusable XML layout templates preserved alongside programmatic `UiKit.kt` (shrunk automatically in release builds by `isShrinkResources = true`)
- `AimdController.kt` — Optical AIMD parity module matching Web `adaptation.ts`
