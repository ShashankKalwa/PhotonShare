package app.photonshare.engine

import io.github.andreypfau.raptorq.Decoder
import io.github.andreypfau.raptorq.Encoder
import kotlin.math.ceil

/**
 * RFC 6330 RaptorQ codec matching @raptorqr/raptorq-wasm wire payload layout:
 * [SBN: 1 byte (0x00)] [ESI: 3 bytes big-endian] [symbol bytes: T bytes]
 *
 * Total packet payload length = 4 + symbolSize, where symbolSize is aligned to 4 bytes.
 * Patent note: RFC 6330 has IETF IPR declarations (notably Qualcomm). Review before commercial deployment.
 */
object RaptorQCodec {
    fun alignSymbolSize(maxTransportPayloadBytes: Int): Int {
        val raw = (maxTransportPayloadBytes - 4).coerceAtLeast(16)
        return (raw / 4) * 4
    }

    fun encodeSegmentPackets(
        data: ByteArray,
        maxTransportPayloadBytes: Int,
        repairPercent: Int = 50
    ): List<ByteArray> {
        val symbolSize = alignSymbolSize(maxTransportPayloadBytes)
        val sourceCount = maxOf(1, ceil(data.size.toDouble() / symbolSize).toInt())
        val repairCount = maxOf(2, ceil(sourceCount * repairPercent / 100.0).toInt())
        val total = sourceCount + repairCount

        val encoder = Encoder(symbolSize, data)
        val packets = ArrayList<ByteArray>(total)
        for (esi in 0 until total) {
            val symbol = encoder.encodeToByteArray(esi)
            val wire = ByteArray(4 + symbol.size)
            wire[0] = 0 // SBN = 0 (single source block per segment)
            wire[1] = ((esi ushr 16) and 0xff).toByte()
            wire[2] = ((esi ushr 8) and 0xff).toByte()
            wire[3] = (esi and 0xff).toByte()
            System.arraycopy(symbol, 0, wire, 4, symbol.size)
            packets.add(wire)
        }
        return packets
    }

    class SegmentDecoder(
        val segmentLength: Int,
        val maxTransportPayloadBytes: Int
    ) {
        val symbolSize: Int = alignSymbolSize(maxTransportPayloadBytes)
        val estimatedSourceSymbols: Int = maxOf(1, ceil(segmentLength.toDouble() / symbolSize).toInt())
        private val decoder = Decoder(segmentLength, symbolSize)
        private val seenEsis = HashSet<Int>()
        private var decodedResult: ByteArray? = null

        val isComplete: Boolean
            get() = decodedResult != null

        val uniqueAccepted: Int
            get() = seenEsis.size

        val estimatedProgress: Float
            get() = if (decodedResult != null) 1f else (seenEsis.size.toFloat() / estimatedSourceSymbols).coerceAtMost(0.98f)

        val estimatedSymbolsRemaining: Int
            get() = if (decodedResult != null) 0 else maxOf(1, estimatedSourceSymbols - seenEsis.size)

        /**
         * Returns decoded segment bytes as soon as enough symbols arrive, or null if still collecting.
         * Wire format: [SBN:1B][ESI:3B BE][symbol:T bytes]
         */
        fun pushWirePacket(wirePacket: ByteArray): ByteArray? {
            decodedResult?.let { return it }
            if (wirePacket.size < 4 + symbolSize) return null
            val sbn = wirePacket[0].toInt() and 0xff
            if (sbn != 0) return null
            val esi = ((wirePacket[1].toInt() and 0xff) shl 16) or
                ((wirePacket[2].toInt() and 0xff) shl 8) or
                (wirePacket[3].toInt() and 0xff)
            if (!seenEsis.add(esi)) return null

            // Pass a 0-based symbol slice to work around a startIndex/length bug in raptorq-kotlin 1.0.0 Decoder.kt:60
            val symbolBytes = wirePacket.copyOfRange(4, 4 + symbolSize)
            val ready = decoder.addSymbol(esi, symbolBytes, 0, symbolSize)
            if (ready || seenEsis.size >= estimatedSourceSymbols) {
                val out = try {
                    decoder.decodeFullyToByteArray()
                } catch (_: Throwable) {
                    null
                }
                if (out != null && out.size == segmentLength) {
                    decodedResult = out
                    return out
                }
            }
            return null
        }
    }
}
