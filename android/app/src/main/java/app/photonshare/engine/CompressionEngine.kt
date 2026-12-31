package app.photonshare.engine

import app.photonshare.protocol.ProtocolConstants
import com.github.luben.zstd.Zstd

object CompressionEngine {
    data class CompressionResult(
        val bytes: ByteArray,
        val compression: String // "none" or "zstd"
    )

    fun shouldSkip(extension: String, mimeType: String): Boolean {
        if (extension.lowercase() in ProtocolConstants.ALREADY_COMPRESSED_EXTENSIONS) return true
        val lowerMime = mimeType.lowercase()
        return lowerMime.startsWith("image/") && !lowerMime.contains("svg") ||
            lowerMime.startsWith("video/") ||
            lowerMime.startsWith("audio/") ||
            lowerMime.contains("zip") ||
            lowerMime.contains("zstd") ||
            lowerMime.contains("gzip") ||
            lowerMime.contains("pdf")
    }

    fun compressIfWorthwhile(
        data: ByteArray,
        extension: String,
        mimeType: String,
        level: Int = 3
    ): CompressionResult {
        if (data.size < 256 || shouldSkip(extension, mimeType)) {
            return CompressionResult(data, "none")
        }
        return try {
            val compressed = Zstd.compress(data, level)
            if (compressed.size <= (data.size * ProtocolConstants.COMPRESSION_MIN_RATIO).toInt()) {
                CompressionResult(compressed, "zstd")
            } else {
                CompressionResult(data, "none")
            }
        } catch (_: Throwable) {
            CompressionResult(data, "none")
        }
    }

    fun decompressBounded(data: ByteArray, expectedPlainSize: Long): ByteArray {
        require(expectedPlainSize in 0..Int.MAX_VALUE.toLong()) { "Expected size out of bounds" }
        val result = Zstd.decompress(data, expectedPlainSize.toInt())
        if (result.size.toLong() != expectedPlainSize) {
            throw IllegalStateException("Decompressed size mismatch: got ${result.size}, expected $expectedPlainSize")
        }
        return result
    }
}
