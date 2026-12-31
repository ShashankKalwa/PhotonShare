package app.photonshare.protocol

/**
 * CRC-32C (Castagnoli) polynomial 0x1EDC6F41 (reflected 0x82F63B78).
 * Matches web/src/protocol/crc32c.ts and RFC 3720.
 */
object Crc32c {
    private val table = IntArray(256) { i ->
        var c = i
        repeat(8) {
            c = if ((c and 1) != 0) {
                0x82f63b78.toInt() xor (c ushr 1)
            } else {
                c ushr 1
            }
        }
        c
    }

    fun compute(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): UInt {
        var crc = -1
        val end = offset + length
        for (i in offset until end) {
            val idx = (crc xor (data[i].toInt() and 0xff)) and 0xff
            crc = table[idx] xor (crc ushr 8)
        }
        return (crc xor -1).toUInt()
    }
}
