import {
  OPTICAL_CRC_SIZE,
  OPTICAL_ENVELOPE_OVERHEAD,
  OPTICAL_HEADER_SIZE,
  OPTICAL_MAGIC,
  MAX_OPTICAL_PACKET_BYTES,
  MAX_OPTICAL_PAYLOAD_BYTES,
  MAX_OPTICAL_SYMBOL_BYTES,
  MAX_SEGMENT_BYTES,
  MAX_TURBO_FRAME_BYTES,
  MIN_OPTICAL_SYMBOL_BYTES,
  PROTOCOL_VERSION,
  PacketType,
  TRANSFER_ID_SIZE,
  TURBO_HEADER_SIZE,
  TURBO_MAGIC,
  type PacketTypeValue,
  type ProtocolErrorCode,
} from './constants';
import { crc32c } from './crc32c';

export interface OpticalPacket {
  version: number;
  type: PacketTypeValue;
  flags: number;
  transferId: Uint8Array;
  segmentIndex: number;
  symbolId: number;
  segmentLength: number;
  symbolSize: number;
  payload: Uint8Array;
}

export interface TurboFrame {
  version: number;
  type: PacketTypeValue;
  flags: number;
  transferId: Uint8Array;
  offset: bigint;
  payload: Uint8Array;
}

export interface ReverseFeedbackPayload {
  segmentCount: number;
  completedSegmentsCount: number;
  measuredUniqueBytesPerSec: number;
  measuredFpsX10: number;
  completedBitmap: Uint8Array;
}

export type DecodeResult<T> =
  | { ok: true; value: T }
  | { ok: false; code: ProtocolErrorCode; message: string };

function isValidType(t: number): t is PacketTypeValue {
  return t >= 1 && t <= 7;
}

function matchMagic(data: Uint8Array, magic: Uint8Array): boolean {
  if (data.length < magic.length) return false;
  for (let i = 0; i < magic.length; i++) {
    if (data[i] !== magic[i]) return false;
  }
  return true;
}

export function encodeOpticalPacket(pkt: Omit<OpticalPacket, 'version'> & { version?: number }): Uint8Array {
  if (pkt.transferId.length !== TRANSFER_ID_SIZE) {
    throw new Error(`transferId must be ${TRANSFER_ID_SIZE} bytes`);
  }
  if (pkt.payload.length > MAX_OPTICAL_PAYLOAD_BYTES) {
    throw new Error(`Optical payload ${pkt.payload.length} exceeds max ${MAX_OPTICAL_PAYLOAD_BYTES}`);
  }
  const version = pkt.version ?? PROTOCOL_VERSION;
  const totalLen = OPTICAL_ENVELOPE_OVERHEAD + pkt.payload.length;
  const out = new Uint8Array(totalLen);
  const view = new DataView(out.buffer, out.byteOffset, out.byteLength);

  out.set(OPTICAL_MAGIC, 0);
  view.setUint8(4, version);
  view.setUint8(5, pkt.type);
  view.setUint16(6, pkt.flags & 0xffff, false);
  out.set(pkt.transferId, 8);
  view.setUint32(24, pkt.segmentIndex >>> 0, false);
  view.setUint32(28, pkt.symbolId >>> 0, false);
  view.setUint32(32, pkt.segmentLength >>> 0, false);
  view.setUint16(36, pkt.symbolSize & 0xffff, false);
  view.setUint16(38, 0, false);
  view.setUint32(40, pkt.payload.length >>> 0, false);
  out.set(pkt.payload, OPTICAL_HEADER_SIZE);

  const checksum = crc32c(out, 0, OPTICAL_HEADER_SIZE + pkt.payload.length);
  view.setUint32(OPTICAL_HEADER_SIZE + pkt.payload.length, checksum, false);
  return out;
}

export function decodeOpticalPacket(raw: Uint8Array): DecodeResult<OpticalPacket> {
  if (raw.length < OPTICAL_ENVELOPE_OVERHEAD || raw.length > MAX_OPTICAL_PACKET_BYTES) {
    return { ok: false, code: 'ERR_BAD_LENGTH', message: `Invalid packet length: ${raw.length}` };
  }
  if (!matchMagic(raw, OPTICAL_MAGIC)) {
    return { ok: false, code: 'ERR_BAD_MAGIC', message: 'Magic bytes do not match PSH1' };
  }

  const view = new DataView(raw.buffer, raw.byteOffset, raw.byteLength);
  const expectedCrc = view.getUint32(raw.length - OPTICAL_CRC_SIZE, false);
  const actualCrc = crc32c(raw, 0, raw.length - OPTICAL_CRC_SIZE);
  if (expectedCrc !== actualCrc) {
    return { ok: false, code: 'ERR_BAD_CRC', message: 'CRC-32C checksum mismatch' };
  }

  const version = view.getUint8(4);
  if (version !== PROTOCOL_VERSION) {
    return { ok: false, code: 'ERR_VERSION_MISMATCH', message: `Unsupported protocol version: ${version}` };
  }

  const type = view.getUint8(5);
  if (!isValidType(type)) {
    return { ok: false, code: 'ERR_BAD_TYPE', message: `Invalid packet type: ${type}` };
  }

  const flags = view.getUint16(6, false);
  const transferId = raw.slice(8, 24);
  const segmentIndex = view.getUint32(24, false);
  const symbolId = view.getUint32(28, false);
  const segmentLength = view.getUint32(32, false);
  const symbolSize = view.getUint16(36, false);
  const payloadLength = view.getUint32(40, false);

  if (payloadLength > MAX_OPTICAL_PAYLOAD_BYTES || OPTICAL_ENVELOPE_OVERHEAD + payloadLength !== raw.length) {
    return { ok: false, code: 'ERR_BAD_LENGTH', message: `Declared payloadLength ${payloadLength} does not match frame size` };
  }

  if (type === PacketType.DATA) {
    if (symbolSize < MIN_OPTICAL_SYMBOL_BYTES || symbolSize > MAX_OPTICAL_SYMBOL_BYTES) {
      return { ok: false, code: 'ERR_BAD_LENGTH', message: `Invalid symbolSize: ${symbolSize}` };
    }
    if (segmentLength > MAX_SEGMENT_BYTES) {
      return { ok: false, code: 'ERR_BAD_LENGTH', message: `Segment length exceeds limit: ${segmentLength}` };
    }
    if (payloadLength > symbolSize) {
      return { ok: false, code: 'ERR_BAD_LENGTH', message: `DATA payload exceeds symbolSize` };
    }
  }

  const payload = raw.slice(OPTICAL_HEADER_SIZE, OPTICAL_HEADER_SIZE + payloadLength);
  return {
    ok: true,
    value: { version, type, flags, transferId, segmentIndex, symbolId, segmentLength, symbolSize, payload },
  };
}

export function encodeTurboFrame(frame: Omit<TurboFrame, 'version'> & { version?: number }): Uint8Array {
  if (frame.transferId.length !== TRANSFER_ID_SIZE) {
    throw new Error(`transferId must be ${TRANSFER_ID_SIZE} bytes`);
  }
  if (frame.payload.length > MAX_TURBO_FRAME_BYTES) {
    throw new Error(`Turbo frame payload ${frame.payload.length} exceeds max ${MAX_TURBO_FRAME_BYTES}`);
  }
  const version = frame.version ?? PROTOCOL_VERSION;
  const out = new Uint8Array(TURBO_HEADER_SIZE + frame.payload.length);
  const view = new DataView(out.buffer, out.byteOffset, out.byteLength);

  out.set(TURBO_MAGIC, 0);
  view.setUint8(4, version);
  view.setUint8(5, frame.type);
  view.setUint16(6, frame.flags & 0xffff, false);
  out.set(frame.transferId, 8);
  view.setBigUint64(24, frame.offset, false);
  view.setUint32(32, frame.payload.length >>> 0, false);
  out.set(frame.payload, TURBO_HEADER_SIZE);
  return out;
}

export function decodeTurboFrame(raw: Uint8Array): DecodeResult<TurboFrame> {
  if (raw.length < TURBO_HEADER_SIZE) {
    return { ok: false, code: 'ERR_BAD_LENGTH', message: `Turbo frame too short: ${raw.length}` };
  }
  if (!matchMagic(raw, TURBO_MAGIC)) {
    return { ok: false, code: 'ERR_BAD_MAGIC', message: 'Magic bytes do not match PTF1' };
  }

  const view = new DataView(raw.buffer, raw.byteOffset, raw.byteLength);
  const version = view.getUint8(4);
  if (version !== PROTOCOL_VERSION) {
    return { ok: false, code: 'ERR_VERSION_MISMATCH', message: `Unsupported Turbo protocol version: ${version}` };
  }
  const type = view.getUint8(5);
  if (!isValidType(type)) {
    return { ok: false, code: 'ERR_BAD_TYPE', message: `Invalid Turbo frame type: ${type}` };
  }
  const flags = view.getUint16(6, false);
  const transferId = raw.slice(8, 24);
  const offset = view.getBigUint64(24, false);
  const payloadLength = view.getUint32(32, false);

  if (payloadLength > MAX_TURBO_FRAME_BYTES || TURBO_HEADER_SIZE + payloadLength !== raw.length) {
    return { ok: false, code: 'ERR_BAD_LENGTH', message: `Turbo frame length mismatch: declared=${payloadLength}` };
  }
  const payload = raw.slice(TURBO_HEADER_SIZE, TURBO_HEADER_SIZE + payloadLength);
  return { ok: true, value: { version, type, flags, transferId, offset, payload } };
}

export function buildTurboAad(
  type: PacketTypeValue,
  flags: number,
  transferId: Uint8Array,
  offset: bigint,
  frameSeq: bigint,
): Uint8Array {
  const out = new Uint8Array(40);
  const view = new DataView(out.buffer);
  out.set(TURBO_MAGIC, 0);
  view.setUint8(4, PROTOCOL_VERSION);
  view.setUint8(5, type);
  view.setUint16(6, flags & 0xffff, false);
  out.set(transferId, 8);
  view.setBigUint64(24, offset, false);
  view.setBigUint64(32, frameSeq, false);
  return out;
}

export function buildOpticalAad(transferId: Uint8Array, segmentIndex: number, purpose: 0 | 1): Uint8Array {
  const out = new Uint8Array(26);
  const view = new DataView(out.buffer);
  out.set(OPTICAL_MAGIC, 0);
  view.setUint8(4, PROTOCOL_VERSION);
  out.set(transferId, 5);
  view.setUint32(21, segmentIndex >>> 0, false);
  view.setUint8(25, purpose);
  return out;
}

export function encodeReverseFeedback(fb: ReverseFeedbackPayload): Uint8Array {
  const bitmapLen = Math.ceil(fb.segmentCount / 8);
  const out = new Uint8Array(17 + bitmapLen);
  const view = new DataView(out.buffer);
  view.setUint8(0, 1);
  view.setUint32(1, fb.segmentCount >>> 0, false);
  view.setUint32(5, fb.completedSegmentsCount >>> 0, false);
  view.setUint32(9, fb.measuredUniqueBytesPerSec >>> 0, false);
  view.setUint32(13, fb.measuredFpsX10 >>> 0, false);
  out.set(fb.completedBitmap.subarray(0, bitmapLen), 17);
  return out;
}

export function decodeReverseFeedback(payload: Uint8Array): DecodeResult<ReverseFeedbackPayload> {
  if (payload.length < 17 || payload[0] !== 1) {
    return { ok: false, code: 'ERR_BAD_LENGTH', message: 'Invalid reverse feedback payload' };
  }
  const view = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
  const segmentCount = view.getUint32(1, false);
  const completedSegmentsCount = view.getUint32(5, false);
  const measuredUniqueBytesPerSec = view.getUint32(9, false);
  const measuredFpsX10 = view.getUint32(13, false);
  const bitmapLen = Math.ceil(segmentCount / 8);
  if (payload.length < 17 + bitmapLen || segmentCount > 100_000) {
    return { ok: false, code: 'ERR_BAD_LENGTH', message: 'Invalid feedback bitmap length' };
  }
  return {
    ok: true,
    value: {
      segmentCount,
      completedSegmentsCount,
      measuredUniqueBytesPerSec,
      measuredFpsX10,
      completedBitmap: payload.slice(17, 17 + bitmapLen),
    },
  };
}

export function isSegmentMarkedComplete(bitmap: Uint8Array, segmentIndex: number): boolean {
  const byteIdx = segmentIndex >>> 3;
  const bitIdx = 7 - (segmentIndex & 7);
  if (byteIdx >= bitmap.length) return false;
  return (bitmap[byteIdx] & (1 << bitIdx)) !== 0;
}

export function markSegmentCompleteInBitmap(bitmap: Uint8Array, segmentIndex: number): void {
  const byteIdx = segmentIndex >>> 3;
  const bitIdx = 7 - (segmentIndex & 7);
  if (byteIdx < bitmap.length) {
    bitmap[byteIdx] |= 1 << bitIdx;
  }
}
