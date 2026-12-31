# PhotonShare Protocol Specification (v1)

- **Protocol Version:** `1` (`0x01`)
- **Byte Order:** **Big-endian (network byte order)** for all multi-byte integers
- **Magic Bytes:** `0x50 0x53 0x48 0x31` (ASCII `"PSH1"`) for Optical packets; `0x50 0x54 0x46 0x31` (ASCII `"PTF1"`) for Turbo stream frames
- **Application Name:** PhotonShare
- **Transport Modes:**
  - **Optical:** Animated QR codes carrying RFC 6330 RaptorQ fountain-coded packets with **mandatory** passphrase-based AES-256-GCM encryption (no unencrypted Optical path)
  - **Turbo:** Length-prefixed binary frames over local TCP (Android Wi-Fi Direct / `LocalOnlyHotspot`) or ordered WebRTC `RTCDataChannel` (Web↔Web and Android↔Web) with mandatory ECDH + QR secret + AES-256-GCM encryption

---

## 1. Common Rules & Limits

All implementations (TypeScript/Web and Kotlin/Android) MUST enforce checked unsigned arithmetic (rejecting overflow/truncation) and validate every declared length against actual buffer length and hard limits **before** allocating buffers or persisting state.

| Limit | Value | Rationale |
|---|---|---|
| `MAX_OPTICAL_PACKET_BYTES` | `2953` | ISO 18004 QR v40 ECC-L binary capacity ceiling |
| `MIN_OPTICAL_SYMBOL_BYTES` | `64` | Minimum usable RaptorQ symbol size |
| `MAX_OPTICAL_SYMBOL_BYTES` | `2904` | Leaves room for header (44 B) + CRC-32C (4 B) inside QR v40 payload (`2900 B` aligned symbol) |
| `DEFAULT_SEGMENT_BYTES` | `4 * 1024 * 1024` (4 MiB) | Default segment size (configurable 4–8 MiB) |
| `MAX_SEGMENT_BYTES` | `8 * 1024 * 1024` (8 MiB) | Bounded active-segment RAM footprint |
| `MAX_MANIFEST_BYTES` | `4 * 1024 * 1024` (4 MiB) | Hard cap on reassembled manifest JSON |
| `MAX_FILES_PER_BUNDLE` | `4096` | Bounded manifest validation |
| `MAX_FILE_SIZE_OPTICAL` | `256 * 1024 * 1024` (256 MiB) | Default soft cap; user-configurable per device |
| `MAX_FILE_SIZE_TURBO` | `64 * 1024 * 1024 * 1024` (64 GiB) | Constrained by destination free storage |
| `MAX_TURBO_FRAME_BYTES` | `16 * 1024 * 1024` (16 MiB) | Prevents malicious oversized allocations |
| `DEFAULT_TURBO_CHUNK_BYTES` | `64 * 1024` (64 KiB) | Optimal balance for WebRTC SCTP & TCP streaming |
| `TRANSFER_ID_BYTES` | `16` (128 bits) | Random cryptographically secure Transfer ID |
| `MAX_INVALID_PER_SEC` | `120` | Rate-limit invalid packets before cooldown/log sampling |
| `DEFAULT_SESSION_RETENTION_HOURS` | `72` | Resumable session expiry (never deletes active transfers) |

### Feature Flags (uint16 bitfield)

| Bit | Name | Meaning |
|---|---|---|
| `0x0001` | `FEAT_ZSTD` | Zstandard compression supported |
| `0x0002` | `FEAT_AES_GCM` | AES-256-GCM authenticated encryption supported |
| `0x0004` | `FEAT_ARGON2ID` | Argon2id passphrase KDF supported |
| `0x0008` | `FEAT_BUNDLE` | Multi-file bundle manifest supported |
| `0x0010` | `FEAT_RAPTORQ` | RFC 6330 RaptorQ fountain coding supported |
| `0x0020` | `FEAT_WEBRTC` | WebRTC DataChannel Turbo transport supported |
| `0x0040` | `FEAT_TCP_LOCAL` | Local TCP (Wi-Fi Direct / LocalOnlyHotspot) supported |
| `0x0080` | `FEAT_REVERSE_QR` | Optional Optical reverse feedback QR supported |
| `0x0100..0x8000` | Reserved | Must be ignored by v1 receivers; written as `0` |

### Packet / Frame Types (`uint8`)

| Code | Name | Mode | Description |
|---|---|---|---|
| `0x01` | `CAPABILITY` | Optical / Turbo | Device capabilities & limits advertisement |
| `0x02` | `PAIRING` | Turbo | QR pairing bundle / ECDH handshake / confirmation |
| `0x03` | `MANIFEST` | Optical / Turbo | File or multi-file bundle manifest (may be fragmented) |
| `0x04` | `DATA` | Optical / Turbo | RaptorQ encoding symbol (Optical) or file data chunk (Turbo) |
| `0x05` | `RESUME` | Optical / Turbo | Completed-segment bitmap (Optical) or byte-offset resume (Turbo) |
| `0x06` | `COMPLETION` | Optical / Turbo | Receiver SHA-256 verification acknowledgement |
| `0x07` | `ERROR` | Optical / Turbo | Structured error code & recovery category |

Unknown packet types MUST be rejected safely without throwing or mutating transfer state.

---

## 2. Integrity & Checksums

### 2.1 CRC-32C (Castagnoli)
- Polynomial: `0x1EDC6F41` (reflected `0x82F63B78`), init `0xFFFFFFFF`, refin/refout `true`, xorout `0xFFFFFFFF`.
- Used on **every** Optical packet immediately after decoding QR bytes and before parsing or allocating further data.
- Checksum covers all bytes from offset `0` (start of `magic`) up to (excluding) the trailing 4-byte CRC-32C field.
- Standard check value: `CRC32C("123456789") = 0xE3069283`.

### 2.2 SHA-256
- Computed over the **original, uncompressed, plaintext** file bytes for every file in a transfer (and over the canonical bundle bytes if applicable).
- For multi-file bundles, each file carries its own `sha256` hex string, and the bundle also defines `bundleSha256 = SHA-256(concat(file[i].path + "\0" + file[i].size + "\0" + file[i].sha256 + "\n"))`.
- A transfer transitions to `COMPLETED` **only** after local SHA-256 verification matches the manifest.

---

## 3. Formal State Machine

States (exact enum names shared in Kotlin and TypeScript):

```
IDLE
PAIRING
AWAITING_APPROVAL
TRANSFERRING
PAUSED
VERIFYING
COMPLETED
CANCELLED
FAILED
```

### Legal Transitions

| From | Allowed To |
|---|---|
| `IDLE` | `PAIRING`, `AWAITING_APPROVAL`, `TRANSFERRING`, `CANCELLED`, `FAILED` |
| `PAIRING` | `AWAITING_APPROVAL`, `CANCELLED`, `FAILED` |
| `AWAITING_APPROVAL` | `TRANSFERRING`, `CANCELLED`, `FAILED` |
| `TRANSFERRING` | `PAUSED`, `VERIFYING`, `CANCELLED`, `FAILED` |
| `PAUSED` | `TRANSFERRING`, `PAIRING`, `CANCELLED`, `FAILED` |
| `VERIFYING` | `COMPLETED`, `FAILED`, `CANCELLED`, `PAUSED` |
| `COMPLETED` | `IDLE` |
| `CANCELLED` | `IDLE` |
| `FAILED` | `IDLE`, `PAIRING`, `TRANSFERRING` (retry/resume only) |

Every other transition is **illegal** and MUST be rejected with an error log (`ERR_INVALID_STATE_TRANSITION`). Note: Optical sender skips `PAIRING` and moves `IDLE -> TRANSFERRING`; Optical receiver moves `IDLE -> AWAITING_APPROVAL` (upon first valid manifest) -> `TRANSFERRING`.

---

## 4. Pipeline (Compression → Segmentation → Encryption → FEC)

1. **Compression (optional, per-file):**
   - Skip formats already compressed by MIME or extension: `.jpg`, `.jpeg`, `.png`, `.webp`, `.avif`, `.gif`, `.mp4`, `.mkv`, `.webm`, `.mov`, `.mp3`, `.aac`, `.ogg`, `.opus`, `.flac`, `.zip`, `.gz`, `.bz2`, `.xz`, `.zst`, `.7z`, `.rar`, `.pdf`, `.docx`, `.xlsx`, `.pptx`, `.apk`, `.jar`, `.wasm`.
   - For all other files, run `zstd` (level 3 default). Keep compressed output **only if** `compressed.length <= original.length * 0.92` (at least 8% saving). Otherwise store raw (`compression = "none"`).
   - Receiver validates decompressed byte count against declared `originalSize` before accepting (zip-bomb defense).
2. **Segmentation:**
   - Split the (optionally compressed) payload stream into fixed-size segments of `segmentSize` bytes (default 4 MiB, allowed 4–8 MiB; smaller files form 1 segment).
   - Offset of segment `s` is strictly `s * segmentSize`.
   - Final segment length MUST equal `encodedTotalSize - (segmentCount - 1) * segmentSize` (and be `> 0` unless total file size is `0`).
3. **Encryption (Mandatory in BOTH Optical and Turbo):**
   - See Section 6 for key derivation, domain separation, nonces, and AAD.
   - Receivers MUST reject any Optical `MANIFEST` or `DATA` packet without `FLAG_ENCRYPTED` set (`ERR_DECRYPT_FAILED` / `ERR_MANIFEST_INVALID`).
4. **Fountain Encoding (Optical ONLY):**
   - Apply RFC 6330 **RaptorQ** independently per segment (`symbolSize` aligned to 4 bytes, `Al = 4`).
   - Each Optical `DATA` packet payload is `[SBN (1 B = 0x00)] [ESI (3 B big-endian)] [symbol bytes (T bytes)]`.
   - Sender emits source symbols (`ESI = 0 .. K-1`) followed by repair symbols (`ESI = K, K+1, ...`), cycling segments so late-joining receivers converge without a back-channel.
   - Turbo mode **never** uses QR chunking or fountain codes.

---

## 5. Binary Packet Formats

### 5.1 Optical Packet Envelope (Binary QR Payload)

Total overhead: **44-byte fixed header + 4-byte trailing CRC-32C = 48 bytes** (plus type-specific sub-header).

```
Offset  Size  Field            Type     Notes
0       4     magic            bytes    "PSH1" (0x50 0x53 0x48 0x31)
4       1     version          uint8    0x01
5       1     type             uint8    0x01..0x07
6       2     flags            uint16   bit0=encrypted, bit1=compressed, bit2=fragmented, rest reserved (0)
8       16    transferId       bytes    Random 128-bit Transfer ID (0x00..00 allowed only for standalone CAPABILITY)
24      4     segmentIndex     uint32   0-based segment index (or fragment index for MANIFEST)
28      4     symbolId         uint32   RaptorQ ESI (or fragment count for MANIFEST; seq for RESUME/COMPLETION)
32      4     segmentLength    uint32   Byte length of this segment payload (or total manifest bytes)
36      2     symbolSize       uint16   RaptorQ symbol size T (0 if non-FEC packet)
38      2     reserved         uint16   Must be 0x0000
40      4     payloadLength    uint32   Exact byte length of `payload` following header
44      N     payload          bytes    Type-specific payload (0 <= N <= 2000)
44+N    4     crc32c           uint32   CRC-32C over bytes [0 .. 44+N)
```

Validation rules:
- Exact buffer length MUST equal `44 + payloadLength + 4`.
- `magic == "PSH1"`, `version == 1`, `type in 1..7`.
- `crc32c` MUST match computed CRC-32C.
- `payloadLength <= MAX_OPTICAL_PACKET_BYTES - 48`.
- For `DATA` packets: `symbolSize >= MIN_OPTICAL_SYMBOL_BYTES && symbolSize <= MAX_OPTICAL_SYMBOL_BYTES`, `segmentLength <= MAX_SEGMENT_BYTES`, `payloadLength <= symbolSize`.
- Duplicate `(transferId, segmentIndex, symbolId)` with **identical** bytes are silently skipped (counted as `duplicate`). Duplicate with **different** bytes is rejected as `ERR_CONFLICTING_PACKET`.
- Once locked to an active `transferId`, packets carrying any other `transferId` are ignored (counted as `foreignSender`).

#### Optical Manifest Fragmentation (`type = 0x03`)
- Manifest JSON is encoded as UTF-8 bytes (and encrypted as a single ciphertext + 12 B nonce when `flags & 0x01`, minimizing visible metadata!).
- Split into chunks of `manifestChunkSize` (typically 600–1200 B depending on QR profile).
- `segmentIndex` = `fragmentIndex` (`0 .. fragmentCount - 1`).
- `symbolId` = `fragmentCount`.
- `segmentLength` = `totalManifestBytes` (capped at `MAX_MANIFEST_BYTES`).
- Receiver checks SHA-256 or parses only after all `fragmentCount` fragments arrive and reassemble to `totalManifestBytes`.
- Sender repeats manifest fragments periodically (default: 1 manifest burst every 10–15 data frames, plus at start) so late-joining receivers can start immediately.

#### Optical Reverse Feedback QR (`type = 0x05 RESUME`)
- Carries compact UTF-8 JSON (or binary bitmap):
  - Byte 0: `0x01` (bitmap version)
  - Bytes 1..4: `segmentCount` (`uint32`)
  - Bytes 5..8: `completedSegmentsCount` (`uint32`)
  - Bytes 9..12: `measuredUniqueBytesPerSec` (`uint32`)
  - Bytes 13..16: `measuredFpsX10` (`uint32`)
  - Remaining bytes: `ceil(segmentCount / 8)` bitmask (`1` = decoded & stored segment, `0` = still needed), MSB-first per byte.
- Allows sender to skip completed segments and adapt FPS/grid via AIMD without a radio back-channel.

#### Optical Capability QR (`type = 0x01 CAPABILITY`)
- UTF-8 JSON payload advertising `{ maxPayloadBytes, preferredEcc, maxFps, maxGrid, features, platform, appVersion }`. Advertised values are advisory only; measured receiver performance overrides them.

---

### 5.2 Turbo Stream Frame (TCP & WebRTC DataChannel)

```
Offset  Size  Field            Type     Notes
0       4     magic            bytes    "PTF1" (0x50 0x54 0x46 0x31)
4       1     version          uint8    0x01
5       1     type             uint8    0x01..0x07
6       2     flags            uint16   bit0=encrypted (always 1 after PAIRING), rest reserved (0)
8       16    transferId       bytes    Random 128-bit Transfer ID
24      8     offset           uint64   Byte offset within transfer stream (or sequence counter)
32      4     payloadLength    uint32   Exact length of payload (0 <= len <= MAX_TURBO_FRAME_BYTES)
36      N     payload          bytes    Frame payload (when encrypted: 12B nonce || ciphertext || 16B GCM tag)
```

- TCP stream MUST read exact header length (36 B), validate `magic`, `version`, `type`, `payloadLength <= MAX_TURBO_FRAME_BYTES`, then read exact `payloadLength` bytes.
- Ordered reliable `RTCDataChannel` (`ordered: true`, binaryType `"arraybuffer"`). Messages larger than SCTP practical limit (`16–64 KiB`) are chunked inside `DATA` frames with `DEFAULT_TURBO_CHUNK_BYTES = 65536` (split into 16 KiB sub-messages if needed over WebRTC with a simple frame reassembler).
- Flow control: WebRTC checks `dataChannel.bufferedAmount` against high-water mark (`4 MiB`) and awaits `bufferedamountlow` (`1 MiB`). TCP relies on kernel backpressure and bounded read buffers.

---

## 6. Cryptography & Security

### 6.1 Turbo Mode (Mandatory Encryption)
1. **Android ↔ Android Pairing (Receiver hosts link & shows QR; Sender scans QR):**
   - Receiver creates `LocalOnlyHotspot` (or Wi-Fi Direct group), listens on local TCP server socket, generates ephemeral ECDH P-256 keypair + 128-bit `qrSecret` + 128-bit `transferId`, and displays QR URI `photonshare://pair?data=<base64url JSON>`:
     - `v`: `1`, `m`: `"tcp"`, `tid`, `pk` (receiver ephemeral ECDH public key), `sec` (128-bit QR secret), `host`, `port`, `ssid`, `psk`, `feat`
   - Sender scans receiver QR, joins local hotspot (via `WifiNetworkSpecifier` on Android 10+ or system Wi-Fi prompt), connects to `host:port`, sends `PAIRING` frame containing sender `pk` and `feat`.
2. **Web ↔ Web & Android ↔ Web Pairing (WebRTC, Receiver shows Offer QR; Sender scans & shows Reply QR):**
   - Both devices first join a shared Wi-Fi or hotspot manually (no STUN/TURN servers).
   - Receiver creates WebRTC `RTCDataChannel` offer (ICE gathered inline), displays Offer QR (`photonshare://offer?data=...`).
   - Sender scans Offer QR, sets remote description, generates Answer/Reply QR (`photonshare://answer?data=...`).
   - Receiver scans Reply QR to finish connecting.
   - Both sides then derive the 6-digit SAS confirmation code, verify it matches, **receiver approves the manifest (storage & conflict checks)**, and only then does file transfer begin.
3. **Key Agreement & Domain Separation (HKDF-SHA256):**
   - `ecdhSecret = ECDH_P256(localPriv, peerPub)` (32 bytes)
   - `ikm = ecdhSecret || qrSecret` (48 bytes)
   - `salt = SHA-256("PhotonShare-v1-salt" || transferId)` (32 bytes)
   - `sessionKey = HKDF-Expand(PRK, "PhotonShare-v1-turbo-enc" || transferId, 32)` (AES-256-GCM key)
   - `sasBytes = HKDF-Expand(PRK, "PhotonShare-v1-turbo-sas" || transferId, 4)`
   - **6-digit Confirmation Code (SAS):** `((uint32_be(sasBytes) & 0x7FFFFFFF) % 1_000_000)` zero-padded to 6 digits (e.g. `482910`). Both users MUST compare and approve before `AWAITING_APPROVAL -> TRANSFERRING`.
   - **Nonce Construction (96-bit / 12 bytes, never reused):**
     - Bytes `0..3`: direction prefix (`"S2R1"` sender-to-receiver, `"R2S1"` receiver-to-sender)
     - Bytes `4..11`: strictly monotonic `uint64` frame sequence counter (per direction, big-endian)
   - **AAD (Additional Authenticated Data):**
     - Exact concatenation: `magic (4) || version (1) || type (1) || flags (2) || transferId (16) || offset (8) || frameSeq (8)`
     - Binds every ciphertext to the exact Transfer ID, message type, byte offset, and sequence number (prevents replay & reordering attacks).
   - Once pairing completes, UI **hides** QR secret / hotspot passphrase from screen to limit bystander exposure.

### 6.2 Optical Mode (Mandatory Passphrase Encryption)
- Every Optical transfer **MUST** use passphrase encryption. Unencrypted Optical manifests or data packets are rejected.
  - Sender enters passphrase twice (must match, non-empty). Receiver enters passphrase before opening camera; if decryption fails after manifest capture, receiver shows a wrong-passphrase retry screen without requiring a rescan.
  - Generate random 16-byte `kdfSalt` stored in a 23-byte cleartext KDF wrapper header prepended to the encrypted manifest: `[0x01][memoryKiB:u32be][iterations:u8][parallelism:u8][salt:16B][ciphertext+tag]`.
  - **Key Derivation:** Argon2id (`v=0x13`, `memory=65536 KiB` default, `iterations=2`, `parallelism=1`, `output=32 bytes`). Low-memory fallback (`memory=19456 KiB`, `iterations=3`, `parallelism=1`) permitted ONLY when advertised in the encryption header.
  - **HKDF-SHA256 Domain Separation:**
    - `encKey = HKDF-SHA256(ikm=argon2Out, salt=kdfSalt, info="PhotonShare-v1-optical-seg" || transferId, length=32)`
    - `manifestKey = HKDF-SHA256(ikm=argon2Out, salt=kdfSalt, info="PhotonShare-v1-optical-manifest" || transferId, length=32)`
  - **Per-Segment Nonce (12 bytes):**
    - Bytes `0..3`: `0x4F 0x50 0x53 0x01` (`"OPS\x01"`) for segments, `0x4F 0x50 0x4D 0x01` (`"OPM\x01"`) for manifest
    - Bytes `4..7`: `segmentIndex` (`uint32` big-endian)
    - Bytes `8..11`: `attemptCounter` (`uint32` big-endian, normally `0`; incremented only if re-encrypting)
  - **AAD:** `"PSH1" || version (1) || transferId (16) || segmentIndex (4) || purpose (1: 0=manifest, 1=segment)`.
  - Encrypted manifest keeps filenames, MIME types, and file sizes confidential from bystanders reading the QR stream.

---

## 7. Manifest Schema (JSON UTF-8)

```json
{
  "protocolVersion": 1,
  "transferId": "<32-char lowercase hex>",
  "createdAt": "2026-12-26T08:00:00Z",
  "mode": "optical",
  "features": 31,
  "segmentSize": 4194304,
  "symbolSize": 1000,
  "encrypted": true,
  "kdf": { "algorithm": "argon2id", "memoryKiB": 65536, "iterations": 2, "parallelism": 1, "saltHex": "<32-char lowercase hex>" },
  "totalPlainBytes": 12345,
  "totalEncodedBytes": 12345,
  "segmentCount": 1,
  "bundleSha256": "<64-char lowercase hex>",
  "files": [
    {
      "index": 0,
      "displayName": "report.pdf",
      "safeName": "report.pdf",
      "mimeType": "application/pdf",
      "extension": "pdf",
      "size": 12345,
      "encodedOffset": 0,
      "encodedSize": 12345,
      "compression": "none",
      "sha256": "<64-char lowercase hex>"
    }
  ]
}
```

### Filename Sanitisation Rules (Path Traversal Defense)
1. Apply Unicode **NFC** normalisation.
2. Preserve `displayName` strictly for UI display (stripped of control characters `U+0000..U+001F`, `U+007F`, bidi override chars `U+202A..U+202E`, `U+2066..U+2069`).
3. Derive `safeName` for storage:
   - Replace `/` and `\` with `_`.
   - Strip leading/trailing dots and spaces.
   - Reject or flatten `..` segments.
   - Replace forbidden characters (`<>:"|?*`) and control chars with `_`.
   - Guard reserved Windows device names (`CON`, `PRN`, `AUX`, `NUL`, `COM1..9`, `LPT1..9`) by prefixing `_`.
   - Truncate UTF-8 byte length to `180` bytes preserving extension.
   - If empty, fall back to `"file_<index>"`.
4. **Never** construct a filesystem path by concatenating raw `displayName` or `safeName` outside an app-private transfer directory; verify resolved canonical path stays within that directory.

---

## 8. Adaptation & Telemetry (Optical Mode)

### Presets
| Preset | Target Devices | Target Payload (B) | ECC | FPS | Grid |
|---|---|---|---|---|---|
| `Safe` | Low-end devices | `512` | `M` | `8` | `1` |
| `Balanced` | Most phones · 2× v27 vertical (100 ms hold) | `1400` *(1348 B symbol)* | `L` | `10` | `2` |
| `Fast` | 2× v40 QRs · Flagship / tablet (vertical on portrait phones) | `2953` *(2900 B symbol)* | `L` | `25` | `2` |
| `SuperFast` | Experimental · 4× v33 (`149×149`) QRs · Monitor + tripod | `2068` *(2016 B symbol)* | `L` | `30` | `4` |

### AIMD Adaptation (when Reverse Feedback QR or Calibration is active)
- Rolling window: last `20` frames or `2.0 s`.
- **Additive Increase:** if decode success rate `>= 95%` and queue depth `<= 1`, increase FPS by `+1` (up to cap) or payload step by `+64 B`.
- **Multiplicative Decrease:** if decode success rate `< 75%` OR dropped frame ratio `> 20%` OR thermal throttling reported, multiply FPS by `0.75` (floor `4 FPS`) and reduce grid (`4 -> 2 -> 1`).

### Progress, Speed, and ETA Rules
- **Verified bytes** count ONLY bytes from fully decoded & stored segments (Turbo: acknowledged contiguous bytes).
- **Fountain progress** before a segment decodes MUST be explicitly labeled as an **estimate** (e.g., `~62% est.`).
- **Speed** = `uniqueUsefulBytes / activeTransferSeconds` (excludes pause time and duplicate packets).
- **ETA** = rolling throughput window (`5 s` exponential moving average).
- **Overhead** = extra repair symbols / retransmitted bytes tracked separately from payload bytes.

### Turbo Mode: Radar Discovery & Adaptive Pipelined TCP (Android ↔ Android)
- **Discovery:** Wi-Fi Direct DNS-SD service `_photonshare._tcp` (instance `PhotonShare`, TXT keys: `v`, `n`, `p`, `b5` for 5 GHz capability). Receiver creates a 5 GHz-preferred Group Owner group (API 29+, auto-band fallback) and hosts TCP port `41952`. Optional **Bluetooth LE Radar boost** (`BleRadarHelper`) runs non-blockingly alongside Wi-Fi Direct using service UUID `0000F07A-5053-4831-8000-00805F9B34FB` and a `<= 22`-byte manufacturer scan response (`'P','S'`, version `1`, `5 GHz` flag, truncated UTF-8 display name — never secrets, keys, Transfer IDs, or filenames) to show instant proximity and trigger an immediate Wi-Fi Direct discovery burst. Sender discovers and taps to connect directly (no QR required); `LocalOnlyHotspot` + QR remains available as fallback.
- **Browser Compatibility (Default: Local Browser Link):** For PC/browser ↔ Android Turbo transfers, **Local Browser Link** (`LocalBrowserLinkServer.kt`) is the **default** path — no Send/Receive choice and no file selection is required upfront. Android starts a temporary bidirectional LAN HTTP server (`http://<phone-ip>:8080/<6-char-token>`, accessible over a shared Wi-Fi/Ethernet router or the phone's hotspot). Any device opening the link requests **one-tap per-device approval** on the phone; once approved, that browser can both **send** files (drag-and-drop + XHR progress bar) and **download** files added dynamically on the phone inside the same session. It enforces a constant-time `SecureRandom` token, rate limiting (`15` bad attempts), per-device IP approval/blocking before listing/uploading/downloading, `FilenameSanitizer`, `CSP`/`nosniff`/`no-store`, and SHA-256 verification (plain LAN HTTP is explicitly labeled as trusted-network only, not app-layer AES-256-GCM). **Encrypted WebRTC (QR)** (`iceServers: []`) remains available as a secondary option underneath Browser Link for app-layer AES-256-GCM over untrusted Wi-Fi.
- **Authentication:** Zero-QR Radar links still run ephemeral ECDH P-256 + receiver 128-bit nonce → HKDF-SHA256 → AES-256-GCM (directional nonces `S2R1`/`R2S1` + monotonic 64-bit seq) and enforce mutual **6-digit SAS confirmation** before `MANIFEST` or `DATA`.
- **Adaptive Buffer Management (SMUFF-inspired):**
  - Tuned TCP buffers (`2 MiB` `SO_SNDBUF`/`SO_RCVBUF`, `512 KiB` buffered streams), batched flush (`512 KiB–4 MiB`), reusable thread-local `AES/GCM/NoPadding` `Cipher`, pooled `1 MiB` read buffers, single-handle `FileChannel` disk writer with optional preallocation and incremental SHA-256.
  - Receiver sends encrypted `TYPE_RESUME` feedback frames prefixed with `"CTRL:"` + JSON (`free`, `q`, `disk`, `net`, `done`) every ~`250 ms` (or immediately when write queue occupancy exceeds `75%`).
  - Sender AIMD controller classifies the active bottleneck (`BALANCED`, `NETWORK`, `STORAGE_RX`, `STORAGE_TX`, `CPU_CRYPTO`, `THERMAL`), adjusts chunk size (`256 KiB`–`1 MiB`) and in-flight window (`2 MiB`–`16 MiB`, capped by receiver `free` headroom), and reports measured **goodput** separately from radio PHY Mbps.
  - **Small-file batching & multi-stream parallel TCP:** Consecutive small files (`< target chunk`) are coalesced into pooled buffers with bounded parallel metadata/SHA-256 prep (`Semaphore(4)`). For large Android↔Android TCP transfers (`>= 32 MiB`), sender optionally opens up to `2` extra authenticated data lanes (`"LANE:k"`) on the receiver's bound `ServerSocket` using disjoint AES-GCM direction tags (`L1S2`/`L2S2`) and `4 MiB` stripes merged via `RangeWatermark` + positional `FileChannel.write(bb, offset)` — falling back seamlessly to single-stream TCP when unavailable.

---

## 9. Error Codes & Recovery Categories

| Code | Category | Meaning | Recovery Action |
|---|---|---|---|
| `ERR_BAD_MAGIC` | Framing | Unknown QR or frame header | Ignore (likely non-PhotonShare QR) |
| `ERR_VERSION_MISMATCH` | Compatibility | Unsupported protocol version | Update app on older device |
| `ERR_BAD_LENGTH` | Framing | Declared length exceeds buffer or limit | Reject frame; check sender preset |
| `ERR_BAD_CRC` | Integrity | Optical CRC-32C failed | Frame skipped; wait for next symbol |
| `ERR_CONFLICTING_PACKET` | Integrity | Same ID with differing bytes | Reject packet; verify sender stability |
| `ERR_MANIFEST_INVALID` | Manifest | Invalid sizes, hashes, or file count | Abort session; inspect sender file |
| `ERR_HASH_MISMATCH` | Verification | Final SHA-256 differs from manifest | Keep temp data; offer retry/re-transfer |
| `ERR_DECRYPT_FAILED` | Security | Wrong passphrase or tampered ciphertext | Re-enter passphrase or re-pair |
| `ERR_STORAGE_FULL` | Storage | Free space below required estimate | Free space and retry |
| `ERR_STORAGE_PERMISSION` | Storage | Write access lost | Re-grant permission; resume saved state |
| `ERR_CAMERA_DENIED` | Camera | Camera permission blocked | Show browser/OS permission guide |
| `ERR_INVALID_STATE` | Protocol | Disallowed state transition | Log and keep current safe state |
| `ERR_SOURCE_CHANGED` | Resumption | Sender file modified before resume | Restart transfer with fresh Transfer ID |
| `ERR_RATE_LIMITED` | Security | Excess invalid input packets | Drop frames briefly; check alignment |
| `ERR_PAIRING_FAILED` | Pairing | Expired/mismatched pairing QR | Regenerate QR pairing code |
| `ERR_UNSUPPORTED` | Platform | Required browser/OS API unavailable | Switch mode or supported browser |

---

## 10. Patent & Licence Considerations (RaptorQ / RFC 6330)

- **Code Licences:**
  - Rust `raptorq` crate (`cberner/raptorq`): **Apache-2.0**
  - Web WASM package (`@raptorqr/raptorq-wasm`): **MIT** (compiled from Rust `raptorq`)
  - Android Kotlin library (`io.github.andreypfau:raptorq-kotlin-android`): **Apache-2.0**
  - `zxing-wasm` / `io.github.zxing-cpp:android`: **MIT** wrapper / **Apache-2.0** `zxing-cpp`
  - `@bokuweb/zstd-wasm` / `com.github.luben:zstd-jni`: **MIT** / **BSD-3-Clause** (`zstd`) / **BSD-2-Clause** (`zstd-jni`)
  - `hash-wasm` / `org.bouncycastle:bcprov-jdk18on`: **MIT** / **MIT-like Bouncy Castle Licence**
- **Patent Disclosure (RFC 6330):**
  - Open-source licences grant rights only for the contributors' code and patent claims. The underlying **RaptorQ (RFC 6330)** standard has IPR disclosures filed with the IETF (notably by Qualcomm). Before distributing PhotonShare in commercial or patent-sensitive environments, review the current IETF RFC 6330 IPR declarations and seek qualified legal advice.
