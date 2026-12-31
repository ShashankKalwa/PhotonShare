# PhotonShare — Architecture Review

**Audit Date:** 2026-12-29

## 1. What Is Well Designed
- **Shared cross-platform protocol (`PTF1`/`PSH1` v1)** mirrored cleanly between Kotlin and TypeScript with deterministic shared vectors (`spec/test-vectors.json`).
- **Clean Turbo module separation:** `RadarLinkManager`, `BleRadarHelper`, `LocalLinkManager`, `WifiJoiner`, `TurboTcpTransport`, `TurboWebRtcTransport`, `AdaptiveTransferController`, `MultiStreamTurbo`, and `TurboBenchmark` each own one focused responsibility.
- **Strict privacy & zero-server design:** Zero backend, zero STUN/TURN, zero trackers, mandatory encryption on both modes, clean offline bundled legal docs.
- **Clean TypeScript hygiene:** Zero errors under `tsc --noEmit --noUnusedLocals --noUnusedParameters`.

## 2. Genuine Maintainability Debt (Future Gradual Refactor — Do Not Blindly Rewrite)
| Priority | Item | Evidence | Recommendation |
|---|---|---|---|
| **P2** | God Activity | `MainActivity.kt` is **4,270 lines** | Gradually extract `OpticalController` and `TurboController` helper classes (without changing UI/behavior) when adding major features. |
| **P2** | Large React components | `OpticalFlow.tsx` (1,627 lines), `TurboFlow.tsx` (1,190 lines) | Extract QR stage / scan loop / approval subcomponents if continuing feature expansion. |
| **P3** | Dual UI layer on Android | 18 `screen_*.xml` layouts (inflated) + 13 `item_*.xml` templates + programmatic `UiKit.kt` | Keep for now (zero APK bloat under `isShrinkResources = true`); gradually consolidate `UiKit` calls to inflate `item_*.xml` if designers edit XML directly. |
| **P3** | Android Kotlin/AGP deprecation warnings | `android.builtInKotlin=false`, `android.newDsl=false`, `compileSdk 37` vs AGP `9.0.1` | Plan a dedicated Gradle/AGP upgrade once R8 metadata parser matches Kotlin `2.4.x`. |
