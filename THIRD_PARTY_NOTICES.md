# PhotonShare — Third-Party Software Notices & Patent Disclosures

This notice documents the open-source dependencies bundled with PhotonShare (Android and Web) for attribution compliance under Apache-2.0, MIT, BSD-2-Clause, BSD-3-Clause, Bouncy Castle, ISC, and SIL OFL licences.

> **Disclaimer:** This document is provided for engineering compliance and transparency only and is **not legal advice**. Before commercial distribution or app-store publication, consult qualified legal counsel regarding patent disclosures, privacy compliance, and trademark clearance.

## Android Dependencies
| Library | Version | Licence |
|---|---|---|
| AndroidX Core / AppCompat / Activity / Lifecycle / CameraX / Room | see `android/app/build.gradle.kts` | Apache-2.0 |
| Google Material Components (`com.google.android.material:material`) | `1.13.0` | Apache-2.0 |
| Kotlin Coroutines (`kotlinx-coroutines-android`) | `1.10.2` | Apache-2.0 |
| ZXing-C++ Android (`io.github.zxing-cpp:android`) | `3.2.2` | Apache-2.0 |
| ZXing Core (`com.google.zxing:core`) | `3.5.3` | Apache-2.0 |
| RaptorQ Kotlin (`io.github.andreypfau:raptorq-kotlin-android`) | `1.0.0` | Apache-2.0 |
| Zstandard JNI (`com.github.luben:zstd-jni`) | `1.5.7-2` | BSD-2-Clause (`zstd`: BSD-3-Clause) |
| Bouncy Castle (`org.bouncycastle:bcprov-jdk18on`) | `1.87` | Bouncy Castle Licence (MIT-style) |
| Stream WebRTC Android (`io.getstream:stream-webrtc-android`) | `1.3.10` | Apache-2.0 (underlying WebRTC: BSD-3-Clause) |

## Web PWA Dependencies
| Library | Version | Licence |
|---|---|---|
| React / React DOM | `19.2.x` | MIT |
| `@raptorqr/raptorq-wasm` (Rust `raptorq` crate) | `0.1.1` | MIT (upstream crate: Apache-2.0) |
| `zxing-wasm` | `3.1.9` | MIT (`zxing-cpp`: Apache-2.0) |
| `@bokuweb/zstd-wasm` | `0.0.28` | MIT (`zstd`: BSD-3-Clause) |
| `hash-wasm` | `4.13.0` | MIT |
| `qrcode` | `1.5.4` | MIT |
| `lucide-react` | `1.96.0` | ISC |
| `@fontsource/ibm-plex-mono`, `@fontsource/space-grotesk` | `5.2.x` | SIL Open Font License 1.1 |

No GPL, LGPL, or AGPL libraries are bundled in PhotonShare.

## Patent Disclosure — RFC 6330 (RaptorQ)
Open-source licences grant rights only under the contributors' copyright and patent claims. The underlying **RaptorQ (IETF RFC 6330)** forward-error-correction standard used in **Optical mode** has published IPR/patent disclosures filed with the IETF (including disclosures by Qualcomm Incorporated).
- Before **commercial distribution**, selling the app, or monetizing Optical mode, review the current IETF IPR registry for RFC 6330 (`https://datatracker.ietf.org/ipr/search/?rfc=6330`) and obtain advice from a patent attorney.
- **Note:** If you need a zero-RFC-6330-patent alternative later, Optical mode's framing layer (`PSH1`) can swap in a classic Reed-Solomon or LT/Luby-Transform fountain code (subject to independent legal review).

## Privacy & Regulatory Checklist (Before Store Publishing)
- Publish a concise **Privacy Policy** URL (required by Google Play even for offline apps declaring `CAMERA`, `NEARBY_WIFI_DEVICES`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_SCAN`).
- Complete the **Google Play Data Safety** form accurately: PhotonShare has no backend servers, no analytics, no ads, and transmits files strictly peer-to-peer locally.
- **Export / encryption declarations:** AES-256-GCM and ECDH P-256 are standard mass-market/OS cryptography; verify applicable app-store encryption export questions for your country/target regions.
- **Trademark clearance:** Run a trademark check for `"PhotonShare"` in your target markets before commercial launch (this repository contains no Xiaomi/ShareMe trademarks or assets).
