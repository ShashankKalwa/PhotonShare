# PhotonShare — Final Compliance Report

**Report Date:** 2026-12-29  
**Primary Jurisdiction:** India · **Future Targets:** EU, UK, USA  
**Application:** PhotonShare `1.0.0` (Android `app.photonshare` + Web PWA `photonshare-web`)

---

## Launch Decision

> **`READY FOR LEGAL REVIEW`** *(NOT "READY TO PUBLISH" or "100% compliant" — substantive technical, licensing, privacy, and documentation work is complete, but explicit human/legal actions and two-phone runtime checks remain.)*

---

## A. Overall Findings & Prioritized Remediation Plan

| ID | Issue | Evidence | Priority | Implementation | Verification | Remaining |
|---|---|---|---|---|---|---|
| `SEC-01` | Low-entropy Wi-Fi Direct PSK (`System.nanoTime()`) | `RadarLinkManager.kt` | **P0** | Replaced with `SecureRandom` 16-char WPA2 PSK (~95 bits) | Debug build + `ZA222MSTTZ` install | Rebuild R8 release |
| `SEC-02` | Multi-stream pre-auth pool add, duplicate lane replay risk, missing auth timeout | `MainActivity.kt` | **P0** | `usedLaneIndices`, `4 s` timeout, bounded `8` attempts, post-auth add, `AtomicInteger` count, `try/catch` | Debug build + install | Two-phone test + R8 release |
| `SEC-03` | Extra lanes bypassed queue high-water backpressure | `MainActivity.kt` | **P1** | Added `sendCtrlTelemetry(force = true)` on >75% fill | Debug build + install | Two-phone stress test |
| `SEC-04` | Fail-open Radar handshake `"v"` & missing `16`-byte nonce/TID checks | `MainActivity.kt` | **P1** | Fail-closed `optInt("v", -1)`, `10 s` server timeout, length checks | Debug build + install | R8 release |
| `SEC-05` | `RangeWatermark.record` missing overflow/negative guard | `MultiStreamTurbo.kt` | **P1** | Added checked bounds guard | `TurboAdaptiveEngineTest` 10/10 | — |
| `SEC-06` | Argon2id passphrase bytes lingering in heap | `ProtocolCrypto.kt` | **P2** | Zeroized inside `finally` | `ProtocolVectorsTest` 13/13 | — |
| `TM-01` | **Real Play Store conflict:** `Photon - file share (FOSS)` (`com.abhiandroid.photon`) | `TRADEMARK_CLEARANCE_RESEARCH.md` | **P1** | Flagged honestly; **no filing made** | Live Play Store & GitHub search | **Official IP India search + lawyer opinion / consider rename** |
| `PAT-01` | **RFC 6330 / RaptorQ patent disclosures** (Qualcomm #2554, #1958, etc.) | `DEPENDENCY_LICENSE_AUDIT.md`, `THIRD_PARTY_NOTICES.md` | **P1 (Commercial)** | Documented transparently; code licences Apache-2.0/MIT | IETF Datatracker search | **Patent-lawyer review before monetization** |
| `LIC-01` | Missing machine-readable SBOM & in-app legal access | Repo root, Android/Web Help | **P1** | Generated CycloneDX 1.5 `SBOM.json` (60 prod components, 0 GPL/AGPL) + offline bundled legal viewers | Verified Web build + asset copy | Dump transitive Gradle POMs in CI |
| `REL-01` | Unsigned R8 release build predates `SEC-01`–`SEC-06` & legal viewer | `android/app/build/outputs/` | **P1** | Release config & ProGuard rules verified | Earlier R8 build passed | Create `.jks` keystore, rebuild signed R8 APK/AAB & test on device |
| `DOC-01` | Unknown legal identity/contact placeholders (`[DEVELOPER_LEGAL_NAME]`, etc.) | `legal/*.md` | **P1** | Clear explicit placeholders kept (never invented) | Manual check | Fill in real details + host Privacy Policy at HTTPS URL |

## B. Legal Readiness Summary
- **Intellectual Property:** Clean third-party media/assets; **P1 trademark conflict** (`Photon - file share`) & **P1 RFC 6330 patent disclosures** escalated; AI-assisted code authorship noted for copyright filing.
- **Privacy (India DPDP Act 2023 & Rules 2025):** Offline P2P design minimizes risk cleanly (`neverForLocation`, `allowBackup="false"`, zero servers/ads/analytics). Track **May 13, 2027** Rules commencement if adding any server/support backend.
- **Software Licensing:** **0 GPL/AGPL/LGPL**, **0 UNKNOWN** in `SBOM.json` (60 prod components: 33 MIT, 16 Apache-2.0, 8 ISC, 2 OFL-1.1, 1 BSD-2-Clause). Transitive Gradle runtime graph still needs one CI dump.
- **Consumer / User Terms:** Complete suite created (`legal/*.md`), no non-waivable statutory rights waived, clear speed disclaimers.
- **Security:** All 6 audit findings fixed; unit tests **23/23 Android** + Web Vitest verified. Two-phone penetration/field testing pending.
- **Google Play Distribution:** `targetSdk = 36` passes 2026 mandate; scoped storage compliant; Data Safety worksheet ready. `dataSync` FGS rationale & Play naming review recommended.
- **International Readiness (EU/UK/US):** Low initial footprint while offline/account-free; export-control crypto questions & EU CRA readiness tracked in `INTERNATIONAL_COMPLIANCE_READINESS.md`.

## C. Mandatory Actions From You (Human Approval Required)
1. Replace all `[PLACEHOLDER]` fields across `legal/*.md` (and re-sync `android/app/src/main/assets/legal/` + `web/public/legal/`).
2. Host `legal/PRIVACY_POLICY.md` at a public HTTPS URL (required for Google Play).
3. Run official **IP India** Class 9/42 trademark search (and consider whether to keep or rename from `"PhotonShare"` given `Photon - file share`).
4. Generate your private release `.jks` keystore, set `android/keystore.properties`, and rebuild + physically test **signed R8 release APK/AAB**.
5. Run real **two-phone field tests** (Turbo Radar, BLE boost, ShareMe comparison, Optical presets, R8 runtime).
6. Submit Play Console Data Safety / App Content declarations yourself and decide whether to file Indian Copyright **Form XIV** (₹500).

## D. Questions for an Indian Technology / IP Lawyer
1. Does **`PhotonShare`** pose an unacceptable likelihood-of-confusion or passing-off risk against **`Photon - file share` (`com.abhiandroid.photon`)** on Google Play and under the Trade Marks Act, 1999?
2. What is the commercial licensing/patent risk of distributing **RFC 6330 RaptorQ** (Optical mode) in India, EU, UK, and USA given Qualcomm's IETF IPR disclosures (#2554 / #1958)? Should we replace RaptorQ with Reed-Solomon or LT codes before monetizing?
3. How should human authorship vs AI-assisted code be declared in **Form XIV** (Copyright Act, 1957 / Rule 70(5))?
4. Do our `legal/*.md` disclaimers, limitation of liability, and grievance officer disclosures satisfy Indian **Consumer Protection Act, 2019**, **DPDP Act 2023 / Rules 2025**, and **IT Act, 2000** (including whether **CERT-In 2022 Directions** apply if we operate only a static HTTPS host)?
5. Are any encryption export filings required for Google Play / Apple App Store distribution outside India?
