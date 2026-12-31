package app.photonshare.protocol

import org.json.JSONArray
import org.json.JSONObject

data class Argon2Params(
    val memoryKiB: Int = 65536,
    val iterations: Int = 2,
    val parallelism: Int = 1,
    val saltHex: String
)

data class ManifestFileEntry(
    val index: Int,
    val displayName: String,
    val safeName: String,
    val mimeType: String,
    val extension: String,
    val size: Long,
    val encodedOffset: Long,
    val encodedSize: Long,
    val compression: String,
    val sha256: String
)

data class TransferManifest(
    val protocolVersion: Int = ProtocolConstants.PROTOCOL_VERSION,
    val transferId: String,
    val createdAt: String,
    val mode: String,
    val features: Int,
    val segmentSize: Int,
    val symbolSize: Int,
    val encrypted: Boolean,
    val kdf: Argon2Params?,
    val totalPlainBytes: Long,
    val totalEncodedBytes: Long,
    val segmentCount: Int,
    val bundleSha256: String,
    val files: List<ManifestFileEntry>
) {
    fun toJsonBytes(): ByteArray {
        val obj = JSONObject()
        obj.put("protocolVersion", protocolVersion)
        obj.put("transferId", transferId)
        obj.put("createdAt", createdAt)
        obj.put("mode", mode)
        obj.put("features", features)
        obj.put("segmentSize", segmentSize)
        obj.put("symbolSize", symbolSize)
        obj.put("encrypted", encrypted)
        if (kdf != null) {
            obj.put(
                "kdf",
                JSONObject()
                    .put("algorithm", "argon2id")
                    .put("memoryKiB", kdf.memoryKiB)
                    .put("iterations", kdf.iterations)
                    .put("parallelism", kdf.parallelism)
                    .put("saltHex", kdf.saltHex)
            )
        } else {
            obj.put("kdf", JSONObject.NULL)
        }
        obj.put("totalPlainBytes", totalPlainBytes)
        obj.put("totalEncodedBytes", totalEncodedBytes)
        obj.put("segmentCount", segmentCount)
        obj.put("bundleSha256", bundleSha256)
        val arr = JSONArray()
        for (f in files) {
            arr.put(
                JSONObject()
                    .put("index", f.index)
                    .put("displayName", f.displayName)
                    .put("safeName", f.safeName)
                    .put("mimeType", f.mimeType)
                    .put("extension", f.extension)
                    .put("size", f.size)
                    .put("encodedOffset", f.encodedOffset)
                    .put("encodedSize", f.encodedSize)
                    .put("compression", f.compression)
                    .put("sha256", f.sha256)
            )
        }
        obj.put("files", arr)
        val bytes = obj.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= ProtocolConstants.MAX_MANIFEST_BYTES) { "Manifest exceeds max size" }
        return bytes
    }

    companion object {
        private val hex32 = Regex("^[0-9a-f]{32}$")
        private val hex64 = Regex("^[0-9a-f]{64}$")

        fun segmentLengthAt(totalEncodedBytes: Long, segmentSize: Int, segmentIndex: Int): Int {
            if (totalEncodedBytes == 0L) return 0
            val start = segmentIndex.toLong() * segmentSize.toLong()
            require(start in 0 until totalEncodedBytes) { "Segment index out of bounds" }
            return minOf(segmentSize.toLong(), totalEncodedBytes - start).toInt()
        }

        fun computeBundleCanonical(files: List<ManifestFileEntry>): String =
            files.joinToString(separator = "") { "${it.safeName}\u0000${it.size}\u0000${it.sha256}\n" }

        fun parseAndValidate(bytes: ByteArray): DecodeResult<TransferManifest> {
            if (bytes.size > ProtocolConstants.MAX_MANIFEST_BYTES) {
                return DecodeResult.Err(ProtocolErrorCode.ERR_MANIFEST_INVALID, "Manifest too large")
            }
            return try {
                val m = JSONObject(String(bytes, Charsets.UTF_8))
                val version = m.getInt("protocolVersion")
                if (version != ProtocolConstants.PROTOCOL_VERSION) {
                    return DecodeResult.Err(ProtocolErrorCode.ERR_VERSION_MISMATCH, "Unsupported version: $version")
                }
                val tid = m.getString("transferId")
                if (!hex32.matches(tid)) {
                    return DecodeResult.Err(ProtocolErrorCode.ERR_MANIFEST_INVALID, "Invalid transferId")
                }
                val mode = m.getString("mode")
                if (mode != "optical" && mode != "turbo") {
                    return DecodeResult.Err(ProtocolErrorCode.ERR_MANIFEST_INVALID, "Invalid mode")
                }
                val features = m.getInt("features")
                val segmentSize = m.getInt("segmentSize")
                if (segmentSize < 1 || segmentSize > ProtocolConstants.MAX_SEGMENT_BYTES) {
                    return DecodeResult.Err(ProtocolErrorCode.ERR_MANIFEST_INVALID, "segmentSize out of range")
                }
                val symbolSize = m.getInt("symbolSize")
                if (mode == "optical" && (symbolSize < ProtocolConstants.MIN_OPTICAL_SYMBOL_BYTES || symbolSize > ProtocolConstants.MAX_OPTICAL_SYMBOL_BYTES)) {
                    return DecodeResult.Err(ProtocolErrorCode.ERR_MANIFEST_INVALID, "symbolSize out of range")
                }
                val encrypted = m.getBoolean("encrypted")
                if (!encrypted) {
                    return DecodeResult.Err(ProtocolErrorCode.ERR_DECRYPT_FAILED, "Encryption is required in both Turbo and Optical modes")
                }
                val kdf = if (mode == "optical") {
                    if (m.isNull("kdf")) {
                        return DecodeResult.Err(ProtocolErrorCode.ERR_MANIFEST_INVALID, "Missing Argon2id KDF parameters")
                    }
                    val ko = m.getJSONObject("kdf")
                    if (ko.getString("algorithm") != "argon2id") {
                        return DecodeResult.Err(ProtocolErrorCode.ERR_MANIFEST_INVALID, "Unsupported KDF")
                    }
                    val mem = ko.getInt("memoryKiB")
                    val iters = ko.getInt("iterations")
                    val par = ko.getInt("parallelism")
                    if (mem !in 8192..131072 || iters !in 1..8 || par !in 1..4) {
                        return DecodeResult.Err(ProtocolErrorCode.ERR_MANIFEST_INVALID, "Argon2id parameters out of safe bounds")
                    }
                    Argon2Params(
                        memoryKiB = mem,
                        iterations = iters,
                        parallelism = par,
                        saltHex = ko.getString("saltHex").also {
                            if (!hex32.matches(it)) return DecodeResult.Err(ProtocolErrorCode.ERR_MANIFEST_INVALID, "Bad salt")
                        }
                    )
                } else null

                val bundleSha = m.getString("bundleSha256")
                if (!hex64.matches(bundleSha)) {
                    return DecodeResult.Err(ProtocolErrorCode.ERR_MANIFEST_INVALID, "Invalid bundleSha256")
                }

                val filesArr = m.getJSONArray("files")
                if (filesArr.length() == 0 || filesArr.length() > ProtocolConstants.MAX_FILES_PER_BUNDLE) {
                    return DecodeResult.Err(ProtocolErrorCode.ERR_MANIFEST_INVALID, "Invalid file count")
                }

                var plainTotal = 0L
                var encodedOffset = 0L
                val entries = mutableListOf<ManifestFileEntry>()
                for (i in 0 until filesArr.length()) {
                    val f = filesArr.getJSONObject(i)
                    val size = f.getLong("size")
                    val off = f.getLong("encodedOffset")
                    val encSize = f.getLong("encodedSize")
                    val comp = f.getString("compression")
                    val sha = f.getString("sha256")
                    if (size < 0 || encSize < 0 || off != encodedOffset || (comp != "none" && comp != "zstd") || !hex64.matches(sha)) {
                        return DecodeResult.Err(ProtocolErrorCode.ERR_MANIFEST_INVALID, "Invalid file entry $i")
                    }
                    plainTotal += size
                    encodedOffset += encSize
                    entries.add(
                        ManifestFileEntry(
                            index = i,
                            displayName = FilenameSanitizer.sanitizeDisplayName(f.getString("displayName")),
                            safeName = FilenameSanitizer.sanitizeFilename(f.getString("safeName"), i),
                            mimeType = f.optString("mimeType", "application/octet-stream").take(128),
                            extension = f.optString("extension", "").take(16),
                            size = size,
                            encodedOffset = off,
                            encodedSize = encSize,
                            compression = comp,
                            sha256 = sha
                        )
                    )
                }

                val maxAllowed = if (mode == "optical") ProtocolConstants.MAX_FILE_SIZE_OPTICAL else ProtocolConstants.MAX_FILE_SIZE_TURBO
                if (m.getLong("totalPlainBytes") != plainTotal || plainTotal > maxAllowed || m.getLong("totalEncodedBytes") != encodedOffset) {
                    return DecodeResult.Err(ProtocolErrorCode.ERR_MANIFEST_INVALID, "Total byte mismatch or limit exceeded")
                }
                val expectedSegments = if (encodedOffset == 0L) 1 else ((encodedOffset + segmentSize - 1) / segmentSize).toInt()
                if (m.getInt("segmentCount") != expectedSegments) {
                    return DecodeResult.Err(ProtocolErrorCode.ERR_MANIFEST_INVALID, "segmentCount mismatch")
                }
                val expectedBundleSha = ProtocolCrypto.sha256Hex(computeBundleCanonical(entries).toByteArray(Charsets.UTF_8))
                if (bundleSha != expectedBundleSha) {
                    return DecodeResult.Err(ProtocolErrorCode.ERR_HASH_MISMATCH, "bundleSha256 does not match file list")
                }

                DecodeResult.Ok(
                    TransferManifest(
                        protocolVersion = version,
                        transferId = tid,
                        createdAt = m.optString("createdAt", ""),
                        mode = mode,
                        features = features,
                        segmentSize = segmentSize,
                        symbolSize = symbolSize,
                        encrypted = encrypted,
                        kdf = kdf,
                        totalPlainBytes = plainTotal,
                        totalEncodedBytes = encodedOffset,
                        segmentCount = expectedSegments,
                        bundleSha256 = bundleSha,
                        files = entries
                    )
                )
            } catch (e: Exception) {
                DecodeResult.Err(ProtocolErrorCode.ERR_MANIFEST_INVALID, "Malformed manifest: ${e.message}")
            }
        }
    }
}
