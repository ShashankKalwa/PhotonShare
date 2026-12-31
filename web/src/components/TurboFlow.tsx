import { useEffect, useRef, useState } from 'react';
import {
  Camera,
  CheckCircle2,
  Copy,
  Download,
  Lock,
  Pause,
  Play,
  ShieldAlert,
  ShieldCheck,
  Wifi,
  XCircle,
} from 'lucide-react';
import { createSHA256 } from 'hash-wasm';
import { DEFAULT_TURBO_CHUNK_BYTES, PacketType, type TransferRole } from '../protocol/constants';
import { concatBytes, formatBytes, formatDuration } from '../protocol/bytes';
import { parseManifestBytes, segmentLengthAt, serializeManifest, type TransferManifest } from '../protocol/manifest';
import {
  buildStreamingBundle,
  reconstructAndVerifyFromSegments,
  type ReconstructedBlobFile,
  type StreamingBundle,
} from '../engine/bundle';
import { checkFreeStorageForTransfer } from '../engine/capabilities';
import { logEvent } from '../engine/logger';
import { buildTextQrMatrix, decodeQrFrames, drawQrMatrixToCanvas } from '../engine/qrEngine';
import {
  deleteSessionAndData,
  getSegmentBlob,
  getSegmentBytes,
  loadSession,
  putSegmentBytes,
  saveHistoryReport,
  saveSession,
  triggerBrowserDownloadBlob,
  type SavedSession,
} from '../engine/storage';
import {
  decodePairingUri,
  WebRtcTurboSession,
  type TurboPairingAnswer,
  type TurboPairingOffer,
} from '../engine/webrtcTurbo';

interface TurboFlowProps {
  role: TransferRole;
  files: File[];
  resumingSession?: SavedSession | null;
  onAddFiles?: (files: File[]) => void;
  onDoneHome: () => void;
  onTitleChange: (title: string) => void;
  onTransferActive: (active: boolean) => void;
}

type TurboStep =
  | 'net_setup'
  | 'rx_show_offer'
  | 'rx_scan_reply'
  | 'tx_scan_offer'
  | 'tx_show_reply'
  | 'invalid_qr'
  | 'connecting'
  | 'conn_failed'
  | 'sas_confirm'
  | 'tx_waiting'
  | 'rx_approve'
  | 'rx_low_storage'
  | 'declined'
  | 'transferring'
  | 'paused'
  | 'cancel_confirm'
  | 'verifying'
  | 'verified'
  | 'partial'
  | 'failed';

function isRiskyExtension(ext: string): boolean {
  return ['apk', 'exe', 'msi', 'bat', 'cmd', 'sh', 'ps1', 'js', 'jar', 'dmg'].includes(ext.toLowerCase());
}

function parseAcceptMsg(msg: string): { offset: number; prefixSha: string | null } {
  const parts = msg.split(':');
  const rawOff = Number(parts[1] || '0');
  const offset = Number.isFinite(rawOff) && rawOff > 0 ? Math.floor(rawOff) : 0;
  const cand = (parts[2] ?? '').toLowerCase();
  const prefixSha = /^[0-9a-f]{64}$/.test(cand) ? cand : null;
  return { offset, prefixSha };
}

export function TurboFlow({
  role,
  files,
  resumingSession,
  onAddFiles,
  onDoneHome,
  onTitleChange,
  onTransferActive,
}: TurboFlowProps) {
  const [step, setStep] = useState<TurboStep>('net_setup');
  const [offerUri, setOfferUri] = useState('');
  const [answerUri, setAnswerUri] = useState('');
  const [pasteText, setPasteText] = useState('');
  const [sasCode, setSasCode] = useState('');
  const [localSasOk, setLocalSasOk] = useState(false);
  const [peerSasOk, setPeerSasOk] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [lowStorageMsg, setLowStorageMsg] = useState('');

  const [incomingManifest, setIncomingManifest] = useState<TransferManifest | null>(null);
  const [bytesDone, setBytesDone] = useState(0);
  const [totalBytes, setTotalBytes] = useState(0);
  const [speedBps, setSpeedBps] = useState(0);
  const [showDetail, setShowDetail] = useState(false);
  const [resumeOffset, setResumeOffset] = useState(0);
  const [reconstructed, setReconstructed] = useState<ReconstructedBlobFile[]>([]);

  const sessionRef = useRef<WebRtcTurboSession | null>(null);
  const qrCanvasRef = useRef<HTMLCanvasElement | null>(null);
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const streamRef = useRef<MediaStream | null>(null);
  const pausedRef = useRef(false);
  const startMsRef = useRef(0);
  const activeSegIndexRef = useRef(0);
  const activeSegChunksRef = useRef<Uint8Array[]>([]);
  const activeSegBytesRef = useRef(0);
  const completedSegsRef = useRef<number[]>([]);
  const recvBytesRef = useRef(0);
  const recvManifestRef = useRef<TransferManifest | null>(null);
  const builtBundleRef = useRef<StreamingBundle | null>(null);
  const pendingResumeRef = useRef<{
    offset: number;
    prefixSha: string;
    partialSeg: Uint8Array | null;
    activeSegIndex: number;
    completedSegs: number[];
  }>({ offset: 0, prefixSha: '', partialSeg: null, activeSegIndex: 0, completedSegs: [] });
  const awaitingFirstDataRef = useRef(false);
  const rxFinalizingRef = useRef(false);
  const rxQueueRef = useRef<Promise<void>>(Promise.resolve());
  const resumeCountRef = useRef(0);
  const lastDbCheckpointRef = useRef(0);
  const stepRef = useRef<TurboStep>('net_setup');
  const localSasOkRef = useRef(false);
  const peerSasOkRef = useRef(false);
  const approvedRef = useRef(false);
  const lastUiTickRef = useRef(0);
  const connTimerRef = useRef<number | null>(null);
  const reselectRef = useRef<HTMLInputElement | null>(null);

  useEffect(() => {
    stepRef.current = step;
  }, [step]);

  useEffect(() => {
    onTitleChange('Turbo');
    onTransferActive(step === 'transferring' || step === 'connecting' || step === 'verifying');
  }, [step, onTitleChange, onTransferActive]);

  useEffect(() => {
    return () => {
      if (connTimerRef.current) window.clearTimeout(connTimerRef.current);
      streamRef.current?.getTracks().forEach((t) => t.stop());
      sessionRef.current?.close();
    };
  }, []);

  useEffect(() => {
    const uri = step === 'rx_show_offer' ? offerUri : step === 'tx_show_reply' ? answerUri : '';
    if (!uri || !qrCanvasRef.current) return;
    try {
      drawQrMatrixToCanvas(qrCanvasRef.current, buildTextQrMatrix(uri, 'L'), 4, 4);
    } catch {
      // SDP may exceed QR v40 capacity on some multi-interface hosts; copy/paste fallback remains visible
    }
  }, [step, offerUri, answerUri]);

  const stopCam = () => {
    streamRef.current?.getTracks().forEach((t) => t.stop());
    streamRef.current = null;
  };

  const persistPartialSegmentIfAny = async (m: TransferManifest, state: 'PAUSED' | 'TRANSFERRING', errorMessage?: string) => {
    if (role === 'receiver' && activeSegBytesRef.current > 0) {
      const partial = concatBytes(...activeSegChunksRef.current);
      await putSegmentBytes(m.transferId, activeSegIndexRef.current, partial).catch(() => undefined);
    }
    await saveSession({
      transferId: m.transferId,
      role,
      mode: 'turbo',
      state,
      createdAt: startMsRef.current > 0 ? Date.now() : Date.now(),
      updatedAt: Date.now(),
      manifest: m,
      completedSegments: [...completedSegsRef.current],
      bytesVerified: recvBytesRef.current,
      resumeOffset: recvBytesRef.current,
      resumeCount: resumeCountRef.current,
      overheadBytes: 0,
      extraSymbols: 0,
      avgBytesPerSec: 0,
      verifiedSha256Match: null,
      errorMessage,
    }).catch(() => undefined);
  };

  const finalizeIncomingBundle = async (session: WebRtcTurboSession, m: TransferManifest) => {
    if (rxFinalizingRef.current) return;
    rxFinalizingRef.current = true;
    setStep('verifying');
    const res = await reconstructAndVerifyFromSegments(m, (segIdx) => getSegmentBlob(m.transferId, segIdx));
    setReconstructed(res.files);
    await session.sendCompletionAck(res.allVerified, m.bundleSha256);
    await deleteSessionAndData(m.transferId).catch(() => undefined);
    const dur = Math.max(100, performance.now() - startMsRef.current);
    await saveHistoryReport({
      id: `${m.transferId}-${Date.now()}`,
      transferId: m.transferId,
      role: 'receiver',
      mode: 'turbo',
      fileNames: m.files.map((f) => f.safeName),
      totalBytes: m.totalPlainBytes,
      finalStatus: res.allVerified ? 'COMPLETED' : 'FAILED',
      verified: res.allVerified,
      resumeCount: resumeCountRef.current,
      avgBytesPerSec: (m.totalPlainBytes * 1000) / dur,
      overheadBytes: 0,
      durationMs: dur,
      finishedAt: Date.now(),
    }).catch(() => undefined);

    if (res.allVerified) setStep('verified');
    else if (res.files.some((f) => f.verified)) setStep('partial');
    else {
      setErrorMsg('SHA-256 verification failed. The damaged copy was not saved.');
      setStep('failed');
    }
  };

  const wireSession = (session: WebRtcTurboSession) => {
    session.onOpen(() => {
      if (connTimerRef.current) window.clearTimeout(connTimerRef.current);
      // Hide pairing secrets immediately once link connects
      setOfferUri('');
      setAnswerUri('');
      setPasteText('');
      localSasOkRef.current = false;
      peerSasOkRef.current = false;
      approvedRef.current = false;
      rxFinalizingRef.current = false;
      setLocalSasOk(false);
      setPeerSasOk(false);
      setStep('sas_confirm');
    });
    session.onClose((reason) => {
      logEvent('info', 'TurboWebRTC', `Channel closed: ${reason}`);
      const curStep = stepRef.current;
      if (curStep === 'transferring' || curStep === 'paused' || curStep === 'tx_waiting') {
        const m = recvManifestRef.current ?? builtBundleRef.current?.manifest ?? null;
        if (m) {
          void persistPartialSegmentIfAny(m, 'PAUSED', reason);
        }
        setErrorMsg(`Connection dropped (${reason}) at ${formatBytes(recvBytesRef.current)}. Pair again to resume.`);
        setStep('conn_failed');
      }
    });
    session.onFrame((frame, plaintext) => {
      rxQueueRef.current = rxQueueRef.current
        .then(async () => {
          if (frame.type === PacketType.RESUME) {
            const msg = new TextDecoder().decode(plaintext);
            if (msg === 'SAS_OK') {
              peerSasOkRef.current = true;
              setPeerSasOk(true);
              return;
            }
            // Require mutual SAS confirmation before accepting control transitions
            if (!localSasOkRef.current || !peerSasOkRef.current) return;
            if (msg === 'DECLINED') setStep('declined');
            if (msg.startsWith('ACCEPT')) {
              const { offset, prefixSha } = parseAcceptMsg(msg);
              void startSenderStreaming(offset, prefixSha);
            }
            return;
          }

          // CRITICAL SECURITY GATE: Never process MANIFEST, DATA, or COMPLETION before mutual SAS verification!
          if (!localSasOkRef.current || !peerSasOkRef.current) {
            logEvent('warn', 'TurboWebRTC', 'Blocked pre-SAS frame', { code: 'ERR_INVALID_STATE' });
            return;
          }

          if (frame.type === PacketType.MANIFEST) {
            const mRes = parseManifestBytes(plaintext);
            if (!mRes.ok) {
              setErrorMsg(mRes.message);
              setStep('failed');
              return;
            }
            const m = mRes.manifest;
            recvManifestRef.current = m;
            setIncomingManifest(m);
            setTotalBytes(m.totalEncodedBytes);
            activeSegIndexRef.current = 0;
            activeSegChunksRef.current = [];
            activeSegBytesRef.current = 0;
            completedSegsRef.current = [];
            recvBytesRef.current = 0;
            rxFinalizingRef.current = false;
            pendingResumeRef.current = { offset: 0, prefixSha: '', partialSeg: null, activeSegIndex: 0, completedSegs: [] };

            // Check for matching saved session to offer cross-restart prefix-verified resume
            const saved = await loadSession(m.transferId).catch(() => undefined);
            if (
              saved?.manifest &&
              saved.manifest.bundleSha256 === m.bundleSha256 &&
              saved.manifest.totalEncodedBytes === m.totalEncodedBytes &&
              m.totalEncodedBytes > 0
            ) {
              const hasher = await createSHA256();
              hasher.init();
              let resumeAt = 0;
              let nextSeg = 0;
              const doneSegs: number[] = [];
              let partialSeg: Uint8Array | null = null;
              for (let segIdx = 0; segIdx < m.segmentCount; segIdx++) {
                const seg = await getSegmentBytes(m.transferId, segIdx).catch(() => null);
                const expectedLen = segmentLengthAt(m.totalEncodedBytes, m.segmentSize, segIdx);
                if (!seg || seg.length === 0 || seg.length > expectedLen) break;
                hasher.update(seg);
                resumeAt += seg.length;
                if (seg.length === expectedLen) {
                  doneSegs.push(segIdx);
                  nextSeg = segIdx + 1;
                } else {
                  partialSeg = seg;
                  nextSeg = segIdx;
                  break;
                }
              }
              if (resumeAt > 0 && resumeAt < m.totalEncodedBytes) {
                pendingResumeRef.current = {
                  offset: resumeAt,
                  prefixSha: hasher.digest('hex'),
                  partialSeg,
                  activeSegIndex: nextSeg,
                  completedSegs: doneSegs,
                };
                setResumeOffset(resumeAt);
              } else {
                setResumeOffset(0);
              }
            } else {
              setResumeOffset(0);
            }

            const chk = await checkFreeStorageForTransfer(m.totalPlainBytes);
            if (!chk.ok) {
              setLowStorageMsg(chk.warning ?? `Free at least ${formatBytes(m.totalPlainBytes)}.`);
              setStep('rx_low_storage');
            } else {
              setStep('rx_approve');
            }
            return;
          }

          if (frame.type === PacketType.DATA) {
            const m = recvManifestRef.current;
            // Require explicit user approval AND enforce contiguous bounded offset
            if (!m || !approvedRef.current) return;
            if (awaitingFirstDataRef.current && frame.offset === 0n && recvBytesRef.current > 0) {
              // Sender rejected prefix or restarted cleanly from byte 0
              activeSegIndexRef.current = 0;
              activeSegChunksRef.current = [];
              activeSegBytesRef.current = 0;
              completedSegsRef.current = [];
              recvBytesRef.current = 0;
              setResumeOffset(0);
            }
            awaitingFirstDataRef.current = false;

            if (frame.offset !== BigInt(recvBytesRef.current) || recvBytesRef.current + plaintext.length > m.totalEncodedBytes) {
              setErrorMsg('Unexpected data offset or oversized payload rejected.');
              setStep('failed');
              return;
            }

            // Buffer only the active segment (<= 4 MiB) in RAM, flushing completed segments to OPFS/IDB
            let slicePos = 0;
            while (slicePos < plaintext.length) {
              const segIdx = activeSegIndexRef.current;
              const segTargetLen = segmentLengthAt(m.totalEncodedBytes, m.segmentSize, segIdx);
              const spaceLeft = segTargetLen - activeSegBytesRef.current;
              const take = Math.min(spaceLeft, plaintext.length - slicePos);
              const part = slicePos === 0 && take === plaintext.length ? plaintext : plaintext.slice(slicePos, slicePos + take);
              activeSegChunksRef.current.push(part);
              activeSegBytesRef.current += part.length;
              recvBytesRef.current += part.length;
              slicePos += take;

              if (activeSegBytesRef.current >= segTargetLen) {
                const segBytes =
                  activeSegChunksRef.current.length === 1
                    ? activeSegChunksRef.current[0]
                    : concatBytes(...activeSegChunksRef.current);
                await putSegmentBytes(m.transferId, segIdx, segBytes);
                completedSegsRef.current.push(segIdx);
                activeSegChunksRef.current = [];
                activeSegBytesRef.current = 0;
                activeSegIndexRef.current = segIdx + 1;
                if (recvBytesRef.current < m.totalEncodedBytes) {
                  await saveSession({
                    transferId: m.transferId,
                    role: 'receiver',
                    mode: 'turbo',
                    state: 'TRANSFERRING',
                    createdAt: Date.now(),
                    updatedAt: Date.now(),
                    manifest: m,
                    completedSegments: [...completedSegsRef.current],
                    bytesVerified: recvBytesRef.current,
                    resumeOffset: recvBytesRef.current,
                    resumeCount: resumeCountRef.current,
                    overheadBytes: 0,
                    extraSymbols: 0,
                    avgBytesPerSec: 0,
                    verifiedSha256Match: null,
                  }).catch(() => undefined);
                }
              }
            }

            const now = performance.now();
            if (now - lastUiTickRef.current >= 100 || recvBytesRef.current >= m.totalEncodedBytes) {
              lastUiTickRef.current = now;
              const elapsed = Math.max(0.1, (now - startMsRef.current) / 1000);
              const activeBase = pendingResumeRef.current.offset;
              setBytesDone(recvBytesRef.current);
              setSpeedBps(Math.max(0, recvBytesRef.current - activeBase) / elapsed);
            }

            if (recvBytesRef.current >= m.totalEncodedBytes) {
              await finalizeIncomingBundle(session, m);
            }
            return;
          }

          if (frame.type === PacketType.COMPLETION) {
            try {
              const ack = JSON.parse(new TextDecoder().decode(plaintext)) as { verified: boolean };
              const m = builtBundleRef.current?.manifest;
              if (ack.verified && m) {
                await deleteSessionAndData(m.transferId).catch(() => undefined);
                const dur = Math.max(100, performance.now() - startMsRef.current);
                await saveHistoryReport({
                  id: `${m.transferId}-${Date.now()}`,
                  transferId: m.transferId,
                  role: 'sender',
                  mode: 'turbo',
                  fileNames: m.files.map((f) => f.safeName),
                  totalBytes: m.totalPlainBytes,
                  finalStatus: 'COMPLETED',
                  verified: true,
                  resumeCount: resumeCountRef.current,
                  avgBytesPerSec: (m.totalPlainBytes * 1000) / dur,
                  overheadBytes: 0,
                  durationMs: dur,
                  finishedAt: Date.now(),
                }).catch(() => undefined);
              }
              setStep(ack.verified ? 'verified' : 'failed');
            } catch {
              setStep('failed');
            }
          }
        })
        .catch((err) => {
          logEvent('error', 'TurboWebRTC', `Frame handler error: ${String(err)}`);
          setErrorMsg(err instanceof Error ? err.message : String(err));
          setStep('failed');
        });
    });
  };

  // Receiver creates Offer QR (matches exact flow: Receiver shows QR, Sender scans!)
  const startReceiverOffer = async () => {
    setErrorMsg(null);
    const session = new WebRtcTurboSession(role);
    sessionRef.current = session;
    wireSession(session);
    try {
      const { uri } = await session.createOffer();
      setOfferUri(uri);
      setStep('rx_show_offer');
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : String(err));
      setStep('conn_failed');
    }
  };

  const applyOfferFromSender = async (raw: string) => {
    const offer = decodePairingUri<TurboPairingOffer>(raw.trim(), 'offer');
    if (!offer) {
      stopCam();
      setStep('invalid_qr');
      return;
    }
    stopCam();
    const session = new WebRtcTurboSession(role);
    sessionRef.current = session;
    wireSession(session);
    try {
      const { uri, sasCode: code } = await session.acceptOfferAndCreateAnswer(offer);
      setAnswerUri(uri);
      setSasCode(code);
      setStep('tx_show_reply');
      connTimerRef.current = window.setTimeout(() => {
        setStep((cur) => (cur === 'connecting' || cur === 'tx_show_reply' ? 'conn_failed' : cur));
      }, 45_000);
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : String(err));
      setStep('conn_failed');
    }
  };

  const applyReplyOnReceiver = async (raw: string) => {
    const ans = decodePairingUri<TurboPairingAnswer>(raw.trim(), 'answer');
    if (!ans || !sessionRef.current) {
      stopCam();
      setStep('invalid_qr');
      return;
    }
    stopCam();
    setStep('connecting');
    try {
      const { sasCode: code } = await sessionRef.current.acceptAnswer(ans);
      setSasCode(code);
      connTimerRef.current = window.setTimeout(() => {
        setStep((cur) => (cur === 'connecting' ? 'conn_failed' : cur));
      }, 20_000);
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : String(err));
      setStep('conn_failed');
    }
  };

  // Start sender manifest once both confirm SAS
  useEffect(() => {
    if (localSasOk && peerSasOk && step === 'sas_confirm') {
      if (role === 'sender') {
        void (async () => {
          try {
            const saved =
              resumingSession && resumingSession.mode === 'turbo' && resumingSession.role === 'sender'
                ? resumingSession
                : null;
            const built =
              builtBundleRef.current ??
              (await buildStreamingBundle(files, 'turbo', {
                transferIdHex: saved?.transferId,
                expectedManifest: saved?.manifest ?? null,
              }));
            builtBundleRef.current = built;
            setTotalBytes(built.manifest.totalEncodedBytes);
            await sessionRef.current?.sendEncrypted(PacketType.MANIFEST, 0n, serializeManifest(built.manifest));
            setStep('tx_waiting');
          } catch (err) {
            setErrorMsg(err instanceof Error ? err.message : String(err));
            setStep('failed');
          }
        })();
      }
    }
  }, [localSasOk, peerSasOk, step, role, files, resumingSession]);

  const startSenderStreaming = async (startOffset = 0, claimedPrefixSha: string | null = null) => {
    const session = sessionRef.current;
    if (!session) return;
    try {
      const saved =
        resumingSession && resumingSession.mode === 'turbo' && resumingSession.role === 'sender'
          ? resumingSession
          : null;
      const built =
        builtBundleRef.current ??
        (await buildStreamingBundle(files, 'turbo', {
          transferIdHex: saved?.transferId,
          expectedManifest: saved?.manifest ?? null,
        }));
      builtBundleRef.current = built;
      const total = built.manifest.totalEncodedBytes;

      let effectiveStart = 0;
      if (startOffset > 0 && startOffset < total && claimedPrefixSha) {
        const actualPrefix = await built.computePrefixSha256(startOffset);
        if (actualPrefix.toLowerCase() === claimedPrefixSha.toLowerCase()) {
          effectiveStart = startOffset;
          resumeCountRef.current += 1;
        } else {
          logEvent('warn', 'TurboWebRTC', 'Resume prefix hash mismatch; restarting from byte 0');
        }
      }

      setResumeOffset(effectiveStart);
      setTotalBytes(total);
      setBytesDone(effectiveStart);
      recvBytesRef.current = effectiveStart;
      lastDbCheckpointRef.current = effectiveStart;
      startMsRef.current = performance.now();
      pausedRef.current = false;
      setStep('transferring');

      await saveSession({
        transferId: built.manifest.transferId,
        role: 'sender',
        mode: 'turbo',
        state: 'TRANSFERRING',
        createdAt: Date.now(),
        updatedAt: Date.now(),
        manifest: built.manifest,
        completedSegments: [],
        bytesVerified: effectiveStart,
        resumeOffset: effectiveStart,
        resumeCount: resumeCountRef.current,
        overheadBytes: 0,
        extraSymbols: 0,
        avgBytesPerSec: 0,
        verifiedSha256Match: null,
      }).catch(() => undefined);

      await built.forEachChunk(effectiveStart, DEFAULT_TURBO_CHUNK_BYTES, async (off, chunk) => {
        while (pausedRef.current) {
          await new Promise((r) => setTimeout(r, 150));
        }
        await session.sendEncrypted(PacketType.DATA, BigInt(off), chunk);
        const sent = off + chunk.length;
        recvBytesRef.current = sent;
        if (sent - lastDbCheckpointRef.current >= 2 * 1024 * 1024) {
          lastDbCheckpointRef.current = sent;
          void saveSession({
            transferId: built.manifest.transferId,
            role: 'sender',
            mode: 'turbo',
            state: 'TRANSFERRING',
            createdAt: Date.now(),
            updatedAt: Date.now(),
            manifest: built.manifest,
            completedSegments: [],
            bytesVerified: sent,
            resumeOffset: sent,
            resumeCount: resumeCountRef.current,
            overheadBytes: 0,
            extraSymbols: 0,
            avgBytesPerSec: 0,
            verifiedSha256Match: null,
          }).catch(() => undefined);
        }
        const now = performance.now();
        if (now - lastUiTickRef.current >= 100 || sent >= total) {
          lastUiTickRef.current = now;
          const elapsed = Math.max(0.1, (now - startMsRef.current) / 1000);
          setBytesDone(sent);
          setSpeedBps(Math.max(0, sent - effectiveStart) / elapsed);
        }
      });

      setStep('verifying');
    } catch (err) {
      const m = builtBundleRef.current?.manifest;
      if (m) void persistPartialSegmentIfAny(m, 'PAUSED', err instanceof Error ? err.message : String(err));
      setErrorMsg(err instanceof Error ? err.message : String(err));
      setStep('failed');
    }
  };

  // QR Scanner effect for tx_scan_offer / rx_scan_reply
  useEffect(() => {
    if (step !== 'tx_scan_offer' && step !== 'rx_scan_reply') return;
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
          off.width = Math.min(720, videoRef.current.videoWidth);
          off.height = Math.round((off.width / videoRef.current.videoWidth) * videoRef.current.videoHeight);
          ctx.drawImage(videoRef.current, 0, 0, off.width, off.height);
          const items = await decodeQrFrames(ctx.getImageData(0, 0, off.width, off.height), 1);
          if (items.length > 0) {
            window.clearInterval(timer);
            const txt = items[0].text;
            if (step === 'tx_scan_offer') void applyOfferFromSender(txt);
            else void applyReplyOnReceiver(txt);
          }
        }, 420);
      } catch {
        setErrorMsg('Camera permission denied. Paste the pairing payload below instead.');
      }
    })();
    return () => {
      cancelled = true;
      window.clearInterval(timer);
      stopCam();
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [step]);

  // ---------- RENDER ----------
  if (step === 'net_setup' && role === 'sender' && files.length === 0) {
    return (
      <div className="screen-center">
        <div className="icon-circle amber"><ShieldAlert size={30} /></div>
        <h2 className="screen-title">Reselect source file</h2>
        <p className="screen-sub">The browser cleared access to your previously selected file. Select it again to verify and send.</p>
        <input
          ref={reselectRef}
          type="file"
          multiple
          hidden
          onChange={(e) => {
            const picked = e.target.files ? Array.from(e.target.files) : [];
            e.target.value = '';
            if (picked.length > 0 && onAddFiles) {
              onAddFiles(picked);
            }
          }}
        />
        <div className="actions-col" style={{ width: '100%' }}>
          <button className="btn btn-primary" onClick={() => reselectRef.current?.click()}>Choose files</button>
          <button className="btn btn-text" onClick={onDoneHome}>Cancel</button>
        </div>
      </div>
    );
  }

  if (step === 'net_setup') {
    return (
      <div className="screen">
        <div className="icon-circle cyan"><Wifi size={30} /></div>
        <h2 className="screen-title">Connect to one network</h2>
        <p className="screen-sub">A browser cannot create a hotspot or use Wi-Fi Direct. Zero internet or STUN/TURN servers are used.</p>
        <div className="row-list">
          <div className="info-row"><div className="row-body"><div className="row-title">1. Connect both devices</div><div className="row-sub">Same Wi-Fi/Ethernet router or phone hotspot</div></div></div>
          <div className="info-row"><div className="row-body"><div className="row-title">No webcam on PC? (Android ↔ PC)</div><div className="row-sub">On Android tap <b>Turbo → PC / Browser (Browser Link)</b>, then open the short <code>http://192.168.x.x:8080/…</code> link in a new browser tab.</div></div></div>
          <div className="info-row"><div className="row-body"><div className="row-title">Encrypted WebRTC (QR pairing)</div><div className="row-sub">Requires both devices on the same network; receiver shows Offer QR, sender scans it and returns Reply QR (or paste fallback).</div></div></div>
        </div>
        <div className="actions-col">
          <button
            className="btn btn-primary"
            onClick={() => {
              if (role === 'receiver') void startReceiverOffer();
              else setStep('tx_scan_offer');
            }}
          >
            Both are connected
          </button>
          <button className="btn btn-text" onClick={onDoneHome}>Cancel</button>
        </div>
      </div>
    );
  }

  if (step === 'rx_show_offer' || step === 'tx_show_reply') {
    const uri = step === 'rx_show_offer' ? offerUri : answerUri;
    return (
      <div className="screen">
        <h2 className="screen-title">{step === 'rx_show_offer' ? 'Ready to receive' : 'Show this reply code'}</h2>
        <p className="screen-sub">
          {step === 'rx_show_offer'
            ? 'Let the sender scan this code.'
            : 'The receiver scans this to finish connecting.'}
        </p>
        <div className="qr-card">
          <canvas ref={qrCanvasRef} className="qr-canvas" aria-label="Turbo WebRTC pairing QR code" />
        </div>
        <button className="btn btn-secondary btn-sm" onClick={() => void navigator.clipboard?.writeText(uri)}>
          <Copy size={14} /> Copy pairing code (fallback for large SDP)
        </button>
        <div className="actions-col">
          {step === 'rx_show_offer' ? (
            <button className="btn btn-primary" onClick={() => setStep('rx_scan_reply')}>
              <Camera size={16} /> Scan sender reply code
            </button>
          ) : (
            <div className="notice info">Waiting for receiver to scan your reply code…</div>
          )}
          <button className="btn btn-text" onClick={() => { sessionRef.current?.close(); onDoneHome(); }}>Cancel</button>
        </div>
      </div>
    );
  }

  if (step === 'tx_scan_offer' || step === 'rx_scan_reply') {
    return (
      <div className="screen">
        <h2 className="screen-title">{step === 'tx_scan_offer' ? 'Scan receiver QR' : 'Scan the reply code'}</h2>
        <p className="screen-sub">Point at the code on the other device.</p>
        <div className="camera-box">
          <video ref={videoRef} muted playsInline />
          <div className="camera-frame" />
        </div>
        {errorMsg && <div className="notice warn">{errorMsg}</div>}
        <div className="field">
          <label htmlFor="pair-paste">Or paste pairing payload</label>
          <textarea id="pair-paste" rows={2} placeholder="photonshare://..." value={pasteText} onChange={(e) => setPasteText(e.target.value)} />
        </div>
        <div className="actions-col">
          <button
            className="btn btn-primary"
            disabled={!pasteText.trim()}
            onClick={() => void (step === 'tx_scan_offer' ? applyOfferFromSender(pasteText) : applyReplyOnReceiver(pasteText))}
          >
            Apply code
          </button>
          <button className="btn btn-text" onClick={() => { stopCam(); onDoneHome(); }}>Cancel</button>
        </div>
      </div>
    );
  }

  if (step === 'invalid_qr') {
    return (
      <div className="screen-center">
        <div className="icon-circle amber"><ShieldAlert size={30} /></div>
        <h2 className="screen-title">Not a PhotonShare code</h2>
        <p className="screen-sub">Scan the pairing code shown by the other PhotonShare device.</p>
        <div className="actions-col" style={{ width: '100%' }}>
          <button
            className="btn btn-primary"
            onClick={() => setStep(role === 'sender' ? 'tx_scan_offer' : 'rx_scan_reply')}
          >
            Scan again
          </button>
          <button className="btn btn-text" onClick={onDoneHome}>Cancel</button>
        </div>
      </div>
    );
  }

  if (step === 'connecting') {
    return (
      <div className="screen-center">
        <div className="icon-circle cyan"><Wifi size={30} /></div>
        <h2 className="screen-title">Connecting…</h2>
        <p className="screen-sub">Keep both devices on the same Wi-Fi or hotspot.</p>
        <div className="actions-col" style={{ width: '100%' }}>
          <button className="btn btn-text" onClick={() => { sessionRef.current?.close(); onDoneHome(); }}>Cancel</button>
        </div>
      </div>
    );
  }

  if (step === 'conn_failed') {
    return (
      <div className="screen-center">
        <div className="icon-circle danger"><XCircle size={30} /></div>
        <h2 className="screen-title">Couldn’t connect</h2>
        <p className="screen-sub">{errorMsg ?? 'Check that both devices share the same Wi-Fi network without AP isolation, then pair again.'}</p>
        <div className="actions-col" style={{ width: '100%' }}>
          <button className="btn btn-primary" onClick={() => setStep('net_setup')}>Pair again</button>
          <button className="btn btn-text" onClick={onDoneHome}>Cancel</button>
        </div>
      </div>
    );
  }

  if (step === 'sas_confirm') {
    return (
      <div className="screen-center">
        <div className="icon-circle amber"><ShieldCheck size={30} /></div>
        <h2 className="screen-title">Do the codes match?</h2>
        <p className="screen-sub">Check the code on the other device. Pairing secrets are now hidden.</p>
        <div className="sas-digits">{sasCode.slice(0, 3)} {sasCode.slice(3)}</div>
        <div className="actions-col" style={{ width: '100%' }}>
          <button
            className="btn btn-primary"
            disabled={localSasOk}
            onClick={async () => {
              localSasOkRef.current = true;
              setLocalSasOk(true);
              await sessionRef.current?.sendEncrypted(PacketType.RESUME, 0n, new TextEncoder().encode('SAS_OK'));
            }}
          >
            {localSasOk ? (peerSasOk ? 'Starting…' : 'Waiting for other device…') : 'Codes match'}
          </button>
          <button className="btn btn-danger-text" onClick={() => { sessionRef.current?.close(); onDoneHome(); }}>
            They differ, cancel
          </button>
        </div>
      </div>
    );
  }

  if (step === 'tx_waiting') {
    return (
      <div className="screen-center">
        <div className="icon-circle cyan"><Lock size={30} /></div>
        <h2 className="screen-title">Waiting for the receiver</h2>
        <p className="screen-sub">They need to accept {files.length} file{files.length > 1 ? 's' : ''}.</p>
        <div className="actions-col" style={{ width: '100%' }}>
          <button className="btn btn-text" onClick={() => { sessionRef.current?.close(); onDoneHome(); }}>Cancel</button>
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
              if (!incomingManifest) return;
              const chk = await checkFreeStorageForTransfer(incomingManifest.totalPlainBytes);
              if (chk.ok) setStep('rx_approve');
              else setLowStorageMsg(chk.warning ?? 'Still low on storage.');
            }}
          >
            Try again
          </button>
          <button className="btn btn-text" onClick={() => { sessionRef.current?.close(); onDoneHome(); }}>Cancel</button>
        </div>
      </div>
    );
  }

  if (step === 'rx_approve' && incomingManifest) {
    return (
      <div className="screen">
        <h2 className="screen-title">Receive {incomingManifest.files.length} file{incomingManifest.files.length > 1 ? 's' : ''}?</h2>
        <p className="screen-sub">
          {formatBytes(incomingManifest.totalPlainBytes)}. Nothing is saved until you accept.
          {resumeOffset > 0 ? ` Resuming from ${formatBytes(resumeOffset)} (SHA-256 prefix verified).` : ''}
        </p>
        <div className="row-list">
          {incomingManifest.files.map((f) => (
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
              const session = sessionRef.current;
              if (!session) return;
              const pr = pendingResumeRef.current;
              if (pr.offset > 0 && pr.prefixSha.length === 64) {
                activeSegIndexRef.current = pr.activeSegIndex;
                activeSegChunksRef.current = pr.partialSeg ? [pr.partialSeg] : [];
                activeSegBytesRef.current = pr.partialSeg ? pr.partialSeg.length : 0;
                completedSegsRef.current = [...pr.completedSegs];
                recvBytesRef.current = pr.offset;
                resumeCountRef.current += 1;
                setBytesDone(pr.offset);
              } else {
                activeSegIndexRef.current = 0;
                activeSegChunksRef.current = [];
                activeSegBytesRef.current = 0;
                completedSegsRef.current = [];
                recvBytesRef.current = 0;
                setBytesDone(0);
              }
              approvedRef.current = true;
              awaitingFirstDataRef.current = true;
              rxFinalizingRef.current = false;
              startMsRef.current = performance.now();
              const acceptMsg = pr.offset > 0 && pr.prefixSha.length === 64 ? `ACCEPT:${pr.offset}:${pr.prefixSha}` : 'ACCEPT:0';
              if (incomingManifest.totalEncodedBytes === 0) {
                await session.sendEncrypted(PacketType.RESUME, 0n, new TextEncoder().encode(acceptMsg));
                await finalizeIncomingBundle(session, incomingManifest);
              } else {
                setStep('transferring');
                await session.sendEncrypted(PacketType.RESUME, 0n, new TextEncoder().encode(acceptMsg));
              }
            }}
          >
            Accept
          </button>
          <button
            className="btn btn-danger-text"
            onClick={async () => {
              await sessionRef.current?.sendEncrypted(PacketType.RESUME, 0n, new TextEncoder().encode('DECLINED'));
              sessionRef.current?.close();
              onDoneHome();
            }}
          >
            Decline
          </button>
        </div>
      </div>
    );
  }

  if (step === 'declined') {
    return (
      <div className="screen-center">
        <div className="icon-circle danger"><XCircle size={30} /></div>
        <h2 className="screen-title">Transfer declined</h2>
        <p className="screen-sub">The receiver declined. No files were saved and the session is closed.</p>
        <div className="actions-col" style={{ width: '100%' }}>
          <button className="btn btn-primary" onClick={onDoneHome}>Back to home</button>
        </div>
      </div>
    );
  }

  if (step === 'transferring' || step === 'paused') {
    const pct = totalBytes > 0 ? Math.min(100, Math.round((bytesDone / totalBytes) * 100)) : 0;
    const rem = speedBps > 0 ? Math.max(0, totalBytes - bytesDone) / speedBps : NaN;
    return (
      <div className="screen">
        <h2 className="screen-title">{step === 'paused' ? 'Paused' : role === 'sender' ? 'Transferring' : 'Receiving'}</h2>
        <button
          type="button"
          style={{ background: 'none', border: 'none', padding: 0, textAlign: 'left', cursor: 'pointer' }}
          onClick={() => setShowDetail((v) => !v)}
        >
          <div className="big-pct">{pct}%</div>
          <div className="progress-track" style={{ marginTop: 10 }}>
            <div className="progress-bar" style={{ width: `${pct}%` }} />
          </div>
          <div className="row-sub mono" style={{ marginTop: 8 }}>
            {formatBytes(bytesDone)} of {formatBytes(totalBytes)} · {formatBytes(speedBps)}/s · Tap for details
          </div>
        </button>

        {showDetail && (
          <div className="row-list">
            <div className="info-row"><div className="row-body"><div className="row-title">Time left (rolling)</div><div className="row-sub mono">{formatDuration(rem)}</div></div></div>
            <div className="info-row"><div className="row-body"><div className="row-title">Resumed from</div><div className="row-sub mono">Byte offset {resumeOffset.toLocaleString()}</div></div></div>
          </div>
        )}

        <div className="actions-col">
          <button
            className="btn btn-secondary"
            onClick={() => {
              pausedRef.current = !pausedRef.current;
              if (pausedRef.current) {
                const m = recvManifestRef.current ?? builtBundleRef.current?.manifest;
                if (m) void persistPartialSegmentIfAny(m, 'PAUSED');
              }
              setStep(pausedRef.current ? 'paused' : 'transferring');
            }}
          >
            {step === 'paused' ? <Play size={16} /> : <Pause size={16} />}
            {step === 'paused' ? 'Resume' : 'Pause'}
          </button>
          <button className="btn btn-danger-text" onClick={() => setStep('cancel_confirm')}>Cancel</button>
        </div>
      </div>
    );
  }

  if (step === 'cancel_confirm') {
    return (
      <div className="screen-center">
        <div className="icon-circle amber"><Pause size={28} /></div>
        <h2 className="screen-title">Cancel this transfer?</h2>
        <p className="screen-sub">Partly received data will be deleted.</p>
        <div className="actions-col" style={{ width: '100%' }}>
          <button className="btn btn-primary" onClick={() => setStep('transferring')}>Keep transfer</button>
          <button
            className="btn btn-danger-text"
            onClick={() => {
              const tid = recvManifestRef.current?.transferId ?? builtBundleRef.current?.manifest.transferId;
              if (tid) void deleteSessionAndData(tid).catch(() => undefined);
              sessionRef.current?.close();
              onDoneHome();
            }}
          >
            Cancel and delete
          </button>
        </div>
      </div>
    );
  }

  if (step === 'verifying') {
    return (
      <div className="screen-center">
        <div className="icon-circle cyan"><CheckCircle2 size={30} /></div>
        <h2 className="screen-title">Checking files</h2>
        <p className="screen-sub">All data has arrived. Comparing SHA-256 before saving.</p>
      </div>
    );
  }

  if (step === 'verified' || step === 'partial') {
    const okCount = reconstructed.filter((f) => f.verified).length;
    return (
      <div className="screen">
        <div className="screen-center" style={{ flex: 0 }}>
          <div className={`icon-circle ${step === 'verified' ? 'success' : 'amber'}`}><CheckCircle2 size={32} /></div>
          <h2 className="screen-title">
            {role === 'sender'
              ? 'Files verified'
              : step === 'verified'
                ? 'Files verified'
                : `${okCount} of ${reconstructed.length} files verified`}
          </h2>
          <p className="screen-sub">
            {role === 'sender'
              ? 'The receiver confirmed SHA-256 verification.'
              : 'Download them to keep a copy outside the browser. Never auto-opened.'}
          </p>
        </div>
        {role === 'receiver' && (
          <div className="row-list">
            {reconstructed.map((f) => (
              <div key={f.entry.index} className="info-row">
                <div className="row-body">
                  <div className="row-title">{f.entry.displayName}</div>
                  <div className="row-sub mono">{formatBytes(f.entry.size)} · {f.verified ? 'SHA-256 matched' : 'Check failed, not saved'}</div>
                </div>
                {f.verified && (
                  <div style={{ display: 'flex', gap: 6 }}>
                    <button
                      className="btn btn-secondary btn-sm"
                      onClick={() => void navigator.clipboard?.writeText(f.entry.sha256)}
                    >
                      <Copy size={13} /> SHA-256
                    </button>
                    <button
                      className="btn btn-primary btn-sm"
                      onClick={() => void triggerBrowserDownloadBlob(f.blob, f.entry.safeName)}
                    >
                      <Download size={14} /> Save
                    </button>
                  </div>
                )}
              </div>
            ))}
          </div>
        )}
        <div className="actions-col">
          {role === 'receiver' && step === 'verified' && (
            <button
              className="btn btn-primary"
              onClick={async () => {
                for (const f of reconstructed) {
                  if (f.verified) await triggerBrowserDownloadBlob(f.blob, f.entry.safeName);
                }
              }}
            >
              <Download size={16} /> Download all
            </button>
          )}
          <button className="btn btn-text" onClick={() => { sessionRef.current?.close(); onDoneHome(); }}>Back to home</button>
        </div>
      </div>
    );
  }

  return (
    <div className="screen-center">
      <div className="icon-circle danger"><XCircle size={30} /></div>
      <h2 className="screen-title">File check failed</h2>
      <p className="screen-sub">{errorMsg ?? 'The damaged copy was not saved. Ask the sender to send it again.'}</p>
      <div className="actions-col" style={{ width: '100%' }}>
        <button className="btn btn-primary" onClick={() => { sessionRef.current?.close(); onDoneHome(); }}>Back to home</button>
      </div>
    </div>
  );
}
