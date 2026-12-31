export function toHex(bytes: Uint8Array): string {
  let out = '';
  for (let i = 0; i < bytes.length; i++) {
    out += bytes[i].toString(16).padStart(2, '0');
  }
  return out;
}

export function fromHex(hex: string): Uint8Array {
  const clean = hex.trim().toLowerCase();
  if (clean.length % 2 !== 0) {
    throw new Error('Invalid hex length');
  }
  const out = new Uint8Array(clean.length / 2);
  for (let i = 0; i < out.length; i++) {
    const byte = Number.parseInt(clean.slice(i * 2, i * 2 + 2), 16);
    if (Number.isNaN(byte)) {
      throw new Error(`Invalid hex character at offset ${i * 2}`);
    }
    out[i] = byte;
  }
  return out;
}

export function toBase64Url(bytes: Uint8Array): string {
  let bin = '';
  for (let i = 0; i < bytes.length; i++) {
    bin += String.fromCharCode(bytes[i]);
  }
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

export function fromBase64Url(str: string): Uint8Array {
  const padded = str.replace(/-/g, '+').replace(/_/g, '/') + '==='.slice((str.length + 3) % 4);
  const bin = atob(padded);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) {
    out[i] = bin.charCodeAt(i);
  }
  return out;
}

export function concatBytes(...chunks: Uint8Array[]): Uint8Array {
  let total = 0;
  for (const c of chunks) total += c.length;
  const out = new Uint8Array(total);
  let off = 0;
  for (const c of chunks) {
    out.set(c, off);
    off += c.length;
  }
  return out;
}

export function bytesEqual(a: Uint8Array, b: Uint8Array): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a[i] ^ b[i];
  }
  return diff === 0;
}

export function randomBytes(length: number): Uint8Array {
  const out = new Uint8Array(length);
  crypto.getRandomValues(out);
  return out;
}

export function toArrayBuffer(bytes: Uint8Array): ArrayBuffer {
  const copy = new ArrayBuffer(bytes.byteLength);
  new Uint8Array(copy).set(bytes);
  return copy;
}

export function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return '0 B';
  if (bytes < 1024) return `${Math.round(bytes)} B`;
  const units = ['KB', 'MB', 'GB', 'TB'];
  let val = bytes / 1024;
  let idx = 0;
  while (val >= 1024 && idx < units.length - 1) {
    val /= 1024;
    idx++;
  }
  return `${val.toFixed(val >= 100 ? 0 : val >= 10 ? 1 : 2)} ${units[idx]}`;
}

export function formatDuration(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds < 0) return '—';
  if (seconds < 1) return '< 1 s';
  const s = Math.round(seconds);
  if (s < 60) return `${s} s`;
  const m = Math.floor(s / 60);
  const remS = s % 60;
  if (m < 60) return `${m}m ${remS}s`;
  const h = Math.floor(m / 60);
  return `${h}h ${m % 60}m`;
}

/**
 * Estimates total QR codes emitted per full Optical loop (before zstd compression),
 * matching OpticalFlow / MainActivity framing: 48 B envelope + 4 B RaptorQ header,
 * 65% repair symbols, and manifest interleaved every 10 data frames.
 */
export function estimateOpticalQrCount(
  totalPlainBytes: number,
  fileCount: number,
  payloadBytes: number,
  segmentBytes = 4 * 1024 * 1024,
  repairPercent = 65,
): { totalQrs: number; dataQrs: number; segmentCount: number } {
  const safeBytes = Math.max(0, totalPlainBytes);
  const rawMax = Math.max(128, Math.min(2904, payloadBytes - 48));
  const symbolSize = Math.max(16, Math.floor((rawMax - 4) / 4) * 4);
  const transportMax = symbolSize + 4;
  const fragChunk = Math.max(160, Math.min(1100, transportMax));
  const estManifestWire = 23 + 16 + 420 + Math.max(1, fileCount) * 240;
  const estManifestFrags = Math.max(1, Math.ceil(estManifestWire / fragChunk));
  const segmentCount = safeBytes === 0 ? 1 : Math.ceil(safeBytes / segmentBytes);

  let totalData = 0;
  let totalAll = 0;
  for (let i = 0; i < segmentCount; i++) {
    const segPlain = safeBytes === 0 ? 0 : Math.min(segmentBytes, safeBytes - i * segmentBytes);
    const encSegLen = segPlain + 16;
    const sourceSymbols = Math.max(1, Math.ceil(encSegLen / symbolSize));
    const repairSymbols = Math.max(2, Math.ceil((sourceSymbols * repairPercent) / 100));
    const dataQrs = sourceSymbols + repairSymbols;
    const manifestRepeats = Math.ceil(dataQrs / 10);
    totalData += dataQrs;
    totalAll += dataQrs + manifestRepeats * estManifestFrags;
  }
  return { totalQrs: totalAll, dataQrs: totalData, segmentCount };
}
