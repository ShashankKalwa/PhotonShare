# PhotonShare — Privacy Compliance Audit (India)

**Audit Date:** 2026-12-29  
**Primary Jurisdiction:** India  
**Policy Document:** [`legal/PRIVACY_POLICY.md`](../../legal/PRIVACY_POLICY.md)

---

## 1. Applicable Indian Law & Phased Commencement Status

| Instrument | Official Reference | Effective Date(s) | Applicability to PhotonShare |
|---|---|---|---|
| **Digital Personal Data Protection Act, 2023 (DPDP Act)** | Act No. 22 of 2023 (MeitY / India Code) | Phased via DPDP Rules 2025 | **Conditional / Minimal:** Applies to processing of *digital personal data* in India. Because PhotonShare operates **100% offline with zero backend servers**, the developer does **not** receive or process users' files/personal data. Still, clear notice, retention controls, and grievance contact are best practice (and essential if a website/support email receives inquiries or future features add servers). |
| **DPDP Rules, 2025** | Notification **G.S.R. 846(E)**, published **Nov 13, 2025** (`meity.gov.in`) | • **Nov 13, 2025** (*in force*): Rules 1, 2, 17–21 (definitions/admin)<br>• **Nov 13, 2026** (*in force*): Rule 4 (Consent Managers)<br>• **May 13, 2027** (*upcoming*): Rules 3, 5–16, 22–23 (notices, security safeguards, Rule 7 breach notification, Rule 8 retention/erasure, Rule 10 verifiable parental consent, SDF obligations) | Track **May 13, 2027** for full Rules readiness if adding any cloud/support/analytics services or handling children's data. |
| **IT Act, 2000** | Section 43A / Section 72A / Section 70B | In force | Applies to reasonable security practices and breach obligations (if developer handles sensitive personal data or operates covered ICT infrastructure). |
| **CERT-In Directions, 2022** | No. 20(3)/2022-CERT-In, **April 28, 2022** (`cert-in.org.in`) | In force | **6-hour** reporting mandate + **180-day** ICT logs in India + NIC/NPL NTP sync applies to **body corporates, intermediaries, and service providers** operating ICT systems (e.g., if you launch a commercial entity, website, support server, or backend). Pure offline local phone execution creates no developer ICT logs; see `docs/security/INCIDENT_RESPONSE_PLAN.md` for operational readiness. |

---

## 2. Data Inventory (Verified From Source Code)

| Data Category | Collected by Developer? | Stored Locally? | Transmitted? | Where / Purpose | Retention & Deletion |
|---|---|---|---|---|---|
| **File contents** | **No** | Temp while transferring; verified copy in Downloads/OPFS | Peer-to-peer only (encrypted) | Sender ↔ Receiver transfer | Temp deleted on completion/cancel; user controls final files |
| **File names / MIME / sizes / SHA-256** | **No** | Yes (Room DB / IDB for resume & history) | Peer-to-peer only (encrypted manifest) | Resume, approval prompt, integrity verification | Auto-expiry `1–30` days (default `7` days) or manual delete |
| **Device model name (`Build.MODEL`)** | **No** | Not persisted | Local Wi-Fi Direct DNS-SD & optional BLE beacon while Radar is open | Help sender pick the right nearby phone | Broadcast stops immediately on connect/leave/toggle off |
| **Ephemeral ECDH keys, nonces, QR secret** | **No** | RAM only | Peer-to-peer during handshake | Session encryption & 6-digit SAS code | Zeroized/cleared on session teardown |
| **Optical passphrase** | **No** | RAM only | **Never transmitted** (Argon2id locally) | Encrypt/decrypt Optical manifest & segments | Cleared on session teardown |
| **Transfer logs (`StructuredLogger`)** | **No** | In-memory ring buffer only | Only if user explicitly taps `Copy logs` & shares | Local diagnostics (no file contents/keys/passphrases) | Cleared on app exit |
| **IP address (local LAN / `192.168.x.x`)** | **No** | RAM only | Local peer socket / WebRTC ICE only | Establish direct peer link | Discarded when session closes |
| **Accounts / Email / Phone / Contacts / GPS** | **No** | **No** | **No** | Not requested or implemented | N/A |
| **Analytics / Ads / Crash Reporting** | **No** | **No** | **No** | Zero SDKs included | N/A |

## 3. Permission Minimization & Privacy Controls Verified
- `NEARBY_WIFI_DEVICES` uses `android:usesPermissionFlags="neverForLocation"` (API 33+).
- `BLUETOOTH_SCAN` uses `android:usesPermissionFlags="neverForLocation"` (API 31+).
- Optional **BLE Radar boost** can be toggled off anytime in **Settings → Bluetooth LE Radar boost**.
- Users can delete partial transfers and history inside **History / Settings → Temporary files**, or clear app storage / uninstall.
- No consent-tracking database, tracking IDs, or remote analytics exist to opt out of.
- **Note for Android ≤ 12:** OS requires `ACCESS_FINE_LOCATION` for Wi-Fi Direct peer scanning; PhotonShare never queries GPS or stores coordinates.
