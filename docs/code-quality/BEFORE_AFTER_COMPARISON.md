# PhotonShare — Before vs After Comparison

**Date:** 2026-12-29

| Metric | Before Cleanup | After Cleanup |
|---|---|---|
| **Web `tsc --noEmit --noUnusedLocals --noUnusedParameters`** | 0 errors (baseline verified clean) | 0 errors |
| **Web Vitest (`npm test`)** | 15 / 15 passed | 15 / 15 passed *(unchanged Web code)* |
| **Web prod CVEs (`npm audit --omit=dev`)** | 0 vulnerabilities | 0 vulnerabilities |
| **Web prod / dev dependencies** | 10 prod / 10 dev | 10 prod / 10 dev |
| **Android unused Kotlin imports** | 5 unused imports | **0** |
| **Android dead write-only fields** | 2 (`inFlightBytes`, `activeRadarPort`) | **0** |
| **Android superseded dead methods (`LocalLinkManager.kt`)** | 2 (`createWifiDirectGroup`, `connectWifiDirect`) + 2 fields + 3 imports | **0** |
| **Android debug leftovers** | 0 | 0 |
| **Android `ProtocolVectorsTest`** | 13 / 13 passed | **13 / 13 passed** (`0` failures, `0` errors) |
| **Android `TurboAdaptiveEngineTest`** | 10 / 10 passed | **10 / 10 passed** (`0` failures, `0` errors) |
| **Android `app-debug.apk`** | `63,649,514 B` (`20:12:13`, pre-cleanup & pre-Legal viewer) | **`64,791,660 B`** (`61.79 MB`, `20:44:23`, SHA-256 `98C92694235BF4F8B1C9ACD64B9897EDB2E1E31FAB3ED326FD19BC2672EB6EE2` — includes cleanup + offline Legal viewer) |
| **Lines removed cleanly** | — | `~65` dead/unused lines removed across 3 Kotlin files |
