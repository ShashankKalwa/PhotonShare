export interface PlatformCapabilities {
  isSecureContext: boolean;
  hasCameraApi: boolean;
  hasWebRtc: boolean;
  hasOpfs: boolean;
  hasIndexedDb: boolean;
  hasWebCrypto: boolean;
  hasWebAssembly: boolean;
  hasWakeLock: boolean;
  hasServiceWorker: boolean;
  storageQuotaBytes: number | null;
  storageUsageBytes: number | null;
  storagePersisted: boolean | null;
  hardwareConcurrency: number;
  deviceMemoryGb: number | null;
  weakHardwareWarning: boolean;
  browserHint: 'chrome' | 'safari' | 'firefox' | 'edge' | 'other';
}

export async function detectCapabilities(): Promise<PlatformCapabilities> {
  const ua = typeof navigator !== 'undefined' ? navigator.userAgent : '';
  let browserHint: PlatformCapabilities['browserHint'] = 'other';
  if (/Edg\//.test(ua)) browserHint = 'edge';
  else if (/Chrome\//.test(ua) && !/Edg\//.test(ua)) browserHint = 'chrome';
  else if (/Firefox\//.test(ua)) browserHint = 'firefox';
  else if (/Safari\//.test(ua) && !/Chrome\//.test(ua)) browserHint = 'safari';

  const hasStorageManager = typeof navigator !== 'undefined' && 'storage' in navigator;
  let storageQuotaBytes: number | null = null;
  let storageUsageBytes: number | null = null;
  let storagePersisted: boolean | null = null;

  if (hasStorageManager && typeof navigator.storage.estimate === 'function') {
    try {
      const est = await navigator.storage.estimate();
      storageQuotaBytes = typeof est.quota === 'number' ? est.quota : null;
      storageUsageBytes = typeof est.usage === 'number' ? est.usage : null;
    } catch {
      // ignore
    }
  }
  if (hasStorageManager && typeof navigator.storage.persisted === 'function') {
    try {
      storagePersisted = await navigator.storage.persisted();
    } catch {
      // ignore
    }
  }

  const hardwareConcurrency = typeof navigator !== 'undefined' ? (navigator.hardwareConcurrency || 2) : 2;
  const navMem = (typeof navigator !== 'undefined' ? (navigator as Navigator & { deviceMemory?: number }).deviceMemory : undefined);
  const deviceMemoryGb = typeof navMem === 'number' ? navMem : null;
  const weakHardwareWarning = hardwareConcurrency <= 2 || (deviceMemoryGb !== null && deviceMemoryGb <= 2);

  return {
    isSecureContext: typeof window !== 'undefined' ? window.isSecureContext : false,
    hasCameraApi: typeof navigator !== 'undefined' && !!navigator.mediaDevices?.getUserMedia,
    hasWebRtc: typeof RTCPeerConnection !== 'undefined',
    hasOpfs: hasStorageManager && typeof navigator.storage.getDirectory === 'function',
    hasIndexedDb: typeof indexedDB !== 'undefined',
    hasWebCrypto: typeof crypto !== 'undefined' && !!crypto.subtle,
    hasWebAssembly: typeof WebAssembly !== 'undefined',
    hasWakeLock: typeof navigator !== 'undefined' && 'wakeLock' in navigator,
    hasServiceWorker: typeof navigator !== 'undefined' && 'serviceWorker' in navigator,
    storageQuotaBytes,
    storageUsageBytes,
    storagePersisted,
    hardwareConcurrency,
    deviceMemoryGb,
    weakHardwareWarning,
    browserHint,
  };
}

export async function requestPersistentStorage(): Promise<boolean> {
  if (typeof navigator !== 'undefined' && navigator.storage && typeof navigator.storage.persist === 'function') {
    try {
      return await navigator.storage.persist();
    } catch {
      return false;
    }
  }
  return false;
}

export function getInstallGuidance(browser: PlatformCapabilities['browserHint']): string {
  switch (browser) {
    case 'safari':
      return 'Tap Share, then "Add to Home Screen" for full offline use.';
    case 'chrome':
    case 'edge':
      return 'Use the browser address-bar install button or menu -> "Install PhotonShare".';
    case 'firefox':
      return 'On Android, tap the menu -> "Install" / "Add to Home screen". Desktop Firefox runs offline via cached Service Worker.';
    default:
      return 'Open over HTTPS in a modern browser and pin or install to your home screen for offline use.';
  }
}

export async function checkFreeStorageForTransfer(requiredBytes: number): Promise<{
  ok: boolean;
  freeBytes: number | null;
  warning?: string;
}> {
  if (typeof navigator === 'undefined' || !navigator.storage?.estimate) {
    return { ok: true, freeBytes: null, warning: 'Browser does not report storage quota.' };
  }
  try {
    const est = await navigator.storage.estimate();
    if (typeof est.quota === 'number' && typeof est.usage === 'number') {
      const free = Math.max(0, est.quota - est.usage);
      // Require 15% safety headroom + 16 MiB overhead
      const needed = Math.ceil(requiredBytes * 1.15) + 16 * 1024 * 1024;
      if (free < needed) {
        return {
          ok: false,
          freeBytes: free,
          warning: `Low browser storage: need ~${Math.round(needed / 1048576)} MB, available ~${Math.round(free / 1048576)} MB.`,
        };
      }
      return { ok: true, freeBytes: free };
    }
  } catch {
    // ignore
  }
  return { ok: true, freeBytes: null };
}
