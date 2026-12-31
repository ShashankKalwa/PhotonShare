# PhotonShare — RFC 6330 / RaptorQ IPR & Patent Review Brief

**Research Date:** 2026-12-30  
**Scope:** Optical mode FEC libraries — `io.github.andreypfau:raptorq-kotlin-android:1.0.0` (Apache-2.0) and `@raptorqr/raptorq-wasm:0.1.1` (MIT; Rust `raptorq` crate Apache-2.0)  
**Disclaimer:** **Technical research brief only — NOT legal advice or a Freedom-to-Operate (FTO) opinion.** Have a qualified patent attorney review this before commercial release.

---

## 1. Official IETF IPR Disclosures (Qualcomm Incorporated)
Source: `https://datatracker.ietf.org/ipr/search/?rfc=6330`

Qualcomm acquired **Digital Fountain** (original Raptor/RaptorQ inventor) in 2009 and submitted successive IPR disclosures for RFC 6330:
- **IPR #2554** (Mar 19, 2015) — *latest update statement*
- **IPR #1958** (Feb 6, 2013) — prior RFC 6330 statement
- Draft-stage disclosures: **#1553** (May 2011), **#1511** (Mar 2011), **#1292** (Mar 2010)

### Summary of Qualcomm's Two-Track Terms in IPR #2554
1. **Non-WWAN implementations** *(do NOT implement a wireless wide-area standard like UMTS/LTE/5G)*:
   - Qualcomm declares a **royalty-free patent non-assertion** for the portion of the product that **fully implements RFC 6330**.
   - **Defensive termination:** Qualcomm may still assert patents (including past royalties) if the implementer initiates patent litigation against Qualcomm or its affiliates.
2. **WWAN implementations** *(devices implementing UMTS/LTE/5G, e.g. smartphones)*:
   - Licensed under Qualcomm's established terms for those devices with **no incremental royalty rate** above the existing standard cellular-device rate.

---

## 2. Key Patent Expiry & Nuance Findings (as of Dec 2026)

| Patent | Priority / Filing | Standard 20-Yr Term | Status |
|---|---|---|---|
| **US 7,139,960** | Oct 6, 2003 (prov.) / Oct 6, 2004 (non-prov.) | ~Oct 2024 | **Baseline term expired** *(verify PTAs/terminal disclaimers)* |
| **US 7,451,377** | Continuation of US 7,139,960 | ~Oct 2024 | **Baseline term expired** *(verify family status)* |
| **EP 1665539** | Same Oct 2003 priority chain | ~2024 | **Baseline term expired** *(verify national validations)* |
| **Later continuations / CIPs / improvements** (e.g. `US20090158114`, `US20110299629`, and international filings) | 2009–2011+ | **Late 2020s – early 2030s** | **Potentially still active — counsel must verify in India, US, EU, UK** |

### Specific Risks for PhotonShare's Legal Counsel to Check
1. **"Fully implements RFC 6330" clause:** PhotonShare wraps third-party open-source libraries (`raptorq-kotlin` / Rust `raptorq`). Counsel should verify whether our library behavior and subset usage satisfy *"fully implements"* under IPR #2554 (partial implementations fall outside the non-assertion covenant).
2. **App vs cellular handset:** PhotonShare is a standalone offline app installed on Android phones (which have LTE/5G modems) and Web browsers. Counsel should confirm whether PhotonShare itself benefits from the non-WWAN royalty-free non-assertion or falls under the WWAN track.
3. **Code licence ≠ patent licence:** Apache-2.0 (`raptorq-kotlin`) and MIT (`@raptorqr/raptorq-wasm`) cover *contributor* copyright/patents only — they do **not** grant licences under third-party (Qualcomm) patents.
4. **India Software Patentability Check:** Section 3(k) of the Indian Patents Act, 1970 restricts mathematical methods / computer programs *per se*, though technical-effect claims exist — counsel should verify any active Indian counterparts specifically.

---

## 3. Practical Commercial Options
| Option | Effort | Legal Risk Profile | Trade-off |
|---|---|---|---|
| **A. Keep RaptorQ (after counsel signs off on IPR #2554 + active family check)** | Zero code change | Depends on counsel opinion & compliance with "fully implements" | Best QR packet-loss recovery efficiency |
| **B. Swap Optical FEC to a simpler alternative (e.g. Luby Transform (LT), Online Codes, or Cauchy Reed-Solomon)** | Medium (swap `RaptorQCodec.kt` + `raptorq.ts` behind existing `PSH1` envelope) | Lower RaptorQ-specific patent exposure *(still requires FTO check)* | Slightly higher overhead (~5–15% extra QRs) vs RaptorQ (~0.2–2%) |
| **C. Contact Qualcomm Licensing (commercial product only)** | Legal/business negotiation | Lowest if licensed | Usually overkill for small/free indie apps |

## 4. Exact Questions to Hand Your Patent Lawyer
1. Do active Qualcomm/Digital Fountain continuations covering RFC 6330 remain in force in **India, EU, UK, and USA** as of Dec 2026?
2. Does an **offline Android/Web app** using `raptorq-kotlin` / Rust `raptorq` qualify for Qualcomm's **IPR #2554 royalty-free non-assertion**?
3. If we want zero RaptorQ-patent exposure before monetizing, which alternative (**Cauchy Reed-Solomon** or **LT codes**) gives the cleanest FTO profile in our target jurisdictions?
