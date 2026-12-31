import { createSHA256 } from 'hash-wasm';
import { concatBytes, fromHex, randomBytes, toHex } from '../protocol/bytes';
import { DEFAULT_SEGMENT_BYTES, WEB_SUPPORTED_FEATURES, type TransferMode } from '../protocol/constants';
import { deriveOpticalKeysFromPassphrase, sha256Hex } from '../protocol/crypto';
import { getExtension, sanitizeDisplayName, sanitizeFilename } from '../protocol/filename';
import {
  computeBundleCanonicalString,
  segmentLengthAt,
  type Argon2Params,
  type ManifestFileEntry,
  type TransferManifest,
} from '../protocol/manifest';
import { compressIfWorthwhile, decompressBounded, shouldSkipCompression } from './compression';

const STREAM_HASH_SLICE_BYTES = 1024 * 1024; // 1 MiB
const MAX_STREAM_COMPRESS_BYTES = 16 * 1024 * 1024; // 16 MiB
const MAX_ZSTD_ENCODED_BYTES = 32 * 1024 * 1024;
const MAX_ZSTD_PLAIN_BYTES = 64 * 1024 * 1024;

export interface BuiltBundle {
  manifest: TransferManifest;
  transferIdBytes: Uint8Array;
  encodedPayload: Uint8Array;
  sourceDigestHex: string;
  opticalKeys: { segmentKey: Uint8Array; manifestKey: Uint8Array } | null;
}

export async function buildBundleFromFiles(
  files: File[],
  mode: TransferMode,
  opts: {
    symbolSize: number;
    segmentSize?: number;
    passphrase?: string;
  },
): Promise<BuiltBundle> {
  if (files.length === 0) throw new Error('No files selected');
  const transferIdBytes = randomBytes(16);
  const transferId = toHex(transferIdBytes);
  const segmentSize = opts.segmentSize ?? DEFAULT_SEGMENT_BYTES;

  const chunks: Uint8Array[] = [];
  const entries: ManifestFileEntry[] = [];
  let plainTotal = 0;
  let encodedOffset = 0;

  for (let i = 0; i < files.length; i++) {
    const file = files[i];
    const raw = new Uint8Array(await file.arrayBuffer());
    const ext = getExtension(file.name);
    const mime = file.type || 'application/octet-stream';
    const fileSha = await sha256Hex(raw);
    const compressed = await compressIfWorthwhile(raw, ext, mime);

    chunks.push(compressed.bytes);
    entries.push({
      index: i,
      displayName: sanitizeDisplayName(file.name),
      safeName: sanitizeFilename(file.name, i),
      mimeType: mime,
      extension: ext,
      size: raw.length,
      encodedOffset,
      encodedSize: compressed.bytes.length,
      compression: compressed.compression,
      sha256: fileSha,
    });
    plainTotal += raw.length;
    encodedOffset += compressed.bytes.length;
  }

  const encodedPayload = concatBytes(...chunks);
  const segmentCount = encodedOffset === 0 ? 1 : Math.ceil(encodedOffset / segmentSize);
  const bundleCanonical = new TextEncoder().encode(computeBundleCanonicalString(entries));
  const bundleSha256 = await sha256Hex(bundleCanonical);
  const sourceDigestHex = await sha256Hex(encodedPayload);

  let kdf: Argon2Params | null = null;
  let opticalKeys: BuiltBundle['opticalKeys'] = null;
  if (mode === 'optical' && !opts.passphrase?.trim()) {
    throw new Error('Optical mode requires a passphrase — there is no unencrypted Optical path.');
  }
  const encrypted = true;

  if (mode === 'optical') {
    const salt = randomBytes(16);
    const derived = await deriveOpticalKeysFromPassphrase(opts.passphrase!.trim(), salt, transferIdBytes);
    kdf = derived.kdfParams;
    opticalKeys = { segmentKey: derived.segmentKey, manifestKey: derived.manifestKey };
  }

  const manifest: TransferManifest = {
    protocolVersion: 1,
    transferId,
    createdAt: new Date().toISOString(),
    mode,
    features: WEB_SUPPORTED_FEATURES,
    segmentSize,
    symbolSize: mode === 'optical' ? opts.symbolSize : 0,
    encrypted,
    kdf,
    totalPlainBytes: plainTotal,
    totalEncodedBytes: encodedOffset,
    segmentCount,
    bundleSha256,
    files: entries,
  };

  return { manifest, transferIdBytes, encodedPayload, sourceDigestHex, opticalKeys };
}

export interface ReconstructedFile {
  entry: ManifestFileEntry;
  bytes: Uint8Array;
  verified: boolean;
  actualSha256: string;
}

export async function reconstructAndVerifyBundle(
  manifest: TransferManifest,
  encodedPayload: Uint8Array,
): Promise<{ files: ReconstructedFile[]; allVerified: boolean; bundleSha256Match: boolean }> {
  if (encodedPayload.length !== manifest.totalEncodedBytes) {
    throw new Error(`Incomplete bundle: got ${encodedPayload.length} bytes, expected ${manifest.totalEncodedBytes}`);
  }

  const files: ReconstructedFile[] = [];
  let allVerified = true;

  for (const entry of manifest.files) {
    const slice = encodedPayload.slice(entry.encodedOffset, entry.encodedOffset + entry.encodedSize);
    const plain =
      entry.compression === 'zstd' ? await decompressBounded(slice, entry.size) : slice;
    const actualSha256 = await sha256Hex(plain);
    const verified = plain.length === entry.size && actualSha256 === entry.sha256;
    if (!verified) allVerified = false;
    files.push({ entry, bytes: plain, verified, actualSha256 });
  }

  const actualBundleSha = await sha256Hex(
    new TextEncoder().encode(computeBundleCanonicalString(manifest.files)),
  );
  const bundleSha256Match = actualBundleSha === manifest.bundleSha256;

  return { files, allVerified: allVerified && bundleSha256Match, bundleSha256Match };
}

// ---------- True Streaming Bundle I/O (bounded memory for multi-GB Turbo transfers) ----------

export type StreamingBundleSlice =
  | { kind: 'file'; file: File; size: number }
  | { kind: 'bytes'; bytes: Uint8Array; size: number };

export interface StreamingBundle {
  manifest: TransferManifest;
  transferIdBytes: Uint8Array;
  slices: StreamingBundleSlice[];
  forEachChunk: (
    startOffset: number,
    chunkSize: number,
    onChunk: (offset: number, chunk: Uint8Array) => Promise<void>,
  ) => Promise<void>;
  computePrefixSha256: (length: number) => Promise<string>;
}

async function sha256BlobIncremental(blob: Blob): Promise<string> {
  const hasher = await createSHA256();
  hasher.init();
  for (let off = 0; off < blob.size; off += STREAM_HASH_SLICE_BYTES) {
    const end = Math.min(off + STREAM_HASH_SLICE_BYTES, blob.size);
    const buf = new Uint8Array(await blob.slice(off, end).arrayBuffer());
    hasher.update(buf);
  }
  return hasher.digest('hex');
}

export async function buildStreamingBundle(
  files: File[],
  mode: TransferMode,
  opts: {
    transferIdHex?: string;
    symbolSize?: number;
    segmentSize?: number;
    expectedManifest?: TransferManifest | null;
  } = {},
): Promise<StreamingBundle> {
  if (files.length === 0) throw new Error('No files selected');
  const reuseHex = opts.transferIdHex?.toLowerCase();
  const transferIdBytes =
    reuseHex && /^[0-9a-f]{32}$/.test(reuseHex) ? fromHex(reuseHex) : randomBytes(16);
  const transferId = toHex(transferIdBytes);
  const segmentSize = opts.segmentSize ?? DEFAULT_SEGMENT_BYTES;

  const slices: StreamingBundleSlice[] = [];
  const entries: ManifestFileEntry[] = [];
  let plainTotal = 0;
  let encodedOffset = 0;

  for (let i = 0; i < files.length; i++) {
    const file = files[i];
    const ext = getExtension(file.name);
    const mime = file.type || 'application/octet-stream';
    const fileSha = await sha256BlobIncremental(file);
    const canCompress =
      file.size >= 256 &&
      file.size <= MAX_STREAM_COMPRESS_BYTES &&
      !shouldSkipCompression(ext, mime);

    let encSize = file.size;
    let compression: 'none' | 'zstd' = 'none';
    if (canCompress) {
      const raw = new Uint8Array(await file.arrayBuffer());
      const comp = await compressIfWorthwhile(raw, ext, mime);
      if (comp.compression === 'zstd') {
        slices.push({ kind: 'bytes', bytes: comp.bytes, size: comp.bytes.length });
        encSize = comp.bytes.length;
        compression = 'zstd';
      } else {
        slices.push({ kind: 'file', file, size: file.size });
      }
    } else {
      slices.push({ kind: 'file', file, size: file.size });
    }

    entries.push({
      index: i,
      displayName: sanitizeDisplayName(file.name),
      safeName: sanitizeFilename(file.name, i),
      mimeType: mime,
      extension: ext,
      size: file.size,
      encodedOffset,
      encodedSize: encSize,
      compression,
      sha256: fileSha,
    });
    plainTotal += file.size;
    encodedOffset += encSize;
  }

  const segmentCount = encodedOffset === 0 ? 1 : Math.ceil(encodedOffset / segmentSize);
  const bundleCanonical = new TextEncoder().encode(computeBundleCanonicalString(entries));
  const bundleSha256 = await sha256Hex(bundleCanonical);

  if (opts.expectedManifest) {
    const prev = opts.expectedManifest;
    const filesMatch =
      prev.files.length === entries.length &&
      prev.files.every((p, idx) => p.size === entries[idx].size && p.sha256 === entries[idx].sha256);
    if (
      !filesMatch ||
      prev.bundleSha256 !== bundleSha256 ||
      prev.totalEncodedBytes !== encodedOffset
    ) {
      throw new Error('Source file changed since pause. Start a new transfer.');
    }
  }

  const manifest: TransferManifest = {
    protocolVersion: 1,
    transferId,
    createdAt: new Date().toISOString(),
    mode,
    features: WEB_SUPPORTED_FEATURES,
    segmentSize,
    symbolSize: mode === 'optical' ? (opts.symbolSize ?? 0) : 0,
    encrypted: true,
    kdf: null,
    totalPlainBytes: plainTotal,
    totalEncodedBytes: encodedOffset,
    segmentCount,
    bundleSha256,
    files: entries,
  };

  const forEachChunk: StreamingBundle['forEachChunk'] = async (startOffset, chunkSize, onChunk) => {
    let globalOff = 0;
    let skipGlobal = Math.max(0, startOffset);
    for (const slice of slices) {
      if (skipGlobal >= globalOff + slice.size) {
        globalOff += slice.size;
        continue;
      }
      const startInSlice = Math.max(0, skipGlobal - globalOff);
      for (let local = startInSlice; local < slice.size; local += chunkSize) {
        const end = Math.min(local + chunkSize, slice.size);
        const chunk =
          slice.kind === 'bytes'
            ? slice.bytes.slice(local, end)
            : new Uint8Array(await slice.file.slice(local, end).arrayBuffer());
        await onChunk(globalOff + local, chunk);
      }
      globalOff += slice.size;
      skipGlobal = Math.max(skipGlobal, globalOff);
    }
  };

  const computePrefixSha256: StreamingBundle['computePrefixSha256'] = async (length) => {
    if (length <= 0) return '';
    if (length > encodedOffset) throw new Error('Requested prefix exceeds bundle length');
    const hasher = await createSHA256();
    hasher.init();
    let remaining = length;
    for (const slice of slices) {
      if (remaining <= 0) break;
      const take = Math.min(remaining, slice.size);
      for (let local = 0; local < take; local += STREAM_HASH_SLICE_BYTES) {
        const end = Math.min(local + STREAM_HASH_SLICE_BYTES, take);
        const buf =
          slice.kind === 'bytes'
            ? slice.bytes.subarray(local, end)
            : new Uint8Array(await slice.file.slice(local, end).arrayBuffer());
        hasher.update(buf);
      }
      remaining -= take;
    }
    return hasher.digest('hex');
  };

  return { manifest, transferIdBytes, slices, forEachChunk, computePrefixSha256 };
}

export interface ReconstructedBlobFile {
  entry: ManifestFileEntry;
  blob: Blob;
  verified: boolean;
  actualSha256: string;
}

export async function reconstructAndVerifyFromSegments(
  manifest: TransferManifest,
  readSegmentBlob: (segmentIndex: number) => Promise<Blob | null>,
): Promise<{ files: ReconstructedBlobFile[]; allVerified: boolean; bundleSha256Match: boolean }> {
  const segCache = { idx: -1, blob: null as Blob | null };
  const loadSeg = async (idx: number): Promise<Blob | null> => {
    if (segCache.idx === idx && segCache.blob) return segCache.blob;
    const blob = await readSegmentBlob(idx);
    segCache.idx = idx;
    segCache.blob = blob;
    return blob;
  };

  const files: ReconstructedBlobFile[] = [];
  let allVerified = true;

  for (const entry of manifest.files) {
    if (entry.encodedSize === 0 && entry.compression === 'none') {
      const emptySha = await sha256Hex(new Uint8Array(0));
      const verified = entry.size === 0 && emptySha === entry.sha256;
      if (!verified) allVerified = false;
      files.push({
        entry,
        blob: new Blob([], { type: entry.mimeType || 'application/octet-stream' }),
        verified,
        actualSha256: emptySha,
      });
      continue;
    }

    const startSeg = Math.floor(entry.encodedOffset / manifest.segmentSize);
    const endByte = entry.encodedOffset + entry.encodedSize;
    const endSeg = Math.floor((endByte - 1) / manifest.segmentSize);

    if (entry.compression === 'zstd') {
      if (entry.encodedSize > MAX_ZSTD_ENCODED_BYTES || entry.size > MAX_ZSTD_PLAIN_BYTES) {
        allVerified = false;
        files.push({ entry, blob: new Blob([]), verified: false, actualSha256: '' });
        continue;
      }
      try {
        const chunks: Uint8Array[] = [];
        for (let s = startSeg; s <= endSeg; s++) {
          const segBlob = await loadSeg(s);
          const expectedSegLen = segmentLengthAt(manifest.totalEncodedBytes, manifest.segmentSize, s);
          if (!segBlob || segBlob.size < expectedSegLen) {
            throw new Error(`Missing or truncated segment ${s}`);
          }
          const segBase = s * manifest.segmentSize;
          const localStart = Math.max(0, entry.encodedOffset - segBase);
          const localEnd = Math.min(expectedSegLen, endByte - segBase);
          chunks.push(new Uint8Array(await segBlob.slice(localStart, localEnd).arrayBuffer()));
        }
        const compressed = concatBytes(...chunks);
        const plain = await decompressBounded(compressed, entry.size);
        const actualSha256 = await sha256Hex(plain);
        const verified = plain.length === entry.size && actualSha256 === entry.sha256;
        if (!verified) allVerified = false;
        files.push({
          entry,
          blob: verified ? new Blob([new Uint8Array(plain)], { type: entry.mimeType || 'application/octet-stream' }) : new Blob([]),
          verified,
          actualSha256,
        });
      } catch {
        allVerified = false;
        files.push({ entry, blob: new Blob([]), verified: false, actualSha256: '' });
      }
      continue;
    }

    // Uncompressed streaming path: hash incrementally and slice OPFS/IDB Blobs directly
    try {
      const hasher = await createSHA256();
      hasher.init();
      const parts: Blob[] = [];
      let totalCollected = 0;

      for (let s = startSeg; s <= endSeg; s++) {
        const segBlob = await loadSeg(s);
        const expectedSegLen = segmentLengthAt(manifest.totalEncodedBytes, manifest.segmentSize, s);
        if (!segBlob || segBlob.size < expectedSegLen) {
          throw new Error(`Missing or truncated segment ${s}`);
        }
        const segBase = s * manifest.segmentSize;
        const localStart = Math.max(0, entry.encodedOffset - segBase);
        const localEnd = Math.min(expectedSegLen, endByte - segBase);
        const partBlob = segBlob.slice(localStart, localEnd);
        parts.push(partBlob);
        totalCollected += partBlob.size;

        for (let off = 0; off < partBlob.size; off += STREAM_HASH_SLICE_BYTES) {
          const sliceEnd = Math.min(off + STREAM_HASH_SLICE_BYTES, partBlob.size);
          const buf = new Uint8Array(await partBlob.slice(off, sliceEnd).arrayBuffer());
          hasher.update(buf);
        }
      }

      const actualSha256 = hasher.digest('hex');
      const verified = totalCollected === entry.size && actualSha256 === entry.sha256;
      if (!verified) allVerified = false;
      files.push({
        entry,
        blob: verified ? new Blob(parts, { type: entry.mimeType || 'application/octet-stream' }) : new Blob([]),
        verified,
        actualSha256,
      });
    } catch {
      allVerified = false;
      files.push({ entry, blob: new Blob([]), verified: false, actualSha256: '' });
    }
  }

  const actualBundleSha = await sha256Hex(
    new TextEncoder().encode(computeBundleCanonicalString(manifest.files)),
  );
  const bundleSha256Match = actualBundleSha === manifest.bundleSha256;

  return { files, allVerified: allVerified && bundleSha256Match, bundleSha256Match };
}
