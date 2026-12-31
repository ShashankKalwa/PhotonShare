# PhotonShare — Threat Model

**Last Updated:** 2026-12-29

| Asset | Threat | Vector | Mitigation | Residual Risk |
|---|---|---|---|---|
| **Transferred file contents** | Eavesdropping | Local Wi-Fi sniffing or camera shoulder-surfing | Mandatory `AES-256-GCM` on both Turbo (ECDH + secret) and Optical (Argon2id passphrase); bystanders see ciphertext QR only | User chooses weak Optical passphrase |
| **Pairing session** | MITM / spoofing | Rogue peer joins Wi-Fi Direct / advertises same model name | Ephemeral ECDH P-256 + mutual **6-digit SAS** confirmation before `MANIFEST`/`DATA`; `SecureRandom` 16-char WPA2 PSK | User blindly taps Confirm without checking digits |
| **Device filesystem** | Path traversal / overwrite | Malicious manifest filename (`../../etc/x`, bidi spoofing) | `FilenameSanitizer`, `MediaStore` / app-private `filesDir` isolation, conflict prompt (`keep`/`replace`/`skip`) | OS-level file viewer bugs if user opens unsafe received file |
| **Memory / CPU / Disk** | DoS / resource exhaustion | Oversized frame, zip bomb, silent unauthenticated socket, invalid QR flood | `MAX_TURBO_FRAME_BYTES`, zstd caps, `4 s`/`10 s` handshake timeouts, `usedLaneIndices`, rate-limiting (`MAX_INVALID_PER_SEC = 120`), `StatFs` free-space check | Severe physical proximity radio jamming |
| **Data integrity** | Corruption / truncation / tampering | Bit flips, dropped QR frames, modified source on resume | CRC-32C per Optical packet, AES-GCM auth tag, `ACCEPT:<offset>:<prefixSha256>`, final SHA-256 check, atomic finalize | None for accidental/wire tampering within AES-GCM/SHA-256 bounds |
| **Privacy** | Tracking / leakage | BLE beacon, logs, cloud backup | Zero accounts/servers/analytics, `neverForLocation` flags, no keys/filenames in BLE, `allowBackup="false"`, zeroized secrets on teardown | `Build.MODEL` visible briefly during active Radar discovery |
