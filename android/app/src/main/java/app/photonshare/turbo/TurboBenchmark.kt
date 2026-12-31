package app.photonshare.turbo

import app.photonshare.engine.StorageHelper
import app.photonshare.protocol.ProtocolConstants
import app.photonshare.protocol.ProtocolCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class TurboBenchmarkResult(
    val sampleBytes: Long,
    val diskWriteMBps: Double,
    val cryptoEncMBps: Double,
    val tcpLoopbackMBps: Double,
    val weakestStage: String,
    val summary: String
)

/**
 * Repeatable on-device Turbo pipeline self-test (no internet, no mock results).
 * Measures real sequential disk write, AES-256-GCM encryption, and encrypted
 * batched-flush TCP loopback throughput so users and devs can see which stage
 * limits this device before tuning a real Wi-Fi Direct transfer.
 */
object TurboBenchmark {
    private const val CHUNK_BYTES = 512 * 1024
    private const val CHUNK_COUNT = 24 // 12 MiB sample — fast (~0.2–1 s), repeatable, low flash wear

    suspend fun run(tempDir: File): TurboBenchmarkResult = withContext(Dispatchers.IO) {
        val totalBytes = CHUNK_BYTES.toLong() * CHUNK_COUNT
        val chunk = ByteArray(CHUNK_BYTES) { i -> ((i * 37) xor 0x5A).toByte() }
        val key = ProtocolCrypto.randomBytes(32)
        val tid = ProtocolCrypto.randomBytes(16)

        // 1. Sequential preallocated disk write benchmark (single FileChannel handle)
        tempDir.mkdirs()
        val benchFile = File(tempDir, "turbo_bench.tmp")
        val diskMBps = try {
            val t0 = System.nanoTime()
            StorageHelper.TurboStreamWriter(
                file = benchFile,
                expectedTotalBytes = totalBytes,
                initialOffset = 0L,
                preallocate = true,
                trackIncrementalSha = false
            ).use { w ->
                var off = 0L
                repeat(CHUNK_COUNT) {
                    w.write(off, chunk, chunk.size)
                    off += chunk.size
                }
                w.finishAndTrim(totalBytes)
            }
            val dtSec = ((System.nanoTime() - t0) / 1e9).coerceAtLeast(0.001)
            (totalBytes / (1024.0 * 1024.0)) / dtSec
        } finally {
            try { benchFile.delete() } catch (_: Throwable) {}
        }

        // 2. Reusable AES-256-GCM encryption throughput benchmark
        val cryptoMBps = run {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val spec = SecretKeySpec(key, "AES")
            val outBuf = ByteArray(CHUNK_BYTES + 16)
            val t0 = System.nanoTime()
            repeat(CHUNK_COUNT) { idx ->
                val nonce = ProtocolCrypto.makeTurboNonce("S2R1", (idx + 1).toULong())
                cipher.init(Cipher.ENCRYPT_MODE, spec, GCMParameterSpec(128, nonce))
                cipher.doFinal(chunk, 0, chunk.size, outBuf, 0)
            }
            val dtSec = ((System.nanoTime() - t0) / 1e9).coerceAtLeast(0.001)
            (totalBytes / (1024.0 * 1024.0)) / dtSec
        }

        // 3. Real TurboTcpTransport encrypted batched-flush loopback benchmark
        val loopbackMBps = runLoopback(tid, key, chunk, CHUNK_COUNT, totalBytes)

        val weakest = listOf(
            "Disk write" to diskMBps,
            "AES-256-GCM" to cryptoMBps,
            "TCP loopback" to loopbackMBps
        ).minByOrNull { it.second }?.first ?: "Unknown"

        val summary = buildString {
            append(String.format("Disk write: %.1f MB/s\n", diskMBps))
            append(String.format("AES-256-GCM: %.1f MB/s\n", cryptoMBps))
            append(String.format("TCP loopback: %.1f MB/s\n", loopbackMBps))
            append("Weakest local stage: $weakest")
        }
        TurboBenchmarkResult(
            sampleBytes = totalBytes,
            diskWriteMBps = diskMBps,
            cryptoEncMBps = cryptoMBps,
            tcpLoopbackMBps = loopbackMBps,
            weakestStage = weakest,
            summary = summary
        )
    }

    private suspend fun runLoopback(
        tid: ByteArray,
        key: ByteArray,
        chunk: ByteArray,
        chunkCount: Int,
        totalBytes: Long
    ): Double = coroutineScope {
        val server = TurboTcpTransport()
        val client = TurboTcpTransport()
        try {
            val port = server.listen(0)
            val t0 = System.nanoTime()
            val rxJob = async(Dispatchers.IO) {
                server.accept()
                repeat(chunkCount) {
                    val f = server.receiveFrameBlocking() ?: error("Loopback EOF")
                    server.decryptFramePayload(key, "S2R1", f)
                }
            }
            client.connect("127.0.0.1", port, 5_000)
            var off = 0L
            repeat(chunkCount) {
                client.sendEncryptedFrameBlocking(
                    sessionKey = key,
                    direction = "S2R1",
                    type = ProtocolConstants.TYPE_DATA,
                    transferId = tid,
                    offset = off.toULong(),
                    plaintext = chunk,
                    plainLen = chunk.size,
                    flushThresholdBytes = 2 * 1024 * 1024
                )
                off += chunk.size
            }
            client.flushBlocking()
            rxJob.await()
            val dtSec = ((System.nanoTime() - t0) / 1e9).coerceAtLeast(0.001)
            (totalBytes / (1024.0 * 1024.0)) / dtSec
        } finally {
            client.close()
            server.close()
        }
    }
}
