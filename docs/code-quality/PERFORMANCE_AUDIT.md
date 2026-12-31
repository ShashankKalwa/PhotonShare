# PhotonShare — Performance Audit

**Audit Date:** 2026-12-29

## 1. Major Optimizations Already Implemented & Verified in Code
| Area | Improvement | File |
|---|---|---|
| **Turbo TCP Transport** | `2 MiB` `SO_SNDBUF`/`SO_RCVBUF`, `512 KiB` buffered streams, reusable thread-local `AES/GCM/NoPadding` `Cipher`, direct header encoding, batched flushing (`512 KiB–4 MiB`) | `TurboTcpTransport.kt` |
| **Sender Disk & Crypto Pipeline** | Decoupled 3-stage pipeline with `ByteBufferPool` (`1 MiB × 14`), `512 KiB` `BufferedInputStream`, small-file coalescing into pooled buffers, bounded parallel metadata/SHA-256 prep (`Semaphore(4)`) | `MainActivity.kt`, `AdaptiveTransferController.kt` |
| **Receiver Disk I/O** | Eliminated per-chunk `RandomAccessFile` open/close syscalls via single persistent `TurboStreamWriter` (`FileChannel`), optional `setLength` preallocation, positional `writeAt()` for multi-stream stripes, incremental SHA-256 on single uncompressed files | `StorageHelper.kt` |
| **Multi-Stream Parallel TCP** | Up to `3` parallel authenticated lanes (`4 MiB` stripes) for transfers ≥ `32 MiB`, merged via `RangeWatermark` | `MultiStreamTurbo.kt`, `MainActivity.kt` |
| **Adaptive Buffer & Thermal Control** | SMUFF-inspired AIMD windowing from `CTRL:` receiver feedback + `PowerManager.currentThermalStatus` throttling guard + UI throttled to ~`5 Hz` (`200 ms`) | `AdaptiveTransferController.kt`, `MainActivity.kt` |
| **Radio Power Management** | `WifiLock` (`WIFI_MODE_FULL_LOW_LATENCY` / `WIFI_MODE_FULL_HIGH_PERF`) + `PARTIAL_WAKE_LOCK` in foreground service | `TransferForegroundService.kt` |
| **Optical QR Scanning** | CameraX `ImageAnalysis` raised from `640×480` default to `1440×1080` (~5× pixels), `tryRotate = true`, `tryDownscale = true`, manifest interleaved every 10 frames | `MainActivity.kt`, `OpticalQrEngine.kt` |
| **Zero-Alloc Radar Rendering** | Preallocated `Paint`/`Matrix`/`Shader`, animator stopped cleanly in `onDetachedFromWindow()`, respects system reduced-motion | `RadarView.kt` |

## 2. Measured vs Pending Benchmarks
- **Software codec benchmarks (Node v24.19.0):** `CRC-32C` `133.6 MB/s`, `SHA-256` `196.2 MB/s`, `RaptorQ WASM` `1400 B` encode `28.40 MB/s` / decode `14.73 MB/s` (`docs/benchmark-results.json`).
- **Pending real-device measurements:** Two-phone Turbo Radar vs ShareMe MB/s, BLE discovery timing, and on-device **Diagnostics → Run Turbo self-test** on `motorola moto g85 5G` (`ZA222MSTTZ`).
