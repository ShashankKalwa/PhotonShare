#!/usr/bin/env node
import { readFileSync, writeFileSync } from 'node:fs';
import { resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { webcrypto } from 'node:crypto';
import { performance } from 'node:perf_hooks';
import { createRequire } from 'node:module';
import {
  initSync,
  encode_packets,
  RaptorQDecoder,
} from '../node_modules/@raptorqr/raptorq-wasm/src/index.js';

const __dirname = dirname(fileURLToPath(import.meta.url));
const require = createRequire(import.meta.url);
const QRCode = require('qrcode');

// CRC-32C
const table = new Uint32Array(256);
for (let i = 0; i < 256; i++) {
  let c = i;
  for (let j = 0; j < 8; j++) c = (c & 1) ? (0x82f63b78 ^ (c >>> 1)) : (c >>> 1);
  table[i] = c >>> 0;
}
function crc32c(bytes) {
  let crc = 0xffffffff;
  for (let i = 0; i < bytes.length; i++) crc = table[(crc ^ bytes[i]) & 0xff] ^ (crc >>> 8);
  return (crc ^ 0xffffffff) >>> 0;
}

const wasmBytes = readFileSync(resolve(__dirname, '../public/wasm/raptorq.wasm'));
initSync({ module: wasmBytes });

const buf1m = new Uint8Array(1024 * 1024);
for (let i = 0; i < buf1m.length; i++) buf1m[i] = (i * 131 + 17) & 0xff;

const results = {
  ranAt: new Date().toISOString(),
  environment: `Node ${process.version} on ${process.platform}/${process.arch}`,
  note: 'Software codec & QR matrix benchmarks only. Physical camera-to-screen throughput is untested in headless CI.',
  integrity: [],
  raptorq: [],
  qrMatrix: [],
};

// Integrity benchmarks
const tc0 = performance.now();
const crcOut = crc32c(buf1m);
const tcMs = Math.max(0.05, performance.now() - tc0);
results.integrity.push({ op: 'CRC-32C (1 MiB)', ms: +tcMs.toFixed(2), mbPerSec: +(1000 / tcMs).toFixed(1), check: `0x${crcOut.toString(16)}` });

const ts0 = performance.now();
await webcrypto.subtle.digest('SHA-256', buf1m);
const tsMs = Math.max(0.05, performance.now() - ts0);
results.integrity.push({ op: 'SHA-256 (1 MiB)', ms: +tsMs.toFixed(2), mbPerSec: +(1000 / tsMs).toFixed(1) });

// RaptorQ benchmarks (64 KiB segment, 15% loss + reversed order)
const seg = buf1m.slice(0, 64 * 1024);
for (const symSize of [128, 256, 512, 1024, 1400]) {
  const te0 = performance.now();
  const pkts = encode_packets(seg, symSize, 30);
  const teMs = Math.max(0.05, performance.now() - te0);

  const drop = Math.floor(pkts.length * 0.15);
  const rx = pkts.slice(drop).reverse();
  const dec = new RaptorQDecoder(seg.length, symSize);
  const td0 = performance.now();
  let recovered = null;
  let used = 0;
  for (const p of rx) {
    used++;
    const res = dec.push(p);
    if (res) { recovered = res; break; }
  }
  const tdMs = Math.max(0.05, performance.now() - td0);
  dec.free();
  results.raptorq.push({
    symbolBytes: symSize,
    segmentBytes: seg.length,
    totalPackets: pkts.length,
    packetsNeeded: used,
    encodeMs: +teMs.toFixed(2),
    encodeMbPerSec: +(64 / teMs).toFixed(2),
    decodeMs: +tdMs.toFixed(2),
    decodeMbPerSec: +(64 / tdMs).toFixed(2),
    exactMatch: Boolean(recovered && recovered.length === seg.length),
  });
}

// QR capacity & encode latency matrix (128..2048 B, ECC L/M/Q/H)
for (const size of [128, 256, 512, 1024, 1400, 1800, 2048]) {
  for (const ecc of ['L', 'M', 'Q', 'H']) {
    const payload = buf1m.slice(0, size);
    try {
      const t0 = performance.now();
      const qr = QRCode.create([{ data: new Uint8ClampedArray(payload), mode: 'byte' }], { errorCorrectionLevel: ecc });
      const ms = performance.now() - t0;
      results.qrMatrix.push({
        bytes: size,
        ecc,
        ok: true,
        version: Math.round((qr.modules.size - 17) / 4),
        modules: qr.modules.size,
        encodeMs: +ms.toFixed(2),
      });
    } catch {
      results.qrMatrix.push({ bytes: size, ecc, ok: false, reason: 'Exceeds QR v40 capacity' });
    }
  }
}

const outFile = resolve(__dirname, '../../docs/benchmark-results.json');
writeFileSync(outFile, JSON.stringify(results, null, 2) + '\n', 'utf8');
console.log(JSON.stringify(results, null, 2));
