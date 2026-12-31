import QRCode from 'qrcode';
import { prepareZXingModule, readBarcodes } from 'zxing-wasm/reader';
import type { QrEccLevel } from '../protocol/constants';

let zxingPrepared = false;

export function ensureZxingReady(wasmUrl = '/wasm/zxing_reader.wasm'): void {
  if (zxingPrepared) return;
  prepareZXingModule({
    overrides: {
      locateFile: (path: string) => (path.endsWith('.wasm') ? wasmUrl : path),
    },
    fireImmediately: false,
  });
  zxingPrepared = true;
}

export interface RenderedQrMatrix {
  size: number;
  data: Uint8Array;
}

/**
 * Generates raw QR module matrix using binary byte mode for minimal overhead.
 */
export function buildBinaryQrMatrix(payload: Uint8Array, ecc: QrEccLevel = 'L'): RenderedQrMatrix {
  const qr = QRCode.create([{ data: new Uint8ClampedArray(payload), mode: 'byte' }], {
    errorCorrectionLevel: ecc,
  });
  return { size: qr.modules.size, data: qr.modules.data as unknown as Uint8Array };
}

export function buildTextQrMatrix(text: string, ecc: QrEccLevel = 'M'): RenderedQrMatrix {
  const qr = QRCode.create(text, { errorCorrectionLevel: ecc });
  return { size: qr.modules.size, data: qr.modules.data as unknown as Uint8Array };
}

/**
 * Renders a QR matrix onto a canvas with strict integer module scaling,
 * zero anti-aliasing, and mandatory 4-module pure white quiet zone.
 */
export function drawQrMatrixToCanvas(
  canvas: HTMLCanvasElement,
  matrix: RenderedQrMatrix,
  moduleScalePx?: number,
  quietZoneModules = 4,
): void {
  const totalModules = matrix.size + quietZoneModules * 2;
  const scale = Math.max(2, Math.floor(moduleScalePx ?? (canvas.width > 0 ? canvas.width / totalModules : 6)));
  const px = totalModules * scale;
  if (canvas.width !== px || canvas.height !== px) {
    canvas.width = px;
    canvas.height = px;
  }
  const ctx = canvas.getContext('2d');
  if (!ctx) return;
  ctx.imageSmoothingEnabled = false;
  ctx.fillStyle = '#FFFFFF';
  ctx.fillRect(0, 0, px, px);
  ctx.fillStyle = '#000000';

  const { size, data } = matrix;
  // Horizontal run-length batching cuts Canvas fillRect calls by ~2-3x per QR frame
  for (let row = 0; row < size; row++) {
    const y = (row + quietZoneModules) * scale;
    const rowBase = row * size;
    let col = 0;
    while (col < size) {
      if (data[rowBase + col]) {
        const start = col;
        while (col < size && data[rowBase + col]) col++;
        ctx.fillRect((start + quietZoneModules) * scale, y, (col - start) * scale, scale);
      } else {
        col++;
      }
    }
  }
}

export interface DecodedQrItem {
  bytes: Uint8Array;
  text: string;
}

export interface FrameQualityMetrics {
  sharpness: number;
  glareFraction: number;
  meanLuma: number;
  lowLight: boolean;
  glareWarning: boolean;
  blurWarning: boolean;
}

export function analyzeFrameQuality(imageData: ImageData): FrameQualityMetrics {
  const { data, width, height } = imageData;
  const step = Math.max(2, Math.floor(Math.min(width, height) / 80));
  let lumaSum = 0;
  let glareCount = 0;
  let edgeSum = 0;
  let samples = 0;

  for (let y = step; y < height - step; y += step) {
    for (let x = step; x < width - step; x += step) {
      const i = (y * width + x) * 4;
      const r = data[i];
      const g = data[i + 1];
      const b = data[i + 2];
      const luma = 0.299 * r + 0.587 * g + 0.114 * b;
      lumaSum += luma;
      if (luma >= 248) glareCount++;

      const ri = (y * width + (x + step)) * 4;
      const bi = ((y + step) * width + x) * 4;
      const rl = 0.299 * data[ri] + 0.587 * data[ri + 1] + 0.114 * data[ri + 2];
      const bl = 0.299 * data[bi] + 0.587 * data[bi + 1] + 0.114 * data[bi + 2];
      edgeSum += Math.abs(rl - luma) + Math.abs(bl - luma);
      samples++;
    }
  }

  const meanLuma = samples > 0 ? lumaSum / samples : 128;
  const glareFraction = samples > 0 ? glareCount / samples : 0;
  const sharpness = samples > 0 ? edgeSum / samples : 0;

  return {
    sharpness,
    glareFraction,
    meanLuma,
    lowLight: meanLuma < 55,
    glareWarning: glareFraction > 0.12,
    blurWarning: sharpness < 10,
  };
}

export async function decodeQrFrames(
  imageData: ImageData,
  maxSymbols = 4,
  tryRotate = false,
): Promise<DecodedQrItem[]> {
  ensureZxingReady();
  const results = await readBarcodes(imageData, {
    formats: ['QRCode'],
    tryHarder: true,
    tryRotate,
    maxNumberOfSymbols: maxSymbols,
  });
  return results
    .filter((r) => r.isValid && (r.bytes?.length || r.text))
    .map((r) => ({
      bytes: r.bytes instanceof Uint8Array ? r.bytes : new TextEncoder().encode(r.text),
      text: r.text,
    }));
}
