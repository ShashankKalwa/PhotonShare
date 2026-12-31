package app.photonshare.turbo

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicInteger

enum class PipelineBottleneck(val label: String) {
    BALANCED("Balanced"),
    NETWORK("Wi-Fi link"),
    STORAGE_RX("Receiver disk"),
    STORAGE_TX("Sender disk"),
    CPU_CRYPTO("Encryption CPU"),
    THERMAL("Thermal limit")
}

/**
 * Periodic receiver-to-sender credit & buffer-occupancy snapshot sent over
 * encrypted `TYPE_RESUME` frames prefixed with `"CTRL:"`.
 * Inspired by SMUFF (USENIX '24) orchestrated on-device buffer management.
 */
data class ReceiverTelemetry(
    val freeBufferBytes: Long,
    val queueOccupancyPct: Int,
    val diskWriteBps: Long,
    val rxNetBps: Long,
    val committedBytes: Long,
    val timestampMs: Long
)

data class AdaptiveDecision(
    val chunkSizeBytes: Int,
    val windowBytes: Long,
    val flushBatchBytes: Int,
    val targetPaceDelayMs: Long,
    val bottleneck: PipelineBottleneck
)

/**
 * SMUFF-inspired adaptive controller for single-hop local Wi-Fi Direct transfers.
 * Continuously observes sender read time, crypto time, socket write rate, and
 * receiver buffer occupancy / disk write speed, then scales chunk size, in-flight
 * window (AIMD), and flush batching so the radio stays busy without overflowing
 * receiver memory queues.
 */
class AdaptiveTransferController(
    private val minChunkBytes: Int = 256 * 1024,
    private val maxChunkBytes: Int = 1024 * 1024,
    private val minWindowBytes: Long = 2L * 1024L * 1024L,
    private val maxWindowBytes: Long = 16L * 1024L * 1024L
) {
    private var currentChunkBytes: Int = 512 * 1024
    private var currentWindowBytes: Long = 6L * 1024L * 1024L
    private var currentFlushBytes: Int = 2 * 1024 * 1024
    private var smoothGoodputBps: Double = 0.0
    private var lastBottleneck: PipelineBottleneck = PipelineBottleneck.BALANCED
    private var lastPeerTelemetry: ReceiverTelemetry? = null

    @Synchronized
    fun onPeerTelemetry(telemetry: ReceiverTelemetry) {
        lastPeerTelemetry = telemetry
    }

    @Synchronized
    fun currentChunkSize(): Int = currentChunkBytes

    @Synchronized
    fun currentWindowLimit(): Long = currentWindowBytes

    @Synchronized
    fun currentFlushThreshold(): Int = currentFlushBytes

    @Synchronized
    fun currentBottleneck(): PipelineBottleneck = lastBottleneck

    @Synchronized
    fun lastQueuePct(): Int = lastPeerTelemetry?.queueOccupancyPct ?: 0

    @Synchronized
    fun evaluate(
        instantGoodputBps: Double,
        readRatio: Double,      // fraction of pipeline time waiting for sender disk read (0..1)
        cryptoRatio: Double,    // fraction of pipeline time spent in AES-GCM encryption (0..1)
        writeWaitRatio: Double, // fraction of pipeline time blocked on TCP socket write (0..1)
        thermalStatus: Int = 0  // Android PowerManager thermal status (0=NONE, 2=MODERATE, 3=SEVERE+)
    ): AdaptiveDecision {
        smoothGoodputBps = if (smoothGoodputBps <= 0.0) {
            instantGoodputBps
        } else {
            smoothGoodputBps * 0.65 + instantGoodputBps * 0.35
        }

        val rx = lastPeerTelemetry
        val rxQueuePct = rx?.queueOccupancyPct ?: 0
        val rxDiskBps = rx?.diskWriteBps ?: 0L

        // 1. Identify the dominant pipeline bottleneck
        val bottleneck = when {
            thermalStatus >= 3 -> PipelineBottleneck.THERMAL
            rx != null && rxQueuePct >= 75 -> PipelineBottleneck.STORAGE_RX
            rx != null && rxDiskBps > 0 && smoothGoodputBps > rxDiskBps * 1.18 && rxQueuePct >= 55 -> PipelineBottleneck.STORAGE_RX
            cryptoRatio >= 0.42 && cryptoRatio >= readRatio && cryptoRatio >= writeWaitRatio -> PipelineBottleneck.CPU_CRYPTO
            readRatio >= 0.42 && readRatio >= writeWaitRatio -> PipelineBottleneck.STORAGE_TX
            writeWaitRatio >= 0.45 -> PipelineBottleneck.NETWORK
            else -> PipelineBottleneck.BALANCED
        }
        lastBottleneck = bottleneck

        // 2. AIMD window orchestration bounded by receiver free buffer headroom & thermal budget
        var paceDelayMs = 0L
        when (bottleneck) {
            PipelineBottleneck.THERMAL -> {
                // Reduce CPU/radio load under severe thermal throttling while keeping the link alive
                currentWindowBytes = (currentWindowBytes * 0.65).toLong().coerceAtLeast(minWindowBytes)
                currentChunkBytes = minChunkBytes
                currentFlushBytes = 512 * 1024
                paceDelayMs = if (thermalStatus >= 4) 24L else 10L
            }
            PipelineBottleneck.STORAGE_RX -> {
                // Multiplicative decrease so receiver disk drains without stalling socket
                currentWindowBytes = (currentWindowBytes * 0.7).toLong().coerceAtLeast(minWindowBytes)
                currentFlushBytes = (currentFlushBytes / 2).coerceAtLeast(512 * 1024)
                paceDelayMs = if (rxQueuePct >= 90) 12L else 4L
            }
            PipelineBottleneck.NETWORK -> {
                // Raise chunk size & flush batch to reduce ACK/syscall overhead; modest window growth
                currentChunkBytes = when {
                    smoothGoodputBps >= 18_000_000.0 -> maxChunkBytes
                    smoothGoodputBps >= 6_000_000.0 -> 512 * 1024
                    else -> minChunkBytes
                }
                currentFlushBytes = (currentChunkBytes * 4).coerceIn(1024 * 1024, 4 * 1024 * 1024)
                currentWindowBytes = (currentWindowBytes + 512 * 1024L).coerceAtMost(maxWindowBytes)
            }
            PipelineBottleneck.CPU_CRYPTO -> {
                // Larger chunks amortize per-frame AES-GCM header/AAD/syscall cost
                currentChunkBytes = maxChunkBytes.coerceAtLeast(512 * 1024)
                currentFlushBytes = (currentChunkBytes * 3).coerceIn(1024 * 1024, 4 * 1024 * 1024)
            }
            PipelineBottleneck.STORAGE_TX,
            PipelineBottleneck.BALANCED -> {
                if (rxQueuePct < 45 && thermalStatus < 2) {
                    currentWindowBytes = (currentWindowBytes + 1024 * 1024L).coerceAtMost(maxWindowBytes)
                }
                currentChunkBytes = when {
                    smoothGoodputBps >= 16_000_000.0 && thermalStatus < 2 -> maxChunkBytes
                    smoothGoodputBps >= 4_000_000.0 -> 512 * 1024
                    else -> minChunkBytes
                }
                currentFlushBytes = (currentChunkBytes * 4).coerceIn(512 * 1024, 4 * 1024 * 1024)
            }
        }

        // Respect receiver advertised buffer cap strictly
        if (rx != null && rx.freeBufferBytes > 0L) {
            val peerCap = (rx.freeBufferBytes * 1.25).toLong().coerceAtLeast(minWindowBytes)
            if (currentWindowBytes > peerCap) {
                currentWindowBytes = peerCap
            }
        }

        return AdaptiveDecision(
            chunkSizeBytes = currentChunkBytes,
            windowBytes = currentWindowBytes,
            flushBatchBytes = currentFlushBytes,
            targetPaceDelayMs = paceDelayMs,
            bottleneck = bottleneck
        )
    }

    companion object {
        /** Choose a sensible initial chunk size based on file size before first telemetry tick. */
        fun initialChunkForSize(totalBytes: Long): Int = when {
            totalBytes >= 50L * 1024L * 1024L -> 512 * 1024
            totalBytes >= 2L * 1024L * 1024L -> 256 * 1024
            else -> 64 * 1024
        }
    }
}

/**
 * Fixed-size reusable ByteArray pool to prevent GC pauses during high-throughput streaming.
 */
class ByteBufferPool(
    private val slotSize: Int,
    maxSlots: Int = 16
) {
    private val queue = ArrayBlockingQueue<ByteArray>(maxSlots)
    private val allocated = AtomicInteger(0)
    private val limit = maxSlots

    fun acquire(): ByteArray {
        return queue.poll() ?: run {
            allocated.incrementAndGet()
            ByteArray(slotSize)
        }
    }

    fun release(buffer: ByteArray) {
        if (buffer.size == slotSize && queue.size < limit) {
            queue.offer(buffer)
        }
    }
}
