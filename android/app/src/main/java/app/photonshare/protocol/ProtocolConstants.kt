package app.photonshare.protocol

object ProtocolConstants {
    const val PROTOCOL_VERSION: Int = 1

    val OPTICAL_MAGIC = byteArrayOf(0x50, 0x53, 0x48, 0x31) // "PSH1"
    val TURBO_MAGIC = byteArrayOf(0x50, 0x54, 0x46, 0x31)   // "PTF1"

    const val OPTICAL_HEADER_SIZE = 44
    const val OPTICAL_CRC_SIZE = 4
    const val OPTICAL_ENVELOPE_OVERHEAD = OPTICAL_HEADER_SIZE + OPTICAL_CRC_SIZE

    const val TURBO_HEADER_SIZE = 36
    const val TRANSFER_ID_SIZE = 16

    const val MAX_OPTICAL_PACKET_BYTES = 2953 // ISO 18004 QR v40 ECC-L binary capacity
    const val MAX_OPTICAL_PAYLOAD_BYTES = MAX_OPTICAL_PACKET_BYTES - OPTICAL_ENVELOPE_OVERHEAD
    const val MIN_OPTICAL_SYMBOL_BYTES = 64
    const val MAX_OPTICAL_SYMBOL_BYTES = 2904 // 2900 B aligned RaptorQ symbol + 4 B SBN/ESI header

    const val DEFAULT_SEGMENT_BYTES = 4 * 1024 * 1024
    const val MAX_SEGMENT_BYTES = 8 * 1024 * 1024
    const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024
    const val MAX_FILES_PER_BUNDLE = 4096

    const val MAX_FILE_SIZE_OPTICAL = 256L * 1024L * 1024L
    const val MAX_FILE_SIZE_TURBO = 64L * 1024L * 1024L * 1024L

    const val MAX_TURBO_FRAME_BYTES = 16 * 1024 * 1024
    const val DEFAULT_TURBO_CHUNK_BYTES = 64 * 1024
    const val WEBRTC_SCTP_SLICE_BYTES = 16 * 1024
    const val TURBO_TCP_DEFAULT_PORT = 41952

    const val MAX_INVALID_PER_SEC = 120
    const val DEFAULT_SESSION_RETENTION_HOURS = 72
    const val COMPRESSION_MIN_RATIO = 0.92

    const val TYPE_CAPABILITY: Int = 0x01
    const val TYPE_PAIRING: Int = 0x02
    const val TYPE_MANIFEST: Int = 0x03
    const val TYPE_DATA: Int = 0x04
    const val TYPE_RESUME: Int = 0x05
    const val TYPE_COMPLETION: Int = 0x06
    const val TYPE_ERROR: Int = 0x07

    const val FLAG_ENCRYPTED: Int = 0x0001
    const val FLAG_COMPRESSED: Int = 0x0002
    const val FLAG_FRAGMENTED: Int = 0x0004

    const val FEAT_ZSTD: Int = 0x0001
    const val FEAT_AES_GCM: Int = 0x0002
    const val FEAT_ARGON2ID: Int = 0x0004
    const val FEAT_BUNDLE: Int = 0x0008
    const val FEAT_RAPTORQ: Int = 0x0010
    const val FEAT_WEBRTC: Int = 0x0020
    const val FEAT_TCP_LOCAL: Int = 0x0040
    const val FEAT_REVERSE_QR: Int = 0x0080

    const val ANDROID_SUPPORTED_FEATURES: Int =
        FEAT_ZSTD or FEAT_AES_GCM or FEAT_ARGON2ID or FEAT_BUNDLE or
            FEAT_RAPTORQ or FEAT_WEBRTC or FEAT_TCP_LOCAL or FEAT_REVERSE_QR

    val ALREADY_COMPRESSED_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "webp", "avif", "gif",
        "mp4", "mkv", "webm", "mov", "m4v", "avi",
        "mp3", "aac", "ogg", "opus", "flac", "m4a",
        "zip", "gz", "bz2", "xz", "zst", "7z", "rar", "tgz",
        "pdf", "docx", "xlsx", "pptx", "odt", "ods",
        "apk", "jar", "ipa", "wasm", "woff2"
    )
}

enum class OpticalPreset(
    val displayName: String,
    val payloadBytes: Int,
    val ecc: String,
    val fps: Int,
    val gridCount: Int,
    val deviceTier: String
) {
    SAFE("Safe", 512, "M", 8, 1, "Low-end devices"),
    BALANCED("Balanced", 1400, "L", 10, 2, "Most phones · 2× v27 vertical"),
    FAST("Fast", 2953, "L", 25, 2, "2× v40 QRs · Flagship / tablet"),
    SUPERFAST("SuperFast", 2068, "L", 30, 4, "Experimental · 4× v33 (149×149) · Monitor + tripod")
}

enum class TransferMode(val wireValue: String) {
    TURBO("turbo"),
    OPTICAL("optical")
}

enum class ProtocolErrorCode(val category: String, val recovery: String) {
    ERR_BAD_MAGIC("Framing", "Ignore non-PhotonShare QR codes and aim at the sender screen."),
    ERR_VERSION_MISMATCH("Compatibility", "Update PhotonShare on the older device so both use protocol v1."),
    ERR_BAD_TYPE("Framing", "Verify both devices run compatible PhotonShare versions."),
    ERR_BAD_LENGTH("Framing", "Switch sender to Safe preset and retry."),
    ERR_BAD_CRC("Integrity", "Packet skipped safely. Reduce glare or lower FPS if errors persist."),
    ERR_CONFLICTING_PACKET("Integrity", "Duplicate symbol ID carried differing bytes. Restart sender."),
    ERR_MANIFEST_INVALID("Manifest", "Manifest failed validation. Re-select files on sender."),
    ERR_HASH_MISMATCH("Verification", "Output SHA-256 differs from manifest. Temp data retained for retry."),
    ERR_DECRYPT_FAILED("Security", "Verify passphrase spelling or re-pair in Turbo mode."),
    ERR_STORAGE_FULL("Storage", "Free device storage and resume."),
    ERR_STORAGE_PERMISSION("Storage", "Re-grant storage permission; progress is preserved."),
    ERR_CAMERA_DENIED("Camera", "Enable camera permission in Android Settings."),
    ERR_INVALID_STATE("Protocol", "Disallowed state transition rejected."),
    ERR_SOURCE_CHANGED("Resumption", "Source file changed since pause. Start a new transfer."),
    ERR_RATE_LIMITED("Security", "Too many invalid packets. Adjust camera alignment."),
    ERR_PAIRING_FAILED("Pairing", "Generate a fresh pairing QR and scan again."),
    ERR_UNSUPPORTED("Platform", "Switch to Optical mode or a supported device.")
}
