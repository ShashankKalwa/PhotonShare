import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { fromHex, toHex } from '../protocol/bytes';
import { crc32c } from '../protocol/crc32c';
import {
  aesGcmDecrypt,
  aesGcmEncrypt,
  deriveOpticalKeysFromRaw,
  deriveTurboKeys,
  sha256Hex,
} from '../protocol/crypto';
import { sanitizeFilename } from '../protocol/filename';
import {
  decodeOpticalPacket,
  decodeReverseFeedback,
  decodeTurboFrame,
  encodeOpticalPacket,
  encodeReverseFeedback,
  encodeTurboFrame,
  isSegmentMarkedComplete,
  markSegmentCompleteInBitmap,
} from '../protocol/packets';
import { canTransition, TransferStateMachine, type TransferState } from '../protocol/stateMachine';
import { initRaptorQFromBytes, encodeRaptorQSegment, SegmentFountainDecoder } from '../engine/raptorq';

const vectorsPath = resolve(__dirname, '../../../spec/test-vectors.json');
const vectors = JSON.parse(readFileSync(vectorsPath, 'utf8'));
const rqWasmPath = resolve(__dirname, '../../public/wasm/raptorq.wasm');

describe('PhotonShare cross-platform protocol vectors (v1)', () => {
  it('matches CRC-32C vectors', () => {
    for (const v of vectors.crc32c) {
      const actual = crc32c(fromHex(v.inputHex));
      expect(actual).toBe(v.expectedUint32);
    }
  });

  it('matches SHA-256 vectors', async () => {
    for (const v of vectors.sha256) {
      const actual = await sha256Hex(fromHex(v.inputHex));
      expect(actual).toBe(v.expectedHex);
    }
  });

  it('matches optical packet encode/decode and rejects corrupt packets', () => {
    const valid = vectors.opticalPackets.validData;
    const raw = fromHex(valid.rawHex);
    const decoded = decodeOpticalPacket(raw);
    expect(decoded.ok).toBe(true);
    if (decoded.ok) {
      expect(decoded.value.version).toBe(valid.version);
      expect(decoded.value.type).toBe(valid.type);
      expect(decoded.value.flags).toBe(valid.flags);
      expect(toHex(decoded.value.transferId)).toBe(valid.transferIdHex);
      expect(decoded.value.segmentIndex).toBe(valid.segmentIndex);
      expect(decoded.value.symbolId).toBe(valid.symbolId);
      expect(decoded.value.segmentLength).toBe(valid.segmentLength);
      expect(decoded.value.symbolSize).toBe(valid.symbolSize);
      expect(toHex(decoded.value.payload)).toBe(valid.payloadHex);
      expect(toHex(encodeOpticalPacket(decoded.value))).toBe(valid.rawHex);
    }

    const badCrc = decodeOpticalPacket(fromHex(vectors.opticalPackets.invalidCrcHex));
    expect(badCrc.ok).toBe(false);
    if (!badCrc.ok) expect(badCrc.code).toBe('ERR_BAD_CRC');

    const badMagic = decodeOpticalPacket(fromHex(vectors.opticalPackets.invalidMagicHex));
    expect(badMagic.ok).toBe(false);
    if (!badMagic.ok) expect(badMagic.code).toBe('ERR_BAD_MAGIC');

    const badVer = decodeOpticalPacket(fromHex(vectors.opticalPackets.invalidVersionHex));
    expect(badVer.ok).toBe(false);
    if (!badVer.ok) expect(badVer.code).toBe('ERR_VERSION_MISMATCH');
  });

  it('matches Turbo frame encode/decode including 64-bit offsets', () => {
    const valid = vectors.turboFrames.validData;
    const raw = fromHex(valid.rawHex);
    const decoded = decodeTurboFrame(raw);
    expect(decoded.ok).toBe(true);
    if (decoded.ok) {
      expect(decoded.value.offset.toString()).toBe(valid.offsetDecimal);
      expect(toHex(decoded.value.payload)).toBe(valid.payloadHex);
      expect(toHex(encodeTurboFrame(decoded.value))).toBe(valid.rawHex);
    }
  });

  it('matches Turbo HKDF, SAS confirmation code, and AES-256-GCM AAD vectors', async () => {
    const t = vectors.crypto.turbo;
    const keys = await deriveTurboKeys(
      fromHex(t.ecdhSecretHex),
      fromHex(t.qrSecretHex),
      fromHex(t.transferIdHex),
    );
    expect(toHex(keys.salt)).toBe(t.saltHex);
    expect(toHex(keys.sessionKey)).toBe(t.sessionKeyHex);
    expect(keys.sasCode).toBe(t.sasCode);

    const ct = await aesGcmEncrypt(
      keys.sessionKey,
      fromHex(t.nonceHex),
      fromHex(t.plaintextHex),
      fromHex(t.aadHex),
    );
    expect(toHex(ct)).toBe(t.ciphertextAndTagHex);

    const pt = await aesGcmDecrypt(
      keys.sessionKey,
      fromHex(t.nonceHex),
      ct,
      fromHex(t.aadHex),
    );
    expect(toHex(pt)).toBe(t.plaintextHex);

    // Tampered AAD must fail decryption
    const badAad = fromHex(t.aadHex);
    badAad[0] ^= 0xff;
    await expect(aesGcmDecrypt(keys.sessionKey, fromHex(t.nonceHex), ct, badAad)).rejects.toThrow();

    const opt = vectors.crypto.opticalHkdf;
    const optKeys = await deriveOpticalKeysFromRaw(
      fromHex(opt.kdfOutHex),
      fromHex(opt.saltHex),
      fromHex(opt.transferIdHex),
    );
    expect(toHex(optKeys.segmentKey)).toBe(opt.segmentKeyHex);
    expect(toHex(optKeys.manifestKey)).toBe(opt.manifestKeyHex);
  });

  it('matches filename sanitisation & path traversal vectors', () => {
    for (const v of vectors.filenames) {
      expect(sanitizeFilename(v.input, v.index)).toBe(v.safeName);
    }
  });

  it('enforces state machine transition rules', () => {
    for (const v of vectors.stateTransitions) {
      expect(canTransition(v.from as TransferState, v.to as TransferState)).toBe(v.allowed);
    }
    const sm = new TransferStateMachine('IDLE');
    expect(() => sm.transition('COMPLETED')).toThrow();
    sm.transition('PAIRING');
    sm.transition('AWAITING_APPROVAL');
    sm.transition('TRANSFERRING');
    sm.transition('VERIFYING');
    sm.transition('COMPLETED');
    expect(sm.state).toBe('COMPLETED');
  });

  it('roundtrips reverse feedback bitmap accurately', () => {
    const bitmap = new Uint8Array(2);
    markSegmentCompleteInBitmap(bitmap, 0);
    markSegmentCompleteInBitmap(bitmap, 7);
    markSegmentCompleteInBitmap(bitmap, 9);
    const enc = encodeReverseFeedback({
      segmentCount: 12,
      completedSegmentsCount: 3,
      measuredUniqueBytesPerSec: 18432,
      measuredFpsX10: 115,
      completedBitmap: bitmap,
    });
    const dec = decodeReverseFeedback(enc);
    expect(dec.ok).toBe(true);
    if (dec.ok) {
      expect(isSegmentMarkedComplete(dec.value.completedBitmap, 0)).toBe(true);
      expect(isSegmentMarkedComplete(dec.value.completedBitmap, 1)).toBe(false);
      expect(isSegmentMarkedComplete(dec.value.completedBitmap, 7)).toBe(true);
      expect(isSegmentMarkedComplete(dec.value.completedBitmap, 9)).toBe(true);
    }
  });

  it('decodes RFC 6330 RaptorQ vector with loss and out-of-order symbols', () => {
    initRaptorQFromBytes(new Uint8Array(readFileSync(rqWasmPath)));
    const rq = vectors.raptorq;
    const expected = fromHex(rq.dataHex);
    const packets: Uint8Array[] = rq.packetsHex.map((h: string) => fromHex(h));
    // Re-encoding must match generated vector exactly
    const reencoded = encodeRaptorQSegment(expected, rq.maxTransportPayloadBytes, rq.repairPercent);
    expect(reencoded.map(toHex)).toEqual(rq.packetsHex);

    // Drop source symbol 0 and feed remaining in reverse order
    const dec = new SegmentFountainDecoder(rq.dataLength, rq.maxTransportPayloadBytes);
    let out: Uint8Array | null = null;
    for (let i = packets.length - 1; i >= 1 && !out; i--) {
      out = dec.pushPacket(packets[i]);
    }
    dec.dispose();
    expect(out).not.toBeNull();
    expect(toHex(out!)).toBe(rq.dataHex);
  });
});
