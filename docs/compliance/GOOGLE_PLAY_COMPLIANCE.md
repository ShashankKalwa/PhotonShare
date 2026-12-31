# PhotonShare — Google Play Compliance & Data Safety Worksheet

**Audit Date:** 2026-12-29  
**Package ID:** `app.photonshare`  
**Version:** `1.0.0` (`versionCode = 1`)  
**Disclaimer:** Preparation worksheet only. No declarations have been submitted in Google Play Console.

---

## 1. Platform & Technical Compliance

| Requirement | PhotonShare Status | Evidence / Action |
|---|---|---|
| **Target API (2026 Play Mandate: API 36 / Android 16)** | **PASS** | `targetSdk = 36` (`compileSdk = 37`) in `android/app/build.gradle.kts` |
| **Min SDK** | `26` (Android 8.0) | Covers modern `MediaStore`, `LocalOnlyHotspot`, `NotificationChannel` |
| **64-bit Support** | **PASS (verify AARs)** | Release AAB built cleanly (`26.9 MB`); verify `arm64-v8a` & `x86_64` ABIs before upload |
| **Signed Release App Bundle (.aab)** | **ACTION REQUIRED (P1)** | Only unsigned AAB built so far; create private `.jks` keystore and configure `android/keystore.properties` |
| **Rebuilt R8 Release After Security Fixes** | **ACTION REQUIRED (P1)** | Earlier R8 AAB (`19:09`) predates the 6 security audit fixes; rebuild and runtime-test on a physical phone |
| **Privacy Policy URL (Play Console + In-App)** | **ACTION REQUIRED (P1)** | Host `legal/PRIVACY_POLICY.md` at a public HTTPS URL and link it in Play Console + app |
| **Account Deletion Requirement** | **N/A (No Accounts)** | PhotonShare has zero user accounts, login, or server profiles |
| **Ads Declaration** | **No Ads** | Zero ad SDKs included |
| **App Access Declaration** | **All functionality available without login** | Offline peer-to-peer |

## 2. Foreground Service & Special Permission Declarations (Play Console)
- **`FOREGROUND_SERVICE_CONNECTED_DEVICE`:** Justified for active local Wi-Fi Direct / `LocalOnlyHotspot` / WebRTC Turbo peer-to-peer transfers (user-initiated, persistent visible notification, stops immediately when transfer finishes/cancels).
- **`FOREGROUND_SERVICE_DATA_SYNC`:** Justified for active Optical QR transfer processing (user-initiated, persistent notification). *Note: Google Play scrutinizes `dataSync` heavily on Android 14+/15+ — verify during review that Optical qualifies or document clearly why the foreground notification prevents OS suspension during active screen-to-camera streaming.*
- **`NEARBY_WIFI_DEVICES` (`neverForLocation`) & `BLUETOOTH_SCAN`/`BLUETOOTH_ADVERTISE` (`neverForLocation`):** Used strictly for local device discovery & peer-to-peer file transfer; never for location tracking.
- **`ACCESS_FINE_LOCATION` (`maxSdkVersion="32"`):** Legacy OS requirement for Wi-Fi Direct discovery on Android 8–12 only.
- **`CAMERA`:** Optical QR scanning and fallback/WebRTC pairing QR scanning only (runtime prompt).
- **No `MANAGE_EXTERNAL_STORAGE` / `READ_EXTERNAL_STORAGE`:** Uses Android system file picker (`SAF`) + `MediaStore.Downloads` — fully compliant with Scoped Storage policy!

## 3. Data Safety Form Worksheet (Based Strictly on Actual Code)
- **Does your app collect or share any of the required user data types?** → **No** *(files & metadata are processed locally on device or transmitted directly peer-to-peer via encrypted local link; zero data is sent to developer servers or third-party SDKs — verify Google Play's exact FAQ wording on "ephemeral peer-to-peer transmission" before submitting).*
- **Is all user data encrypted in transit?** → **Yes** (AES-256-GCM on both Turbo and Optical modes).
- **Do you provide a way for users to request data deletion?** → **N/A** (no server-stored data; users delete local files/history directly inside app or uninstall).
- **Independent security review badge?** → **No** (do not claim until a third-party MASVS audit is actually completed).

## 4. Play Store Naming / Impersonation Warning
- **FLAG (P1):** Existing app **`Photon - file share (FOSS)`** (`com.abhiandroid.photon`) is live on Google Play. Ensure your final app name, icon, and listing do not trigger confusion or Google Play's *Impersonation / Deceptive Behavior* policies — review with an IP lawyer (see `TRADEMARK_CLEARANCE_RESEARCH.md`).
