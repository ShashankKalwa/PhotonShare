# PhotonShare — Application Security Audit

**Audit Date:** 2026-12-29  
**Scope:** Android (`app.photonshare`), Web PWA (`photonshare-web`), shared `PTF1`/`PSH1` v1 protocol  
**Test Verification:** `ProtocolVectorsTest` **13/13 passed**, `TurboAdaptiveEngineTest` **10/10 passed**, `app-debug.apk` SHA-256 `446F51408AB84412918BF190F38BAB48829890FC8D73836AFA80F270A2EC5138` (installed on `ZA222MSTTZ`).

## 1. Findings Fixed During Audit

| ID | Severity | Issue | Evidence | Fix | Verification |
|---|---|---|---|---|---|
| `SEC-01` | **HIGH (P0)** | Low-entropy Wi-Fi Direct group passphrase (`System.nanoTime().takeLast(8)`) & non-crypto random SSID suffix | `RadarLinkManager.kt` | Replaced with `java.security.SecureRandom` (`16`-char alphanumeric PSK, ~95 bits, + 4-char SSID suffix) | Compiled & installed in debug build |
| `SEC-02` | **HIGH (P0)** | Multi-stream lane acceptor lacked duplicate `laneIdx` check (potential cross-lane replay on reused `L1S2`), pre-auth timeout, and bounded auth retries; inserted sockets into pool pre-auth | `MainActivity.kt` `startExtraLaneAcceptor` | Enforced `usedLaneIndices` uniqueness, `4 s` pre-auth timeout, max `8` accept attempts, post-auth pool insertion, `AtomicInteger` lane count, safe `try/catch` | Compiled & installed in debug build |
| `SEC-03` | **MEDIUM (P1)** | Extra multi-stream data lanes skipped receiver queue high-water backpressure check | `MainActivity.kt` | Added `sendCtrlTelemetry(force = true)` when `queuedBytes > 75%` | Compiled & installed |
| `SEC-04` | **MEDIUM (P1)** | Radar handshake defaulted missing `"v"` to `1` (fail-open), lacked server handshake timeout, and skipped `16`-byte nonce/TID size checks | `MainActivity.kt` | Fail-closed `optInt("v", -1)`, `10 s` server handshake timeout, `require(tid/rNonce == 16)` | Compiled & installed |
| `SEC-05` | **MEDIUM (P1)** | `RangeWatermark.record(start, length)` did not guard against `Long` overflow / negative start | `MultiStreamTurbo.kt` | Added checked bounds guard | Unit tested in `TurboAdaptiveEngineTest` |
| `SEC-06` | **LOW (P2)** | Argon2id passphrase UTF-8 bytes & raw KDF output remained in JVM heap until GC | `ProtocolCrypto.kt` | Zeroized inside `finally` block | `ProtocolVectorsTest` 13/13 passed |

## 2. Verified Security Controls
- **Encryption:** AES-256-GCM (128-bit tag) with HKDF-SHA256 domain-separated keys & disjoint directional nonces (`S2R1`/`R2S1`/`L1S2`/`L2S2`) on Turbo; mandatory Argon2id (`64 MiB`, `2 iter`) → HKDF-SHA256 → AES-256-GCM on Optical (no unencrypted Optical path).
- **Pairing / MITM:** Mutual **6-digit SAS** confirmation gate before `MANIFEST` or `DATA` on Turbo (Radar & WebRTC).
- **File Security:** `FilenameSanitizer` blocks traversal (`..`, `/`, `\`), control/bidi chars, and reserved Windows names; zstd decompression bomb caps (`32 MiB` encoded / `64 MiB` plain on Android); atomic `MediaStore` `IS_PENDING = 1` / `.tmp` staging verified by SHA-256 before finalizing; **never auto-opens** received files.
- **Platform Hardening:** `android:allowBackup="false"`, `android:usesCleartextTraffic="false"`, `TransferForegroundService` & `FileProvider` `exported="false"`, Web `CSP`/`COOP`/`COEP` headers in `web/public/_headers` & `web/scripts/serve-https.mjs`.

## 3. Open Items Before Public Launch
- **Rebuild & runtime-test R8 release APK/AAB** (`19:08–19:09` unsigned build predates `SEC-01`–`SEC-06`) (**P1**).
- **No external penetration test / MASVS audit** performed yet (**P2** before commercial scale).
- **Minor privacy trade-off noted:** `Build.MODEL` is visible to nearby Wi-Fi Direct / BLE scanners *only* while Radar screen is active (user can disable BLE boost in Settings).
- **Note on `WifiP2pConfig` fallback on Android 10+:** On devices rejecting 5 GHz config, `createGroup` falls back to OS-managed random WPA2 passphrase; app-layer ECDH + AES-256-GCM + 6-digit SAS remains mandatory.
