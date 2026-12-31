package app.photonshare

import app.photonshare.engine.StorageHelper
import app.photonshare.protocol.ProtocolConstants
import app.photonshare.protocol.ProtocolCrypto
import app.photonshare.turbo.AdaptiveTransferController
import app.photonshare.turbo.BleRadarPayload
import app.photonshare.turbo.ByteBufferPool
import app.photonshare.turbo.MultiStreamConfig
import app.photonshare.turbo.PipelineBottleneck
import app.photonshare.turbo.RangeWatermark
import app.photonshare.turbo.ReceiverTelemetry
import app.photonshare.turbo.TurboBenchmark
import app.photonshare.turbo.TurboTcpTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.Random

class TurboAdaptiveEngineTest {

    @Test
    fun adaptiveControllerDetectsReceiverDiskBottleneckAndBacksOff() {
        val ctrl = AdaptiveTransferController()
        val initialWindow = ctrl.currentWindowLimit()
        ctrl.onPeerTelemetry(
            ReceiverTelemetry(
                freeBufferBytes = 2L * 1024L * 1024L,
                queueOccupancyPct = 88,
                diskWriteBps = 20_000_000L,
                rxNetBps = 45_000_000L,
                committedBytes = 10_000_000L,
                timestampMs = 1_000L
            )
        )
        val decision = ctrl.evaluate(
            instantGoodputBps = 40_000_000.0,
            readRatio = 0.1,
            cryptoRatio = 0.2,
            writeWaitRatio = 0.3
        )
        assertEquals(PipelineBottleneck.STORAGE_RX, decision.bottleneck)
        assertTrue(decision.windowBytes < initialWindow)
        assertTrue(decision.targetPaceDelayMs > 0L)
    }

    @Test
    fun adaptiveControllerScalesUpOnFastBalancedLink() {
        val ctrl = AdaptiveTransferController()
        val initialWindow = ctrl.currentWindowLimit()
        ctrl.onPeerTelemetry(
            ReceiverTelemetry(
                freeBufferBytes = 12L * 1024L * 1024L,
                queueOccupancyPct = 18,
                diskWriteBps = 120_000_000L,
                rxNetBps = 30_000_000L,
                committedBytes = 5_000_000L,
                timestampMs = 1_000L
            )
        )
        val decision = ctrl.evaluate(
            instantGoodputBps = 28_000_000.0,
            readRatio = 0.2,
            cryptoRatio = 0.2,
            writeWaitRatio = 0.2
        )
        assertEquals(PipelineBottleneck.BALANCED, decision.bottleneck)
        assertTrue(decision.windowBytes > initialWindow)
        assertEquals(1024 * 1024, decision.chunkSizeBytes)
    }

    @Test
    fun bleRadarPayloadRoundtripsTruncatesUtf8SafelyAndRejectsBadMagic() {
        val encoded = BleRadarPayload.encode("Moto Edge 50 Ultra — Very Long Name", supports5Ghz = true)
        assertTrue("BLE scan response payload must stay compact", encoded.size <= 22)
        val decoded = BleRadarPayload.decode(encoded)!!
        assertEquals(1, decoded.version)
        assertTrue(decoded.supports5Ghz)
        assertTrue(decoded.displayName.startsWith("Moto Edge 50"))

        val unicode = BleRadarPayload.encode("📱📞🔋🚀🚀🚀", supports5Ghz = false)
        assertTrue(unicode.size <= 22)
        val decodedUnicode = BleRadarPayload.decode(unicode)!!
        assertEquals(false, decodedUnicode.supports5Ghz)
        assertTrue(decodedUnicode.displayName.isNotEmpty())

        assertEquals(null, BleRadarPayload.decode(byteArrayOf(0x00, 0x01, 0x01, 0x00)))
        assertEquals(null, BleRadarPayload.decode(byteArrayOf('P'.code.toByte(), 'S'.code.toByte(), 0x02, 0x00)))
        assertEquals("Very close", BleRadarPayload.proximityFromRssi(-48))
        assertEquals("Nearby", BleRadarPayload.proximityFromRssi(-63))
        assertEquals("In range", BleRadarPayload.proximityFromRssi(-79))
        assertEquals("Far", BleRadarPayload.proximityFromRssi(-95))
    }

    @Test
    fun multiStreamStripesAndRangeWatermarkMergeOutOfOrderRanges() {
        val total = 10L * 1024L * 1024L + 333L
        val stripes = MultiStreamConfig.buildStripes(0L, total, laneCount = 3, stripeBytes = 4L * 1024L * 1024L)
        assertEquals(3, stripes.size)
        assertEquals(0L, stripes.first().startOffset)
        assertEquals(total, stripes.last().endOffsetExclusive)
        assertEquals(total, stripes.sumOf { it.length })
        // Disjoint nonce directions guarantee zero cross-lane AES-GCM nonce reuse
        val dirs = (0 until 3).map { MultiStreamConfig.senderDirection(it) }.toSet()
        assertEquals(3, dirs.size)

        val wm = RangeWatermark(baseOffset = 0L)
        assertEquals(0L, wm.record(4_000_000L, 4_000_000)) // gap at 0..4MB
        assertEquals(4_000_000L, wm.totalBytesReceived())
        assertEquals(0L, wm.record(8_000_000L, 2_000_000)) // still gap at 0..4MB
        assertEquals(6_000_000L, wm.totalBytesReceived())
        // Closing 0..4MB advances watermark straight to 10MB
        assertEquals(10_000_000L, wm.record(0L, 4_000_000))
        assertEquals(10_000_000L, wm.totalBytesReceived())
        // Overflow & negative offsets must be ignored safely
        assertEquals(10_000_000L, wm.record(Long.MAX_VALUE - 5, 100))
        assertEquals(10_000_000L, wm.record(-50L, 100))
    }

    @Test
    fun turboStreamWriterPositionalWriteAtAssemblesOutOfOrderStripes() {
        val dir = Files.createTempDirectory("ps-write-at").toFile()
        try {
            val target = dir.resolve("multi.part")
            val total = 3 * 128 * 1024 + 511
            val full = ByteArray(total).also { Random(7L).nextBytes(it) }
            StorageHelper.TurboStreamWriter(
                file = target,
                expectedTotalBytes = total.toLong(),
                initialOffset = 0L,
                preallocate = true,
                trackIncrementalSha = false
            ).use { w ->
                // Write stripes strictly out of order: 3, 1, 0, 2
                val s = 128 * 1024
                w.writeAt(3L * s, full.copyOfRange(3 * s, total), total - 3 * s)
                w.writeAt(1L * s, full.copyOfRange(s, 2 * s), s)
                w.writeAt(0L, full.copyOfRange(0, s), s)
                w.writeAt(2L * s, full.copyOfRange(2 * s, 3 * s), s)
                w.finishAndTrim(total.toLong())
            }
            assertArrayEquals(full, target.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bufferPoolReusesReleasedBuffers() {
        val pool = ByteBufferPool(slotSize = 64 * 1024, maxSlots = 4)
        val a = pool.acquire()
        pool.release(a)
        val b = pool.acquire()
        assertSame(a, b)
    }

    @Test
    fun turboStreamWriterPreallocatesWritesSequentiallyAndComputesSha256() {
        val dir = Files.createTempDirectory("ps-stream-writer").toFile()
        try {
            val target = dir.resolve("turbo.part")
            val rng = Random(42L)
            val total = 3 * 256 * 1024 + 12345
            val full = ByteArray(total).also { rng.nextBytes(it) }
            val expectedSha = ProtocolCrypto.sha256Hex(full)

            val incSha = StorageHelper.TurboStreamWriter(
                file = target,
                expectedTotalBytes = total.toLong(),
                initialOffset = 0L,
                preallocate = true,
                trackIncrementalSha = true
            ).use { w ->
                var off = 0
                while (off < total) {
                    val len = minOf(256 * 1024, total - off)
                    w.write(off.toLong(), full.copyOfRange(off, off + len), len)
                    off += len
                }
                w.finishAndTrim(total.toLong())
            }

            assertEquals(total.toLong(), target.length())
            assertEquals(expectedSha, incSha)
            assertArrayEquals(full, target.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun adaptiveControllerEasesLoadUnderSevereThermalThrottling() {
        val ctrl = AdaptiveTransferController()
        val initialWindow = ctrl.currentWindowLimit()
        val decision = ctrl.evaluate(
            instantGoodputBps = 25_000_000.0,
            readRatio = 0.2,
            cryptoRatio = 0.2,
            writeWaitRatio = 0.2,
            thermalStatus = 3 // SEVERE
        )
        assertEquals(PipelineBottleneck.THERMAL, decision.bottleneck)
        assertTrue(decision.windowBytes < initialWindow)
        assertEquals(256 * 1024, decision.chunkSizeBytes)
        assertTrue(decision.targetPaceDelayMs >= 10L)
    }

    @Test
    fun turboBenchmarkMeasuresRealPositivePipelineRates() = runBlocking {
        val dir = Files.createTempDirectory("ps-bench").toFile()
        try {
            val res = TurboBenchmark.run(dir)
            assertTrue(res.diskWriteMBps > 0.0)
            assertTrue(res.cryptoEncMBps > 0.0)
            assertTrue(res.tcpLoopbackMBps > 0.0)
            assertTrue(res.summary.contains("Weakest local stage:"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun turboTcpBatchedFlushLoopbackMatchesBytesAndRejectsReplay() = runBlocking {
        val server = TurboTcpTransport()
        val client = TurboTcpTransport()
        val tid = ProtocolCrypto.randomBytes(16)
        val key = ProtocolCrypto.randomBytes(32)
        val port = server.listen(0)

        val chunks = List(8) { idx ->
            ByteArray(256 * 1024) { b -> ((idx * 31 + b) and 0xff).toByte() }
        }
        val expected = ByteArrayOutputStream().apply { chunks.forEach { write(it) } }.toByteArray()

        try {
            val rxJob = async(Dispatchers.IO) {
                server.accept()
                val out = ByteArrayOutputStream()
                var firstFrame: app.photonshare.protocol.TurboFrame? = null
                repeat(chunks.size) {
                    val f = server.receiveFrameBlocking() ?: error("EOF before expected chunks")
                    if (firstFrame == null) firstFrame = f
                    val pt = server.decryptFramePayload(key, "S2R1", f)
                    out.write(pt)
                }
                // Replaying first frame must be rejected strictly
                try {
                    server.decryptFramePayload(key, "S2R1", firstFrame!!)
                    fail("Expected replay SecurityException")
                } catch (_: SecurityException) {
                    // expected
                }
                out.toByteArray()
            }

            client.connect("127.0.0.1", port, 5_000)
            var off = 0L
            for (chunk in chunks) {
                client.sendEncryptedFrameBlocking(
                    sessionKey = key,
                    direction = "S2R1",
                    type = ProtocolConstants.TYPE_DATA,
                    transferId = tid,
                    offset = off.toULong(),
                    plaintext = chunk,
                    plainLen = chunk.size,
                    flushThresholdBytes = 1024 * 1024
                )
                off += chunk.size
            }
            client.flushBlocking()

            val received = rxJob.await()
            assertEquals(ProtocolCrypto.sha256Hex(expected), ProtocolCrypto.sha256Hex(received))
        } finally {
            client.close()
            server.close()
        }
    }
}
