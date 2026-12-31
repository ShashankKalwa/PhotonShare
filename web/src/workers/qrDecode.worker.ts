/// <reference lib="webworker" />
import { analyzeFrameQuality, decodeQrFrames } from '../engine/qrEngine';

export interface DecodeWorkerRequest {
  id: number;
  imageData: ImageData;
  maxSymbols: number;
}

export interface DecodeWorkerResponse {
  id: number;
  ok: boolean;
  items: { bytes: Uint8Array; text: string }[];
  quality: ReturnType<typeof analyzeFrameQuality>;
  latencyMs: number;
  error?: string;
}

self.onmessage = async (ev: MessageEvent<DecodeWorkerRequest>) => {
  const { id, imageData, maxSymbols } = ev.data;
  const t0 = performance.now();
  try {
    const quality = analyzeFrameQuality(imageData);
    const items = await decodeQrFrames(imageData, maxSymbols);
    const latencyMs = performance.now() - t0;
    const msg: DecodeWorkerResponse = { id, ok: true, items, quality, latencyMs };
    (self as unknown as Worker).postMessage(msg);
  } catch (err) {
    const latencyMs = performance.now() - t0;
    const msg: DecodeWorkerResponse = {
      id,
      ok: false,
      items: [],
      quality: {
        sharpness: 0,
        glareFraction: 0,
        meanLuma: 0,
        lowLight: false,
        glareWarning: false,
        blurWarning: false,
      },
      latencyMs,
      error: err instanceof Error ? err.message : String(err),
    };
    (self as unknown as Worker).postMessage(msg);
  }
};
