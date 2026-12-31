# PhotonShare — Java-to-Kotlin & Interview Guide

If you already know **Java + Android XML**, you already know ~80% of this codebase. Kotlin compiles to the exact same JVM bytecode and calls the exact same Android SDK classes (`AppCompatActivity`, `ImageView`, `Socket`, `MediaStore`, `Intent`, etc.).

This guide maps **only the Kotlin patterns actually used in PhotonShare** straight to Java equivalents, shows where the **XML UI layouts** live, and gives you clear talking points for interviews or a viva.

---

## 1. Where the XML UI Lives (Open in Android Studio Layout Editor)

All colors, rounded corners, borders, ripples, and typography now live in XML instead of Kotlin code:

| Area | Files | What to edit there |
|---|---|---|
| Colors (light / dark) | `res/values/colors.xml`, `res/values-night/colors.xml` | Exact PhotonShare palette (`#4F35D2`, `#0B1640`, `#22D3EE`, `#FFD166`, `#FFFFFF`) |
| Theme & styles | `res/values/themes.xml`, `res/values/styles.xml` | Material 3 DayNight theme, titles, subtitles, buttons, password field |
| Card / border shapes | `res/drawable/bg_*.xml` | 24dp mode cards, 16dp rows, 12dp inputs, pure-white QR quiet zone, top-bar chip |
| Full screen layouts | `res/layout/activity_main.xml`, `screen_home.xml`, `screen_role.xml`, `screen_files.xml`, `screen_passphrase.xml`, `screen_opt_send.xml`, `screen_camera_scan.xml`, `screen_turbo_target.xml`, `screen_turbo_show_qr.xml`, `screen_sas_confirm.xml`, `screen_transfer_progress.xml`, `screen_outcome.xml`, `screen_history.xml`, `screen_settings.xml`, `screen_optical_settings.xml`, `screen_help.xml`, `screen_diagnostics.xml`, `screen_list_action.xml` | Every app screen is backed by XML — preview directly in Android Studio **Design / Split** view |
| Reusable item XMLs | `res/layout/item_*.xml` (`hero_card_*`, `info_row`, `primary_button`, `secondary_button`, `text_button`, `password_field`, `qr_stage`, `qr_grid_2`, `qr_grid_4`, `progress_bar`, `title`, `subtitle`) | Inflated by `UiKit.kt` for dynamic lists and multi-QR grids |

`UiKit.kt` is now just a thin XML inflater wrapper (similar to calling `LayoutInflater.from(ctx).inflate(R.layout.item_info_row, ...)` in Java).

---

## 2. Java ↔ Kotlin Cheat Sheet (From PhotonShare's Actual Code)

### Variables & Null Safety
| Kotlin | Java equivalent | Meaning |
|---|---|---|
| `val port = 41952` | `final int port = 41952;` | Read-only variable |
| `var paused = false` | `boolean paused = false;` | Mutable variable |
| `var optKeys: OpticalKeys? = null` | `@Nullable OpticalKeys optKeys = null;` | Explicitly allowed to be `null` |
| `optKeys?.segmentKey` | `optKeys != null ? optKeys.getSegmentKey() : null` | Safe call (skips if `null`) |
| `errorText.ifBlank { "Fallback" }` | `errorText.trim().isEmpty() ? "Fallback" : errorText` | Default text when empty |
| `x ?: return` | `if (x == null) return;` | Elvis operator (early return on `null`) |

### Classes, Singletons & Functions
| Kotlin | Java equivalent | Seen in PhotonShare |
|---|---|---|
| `object StorageHelper { ... }` | `public final class StorageHelper { public static ... }` | `StorageHelper.kt`, `ProtocolCrypto.kt`, `AppPrefs.kt`, `UiKit.kt` |
| `data class OpticalPacket(...)` | POJO with `final` fields, constructor, getters, `equals`, `hashCode`, `toString` | `ProtocolPackets.kt`, `TransferManifest.kt` |
| `sealed class DecodeResult<out T>` | `abstract class` / interface with closed `Ok` and `Err` subclasses | `ProtocolPackets.kt` (forces exhaustive `when` handling) |
| `fun formatBytes(b: Long): String` | `String formatBytes(long b)` | `MainActivity.kt` |
| `companion object { const val ... }` | `public static final ...` | `ProtocolConstants.kt`, `TransferManifest.kt` |

### Control Flow & Lambdas
| Kotlin | Java equivalent |
|---|---|
| `when (screen) { Screen.HOME -> renderHome(c) }` | `switch (screen) { case HOME: renderHome(c); break; }` |
| `view.setOnClickListener { navigate(Screen.ROLE) }` | `view.setOnClickListener(v -> navigate(Screen.ROLE));` |
| `if (role == "sender")` | `if (role.equals("sender"))` (`==` in Kotlin checks value equality!) |
| `for (i in 0 until count)` | `for (int i = 0; i < count; i++)` |
| `in 1..4096` | `x >= 1 && x <= 4096` |
| `files.filter { it.verified }.count()` | `files.stream().filter(f -> f.isVerified()).count()` |

### Coroutines (`suspend`, `lifecycleScope.launch`, `withContext`)
This is the only concept that looks new coming from Java — think of it as **clean async threads without callback hell**:

```kotlin
// Kotlin (MainActivity.kt)
lifecycleScope.launch {
    // Runs on Main (UI) thread by default; cancelled automatically if Activity closes
    val keys = withContext(Dispatchers.Default) {
        // CPU work (Argon2id / QR encoding / RaptorQ) runs on a background thread pool
        ProtocolCrypto.deriveOpticalKeysFromPassphrase(...)
    }
    // Automatically back on Main (UI) thread here — safe to update TextView / navigate()
    navigate(Screen.APPROVE)
}
```

In Java, doing the same thing requires:
```java
ExecutorService pool = Executors.newSingleThreadExecutor();
pool.execute(() -> {
    OpticalKeys keys = ProtocolCrypto.deriveOpticalKeysFromPassphrase(...);
    runOnUiThread(() -> navigate(Screen.APPROVE));
});
// plus manually cancelling/shutting down in onDestroy()!
```

| Dispatcher | Java mental model | Used in PhotonShare for |
|---|---|---|
| `Dispatchers.Main` | `runOnUiThread(...)` | Updating views, progress bars, navigation |
| `Dispatchers.IO` | File / socket thread pool | Reading files, `StorageHelper`, TCP sockets, Room DB |
| `Dispatchers.Default` | CPU worker pool | Argon2id, RaptorQ encode, ZXing QR bitmap generation |

### `ProtocolCrypto.kt` — Why `synchronized(seqLock)` Matters
In `TurboTcpTransport.kt` and `MainActivity.kt`, `synchronized(seqLock) { sendSeq++ }` is identical to Java's `synchronized (seqLock) { return sendSeq++; }`. It guarantees two coroutines never send two AES-256-GCM frames with the exact same nonce.

---

## 3. Codebase Map (What Each Kotlin Package Does)

| Package | Files | Java-level description |
|---|---|---|
| `protocol/` | `ProtocolConstants`, `Crc32c`, `FilenameSanitizer`, `ProtocolPackets`, `TransferManifest`, `ProtocolCrypto`, `TransferStateMachine` | Pure JVM logic (zero Android UI). Shared binary wire spec verified against `spec/test-vectors.json` by `ProtocolVectorsTest.kt` |
| `engine/` | `RaptorQCodec`, `CompressionEngine`, `StorageHelper`, `AppPrefs`, `AimdController`, `StructuredLogger` | Codecs (RFC 6330 RaptorQ, zstd), atomic `MediaStore`/temp disk storage, SharedPreferences, privacy-safe logs |
| `turbo/` | `LocalLinkManager`, `WifiJoiner`, `TurboTcpTransport`, `TurboWebRtcTransport` | Creating `LocalOnlyHotspot`, joining via `WifiNetworkSpecifier`, encrypted TCP frames, offline WebRTC (`iceServers: []`) |
| `optical/` | `OpticalQrEngine` | Fast run-length QR bitmap generator (`Arrays.fill` + `System.arraycopy`) and CameraX `ImageAnalysis` + ZXing-C++ reader with rate limiting |
| `data/` | `PhotonShareDatabase` | Room SQLite tables for resumable sessions (`transfer_sessions`) and completed reports (`transfer_history`) |
| `service/` | `TransferForegroundService` | Keeps active transfers alive with persistent notification + wake lock |
| `ui/` | `MainActivity`, `UiKit` | Event-driven screen flow controller + thin XML layout inflater |

---

## 4. How to Explain PhotonShare in Interviews / Viva

### 30-Second Pitch
> *"PhotonShare is an offline, server-less file transfer system with both an Android app and a React/TypeScript PWA. Users explicitly pick between **Turbo mode** — encrypted local Wi-Fi TCP or offline WebRTC (`iceServers: []`) for larger files — and **Optical mode** — animated QR codes carrying RFC 6330 RaptorQ fountain-coded packets for small files when radios are off or disallowed. Both modes enforce encryption and SHA-256 verification before saving, and both platforms share one binary protocol validated by shared cross-platform test vectors."*

### Strong Questions & Honest Answers

**Q: Why use RaptorQ fountain codes instead of splitting a file into numbered QR chunks?**  
A: An optical link has no guaranteed back channel — the camera will miss frames due to blur, glare, or rolling shutter. With numbered chunks, missing chunk #42 forces the sender to loop everything or wait for feedback. With RFC 6330 RaptorQ, *any* sufficient subset of source + repair symbols reconstructs the segment regardless of arrival order or drops.

**Q: Why does browser Turbo mode need a shared Wi-Fi/hotspot and two QR codes?**  
A: Browsers cannot create Wi-Fi hotspots or access Wi-Fi Direct due to sandbox restrictions. So both devices join an existing local Wi-Fi/hotspot, the receiver displays an SDP Offer QR, the sender scans it and shows a Reply QR, and WebRTC connects directly over the LAN with zero STUN/TURN or internet servers.

**Q: How do you protect against interception, MITM, and tampering?**  
A: Turbo derives an AES-256-GCM session key from ephemeral ECDH P-256 + a one-time 128-bit QR secret via HKDF-SHA256, displays a 6-digit SAS confirmation code, and **blocks `MANIFEST`, `DATA`, and `COMPLETION` frames until both devices confirm the code**. Optical has no unencrypted path: passphrase → Argon2id (with header DoS clamping) → HKDF → AES-256-GCM for both manifest and segments. Every optical packet has CRC-32C; every file and bundle is SHA-256 checked before saving; filenames are sanitised against path traversal; files are never auto-opened.

**Q: Tell me about a hard bug you caught and fixed.**  
A: Writing a shared cross-platform RaptorQ vector test exposed an upstream bug in `raptorq-kotlin` `1.0.0` (`Decoder.kt:60` threw `ArrayIndexOutOfBoundsException` whenever `startIndex > 0`). Passing a 0-based slice fixed Android decoding of Rust-WASM-generated packets. Cross-checking Web vs Android also caught an AES-GCM nonce-direction mismatch (`isInitiator` vs role-based `S2R1`/`R2S1`) and a 65-byte raw vs 91-byte X.509 SPKI ECDH public-key encoding mismatch.

**Q: What optimization did you actually measure?**  
A: Batching contiguous black modules into horizontal runs in the Web QR Canvas renderer cut `fillRect` draw calls by **50.0%** on a 1,024 B QR v23 frame (`6,034` → `3,018` calls/frame). On Android, `QrBitmapGenerator` replaced nested per-pixel loops with `Arrays.fill` + `System.arraycopy` and added a 48-entry LRU `Bitmap` cache so looped frames aren't re-encoded.

**Q: What are the current honest limitations?**  
A: Multi-GB streaming I/O (currently bundles are assembled in memory on finalize/build), cross-restart Turbo `transferId` reuse, release R8/signing setup, and physical two-device field benchmarking (camera throughput, glare, `LocalOnlyHotspot` and WebRTC across real hotspots) are still pending.
