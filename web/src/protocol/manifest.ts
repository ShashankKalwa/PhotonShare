import {
  DEFAULT_MAX_FILE_SIZE_OPTICAL,
  DEFAULT_MAX_FILE_SIZE_TURBO,
  MAX_FILES_PER_BUNDLE,
  MAX_MANIFEST_BYTES,
  MAX_OPTICAL_SYMBOL_BYTES,
  MAX_SEGMENT_BYTES,
  MIN_OPTICAL_SYMBOL_BYTES,
  PROTOCOL_VERSION,
  type TransferMode,
} from './constants';
import { sanitizeDisplayName, sanitizeFilename } from './filename';

export interface Argon2Params {
  algorithm: 'argon2id';
  memoryKiB: number;
  iterations: number;
  parallelism: number;
  saltHex: string;
}

export interface ManifestFileEntry {
  index: number;
  displayName: string;
  safeName: string;
  mimeType: string;
  extension: string;
  size: number;
  encodedOffset: number;
  encodedSize: number;
  compression: 'none' | 'zstd';
  sha256: string;
}

export interface TransferManifest {
  protocolVersion: number;
  transferId: string; // 32 lowercase hex chars
  createdAt: string;
  mode: TransferMode;
  features: number;
  segmentSize: number;
  symbolSize: number;
  encrypted: boolean;
  kdf: Argon2Params | null;
  totalPlainBytes: number;
  totalEncodedBytes: number;
  segmentCount: number;
  bundleSha256: string;
  files: ManifestFileEntry[];
}

const HEX_32 = /^[0-9a-f]{32}$/;
const HEX_64 = /^[0-9a-f]{64}$/;

export function segmentLengthAt(totalEncodedBytes: number, segmentSize: number, segmentIndex: number): number {
  if (totalEncodedBytes === 0) return 0;
  const start = segmentIndex * segmentSize;
  if (start < 0 || start >= totalEncodedBytes) {
    throw new Error(`Segment index ${segmentIndex} out of bounds for size ${totalEncodedBytes}`);
  }
  return Math.min(segmentSize, totalEncodedBytes - start);
}

export function computeBundleCanonicalString(files: Pick<ManifestFileEntry, 'safeName' | 'size' | 'sha256'>[]): string {
  return files.map((f) => `${f.safeName}\0${f.size}\0${f.sha256}\n`).join('');
}

export function validateManifest(
  raw: unknown,
  opts?: { maxOpticalBytes?: number; maxTurboBytes?: number },
): { ok: true; manifest: TransferManifest } | { ok: false; message: string } {
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) {
    return { ok: false, message: 'Manifest must be a JSON object' };
  }
  const m = raw as Record<string, unknown>;
  if (m.protocolVersion !== PROTOCOL_VERSION) {
    return { ok: false, message: `Unsupported manifest protocol version: ${String(m.protocolVersion)}` };
  }
  if (typeof m.transferId !== 'string' || !HEX_32.test(m.transferId)) {
    return { ok: false, message: 'Invalid transferId format (expected 32 lowercase hex chars)' };
  }
  if (m.mode !== 'optical' && m.mode !== 'turbo') {
    return { ok: false, message: 'Invalid transfer mode' };
  }
  if (typeof m.features !== 'number' || !Number.isInteger(m.features) || m.features < 0 || m.features > 0xffff) {
    return { ok: false, message: 'Invalid features bitfield' };
  }
  if (typeof m.segmentSize !== 'number' || !Number.isInteger(m.segmentSize) || m.segmentSize < 1 || m.segmentSize > MAX_SEGMENT_BYTES) {
    return { ok: false, message: 'segmentSize out of bounds' };
  }
  if (m.mode === 'optical') {
    if (
      typeof m.symbolSize !== 'number' ||
      !Number.isInteger(m.symbolSize) ||
      m.symbolSize < MIN_OPTICAL_SYMBOL_BYTES ||
      m.symbolSize > MAX_OPTICAL_SYMBOL_BYTES
    ) {
      return { ok: false, message: 'symbolSize out of bounds for optical mode' };
    }
  } else if (typeof m.symbolSize !== 'number' || !Number.isInteger(m.symbolSize) || m.symbolSize < 0) {
    return { ok: false, message: 'Invalid symbolSize' };
  }
  if (typeof m.encrypted !== 'boolean') {
    return { ok: false, message: 'encrypted must be boolean' };
  }
  if (m.mode === 'optical' && !m.encrypted) {
    return { ok: false, message: 'Optical mode requires passphrase encryption' };
  }
  if (m.mode === 'turbo' && !m.encrypted) {
    return { ok: false, message: 'Turbo mode requires authenticated encryption' };
  }
  if (m.mode === 'optical') {
    const kdf = m.kdf as Record<string, unknown> | null;
    if (
      !kdf ||
      kdf.algorithm !== 'argon2id' ||
      typeof kdf.memoryKiB !== 'number' ||
      !Number.isInteger(kdf.memoryKiB) ||
      kdf.memoryKiB < 8192 ||
      kdf.memoryKiB > 131072 ||
      typeof kdf.iterations !== 'number' ||
      !Number.isInteger(kdf.iterations) ||
      kdf.iterations < 1 ||
      kdf.iterations > 8 ||
      typeof kdf.parallelism !== 'number' ||
      !Number.isInteger(kdf.parallelism) ||
      kdf.parallelism < 1 ||
      kdf.parallelism > 4 ||
      typeof kdf.saltHex !== 'string' ||
      !HEX_32.test(kdf.saltHex)
    ) {
      return { ok: false, message: 'Invalid Argon2id KDF parameters' };
    }
  }
  if (typeof m.bundleSha256 !== 'string' || !HEX_64.test(m.bundleSha256)) {
    return { ok: false, message: 'Invalid bundleSha256' };
  }
  if (!Array.isArray(m.files) || m.files.length === 0 || m.files.length > MAX_FILES_PER_BUNDLE) {
    return { ok: false, message: `files must contain 1..${MAX_FILES_PER_BUNDLE} entries` };
  }

  let expectedPlainTotal = 0;
  let expectedEncodedOffset = 0;
  const sanitizedFiles: ManifestFileEntry[] = [];

  for (let i = 0; i < m.files.length; i++) {
    const item = m.files[i] as Record<string, unknown>;
    if (!item || typeof item !== 'object') {
      return { ok: false, message: `Invalid file entry at index ${i}` };
    }
    if (typeof item.displayName !== 'string' || typeof item.safeName !== 'string') {
      return { ok: false, message: `Missing filename at index ${i}` };
    }
    if (typeof item.mimeType !== 'string' || item.mimeType.length > 128) {
      return { ok: false, message: `Invalid MIME type at index ${i}` };
    }
    if (typeof item.size !== 'number' || !Number.isSafeInteger(item.size) || item.size < 0) {
      return { ok: false, message: `Invalid file size at index ${i}` };
    }
    if (typeof item.encodedOffset !== 'number' || item.encodedOffset !== expectedEncodedOffset) {
      return { ok: false, message: `Invalid encodedOffset at index ${i}` };
    }
    if (typeof item.encodedSize !== 'number' || !Number.isSafeInteger(item.encodedSize) || item.encodedSize < 0) {
      return { ok: false, message: `Invalid encodedSize at index ${i}` };
    }
    if (item.compression !== 'none' && item.compression !== 'zstd') {
      return { ok: false, message: `Unsupported compression at index ${i}` };
    }
    if (typeof item.sha256 !== 'string' || !HEX_64.test(item.sha256)) {
      return { ok: false, message: `Invalid sha256 at index ${i}` };
    }
    expectedPlainTotal += item.size;
    expectedEncodedOffset += item.encodedSize;
    if (!Number.isSafeInteger(expectedPlainTotal) || !Number.isSafeInteger(expectedEncodedOffset)) {
      return { ok: false, message: 'Bundle size overflow' };
    }

    sanitizedFiles.push({
      index: i,
      displayName: sanitizeDisplayName(item.displayName),
      safeName: sanitizeFilename(item.safeName, i),
      mimeType: item.mimeType.trim() || 'application/octet-stream',
      extension: typeof item.extension === 'string' ? item.extension.slice(0, 16) : '',
      size: item.size,
      encodedOffset: item.encodedOffset,
      encodedSize: item.encodedSize,
      compression: item.compression,
      sha256: item.sha256,
    });
  }

  const maxAllowed =
    m.mode === 'optical'
      ? (opts?.maxOpticalBytes ?? DEFAULT_MAX_FILE_SIZE_OPTICAL)
      : (opts?.maxTurboBytes ?? DEFAULT_MAX_FILE_SIZE_TURBO);

  if (m.totalPlainBytes !== expectedPlainTotal || expectedPlainTotal > maxAllowed) {
    return { ok: false, message: 'totalPlainBytes mismatch or exceeds configured limit' };
  }
  if (m.totalEncodedBytes !== expectedEncodedOffset) {
    return { ok: false, message: 'totalEncodedBytes mismatch' };
  }
  const expectedSegments = expectedEncodedOffset === 0 ? 1 : Math.ceil(expectedEncodedOffset / m.segmentSize);
  if (m.segmentCount !== expectedSegments) {
    return { ok: false, message: `segmentCount mismatch: expected ${expectedSegments}, got ${String(m.segmentCount)}` };
  }

  return {
    ok: true,
    manifest: {
      protocolVersion: PROTOCOL_VERSION,
      transferId: m.transferId,
      createdAt: typeof m.createdAt === 'string' ? m.createdAt : new Date().toISOString(),
      mode: m.mode,
      features: m.features,
      segmentSize: m.segmentSize,
      symbolSize: m.symbolSize,
      encrypted: m.encrypted,
      kdf: m.kdf as Argon2Params | null,
      totalPlainBytes: expectedPlainTotal,
      totalEncodedBytes: expectedEncodedOffset,
      segmentCount: expectedSegments,
      bundleSha256: m.bundleSha256,
      files: sanitizedFiles,
    },
  };
}

export function serializeManifest(manifest: TransferManifest): Uint8Array {
  const bytes = new TextEncoder().encode(JSON.stringify(manifest));
  if (bytes.length > MAX_MANIFEST_BYTES) {
    throw new Error(`Manifest size ${bytes.length} exceeds limit ${MAX_MANIFEST_BYTES}`);
  }
  return bytes;
}

export function parseManifestBytes(bytes: Uint8Array, opts?: { maxOpticalBytes?: number; maxTurboBytes?: number }) {
  if (bytes.length > MAX_MANIFEST_BYTES) {
    return { ok: false as const, message: `Manifest exceeds ${MAX_MANIFEST_BYTES} bytes` };
  }
  try {
    const parsed: unknown = JSON.parse(new TextDecoder().decode(bytes));
    return validateManifest(parsed, opts);
  } catch (err) {
    return { ok: false as const, message: `Malformed manifest JSON: ${err instanceof Error ? err.message : String(err)}` };
  }
}
