package app.photonshare.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

sealed class DecodeResult<out T> {
    data class Ok<T>(val value: T) : DecodeResult<T>()
    data class Err(val code: ProtocolErrorCode, val message: String) : DecodeResult<Nothing>()
}

data class OpticalPacket(
    val version: Int = ProtocolConstants.PROTOCOL_VERSION,
    val type: Int,
    val flags: Int = 0,
    val transferId: ByteArray,
    val segmentIndex: UInt,
    val symbolId: UInt,
    val segmentLength: UInt,
    val symbolSize: Int,
    val payload: ByteArray
)

data class TurboFrame(
    val version: Int = ProtocolConstants.PROTOCOL_VERSION,
    val type: Int,
    val flags: Int = 0,
    val transferId: ByteArray,
    val offset: ULong,
    val payload: ByteArray
)

data class ReverseFeedbackPayload(
    val segmentCount: UInt,
    val completedSegmentsCount: UInt,
    val measuredUniqueBytesPerSec: UInt,
    val measuredFpsX10: UInt,
    val completedBitmap: ByteArray
)

object ProtocolPackets {
    private fun matchMagic(data: ByteArray, magic: ByteArray): Boolean {
        if (data.size < magic.size) return false
        for (i in magic.indices) {
            if (data[i] != magic[i]) return false
        }
        return true
    }

    fun encodeOptical(packet: OpticalPacket): ByteArray {
        require(packet.transferId.size == ProtocolConstants.TRANSFER_ID_SIZE) {
            "transferId must be 16 bytes"
        }
        require(packet.payload.size <= ProtocolConstants.MAX_OPTICAL_PAYLOAD_BYTES) {
            "Optical payload exceeds max size"
        }
        val total = ProtocolConstants.OPTICAL_ENVELOPE_OVERHEAD + packet.payload.size
        val buf = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        buf.put(ProtocolConstants.OPTICAL_MAGIC)
        buf.put(packet.version.toByte())
        buf.put(packet.type.toByte())
        buf.putShort((packet.flags and 0xffff).toShort())
        buf.put(packet.transferId)
        buf.putInt(packet.segmentIndex.toInt())
        buf.putInt(packet.symbolId.toInt())
        buf.putInt(packet.segmentLength.toInt())
        buf.putShort((packet.symbolSize and 0xffff).toShort())
        buf.putShort(0)
        buf.putInt(packet.payload.size)
        buf.put(packet.payload)
        val raw = buf.array()
        val crc = Crc32c.compute(raw, 0, ProtocolConstants.OPTICAL_HEADER_SIZE + packet.payload.size)
        buf.putInt(crc.toInt())
        return raw
    }

    fun decodeOptical(raw: ByteArray): DecodeResult<OpticalPacket> {
        if (raw.size < ProtocolConstants.OPTICAL_ENVELOPE_OVERHEAD || raw.size > ProtocolConstants.MAX_OPTICAL_PACKET_BYTES) {
            return DecodeResult.Err(ProtocolErrorCode.ERR_BAD_LENGTH, "Invalid packet length: ${raw.size}")
        }
        if (!matchMagic(raw, ProtocolConstants.OPTICAL_MAGIC)) {
            return DecodeResult.Err(ProtocolErrorCode.ERR_BAD_MAGIC, "Magic mismatch (expected PSH1)")
        }

        val buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
        val expectedCrc = buf.getInt(raw.size - ProtocolConstants.OPTICAL_CRC_SIZE).toUInt()
        val actualCrc = Crc32c.compute(raw, 0, raw.size - ProtocolConstants.OPTICAL_CRC_SIZE)
        if (expectedCrc != actualCrc) {
            return DecodeResult.Err(ProtocolErrorCode.ERR_BAD_CRC, "CRC-32C mismatch")
        }

        val version = raw[4].toInt() and 0xff
        if (version != ProtocolConstants.PROTOCOL_VERSION) {
            return DecodeResult.Err(ProtocolErrorCode.ERR_VERSION_MISMATCH, "Unsupported version: $version")
        }
        val type = raw[5].toInt() and 0xff
        if (type !in 1..7) {
            return DecodeResult.Err(ProtocolErrorCode.ERR_BAD_TYPE, "Invalid packet type: $type")
        }
        val flags = buf.getShort(6).toInt() and 0xffff
        val transferId = raw.copyOfRange(8, 24)
        val segmentIndex = buf.getInt(24).toUInt()
        val symbolId = buf.getInt(28).toUInt()
        val segmentLength = buf.getInt(32).toUInt()
        val symbolSize = buf.getShort(36).toInt() and 0xffff
        val payloadLength = buf.getInt(40).toLong() and 0xffffffffL

        if (payloadLength > ProtocolConstants.MAX_OPTICAL_PAYLOAD_BYTES ||
            ProtocolConstants.OPTICAL_ENVELOPE_OVERHEAD + payloadLength != raw.size.toLong()
        ) {
            return DecodeResult.Err(ProtocolErrorCode.ERR_BAD_LENGTH, "Declared payloadLength mismatch")
        }

        if (type == ProtocolConstants.TYPE_DATA) {
            if (symbolSize < ProtocolConstants.MIN_OPTICAL_SYMBOL_BYTES || symbolSize > ProtocolConstants.MAX_OPTICAL_SYMBOL_BYTES) {
                return DecodeResult.Err(ProtocolErrorCode.ERR_BAD_LENGTH, "Invalid symbolSize: $symbolSize")
            }
            if (segmentLength > ProtocolConstants.MAX_SEGMENT_BYTES.toUInt()) {
                return DecodeResult.Err(ProtocolErrorCode.ERR_BAD_LENGTH, "segmentLength exceeds max")
            }
            if (payloadLength > symbolSize) {
                return DecodeResult.Err(ProtocolErrorCode.ERR_BAD_LENGTH, "payloadLength exceeds symbolSize")
            }
        }

        val payload = raw.copyOfRange(
            ProtocolConstants.OPTICAL_HEADER_SIZE,
            ProtocolConstants.OPTICAL_HEADER_SIZE + payloadLength.toInt()
        )
        return DecodeResult.Ok(
            OpticalPacket(version, type, flags, transferId, segmentIndex, symbolId, segmentLength, symbolSize, payload)
        )
    }

    fun encodeTurbo(frame: TurboFrame): ByteArray {
        require(frame.transferId.size == ProtocolConstants.TRANSFER_ID_SIZE) {
            "transferId must be 16 bytes"
        }
        require(frame.payload.size <= ProtocolConstants.MAX_TURBO_FRAME_BYTES) {
            "Turbo payload exceeds max size"
        }
        val buf = ByteBuffer.allocate(ProtocolConstants.TURBO_HEADER_SIZE + frame.payload.size)
            .order(ByteOrder.BIG_ENDIAN)
        buf.put(ProtocolConstants.TURBO_MAGIC)
        buf.put(frame.version.toByte())
        buf.put(frame.type.toByte())
        buf.putShort((frame.flags and 0xffff).toShort())
        buf.put(frame.transferId)
        buf.putLong(frame.offset.toLong())
        buf.putInt(frame.payload.size)
        buf.put(frame.payload)
        return buf.array()
    }

    fun decodeTurbo(raw: ByteArray): DecodeResult<TurboFrame> {
        if (raw.size < ProtocolConstants.TURBO_HEADER_SIZE) {
            return DecodeResult.Err(ProtocolErrorCode.ERR_BAD_LENGTH, "Turbo frame too short")
        }
        if (!matchMagic(raw, ProtocolConstants.TURBO_MAGIC)) {
            return DecodeResult.Err(ProtocolErrorCode.ERR_BAD_MAGIC, "Magic mismatch (expected PTF1)")
        }
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
        val version = raw[4].toInt() and 0xff
        if (version != ProtocolConstants.PROTOCOL_VERSION) {
            return DecodeResult.Err(ProtocolErrorCode.ERR_VERSION_MISMATCH, "Unsupported version: $version")
        }
        val type = raw[5].toInt() and 0xff
        if (type !in 1..7) {
            return DecodeResult.Err(ProtocolErrorCode.ERR_BAD_TYPE, "Invalid frame type: $type")
        }
        val flags = buf.getShort(6).toInt() and 0xffff
        val transferId = raw.copyOfRange(8, 24)
        val offset = buf.getLong(24).toULong()
        val payloadLength = buf.getInt(32).toLong() and 0xffffffffL
        if (payloadLength > ProtocolConstants.MAX_TURBO_FRAME_BYTES ||
            ProtocolConstants.TURBO_HEADER_SIZE + payloadLength != raw.size.toLong()
        ) {
            return DecodeResult.Err(ProtocolErrorCode.ERR_BAD_LENGTH, "Turbo length mismatch")
        }
        val payload = raw.copyOfRange(
            ProtocolConstants.TURBO_HEADER_SIZE,
            ProtocolConstants.TURBO_HEADER_SIZE + payloadLength.toInt()
        )
        return DecodeResult.Ok(TurboFrame(version, type, flags, transferId, offset, payload))
    }

    fun buildTurboAad(type: Int, flags: Int, transferId: ByteArray, offset: ULong, frameSeq: ULong): ByteArray {
        val buf = ByteBuffer.allocate(40).order(ByteOrder.BIG_ENDIAN)
        buf.put(ProtocolConstants.TURBO_MAGIC)
        buf.put(ProtocolConstants.PROTOCOL_VERSION.toByte())
        buf.put(type.toByte())
        buf.putShort((flags and 0xffff).toShort())
        buf.put(transferId)
        buf.putLong(offset.toLong())
        buf.putLong(frameSeq.toLong())
        return buf.array()
    }

    fun buildOpticalAad(transferId: ByteArray, segmentIndex: UInt, purpose: Int): ByteArray {
        val buf = ByteBuffer.allocate(26).order(ByteOrder.BIG_ENDIAN)
        buf.put(ProtocolConstants.OPTICAL_MAGIC)
        buf.put(ProtocolConstants.PROTOCOL_VERSION.toByte())
        buf.put(transferId)
        buf.putInt(segmentIndex.toInt())
        buf.put(purpose.toByte())
        return buf.array()
    }

    fun encodeReverseFeedback(fb: ReverseFeedbackPayload): ByteArray {
        val bitmapLen = (fb.segmentCount.toInt() + 7) / 8
        val buf = ByteBuffer.allocate(17 + bitmapLen).order(ByteOrder.BIG_ENDIAN)
        buf.put(1.toByte())
        buf.putInt(fb.segmentCount.toInt())
        buf.putInt(fb.completedSegmentsCount.toInt())
        buf.putInt(fb.measuredUniqueBytesPerSec.toInt())
        buf.putInt(fb.measuredFpsX10.toInt())
        buf.put(fb.completedBitmap, 0, minOf(bitmapLen, fb.completedBitmap.size))
        return buf.array()
    }

    fun decodeReverseFeedback(payload: ByteArray): DecodeResult<ReverseFeedbackPayload> {
        if (payload.size < 17 || payload[0].toInt() != 1) {
            return DecodeResult.Err(ProtocolErrorCode.ERR_BAD_LENGTH, "Invalid reverse feedback")
        }
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val segCount = buf.getInt(1).toUInt()
        val doneCount = buf.getInt(5).toUInt()
        val bps = buf.getInt(9).toUInt()
        val fpsX10 = buf.getInt(13).toUInt()
        val bitmapLen = (segCount.toInt() + 7) / 8
        if (segCount > 100_000u || payload.size < 17 + bitmapLen) {
            return DecodeResult.Err(ProtocolErrorCode.ERR_BAD_LENGTH, "Invalid feedback bitmap")
        }
        return DecodeResult.Ok(
            ReverseFeedbackPayload(segCount, doneCount, bps, fpsX10, payload.copyOfRange(17, 17 + bitmapLen))
        )
    }

    fun isSegmentMarkedComplete(bitmap: ByteArray, segmentIndex: Int): Boolean {
        val byteIdx = segmentIndex ushr 3
        val bitIdx = 7 - (segmentIndex and 7)
        if (byteIdx >= bitmap.size) return false
        return ((bitmap[byteIdx].toInt() and 0xff) and (1 shl bitIdx)) != 0
    }
}
