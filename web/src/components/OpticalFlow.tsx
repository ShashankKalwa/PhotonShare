import { useCallback, useEffect, useRef, useState } from 'react';
import {
  Camera,
  CheckCircle2,
  Download,
  Lock,
  Maximize2,
  Minimize2,
  Pause,
  Play,
  QrCode,
  ShieldAlert,
  Square,
  XCircle,
} from 'lucide-react';
import {
  MAX_INVALID_PER_SEC,
  MAX_OPTICAL_SYMBOL_BYTES,
  OPTICAL_ENVELOPE_OVERHEAD,
  OPTICAL_PRESETS,
  PacketFlags,
  PacketType,
  type OpticalPresetName,
  type QrEccLevel,
} from '../protocol/constants';
import { bytesEqual, concatBytes, estimateOpticalQrCount, formatBytes, fromHex, toHex } from '../protocol/bytes';
import { crc32c } from '../protocol/crc32c';
import {
  aesGcmDecrypt,
  aesGcmEncrypt,
  deriveOpticalKeysFromPassphrase,
  makeOpticalNonce,
} from '../protocol/crypto';
import { parseManifestBytes, segmentLengthAt, serializeManifest, type TransferManifest } from '../protocol/manifest';
import {
  buildOpticalAad,
  decodeOpticalPacket,
  decodeReverseFeedback,
  encodeOpticalPacket,
  encodeReverseFeedback,
  isSegmentMarkedComplete,
  markSegmentCompleteInBitmap,
  type OpticalPacket,
} from '../protocol/packets';
import { RateLimiter } from '../engine/adaptation';
import { buildBundleFromFiles, reconstructAndVerifyBundle, type BuiltBundle, type ReconstructedFile } from '../engine/bundle';
import { checkFreeStorageForTransfer } from '../engine/capabilities';
import { logEvent } from '../engine/logger';
import {
  buildBinaryQrMatrix,
  decodeQrFrames,
  drawQrMatrixToCanvas,
  type FrameQualityMetrics,
  type RenderedQrMatrix,
} from '../engine/qrEngine';
import { encodeRaptorQSegment, ensureRaptorQReady, SegmentFountainDecoder } from '../engine/raptorq';
import type { AppSettings } from '../engine/settings';
import {
  deleteSessionAndData,
  getSegmentBytes,
  putSegmentBytes,
  saveHistoryReport,
  saveSession,
  triggerBrowserDownload,
} from '../engine/storage';
import type { DecodeWorkerResponse } from '../workers/qrDecode.worker';

export type OpticalRole = 'sender' | 'receiver';

interface OpticalFlowProps {
  role: OpticalRole;
  files: File[];
  settings: AppSettings;
  calibrateOnly?: boolean;
  onUpdateSettings: (next: AppSettings) => void;
  onDoneHome: () => void;
  onBackRole: () => void;
  onTitleChange: (title: string) => void;
  onWideMode: (wide: boolean) => void;
  onTransferActive: (active: boolean) => void;
}

type OpticalStep =
  | 'set_passphrase'
  | 'sending'
  | 'skip_segments'
  | 'scan_completion'
  | 'not_confirmed'
  | 'stopped_unconfirmed'
  | 'finished_tx'
  | 'rx_passphrase'
  | 'rx_permission'
  | 'rx_perm_denied'
  | 'rx_scan'
  | 'rx_stats'
  | 'rx_recovery'
  | 'rx_wrong_passphrase'
  | 'rx_approve'
  | 'rx_low_storage'
  | 'rx_verifying'
  | 'rx_verified'
  | 'rx_partial'
  | 'rx_failed'
  | 'calibrate'
  | 'paused'
  | 'cancel_confirm';

function isRiskyExtension(ext: string): boolean {
  return ['apk', 'exe', 'msi', 'bat', 'cmd', 'sh', 'ps1', 'js', 'jar', 'dmg'].includes(ext.toLowerCase());
}

export function OpticalFlow({
  role,
  files,
  settings,
  calibrateOnly = false,
  onUpdateSettings,
  onDoneHome,
  onTitleChange,
  onWideMode,
  onTransferActive,
}: OpticalFlowProps) {
  const [step, setStep] = useState<OpticalStep>(
    calibrateOnly ? 'calibrate' : role === 'sender' ? 'set_passphrase' : 'rx_passphrase',
  );
  const [pass1, setPass1] = useState('');
  const [pass2, setPass2] = useState('');
  const [passErr, setPassErr] = useState<string | null>(null);
  const [preparing, setPreparing] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  // Sender state
  const [presetName, setPresetName] = useState<OpticalPresetName>(settings.opticalPreset);
  const [payloadBytes, setPayloadBytes] = useState(settings.opticalPayloadBytes);
  const [ecc, setEcc] = useState<QrEccLevel>(settings.opticalEcc);
  const [fps, setFps] = useState(settings.opticalFps);
  const [gridCount, setGridCount] = useState<1 | 2 | 4>(settings.opticalGridCount);
  const [fullscreen, setFullscreen] = useState(false);
  const [bundle, setBundle] = useState<BuiltBundle | null>(null);
  const [skippedSegs, setSkippedSegs] = useState<Set<number>>(new Set());
  const [activeSegIdx, setActiveSegIdx] = useState(0);
  const [elapsedSec, setElapsedSec] = useState(0);
  const [framesShown, setFramesShown] = useState(0);
  const [totalQrs, setTotalQrs] = useState(0);
  const [framePos, setFramePos] = useState(0);

  // Receiver state
  const [rxQuality, setRxQuality] = useState<FrameQualityMetrics | null>(null);
  const [manifest, setManifest] = useState<TransferManifest | null>(null);
  const [completedSegs, setCompletedSegs] = useState<number[]>([]);
  const [estSegProgress, setEstSegProgress] = useState(0);
  const [estRemainingSymbols, setEstRemainingSymbols] = useState(0);
  const [reconstructed, setReconstructed] = useState<ReconstructedFile[]>([]);
  const [showCompletionQr, setShowCompletionQr] = useState(false);
  const [lowStorageMsg, setLowStorageMsg] = useState('');
  const [stats, setStats] = useState({
    valid: 0,
    duplicate: 0,
    rejectedCrc: 0,
    foreignSender: 0,
    droppedFrames: 0,
    uniqueBytes: 0,
    uniqueBps: 0,
    latencyMs: 0,
  });

  const canvasRefs = useRef<(HTMLCanvasElement | null)[]>([null, null, null, null]);
  const completionCanvasRef = useRef<HTMLCanvasElement | null>(null);
  const queueRef = useRef<{ matrix: RenderedQrMatrix; segIdx: number }[]>([]);
  const wakeLockRef = useRef<{ release: () => Promise<void> } | null>(null);
  const startedAtRef = useRef(0);
  const returnFromPauseRef = useRef<OpticalStep>(role === 'sender' ? 'sending' : 'rx_scan');

  // Camera / worker refs
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const streamRef = useRef<MediaStream | null>(null);
  const workerRef = useRef<Worker | null>(null);
  const busyRef = useRef(false);
  const reqIdRef = useRef(0);
  const rxPassRef = useRef('');
  const encryptedManifestRef = useRef<Uint8Array | null>(null);
  const activeTidRef = useRef<string | null>(null);
  const activeTidBytesRef = useRef<Uint8Array | null>(null);
  const manifestFragsRef = useRef<Map<number, Uint8Array>>(new Map());
  const manifestExpectedRef = useRef(0);
  const manifestRef = useRef<TransferManifest | null>(null);
  const optKeysRef = useRef<{ segmentKey: Uint8Array; manifestKey: Uint8Array } | null>(null);
  const decodersRef = useRef<Map<number, SegmentFountainDecoder>>(new Map());
  // Store lightweight "${crc32c}:${len}" instead of full ~1.4 KB payloads (~200x less RAM)
  const seenPacketsRef = useRef<Map<string, string>>(new Map());
  const completedSetRef = useRef<Set<number>>(new Set());
  const bufferedPacketsRef = useRef<Map<number, OpticalPacket[]>>(new Map());
  const approvedRef = useRef(false);
  const rateLimiterRef = useRef(new RateLimiter(MAX_INVALID_PER_SEC));
  const statsRef = useRef({
    valid: 0,
    duplicate: 0,
    rejectedCrc: 0,
    foreignSender: 0,
    droppedFrames: 0,
    uniqueBytes: 0,
    startMs: 0,
    latencyMs: 0,
  });

  useEffect(() => {
    onTitleChange('Optical');
    const active = step === 'sending' || step === 'rx_scan' || step === 'rx_verifying';
    onTransferActive(active);
    onWideMode(step === 'sending' && (fullscreen || gridCount > 1));
    return () => onWideMode(false);
  }, [step, fullscreen, gridCount, onTitleChange, onTransferActive, onWideMode]);

  const stopCamera = useCallback(() => {
    streamRef.current?.getTracks().forEach((t) => t.stop());
    streamRef.current = null;
    workerRef.current?.terminate();
    workerRef.current = null;
    busyRef.current = false;
  }, []);

  const releaseWakeLock = useCallback(async () => {
    try {
      await wakeLockRef.current?.release();
    } catch {
      // ignore
    }
    wakeLockRef.current = null;
  }, []);

  useEffect(() => {
    return () => {
      stopCamera();
      void releaseWakeLock();
      for (const dec of decodersRef.current.values()) dec.dispose();
      decodersRef.current.clear();
      rxPassRef.current = '';
      optKeysRef.current = null;
      encryptedManifestRef.current = null;
    };
  }, [stopCamera, releaseWakeLock]);

  // ---------- SENDER: Encode encrypted RaptorQ segments & broadcast ----------
  const applyPreset = (name: OpticalPresetName) => {
    const p = OPTICAL_PRESETS[name];
    setPresetName(name);
    setPayloadBytes(p.payloadBytes);
    setEcc(p.ecc);
    setFps(p.fps);
    setGridCount(p.gridCount);
    onUpdateSettings({
      ...settings,
      opticalPreset: name,
      opticalPayloadBytes: p.payloadBytes,
      opticalEcc: p.ecc,
      opticalFps: p.fps,
      opticalGridCount: p.gridCount,
    });
  };

  const buildAndStartSending = async () => {
    if (!pass1.trim()) {
      setPassErr('Enter a passphrase. Optical transfers are always encrypted.');
      return;
    }
    if (pass1 !== pass2) {
      setPassErr('Passphrases do not match. Retype both fields identically.');
      return;
    }
    setPassErr(null);
    setErrorMsg(null);
    setPreparing(true);

    try {
      await ensureRaptorQReady();
      // Align symbol size to 4 bytes for RFC 6330 interoperability (4 B SBN+ESI + 48 B envelope)
      const rawMax = Math.max(128, Math.min(MAX_OPTICAL_SYMBOL_BYTES, payloadBytes - OPTICAL_ENVELOPE_OVERHEAD));
      const symTransportMax = Math.floor((rawMax - 4) / 4) * 4 + 4;

      const built = await buildBundleFromFiles(files, 'optical', {
        symbolSize: symTransportMax,
        passphrase: pass1.trim(),
      });
      setBundle(built);
      setSkippedSegs(new Set());
      setFramesShown(0);
      setElapsedSec(0);
      startedAtRef.current = performance.now();

      // Mandatory encrypted manifest with 23-byte cleartext KDF wrapper
      const manifestRaw = serializeManifest(built.manifest);
      const nonce = makeOpticalNonce('manifest', 0);
      const aad = buildOpticalAad(built.transferIdBytes, 0, 0);
      const ct = await aesGcmEncrypt(built.opticalKeys!.manifestKey, nonce, manifestRaw, aad);
      const hdr = new Uint8Array(23);
      const kv = new DataView(hdr.buffer);
      kv.setUint8(0, 1);
      kv.setUint32(1, built.manifest.kdf!.memoryKiB, false);
      kv.setUint8(5, built.manifest.kdf!.iterations);
      kv.setUint8(6, built.manifest.kdf!.parallelism);
      hdr.set(fromHex(built.manifest.kdf!.saltHex), 7);
      const manifestWire = concatBytes(hdr, ct);

      const fragChunk = Math.max(160, Math.min(1100, symTransportMax));
      const fragCount = Math.max(1, Math.ceil(manifestWire.length / fragChunk));
      const manifestMats: RenderedQrMatrix[] = [];
      for (let fi = 0; fi < fragCount; fi++) {
        const pkt = encodeOpticalPacket({
          type: PacketType.MANIFEST,
          flags: PacketFlags.ENCRYPTED | PacketFlags.FRAGMENTED,
          transferId: built.transferIdBytes,
          segmentIndex: fi,
          symbolId: fragCount,
          segmentLength: manifestWire.length,
          symbolSize: 0,
          payload: manifestWire.slice(fi * fragChunk, (fi + 1) * fragChunk),
        });
        manifestMats.push(buildBinaryQrMatrix(pkt, ecc));
      }

      const frames: { matrix: RenderedQrMatrix; segIdx: number }[] = [];
      for (let segIdx = 0; segIdx < built.manifest.segmentCount; segIdx++) {
        const start = segIdx * built.manifest.segmentSize;
        const end = Math.min(start + built.manifest.segmentSize, built.encodedPayload.length);
        const plainSeg = built.encodedPayload.slice(start, end);
        const encSeg = new Uint8Array(
          await aesGcmEncrypt(
            built.opticalKeys!.segmentKey,
            makeOpticalNonce('segment', segIdx),
            plainSeg,
            buildOpticalAad(built.transferIdBytes, segIdx, 1),
          ),
        );
        const rqPkts = encodeRaptorQSegment(encSeg, symTransportMax, 65);
        for (let esi = 0; esi < rqPkts.length; esi++) {
          // Interleave manifest regularly so late-joining receivers unlock within ~1 second
          if (esi % 10 === 0) {
            for (const mMat of manifestMats) {
              frames.push({ matrix: mMat, segIdx });
            }
          }
          const pkt = encodeOpticalPacket({
            type: PacketType.DATA,
            flags: PacketFlags.ENCRYPTED,
            transferId: built.transferIdBytes,
            segmentIndex: segIdx,
            symbolId: esi,
            segmentLength: encSeg.length,
            symbolSize: symTransportMax,
            payload: rqPkts[esi],
          });
          frames.push({ matrix: buildBinaryQrMatrix(pkt, ecc), segIdx });
        }
        // Yield to UI between segments so large bundles don't freeze the tab
        await new Promise((r) => setTimeout(r, 0));
      }

      queueRef.current = frames;
      setTotalQrs(frames.length);
      setFramePos(1);
      if (settings.keepScreenAwake && 'wakeLock' in navigator) {
        try {
          const wl = await (
            navigator as Navigator & { wakeLock: { request: (t: string) => Promise<{ release: () => Promise<void> }> } }
          ).wakeLock.request('screen');
          wakeLockRef.current = wl;
        } catch {
          // optional
        }
      }

      setStep('sending');
      logEvent('info', 'OpticalTx', 'Encrypted RaptorQ broadcast started', {
        transferId: built.manifest.transferId,
        meta: { frames: frames.length, ecc, fps, gridCount },
      });
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : String(err));
    } finally {
      setPreparing(false);
    }
  };

  // Frame cycling timer — zero transitions, integer module scaling, pure white quiet zone
  useEffect(() => {
    if (step !== 'sending' || !bundle) return;
    let cursor = 0;
    const intervalMs = Math.max(33, Math.round(1000 / Math.max(4, fps)));
    const tick = () => {
      const queue = queueRef.current;
      if (queue.length === 0) return;
      const drawn: { matrix: RenderedQrMatrix; segIdx: number }[] = [];
      let guard = 0;
      while (drawn.length < gridCount && guard < queue.length * 2) {
        const item = queue[cursor % queue.length];
        cursor++;
        guard++;
        if (skippedSegs.has(item.segIdx)) continue;
        drawn.push(item);
      }
      if (drawn.length === 0) return;
      const scale = fullscreen ? (gridCount === 4 ? 4 : 6) : gridCount === 4 ? 3 : 5;
      const quietZone = gridCount === 4 ? 2 : 4;
      for (let i = 0; i < gridCount; i++) {
        const canvas = canvasRefs.current[i];
        if (canvas && drawn[i]) drawQrMatrixToCanvas(canvas, drawn[i].matrix, scale, quietZone);
      }
      setActiveSegIdx(drawn[0].segIdx);
      setFramePos(((cursor - 1) % queue.length) + 1);
      setFramesShown((n) => n + drawn.length);
      setElapsedSec(Math.floor((performance.now() - startedAtRef.current) / 1000));
    };
    tick();
    const id = window.setInterval(tick, intervalMs);
    return () => window.clearInterval(id);
  }, [step, bundle, fps, gridCount, fullscreen, skippedSegs]);

  const finishSender = async (status: 'confirmed' | 'unconfirmed') => {
    await releaseWakeLock();
    setFullscreen(false);
    setPass1('');
    setPass2('');
    rxPassRef.current = '';
    optKeysRef.current = null;
    if (bundle) {
      const dur = Math.max(100, performance.now() - startedAtRef.current);
      await saveHistoryReport({
        id: `${bundle.manifest.transferId}-${Date.now()}`,
        transferId: bundle.manifest.transferId,
        role: 'sender',
        mode: 'optical',
        fileNames: bundle.manifest.files.map((f) => f.safeName),
        totalBytes: bundle.manifest.totalPlainBytes,
        finalStatus: status === 'confirmed' ? 'COMPLETED' : 'CANCELLED',
        verified: status === 'confirmed',
        resumeCount: 0,
        avgBytesPerSec: (bundle.manifest.totalPlainBytes * 1000) / dur,
        overheadBytes: 0,
        durationMs: dur,
        finishedAt: Date.now(),
      }).catch(() => undefined);
    }
    setStep(status === 'confirmed' ? 'finished_tx' : 'stopped_unconfirmed');
  };

  // Sender optional completion QR camera scanner
  useEffect(() => {
    if (step !== 'scan_completion') return;
    let cancelled = false;
    let timer = 0;
    (async () => {
      try {
        const stream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: 'environment' } });
        if (cancelled) {
          stream.getTracks().forEach((t) => t.stop());
          return;
        }
        streamRef.current = stream;
        if (videoRef.current) {
          videoRef.current.srcObject = stream;
          await videoRef.current.play();
        }
        const off = document.createElement('canvas');
        const ctx = off.getContext('2d', { willReadFrequently: true });
        timer = window.setInterval(async () => {
          if (!videoRef.current || !ctx || videoRef.current.videoWidth === 0) return;
          off.width = Math.min(640, videoRef.current.videoWidth);
          off.height = Math.round((off.width / videoRef.current.videoWidth) * videoRef.current.videoHeight);
          ctx.drawImage(videoRef.current, 0, 0, off.width, off.height);
          const items = await decodeQrFrames(ctx.getImageData(0, 0, off.width, off.height), 1);
          for (const it of items) {
            const pkt = decodeOpticalPacket(it.bytes);
            if (!pkt.ok || !bundle || !bytesEqual(pkt.value.transferId, bundle.transferIdBytes)) continue;
            if (pkt.value.type === PacketType.COMPLETION) {
              stopCamera();
              void finishSender('confirmed');
              return;
            }
            if (pkt.value.type === PacketType.RESUME) {
              const fb = decodeReverseFeedback(pkt.value.payload);
              if (fb.ok) {
                const nextSkip = new Set<number>();
                for (let s = 0; s < fb.value.segmentCount; s++) {
                  if (isSegmentMarkedComplete(fb.value.completedBitmap, s)) nextSkip.add(s);
                }
                setSkippedSegs(nextSkip);
                stopCamera();
                if (fb.value.completedSegmentsCount >= fb.value.segmentCount) {
                  void finishSender('confirmed');
                } else {
                  setStep('sending');
                }
                return;
              }
            }
          }
        }, 450);
      } catch {
        setStep('not_confirmed');
      }
    })();
    return () => {
      cancelled = true;
      window.clearInterval(timer);
      stopCamera();
    };
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [step]);

  // ---------- RECEIVER: Decrypt manifest, fountain decode, verify ----------
  const unlockManifest = useCallback(async (passText: string, encBuf: Uint8Array, tidBytes: Uint8Array) => {
    try {
      if (encBuf.length < 23 + 16 || encBuf[0] !== 1) {
        setErrorMsg('Invalid encrypted manifest header.');
        setStep('rx_failed');
        return;
      }
      const kv = new DataView(encBuf.buffer, encBuf.byteOffset, encBuf.byteLength);
      const memoryKiB = kv.getUint32(1, false);
      const iterations = kv.getUint8(5);
      const parallelism = kv.getUint8(6);
      if (
        memoryKiB < 8192 || memoryKiB > 131072 ||
        iterations < 1 || iterations > 8 ||
        parallelism < 1 || parallelism > 4
      ) {
        setErrorMsg('Rejected unsafe Argon2id KDF parameters in manifest header.');
        setStep('rx_failed');
        return;
      }
      const salt = encBuf.slice(7, 23);
      const ciphertext = encBuf.slice(23);

      const keys = await deriveOpticalKeysFromPassphrase(passText.trim(), salt, tidBytes, {
        memoryKiB,
        iterations,
        parallelism,
      });
      const plainBytes = await aesGcmDecrypt(
        keys.manifestKey,
        makeOpticalNonce('manifest', 0),
        ciphertext,
        buildOpticalAad(tidBytes, 0, 0),
      );
      const mRes = parseManifestBytes(plainBytes, { maxOpticalBytes: settings.maxOpticalBytes });
      if (!mRes.ok) {
        setErrorMsg(mRes.message);
        setStep('rx_failed');
        return;
      }
      optKeysRef.current = { segmentKey: keys.segmentKey, manifestKey: keys.manifestKey };
      manifestRef.current = mRes.manifest;
      setManifest(mRes.manifest);

      const storageCheck = await checkFreeStorageForTransfer(mRes.manifest.totalPlainBytes);
      if (!storageCheck.ok) {
        setLowStorageMsg(storageCheck.warning ?? `Free at least ${formatBytes(mRes.manifest.totalPlainBytes)}.`);
        setStep('rx_low_storage');
      } else {
        setStep('rx_approve');
      }
    } catch {
      stopCamera();
      setStep('rx_wrong_passphrase');
      logEvent('warn', 'OpticalRx', 'Manifest decryption failed (wrong passphrase)', {
        code: 'ERR_DECRYPT_FAILED',
      });
    }
  }, [settings.maxOpticalBytes, stopCamera]);

  const finalizeRx = useCallback(async () => {
    const m = manifestRef.current;
    if (!m || completedSetRef.current.size < m.segmentCount) return;
    stopCamera();
    setStep('rx_verifying');

    try {
      const assembled = new Uint8Array(m.totalEncodedBytes);
      let cursor = 0;
      for (let i = 0; i < m.segmentCount; i++) {
        const seg = await getSegmentBytes(m.transferId, i);
        if (!seg) throw new Error(`Missing segment ${i}`);
        assembled.set(seg, cursor);
        cursor += seg.length;
      }
      const res = await reconstructAndVerifyBundle(m, assembled);
      setReconstructed(res.files);
      const verifiedCount = res.files.filter((f) => f.verified).length;
      const dur = Math.max(100, performance.now() - statsRef.current.startMs);

      await saveHistoryReport({
        id: `${m.transferId}-${Date.now()}`,
        transferId: m.transferId,
        role: 'receiver',
        mode: 'optical',
        fileNames: m.files.map((f) => f.safeName),
        totalBytes: m.totalPlainBytes,
        finalStatus: res.allVerified ? 'COMPLETED' : 'FAILED',
        verified: res.allVerified,
        resumeCount: 0,
        avgBytesPerSec: (m.totalPlainBytes * 1000) / dur,
        overheadBytes: Math.max(0, statsRef.current.uniqueBytes - m.totalEncodedBytes),
        durationMs: dur,
        finishedAt: Date.now(),
      }).catch(() => undefined);

      if (res.allVerified) {
        setStep('rx_verified');
      } else if (verifiedCount > 0) {
        setStep('rx_partial');
      } else {
        setErrorMsg('The damaged copy was not saved. Ask the sender to send it again.');
        setStep('rx_failed');
      }
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : String(err));
      setStep('rx_failed');
    }
  }, [stopCamera]);

  const processDataPkt = useCallback(async (pkt: OpticalPacket) => {
    const m = manifestRef.current;
    if (!m || !approvedRef.current) {
      const list = bufferedPacketsRef.current.get(pkt.segmentIndex) ?? [];
      if (list.length < 400) {
        list.push(pkt);
        bufferedPacketsRef.current.set(pkt.segmentIndex, list);
      }
      return;
    }
    if (completedSetRef.current.has(pkt.segmentIndex) || pkt.segmentIndex >= m.segmentCount) return;

    // Validate encrypted segment length against manifest before allocating a decoder
    let expectedEncLen = 0;
    try {
      expectedEncLen = segmentLengthAt(m.totalEncodedBytes, m.segmentSize, pkt.segmentIndex) + 16;
    } catch {
      return;
    }
    if (pkt.segmentLength !== expectedEncLen) {
      logEvent('warn', 'OpticalRx', 'Rejected DATA packet with mismatched segmentLength', { code: 'ERR_BAD_LENGTH' });
      return;
    }

    let dec = decodersRef.current.get(pkt.segmentIndex);
    if (!dec) {
      if (decodersRef.current.size >= 4) {
        // Bound concurrent WASM decoders to protect tab memory
        return;
      }
      dec = new SegmentFountainDecoder(pkt.segmentLength, pkt.symbolSize);
      decodersRef.current.set(pkt.segmentIndex, dec);
    }
    const decoded = dec.pushPacket(pkt.payload);
    setEstSegProgress(dec.estimatedProgress);
    setEstRemainingSymbols(Math.max(1, dec.estimatedSourceSymbols - dec.packetsAccepted));
    statsRef.current.uniqueBytes += pkt.payload.length;

    if (decoded) {
      dec.dispose();
      decodersRef.current.delete(pkt.segmentIndex);
      const plainSeg = await aesGcmDecrypt(
        optKeysRef.current!.segmentKey,
        makeOpticalNonce('segment', pkt.segmentIndex),
        decoded,
        buildOpticalAad(pkt.transferId, pkt.segmentIndex, 1),
      );
      await putSegmentBytes(m.transferId, pkt.segmentIndex, plainSeg);
      completedSetRef.current.add(pkt.segmentIndex);
      setCompletedSegs(Array.from(completedSetRef.current).sort((a, b) => a - b));
      setEstSegProgress(0);
      await saveSession({
        transferId: m.transferId,
        role: 'receiver',
        mode: 'optical',
        state: 'TRANSFERRING',
        createdAt: Date.now(),
        updatedAt: Date.now(),
        manifest: m,
        completedSegments: Array.from(completedSetRef.current),
        bytesVerified: Math.min(m.totalEncodedBytes, completedSetRef.current.size * m.segmentSize),
        resumeOffset: 0,
        resumeCount: 0,
        overheadBytes: 0,
        extraSymbols: 0,
        avgBytesPerSec: 0,
        verifiedSha256Match: null,
      });
      await finalizeRx();
    }
  }, [finalizeRx]);

  const handleOpticalFrame = useCallback(async (raw: Uint8Array) => {
    const parsed = decodeOpticalPacket(raw);
    if (!parsed.ok) {
      if (parsed.code === 'ERR_BAD_CRC') statsRef.current.rejectedCrc++;
      if (!rateLimiterRef.current.allow()) {
        logEvent('debug', 'OpticalRx', 'Invalid packet rate limit active', { code: 'ERR_RATE_LIMITED' });
      }
      return;
    }
    const pkt = parsed.value;

    // Enforce mandatory encryption on Optical path!
    if ((pkt.type === PacketType.MANIFEST || pkt.type === PacketType.DATA) && (pkt.flags & PacketFlags.ENCRYPTED) === 0) {
      if (rateLimiterRef.current.allow()) {
        logEvent('warn', 'OpticalRx', 'Rejected unencrypted Optical packet', { code: 'ERR_DECRYPT_FAILED' });
      }
      statsRef.current.rejectedCrc++;
      return;
    }

    const tidHex = toHex(pkt.transferId);
    if (!activeTidRef.current) {
      activeTidRef.current = tidHex;
      activeTidBytesRef.current = pkt.transferId;
      statsRef.current.startMs = performance.now();
    } else if (activeTidRef.current !== tidHex) {
      statsRef.current.foreignSender++;
      return;
    }

    const key = `${pkt.type}:${pkt.segmentIndex}:${pkt.symbolId}`;
    const digest = `${crc32c(pkt.payload).toString(16)}:${pkt.payload.length}`;
    const prev = seenPacketsRef.current.get(key);
    if (prev) {
      if (prev !== digest) {
        logEvent('error', 'OpticalRx', 'Conflicting duplicate rejected', { code: 'ERR_CONFLICTING_PACKET' });
        return;
      }
      statsRef.current.duplicate++;
      return;
    }
    if (seenPacketsRef.current.size > 16_000) {
      const first = seenPacketsRef.current.keys().next().value;
      if (first) seenPacketsRef.current.delete(first);
    }
    seenPacketsRef.current.set(key, digest);
    statsRef.current.valid++;

    if (pkt.type === PacketType.MANIFEST && !manifestRef.current && !encryptedManifestRef.current) {
      const fragCount = pkt.symbolId;
      if (fragCount < 1 || fragCount > 4096 || pkt.segmentIndex >= fragCount) {
        statsRef.current.rejectedCrc++;
        return;
      }
      if (manifestExpectedRef.current === 0) {
        manifestExpectedRef.current = fragCount;
      } else if (manifestExpectedRef.current !== fragCount) {
        statsRef.current.rejectedCrc++;
        return;
      }
      manifestFragsRef.current.set(pkt.segmentIndex, pkt.payload);
      if (manifestFragsRef.current.size === manifestExpectedRef.current && manifestExpectedRef.current > 0) {
        const chunks: Uint8Array[] = [];
        for (let i = 0; i < manifestExpectedRef.current; i++) {
          const c = manifestFragsRef.current.get(i);
          if (!c) return;
          chunks.push(c);
        }
        const full = concatBytes(...chunks);
        encryptedManifestRef.current = full;
        await unlockManifest(rxPassRef.current, full, pkt.transferId);
      }
      return;
    }

    if (pkt.type === PacketType.DATA) {
      await processDataPkt(pkt);
    }
  }, [processDataPkt, unlockManifest]);

  const openRxCamera = async () => {
    setErrorMsg(null);
    if (!navigator.mediaDevices?.getUserMedia) {
      setErrorMsg('Camera API unavailable. Open PhotonShare over HTTPS or localhost.');
      setStep('rx_perm_denied');
      return;
    }
    try {
      await ensureRaptorQReady();
      const stream = await navigator.mediaDevices.getUserMedia({
        video: { facingMode: { ideal: 'environment' }, width: { ideal: 1280 }, height: { ideal: 720 } },
        audio: false,
      });
      streamRef.current = stream;
      setStep('rx_scan');

      const worker = new Worker(new URL('../workers/qrDecode.worker.ts', import.meta.url), { type: 'module' });
      worker.onmessage = async (ev: MessageEvent<DecodeWorkerResponse>) => {
        busyRef.current = false;
        const msg = ev.data;
        statsRef.current.latencyMs = Math.round(msg.latencyMs);
        setRxQuality(msg.quality);
        if (msg.ok) {
          for (const item of msg.items) {
            await handleOpticalFrame(item.bytes);
          }
          const s = statsRef.current;
          const elapsed = Math.max(0.2, (performance.now() - s.startMs) / 1000);
          setStats({
            valid: s.valid,
            duplicate: s.duplicate,
            rejectedCrc: s.rejectedCrc,
            foreignSender: s.foreignSender,
            droppedFrames: s.droppedFrames,
            uniqueBytes: s.uniqueBytes,
            uniqueBps: s.uniqueBytes / elapsed,
            latencyMs: s.latencyMs,
          });
        }
      };
      workerRef.current = worker;

      requestAnimationFrame(() => {
        if (videoRef.current) {
          videoRef.current.srcObject = stream;
          void videoRef.current.play();
        }
      });
    } catch {
      setStep('rx_perm_denied');
    }
  };

  // Calibration camera scanner (measures real latency, glare, sharpness & suggests preset)
  useEffect(() => {
    if (step !== 'calibrate') return;
    let cancelled = false;
    let active = true;
    const off = document.createElement('canvas');
    const ctx = off.getContext('2d', { willReadFrequently: true });
    let raf = 0;
    let last = 0;
    (async () => {
      try {
        await ensureRaptorQReady();
        const stream = await navigator.mediaDevices.getUserMedia({
          video: { facingMode: { ideal: 'environment' }, width: { ideal: 1280 }, height: { ideal: 720 } },
          audio: false,
        });
        if (cancelled) {
          stream.getTracks().forEach((t) => t.stop());
          return;
        }
        streamRef.current = stream;
        if (videoRef.current) {
          videoRef.current.srcObject = stream;
          await videoRef.current.play();
        }
        const worker = new Worker(new URL('../workers/qrDecode.worker.ts', import.meta.url), { type: 'module' });
        worker.onmessage = (ev: MessageEvent<DecodeWorkerResponse>) => {
          busyRef.current = false;
          if (!active) return;
          setRxQuality(ev.data.quality);
          setStats((prev) => ({
            ...prev,
            latencyMs: Math.round(ev.data.latencyMs),
            valid: prev.valid + (ev.data.ok ? ev.data.items.length : 0),
          }));
        };
        workerRef.current = worker;
        const loop = (now: number) => {
          if (!active) return;
          raf = requestAnimationFrame(loop);
          const v = videoRef.current;
          if (!v || !ctx || v.videoWidth === 0 || now - last < 110 || busyRef.current) return;
          last = now;
          busyRef.current = true;
          const tw = Math.min(720, v.videoWidth);
          const th = Math.round((tw / v.videoWidth) * v.videoHeight);
          off.width = tw;
          off.height = th;
          ctx.drawImage(v, 0, 0, tw, th);
          const img = ctx.getImageData(0, 0, tw, th);
          worker.postMessage({ id: ++reqIdRef.current, imageData: img, maxSymbols: 4 }, [img.data.buffer]);
        };
        raf = requestAnimationFrame(loop);
      } catch {
        setErrorMsg('Camera permission denied. Allow camera access to calibrate.');
      }
    })();
    return () => {
      cancelled = true;
      active = false;
      cancelAnimationFrame(raf);
      stopCamera();
    };
  }, [step, stopCamera]);

  useEffect(() => {
    if (step !== 'rx_scan') return;
    const off = document.createElement('canvas');
    const ctx = off.getContext('2d', { willReadFrequently: true });
    let raf = 0;
    let last = 0;
    const minInterval = settings.powerSaving ? 110 : 65;

    const loop = (now: number) => {
      raf = requestAnimationFrame(loop);
      const v = videoRef.current;
      const w = workerRef.current;
      if (!v || !w || !ctx || v.videoWidth === 0 || v.videoHeight === 0) return;
      if (now - last < minInterval) return;
      if (busyRef.current) {
        statsRef.current.droppedFrames++;
        return;
      }
      last = now;
      busyRef.current = true;
      const tw = Math.min(settings.powerSaving ? 720 : 960, v.videoWidth);
      const th = Math.round((tw / v.videoWidth) * v.videoHeight);
      off.width = tw;
      off.height = th;
      ctx.drawImage(v, 0, 0, tw, th);
      const img = ctx.getImageData(0, 0, tw, th);
      w.postMessage({ id: ++reqIdRef.current, imageData: img, maxSymbols: 4 }, [img.data.buffer]);
    };
    raf = requestAnimationFrame(loop);
    return () => cancelAnimationFrame(raf);
  }, [step, settings.powerSaving]);

  useEffect(() => {
    if (!showCompletionQr || !activeTidBytesRef.current || !completionCanvasRef.current || !manifest) return;
    const isDone = step === 'rx_verified';
    const payload = isDone
      ? new TextEncoder().encode(JSON.stringify({ verified: true, sha256: manifest.bundleSha256 }))
      : encodeReverseFeedback({
          segmentCount: manifest.segmentCount,
          completedSegmentsCount: completedSetRef.current.size,
          measuredUniqueBytesPerSec: Math.round(stats.uniqueBps),
          measuredFpsX10: 100,
          completedBitmap: (() => {
            const bm = new Uint8Array(Math.ceil(manifest.segmentCount / 8));
            for (const s of completedSetRef.current) markSegmentCompleteInBitmap(bm, s);
            return bm;
          })(),
        });
    const pkt = encodeOpticalPacket({
      type: isDone ? PacketType.COMPLETION : PacketType.RESUME,
      flags: 0,
      transferId: activeTidBytesRef.current,
      segmentIndex: 0,
      symbolId: Date.now() & 0xffff,
      segmentLength: payload.length,
      symbolSize: 0,
      payload,
    });
    drawQrMatrixToCanvas(completionCanvasRef.current, buildBinaryQrMatrix(pkt, 'M'), 5, 4);
  }, [showCompletionQr, step, manifest, stats.uniqueBps, completedSegs]);

  // ---------- RENDER ----------
  if (step === 'set_passphrase') {
    const selectedBytes = files.reduce((s, f) => s + f.size, 0);
    const qrEst = estimateOpticalQrCount(selectedBytes, files.length, payloadBytes);
    return (
      <div className="screen">
        <h2 className="screen-title">Set a passphrase</h2>
        <p className="screen-sub">Tell it to the receiver. It is never in the QR code. Encryption is required in Optical mode.</p>
        <div className="field">
          <label htmlFor="opt-p1">Passphrase</label>
          <input id="opt-p1" type="password" value={pass1} onChange={(e) => setPass1(e.target.value)} autoComplete="new-password" />
        </div>
        <div className="field">
          <label htmlFor="opt-p2">Type it again</label>
          <input id="opt-p2" type="password" value={pass2} onChange={(e) => setPass2(e.target.value)} autoComplete="new-password" />
        </div>
        <div className="field">
          <label>Speed preset</label>
          <div className="seg-control">
            {(['Safe', 'Balanced', 'Fast', 'SuperFast'] as OpticalPresetName[]).map((name) => (
              <button
                key={name}
                type="button"
                className={`seg-pill ${presetName === name ? 'active' : ''}`}
                onClick={() => applyPreset(name)}
              >
                {name}
              </button>
            ))}
          </div>
          <span className="row-sub">
            {presetName} ({OPTICAL_PRESETS[presetName].deviceTier}): {payloadBytes} B · ECC {ecc} · {fps} FPS · {gridCount} QR on screen
          </span>
          <span className="row-sub mono">
            Est. {qrEst.totalQrs.toLocaleString()} QRs total per loop ({qrEst.dataQrs.toLocaleString()} data + manifest repeats, before compression)
          </span>
        </div>
        {(passErr || errorMsg) && <div className="notice error">{passErr || errorMsg}</div>}
        <div className="actions-col">
          <button
            className="btn btn-primary"
            disabled={preparing || !pass1.trim() || pass1 !== pass2}
            onClick={() => void buildAndStartSending()}
          >
            <Lock size={17} />
            {preparing ? 'Encrypting & encoding RaptorQ…' : 'Start sending'}
          </button>
        </div>
      </div>
    );
  }

  if (step === 'sending' && bundle) {
    const mins = Math.floor(elapsedSec / 60);
    const secs = String(elapsedSec % 60).padStart(2, '0');
    return (
      <div className="screen">
        {!fullscreen && (
          <>
            <h2 className="screen-title">Show this to the receiver</h2>
            <p className="screen-sub">Tap below when they see Verified. Codes loop continuously with fresh RaptorQ symbols.</p>
          </>
        )}
        <div className={`qr-card ${fullscreen ? 'fullscreen' : ''}`}>
          <div className={`qr-grid grid-${gridCount}`}>
            {Array.from({ length: gridCount }).map((_, i) => (
              <canvas
                key={i}
                ref={(el) => {
                  canvasRefs.current[i] = el;
                }}
                className="qr-canvas"
                aria-label={`Encrypted Optical QR code ${i + 1} of ${gridCount}`}
              />
            ))}
          </div>
          {fullscreen && (
            <button className="btn btn-secondary btn-sm" onClick={() => setFullscreen(false)}>
              <Minimize2 size={15} /> Exit fullscreen
            </button>
          )}
        </div>
        {!fullscreen && (
          <>
            <div style={{ textAlign: 'center', fontSize: 13.5, color: 'var(--ps-muted)' }} className="mono">
              QR {framePos} of {totalQrs || queueRef.current.length} · Segment {activeSegIdx + 1} of {bundle.manifest.segmentCount} · {mins}:{secs} · {framesShown} shown · AES-256-GCM
            </div>
            <div className="info-row">
              <div className="row-body">
                <div className="row-title">Preset: {presetName} ({gridCount} QR · {fps} FPS)</div>
                <div className="row-sub">Tap to adjust speed or skip complete segments</div>
              </div>
              <button className="btn btn-secondary btn-sm" onClick={() => setFullscreen(true)}>
                <Maximize2 size={14} /> Fullscreen
              </button>
            </div>
            <div className="actions-col">
              <button className="btn btn-primary" onClick={() => void finishSender('confirmed')}>
                Receiver shows Verified
              </button>
              <button className="btn btn-secondary" onClick={() => setStep('scan_completion')}>
                <Camera size={16} /> Scan completion code
              </button>
              {bundle.manifest.segmentCount > 1 && (
                <button className="btn btn-text" onClick={() => setStep('skip_segments')}>
                  Skip completed segments
                </button>
              )}
              <button
                className="btn btn-text"
                onClick={() => {
                  returnFromPauseRef.current = 'sending';
                  setStep('paused');
                }}
              >
                <Pause size={15} /> Pause
              </button>
              <button className="btn btn-danger-text" onClick={() => setStep('not_confirmed')}>
                Stop without confirmation
              </button>
            </div>
          </>
        )}
      </div>
    );
  }

  if (step === 'skip_segments' && bundle) {
    return (
      <div className="screen">
        <h2 className="screen-title">Resume sending</h2>
        <p className="screen-sub">Mark segments the receiver already shows as complete.</p>
        <div className="seg-dots">
          {Array.from({ length: bundle.manifest.segmentCount }).map((_, idx) => (
            <button
              key={idx}
              type="button"
              className={`seg-dot ${skippedSegs.has(idx) ? 'done' : ''}`}
              onClick={() =>
                setSkippedSegs((prev) => {
                  const n = new Set(prev);
                  if (n.has(idx)) n.delete(idx);
                  else n.add(idx);
                  return n;
                })
              }
            >
              {idx + 1}
            </button>
          ))}
        </div>
        <div className="actions-col">
          <button className="btn btn-primary" onClick={() => setStep('sending')}>Resume</button>
          <button className="btn btn-text" onClick={() => setStep('sending')}>Cancel</button>
        </div>
      </div>
    );
  }

  if (step === 'scan_completion') {
    return (
      <div className="screen">
        <h2 className="screen-title">Scan their completion code</h2>
        <p className="screen-sub">Point at the optional reverse QR shown by the receiver.</p>
        <div className="camera-box">
          <video ref={videoRef} muted playsInline />
          <div className="camera-frame" />
        </div>
        <div className="actions-col">
          <button className="btn btn-primary" onClick={() => void finishSender('confirmed')}>
            Confirm manually instead
          </button>
          <button className="btn btn-text" onClick={() => { stopCamera(); setStep('sending'); }}>
            Back to QR broadcast
          </button>
        </div>
      </div>
    );
  }

  if (step === 'not_confirmed') {
    return (
      <div className="screen-center">
        <div className="icon-circle danger"><XCircle size={30} /></div>
        <h2 className="screen-title">Not confirmed</h2>
        <p className="screen-sub">This device cannot tell whether the receiver finished or declined. Check their screen.</p>
        <div className="actions-col" style={{ width: '100%' }}>
          <button className="btn btn-primary" onClick={() => setStep('sending')}>Keep sending</button>
          <button className="btn btn-text" onClick={() => void finishSender('confirmed')}>They show Verified</button>
          <button className="btn btn-danger-text" onClick={() => void finishSender('unconfirmed')}>Stop, mark unconfirmed</button>
        </div>
      </div>
    );
  }

  if (step === 'stopped_unconfirmed') {
    return (
      <div className="screen-center">
        <div className="icon-circle danger"><XCircle size={30} /></div>
        <h2 className="screen-title">Stopped</h2>
        <p className="screen-sub">Delivery was not confirmed.</p>
        <div className="actions-col" style={{ width: '100%' }}>
          <button className="btn btn-primary" onClick={onDoneHome}>Back to home</button>
        </div>
      </div>
    );
  }

  if (step === 'finished_tx' && bundle) {
    return (
      <div className="screen-center">
        <div className="icon-circle success"><CheckCircle2 size={32} /></div>
        <h2 className="screen-title">Transfer finished</h2>
        <p className="screen-sub">You confirmed the receiver shows Verified.</p>
        <div className="row-list" style={{ width: '100%', textAlign: 'left' }}>
          {bundle.manifest.files.map((f) => (
            <div key={f.index} className="info-row">
              <div className="row-body">
                <div className="row-title">{f.displayName}</div>
                <div className="row-sub mono">{formatBytes(f.size)}</div>
              </div>
            </div>
          ))}
        </div>
        <div className="actions-col" style={{ width: '100%' }}>
          <button className="btn btn-primary" onClick={onDoneHome}>Back to home</button>
        </div>
      </div>
    );
  }

  // ---------- RECEIVER SCREENS ----------
  if (step === 'rx_passphrase') {
    return (
      <div className="screen">
        <h2 className="screen-title">Enter passphrase</h2>
        <p className="screen-sub">Ask the sender for it. Wrong passphrases are reported only after scanning the encrypted manifest.</p>
        <div className="field">
          <label htmlFor="rx-pass">Passphrase</label>
          <input id="rx-pass" type="password" value={pass1} onChange={(e) => setPass1(e.target.value)} />
        </div>
        <div className="actions-col">
          <button
            className="btn btn-primary"
            disabled={!pass1.trim()}
            onClick={() => {
              rxPassRef.current = pass1.trim();
              setStep('rx_permission');
            }}
          >
            <Camera size={17} /> Open camera
          </button>
        </div>
      </div>
    );
  }

  if (step === 'rx_permission') {
    return (
      <div className="screen-center">
        <div className="icon-circle cyan"><Camera size={30} /></div>
        <h2 className="screen-title">Allow camera</h2>
        <p className="screen-sub">Needed to scan the sender’s encrypted QR codes offline.</p>
        <div className="actions-col" style={{ width: '100%' }}>
          <button className="btn btn-primary" onClick={() => void openRxCamera()}>Allow</button>
          <button className="btn btn-text" onClick={onDoneHome}>Not now</button>
        </div>
      </div>
    );
  }

  if (step === 'rx_perm_denied') {
    return (
      <div className="screen-center">
        <div className="icon-circle amber"><Lock size={30} /></div>
        <h2 className="screen-title">Camera permission is off</h2>
        <p className="screen-sub">Open your browser site settings, turn on Camera for PhotonShare, then retry.</p>
        <div className="actions-col" style={{ width: '100%' }}>
          <button className="btn btn-primary" onClick={() => void openRxCamera()}>Try again</button>
          <button className="btn btn-text" onClick={onDoneHome}>Back to home</button>
        </div>
      </div>
    );
  }

  if (step === 'rx_wrong_passphrase') {
    return (
      <div className="screen">
        <div className="screen-center">
          <div className="icon-circle danger"><Lock size={30} /></div>
          <h2 className="screen-title">Passphrase doesn’t match</h2>
          <p className="screen-sub">Check it with the sender and try again. The encrypted manifest is already captured — no rescan needed.</p>
        </div>
        <div className="field">
          <label htmlFor="rx-pass-retry">Passphrase</label>
          <input id="rx-pass-retry" type="password" value={pass1} onChange={(e) => setPass1(e.target.value)} />
        </div>
        <div className="actions-col">
          <button
            className="btn btn-primary"
            disabled={!pass1.trim()}
            onClick={async () => {
              rxPassRef.current = pass1.trim();
              if (encryptedManifestRef.current && activeTidBytesRef.current) {
                await unlockManifest(rxPassRef.current, encryptedManifestRef.current, activeTidBytesRef.current);
              }
            }}
          >
            Try again
          </button>
          <button className="btn btn-text" onClick={() => setStep('cancel_confirm')}>Cancel</button>
        </div>
      </div>
    );
  }

  if (step === 'rx_low_storage') {
    return (
      <div className="screen-center">
        <div className="icon-circle amber"><ShieldAlert size={30} /></div>
        <h2 className="screen-title">Not enough space</h2>
        <p className="screen-sub">{lowStorageMsg}</p>
        <div className="actions-col" style={{ width: '100%' }}>
          <button
            className="btn btn-primary"
            onClick={async () => {
              if (!manifest) return;
              const chk = await checkFreeStorageForTransfer(manifest.totalPlainBytes);
              if (chk.ok) setStep('rx_approve');
              else setLowStorageMsg(chk.warning ?? 'Still low on storage.');
            }}
          >
            Try again
          </button>
          <button className="btn btn-text" onClick={() => setStep('cancel_confirm')}>Cancel</button>
        </div>
      </div>
    );
  }

  if (step === 'rx_approve' && manifest) {
    return (
      <div className="screen">
        <h2 className="screen-title">Receive {manifest.files.length} file{manifest.files.length > 1 ? 's' : ''}?</h2>
        <p className="screen-sub">{formatBytes(manifest.totalPlainBytes)}. Nothing is saved until you accept. Manifest decrypted &amp; authenticated.</p>
        <div className="row-list">
          {manifest.files.map((f) => (
            <div key={f.index} className="info-row">
              <div className="row-body">
                <div className="row-title">{f.displayName}</div>
                <div className="row-sub mono">
                  {formatBytes(f.size)} · {f.mimeType}
                  {isRiskyExtension(f.extension) ? ' · Executable/archive — never auto-opened' : ''}
                </div>
              </div>
            </div>
          ))}
        </div>
        <div className="actions-col">
          <button
            className="btn btn-primary"
            onClick={async () => {
              approvedRef.current = true;
              setStep('rx_scan');
              for (const [, list] of bufferedPacketsRef.current) {
                for (const p of list) await processDataPkt(p);
              }
              bufferedPacketsRef.current.clear();
              if (!streamRef.current) await openRxCamera();
            }}
          >
            Accept
          </button>
          <button className="btn btn-text" onClick={() => setStep('cancel_confirm')}>Decline</button>
        </div>
      </div>
    );
  }

  if (step === 'rx_scan' || step === 'rx_stats' || step === 'rx_recovery') {
    const segTotal = manifest?.segmentCount ?? 1;
    const estPct = manifest ? Math.min(99, Math.round(((completedSegs.length + estSegProgress) / segTotal) * 100)) : 0;
    const verifiedBytes = manifest ? Math.min(manifest.totalPlainBytes, completedSegs.length * manifest.segmentSize) : 0;
    return (
      <div className="screen">
        {step === 'rx_scan' && (
          <>
            <h2 className="screen-title">Scan the sender</h2>
            <div className="camera-box">
              <video ref={videoRef} muted playsInline />
              <div className="camera-frame" />
            </div>
            <div style={{ textAlign: 'center', fontSize: 13.5, color: rxQuality?.glareWarning || rxQuality?.blurWarning ? 'var(--ps-amber)' : 'var(--ps-cyan)' }}>
              {rxQuality?.glareWarning
                ? 'Glare detected — tilt slightly or lower sender brightness'
                : rxQuality?.blurWarning
                  ? 'Move a little closer or hold steady to focus'
                  : rxQuality?.lowLight
                    ? 'Low light — increase sender screen brightness'
                    : manifest
                      ? 'Scanning encrypted symbols…'
                      : 'Looking for an encrypted PhotonShare code…'}
            </div>
            {manifest && (
              <>
                <div className="big-pct">~{estPct}% <span style={{ fontSize: 16, fontWeight: 500, color: 'var(--ps-muted)' }}>est.</span></div>
                <div className="progress-track">
                  <div className="progress-bar cyan" style={{ width: `${estPct}%` }} />
                </div>
                <div className="row-sub mono">
                  Segment {Math.min(segTotal, completedSegs.length + 1)} of {segTotal} · Verified: {formatBytes(verifiedBytes)} of {formatBytes(manifest.totalPlainBytes)}
                </div>
              </>
            )}
          </>
        )}

        {step === 'rx_stats' && (
          <>
            <h2 className="screen-title">Live scan stats</h2>
            <p className="screen-sub">Encryption on · AES-256-GCM</p>
            <div className="row-list">
              <div className="info-row"><div className="row-body"><div className="row-title">Decode progress (estimate)</div><div className="row-sub mono">~{estPct}% est.</div></div></div>
              <div className="info-row"><div className="row-body"><div className="row-title">Verified file data</div><div className="row-sub mono">{formatBytes(verifiedBytes)} of {formatBytes(manifest?.totalPlainBytes ?? 0)}</div></div></div>
              <div className="info-row"><div className="row-body"><div className="row-title">Valid / Duplicate / Bad CRC / Dropped</div><div className="row-sub mono">{stats.valid} / {stats.duplicate} / {stats.rejectedCrc} / {stats.droppedFrames}</div></div></div>
              <div className="info-row"><div className="row-body"><div className="row-title">Unique speed / Decode latency</div><div className="row-sub mono">{formatBytes(stats.uniqueBps)}/s · {stats.latencyMs} ms</div></div></div>
            </div>
          </>
        )}

        {step === 'rx_recovery' && (
          <div className="screen-center">
            <div className="icon-circle cyan"><QrCode size={30} /></div>
            <h2 className="screen-title">Still collecting</h2>
            <p className="screen-sub">Missed codes are fine. New RaptorQ symbols replace them, so keep scanning.</p>
            <div className="row-list" style={{ width: '100%', textAlign: 'left' }}>
              <div className="info-row"><div className="row-body"><div className="row-title">Needs about {estRemainingSymbols} more symbols (estimate)</div><div className="row-sub mono">Duplicates ignored: {stats.duplicate}</div></div></div>
            </div>
          </div>
        )}

        <div className="actions-col">
          {step !== 'rx_scan' ? (
            <button className="btn btn-primary" onClick={() => setStep('rx_scan')}>Keep scanning</button>
          ) : (
            <div style={{ display: 'flex', gap: 8 }}>
              <button className="btn btn-secondary btn-sm" style={{ flex: 1 }} onClick={() => setStep('rx_stats')}>Scan details</button>
              <button className="btn btn-secondary btn-sm" style={{ flex: 1 }} onClick={() => setStep('rx_recovery')}>Missing codes?</button>
            </div>
          )}
          <button
            className="btn btn-secondary"
            onClick={() => {
              returnFromPauseRef.current = 'rx_scan';
              stopCamera();
              setStep('paused');
            }}
          >
            <Pause size={16} /> Pause
          </button>
          <button className="btn btn-danger-text" onClick={() => setStep('cancel_confirm')}>Cancel</button>
        </div>
      </div>
    );
  }

  if (step === 'rx_verifying') {
    return (
      <div className="screen-center">
        <div className="icon-circle cyan"><CheckCircle2 size={30} /></div>
        <h2 className="screen-title">Checking files</h2>
        <p className="screen-sub">All data has arrived. Comparing SHA-256 before saving.</p>
      </div>
    );
  }

  if (step === 'calibrate') {
    const recommended: OpticalPresetName =
      rxQuality?.glareWarning || rxQuality?.blurWarning || stats.latencyMs > 120
        ? 'Safe'
        : stats.latencyMs > 0 && stats.latencyMs < 55
          ? 'Fast'
          : 'Balanced';
    return (
      <div className="screen">
        <h2 className="screen-title">Optical calibration</h2>
        <p className="screen-sub">Point at any PhotonShare QR screen to measure real decode latency, focus, and glare.</p>
        <div className="camera-box">
          <video ref={videoRef} muted playsInline />
          <div className="camera-frame" />
        </div>
        {errorMsg && <div className="notice warn">{errorMsg}</div>}
        <div className="row-list">
          <div className="info-row">
            <div className="row-body">
              <div className="row-title">Measured metrics</div>
              <div className="row-sub mono">
                Latency: {stats.latencyMs} ms · Valid QR: {stats.valid} · Glare: {rxQuality?.glareWarning ? 'High' : 'OK'} · Focus: {rxQuality?.blurWarning ? 'Soft' : 'OK'}
              </div>
            </div>
          </div>
          <div className="info-row">
            <div className="row-body">
              <div className="row-title">Recommended preset</div>
              <div className="row-sub">{recommended} ({OPTICAL_PRESETS[recommended].payloadBytes} B · ECC {OPTICAL_PRESETS[recommended].ecc} · {OPTICAL_PRESETS[recommended].fps} FPS · {OPTICAL_PRESETS[recommended].gridCount} QR)</div>
            </div>
          </div>
        </div>
        <div className="actions-col">
          <button
            className="btn btn-primary"
            onClick={() => {
              applyPreset(recommended);
              stopCamera();
              onDoneHome();
            }}
          >
            Apply {recommended} preset
          </button>
          <button className="btn btn-text" onClick={() => { stopCamera(); onDoneHome(); }}>Done</button>
        </div>
      </div>
    );
  }

  if (step === 'rx_verified' || step === 'rx_partial') {
    const okCount = reconstructed.filter((f) => f.verified).length;
    return (
      <div className="screen">
        <div className="screen-center" style={{ flex: 0 }}>
          <div className={`icon-circle ${step === 'rx_verified' ? 'success' : 'amber'}`}>
            <CheckCircle2 size={32} />
          </div>
          <h2 className="screen-title">
            {step === 'rx_verified' ? 'Files verified' : `${okCount} of ${reconstructed.length} files verified`}
          </h2>
          <p className="screen-sub">
            {step === 'rx_verified'
              ? 'Save them to keep a copy outside the browser. Never auto-opened.'
              : 'Only verified files can be saved.'}
          </p>
        </div>

        <div className="row-list">
          {reconstructed.map((f) => (
            <div key={f.entry.index} className="info-row">
              <div className="row-body">
                <div className="row-title">{f.entry.displayName}</div>
                <div className="row-sub mono">
                  {formatBytes(f.entry.size)} · {f.verified ? 'SHA-256 matched' : 'Check failed, not saved'}
                </div>
              </div>
              {f.verified && (
                <div style={{ display: 'flex', gap: 6 }}>
                  <button
                    className="btn btn-secondary btn-sm"
                    onClick={() => void navigator.clipboard?.writeText(f.entry.sha256)}
                  >
                    SHA-256
                  </button>
                  <button
                    className="btn btn-primary btn-sm"
                    onClick={() => void triggerBrowserDownload(f.bytes, f.entry.safeName, f.entry.mimeType)}
                  >
                    <Download size={14} /> Save
                  </button>
                </div>
              )}
            </div>
          ))}
        </div>

        {showCompletionQr && (
          <div className="qr-card">
            <canvas ref={completionCanvasRef} className="qr-canvas" aria-label="Optional completion confirmation QR" />
            <span style={{ color: '#0b1640', fontSize: 12 }}>Optional: let the sender scan this to confirm.</span>
          </div>
        )}

        <div className="actions-col">
          {step === 'rx_verified' && (
            <button
              className="btn btn-primary"
              onClick={async () => {
                for (const f of reconstructed) {
                  if (f.verified) await triggerBrowserDownload(f.bytes, f.entry.safeName, f.entry.mimeType);
                }
              }}
            >
              <Download size={16} /> Download all
            </button>
          )}
          <button className="btn btn-secondary" onClick={() => setShowCompletionQr((v) => !v)}>
            <QrCode size={16} /> {showCompletionQr ? 'Hide completion code' : 'Show completion code'}
          </button>
          <button className="btn btn-text" onClick={onDoneHome}>Back to home</button>
        </div>
      </div>
    );
  }

  if (step === 'rx_failed') {
    return (
      <div className="screen-center">
        <div className="icon-circle danger"><XCircle size={30} /></div>
        <h2 className="screen-title">File check failed</h2>
        <p className="screen-sub">{errorMsg ?? 'The damaged copy was not saved. Ask the sender to send it again.'}</p>
        <div className="actions-col" style={{ width: '100%' }}>
          <button className="btn btn-primary" onClick={onDoneHome}>Back to home</button>
        </div>
      </div>
    );
  }

  if (step === 'paused') {
    const pct = manifest ? Math.round((completedSegs.length / manifest.segmentCount) * 100) : 0;
    return (
      <div className="screen-center">
        <div className="icon-circle"><Pause size={30} /></div>
        <h2 className="screen-title">{role === 'sender' ? 'Sending paused' : 'Transfer paused'}</h2>
        <p className="screen-sub">
          {role === 'sender'
            ? 'Encoder state is kept. Resume when the receiver is ready.'
            : `Your progress (${pct}% verified segments) is saved on this device.`}
        </p>
        <div className="actions-col" style={{ width: '100%' }}>
          <button
            className="btn btn-primary"
            onClick={() => {
              const target = returnFromPauseRef.current;
              setStep(target);
              if (target === 'rx_scan') void openRxCamera();
            }}
          >
            <Play size={16} /> Resume
          </button>
          <button className="btn btn-danger-text" onClick={() => setStep('cancel_confirm')}>
            Cancel and delete
          </button>
        </div>
      </div>
    );
  }

  // cancel_confirm — NEVER delete without explicit confirmation
  return (
    <div className="screen-center">
      <div className="icon-circle amber"><Square size={26} /></div>
      <h2 className="screen-title">Cancel this transfer?</h2>
      <p className="screen-sub">Partly received or prepared data will be deleted.</p>
      <div className="actions-col" style={{ width: '100%' }}>
        <button className="btn btn-primary" onClick={() => setStep(returnFromPauseRef.current)}>
          Keep transfer
        </button>
        <button
          className="btn btn-danger-text"
          onClick={async () => {
            stopCamera();
            await releaseWakeLock();
            setPass1('');
            setPass2('');
            rxPassRef.current = '';
            optKeysRef.current = null;
            encryptedManifestRef.current = null;
            if (manifestRef.current) {
              await deleteSessionAndData(manifestRef.current.transferId).catch(() => undefined);
            }
            onDoneHome();
          }}
        >
          Cancel and delete
        </button>
      </div>
    </div>
  );
}
