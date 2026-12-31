# PhotonShare — Intellectual Property Ownership Audit

**Audit Date:** 2026-12-29  
**Disclaimer:** This is a technical ownership inventory, not a legal chain-of-title opinion.

---

## 1. Asset & Source Ownership Matrix

| Category | Location | Source / Origin | Ownership / Risk Status |
|---|---|---|---|
| **Original App Source Code (Android & Web)** | `android/app/src/`, `web/src/` | Project repository (AI-assisted development with user direction) | **Review with lawyer:** Copyrightability of AI-generated code varies by jurisdiction (e.g., human authorship requirements in India, US Copyright Office, EU). Document human creative/architectural contributions before filing copyright registration. |
| **Brand Logo SVG & Derived Icons** | `assets/brand/logo.svg`, `web/public/*.png`, `android/app/src/main/res/mipmap-*` | User-supplied SVG prompt definition generated via `scripts/generate-icons.mjs` | **Clear of third-party assets**, but verify originality/human authorship if registering design/copyright or trademark logo mark. |
| **Protocol Spec & Test Vectors** | `docs/protocol.md`, `spec/test-vectors.json`, `spec/generate-vectors.mjs` | Original project work | **Clear of third-party copied specs** (references public IETF RFC 6330, NIST AES-GCM/SHA-256, RFC 9106 Argon2id). |
| **Web Fonts** | `@fontsource/ibm-plex-mono`, `@fontsource/space-grotesk` | NPM packages (SIL OFL 1.1) | **Permitted for commercial bundling** under SIL Open Font License 1.1 (attribution included in `THIRD_PARTY_NOTICES.md`). |
| **UI Icons** | `lucide-react` (`1.96.0`) | NPM package (ISC) | **Permitted for commercial use** with attribution (`THIRD_PARTY_NOTICES.md`). |
| **Third-Party Code & WASM** | `web/public/wasm/*.wasm`, Maven/Gradle artifacts | See `DEPENDENCY_LICENSE_AUDIT.md` & `SBOM.json` | **Permissive licences** (MIT / Apache-2.0 / BSD-2/3 / Bouncy Castle). **No GPL/AGPL/LGPL found** in direct manifests or prod npm lockfile. |
| **RaptorQ Algorithm (RFC 6330)** | Used in Optical mode via `raptorq-kotlin-android` & `@raptorqr/raptorq-wasm` | **IETF RFC 6330** — Qualcomm IPR disclosures (#2554, #1958, etc.) | **P1 COMMERCIAL LEGAL REVIEW REQUIRED.** Open-source code licences do not automatically grant third-party patent licences. See `FINAL_COMPLIANCE_REPORT.md`. |
| **Audio / Stock Photos / Third-Party Illustrations** | None present | N/A | **None bundled.** |

## 2. Contributor & Chain-of-Title Action Items
- Confirm whether any external human contributor, freelancer, or employer owns rights to any portion of the code (employment IP clauses are common in India/US/EU).
- Maintain a signed **Author / Contributor Declaration** for `[DEVELOPER_LEGAL_NAME]` documenting original human architecture, protocol design, edits, and testing.
- Retain records of all open-source notices in `THIRD_PARTY_NOTICES.md` and `SBOM.json`.
