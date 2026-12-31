import { bytesEqual, fromBase64Url, toBase64Url, randomBytes, concatBytes } from '../protocol/bytes';
import {
  MAX_TURBO_FRAME_BYTES,
  PROTOCOL_VERSION,
  PacketFlags,
  PacketType,
  WEB_SUPPORTED_FEATURES,
  WEBRTC_BUFFER_HIGH_WATER,
  WEBRTC_BUFFER_LOW_WATER,
  WEBRTC_SCTP_SLICE_BYTES,
  type PacketTypeValue,
} from '../protocol/constants';
import {
  aesGcmDecrypt,
  aesGcmEncrypt,
  deriveEcdhSharedSecret,
  deriveTurboKeys,
  generateEcdhKeyPair,
  makeTurboNonce,
} from '../protocol/crypto';
import { buildTurboAad, decodeTurboFrame, encodeTurboFrame, type TurboFrame } from '../protocol/packets';

export interface TurboPairingOffer {
  v: number;
  m: 'webrtc';
  tid: string; // base64url 16 bytes
  pk: string;  // base64url raw P-256 public key
  sec: string; // base64url 16 bytes one-time secret
  sdp: string;
  feat: number;
}

export interface TurboPairingAnswer {
  v: number;
  tid: string;
  pk: string;
  sdp: string;
  feat: number;
}

export function encodePairingUri(kind: 'offer' | 'answer', obj: TurboPairingOffer | TurboPairingAnswer): string {
  const bytes = new TextEncoder().encode(JSON.stringify(obj));
  return `photonshare://${kind}?data=${toBase64Url(bytes)}`;
}

export function decodePairingUri<T>(uri: string, expectedKind: 'offer' | 'answer'): T | null {
  const prefix = `photonshare://${expectedKind}?data=`;
  if (!uri.startsWith(prefix)) return null;
  try {
    const json = new TextDecoder().decode(fromBase64Url(uri.slice(prefix.length)));
    const obj = JSON.parse(json) as Record<string, unknown>;
    if (!obj || typeof obj !== 'object') return null;
    if (obj.v !== PROTOCOL_VERSION) return null;
    if (typeof obj.tid !== 'string' || typeof obj.pk !== 'string' || typeof obj.sdp !== 'string') return null;
    if (fromBase64Url(obj.tid).length !== 16) return null;
    if (fromBase64Url(obj.pk).length !== 65) return null;
    if (expectedKind === 'offer') {
      if (obj.m !== 'webrtc' || typeof obj.sec !== 'string' || fromBase64Url(obj.sec).length !== 16) return null;
    }
    return obj as T;
  } catch {
    return null;
  }
}

/**
 * Wait until local ICE gathering completes so the full SDP can fit in QR pairing
 * with ZERO external STUN/TURN servers (fully offline over local Wi-Fi / hotspot).
 */
function waitForIceComplete(pc: RTCPeerConnection, timeoutMs = 4500): Promise<void> {
  if (pc.iceGatheringState === 'complete') return Promise.resolve();
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      pc.removeEventListener('icegatheringstatechange', onChange);
      resolve();
    }, timeoutMs);
    const onChange = () => {
      if (pc.iceGatheringState === 'complete') {
        clearTimeout(timer);
        pc.removeEventListener('icegatheringstatechange', onChange);
        resolve();
      }
    };
    pc.addEventListener('icegatheringstatechange', onChange);
  });
}

/**
 * Reassembles length-prefixed Turbo binary frames delivered across 16 KiB SCTP slices.
 */
class StreamFrameReassembler {
  private buffer: Uint8Array = new Uint8Array(0);

  push(chunk: Uint8Array): TurboFrame[] {
    this.buffer = concatBytes(this.buffer, chunk);
    const frames: TurboFrame[] = [];
    while (this.buffer.length >= 36) {
      const view = new DataView(this.buffer.buffer, this.buffer.byteOffset, this.buffer.byteLength);
      // Verify magic bytes immediately before allocating/buffering
      if (
        this.buffer[0] !== 0x50 ||
        this.buffer[1] !== 0x54 ||
        this.buffer[2] !== 0x46 ||
        this.buffer[3] !== 0x31
      ) {
        throw new Error('ERR_BAD_MAGIC: invalid Turbo stream header');
      }
      const declaredLen = view.getUint32(32, false);
      if (declaredLen > MAX_TURBO_FRAME_BYTES) {
        throw new Error(`ERR_BAD_LENGTH: declared frame length ${declaredLen} exceeds max`);
      }
      const totalLen = 36 + declaredLen;
      if (this.buffer.length < totalLen) break;
      const raw = this.buffer.slice(0, totalLen);
      this.buffer = this.buffer.slice(totalLen);
      const decoded = decodeTurboFrame(raw);
      if (decoded.ok) {
        frames.push(decoded.value);
      } else {
        throw new Error(`${decoded.code}: ${decoded.message}`);
      }
    }
    return frames;
  }
}

export class WebRtcTurboSession {
  private pc: RTCPeerConnection | null = null;
  private dc: RTCDataChannel | null = null;
  private ecdhKeyPair: CryptoKeyPair | null = null;
  private qrSecret: Uint8Array | null = null;
  private transferIdBytes: Uint8Array | null = null;
  private sessionKey: Uint8Array | null = null;
  public sasCode: string | null = null;
  private sendSeq = 1n;
  private recvSeq = 1n;
  private readonly reassembler = new StreamFrameReassembler();

  private onFrameHandler: ((frame: TurboFrame, plaintext: Uint8Array) => void) | null = null;
  private onOpenHandler: (() => void) | null = null;
  private onCloseHandler: ((reason: string) => void) | null = null;

  onFrame(handler: (frame: TurboFrame, plaintext: Uint8Array) => void): void {
    this.onFrameHandler = handler;
  }
  onOpen(handler: () => void): void {
    this.onOpenHandler = handler;
  }
  onClose(handler: (reason: string) => void): void {
    this.onCloseHandler = handler;
  }

  private createPeerConnection(): RTCPeerConnection {
    // Strictly offline: zero STUN/TURN servers
    const pc = new RTCPeerConnection({ iceServers: [] });
    pc.onconnectionstatechange = () => {
      if (pc.connectionState === 'failed' || pc.connectionState === 'disconnected' || pc.connectionState === 'closed') {
        this.onCloseHandler?.(pc.connectionState);
      }
    };
    this.pc = pc;
    return pc;
  }

  private attachDataChannel(dc: RTCDataChannel): void {
    dc.binaryType = 'arraybuffer';
    dc.bufferedAmountLowThreshold = WEBRTC_BUFFER_LOW_WATER;
    dc.onopen = () => this.onOpenHandler?.();
    dc.onclose = () => this.onCloseHandler?.('channel-closed');
    dc.onmessage = async (ev) => {
      try {
        const chunk = new Uint8Array(ev.data as ArrayBuffer);
        const frames = this.reassembler.push(chunk);
        for (const frame of frames) {
          // Mandatory encryption & Transfer ID binding in Turbo mode
          if ((frame.flags & PacketFlags.ENCRYPTED) === 0 || !this.sessionKey || !this.transferIdBytes) {
            throw new Error('ERR_DECRYPT_FAILED: unencrypted Turbo frame rejected');
          }
          if (!bytesEqual(frame.transferId, this.transferIdBytes)) {
            throw new Error('ERR_PAIRING_FAILED: Turbo frame Transfer ID mismatch');
          }
          if (frame.payload.length < 24) throw new Error('Encrypted frame truncated');
          const view = new DataView(frame.payload.buffer, frame.payload.byteOffset, 8);
          const seq = view.getBigUint64(0, false);
          if (seq < this.recvSeq) throw new Error('Replay frame rejected');
          const peerDir = this.role === 'receiver' ? 'S2R1' : 'R2S1';
          const nonce = makeTurboNonce(peerDir, seq);
          const aad = buildTurboAad(frame.type, frame.flags, frame.transferId, frame.offset, seq);
          const ct = frame.payload.slice(8);
          const pt = await aesGcmDecrypt(this.sessionKey, nonce, ct, aad);
          this.recvSeq = seq + 1n;
          this.onFrameHandler?.(frame, pt);
        }
      } catch (err) {
        this.onCloseHandler?.(`frame-error: ${err instanceof Error ? err.message : String(err)}`);
      }
    };
    this.dc = dc;
  }

  private role: 'sender' | 'receiver';

  constructor(role: 'sender' | 'receiver' = 'receiver') {
    this.role = role;
  }

  async createOffer(): Promise<{ offer: TurboPairingOffer; uri: string; transferIdBytes: Uint8Array }> {
    const ecdh = await generateEcdhKeyPair();
    this.ecdhKeyPair = ecdh.keyPair;
    const tid = randomBytes(16);
    const sec = randomBytes(16);
    this.transferIdBytes = tid;
    this.qrSecret = sec;

    const pc = this.createPeerConnection();
    const dc = pc.createDataChannel('photonshare-turbo', { ordered: true });
    this.attachDataChannel(dc);

    const offerDesc = await pc.createOffer();
    await pc.setLocalDescription(offerDesc);
    await waitForIceComplete(pc);

    const offer: TurboPairingOffer = {
      v: PROTOCOL_VERSION,
      m: 'webrtc',
      tid: toBase64Url(tid),
      pk: toBase64Url(ecdh.publicKeyRaw),
      sec: toBase64Url(sec),
      sdp: pc.localDescription?.sdp ?? offerDesc.sdp ?? '',
      feat: WEB_SUPPORTED_FEATURES,
    };
    return { offer, uri: encodePairingUri('offer', offer), transferIdBytes: tid };
  }

  async acceptOfferAndCreateAnswer(
    offer: TurboPairingOffer,
  ): Promise<{ answer: TurboPairingAnswer; uri: string; sasCode: string; transferIdBytes: Uint8Array }> {
    const tid = fromBase64Url(offer.tid);
    const sec = fromBase64Url(offer.sec);
    const peerPk = fromBase64Url(offer.pk);
    this.transferIdBytes = tid;
    this.qrSecret = sec;

    const ecdh = await generateEcdhKeyPair();
    this.ecdhKeyPair = ecdh.keyPair;
    const shared = await deriveEcdhSharedSecret(ecdh.keyPair.privateKey, peerPk);
    const keys = await deriveTurboKeys(shared, sec, tid);
    this.sessionKey = keys.sessionKey;
    this.sasCode = keys.sasCode;

    const pc = this.createPeerConnection();
    pc.ondatachannel = (ev) => this.attachDataChannel(ev.channel);
    await pc.setRemoteDescription({ type: 'offer', sdp: offer.sdp });
    const answerDesc = await pc.createAnswer();
    await pc.setLocalDescription(answerDesc);
    await waitForIceComplete(pc);

    const answer: TurboPairingAnswer = {
      v: PROTOCOL_VERSION,
      tid: offer.tid,
      pk: toBase64Url(ecdh.publicKeyRaw),
      sdp: pc.localDescription?.sdp ?? answerDesc.sdp ?? '',
      feat: WEB_SUPPORTED_FEATURES,
    };
    return { answer, uri: encodePairingUri('answer', answer), sasCode: keys.sasCode, transferIdBytes: tid };
  }

  async acceptAnswer(answer: TurboPairingAnswer): Promise<{ sasCode: string }> {
    if (!this.pc || !this.ecdhKeyPair || !this.qrSecret || !this.transferIdBytes) {
      throw new Error('Offer has not been created yet');
    }
    if (!bytesEqual(fromBase64Url(answer.tid), this.transferIdBytes)) {
      throw new Error('Reply Transfer ID does not match active offer');
    }
    const peerPk = fromBase64Url(answer.pk);
    const shared = await deriveEcdhSharedSecret(this.ecdhKeyPair.privateKey, peerPk);
    const keys = await deriveTurboKeys(shared, this.qrSecret, this.transferIdBytes);
    this.sessionKey = keys.sessionKey;
    this.sasCode = keys.sasCode;
    await this.pc.setRemoteDescription({ type: 'answer', sdp: answer.sdp });
    return { sasCode: keys.sasCode };
  }

  async sendEncrypted(type: PacketTypeValue, offset: bigint, plaintext: Uint8Array): Promise<void> {
    if (!this.dc || this.dc.readyState !== 'open' || !this.sessionKey || !this.transferIdBytes) {
      throw new Error('Turbo data channel not open or key not ready');
    }
    const seq = this.sendSeq++;
    const dir = this.role === 'sender' ? 'S2R1' : 'R2S1';
    const nonce = makeTurboNonce(dir, seq);
    const aad = buildTurboAad(type, PacketFlags.ENCRYPTED, this.transferIdBytes, offset, seq);
    const ct = await aesGcmEncrypt(this.sessionKey, nonce, plaintext, aad);
    const seqBuf = new Uint8Array(8);
    new DataView(seqBuf.buffer).setBigUint64(0, seq, false);
    const payload = concatBytes(seqBuf, ct);
    const raw = encodeTurboFrame({
      type,
      flags: PacketFlags.ENCRYPTED,
      transferId: this.transferIdBytes,
      offset,
      payload,
    });

    for (let i = 0; i < raw.length; i += WEBRTC_SCTP_SLICE_BYTES) {
      if (this.dc.bufferedAmount > WEBRTC_BUFFER_HIGH_WATER) {
        await new Promise<void>((resolve) => {
          const onLow = () => {
            this.dc?.removeEventListener('bufferedamountlow', onLow);
            resolve();
          };
          this.dc?.addEventListener('bufferedamountlow', onLow);
        });
      }
      this.dc.send(raw.slice(i, i + WEBRTC_SCTP_SLICE_BYTES));
    }
  }

  async sendCompletionAck(verified: boolean, sha256Hex: string): Promise<void> {
    const body = new TextEncoder().encode(JSON.stringify({ verified, sha256Hex }));
    await this.sendEncrypted(PacketType.COMPLETION, 0n, body);
  }

  close(): void {
    try {
      this.dc?.close();
      this.pc?.close();
    } catch {
      // ignore
    }
    this.dc = null;
    this.pc = null;
    this.sessionKey = null;
    this.qrSecret = null;
  }
}
