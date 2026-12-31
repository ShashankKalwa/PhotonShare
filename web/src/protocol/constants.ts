export const PROTOCOL_VERSION = 1;

export const OPTICAL_MAGIC = new Uint8Array([0x50, 0x53, 0x48, 0x31]); // "PSH1"
export const TURBO_MAGIC = new Uint8Array([0x50, 0x54, 0x46, 0x31]); // "PTF1"

export const OPTICAL_HEADER_SIZE = 44;
export const OPTICAL_CRC_SIZE = 4;
export const OPTICAL_ENVELOPE_OVERHEAD = OPTICAL_HEADER_SIZE + OPTICAL_CRC_SIZE;

export const TURBO_HEADER_SIZE = 36;
export const TRANSFER_ID_SIZE = 16;

export const MAX_OPTICAL_PACKET_BYTES = 2953; // ISO 18004 QR v40 ECC-L binary capacity
export const MAX_OPTICAL_PAYLOAD_BYTES = MAX_OPTICAL_PACKET_BYTES - OPTICAL_ENVELOPE_OVERHEAD;
export const MIN_OPTICAL_SYMBOL_BYTES = 64;
export const MAX_OPTICAL_SYMBOL_BYTES = 2904; // 2900 B aligned RaptorQ symbol + 4 B SBN/ESI header

export const DEFAULT_SEGMENT_BYTES = 4 * 1024 * 1024; // 4 MiB
export const MAX_SEGMENT_BYTES = 8 * 1024 * 1024; // 8 MiB
export const MAX_MANIFEST_BYTES = 4 * 1024 * 1024; // 4 MiB
export const MAX_FILES_PER_BUNDLE = 4096;

export const DEFAULT_MAX_FILE_SIZE_OPTICAL = 256 * 1024 * 1024; // 256 MiB
export const DEFAULT_MAX_FILE_SIZE_TURBO = 64 * 1024 * 1024 * 1024; // 64 GiB

export const MAX_TURBO_FRAME_BYTES = 16 * 1024 * 1024; // 16 MiB
export const DEFAULT_TURBO_CHUNK_BYTES = 64 * 1024; // 64 KiB
export const WEBRTC_SCTP_SLICE_BYTES = 16 * 1024; // 16 KiB safe SCTP message size
export const WEBRTC_BUFFER_HIGH_WATER = 4 * 1024 * 1024; // 4 MiB
export const WEBRTC_BUFFER_LOW_WATER = 1 * 1024 * 1024; // 1 MiB

export const MAX_INVALID_PER_SEC = 120;
export const DEFAULT_SESSION_RETENTION_HOURS = 72;

export const PacketType = {
  CAPABILITY: 0x01,
  PAIRING: 0x02,
  MANIFEST: 0x03,
  DATA: 0x04,
  RESUME: 0x05,
  COMPLETION: 0x06,
  ERROR: 0x07,
} as const;

export type PacketTypeValue = (typeof PacketType)[keyof typeof PacketType];

export const PacketFlags = {
  ENCRYPTED: 0x0001,
  COMPRESSED: 0x0002,
  FRAGMENTED: 0x0004,
} as const;

export const FeatureFlags = {
  ZSTD: 0x0001,
  AES_GCM: 0x0002,
  ARGON2ID: 0x0004,
  BUNDLE: 0x0008,
  RAPTORQ: 0x0010,
  WEBRTC: 0x0020,
  TCP_LOCAL: 0x0040,
  REVERSE_QR: 0x0080,
} as const;

export const WEB_SUPPORTED_FEATURES =
  FeatureFlags.ZSTD |
  FeatureFlags.AES_GCM |
  FeatureFlags.ARGON2ID |
  FeatureFlags.BUNDLE |
  FeatureFlags.RAPTORQ |
  FeatureFlags.WEBRTC |
  FeatureFlags.REVERSE_QR;

export type TransferMode = 'turbo' | 'optical';
export type TransferRole = 'sender' | 'receiver';
export type QrEccLevel = 'L' | 'M' | 'Q' | 'H';
export type OpticalPresetName = 'Safe' | 'Balanced' | 'Fast' | 'SuperFast';

export interface OpticalPreset {
  name: OpticalPresetName;
  payloadBytes: number;
  ecc: QrEccLevel;
  fps: number;
  gridCount: 1 | 2 | 4;
  deviceTier: string;
}

export const OPTICAL_PRESETS: Record<OpticalPresetName, OpticalPreset> = {
  Safe: { name: 'Safe', payloadBytes: 512, ecc: 'M', fps: 8, gridCount: 1, deviceTier: 'Low-end devices' },
  Balanced: { name: 'Balanced', payloadBytes: 1400, ecc: 'L', fps: 10, gridCount: 2, deviceTier: 'Most phones · 2× v27 vertical' },
  Fast: { name: 'Fast', payloadBytes: 2953, ecc: 'L', fps: 25, gridCount: 2, deviceTier: '2× v40 QRs · Flagship / tablet' },
  SuperFast: { name: 'SuperFast', payloadBytes: 2068, ecc: 'L', fps: 30, gridCount: 4, deviceTier: 'Experimental · 4× v33 (149×149) · Monitor + tripod' },
};

export const ALREADY_COMPRESSED_EXTENSIONS = new Set([
  'jpg', 'jpeg', 'png', 'webp', 'avif', 'gif',
  'mp4', 'mkv', 'webm', 'mov', 'm4v', 'avi',
  'mp3', 'aac', 'ogg', 'opus', 'flac', 'm4a',
  'zip', 'gz', 'bz2', 'xz', 'zst', '7z', 'rar', 'tar.gz', 'tgz',
  'pdf', 'docx', 'xlsx', 'pptx', 'odt', 'ods',
  'apk', 'jar', 'ipa', 'wasm', 'woff2',
]);

export const COMPRESSION_MIN_RATIO = 0.92; // keep zstd only if >= 8% smaller

export type ProtocolErrorCode =
  | 'ERR_BAD_MAGIC'
  | 'ERR_VERSION_MISMATCH'
  | 'ERR_BAD_TYPE'
  | 'ERR_BAD_LENGTH'
  | 'ERR_BAD_CRC'
  | 'ERR_CONFLICTING_PACKET'
  | 'ERR_MANIFEST_INVALID'
  | 'ERR_HASH_MISMATCH'
  | 'ERR_DECRYPT_FAILED'
  | 'ERR_STORAGE_FULL'
  | 'ERR_STORAGE_PERMISSION'
  | 'ERR_CAMERA_DENIED'
  | 'ERR_INVALID_STATE'
  | 'ERR_SOURCE_CHANGED'
  | 'ERR_RATE_LIMITED'
  | 'ERR_PAIRING_FAILED'
  | 'ERR_UNSUPPORTED';

export interface ProtocolErrorInfo {
  code: ProtocolErrorCode;
  category: string;
  recovery: string;
}

export const ERROR_RECOVERY: Record<ProtocolErrorCode, { category: string; recovery: string }> = {
  ERR_BAD_MAGIC: { category: 'Framing', recovery: 'Ignore non-PhotonShare QR codes and aim at the sender screen.' },
  ERR_VERSION_MISMATCH: { category: 'Compatibility', recovery: 'Update PhotonShare on the older device so both run protocol v1.' },
  ERR_BAD_TYPE: { category: 'Framing', recovery: 'Check that both devices run compatible PhotonShare versions.' },
  ERR_BAD_LENGTH: { category: 'Framing', recovery: 'Switch sender to a smaller preset (Safe) and try again.' },
  ERR_BAD_CRC: { category: 'Integrity', recovery: 'Packet discarded safely. Reduce glare or slow FPS if errors persist.' },
  ERR_CONFLICTING_PACKET: { category: 'Integrity', recovery: 'Duplicate symbol ID carried different bytes. Restart sender.' },
  ERR_MANIFEST_INVALID: { category: 'Manifest', recovery: 'Manifest failed validation checks. Re-select files on sender.' },
  ERR_HASH_MISMATCH: { category: 'Verification', recovery: 'Output SHA-256 did not match manifest. Temp data kept for retry.' },
  ERR_DECRYPT_FAILED: { category: 'Security', recovery: 'Verify passphrase spelling or re-pair in Turbo mode.' },
  ERR_STORAGE_FULL: { category: 'Storage', recovery: 'Free browser/device storage and resume or restart the transfer.' },
  ERR_STORAGE_PERMISSION: { category: 'Storage', recovery: 'Re-grant storage permission; received progress is preserved.' },
  ERR_CAMERA_DENIED: { category: 'Camera', recovery: 'Enable camera permission in browser site settings and reload.' },
  ERR_INVALID_STATE: { category: 'Protocol', recovery: 'Illegal state transition rejected safely.' },
  ERR_SOURCE_CHANGED: { category: 'Resumption', recovery: 'Source file changed since pause. Start a new transfer.' },
  ERR_RATE_LIMITED: { category: 'Security', recovery: 'Too many invalid packets received. Check alignment and retry.' },
  ERR_PAIRING_FAILED: { category: 'Pairing', recovery: 'Generate a fresh pairing QR and scan again.' },
  ERR_UNSUPPORTED: { category: 'Platform', recovery: 'Switch to Optical mode or a supported modern browser over HTTPS.' },
};
