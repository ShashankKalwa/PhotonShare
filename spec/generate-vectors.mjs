#!/usr/bin/env node
import { createHash, createHmac, createCipheriv, webcrypto } from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
import { resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { initSync, encode_packets } from '../web/node_modules/@raptorqr/raptorq-wasm/src/index.js';

const __dirname = dirname(fileURLToPath(import.meta.url));

// CRC-32C (Castagnoli) table
const CRC32C_TABLE = new Uint32Array(256);
for (let i = 0; i < 256; i++) {
  let c = i;
  for (let j = 0; j < 8; j++) {
    c = (c & 1) ? (0x82f63b78 ^ (c >>> 1)) : (c >>> 1);
  }
  CRC32C_TABLE[i] = c >>> 0;
}

function crc32c(bytes) {
  let crc = 0xffffffff;
  for (let i = 0; i < bytes.length; i++) {
    crc = CRC32C_TABLE[(crc ^ bytes[i]) & 0xff] ^ (crc >>> 8);
  }
  return (crc ^ 0xffffffff) >>> 0;
}

function hex(buf) {
  return Buffer.from(buf).toString('hex');
}

function sha256(bytes) {
  return createHash('sha256').update(bytes).digest();
}

function hkdfSha256(ikm, salt, info, length) {
  const prk = createHmac('sha256', salt).update(ikm).digest();
  let t = Buffer.alloc(0);
  const okm = [];
  let counter = 1;
  while (Buffer.concat(okm).length < length) {
    const hmac = createHmac('sha256', prk);
    hmac.update(t);
    hmac.update(info);
    hmac.update(Buffer.from([counter++]));
    t = hmac.digest();
    okm.push(t);
  }
  return Buffer.concat(okm).subarray(0, length);
}

function encodeOpticalPacket({ version = 1, type, flags = 0, transferId, segmentIndex = 0, symbolId = 0, segmentLength = 0, symbolSize = 0, payload }) {
  const header = Buffer.alloc(44);
  header.write('PSH1', 0, 'ascii');
  header.writeUInt8(version, 4);
  header.writeUInt8(type, 5);
  header.writeUInt16BE(flags, 6);
  Buffer.from(transferId).copy(header, 8, 0, 16);
  header.writeUInt32BE(segmentIndex >>> 0, 24);
  header.writeUInt32BE(symbolId >>> 0, 28);
  header.writeUInt32BE(segmentLength >>> 0, 32);
  header.writeUInt16BE(symbolSize & 0xffff, 36);
  header.writeUInt16BE(0, 38);
  header.writeUInt32BE(payload.length >>> 0, 40);
  const body = Buffer.concat([header, payload]);
  const crc = Buffer.alloc(4);
  crc.writeUInt32BE(crc32c(body), 0);
  return Buffer.concat([body, crc]);
}

function encodeTurboFrame({ version = 1, type, flags = 0, transferId, offset = 0n, payload }) {
  const header = Buffer.alloc(36);
  header.write('PTF1', 0, 'ascii');
  header.writeUInt8(version, 4);
  header.writeUInt8(type, 5);
  header.writeUInt16BE(flags, 6);
  Buffer.from(transferId).copy(header, 8, 0, 16);
  header.writeBigUInt64BE(BigInt(offset), 24);
  header.writeUInt32BE(payload.length >>> 0, 32);
  return Buffer.concat([header, payload]);
}

function sanitizeDisplayName(name) {
  return name.normalize('NFC').replace(/[\u0000-\u001F\u007F\u202A-\u202E\u2066-\u2069]/g, '');
}

const RESERVED_WIN = /^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\..*)?$/i;
function sanitizeFilename(name, index = 0) {
  let clean = sanitizeDisplayName(name);
  clean = clean.replace(/[\\/]+/g, '_');
  clean = clean.replace(/\.\.+/g, '_');
  clean = clean.replace(/[<>:"|?*]/g, '_');
  clean = clean.replace(/^[\s.]+|[\s.]+$/g, '');
  if (!clean) return `file_${index}`;
  if (RESERVED_WIN.test(clean)) clean = `_${clean}`;
  const enc = Buffer.from(clean, 'utf8');
  if (enc.length > 180) {
    const dot = clean.lastIndexOf('.');
    const ext = dot > 0 ? clean.slice(dot) : '';
    const extBytes = Buffer.byteLength(ext, 'utf8');
    const keep = Math.max(1, 180 - Math.min(extBytes, 32));
    let base = dot > 0 ? clean.slice(0, dot) : clean;
    while (Buffer.byteLength(base, 'utf8') > keep) {
      base = Array.from(base).slice(0, -1).join('');
    }
    clean = (base + ext.slice(0, 32)).replace(/^[\s.]+|[\s.]+$/g, '') || `file_${index}`;
  }
  return clean;
}

const transferId = Buffer.from('00112233445566778899aabbccddeeff', 'hex');
const samplePayload = Buffer.from('PhotonShare-RaptorQ-Vector-01', 'utf8');
const opticalDataPacket = encodeOpticalPacket({
  type: 4,
  flags: 0,
  transferId,
  segmentIndex: 2,
  symbolId: 17,
  segmentLength: 4096,
  symbolSize: 1024,
  payload: samplePayload,
});

const opticalBadCrc = Buffer.from(opticalDataPacket);
opticalBadCrc[opticalBadCrc.length - 1] ^= 0x01;

const opticalBadMagic = Buffer.from(opticalDataPacket);
opticalBadMagic[0] = 0x58; // 'X'

const opticalBadVersion = Buffer.from(opticalDataPacket);
opticalBadVersion[4] = 0x02;
opticalBadVersion.writeUInt32BE(crc32c(opticalBadVersion.subarray(0, -4)), opticalBadVersion.length - 4);

const turboDataFrame = encodeTurboFrame({
  type: 4,
  flags: 1,
  transferId,
  offset: 4294967296n + 65536n, // > 32-bit to verify 64-bit BE handling
  payload: Buffer.from('TurboStreamPayloadBytes', 'utf8'),
});

// Crypto vector: Turbo HKDF + SAS + AES-256-GCM
const ecdhSecret = Buffer.from('a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90', 'hex');
const qrSecret = Buffer.from('0f1e2d3c4b5a69788796a5b4c3d2e1f0', 'hex');
const ikm = Buffer.concat([ecdhSecret, qrSecret]);
const salt = sha256(Buffer.concat([Buffer.from('PhotonShare-v1-salt', 'utf8'), transferId]));
const sessionKey = hkdfSha256(ikm, salt, Buffer.concat([Buffer.from('PhotonShare-v1-turbo-enc', 'utf8'), transferId]), 32);
const sasBytes = hkdfSha256(ikm, salt, Buffer.concat([Buffer.from('PhotonShare-v1-turbo-sas', 'utf8'), transferId]), 4);
const sasCode = String((sasBytes.readUInt32BE(0) & 0x7fffffff) % 1000000).padStart(6, '0');

const nonce = Buffer.from('533252310000000000000001', 'hex'); // "S2R1" + uint64(1)
const aad = Buffer.concat([
  Buffer.from('PTF1', 'ascii'),
  Buffer.from([1, 4, 0, 1]),
  transferId,
  Buffer.alloc(8),
  Buffer.from([0, 0, 0, 0, 0, 0, 0, 1]),
]);
const plaintext = Buffer.from('PhotonShare offline encrypted frame payload!', 'utf8');
const cipher = createCipheriv('aes-256-gcm', sessionKey, nonce);
cipher.setAAD(aad);
const ciphertext = Buffer.concat([cipher.update(plaintext), cipher.final()]);
const tag = cipher.getAuthTag();

// Optical manifest key HKDF vector
const opticalKdfOut = Buffer.from('11223344556677889900aabbccddeeff11223344556677889900aabbccddeeff', 'hex');
const opticalSalt = Buffer.from('fedcba98765432100123456789abcdef', 'hex');
const opticalSegKey = hkdfSha256(
  opticalKdfOut,
  opticalSalt,
  Buffer.concat([Buffer.from('PhotonShare-v1-optical-seg', 'utf8'), transferId]),
  32,
);
const opticalManifestKey = hkdfSha256(
  opticalKdfOut,
  opticalSalt,
  Buffer.concat([Buffer.from('PhotonShare-v1-optical-manifest', 'utf8'), transferId]),
  32,
);

// Legal transitions table
const LEGAL_TRANSITIONS = [
  ['IDLE', 'PAIRING', true],
  ['IDLE', 'AWAITING_APPROVAL', true],
  ['IDLE', 'TRANSFERRING', true],
  ['IDLE', 'COMPLETED', false],
  ['IDLE', 'VERIFYING', false],
  ['PAIRING', 'AWAITING_APPROVAL', true],
  ['PAIRING', 'TRANSFERRING', false],
  ['AWAITING_APPROVAL', 'TRANSFERRING', true],
  ['AWAITING_APPROVAL', 'COMPLETED', false],
  ['TRANSFERRING', 'PAUSED', true],
  ['TRANSFERRING', 'VERIFYING', true],
  ['TRANSFERRING', 'COMPLETED', false],
  ['PAUSED', 'TRANSFERRING', true],
  ['PAUSED', 'CANCELLED', true],
  ['VERIFYING', 'COMPLETED', true],
  ['VERIFYING', 'FAILED', true],
  ['COMPLETED', 'IDLE', true],
  ['COMPLETED', 'TRANSFERRING', false],
  ['CANCELLED', 'IDLE', true],
  ['CANCELLED', 'TRANSFERRING', false],
  ['FAILED', 'TRANSFERRING', true],
  ['FAILED', 'COMPLETED', false],
];

// RFC 6330 RaptorQ wire compatibility vector (matches @raptorqr/raptorq-wasm & raptorq-kotlin)
const rqWasmBytes = readFileSync(resolve(__dirname, '../web/public/wasm/raptorq.wasm'));
initSync({ module: rqWasmBytes });
const rqData = Buffer.alloc(200);
for (let i = 0; i < rqData.length; i++) rqData[i] = (i * 7 + 3) & 0xff;
const rqMaxTransportPayload = 68; // 4-byte [SBN:1B][ESI:3B BE] + 64-byte symbol T
const rqPackets = encode_packets(rqData, rqMaxTransportPayload, 75).map((p) => Buffer.from(p));

const vectors = {
  protocolVersion: 1,
  generatedBy: 'spec/generate-vectors.mjs',
  raptorq: {
    dataHex: hex(rqData),
    dataLength: rqData.length,
    maxTransportPayloadBytes: rqMaxTransportPayload,
    symbolSize: rqMaxTransportPayload - 4,
    repairPercent: 75,
    packetsHex: rqPackets.map(hex),
  },
  crc32c: [
    { inputHex: '', expectedHex: '00000000', expectedUint32: 0 },
    { inputHex: hex(Buffer.from('123456789', 'ascii')), expectedHex: 'e3069283', expectedUint32: 0xe3069283 },
    { inputHex: hex(Buffer.from('PhotonShare', 'utf8')), expectedHex: crc32c(Buffer.from('PhotonShare', 'utf8')).toString(16).padStart(8, '0'), expectedUint32: crc32c(Buffer.from('PhotonShare', 'utf8')) },
  ],
  sha256: [
    { inputHex: '', expectedHex: hex(sha256(Buffer.alloc(0))) },
    { inputHex: hex(Buffer.from('PhotonShare', 'utf8')), expectedHex: hex(sha256(Buffer.from('PhotonShare', 'utf8'))) },
  ],
  opticalPackets: {
    validData: {
      rawHex: hex(opticalDataPacket),
      transferIdHex: hex(transferId),
      version: 1,
      type: 4,
      flags: 0,
      segmentIndex: 2,
      symbolId: 17,
      segmentLength: 4096,
      symbolSize: 1024,
      payloadHex: hex(samplePayload),
    },
    invalidCrcHex: hex(opticalBadCrc),
    invalidMagicHex: hex(opticalBadMagic),
    invalidVersionHex: hex(opticalBadVersion),
  },
  turboFrames: {
    validData: {
      rawHex: hex(turboDataFrame),
      transferIdHex: hex(transferId),
      version: 1,
      type: 4,
      flags: 1,
      offsetDecimal: (4294967296n + 65536n).toString(),
      payloadHex: hex(Buffer.from('TurboStreamPayloadBytes', 'utf8')),
    },
  },
  crypto: {
    turbo: {
      transferIdHex: hex(transferId),
      ecdhSecretHex: hex(ecdhSecret),
      qrSecretHex: hex(qrSecret),
      saltHex: hex(salt),
      sessionKeyHex: hex(sessionKey),
      sasCode,
      nonceHex: hex(nonce),
      aadHex: hex(aad),
      plaintextHex: hex(plaintext),
      ciphertextAndTagHex: hex(Buffer.concat([ciphertext, tag])),
    },
    opticalHkdf: {
      transferIdHex: hex(transferId),
      kdfOutHex: hex(opticalKdfOut),
      saltHex: hex(opticalSalt),
      segmentKeyHex: hex(opticalSegKey),
      manifestKeyHex: hex(opticalManifestKey),
    },
  },
  filenames: [
    { input: '../../etc/passwd', index: 0, safeName: sanitizeFilename('../../etc/passwd', 0) },
    { input: 'CON.txt', index: 1, safeName: sanitizeFilename('CON.txt', 1) },
    { input: 'hello\u202Egpj.exe', index: 2, safeName: sanitizeFilename('hello\u202Egpj.exe', 2) },
    { input: '  ..secret:file*name?.pdf..  ', index: 3, safeName: sanitizeFilename('  ..secret:file*name?.pdf..  ', 3) },
    { input: 'caf\u0065\u0301.txt', index: 4, safeName: sanitizeFilename('caf\u0065\u0301.txt', 4) },
    { input: '...', index: 5, safeName: sanitizeFilename('...', 5) },
  ],
  stateTransitions: LEGAL_TRANSITIONS.map(([from, to, allowed]) => ({ from, to, allowed })),
};

const outPath = resolve(__dirname, 'test-vectors.json');
writeFileSync(outPath, JSON.stringify(vectors, null, 2) + '\n', 'utf8');
console.log(`Wrote ${outPath} (${JSON.stringify(vectors).length} bytes)`);
