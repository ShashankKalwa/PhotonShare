package app.photonshare.engine

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import androidx.core.content.FileProvider
import app.photonshare.protocol.FilenameSanitizer
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Atomic storage helper: checks free space via StatFs, writes temp segments inside
 * app-private filesDir isolated by Transfer ID, streams large files with bounded 64 KB
 * buffers, and saves verified outputs cleanly to MediaStore.Downloads (or app-private
 * received/ fallback on API 26-28).
 */
object StorageHelper {
    private const val STREAM_BUFFER_BYTES = 64 * 1024
    private const val MAX_ZSTD_ENCODED_BYTES = 32L * 1024L * 1024L
    private const val MAX_ZSTD_PLAIN_BYTES = 64L * 1024L * 1024L
    private val HEX = "0123456789abcdef".toCharArray()

    private fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0f]
        }
        return String(out)
    }

    fun availableBytes(context: Context): Long {
        return try {
            val stat = StatFs(context.filesDir.absolutePath)
            stat.availableBytes
        } catch (_: Throwable) {
            Long.MAX_VALUE
        }
    }

    fun hasSpaceFor(context: Context, requiredPlainBytes: Long): Boolean {
        val needed = (requiredPlainBytes * 1.15).toLong() + 16L * 1024L * 1024L
        return availableBytes(context) >= needed
    }

    fun sessionDir(context: Context, transferId: String): File {
        val safeTid = transferId.filter { it.isLetterOrDigit() }.take(32)
        val dir = File(context.filesDir, "sessions/$safeTid")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun writeSegment(context: Context, transferId: String, segmentIndex: Int, bytes: ByteArray) {
        val dir = sessionDir(context, transferId)
        val tmp = File(dir, "seg_$segmentIndex.tmp")
        val target = File(dir, "seg_$segmentIndex.bin")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
    }

    fun readSegment(context: Context, transferId: String, segmentIndex: Int): ByteArray? {
        val file = File(sessionDir(context, transferId), "seg_$segmentIndex.bin")
        return if (file.exists()) file.readBytes() else null
    }

    fun turboPartFile(context: Context, transferId: String): File =
        File(sessionDir(context, transferId), "turbo.part")

    /**
     * Persistent single-handle sequential writer for high-throughput Turbo mode.
     * Eliminates per-chunk open/close syscalls, optionally preallocates destination
     * storage, and supports optional incremental SHA-256 hashing while streaming.
     */
    class TurboStreamWriter(
        private val file: File,
        expectedTotalBytes: Long,
        private val initialOffset: Long = 0L,
        preallocate: Boolean = true,
        trackIncrementalSha: Boolean = false
    ) : java.io.Closeable {
        private val raf = RandomAccessFile(file, "rw")
        private val channel = raf.channel
        private val digest: MessageDigest? = if (trackIncrementalSha && initialOffset == 0L) {
            MessageDigest.getInstance("SHA-256")
        } else null
        private var currentOffset: Long = initialOffset
        private var writtenSinceLastFlush: Long = 0L

        init {
            file.parentFile?.mkdirs()
            if (preallocate && expectedTotalBytes > 0L && raf.length() < expectedTotalBytes) {
                try {
                    raf.setLength(expectedTotalBytes)
                } catch (_: Throwable) {
                    // Fall back to dynamic file growth if filesystem rejects sparse preallocation
                }
            }
            if (initialOffset == 0L && raf.length() > 0L && !preallocate) {
                raf.setLength(0L)
            }
            channel.position(initialOffset.coerceAtLeast(0L))
        }

        fun write(offset: Long, bytes: ByteArray, length: Int = bytes.size) {
            if (offset != currentOffset) {
                channel.position(offset.coerceAtLeast(0L))
                currentOffset = offset
            }
            var pos = 0
            val bb = java.nio.ByteBuffer.wrap(bytes, 0, length)
            while (bb.hasRemaining()) {
                val n = channel.write(bb)
                pos += n
            }
            digest?.update(bytes, 0, length)
            currentOffset += length
            writtenSinceLastFlush += length
        }

        /**
         * Thread-safe positional write using `FileChannel.write(bb, offset)` so
         * parallel multi-stream TCP lanes can write disjoint stripes without shared cursor races.
         */
        fun writeAt(offset: Long, bytes: ByteArray, length: Int = bytes.size) {
            var written = 0
            val bb = java.nio.ByteBuffer.wrap(bytes, 0, length)
            while (bb.hasRemaining()) {
                val n = channel.write(bb, offset + written)
                if (n <= 0) error("Short positional write at offset ${offset + written}")
                written += n
            }
            synchronized(this) {
                writtenSinceLastFlush += length
            }
        }

        fun truncateTo(size: Long) {
            val safe = size.coerceAtLeast(0L)
            channel.truncate(safe)
            channel.position(safe)
            currentOffset = safe
            digest?.reset()
        }

        fun syncIfLarge(thresholdBytes: Long = 16L * 1024L * 1024L) {
            if (writtenSinceLastFlush >= thresholdBytes) {
                try {
                    channel.force(false)
                } catch (_: Throwable) {}
                writtenSinceLastFlush = 0L
            }
        }

        fun finishAndTrim(exactBytes: Long): String? {
            if (exactBytes >= 0L && channel.size() != exactBytes) {
                channel.truncate(exactBytes)
            }
            try { channel.force(true) } catch (_: Throwable) {}
            return digest?.let { toHex(it.digest()) }
        }

        override fun close() {
            try { channel.close() } catch (_: Throwable) {}
            try { raf.close() } catch (_: Throwable) {}
        }
    }

    fun writeTurboChunk(context: Context, transferId: String, offset: Long, bytes: ByteArray) {
        val file = turboPartFile(context, transferId)
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(offset.coerceAtLeast(0L))
            raf.write(bytes)
        }
    }

    fun turboPartialSize(context: Context, transferId: String): Long {
        val file = turboPartFile(context, transferId)
        return if (file.exists()) file.length() else 0L
    }

    fun truncateTurboPartial(context: Context, transferId: String, size: Long = 0L) {
        val file = turboPartFile(context, transferId)
        if (!file.exists()) return
        if (size <= 0L) {
            file.delete()
        } else {
            RandomAccessFile(file, "rw").use { raf -> raf.setLength(size) }
        }
    }

    fun readTurboPartial(context: Context, transferId: String): ByteArray? {
        val file = turboPartFile(context, transferId)
        return if (file.exists()) file.readBytes() else null
    }

    fun sha256Stream(input: InputStream): Pair<Long, String> {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
            total += n
        }
        return total to toHex(md.digest())
    }

    fun sha256FilePrefix(file: File, length: Long): String {
        if (length <= 0L) return ""
        require(file.exists() && file.length() >= length) {
            "File shorter than requested prefix length ($length)"
        }
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var remaining = length
        BufferedInputStream(FileInputStream(file), STREAM_BUFFER_BYTES).use { inp ->
            while (remaining > 0L) {
                val want = minOf(buf.size.toLong(), remaining).toInt()
                val n = inp.read(buf, 0, want)
                if (n <= 0) error("Unexpected EOF while hashing file prefix")
                md.update(buf, 0, n)
                remaining -= n
            }
        }
        return toHex(md.digest())
    }

    fun assembleSegmentsToFile(context: Context, transferId: String, segmentCount: Int): File? {
        val dir = sessionDir(context, transferId)
        val outFile = File(dir, "assembled.tmp")
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        BufferedOutputStream(FileOutputStream(outFile), STREAM_BUFFER_BYTES).use { out ->
            for (i in 0 until segmentCount) {
                val segFile = File(dir, "seg_$i.bin")
                if (!segFile.exists()) {
                    outFile.delete()
                    return null
                }
                BufferedInputStream(FileInputStream(segFile), STREAM_BUFFER_BYTES).use { inp ->
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            out.flush()
        }
        return outFile
    }

    fun readFileRange(file: File, offset: Long, length: Int): ByteArray {
        require(offset >= 0L && length >= 0) { "Invalid file range" }
        require(file.exists() && offset + length <= file.length()) { "File range out of bounds" }
        val out = ByteArray(length)
        if (length == 0) return out
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            raf.readFully(out)
        }
        return out
    }

    /**
     * Streams [encodedOffset, encodedOffset + encodedSize) from encodedFile into out,
     * computing SHA-256 on the fly with bounded 64 KB buffers.
     */
    fun streamCopyRange(encodedFile: File, encodedOffset: Long, encodedSize: Long, out: OutputStream): String {
        require(encodedOffset >= 0L && encodedSize >= 0L) { "Invalid range" }
        require(encodedFile.exists() && encodedOffset + encodedSize <= encodedFile.length()) {
            "Encoded file truncated"
        }
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var remaining = encodedSize
        RandomAccessFile(encodedFile, "r").use { raf ->
            raf.seek(encodedOffset)
            while (remaining > 0L) {
                val want = minOf(buf.size.toLong(), remaining).toInt()
                val n = raf.read(buf, 0, want)
                if (n <= 0) error("Unexpected EOF while copying range")
                md.update(buf, 0, n)
                out.write(buf, 0, n)
                remaining -= n
            }
        }
        out.flush()
        return toHex(md.digest())
    }

    /**
     * Pure JVM streaming verification helper: writes to outputFile.tmp, checks size + SHA-256,
     * deletes .tmp on failure, and atomically renames to outputFile only on exact match.
     */
    fun streamVerifyToFile(
        encodedFile: File,
        encodedOffset: Long,
        encodedSize: Long,
        expectedPlainSize: Long,
        expectedSha256: String,
        outputFile: File
    ): Boolean {
        if (encodedSize != expectedPlainSize) return false
        outputFile.parentFile?.mkdirs()
        val tmp = File(outputFile.parentFile, "${outputFile.name}.tmp")
        return try {
            val actualSha = BufferedOutputStream(FileOutputStream(tmp), STREAM_BUFFER_BYTES).use { out ->
                streamCopyRange(encodedFile, encodedOffset, encodedSize, out)
            }
            if (tmp.length() != expectedPlainSize || !actualSha.equals(expectedSha256, ignoreCase = true)) {
                tmp.delete()
                false
            } else {
                if (outputFile.exists()) outputFile.delete()
                if (!tmp.renameTo(outputFile)) {
                    BufferedInputStream(FileInputStream(tmp), STREAM_BUFFER_BYTES).use { inp ->
                        BufferedOutputStream(FileOutputStream(outputFile), STREAM_BUFFER_BYTES).use { out ->
                            inp.copyTo(out, STREAM_BUFFER_BYTES)
                        }
                    }
                    tmp.delete()
                }
                true
            }
        } catch (_: Throwable) {
            tmp.delete()
            false
        }
    }

    /**
     * Streams and verifies a file entry directly into Downloads/PhotonShare (IS_PENDING = 1)
     * or app-private received/ (API 26-28), deleting pending output on any SHA-256 mismatch.
     */
    fun verifyAndSaveStreamedFile(
        context: Context,
        encodedFile: File,
        encodedOffset: Long,
        encodedSize: Long,
        expectedPlainSize: Long,
        expectedSha256: String,
        compression: String,
        safeName: String,
        mimeType: String,
        replaceExisting: Boolean = false
    ): Pair<Boolean, String?> {
        if (compression == "zstd") {
            if (encodedSize !in 0..MAX_ZSTD_ENCODED_BYTES || expectedPlainSize !in 0..MAX_ZSTD_PLAIN_BYTES) {
                return false to null
            }
            return try {
                val compressed = readFileRange(encodedFile, encodedOffset, encodedSize.toInt())
                val plain = CompressionEngine.decompressBounded(compressed, expectedPlainSize)
                if (plain.size.toLong() != expectedPlainSize) return false to null
                val md = MessageDigest.getInstance("SHA-256")
                val actualSha = toHex(md.digest(plain))
                if (!actualSha.equals(expectedSha256, ignoreCase = true)) return false to null
                val saved = saveVerifiedToDownloads(context, safeName, mimeType, plain, replaceExisting)
                true to saved
            } catch (_: Throwable) {
                false to null
            }
        }

        if (encodedSize != expectedPlainSize) return false to null
        val targetName = if (replaceExisting) {
            FilenameSanitizer.sanitizeFilename(safeName)
        } else {
            uniqueDownloadName(context, safeName)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val stageName = ".ps_tmp_${System.nanoTime()}_$targetName"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, stageName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PhotonShare")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return false to null
            return try {
                val actualSha = resolver.openOutputStream(uri)?.let { rawOut ->
                    BufferedOutputStream(rawOut, STREAM_BUFFER_BYTES).use { out ->
                        streamCopyRange(encodedFile, encodedOffset, encodedSize, out)
                    }
                } ?: run {
                    resolver.delete(uri, null, null)
                    return false to null
                }
                if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
                    resolver.delete(uri, null, null)
                    return false to null
                }
                if (replaceExisting) {
                    resolver.delete(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                        arrayOf(targetName)
                    )
                }
                values.clear()
                values.put(MediaStore.Downloads.DISPLAY_NAME, targetName)
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true to "Downloads/PhotonShare/$targetName"
            } catch (_: Throwable) {
                try { resolver.delete(uri, null, null) } catch (_: Throwable) {}
                false to null
            }
        } else {
            val dir = File(context.filesDir, "received").also { it.mkdirs() }
            val dest = File(dir, targetName)
            val ok = streamVerifyToFile(encodedFile, encodedOffset, encodedSize, expectedPlainSize, expectedSha256, dest)
            return if (ok) true to dest.absolutePath else false to null
        }
    }

    fun deleteSessionFiles(context: Context, transferId: String) {
        sessionDir(context, transferId).deleteRecursively()
    }

    fun findShareUri(context: Context, savedLocation: String?): Uri? {
        if (savedLocation.isNullOrBlank()) return null
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && savedLocation.startsWith("Downloads/PhotonShare/")) {
                val displayName = savedLocation.removePrefix("Downloads/PhotonShare/")
                val proj = arrayOf(MediaStore.Downloads._ID)
                val sel = "${MediaStore.Downloads.DISPLAY_NAME} = ?"
                context.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, proj, sel, arrayOf(displayName), null)?.use { c ->
                    if (c.moveToFirst()) ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)) else null
                }
            } else {
                val f = File(savedLocation)
                if (f.exists()) FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun existsInDownloads(context: Context, safeName: String): Boolean {
        val clean = FilenameSanitizer.sanitizeFilename(safeName)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val proj = arrayOf(MediaStore.Downloads._ID)
            val sel = "${MediaStore.Downloads.DISPLAY_NAME} = ?"
            context.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, proj, sel, arrayOf(clean), null)?.use {
                it.moveToFirst()
            } ?: false
        } else {
            val dir = File(context.filesDir, "received")
            File(dir, clean).exists()
        }
    }

    fun uniqueDownloadName(context: Context, safeName: String): String {
        val clean = FilenameSanitizer.sanitizeFilename(safeName)
        if (!existsInDownloads(context, clean)) return clean
        val dot = clean.lastIndexOf('.')
        val base = if (dot > 0) clean.substring(0, dot) else clean
        val ext = if (dot > 0) clean.substring(dot) else ""
        for (n in 1..999) {
            val candidate = "$base ($n)$ext"
            if (!existsInDownloads(context, candidate)) return candidate
        }
        return "${base}_${System.currentTimeMillis()}$ext"
    }

    /**
     * Atomically writes verified bytes into Downloads (never called before SHA-256 passes).
     */
    fun saveVerifiedToDownloads(
        context: Context,
        safeName: String,
        mimeType: String,
        bytes: ByteArray,
        replaceExisting: Boolean = false
    ): String {
        val targetName = if (replaceExisting) {
            FilenameSanitizer.sanitizeFilename(safeName)
        } else {
            uniqueDownloadName(context, safeName)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            if (replaceExisting) {
                resolver.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                    arrayOf(targetName)
                )
            }
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, targetName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PhotonShare")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Could not create destination file in Downloads")
            resolver.openOutputStream(uri)?.use { out -> out.write(bytes) }
                ?: error("Could not open Downloads stream")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return "Downloads/PhotonShare/$targetName"
        } else {
            val dir = File(context.filesDir, "received").also { it.mkdirs() }
            val tmp = File(dir, "$targetName.tmp")
            val dest = File(dir, targetName)
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(dest)) {
                dest.writeBytes(bytes)
                tmp.delete()
            }
            return dest.absolutePath
        }
    }
}
