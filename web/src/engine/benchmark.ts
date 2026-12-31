import type { QrEccLevel } from '../protocol/constants';
import { crc32c } from '../protocol/crc32c';
import { sha256Bytes } from '../protocol/crypto';
import { buildBinaryQrMatrix } from './qrEngine';
import { encodeRaptorQSegment, ensureRaptorQReady, SegmentFountainDecoder } from './raptorq';

export interface BenchmarkResultRow {
  category: 'RaptorQ' | 'QR Matrix' | 'Integrity';
  label: string;
  metric: string;
  value: string;
  notes: string;
}

export interface BenchmarkReport {
  ranAt: string;
  userAgent: string;
  hardwareConcurrency: number;
  rows: BenchmarkResultRow[];
}

export async function runInBrowserBenchmarks(
  onProgress?: (label: string) => void,
): Promise<BenchmarkReport> {
  const rows: BenchmarkResultRow[] = [];
  await ensureRaptorQReady();

  // 1. CRC-32C & SHA-256 throughput on 1 MiB buffer
  onProgress?.('Measuring CRC-32C & SHA-256 throughput…');
  const buf1m = new Uint8Array(1024 * 1024);
  for (let i = 0; i < buf1m.length; i++) buf1m[i] = (i * 131) & 0xff;

  const tCrc0 = performance.now();
  const crcVal = crc32c(buf1m);
  const crcMs = Math.max(0.05, performance.now() - tCrc0);
  rows.push({
    category: 'Integrity',
    label: 'CRC-32C (1 MiB)',
    metric: 'Throughput',
    value: `${(1000 / crcMs).toFixed(0)} MB/s`,
    notes: `${crcMs.toFixed(2)} ms (check 0x${crcVal.toString(16)})`,
  });

  const tSha0 = performance.now();
  await sha256Bytes(buf1m);
  const shaMs = Math.max(0.05, performance.now() - tSha0);
  rows.push({
    category: 'Integrity',
    label: 'SHA-256 (1 MiB)',
    metric: 'Throughput',
    value: `${(1000 / shaMs).toFixed(0)} MB/s`,
    notes: `${shaMs.toFixed(2)} ms (WebCrypto native)`,
  });

  // 2. RaptorQ encode/decode across payload sizes (128..2048 bytes -> clamped symbol sizes)
  const sampleSeg = buf1m.slice(0, 64 * 1024); // 64 KiB segment
  for (const symSize of [256, 512, 1024, 1400]) {
    onProgress?.(`Benchmarking RaptorQ symbol size ${symSize} B…`);
    const tEnc0 = performance.now();
    const packets = encodeRaptorQSegment(sampleSeg, symSize, 30);
    const encMs = Math.max(0.05, performance.now() - tEnc0);

    // Drop 15% source packets and reverse order to simulate realistic optical loss
    const dropped = Math.floor(packets.length * 0.15);
    const rx = packets.slice(dropped).reverse();
    const dec = new SegmentFountainDecoder(sampleSeg.length, symSize);
    const tDec0 = performance.now();
    let recovered: Uint8Array | null = null;
    let used = 0;
    for (const p of rx) {
      used++;
      const res = dec.pushPacket(p);
      if (res) {
        recovered = res;
        break;
      }
    }
    const decMs = Math.max(0.05, performance.now() - tDec0);
    dec.dispose();
    const ok = recovered !== null && recovered.length === sampleSeg.length;
    rows.push({
      category: 'RaptorQ',
      label: `64 KiB @ ${symSize} B`,
      metric: 'Encode / Decode',
      value: `${(64 / encMs).toFixed(1)} / ${(64 / decMs).toFixed(1)} MB/s`,
      notes: `${packets.length} pkts, recovered in ${used} (${ok ? 'OK' : 'FAIL'})`,
    });
  }

  // 3. QR matrix generation benchmark across payload 128..2048 B and ECC L/M/Q/H
  const eccLevels: QrEccLevel[] = ['L', 'M', 'Q', 'H'];
  for (const size of [128, 512, 1024, 1400, 2048]) {
    for (const ecc of eccLevels) {
      const payload = buf1m.slice(0, size);
      try {
        const t0 = performance.now();
        const mat = buildBinaryQrMatrix(payload, ecc);
        const dt = performance.now() - t0;
        rows.push({
          category: 'QR Matrix',
          label: `${size} B • ECC ${ecc}`,
          metric: 'Encode time',
          value: `${dt.toFixed(2)} ms`,
          notes: `${mat.size}×${mat.size} modules (V${Math.round((mat.size - 17) / 4)})`,
        });
      } catch {
        rows.push({
          category: 'QR Matrix',
          label: `${size} B • ECC ${ecc}`,
          metric: 'Capacity',
          value: 'Exceeds QR',
          notes: 'Over v40 limit for this ECC',
        });
      }
    }
  }

  return {
    ranAt: new Date().toISOString(),
    userAgent: typeof navigator !== 'undefined' ? navigator.userAgent : 'node',
    hardwareConcurrency: typeof navigator !== 'undefined' ? (navigator.hardwareConcurrency || 0) : 0,
    rows,
  };
}
