const RESERVED_WIN = /^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\..*)?$/i;
const CONTROL_AND_BIDI = /[\u0000-\u001F\u007F\u202A-\u202E\u2066-\u2069]/g;
const encoder = new TextEncoder();

export function sanitizeDisplayName(name: string): string {
  return name.normalize('NFC').replace(CONTROL_AND_BIDI, '');
}

export function sanitizeFilename(name: string, index = 0): string {
  let clean = sanitizeDisplayName(name);
  clean = clean.replace(/[\\/]+/g, '_');
  clean = clean.replace(/\.\.+/g, '_');
  clean = clean.replace(/[<>:"|?*]/g, '_');
  clean = clean.replace(/^[\s.]+|[\s.]+$/g, '');
  if (!clean) {
    return `file_${index}`;
  }
  if (RESERVED_WIN.test(clean)) {
    clean = `_${clean}`;
  }
  if (encoder.encode(clean).length > 180) {
    const dot = clean.lastIndexOf('.');
    const ext = dot > 0 ? clean.slice(dot) : '';
    const safeExt = ext.slice(0, 32);
    const extBytes = encoder.encode(safeExt).length;
    const keep = Math.max(1, 180 - extBytes);
    let base = dot > 0 ? clean.slice(0, dot) : clean;
    const chars = Array.from(base);
    while (chars.length > 0 && encoder.encode(chars.join('')).length > keep) {
      chars.pop();
    }
    base = chars.join('');
    clean = `${base}${safeExt}`.replace(/^[\s.]+|[\s.]+$/g, '') || `file_${index}`;
  }
  return clean;
}

export function getExtension(name: string): string {
  const safe = sanitizeFilename(name);
  const dot = safe.lastIndexOf('.');
  if (dot <= 0 || dot === safe.length - 1) return '';
  return safe.slice(dot + 1).toLowerCase().slice(0, 16);
}

/**
 * Basic magic-byte check to warn if MIME disagrees with common executable/archive signatures.
 */
export function detectSignatureHint(headerBytes: Uint8Array): string | null {
  if (headerBytes.length >= 4) {
    if (headerBytes[0] === 0x25 && headerBytes[1] === 0x50 && headerBytes[2] === 0x44 && headerBytes[3] === 0x46) return 'application/pdf';
    if (headerBytes[0] === 0x89 && headerBytes[1] === 0x50 && headerBytes[2] === 0x4e && headerBytes[3] === 0x47) return 'image/png';
    if (headerBytes[0] === 0xff && headerBytes[1] === 0xd8 && headerBytes[2] === 0xff) return 'image/jpeg';
    if (headerBytes[0] === 0x50 && headerBytes[1] === 0x4b && headerBytes[2] === 0x03 && headerBytes[3] === 0x04) return 'application/zip';
    if (headerBytes[0] === 0x7f && headerBytes[1] === 0x45 && headerBytes[2] === 0x4c && headerBytes[3] === 0x46) return 'application/x-elf';
    if (headerBytes[0] === 0x4d && headerBytes[1] === 0x5a) return 'application/x-msdownload';
    if (headerBytes[0] === 0x28 && headerBytes[1] === 0xb5 && headerBytes[2] === 0x2f && headerBytes[3] === 0xfd) return 'application/zstd';
  }
  return null;
}
