import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ArrowDownToLine,
  ArrowLeft,
  ArrowUpFromLine,
  Clock,
  Download,
  ExternalLink,
  FileText,
  Pause,
  QrCode,
  ShieldAlert,
  Trash2,
  Upload,
  Zap,
} from 'lucide-react';
import { registerSW } from 'virtual:pwa-register';
import { estimateOpticalQrCount, formatBytes, formatDuration } from './protocol/bytes';
import type { TransferMode, TransferRole } from './protocol/constants';
import { detectCapabilities, requestPersistentStorage, type PlatformCapabilities } from './engine/capabilities';
import { applyTheme, loadSettings, saveSettings, type AppSettings } from './engine/settings';
import { listSessions, pruneExpiredSessions, type SavedSession } from './engine/storage';
import { HistorySettings, type HistoryView } from './components/HistorySettings';
import { OpticalFlow } from './components/OpticalFlow';
import { TurboFlow } from './components/TurboFlow';

type Screen =
  | 'home'
  | 'turbo_guide'
  | 'role'
  | 'files'
  | 'size_limit'
  | 'size_warning'
  | 'storage_warning'
  | 'optical'
  | 'turbo'
  | 'history';

export function App() {
  const [settings, setSettings] = useState<AppSettings>(() => loadSettings());
  const [screen, setScreen] = useState<Screen>('home');
  const [historyView, setHistoryView] = useState<HistoryView>('list');
  const [mode, setMode] = useState<TransferMode>('turbo');
  const [role, setRole] = useState<TransferRole>('sender');
  const [files, setFiles] = useState<File[]>([]);
  const [barTitle, setBarTitle] = useState('PhotonShare');
  const [wide, setWide] = useState(false);
  const [activeTransfer, setActiveTransfer] = useState(false);
  const [caps, setCaps] = useState<PlatformCapabilities | null>(null);
  const [unfinished, setUnfinished] = useState<SavedSession[]>([]);
  const [swReady, setSwReady] = useState(false);
  const [swUpdate, setSwUpdate] = useState(false);
  const [tabSuspended, setTabSuspended] = useState(false);
  const [calibrateOptical, setCalibrateOptical] = useState(false);
  const [resumingSession, setResumingSession] = useState<SavedSession | null>(null);

  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const updateSwRef = useRef<((reload?: boolean) => Promise<void>) | null>(null);

  const refreshMeta = useCallback(async () => {
    const [c, list] = await Promise.all([
      detectCapabilities(),
      pruneExpiredSessions(settings.unfinishedRetentionDays * 24)
        .then(() => listSessions())
        .catch(() => [] as SavedSession[]),
    ]);
    setCaps(c);
    setUnfinished(list.filter((s) => s.state !== 'COMPLETED'));
  }, [settings.unfinishedRetentionDays]);

  useEffect(() => {
    applyTheme(settings.theme);
    saveSettings(settings);
  }, [settings]);

  useEffect(() => {
    void refreshMeta();
    try {
      const updateSW = registerSW({
        onOfflineReady() {
          setSwReady(true);
        },
        onNeedRefresh() {
          setSwUpdate(true);
        },
      });
      updateSwRef.current = updateSW;
    } catch {
      // ignore
    }
  }, [refreshMeta]);

  // Real browser tab suspension notice as overlay so active flow refs remain mounted
  useEffect(() => {
    const onVis = () => {
      if (document.hidden && activeTransfer) {
        setTabSuspended(true);
      }
    };
    document.addEventListener('visibilitychange', onVis);
    return () => document.removeEventListener('visibilitychange', onVis);
  }, [activeTransfer]);

  const totalBytes = useMemo(() => files.reduce((s, f) => s + f.size, 0), [files]);
  const optQrEst = useMemo(
    () => estimateOpticalQrCount(totalBytes, files.length, settings.opticalPayloadBytes),
    [totalBytes, files.length, settings.opticalPayloadBytes],
  );
  const estOpticalSec = totalBytes / Math.max(100, settings.opticalPayloadBytes * settings.opticalFps * settings.opticalGridCount * 0.62);
  const estTurboSec = totalBytes / (5 * 1024 * 1024);

  const goHome = useCallback(() => {
    setScreen('home');
    setBarTitle('PhotonShare');
    setWide(false);
    setActiveTransfer(false);
    setTabSuspended(false);
    setCalibrateOptical(false);
    setResumingSession(null);
    void refreshMeta();
  }, [refreshMeta]);

  const chooseMode = (m: TransferMode) => {
    setMode(m);
    setResumingSession(null);
    setBarTitle(m === 'turbo' ? 'Turbo' : 'Optical');
    // Turbo defaults to Android Browser Link (no Send/Receive or file selection before opening the link)
    setScreen(m === 'turbo' ? 'turbo_guide' : 'role');
  };

  const chooseRole = (r: TransferRole) => {
    setRole(r);
    setResumingSession(null);
    if (r === 'sender') {
      // Only Send opens system file dialog (invoke synchronously to preserve user gesture token)
      setScreen('files');
      fileInputRef.current?.click();
    } else {
      // Receive NEVER asks for files!
      if (caps && caps.storagePersisted === false && caps.hasOpfs) {
        setScreen('storage_warning');
      } else {
        setScreen(mode === 'turbo' ? 'turbo' : 'optical');
      }
    }
  };

  const proceedFromFiles = () => {
    if (files.length === 0) return;
    const limit = mode === 'optical' ? settings.maxOpticalBytes : settings.maxTurboBytes;
    if (totalBytes > limit) {
      setScreen('size_limit');
      return;
    }
    if (mode === 'optical' && estOpticalSec > settings.opticalSlowWarningSeconds) {
      setScreen('size_warning');
      return;
    }
    setScreen(mode === 'turbo' ? 'turbo' : 'optical');
  };

  const handleBack = () => {
    if (screen === 'history') {
      if (historyView === 'list') goHome();
      else if (['protected', 'how_connect', 'diagnostics', 'web_setup'].includes(historyView)) setHistoryView('help');
      else if (['optical_settings', 'temp_files', 'help'].includes(historyView)) setHistoryView('settings');
      else setHistoryView('list');
      return;
    }
    if (screen === 'turbo_guide') goHome();
    else if (screen === 'role') setScreen(mode === 'turbo' ? 'turbo_guide' : 'home');
    else if (screen === 'files' || screen === 'size_limit' || screen === 'size_warning') setScreen('role');
    else goHome();
  };

  return (
    <div className={`app-frame ${wide ? 'wide' : ''}`}>
      <header className="app-bar">
        {screen === 'home' ? (
          <div className="app-bar-left">
            <img src="/logo.svg" alt="PhotonShare" className="brand-mark" />
            <span className="brand-title">PhotonShare</span>
          </div>
        ) : (
          <button className="back-btn" onClick={handleBack} aria-label="Back">
            <ArrowLeft size={20} />
            <span>{barTitle}</span>
          </button>
        )}

        <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
          {swUpdate && !activeTransfer && (
            <button className="btn btn-primary btn-sm" onClick={() => void updateSwRef.current?.(true)}>
              Update
            </button>
          )}
          <span className={`status-chip ${swReady || caps?.isSecureContext ? 'ok' : 'warn'}`}>
            {swReady ? 'Offline ready' : caps?.isSecureContext ? 'Ready' : 'HTTP'}
          </span>
        </div>
      </header>

      <input
        ref={fileInputRef}
        type="file"
        multiple
        hidden
        onChange={(e) => {
          // Snapshot live FileList BEFORE resetting value, otherwise React's async updater sees an empty list!
          const picked = e.target.files ? Array.from(e.target.files) : [];
          e.target.value = '';
          if (picked.length > 0) {
            setFiles((prev) => [...prev, ...picked]);
          }
        }}
      />

      {/* 1. CHOOSE MODE (Home) */}
      {screen === 'home' && (
        <main className="screen">
          <h1 className="screen-title" style={{ marginTop: 12 }}>How do you want to share?</h1>

          <div className="hero-stack">
            <button className="hero-card primary" onClick={() => chooseMode('turbo')}>
              <Zap size={32} />
              <div className="hero-title">Turbo</div>
              <div className="hero-desc">Browser Link for PCs · Encrypted WebRTC option</div>
            </button>

            <button className="hero-card secondary" onClick={() => chooseMode('optical')}>
              <QrCode size={32} />
              <div className="hero-title">Optical</div>
              <div className="hero-desc">Small files by QR code · No radios · Passphrase required</div>
            </button>
          </div>

          {unfinished.length > 0 && (
            <button
              className="resume-banner"
              onClick={() => {
                setHistoryView('list');
                setBarTitle('History');
                setScreen('history');
              }}
            >
              <span>
                {unfinished.length} unfinished transfer{unfinished.length > 1 ? 's' : ''}:{' '}
                {unfinished[0].manifest?.files[0]?.displayName ?? unfinished[0].transferId.slice(0, 8)}
              </span>
              <span className="mono">Resume</span>
            </button>
          )}

          <button
            className="link-row"
            onClick={() => {
              setHistoryView('list');
              setBarTitle('History');
              setScreen('history');
            }}
          >
            <Clock size={18} />
            History and settings
          </button>

          <a
            className="info-row"
            href="https://github.com/ShashankKalwa/PhotonShare/releases/latest/download/PhotonShare-v1.0.0.apk"
            target="_blank"
            rel="noopener noreferrer"
            style={{ textDecoration: 'none', color: 'inherit', marginTop: 10 }}
          >
            <div className="row-icon"><Download size={18} color="var(--ps-cyan)" /></div>
            <div className="row-body">
              <div className="row-title">Get PhotonShare for Android</div>
              <div className="row-sub mono">v1.0.0 APK · 49.4 MB · SHA-256: 34888949…</div>
            </div>
          </a>

          <a
            className="link-row"
            href="https://github.com/ShashankKalwa/PhotonShare"
            target="_blank"
            rel="noopener noreferrer"
            style={{ textDecoration: 'none' }}
          >
            <ExternalLink size={16} />
            Source code on GitHub
          </a>
        </main>
      )}

      {/* 2a. TURBO BROWSER LINK GUIDE (Default for PC/browser <-> Android — no Send/Receive or file selection upfront) */}
      {screen === 'turbo_guide' && (
        <main className="screen">
          <div style={{ marginTop: 8 }}>
            <h1 className="screen-title">Open Browser Link from your phone</h1>
            <p className="screen-sub">
              A browser cannot host a local server. Start the temporary link on PhotonShare Android, then pick files, send, and receive both ways right inside that page.
            </p>
          </div>

          <div className="row-list">
            <div className="info-row">
              <div className="row-icon mono">1</div>
              <div className="row-body">
                <div className="row-title">Connect both devices</div>
                <div className="row-sub">Use the same Wi-Fi or Ethernet router — or turn on your phone&apos;s hotspot and connect this PC to it.</div>
              </div>
            </div>
            <div className="info-row">
              <div className="row-icon mono">2</div>
              <div className="row-body">
                <div className="row-title">Open PhotonShare on Android</div>
                <div className="row-sub">Tap <b>Turbo</b> → <b>PC / Browser (Browser Link)</b>. No Send/Receive choice or file picker is needed first.</div>
              </div>
            </div>
            <div className="info-row">
              <div className="row-icon mono">3</div>
              <div className="row-body">
                <div className="row-title">Type the short link in a new tab</div>
                <div className="row-sub">Enter the address shown on your phone (for example <code className="mono">http://192.168.1.24:8080/k7x9p2</code>). No webcam or app install required.</div>
              </div>
            </div>
            <div className="info-row">
              <div className="row-icon mono">4</div>
              <div className="row-body">
                <div className="row-title">Tap Allow on your phone</div>
                <div className="row-sub">Once approved, this browser can both send files to the phone and download files from it.</div>
              </div>
            </div>
          </div>

          <div className="notice warn">
            <span>
              <b>Trusted Wi-Fi / hotspot only.</b> Plain LAN HTTP uses a one-time URL token and per-device phone approval (not app-layer AES-256-GCM). If your router blocks device-to-device access, connect this PC to the phone&apos;s hotspot.
            </span>
          </div>

          <div className="actions-col">
            <a
              className="btn btn-primary"
              href="https://github.com/ShashankKalwa/PhotonShare/releases/latest/download/PhotonShare-v1.0.0.apk"
              target="_blank"
              rel="noopener noreferrer"
              style={{ textDecoration: 'none' }}
            >
              <Download size={16} /> Download Android APK (v1.0.0 · 49.4 MB)
            </a>
            <button className="btn btn-secondary" onClick={goHome}>
              Back to Home
            </button>
            <button className="btn btn-text" onClick={() => setScreen('role')}>
              Need app-layer encryption? Use WebRTC (QR)
            </button>
          </div>
        </main>
      )}

      {/* 2b. SEND OR RECEIVE (Optical or WebRTC QR fallback) */}
      {screen === 'role' && (
        <main className="screen">
          <div style={{ textAlign: 'center', marginTop: 8 }}>
            <h1 className="screen-title">Send or receive?</h1>
            <p className="screen-sub" style={{ margin: '6px auto 0' }}>
              {mode === 'turbo' ? 'Fast encrypted transfer over local Wi-Fi' : 'Encrypted RaptorQ transfer by QR code'}
            </p>
          </div>
          <div className="hero-stack">
            <button className="hero-card primary centered" onClick={() => chooseRole('sender')}>
              <ArrowUpFromLine size={32} />
              <div className="hero-title">Send</div>
            </button>
            <button className="hero-card secondary centered" onClick={() => chooseRole('receiver')}>
              <ArrowDownToLine size={32} />
              <div className="hero-title">Receive</div>
            </button>
          </div>
        </main>
      )}

      {/* 3. SELECTED FILES (Sender only) */}
      {screen === 'files' && (
        <main className="screen">
          <h1 className="screen-title">
            {files.length === 0 ? 'Choose files to send' : `${files.length} file${files.length > 1 ? 's' : ''} selected`}
          </h1>
          {files.length > 0 && (
            <p className="screen-sub mono">
              {formatBytes(totalBytes)} total · Turbo: ~{formatDuration(estTurboSec)} · Optical: ~{formatDuration(estOpticalSec)}
              {mode === 'optical' ? ` · ~${optQrEst.totalQrs.toLocaleString()} QRs (est.)` : ''}
            </p>
          )}
          {resumingSession && resumingSession.role === 'sender' && resumingSession.mode === mode && (
            <div className="notice info">
              Resuming {resumingSession.transferId.slice(0, 8)}… — select the original file(s) to verify SHA-256 before resuming.
            </div>
          )}

          {files.length === 0 ? (
            <button className="dropzone" onClick={() => fileInputRef.current?.click()}>
              <Upload size={26} color="var(--ps-cyan)" />
              <strong>Open system file picker</strong>
              <span className="row-sub">Select one or more files. Receive never asks for files.</span>
            </button>
          ) : (
            <div className="row-list">
              {files.map((f, idx) => (
                <div key={`${f.name}-${idx}`} className="info-row">
                  <div className="row-icon"><FileText size={18} /></div>
                  <div className="row-body">
                    <div className="row-title">{f.name}</div>
                    <div className="row-sub mono">{formatBytes(f.size)}</div>
                  </div>
                  <button
                    className="btn btn-secondary btn-sm"
                    aria-label={`Remove ${f.name}`}
                    onClick={() => setFiles((prev) => prev.filter((_, i) => i !== idx))}
                  >
                    <Trash2 size={14} />
                  </button>
                </div>
              ))}
            </div>
          )}

          {mode === 'optical' && totalBytes > 2 * 1024 * 1024 && (
            <div className="notice warn">
              <span>
                Optical estimate is ~{formatDuration(estOpticalSec)}. Turbo is much faster — PhotonShare never switches automatically.
              </span>
            </div>
          )}

          <div className="actions-col">
            <button className="btn btn-text" onClick={() => fileInputRef.current?.click()}>
              Add more files
            </button>
            <button className="btn btn-primary" disabled={files.length === 0} onClick={proceedFromFiles}>
              Continue
            </button>
          </div>
        </main>
      )}

      {/* SIZE LIMIT */}
      {screen === 'size_limit' && (
        <main className="screen-center">
          <div className="icon-circle danger"><ShieldAlert size={30} /></div>
          <h1 className="screen-title">File is too large</h1>
          <p className="screen-sub">
            {formatBytes(totalBytes)} exceeds the configured limit for {mode === 'optical' ? 'Optical' : 'Turbo'} mode.
          </p>
          <div className="actions-col" style={{ width: '100%' }}>
            <button className="btn btn-primary" onClick={() => setScreen('files')}>Choose other files</button>
            {mode === 'optical' && (
              <button className="btn btn-text" onClick={() => { setMode('turbo'); setScreen('turbo'); }}>
                Switch to Turbo
              </button>
            )}
          </div>
        </main>
      )}

      {/* SIZE WARNING (Optical slow estimate) */}
      {screen === 'size_warning' && (
        <main className="screen-center">
          <div className="icon-circle amber"><Clock size={30} /></div>
          <h1 className="screen-title">This will be slow</h1>
          <p className="screen-sub">
            At current Optical settings, {formatBytes(totalBytes)} takes about {formatDuration(estOpticalSec)} (estimate).
          </p>
          <div className="actions-col" style={{ width: '100%' }}>
            <button className="btn btn-primary" onClick={() => { setMode('turbo'); setScreen('turbo'); }}>
              Use Turbo instead
            </button>
            <button className="btn btn-text" onClick={() => setScreen('optical')}>
              Continue with Optical
            </button>
          </div>
        </main>
      )}

      {/* WEB STORAGE WARNING */}
      {screen === 'storage_warning' && (
        <main className="screen-center">
          <div className="icon-circle amber"><ShieldAlert size={30} /></div>
          <h1 className="screen-title">Browser storage is limited</h1>
          <p className="screen-sub">The browser may delete unfinished data unless persistent storage is granted (no guarantee).</p>
          <div className="actions-col" style={{ width: '100%' }}>
            <button
              className="btn btn-primary"
              onClick={async () => {
                await requestPersistentStorage();
                await refreshMeta();
                setScreen(mode === 'turbo' ? 'turbo' : 'optical');
              }}
            >
              Request persistence
            </button>
            <button className="btn btn-text" onClick={() => setScreen(mode === 'turbo' ? 'turbo' : 'optical')}>
              Continue anyway
            </button>
          </div>
        </main>
      )}

      {/* TAB SUSPENDED OVERLAY (keeps active transfer/WebRTC session mounted!) */}
      {tabSuspended && (
        <div
          className="screen-center"
          style={{
            position: 'fixed',
            inset: 0,
            zIndex: 50,
            background: 'var(--ps-bg)',
            padding: 24,
          }}
        >
          <div className="icon-circle amber"><Pause size={30} /></div>
          <h1 className="screen-title">Transfer paused</h1>
          <p className="screen-sub">The browser suspended this tab. Your session state is preserved — resume when ready.</p>
          <div className="actions-col" style={{ width: '100%', maxWidth: 360 }}>
            <button className="btn btn-primary" onClick={() => setTabSuspended(false)}>
              Resume transfer
            </button>
            <button className="btn btn-text" onClick={goHome}>Cancel</button>
          </div>
        </div>
      )}

      {/* OPTICAL FLOW */}
      {screen === 'optical' && (
        <OpticalFlow
          role={role}
          files={files}
          settings={settings}
          calibrateOnly={calibrateOptical}
          onUpdateSettings={setSettings}
          onDoneHome={goHome}
          onBackRole={() => { setCalibrateOptical(false); setScreen('role'); }}
          onTitleChange={setBarTitle}
          onWideMode={setWide}
          onTransferActive={setActiveTransfer}
        />
      )}

      {/* TURBO FLOW */}
      {screen === 'turbo' && (
        <TurboFlow
          role={role}
          files={files}
          resumingSession={resumingSession}
          onAddFiles={(next) => setFiles((prev) => [...prev, ...next])}
          onDoneHome={goHome}
          onTitleChange={setBarTitle}
          onTransferActive={setActiveTransfer}
        />
      )}

      {/* HISTORY & SETTINGS */}
      {screen === 'history' && (
        <HistorySettings
          view={historyView}
          settings={settings}
          caps={caps}
          onNavigate={setHistoryView}
          onUpdateSettings={setSettings}
          onResumeSession={(s) => {
            setMode(s.mode);
            setRole(s.role);
            setResumingSession(s);
            if (s.role === 'sender') setScreen('files');
            else setScreen(s.mode === 'turbo' ? 'turbo' : 'optical');
          }}
          onRefreshCaps={() => void refreshMeta()}
          onCalibration={() => {
            setMode('optical');
            setRole('receiver');
            setCalibrateOptical(true);
            setScreen('optical');
          }}
          onBackHome={goHome}
        />
      )}
    </div>
  );
}
