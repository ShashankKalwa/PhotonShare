# PhotonShare — Dependency Cleanup Report

**Audit Date:** 2026-12-29

## 1. Web Dependencies (`web/package.json`)
- **Production dependencies (`10`):** **ALL 10 actively used (`0` removed).**
  - `@bokuweb/zstd-wasm`, `@fontsource/ibm-plex-mono`, `@fontsource/space-grotesk`, `@raptorqr/raptorq-wasm`, `hash-wasm`, `lucide-react`, `qrcode`, `react`, `react-dom`, `zxing-wasm`
- **Dev dependencies (`10`):** **ALL 10 required (`0` removed).**
  - Note: automated text scan flagged `@types/qrcode`, `@types/react`, `@types/react-dom`, `jsdom`, and `typescript` only because type/compiler/test-env packages aren't directly `import`-ed in source files — all 5 are essential to `tsc`, Vitest, and IDE checking.
- **Security vulnerabilities (`npm audit --omit=dev`):** **0 known production CVEs** (`0 info / 0 low / 0 moderate / 0 high / 0 critical`).

## 2. Android Dependencies (`android/app/build.gradle.kts`)
- **Direct runtime dependencies:** Every dependency maps directly to a live feature:
  - AndroidX Core/AppCompat/Activity/Lifecycle/Material/Coroutines — UI & async lifecycle
  - CameraX (`core`, `camera2`, `lifecycle`, `view`) — QR scanning
  - `io.github.zxing-cpp:android` & `com.google.zxing:core` — QR decode/encode
  - Room (`runtime`, `ktx`, `ksp`) — resumable sessions & history
  - `io.github.andreypfau:raptorq-kotlin-android` — Optical RFC 6330 FEC
  - `com.github.luben:zstd-jni` — optional compression
  - `org.bouncycastle:bcprov-jdk18on` — Argon2id KDF
  - `io.getstream:stream-webrtc-android` — Android ↔ Web WebRTC Turbo
- **Transitive Gradle dependency tree:** Automated via `.github/workflows/compliance-and-ci.yml` (`releaseRuntimeClasspath`) for CI inspection.
- **Removed:** **0 dependencies removed** (zero bloat/unused SDKs found; no analytics/ad/crash SDKs exist).
