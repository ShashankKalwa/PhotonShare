import { useEffect, useState } from 'react';
import {
  Activity,
  CheckCircle2,
  Clock,
  Copy,
  FileText,
  Folder,
  HardDrive,
  Info,
  Lock,
  ShieldCheck,
  Smartphone,
  Trash2,
} from 'lucide-react';
import { formatBytes, formatDuration } from '../protocol/bytes';
import { OPTICAL_PRESETS, type OpticalPresetName, type QrEccLevel } from '../protocol/constants';
import { runInBrowserBenchmarks, type BenchmarkReport } from '../engine/benchmark';
import {
  getInstallGuidance,
  requestPersistentStorage,
  type PlatformCapabilities,
} from '../engine/capabilities';
import { exportLogsJson, getLogs } from '../engine/logger';
import {
  clearHistoryReports,
  deleteSessionAndData,
  listHistoryReports,
  listSessions,
  pruneExpiredSessions,
  type HistoryReport,
  type SavedSession,
} from '../engine/storage';
import type { AppSettings, ThemeChoice } from '../engine/settings';

export type HistoryView =
  | 'list'
  | 'unfinished_detail'
  | 'report'
  | 'settings'
  | 'optical_settings'
  | 'temp_files'
  | 'help'
  | 'diagnostics'
  | 'protected'
  | 'how_connect'
  | 'web_setup';

interface HistorySettingsProps {
  view: HistoryView;
  settings: AppSettings;
  caps: PlatformCapabilities | null;
  onNavigate: (v: HistoryView) => void;
  onUpdateSettings: (next: AppSettings) => void;
  onResumeSession: (s: SavedSession) => void;
  onRefreshCaps: () => void;
  onCalibration: () => void;
  onBackHome: () => void;
}

export function HistorySettings({
  view,
  settings,
  caps,
  onNavigate,
  onUpdateSettings,
  onResumeSession,
  onRefreshCaps,
  onCalibration,
}: Omit<HistorySettingsProps, 'onBackHome'> & { onBackHome?: () => void }) {
  const [tab, setTab] = useState<'unfinished' | 'completed'>('unfinished');
  const [sessions, setSessions] = useState<SavedSession[]>([]);
  const [history, setHistory] = useState<HistoryReport[]>([]);
  const [selectedSession, setSelectedSession] = useState<SavedSession | null>(null);
  const [selectedReport, setSelectedReport] = useState<HistoryReport | null>(null);
  const [confirmDeleteAll, setConfirmDeleteAll] = useState(false);
  const [confirmDeleteSession, setConfirmDeleteSession] = useState(false);
  const [benchRunning, setBenchRunning] = useState(false);
  const [benchReport, setBenchReport] = useState<BenchmarkReport | null>(null);
  const [persistNote, setPersistNote] = useState<string | null>(null);

  const reload = async () => {
    try {
      await pruneExpiredSessions(settings.unfinishedRetentionDays * 24);
      const [s, h] = await Promise.all([listSessions(), listHistoryReports()]);
      setSessions(s.filter((x) => x.state !== 'COMPLETED'));
      setHistory(h);
    } catch {
      // ignore if IDB unavailable
    }
  };

  useEffect(() => {
    void reload();
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [view]);

  if (view === 'list') {
    return (
      <div className="screen">
        <div className="tabs-row">
          <button
            className={`tab-btn ${tab === 'unfinished' ? 'active' : ''}`}
            onClick={() => setTab('unfinished')}
          >
            Unfinished ({sessions.length})
          </button>
          <button
            className={`tab-btn ${tab === 'completed' ? 'active' : ''}`}
            onClick={() => setTab('completed')}
          >
            Completed ({history.length})
          </button>
        </div>

        {tab === 'unfinished' ? (
          sessions.length === 0 ? (
            <div className="screen-center">
              <div className="icon-circle"><Clock size={28} /></div>
              <h2 className="screen-title" style={{ fontSize: 22 }}>No unfinished transfers</h2>
              <p className="screen-sub">
                Interrupted transfers stay saved locally for {settings.unfinishedRetentionDays} days.
              </p>
            </div>
          ) : (
            <div className="row-list">
              <p className="screen-sub">Kept for {settings.unfinishedRetentionDays} days.</p>
              {sessions.map((s) => {
                const totalSegs = s.manifest?.segmentCount ?? 0;
                const pct =
                  s.mode === 'optical' && totalSegs > 0
                    ? Math.round((s.completedSegments.length / totalSegs) * 100)
                    : s.manifest && s.manifest.totalEncodedBytes > 0
                      ? Math.round((s.bytesVerified / s.manifest.totalEncodedBytes) * 100)
                      : 0;
                return (
                  <button
                    key={s.transferId}
                    className="info-row clickable"
                    onClick={() => {
                      setSelectedSession(s);
                      onNavigate('unfinished_detail');
                    }}
                  >
                    <div className="row-icon"><FileText size={18} /></div>
                    <div className="row-body">
                      <div className="row-title">
                        {s.manifest?.files[0]?.displayName ?? `Transfer ${s.transferId.slice(0, 8)}`}
                      </div>
                      <div className="row-sub">
                        {s.role === 'receiver' ? 'Receiving' : 'Sending'} by {s.mode} · {pct}% · {s.state}
                      </div>
                    </div>
                  </button>
                );
              })}
            </div>
          )
        ) : history.length === 0 ? (
          <div className="screen-center">
            <div className="icon-circle"><CheckCircle2 size={28} /></div>
            <h2 className="screen-title" style={{ fontSize: 22 }}>No finished transfers yet</h2>
            <p className="screen-sub">Completed transfer reports appear here with SHA-256 verification status.</p>
          </div>
        ) : (
          <div className="row-list">
            {history.map((h) => (
              <button
                key={h.id}
                className="info-row clickable"
                onClick={() => {
                  setSelectedReport(h);
                  onNavigate('report');
                }}
              >
                <div className="row-icon"><FileText size={18} /></div>
                <div className="row-body">
                  <div className="row-title">{h.fileNames[0] || 'Transfer'}</div>
                  <div className="row-sub">
                    {h.role === 'receiver' ? 'Received' : 'Sent'} by {h.mode} ·{' '}
                    {h.verified ? 'Verified' : h.finalStatus}
                  </div>
                </div>
              </button>
            ))}
            <button
              className="btn btn-danger-text"
              onClick={async () => {
                await clearHistoryReports();
                await reload();
              }}
            >
              Clear history
            </button>
          </div>
        )}

        <div className="actions-col">
          <button className="btn btn-secondary" onClick={() => onNavigate('settings')}>
            Settings &amp; diagnostics
          </button>
        </div>
      </div>
    );
  }

  if (view === 'unfinished_detail' && selectedSession) {
    if (confirmDeleteSession) {
      return (
        <div className="screen-center">
          <div className="icon-circle danger"><Trash2 size={28} /></div>
          <h2 className="screen-title">Delete this transfer?</h2>
          <p className="screen-sub">Its partial data is removed and cannot be resumed.</p>
          <div className="actions-col" style={{ width: '100%' }}>
            <button className="btn btn-primary" onClick={() => setConfirmDeleteSession(false)}>
              Keep transfer
            </button>
            <button
              className="btn btn-danger-text"
              onClick={async () => {
                await deleteSessionAndData(selectedSession.transferId);
                setConfirmDeleteSession(false);
                await reload();
                onNavigate('list');
              }}
            >
              Delete
            </button>
          </div>
        </div>
      );
    }

    return (
      <div className="screen">
        <h2 className="screen-title">{selectedSession.manifest?.files[0]?.displayName ?? 'Unfinished transfer'}</h2>
        <p className="screen-sub">
          {selectedSession.role === 'receiver' ? 'Receiving' : 'Sending'} by {selectedSession.mode}
        </p>
        <div className="row-list">
          <div className="info-row">
            <div className="row-icon"><CheckCircle2 size={18} /></div>
            <div className="row-body">
              <div className="row-title">Verified so far</div>
              <div className="row-sub mono">
                {formatBytes(selectedSession.bytesVerified)} of{' '}
                {formatBytes(selectedSession.manifest?.totalPlainBytes ?? 0)}
              </div>
            </div>
          </div>
          <div className="info-row">
            <div className="row-icon"><Clock size={18} /></div>
            <div className="row-body">
              <div className="row-title">Last activity</div>
              <div className="row-sub">{new Date(selectedSession.updatedAt).toLocaleString()}</div>
            </div>
          </div>
          <div className="info-row">
            <div className="row-icon"><Info size={18} /></div>
            <div className="row-body">
              <div className="row-title">To continue</div>
              <div className="row-sub">Ask the sender to re-open the same transfer ({selectedSession.transferId.slice(0, 8)}…).</div>
            </div>
          </div>
        </div>
        <div className="actions-col">
          <button className="btn btn-primary" onClick={() => onResumeSession(selectedSession)}>
            Resume
          </button>
          <button className="btn btn-danger-text" onClick={() => setConfirmDeleteSession(true)}>
            Delete partial data
          </button>
        </div>
      </div>
    );
  }

  if (view === 'report' && selectedReport) {
    return (
      <div className="screen">
        <h2 className="screen-title">Transfer report</h2>
        <p className="screen-sub">{selectedReport.verified ? 'Completed and SHA-256 verified' : selectedReport.finalStatus}</p>
        <div className="row-list">
          <div className="info-row">
            <div className="row-icon"><FileText size={18} /></div>
            <div className="row-body">
              <div className="row-title">Files ({selectedReport.fileNames.length})</div>
              <div className="row-sub">{selectedReport.fileNames.join(', ')}</div>
            </div>
          </div>
          <div className="info-row">
            <div className="row-icon"><Info size={18} /></div>
            <div className="row-body">
              <div className="row-title">Size</div>
              <div className="row-sub mono">{formatBytes(selectedReport.totalBytes)}</div>
            </div>
          </div>
          <div className="info-row">
            <div className="row-icon"><ShieldCheck size={18} /></div>
            <div className="row-body">
              <div className="row-title">Verification</div>
              <div className="row-sub">{selectedReport.verified ? 'SHA-256 matched' : 'Not confirmed / failed'}</div>
            </div>
          </div>
          <div className="info-row">
            <div className="row-icon"><Clock size={18} /></div>
            <div className="row-body">
              <div className="row-title">Average speed &amp; duration</div>
              <div className="row-sub mono">
                {formatBytes(selectedReport.avgBytesPerSec)}/s · {formatDuration(selectedReport.durationMs / 1000)}
              </div>
            </div>
          </div>
          <div className="info-row">
            <div className="row-icon"><Activity size={18} /></div>
            <div className="row-body">
              <div className="row-title">Resumes / Overhead</div>
              <div className="row-sub mono">
                {selectedReport.resumeCount} resume(s) · {formatBytes(selectedReport.overheadBytes)} extra
              </div>
            </div>
          </div>
        </div>
        <div className="actions-col">
          <button className="btn btn-primary" onClick={() => onNavigate('list')}>
            Back to history
          </button>
        </div>
      </div>
    );
  }

  if (view === 'settings') {
    return (
      <div className="screen">
        <h2 className="screen-title">Settings</h2>
        <div className="row-list">
          <div className="info-row">
            <div className="row-icon"><Folder size={18} /></div>
            <div className="row-body">
              <div className="row-title">Save location</div>
              <div className="row-sub">Browser Downloads (manual Save after verification)</div>
            </div>
          </div>

          <button className="info-row clickable" onClick={() => onNavigate('optical_settings')}>
            <div className="row-icon"><Lock size={18} /></div>
            <div className="row-body">
              <div className="row-title">Optical transmission</div>
              <div className="row-sub">
                {settings.opticalPreset} · {settings.opticalGridCount}× QR · {settings.opticalFps} FPS · Encryption required
              </div>
            </div>
          </button>

          <div className="info-row">
            <div className="row-icon"><Smartphone size={18} /></div>
            <div className="row-body">
              <div className="row-title">Theme</div>
              <select
                value={settings.theme}
                onChange={(e) => onUpdateSettings({ ...settings, theme: e.target.value as ThemeChoice })}
                aria-label="Theme"
                style={{ marginTop: 6, width: '100%', padding: 8, borderRadius: 8, background: 'var(--ps-surface)', border: '1px solid var(--ps-border)' }}
              >
                <option value="system">System</option>
                <option value="dark">Dark (Navy)</option>
                <option value="light">Light</option>
              </select>
            </div>
          </div>

          <div className="info-row">
            <div className="row-icon"><Clock size={18} /></div>
            <div className="row-body">
              <div className="row-title">Keep unfinished transfers ({settings.unfinishedRetentionDays} days)</div>
              <input
                type="range"
                min={1}
                max={30}
                value={settings.unfinishedRetentionDays}
                onChange={(e) => onUpdateSettings({ ...settings, unfinishedRetentionDays: Number(e.target.value) })}
                style={{ width: '100%' }}
              />
            </div>
          </div>

          <div className="info-row">
            <div className="row-icon"><Activity size={18} /></div>
            <div className="row-body">
              <div className="row-title">Power saving &amp; keep awake</div>
              <label style={{ display: 'flex', gap: 8, marginTop: 6, fontSize: 13 }}>
                <input
                  type="checkbox"
                  checked={settings.powerSaving}
                  onChange={(e) => onUpdateSettings({ ...settings, powerSaving: e.target.checked })}
                />
                Reduce scan workload to save battery
              </label>
              <label style={{ display: 'flex', gap: 8, marginTop: 4, fontSize: 13 }}>
                <input
                  type="checkbox"
                  checked={settings.keepScreenAwake}
                  onChange={(e) => onUpdateSettings({ ...settings, keepScreenAwake: e.target.checked })}
                />
                Keep screen awake during transfers
              </label>
            </div>
          </div>

          <button className="info-row clickable" onClick={() => onNavigate('temp_files')}>
            <div className="row-icon"><HardDrive size={18} /></div>
            <div className="row-body">
              <div className="row-title">Temporary files</div>
              <div className="row-sub">{sessions.length} partial transfer(s) stored locally</div>
            </div>
          </button>

          <button className="info-row clickable" onClick={() => onNavigate('help')}>
            <div className="row-icon"><Info size={18} /></div>
            <div className="row-body">
              <div className="row-title">Help, diagnostics and about</div>
              <div className="row-sub">Benchmarks, logs, security &amp; offline setup</div>
            </div>
          </button>
        </div>
      </div>
    );
  }

  if (view === 'optical_settings') {
    const applyPreset = (name: OpticalPresetName) => {
      const p = OPTICAL_PRESETS[name];
      onUpdateSettings({
        ...settings,
        opticalPreset: name,
        opticalFps: p.fps,
        opticalPayloadBytes: p.payloadBytes,
        opticalEcc: p.ecc,
        opticalGridCount: p.gridCount,
      });
    };

    return (
      <div className="screen">
        <h2 className="screen-title">Transmission settings</h2>
        <p className="screen-sub">Presets work for most devices. Encryption is always required in Optical mode.</p>

        <div className="field">
          <label>Preset</label>
          <div className="seg-control">
            {(['Safe', 'Balanced', 'Fast', 'SuperFast'] as OpticalPresetName[]).map((name) => (
              <button
                key={name}
                type="button"
                className={`seg-pill ${settings.opticalPreset === name ? 'active' : ''}`}
                onClick={() => applyPreset(name)}
              >
                {name}
              </button>
            ))}
          </div>
        </div>

        <div className="field">
          <label>Codes on screen</label>
          <div className="seg-control">
            {([1, 2, 4] as (1 | 2 | 4)[]).map((n) => (
              <button
                key={n}
                type="button"
                className={`seg-pill ${settings.opticalGridCount === n ? 'active' : ''}`}
                onClick={() => onUpdateSettings({ ...settings, opticalGridCount: n })}
              >
                {n}
              </button>
            ))}
          </div>
        </div>

        <div className="field">
          <label>Frames per second ({settings.opticalFps})</label>
          <input
            type="range"
            min={4}
            max={30}
            value={settings.opticalFps}
            onChange={(e) => onUpdateSettings({ ...settings, opticalFps: Number(e.target.value) })}
          />
        </div>

        <div className="field">
          <label>Payload per code (bytes)</label>
          <input
            type="number"
            min={128}
            max={2953}
            step={64}
            value={settings.opticalPayloadBytes}
            onChange={(e) =>
              onUpdateSettings({
                ...settings,
                opticalPayloadBytes: Math.max(128, Math.min(2953, Number(e.target.value) || 512)),
              })
            }
          />
        </div>

        <div className="field">
          <label>Error correction</label>
          <select
            value={settings.opticalEcc}
            onChange={(e) => onUpdateSettings({ ...settings, opticalEcc: e.target.value as QrEccLevel })}
          >
            <option value="L">L (7% — highest density)</option>
            <option value="M">M (15%)</option>
            <option value="Q">Q (25%)</option>
            <option value="H">H (30%)</option>
          </select>
        </div>

        <div className="actions-col">
          <button className="btn btn-primary" onClick={() => onNavigate('settings')}>
            Save
          </button>
          <button className="btn btn-text" onClick={onCalibration}>
            Run calibration
          </button>
        </div>
      </div>
    );
  }

  if (view === 'temp_files') {
    if (confirmDeleteAll) {
      return (
        <div className="screen-center">
          <div className="icon-circle danger"><Trash2 size={28} /></div>
          <h2 className="screen-title">Delete all partial data?</h2>
          <p className="screen-sub">{sessions.length} unfinished transfer(s) can no longer be resumed.</p>
          <div className="actions-col" style={{ width: '100%' }}>
            <button className="btn btn-primary" onClick={() => setConfirmDeleteAll(false)}>
              Keep files
            </button>
            <button
              className="btn btn-danger-text"
              onClick={async () => {
                for (const s of sessions) {
                  await deleteSessionAndData(s.transferId);
                }
                setConfirmDeleteAll(false);
                await reload();
              }}
            >
              Delete all
            </button>
          </div>
        </div>
      );
    }

    return (
      <div className="screen">
        <h2 className="screen-title">Temporary files</h2>
        <p className="screen-sub">Partial transfers stored in app-private OPFS / IndexedDB.</p>
        {sessions.length === 0 ? (
          <p className="screen-sub">No temporary partial transfers stored.</p>
        ) : (
          <div className="row-list">
            {sessions.map((s) => (
              <div key={s.transferId} className="info-row">
                <div className="row-icon"><FileText size={18} /></div>
                <div className="row-body">
                  <div className="row-title">{s.manifest?.files[0]?.displayName ?? s.transferId.slice(0, 8)}</div>
                  <div className="row-sub mono">{formatBytes(s.bytesVerified)}, resumable</div>
                </div>
              </div>
            ))}
          </div>
        )}
        <div className="actions-col">
          <button
            className="btn btn-primary"
            disabled={sessions.length === 0}
            onClick={() => setConfirmDeleteAll(true)}
          >
            Delete all
          </button>
          <button className="btn btn-text" onClick={() => onNavigate('settings')}>
            Back
          </button>
        </div>
      </div>
    );
  }

  if (view === 'help') {
    return (
      <div className="screen">
        <h2 className="screen-title">Having trouble?</h2>
        <div className="row-list">
          <div className="info-row">
            <div className="row-body">
              <div className="row-title">Cannot connect</div>
              <div className="row-sub">Ensure both devices are on the same Wi-Fi or hotspot (no AP client isolation).</div>
            </div>
          </div>
          <div className="info-row">
            <div className="row-body">
              <div className="row-title">Camera will not read codes</div>
              <div className="row-sub">Clean the lens, tilt slightly to avoid glare, lower screen brightness or switch to Safe preset.</div>
            </div>
          </div>
          <button className="info-row clickable" onClick={() => onNavigate('protected')}>
            <div className="row-body"><div className="row-title">How this is protected</div></div>
          </button>
          <button className="info-row clickable" onClick={() => onNavigate('how_connect')}>
            <div className="row-body"><div className="row-title">How devices connect</div></div>
          </button>
          <button className="info-row clickable" onClick={() => onNavigate('diagnostics')}>
            <div className="row-body"><div className="row-title">Diagnostics &amp; benchmarks</div></div>
          </button>
          <button className="info-row clickable" onClick={() => onNavigate('web_setup')}>
            <div className="row-body"><div className="row-title">Web offline setup</div></div>
          </button>
          <div className="info-row">
            <div className="row-body">
              <div className="row-title">Legal, privacy &amp; open-source notices (v1.0)</div>
              <div className="row-sub" style={{ display: 'flex', flexWrap: 'wrap', gap: '8px 14px', marginTop: 6 }}>
                <a href="/legal/PRIVACY_POLICY.md" target="_blank" rel="noreferrer">Privacy Policy</a>
                <a href="/legal/TERMS_OF_SERVICE.md" target="_blank" rel="noreferrer">Terms</a>
                <a href="/legal/ACCEPTABLE_USE_POLICY.md" target="_blank" rel="noreferrer">Acceptable Use</a>
                <a href="/legal/COPYRIGHT_AND_IP_POLICY.md" target="_blank" rel="noreferrer">Copyright &amp; IP</a>
                <a href="/legal/SECURITY_DISCLOSURE_POLICY.md" target="_blank" rel="noreferrer">Security</a>
                <a href="/legal/CONTACT_AND_GRIEVANCE_POLICY.md" target="_blank" rel="noreferrer">Grievance</a>
                <a href="/legal/THIRD_PARTY_NOTICES.md" target="_blank" rel="noreferrer">Third-Party Notices</a>
              </div>
            </div>
          </div>
        </div>
      </div>
    );
  }

  if (view === 'protected') {
    return (
      <div className="screen">
        <h2 className="screen-title">How this is protected</h2>
        <div className="row-list">
          <div className="info-row">
            <div className="row-icon"><Lock size={18} /></div>
            <div className="row-body">
              <div className="row-title">Always encrypted</div>
              <div className="row-sub">Turbo uses ECDH P-256 + one-time QR secret → AES-256-GCM. Optical requires passphrase → Argon2id → HKDF → AES-256-GCM for both manifest and segments.</div>
            </div>
          </div>
          <div className="info-row">
            <div className="row-icon"><ShieldCheck size={18} /></div>
            <div className="row-body">
              <div className="row-title">Explicit approval &amp; SHA-256</div>
              <div className="row-sub">Nothing is saved until you accept. Output is verified with SHA-256 before completion.</div>
            </div>
          </div>
          <div className="info-row">
            <div className="row-icon"><Info size={18} /></div>
            <div className="row-body">
              <div className="row-title">Never auto-opened</div>
              <div className="row-sub">Received files are never opened or executed automatically.</div>
            </div>
          </div>
        </div>
      </div>
    );
  }

  if (view === 'how_connect') {
    return (
      <div className="screen">
        <h2 className="screen-title">How devices connect</h2>
        <div className="row-list">
          <div className="info-row">
            <div className="row-body">
              <div className="row-title">Android to Android (Turbo)</div>
              <div className="row-sub">Receiver hosts local Wi-Fi link and displays QR. Sender scans it, both confirm the 6-digit code, receiver approves.</div>
            </div>
          </div>
          <div className="info-row">
            <div className="row-body">
              <div className="row-title">Android to Web / Web to Web (Turbo)</div>
              <div className="row-sub">Both join a shared Wi-Fi or hotspot first. Offer and reply WebRTC SDP are exchanged by QR with zero internet servers.</div>
            </div>
          </div>
          <div className="info-row">
            <div className="row-body">
              <div className="row-title">Optical (all devices)</div>
              <div className="row-sub">No radio needed. Encrypted RFC 6330 RaptorQ QR frames stream continuously until receiver verifies SHA-256.</div>
            </div>
          </div>
        </div>
      </div>
    );
  }

  if (view === 'web_setup') {
    return (
      <div className="screen">
        <h2 className="screen-title">Ready offline</h2>
        <p className="screen-sub">
          Open over HTTPS once so the Service Worker caches all scripts, fonts, icons, and WASM binaries locally.
        </p>
        {caps && (
          <div className="notice info">
            <span>{getInstallGuidance(caps.browserHint)}</span>
          </div>
        )}
        <div className="actions-col">
          <button
            className="btn btn-primary"
            onClick={async () => {
              const ok = await requestPersistentStorage();
              setPersistNote(
                ok
                  ? 'Persistent storage granted (browser may still evict under extreme storage pressure).'
                  : 'Persistence denied by browser; resumable transfers are best-effort.',
              );
              onRefreshCaps();
            }}
          >
            Request persistent storage
          </button>
          {persistNote && <div className="notice info">{persistNote}</div>}
        </div>
      </div>
    );
  }

  // diagnostics view
  const logs = getLogs();
  return (
    <div className="screen">
      <h2 className="screen-title">Diagnostics</h2>
      <p className="screen-sub">No file contents, passphrases, or pairing secrets are logged.</p>
      {caps && (
        <div className="row-list">
          <div className="info-row">
            <div className="row-body">
              <div className="row-title">Environment</div>
              <div className="row-sub mono">
                HTTPS: {caps.isSecureContext ? 'Yes' : 'No'} · Camera: {caps.hasCameraApi ? 'Yes' : 'No'} · WebRTC: {caps.hasWebRtc ? 'Yes' : 'No'} · OPFS: {caps.hasOpfs ? 'Yes' : 'No'}
              </div>
            </div>
          </div>
          <div className="info-row">
            <div className="row-body">
              <div className="row-title">Storage</div>
              <div className="row-sub mono">
                {caps.storageQuotaBytes !== null
                  ? `${formatBytes(caps.storageUsageBytes ?? 0)} / ${formatBytes(caps.storageQuotaBytes)}`
                  : 'Not reported'} · Persisted: {caps.storagePersisted ? 'Yes' : 'No'}
              </div>
            </div>
          </div>
        </div>
      )}

      <div style={{ display: 'flex', gap: 8 }}>
        <button
          className="btn btn-secondary btn-sm"
          disabled={benchRunning}
          onClick={async () => {
            setBenchRunning(true);
            try {
              setBenchReport(await runInBrowserBenchmarks());
            } finally {
              setBenchRunning(false);
            }
          }}
        >
          {benchRunning ? 'Benchmarking…' : 'Run benchmark'}
        </button>
        <button
          className="btn btn-secondary btn-sm"
          onClick={() => void navigator.clipboard?.writeText(exportLogsJson())}
        >
          <Copy size={14} /> Export log
        </button>
      </div>

      {benchReport && (
        <div className="row-list">
          {benchReport.rows.slice(0, 8).map((r, idx) => (
            <div key={idx} className="info-row">
              <div className="row-body">
                <div className="row-title">{r.label}</div>
                <div className="row-sub mono">{r.value} · {r.notes}</div>
              </div>
            </div>
          ))}
        </div>
      )}

      <div className="log-console">
        {logs.length === 0 ? 'No events logged yet.' : logs.slice(-25).map((l, i) => (
          <div key={i}>
            {l.ts.slice(11, 19)} [{l.level.toUpperCase()}] {l.component}: {l.event}
            {l.code ? ` (${l.code})` : ''}
          </div>
        ))}
      </div>
    </div>
  );
}
