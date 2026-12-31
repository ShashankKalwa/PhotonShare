# PhotonShare Privacy Policy

**Effective Date:** `[EFFECTIVE_DATE]`  
**Version:** `1.0`  
**Operator / Data Fiduciary:** `[DEVELOPER_LEGAL_NAME]`  
**Address:** `[REGISTERED_ADDRESS]`  
**Contact / Grievance Email:** `[CONTACT_EMAIL]`  
**Website:** `[WEBSITE_URL]`

---

## 1. Overview
PhotonShare is an **offline, peer-to-peer file transfer application** (Android app and offline-capable Web PWA) with **no backend server, no user accounts, no cloud storage, no ads, and no analytics**. Files move directly between devices you choose.

## 2. What Data We Do **Not** Collect
Based on the PhotonShare `1.0.0` implementation, `[DEVELOPER_LEGAL_NAME]` does **not** collect, receive, sell, or store on any external server:
- Your files, photos, videos, documents, or filenames
- Your Optical mode passphrases or encryption keys
- Accounts, names, emails, phone numbers, contacts, or GPS coordinates
- Advertising identifiers, analytics events, or automatic crash reports

*(Note: If you voluntarily email `[CONTACT_EMAIL]` for support or visit a third-party static web host that serves the Web PWA, standard HTTP server logs or your email content are processed solely to serve the site or respond to you.)*

## 3. Data Processed Locally & Transmitted Peer-to-Peer
| Data | Where Processed | Purpose | Retention |
|---|---|---|---|
| **Selected file contents & metadata** (name, MIME, size, SHA-256) | Locally & peer-to-peer (`AES-256-GCM` for Turbo Radar, WebRTC QR, and Optical; **plain local LAN HTTP** for optional/default PC Browser Link) | Transfer, approval prompt, integrity verification | Temp files deleted on completion/cancel; verified files stay in your chosen Downloads/browser folder until you delete them |
| **Client IP address (Browser Link only)** | Android device RAM while **Browser Link** screen is open | Per-device one-tap **Allow / Block** prompt and rate limiting | Cleared immediately when you close **Browser Link** |
| **Transfer history & unfinished session metadata** | Local Room DB (Android) / IndexedDB & OPFS (Web) | Resume interrupted transfers & show completion reports | Configurable `1–30` days (default `7` days) or manual deletion |
| **Device model name** (`Build.MODEL`) | Local Wi-Fi Direct DNS-SD & optional BLE Radar advertisement while Radar is open | Let the nearby sender identify your phone | Broadcast stops immediately on connect, leaving Radar, or turning off BLE boost |
| **Ephemeral ECDH keys, nonces, QR pairing data & 6-digit code** | Device RAM & peer-to-peer handshake | Authenticate peers and encrypt transfers | Cleared/zeroized when session ends |
| **Optical passphrase** | Device RAM only (**never transmitted**) | Derive AES-256-GCM key via Argon2id locally | Cleared when session ends |
| **Diagnostic logs** | In-memory ring buffer on device | Help you inspect errors locally (no file contents/keys/passphrases) | Cleared on app exit; shared only if you manually tap **Copy logs** |

## 4. Permissions (Android)
- **Camera:** Scan Optical QR codes and pairing/WebRTC QR codes.
- **Nearby Wi-Fi Devices (`neverForLocation`, Android 13+):** Create/discover Wi-Fi Direct Radar or `LocalOnlyHotspot`.
- **Location (`maxSdkVersion="32"`, Android 8–12 only):** Required by older Android versions for Wi-Fi Direct scanning; PhotonShare never reads or stores GPS coordinates.
- **Bluetooth LE (`BLUETOOTH_ADVERTISE` / `BLUETOOTH_SCAN`, `neverForLocation`, optional):** Speeds up cross-OEM Radar discovery. Can be denied or disabled in **Settings → Bluetooth LE Radar boost**.
- **Network / Wi-Fi / Internet:** Required by Android OS for local TCP/WebRTC sockets (no remote servers contacted).
- **Foreground Service / Wake Lock / Notifications:** Keep active transfers running reliably with a visible notification.

## 5. Security
- **Turbo mode (Android ↔ Android Radar & WebRTC QR):** Mandatory ECDH P-256 + 128-bit session secret/nonce → HKDF-SHA256 → AES-256-GCM + mutual 6-digit confirmation code (`SAS`).
- **Turbo mode (PC / Browser Link, default for PCs):** Runs a **temporary inbound local LAN HTTP server** (`ServerSocket`, typically port `8080`, stopped as soon as you leave the screen) accessible only on your shared Wi-Fi/Ethernet router or phone hotspot. Because browsers disable WebCrypto on plain LAN `http://`, **Browser Link does not apply app-layer AES-256-GCM** — it protects access with a one-time 6-character random URL token (constant-time check + rate limiting), **per-device one-tap Allow/Block approval on the phone**, strict `CSP`/`nosniff`/`no-store` headers, filename sanitization, and SHA-256 verification. **Use Browser Link only on trusted Wi-Fi or your phone's hotspot**; use **WebRTC (QR)** or **Optical** for app-layer encryption on untrusted networks.
- **Optical mode:** Mandatory user passphrase → Argon2id (64 MiB) → HKDF-SHA256 → AES-256-GCM.
- **Integrity:** SHA-256 verification before saving; `android:allowBackup="false"` and `android:usesCleartextTraffic="false"` (applies to outbound Android HTTP clients — PhotonShare makes no outbound HTTP calls).
- No software can guarantee absolute security; always verify the 6-digit code matches on both devices (or approve only your own PC's IP in Browser Link) and never transfer sensitive files over untrusted environments.

## 6. Children's Privacy
PhotonShare does not knowingly collect personal data from children online and has no accounts or server storage. Parents/guardians should supervise device-to-device sharing.

## 7. Your Rights & Data Deletion
You control all local data directly on your device: delete partial transfers or history in **History / Settings → Temporary files**, clear app/browser site data, or uninstall the app. Under applicable Indian law (including the Digital Personal Data Protection Act, 2023 and DPDP Rules, 2025 as commenced), and comparable rights in the EU/UK/US where applicable, you may contact `[GRIEVANCE_OFFICER_NAME]` at `[CONTACT_EMAIL]` for any privacy inquiry or request regarding correspondence you have sent to us.

## 8. Policy Updates & Governing Law
Material updates will change the policy version number and effective date and will be viewable inside the app and at `[WEBSITE_URL]`. This policy is governed by the laws of **India** (without limiting non-waivable statutory rights applicable to you).
