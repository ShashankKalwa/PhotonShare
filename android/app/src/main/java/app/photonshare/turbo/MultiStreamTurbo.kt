package app.photonshare.turbo

import java.util.TreeMap

/**
 * Pure-JVM stripe scheduler & contiguous watermark tracker for multi-stream parallel TCP.
 *
 * Each parallel lane receives independent byte-aligned stripes (default 4 MiB) and writes
 * directly via positional `FileChannel.write(bb, offset)`. The receiver's `RangeWatermark`
 * merges completed ranges and advances the contiguous resume offset strictly as gaps close.
 */
data class ByteStripe(
    val laneIndex: Int,
    val startOffset: Long,
    val endOffsetExclusive: Long
) {
    val length: Long get() = (endOffsetExclusive - startOffset).coerceAtLeast(0L)
}

object MultiStreamConfig {
    const val MIN_MULTI_STREAM_BYTES = 32L * 1024L * 1024L
    const val DEFAULT_LANE_COUNT = 3 // 1 control+data lane + 2 parallel data lanes (mobile-friendly)
    const val MAX_LANE_COUNT = 4
    const val STRIPE_BYTES = 4L * 1024L * 1024L

    /** Role-disjoint AES-GCM nonce direction tag guaranteeing zero cross-lane nonce reuse. */
    fun senderDirection(laneIndex: Int): String = if (laneIndex == 0) "S2R1" else "L${laneIndex}S2"
    fun receiverDirection(laneIndex: Int): String = if (laneIndex == 0) "R2S1" else "L${laneIndex}R2"

    fun buildStripes(
        startOffset: Long,
        totalBytes: Long,
        laneCount: Int,
        stripeBytes: Long = STRIPE_BYTES
    ): List<ByteStripe> {
        val safeLanes = laneCount.coerceIn(1, MAX_LANE_COUNT)
        val safeStripe = stripeBytes.coerceAtLeast(256L * 1024L)
        if (totalBytes <= startOffset) return emptyList()
        val out = ArrayList<ByteStripe>()
        var off = startOffset
        var idx = 0
        while (off < totalBytes) {
            val end = minOf(totalBytes, off + safeStripe)
            out.add(ByteStripe(idx % safeLanes, off, end))
            off = end
            idx++
        }
        return out
    }
}

/**
 * Thread-safe out-of-order range merger that reports the highest contiguous verified
 * byte offset starting from `baseOffset` (safe for cross-restart Turbo resume checkpoints).
 */
class RangeWatermark(private val baseOffset: Long = 0L) {
    private val ranges = TreeMap<Long, Long>() // start -> endExclusive
    private var contiguousEnd: Long = baseOffset
    private var totalReceivedBytes: Long = 0L

    @Synchronized
    fun record(start: Long, length: Int): Long {
        if (start < 0L || length <= 0 || start > Long.MAX_VALUE - length) return contiguousEnd
        var s = start
        var e = start + length
        if (e <= contiguousEnd) return contiguousEnd
        if (s < contiguousEnd) s = contiguousEnd

        var prevEntry = ranges.floorEntry(s)
        var added = 0L
        if (prevEntry != null && prevEntry.value >= s) {
            // overlaps with previous range
            if (e <= prevEntry.value) return contiguousEnd
            s = prevEntry.key
            val oldEnd = prevEntry.value
            ranges.remove(prevEntry.key)
            added = e - oldEnd
        } else {
            added = e - s
        }

        // Merge any subsequent overlapping/adjacent ranges
        var nextEntry = ranges.ceilingEntry(s)
        while (nextEntry != null && nextEntry.key <= e) {
            val overlap = minOf(e, nextEntry.value) - nextEntry.key
            if (overlap > 0L) added -= overlap
            if (nextEntry.value > e) e = nextEntry.value
            ranges.remove(nextEntry.key)
            nextEntry = ranges.ceilingEntry(s)
        }
        ranges[s] = e
        if (added > 0L) totalReceivedBytes += added

        // Advance contiguous watermark cleanly
        while (true) {
            val first = ranges.firstEntry() ?: break
            if (first.key <= contiguousEnd) {
                if (first.value > contiguousEnd) contiguousEnd = first.value
                ranges.remove(first.key)
            } else {
                break
            }
        }
        return contiguousEnd
    }

    @Synchronized
    fun contiguousOffset(): Long = contiguousEnd

    @Synchronized
    fun totalBytesReceived(): Long = totalReceivedBytes
}
