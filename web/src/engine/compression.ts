import { init as initZstd, compress as zstdCompress, decompress as zstdDecompress } from '@bokuweb/zstd-wasm';
import { ALREADY_COMPRESSED_EXTENSIONS, COMPRESSION_MIN_RATIO } from '../protocol/constants';

let ready = false;
let initPromise: Promise<void> | null = null;

export async function ensureZstdReady(): Promise<void> {
  if (ready) return;
  if (!initPromise) {
    initPromise = (async () => {
      await initZstd();
      ready = true;
    })();
  }
  await initPromise;
}

export function shouldSkipCompression(extension: string, mimeType: string): boolean {
  if (ALREADY_COMPRESSED_EXTENSIONS.has(extension.toLowerCase())) return true;
  const lower = mimeType.toLowerCase();
  if (lower.startsWith('image/') && !lower.includes('svg')) return true;
  if (lower.startsWith('video/') || lower.startsWith('audio/')) return true;
  if (lower.includes('zip') || lower.includes('gzip') || lower.includes('zstd') || lower.includes('pdf')) return true;
  return false;
}

export async function compressIfWorthwhile(
  data: Uint8Array,
  extension: string,
  mimeType: string,
  level = 3,
): Promise<{ bytes: Uint8Array; compression: 'none' | 'zstd' }> {
  if (data.length < 256 || shouldSkipCompression(extension, mimeType)) {
    return { bytes: data, compression: 'none' };
  }
  try {
    await ensureZstdReady();
    const compressed = zstdCompress(data, level);
    if (compressed.length <= Math.floor(data.length * COMPRESSION_MIN_RATIO)) {
      return { bytes: compressed, compression: 'zstd' };
    }
  } catch {
    // Fall back safely to uncompressed if WASM unavailable
  }
  return { bytes: data, compression: 'none' };
}

/**
 * Parses the RFC 8878 Zstandard frame header to verify the declared uncompressed size
 * before allocating memory during decompression (blocks zstd bomb DoS attacks).
 */
function readZstdFrameContentSize(data: Uint8Array): number | null {
  if (data.length < 6) return null;
  const view = new DataView(data.buffer, data.byteOffset, data.byteLength);
  // Little-endian Zstd frame magic: 0xFD2FB528
  if (view.getUint32(0, true) !== 0xfd2fb528) return null;
  const fhd = data[4];
  const fcsFlag = (fhd >>> 6) & 0x03;
  const singleSegment = ((fhd >>> 5) & 0x01) === 1;
  const dictIdFlag = fhd & 0x03;
  const dictIdBytes = dictIdFlag === 3 ? 4 : dictIdFlag;
  const pos = 5 + (singleSegment ? 0 : 1) + dictIdBytes;
  const fcsBytes = fcsFlag === 0 ? (singleSegment ? 1 : 0) : (1 << fcsFlag);
  if (fcsBytes === 0 || pos + fcsBytes > data.length) return null;
  if (fcsBytes === 1) return data[pos];
  if (fcsBytes === 2) return view.getUint16(pos, true) + 256;
  if (fcsBytes === 4) return view.getUint32(pos, true);
  // 8-byte little-endian size (check safe JS integer bounds)
  const big = view.getBigUint64(pos, true);
  if (big > BigInt(Number.MAX_SAFE_INTEGER)) return Number.MAX_SAFE_INTEGER;
  return Number(big);
}

export async function decompressBounded(data: Uint8Array, expectedPlainSize: number): Promise<Uint8Array> {
  if (expectedPlainSize < 0 || !Number.isSafeInteger(expectedPlainSize)) {
    throw new Error('Invalid expected decompressed size');
  }
  const declared = readZstdFrameContentSize(data);
  if (declared !== null && declared !== expectedPlainSize) {
    throw new Error(`Zstd bomb guard: header declares ${declared} bytes, manifest expects ${expectedPlainSize}`);
  }
  if (declared === null && expectedPlainSize > 0 && data.length > 0 && expectedPlainSize / data.length > 1000) {
    throw new Error('Zstd bomb guard: unknown frame size with extreme compression ratio (>1000x)');
  }
  await ensureZstdReady();
  const out = zstdDecompress(data);
  if (out.length !== expectedPlainSize) {
    throw new Error(`Zstd decompressed size mismatch: got ${out.length}, expected ${expectedPlainSize}`);
  }
  return out;
}
