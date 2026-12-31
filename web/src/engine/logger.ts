export type LogLevel = 'debug' | 'info' | 'warn' | 'error';

export interface StructuredLogEntry {
  ts: string;
  level: LogLevel;
  component: string;
  event: string;
  transferId?: string;
  code?: string;
  meta?: Record<string, string | number | boolean | null>;
}

const MAX_LOGS = 500;
const logs: StructuredLogEntry[] = [];
const listeners = new Set<(entry: StructuredLogEntry) => void>();

/**
 * Structured privacy-safe logger.
 * Never logs file contents, passphrases, QR secrets, raw SDP, or cryptographic keys.
 */
export function logEvent(
  level: LogLevel,
  component: string,
  event: string,
  extra?: {
    transferId?: string;
    code?: string;
    meta?: Record<string, string | number | boolean | null>;
  },
): void {
  const entry: StructuredLogEntry = {
    ts: new Date().toISOString(),
    level,
    component,
    event,
    ...(extra?.transferId ? { transferId: extra.transferId.slice(0, 8) + '…' } : {}),
    ...(extra?.code ? { code: extra.code } : {}),
    ...(extra?.meta ? { meta: extra.meta } : {}),
  };
  logs.push(entry);
  if (logs.length > MAX_LOGS) {
    logs.shift();
  }
  for (const fn of listeners) {
    fn(entry);
  }
}

export function getLogs(): readonly StructuredLogEntry[] {
  return logs;
}

export function clearLogs(): void {
  logs.length = 0;
}

export function subscribeLogs(fn: (entry: StructuredLogEntry) => void): () => void {
  listeners.add(fn);
  return () => listeners.delete(fn);
}

export function exportLogsJson(): string {
  return JSON.stringify(logs, null, 2);
}
