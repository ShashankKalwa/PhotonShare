import { DEFAULT_SESSION_RETENTION_HOURS } from '../protocol/constants';
import type { TransferManifest } from '../protocol/manifest';
import type { TransferState } from '../protocol/stateMachine';
import type { TransferMode, TransferRole } from '../protocol/constants';

export interface SavedSession {
  transferId: string;
  role: TransferRole;
  mode: TransferMode;
  state: TransferState;
  createdAt: number;
  updatedAt: number;
  manifest: TransferManifest | null;
  completedSegments: number[];
  bytesVerified: number;
  resumeOffset: number;
  resumeCount: number;
  overheadBytes: number;
  extraSymbols: number;
  avgBytesPerSec: number;
  verifiedSha256Match: boolean | null;
  errorMessage?: string;
}

export interface HistoryReport {
  id: string;
  transferId: string;
  role: TransferRole;
  mode: TransferMode;
  fileNames: string[];
  totalBytes: number;
  finalStatus: 'COMPLETED' | 'CANCELLED' | 'FAILED';
  verified: boolean;
  resumeCount: number;
  avgBytesPerSec: number;
  overheadBytes: number;
  durationMs: number;
  finishedAt: number;
  errorMessage?: string;
}

const DB_NAME = 'photonshare-db';
const DB_VERSION = 1;
const STORE_SESSIONS = 'sessions';
const STORE_SEGMENTS = 'segments';
const STORE_HISTORY = 'history';

function openDb(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const req = indexedDB.open(DB_NAME, DB_VERSION);
    req.onupgradeneeded = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains(STORE_SESSIONS)) {
        db.createObjectStore(STORE_SESSIONS, { keyPath: 'transferId' });
      }
      if (!db.objectStoreNames.contains(STORE_SEGMENTS)) {
        const segStore = db.createObjectStore(STORE_SEGMENTS, { keyPath: 'key' });
        segStore.createIndex('byTransfer', 'transferId', { unique: false });
      }
      if (!db.objectStoreNames.contains(STORE_HISTORY)) {
        db.createObjectStore(STORE_HISTORY, { keyPath: 'id' });
      }
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error ?? new Error('Failed to open IndexedDB'));
  });
}

function idbTx<T>(
  storeName: string,
  mode: IDBTransactionMode,
  fn: (store: IDBObjectStore) => IDBRequest<T>,
): Promise<T> {
  return openDb().then(
    (db) =>
      new Promise<T>((resolve, reject) => {
        const tx = db.transaction(storeName, mode);
        const req = fn(tx.objectStore(storeName));
        req.onsuccess = () => resolve(req.result);
        req.onerror = () => reject(req.error ?? new Error('IndexedDB request failed'));
        tx.oncomplete = () => db.close();
      }),
  );
}

export async function saveSession(session: SavedSession): Promise<void> {
  session.updatedAt = Date.now();
  await idbTx(STORE_SESSIONS, 'readwrite', (s) => s.put(session));
}

export async function loadSession(transferId: string): Promise<SavedSession | undefined> {
  return idbTx<SavedSession | undefined>(STORE_SESSIONS, 'readonly', (s) => s.get(transferId));
}

export async function listSessions(): Promise<SavedSession[]> {
  const all = await idbTx<SavedSession[]>(STORE_SESSIONS, 'readonly', (s) => s.getAll());
  return (all ?? []).sort((a, b) => b.updatedAt - a.updatedAt);
}

export async function deleteSessionAndData(transferId: string): Promise<void> {
  const db = await openDb();
  await new Promise<void>((resolve, reject) => {
    const tx = db.transaction([STORE_SESSIONS, STORE_SEGMENTS], 'readwrite');
    tx.objectStore(STORE_SESSIONS).delete(transferId);
    const segStore = tx.objectStore(STORE_SEGMENTS);
    const idx = segStore.index('byTransfer');
    const cursorReq = idx.openKeyCursor(IDBKeyRange.only(transferId));
    cursorReq.onsuccess = () => {
      const cursor = cursorReq.result;
      if (cursor) {
        segStore.delete(cursor.primaryKey);
        cursor.continue();
      }
    };
    tx.oncomplete = () => {
      db.close();
      resolve();
    };
    tx.onerror = () => {
      db.close();
      reject(tx.error ?? new Error('Failed to clean up transfer session'));
    };
  });
  await deleteOpfsTransfer(transferId);
}

export async function putSegmentBytes(
  transferId: string,
  segmentIndex: number,
  bytes: Uint8Array,
): Promise<void> {
  // Try OPFS first for large binary payloads; fall back cleanly to IndexedDB
  const wroteOpfs = await writeOpfsSegment(transferId, segmentIndex, bytes);
  if (wroteOpfs) return;
  const key = `${transferId}:${segmentIndex}`;
  await idbTx(STORE_SEGMENTS, 'readwrite', (s) => s.put({ key, transferId, segmentIndex, bytes }));
}

export async function getSegmentBytes(
  transferId: string,
  segmentIndex: number,
): Promise<Uint8Array | null> {
  const opfsBytes = await readOpfsSegment(transferId, segmentIndex);
  if (opfsBytes) return opfsBytes;
  const key = `${transferId}:${segmentIndex}`;
  const row = await idbTx<{ bytes: Uint8Array } | undefined>(STORE_SEGMENTS, 'readonly', (s) => s.get(key));
  return row ? row.bytes : null;
}

export async function getSegmentBlob(
  transferId: string,
  segmentIndex: number,
): Promise<Blob | null> {
  const opfsFile = await readOpfsSegmentFile(transferId, segmentIndex);
  if (opfsFile) return opfsFile;
  const key = `${transferId}:${segmentIndex}`;
  const row = await idbTx<{ bytes: Uint8Array } | undefined>(STORE_SEGMENTS, 'readonly', (s) => s.get(key));
  return row ? new Blob([new Uint8Array(row.bytes)]) : null;
}

export async function saveHistoryReport(report: HistoryReport): Promise<void> {
  await idbTx(STORE_HISTORY, 'readwrite', (s) => s.put(report));
}

export async function listHistoryReports(): Promise<HistoryReport[]> {
  const all = await idbTx<HistoryReport[]>(STORE_HISTORY, 'readonly', (s) => s.getAll());
  return (all ?? []).sort((a, b) => b.finishedAt - a.finishedAt);
}

export async function clearHistoryReports(): Promise<void> {
  await idbTx(STORE_HISTORY, 'readwrite', (s) => s.clear());
}

export async function pruneExpiredSessions(retentionHours = DEFAULT_SESSION_RETENTION_HOURS): Promise<number> {
  const cutoff = Date.now() - retentionHours * 3600 * 1000;
  const sessions = await listSessions();
  let removed = 0;
  for (const s of sessions) {
    // Protect resumable paused/in-progress sessions unless older than retention cutoff
    if (s.state === 'TRANSFERRING' || s.state === 'VERIFYING') continue;
    if (s.updatedAt < cutoff) {
      await deleteSessionAndData(s.transferId);
      removed++;
    }
  }
  return removed;
}

// ---------- OPFS Helpers (single writer per transfer via segment files) ----------

async function getOpfsTransferDir(transferId: string, create: boolean): Promise<FileSystemDirectoryHandle | null> {
  if (typeof navigator === 'undefined' || !navigator.storage?.getDirectory) return null;
  try {
    const root = await navigator.storage.getDirectory();
    const appDir = await root.getDirectoryHandle('photonshare', { create });
    return await appDir.getDirectoryHandle(transferId, { create });
  } catch {
    return null;
  }
}

async function writeOpfsSegment(transferId: string, segmentIndex: number, bytes: Uint8Array): Promise<boolean> {
  try {
    const dir = await getOpfsTransferDir(transferId, true);
    if (!dir) return false;
    const handle = await dir.getFileHandle(`seg_${segmentIndex}.bin`, { create: true });
    const writable = await handle.createWritable();
    await writable.write(new Uint8Array(bytes));
    await writable.close();
    return true;
  } catch {
    return false;
  }
}

async function readOpfsSegmentFile(transferId: string, segmentIndex: number): Promise<File | null> {
  try {
    const dir = await getOpfsTransferDir(transferId, false);
    if (!dir) return null;
    const handle = await dir.getFileHandle(`seg_${segmentIndex}.bin`, { create: false });
    return await handle.getFile();
  } catch {
    return null;
  }
}

async function readOpfsSegment(transferId: string, segmentIndex: number): Promise<Uint8Array | null> {
  const file = await readOpfsSegmentFile(transferId, segmentIndex);
  if (!file) return null;
  return new Uint8Array(await file.arrayBuffer());
}

async function deleteOpfsTransfer(transferId: string): Promise<void> {
  try {
    const root = await navigator.storage?.getDirectory?.();
    if (!root) return;
    const appDir = await root.getDirectoryHandle('photonshare', { create: false });
    await appDir.removeEntry(transferId, { recursive: true });
  } catch {
    // ignore if absent
  }
}

export async function triggerBrowserDownloadBlob(blob: Blob, safeName: string): Promise<void> {
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = safeName;
  a.rel = 'noopener';
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
  setTimeout(() => URL.revokeObjectURL(url), 10_000);
}

export async function triggerBrowserDownload(bytes: Uint8Array, safeName: string, mimeType: string): Promise<void> {
  const blob = new Blob([new Uint8Array(bytes)], { type: mimeType || 'application/octet-stream' });
  await triggerBrowserDownloadBlob(blob, safeName);
}
