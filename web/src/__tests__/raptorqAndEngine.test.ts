import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { AimdController } from '../engine/adaptation';
import {
  encodeRaptorQSegment,
  initRaptorQFromBytes,
  SegmentFountainDecoder,
} from '../engine/raptorq';
import { sha256Hex } from '../protocol/crypto';
import { parseManifestBytes, serializeManifest, type TransferManifest } from '../protocol/manifest';
import { toHex } from '../protocol/bytes';
import { decompressBounded } from '../engine/compression';
import { buildStreamingBundle, reconstructAndVerifyFromSegments } from '../engine/bundle';
import { buildBinaryQrMatrix } from '../engine/qrEngine';
import { decodePairingUri } from '../engine/webrtcTurbo';

describe('RaptorQ WASM, Manifest validation, and AIMD adaptation', () => {
  it('recovers data via RFC 6330 RaptorQ despite packet loss and reordering', async () => {
    const wasmBytes = readFileSync(resolve(__dirname, '../../public/wasm/raptorq.wasm'));
    initRaptorQFromBytes(wasmBytes);

    const payload = new Uint8Array(12_345);
    for (let i = 0; i < payload.length; i++) payload[i] = (i * 73 + 19) & 0xff;
    const expectedHash = await sha256Hex(payload);

    const packets = encodeRaptorQSegment(payload, 512, 40);
    // Drop first 20% of source packets and reverse order!
    const dropCount = Math.floor(packets.length * 0.2);
    const rx = packets.slice(dropCount).reverse();

    const decoder = new SegmentFountainDecoder(payload.length, 512);
    let recovered: Uint8Array | null = null;
    for (const pkt of rx) {
      const res = decoder.pushPacket(pkt);
      if (res) {
        recovered = res;
        break;
      }
    }
    decoder.dispose();

    expect(recovered).not.toBeNull();
    expect(await sha256Hex(recovered!)).toBe(expectedHash);
  });

  it('validates manifest structure, requires encryption, and rejects tampering', () => {
    const valid: TransferManifest = {
      protocolVersion: 1,
      transferId: toHex(new Uint8Array(16).fill(0xab)),
      createdAt: new Date().toISOString(),
      mode: 'optical',
      features: 31,
      segmentSize: 4 * 1024 * 1024,
      symbolSize: 1000,
      encrypted: true,
      kdf: {
        algorithm: 'argon2id',
        memoryKiB: 65536,
        iterations: 2,
        parallelism: 1,
        saltHex: 'c'.repeat(32),
      },
      totalPlainBytes: 100,
      totalEncodedBytes: 100,
      segmentCount: 1,
      bundleSha256: 'a'.repeat(64),
      files: [
        {
          index: 0,
          displayName: 'notes.txt',
          safeName: 'notes.txt',
          mimeType: 'text/plain',
          extension: 'txt',
          size: 100,
          encodedOffset: 0,
          encodedSize: 100,
          compression: 'none',
          sha256: 'b'.repeat(64),
        },
      ],
    };
    const okRes = parseManifestBytes(serializeManifest(valid));
    expect(okRes.ok).toBe(true);

    // Reject unencrypted Optical manifest
    const unencrypted = { ...valid, encrypted: false, kdf: null };
    expect(parseManifestBytes(new TextEncoder().encode(JSON.stringify(unencrypted))).ok).toBe(false);

    // Reject unencrypted Turbo manifest
    const unencryptedTurbo = { ...valid, mode: 'turbo', symbolSize: 0, encrypted: false, kdf: null };
    expect(parseManifestBytes(new TextEncoder().encode(JSON.stringify(unencryptedTurbo))).ok).toBe(false);

    // Tamper segmentCount
    const tampered = { ...valid, segmentCount: 99 };
    const badRes = parseManifestBytes(new TextEncoder().encode(JSON.stringify(tampered)));
    expect(badRes.ok).toBe(false);

    // Reject unsafe Argon2id KDF parameters (anti-DoS clamp)
    const bombKdf = { ...valid, kdf: { ...valid.kdf!, memoryKiB: 524288 } };
    expect(parseManifestBytes(new TextEncoder().encode(JSON.stringify(bombKdf))).ok).toBe(false);
    const highIter = { ...valid, kdf: { ...valid.kdf!, iterations: 20 } };
    expect(parseManifestBytes(new TextEncoder().encode(JSON.stringify(highIter))).ok).toBe(false);
  });

  it('blocks zstd decompression bombs and malformed pairing URIs', async () => {
    // Fake zstd header (magic 0xFD2FB528, single-segment 1-byte FCS = 250 bytes) vs manifest expecting 10 bytes
    const fakeBomb = new Uint8Array([0x28, 0xb5, 0x2f, 0xfd, 0x20, 250, 0, 0]);
    await expect(decompressBounded(fakeBomb, 10)).rejects.toThrow(/bomb guard/i);

    // Reject wrong version or truncated public key in pairing URI
    const badOffer = btoa(JSON.stringify({ v: 2, m: 'webrtc', tid: 'AAAA', pk: 'AAAA', sec: 'AAAA', sdp: 'x' }))
      .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
    expect(decodePairingUri(`photonshare://offer?data=${badOffer}`, 'offer')).toBeNull();
  });

  it('applies AIMD decrease on high loss and increase on clean frames', () => {
    const aimd = new AimdController(
      {
        fps: 12,
        minFps: 4,
        maxFps: 15,
        payloadBytes: 1024,
        minPayloadBytes: 256,
        maxPayloadBytes: 1400,
        gridCount: 2,
      },
      4,
    );

    // 4 poor frames -> multiplicative decrease
    let dec = null;
    for (let i = 0; i < 4; i++) {
      dec = aimd.record({ decodedOk: i === 0, dropped: true, latencyMs: 180, queueDepth: 3 });
    }
    expect(dec).not.toBeNull();
    expect(dec!.fps).toBeLessThan(12);
    expect(dec!.gridCount).toBe(1);

    // 4 clean frames -> additive increase
    const beforeFps = aimd.current.fps;
    let inc = null;
    for (let i = 0; i < 4; i++) {
      inc = aimd.record({ decodedOk: true, dropped: false, latencyMs: 25, queueDepth: 0 });
    }
    expect(inc).not.toBeNull();
    expect(inc!.fps).toBe(beforeFps + 1);
  });

  it('streams multi-segment bundles, verifies resume prefix SHA-256, and detects source changes', async () => {
    const aBytes = new Uint8Array(2100);
    for (let i = 0; i < aBytes.length; i++) aBytes[i] = (i * 37 + 5) & 0xff;
    const bBytes = new Uint8Array(1500);
    for (let i = 0; i < bBytes.length; i++) bBytes[i] = (i * 53 + 11) & 0xff;

    const f1 = new File([aBytes], 'photo.jpg', { type: 'image/jpeg' });
    const f2 = new File([bBytes], 'clip.mp4', { type: 'video/mp4' });
    const fixedTid = '0123456789abcdef0123456789abcdef';

    const bundle = await buildStreamingBundle([f1, f2], 'turbo', {
      transferIdHex: fixedTid,
      segmentSize: 1024,
    });
    expect(bundle.manifest.transferId).toBe(fixedTid);
    expect(bundle.manifest.segmentCount).toBe(4);

    // Collect full encoded bytes via streaming chunks
    const fullParts: Uint8Array[] = [];
    await bundle.forEachChunk(0, 256, async (_off, chunk) => {
      fullParts.push(chunk);
    });
    const full = new Uint8Array(bundle.manifest.totalEncodedBytes);
    let pos = 0;
    for (const p of fullParts) {
      full.set(p, pos);
      pos += p.length;
    }

    // Resume from mid-bundle offset must match exact tail and prefix SHA-256
    const resumeAt = 1337;
    expect(await bundle.computePrefixSha256(resumeAt)).toBe(await sha256Hex(full.slice(0, resumeAt)));
    const tailChunks: Uint8Array[] = [];
    await bundle.forEachChunk(resumeAt, 300, async (_off, chunk) => {
      tailChunks.push(chunk);
    });
    const tail = new Uint8Array(full.length - resumeAt);
    let tPos = 0;
    for (const c of tailChunks) {
      tail.set(c, tPos);
      tPos += c.length;
    }
    expect(tail).toEqual(full.slice(resumeAt));

    // Reusing saved transferId with identical source succeeds; tampered source rejects
    const resumed = await buildStreamingBundle([f1, f2], 'turbo', {
      transferIdHex: fixedTid,
      segmentSize: 1024,
      expectedManifest: bundle.manifest,
    });
    expect(resumed.manifest.bundleSha256).toBe(bundle.manifest.bundleSha256);

    const changed = new Uint8Array(aBytes);
    changed[10] ^= 0xff;
    await expect(
      buildStreamingBundle([new File([changed], 'photo.jpg', { type: 'image/jpeg' }), f2], 'turbo', {
        transferIdHex: fixedTid,
        segmentSize: 1024,
        expectedManifest: bundle.manifest,
      }),
    ).rejects.toThrow(/Source file changed/i);

    // Multi-segment streaming reconstruction succeeds cleanly and rejects corruption
    const segs: Uint8Array[] = [];
    for (let s = 0; s < bundle.manifest.segmentCount; s++) {
      segs.push(full.slice(s * 1024, Math.min((s + 1) * 1024, full.length)));
    }
    const ok = await reconstructAndVerifyFromSegments(
      bundle.manifest,
      async (i) => (segs[i] ? new Blob([new Uint8Array(segs[i])]) : null),
    );
    expect(ok.allVerified).toBe(true);
    expect(new Uint8Array(await ok.files[0].blob.arrayBuffer())).toEqual(aBytes);
    expect(new Uint8Array(await ok.files[1].blob.arrayBuffer())).toEqual(bBytes);

    // Segment 2 starts at byte 2048 (still inside file 0, which ends at 2100), so file 0 fails while file 1 stays verified
    const corruptSegs = segs.map((s) => new Uint8Array(s));
    corruptSegs[2][0] ^= 0x01;
    const bad = await reconstructAndVerifyFromSegments(
      bundle.manifest,
      async (i) => (corruptSegs[i] ? new Blob([corruptSegs[i]]) : null),
    );
    expect(bad.allVerified).toBe(false);
    expect(bad.files[0].verified).toBe(false);
    expect(bad.files[1].verified).toBe(true);
  });

  it('encodes max v40 Optical QR packet (2952 B, ECC L) into 177x177 matrix', () => {
    const pkt = new Uint8Array(2952);
    for (let i = 0; i < pkt.length; i++) pkt[i] = (i * 31 + 9) & 0xff;
    const mat = buildBinaryQrMatrix(pkt, 'L');
    expect(mat.size).toBe(177);
  });
});
