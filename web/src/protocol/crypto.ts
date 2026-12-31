import { argon2id } from 'hash-wasm';
import { concatBytes, toArrayBuffer, toHex } from './bytes';
import type { Argon2Params } from './manifest';

const encoder = new TextEncoder();

export async function sha256Bytes(data: Uint8Array): Promise<Uint8Array> {
  const digest = await crypto.subtle.digest('SHA-256', toArrayBuffer(data));
  return new Uint8Array(digest);
}

export async function sha256Hex(data: Uint8Array): Promise<string> {
  return toHex(await sha256Bytes(data));
}

export async function hkdfSha256(
  ikm: Uint8Array,
  salt: Uint8Array,
  info: Uint8Array,
  lengthBytes: number,
): Promise<Uint8Array> {
  const key = await crypto.subtle.importKey('raw', toArrayBuffer(ikm), 'HKDF', false, ['deriveBits']);
  const bits = await crypto.subtle.deriveBits(
    { name: 'HKDF', hash: 'SHA-256', salt: toArrayBuffer(salt), info: toArrayBuffer(info) },
    key,
    lengthBytes * 8,
  );
  return new Uint8Array(bits);
}

export async function generateEcdhKeyPair(): Promise<{ keyPair: CryptoKeyPair; publicKeyRaw: Uint8Array }> {
  const keyPair = await crypto.subtle.generateKey({ name: 'ECDH', namedCurve: 'P-256' }, true, ['deriveBits']);
  const raw = await crypto.subtle.exportKey('raw', keyPair.publicKey);
  return { keyPair, publicKeyRaw: new Uint8Array(raw) };
}

export async function deriveEcdhSharedSecret(privateKey: CryptoKey, peerPublicKeyRaw: Uint8Array): Promise<Uint8Array> {
  const peerKey = await crypto.subtle.importKey(
    'raw',
    toArrayBuffer(peerPublicKeyRaw),
    { name: 'ECDH', namedCurve: 'P-256' },
    false,
    [],
  );
  const bits = await crypto.subtle.deriveBits({ name: 'ECDH', public: peerKey }, privateKey, 256);
  return new Uint8Array(bits);
}

export async function deriveTurboKeys(
  ecdhSecret: Uint8Array,
  qrSecret: Uint8Array,
  transferId: Uint8Array,
): Promise<{ salt: Uint8Array; sessionKey: Uint8Array; sasCode: string }> {
  const ikm = concatBytes(ecdhSecret, qrSecret);
  const salt = await sha256Bytes(concatBytes(encoder.encode('PhotonShare-v1-salt'), transferId));
  const sessionKey = await hkdfSha256(
    ikm,
    salt,
    concatBytes(encoder.encode('PhotonShare-v1-turbo-enc'), transferId),
    32,
  );
  const sasBytes = await hkdfSha256(
    ikm,
    salt,
    concatBytes(encoder.encode('PhotonShare-v1-turbo-sas'), transferId),
    4,
  );
  const view = new DataView(sasBytes.buffer, sasBytes.byteOffset, 4);
  const sasCode = String((view.getUint32(0, false) & 0x7fffffff) % 1_000_000).padStart(6, '0');
  return { salt, sessionKey, sasCode };
}

export async function deriveOpticalKeysFromRaw(
  kdfOut: Uint8Array,
  salt: Uint8Array,
  transferId: Uint8Array,
): Promise<{ segmentKey: Uint8Array; manifestKey: Uint8Array }> {
  const segmentKey = await hkdfSha256(
    kdfOut,
    salt,
    concatBytes(encoder.encode('PhotonShare-v1-optical-seg'), transferId),
    32,
  );
  const manifestKey = await hkdfSha256(
    kdfOut,
    salt,
    concatBytes(encoder.encode('PhotonShare-v1-optical-manifest'), transferId),
    32,
  );
  return { segmentKey, manifestKey };
}

export async function deriveOpticalKeysFromPassphrase(
  passphrase: string,
  salt: Uint8Array,
  transferId: Uint8Array,
  params?: Partial<Pick<Argon2Params, 'memoryKiB' | 'iterations' | 'parallelism'>>,
): Promise<{ kdfParams: Argon2Params; segmentKey: Uint8Array; manifestKey: Uint8Array }> {
  const memoryKiB = params?.memoryKiB ?? 65536;
  const iterations = params?.iterations ?? 2;
  const parallelism = params?.parallelism ?? 1;

  const kdfOut = await argon2id({
    password: passphrase,
    salt,
    parallelism,
    iterations,
    memorySize: memoryKiB,
    hashLength: 32,
    outputType: 'binary',
  });

  const keys = await deriveOpticalKeysFromRaw(kdfOut, salt, transferId);
  return {
    kdfParams: {
      algorithm: 'argon2id',
      memoryKiB,
      iterations,
      parallelism,
      saltHex: toHex(salt),
    },
    ...keys,
  };
}

export function makeTurboNonce(direction: 'S2R1' | 'R2S1', seq: bigint): Uint8Array {
  const nonce = new Uint8Array(12);
  nonce.set(encoder.encode(direction), 0);
  new DataView(nonce.buffer).setBigUint64(4, seq, false);
  return nonce;
}

export function makeOpticalNonce(purpose: 'segment' | 'manifest', segmentIndex: number, attempt = 0): Uint8Array {
  const nonce = new Uint8Array(12);
  nonce[0] = 0x4f; // 'O'
  nonce[1] = 0x50; // 'P'
  nonce[2] = purpose === 'manifest' ? 0x4d : 0x53; // 'M' or 'S'
  nonce[3] = 0x01;
  const view = new DataView(nonce.buffer);
  view.setUint32(4, segmentIndex >>> 0, false);
  view.setUint32(8, attempt >>> 0, false);
  return nonce;
}

export async function aesGcmEncrypt(
  keyBytes: Uint8Array,
  nonce: Uint8Array,
  plaintext: Uint8Array,
  aad: Uint8Array,
): Promise<Uint8Array> {
  const key = await crypto.subtle.importKey('raw', toArrayBuffer(keyBytes), { name: 'AES-GCM' }, false, ['encrypt']);
  const ct = await crypto.subtle.encrypt(
    { name: 'AES-GCM', iv: toArrayBuffer(nonce), additionalData: toArrayBuffer(aad), tagLength: 128 },
    key,
    toArrayBuffer(plaintext),
  );
  return new Uint8Array(ct);
}

export async function aesGcmDecrypt(
  keyBytes: Uint8Array,
  nonce: Uint8Array,
  ciphertextAndTag: Uint8Array,
  aad: Uint8Array,
): Promise<Uint8Array> {
  const key = await crypto.subtle.importKey('raw', toArrayBuffer(keyBytes), { name: 'AES-GCM' }, false, ['decrypt']);
  const pt = await crypto.subtle.decrypt(
    { name: 'AES-GCM', iv: toArrayBuffer(nonce), additionalData: toArrayBuffer(aad), tagLength: 128 },
    key,
    toArrayBuffer(ciphertextAndTag),
  );
  return new Uint8Array(pt);
}
