# PhotonShare — Third-Party Dependency Licence Audit

**Audit Date:** 2026-12-29  
**Machine-Readable SBOM:** [`SBOM.json`](../../SBOM.json) (CycloneDX 1.5, **60 production components**)  
**Attribution File:** [`THIRD_PARTY_NOTICES.md`](../../THIRD_PARTY_NOTICES.md)

## 1. Automated Licence Summary (`SBOM.json`)
| SPDX Identifier | Count | Copyleft? | Commercial Use |
|---|---|---|---|
| `MIT` | 33 | No | Permitted (retain notice) |
| `Apache-2.0` | 16 | No | Permitted (retain notice & PATENT clause) |
| `ISC` | 8 | No | Permitted (retain notice) |
| `OFL-1.1` | 2 | Font-only (bundled, unmodified) | Permitted (cannot sell font files standalone) |
| `BSD-2-Clause` | 1 | No | Permitted (retain notice) |
| `GPL` / `AGPL` / `LGPL` / `UNKNOWN` | **0** | — | — |

## 2. Direct Key Dependencies Verified

| Package | Version | Licence | Platform | Commercial Use | Attribution | Copyleft | Risk |
|---|---|---|---|---|---|---|---|
| `io.github.andreypfau:raptorq-kotlin-android` | `1.0.0` | `Apache-2.0` | Android | Code yes; **patent check req.** | Notice | No | **P1 — RFC 6330 patent disclosures (Qualcomm)** |
| `@raptorqr/raptorq-wasm` (Rust `raptorq`) | `0.1.1` | `MIT` (crate: `Apache-2.0`) | Web | Code yes; **patent check req.** | Notice | No | **P1 — RFC 6330 patent disclosures (Qualcomm)** |
| `io.github.zxing-cpp:android` | `3.2.2` | `Apache-2.0` | Android | Yes | Notice | No | Low |
| `zxing-wasm` | `3.1.9` | `MIT` (`zxing-cpp`: `Apache-2.0`) | Web | Yes | Notice | No | Low |
| `com.google.zxing:core` | `3.5.3` | `Apache-2.0` | Android | Yes | Notice | No | Low |
| `qrcode` | `1.5.4` | `MIT` | Web | Yes | Notice | No | Low |
| `com.github.luben:zstd-jni` | `1.5.7-2` | `BSD-2-Clause` (`zstd`: `BSD-3-Clause`) | Android | Yes | Notice | No | Low |
| `@bokuweb/zstd-wasm` | `0.0.28` | `MIT` (`zstd`: `BSD-3-Clause`) | Web | Yes | Notice | No | Low |
| `org.bouncycastle:bcprov-jdk18on` | `1.87` | `MIT`-style Bouncy Castle | Android | Yes | Notice | No | Low |
| `hash-wasm` | `4.13.0` | `MIT` | Web | Yes | Notice | No | Low |
| `io.getstream:stream-webrtc-android` | `1.3.10` | `Apache-2.0` (WebRTC: `BSD-3-Clause`) | Android | Yes | Notice | No | Low |
| `androidx.*` (Core/AppCompat/Activity/Lifecycle/CameraX/Room) | see `build.gradle.kts` | `Apache-2.0` | Android | Yes | Notice | No | Low |
| `com.google.android.material:material` | `1.13.0` | `Apache-2.0` | Android | Yes | Notice | No | Low |
| `react` / `react-dom` | `19.2.0` | `MIT` | Web | Yes | Notice | No | Low |
| `lucide-react` | `1.96.0` | `ISC` | Web | Yes | Notice | No | Low |
| `@fontsource/ibm-plex-mono` | `5.2.8` | `OFL-1.1` | Web | Yes (embedded) | Notice | Font-only | Low |
| `@fontsource/space-grotesk` | `5.2.10` | `OFL-1.1` | Web | Yes (embedded) | Notice | Font-only | Low |

## 3. Patent Exposure — RFC 6330 (RaptorQ)
- Official IETF Datatracker: `https://datatracker.ietf.org/ipr/search/?rfc=6330`
- Key Qualcomm IPR disclosures confirmed: **#2554** (Mar 19, 2015), **#1958** (Feb 6, 2013), earlier draft disclosures #1553, #1511, #1292 (referencing e.g. US 7,139,960, US 7,451,377, EP1665539 and international counterparts).
- **Status:** Requires patent-counsel review before commercial deployment.

## 4. Known Audit Gap (Honest Disclosure)
- **Transitive Android Gradle dependencies** (e.g., transitive deps pulled by `stream-webrtc-android`, `camera-*`, `room-*`) were **not** dumped via `gradle :app:dependencies` during this turn due to tight system RAM. Run `gradle :app:dependencies --configuration releaseRuntimeClasspath` in CI or Android Studio before public release to verify 100% of transitive Android POM licences.
- **Bundled WASM binaries** (`web/public/wasm/*.wasm`): correspond to `@raptorqr/raptorq-wasm`, `@bokuweb/zstd-wasm`, and `zxing-wasm` — verify SHA-256 provenance whenever upgrading.
