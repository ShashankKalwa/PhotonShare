import initRaptorQ, {
  initSync,
  encode_packets,
  RaptorQDecoder,
} from '@raptorqr/raptorq-wasm';

let initialized = false;
let initPromise: Promise<void> | null = null;

export async function ensureRaptorQReady(wasmUrl = '/wasm/raptorq.wasm'): Promise<void> {
  if (initialized) return;
  if (!initPromise) {
    initPromise = (async () => {
      await initRaptorQ({ module_or_path: wasmUrl });
      initialized = true;
    })();
  }
  await initPromise;
}

export function initRaptorQFromBytes(wasmBytes: Uint8Array): void {
  if (initialized) return;
  initSync({ module: wasmBytes });
  initialized = true;
}

export function encodeRaptorQSegment(
  data: Uint8Array,
  maxSymbolPayloadBytes: number,
  repairPercent = 40,
): Uint8Array[] {
  if (!initialized) {
    throw new Error('RaptorQ WASM not initialized. Call ensureRaptorQReady() first.');
  }
  const packets = encode_packets(data, maxSymbolPayloadBytes, repairPercent);
  return packets.map((p) => (p instanceof Uint8Array ? p : new Uint8Array(p as ArrayBufferLike)));
}

export class SegmentFountainDecoder {
  private decoder: RaptorQDecoder;
  public readonly segmentLength: number;
  public readonly maxSymbolPayloadBytes: number;
  public readonly estimatedSourceSymbols: number;
  private decodedBytes: Uint8Array | null = null;
  private uniquePackets = 0;

  constructor(segmentLength: number, maxSymbolPayloadBytes: number) {
    if (!initialized) {
      throw new Error('RaptorQ WASM not initialized. Call ensureRaptorQReady() first.');
    }
    this.segmentLength = segmentLength;
    this.maxSymbolPayloadBytes = maxSymbolPayloadBytes;
    this.estimatedSourceSymbols = Math.max(1, Math.ceil(segmentLength / Math.max(1, maxSymbolPayloadBytes - 4)));
    this.decoder = new RaptorQDecoder(segmentLength, maxSymbolPayloadBytes);
  }

  get isComplete(): boolean {
    return this.decodedBytes !== null;
  }

  get packetsAccepted(): number {
    return this.uniquePackets;
  }

  /** Estimated fraction in [0, 1] before actual Gaussian elimination finishes. */
  get estimatedProgress(): number {
    if (this.decodedBytes !== null) return 1;
    return Math.min(0.98, this.uniquePackets / this.estimatedSourceSymbols);
  }

  pushPacket(serializedPacket: Uint8Array): Uint8Array | null {
    if (this.decodedBytes !== null) return this.decodedBytes;
    this.uniquePackets++;
    const result = this.decoder.push(serializedPacket);
    if (result) {
      this.decodedBytes = result instanceof Uint8Array ? result : new Uint8Array(result as ArrayBufferLike);
      return this.decodedBytes;
    }
    return null;
  }

  dispose(): void {
    try {
      this.decoder.free();
    } catch {
      // ignore double free
    }
  }
}
