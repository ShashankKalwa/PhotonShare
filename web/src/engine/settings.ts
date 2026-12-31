import {
  DEFAULT_MAX_FILE_SIZE_OPTICAL,
  DEFAULT_MAX_FILE_SIZE_TURBO,
  DEFAULT_SESSION_RETENTION_HOURS,
  OPTICAL_PRESETS,
  type OpticalPresetName,
  type QrEccLevel,
} from '../protocol/constants';

export type ThemeChoice = 'system' | 'dark' | 'light';

export interface AppSettings {
  theme: ThemeChoice;
  defaultMode: 'ask' | 'turbo' | 'optical';
  opticalPreset: OpticalPresetName;
  opticalFps: number;
  opticalPayloadBytes: number;
  opticalEcc: QrEccLevel;
  opticalGridCount: 1 | 2 | 4;
  powerSaving: boolean;
  keepScreenAwake: boolean;
  unfinishedRetentionDays: number;
  historyRetentionDays: number;
  maxOpticalBytes: number;
  maxTurboBytes: number;
  opticalSlowWarningSeconds: number;
}

const STORAGE_KEY = 'photonshare_settings_v2';
const PRESET_SCHEMA_VERSION = 4;

export const DEFAULT_SETTINGS: AppSettings = {
  theme: 'dark',
  defaultMode: 'ask',
  opticalPreset: 'Balanced',
  opticalFps: OPTICAL_PRESETS.Balanced.fps,
  opticalPayloadBytes: OPTICAL_PRESETS.Balanced.payloadBytes,
  opticalEcc: OPTICAL_PRESETS.Balanced.ecc,
  opticalGridCount: OPTICAL_PRESETS.Balanced.gridCount,
  powerSaving: false,
  keepScreenAwake: true,
  unfinishedRetentionDays: Math.max(1, Math.round(DEFAULT_SESSION_RETENTION_HOURS / 24)),
  historyRetentionDays: 90,
  maxOpticalBytes: DEFAULT_MAX_FILE_SIZE_OPTICAL,
  maxTurboBytes: DEFAULT_MAX_FILE_SIZE_TURBO,
  opticalSlowWarningSeconds: 300,
};

export function loadSettings(): AppSettings {
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (!raw) return { ...DEFAULT_SETTINGS };
    const parsed = JSON.parse(raw) as Partial<AppSettings> & { presetSchemaVersion?: number };
    const merged: AppSettings = {
      ...DEFAULT_SETTINGS,
      ...parsed,
      opticalGridCount:
        parsed.opticalGridCount === 2 || parsed.opticalGridCount === 4 ? parsed.opticalGridCount : 1,
    };
    if (parsed.presetSchemaVersion !== PRESET_SCHEMA_VERSION) {
      const preset = OPTICAL_PRESETS[merged.opticalPreset] ?? OPTICAL_PRESETS.Balanced;
      merged.opticalFps = preset.fps;
      merged.opticalPayloadBytes = preset.payloadBytes;
      merged.opticalEcc = preset.ecc;
      merged.opticalGridCount = preset.gridCount;
      saveSettings(merged);
    }
    return merged;
  } catch {
    return { ...DEFAULT_SETTINGS };
  }
}

export function saveSettings(next: AppSettings): void {
  try {
    localStorage.setItem(
      STORAGE_KEY,
      JSON.stringify({ ...next, presetSchemaVersion: PRESET_SCHEMA_VERSION }),
    );
  } catch {
    // ignore storage quota errors
  }
}

export function applyTheme(theme: ThemeChoice): void {
  const prefersDark =
    typeof window !== 'undefined' &&
    window.matchMedia?.('(prefers-color-scheme: dark)').matches;
  const resolved = theme === 'system' ? (prefersDark ? 'dark' : 'light') : theme;
  document.documentElement.setAttribute('data-theme', resolved);
}
