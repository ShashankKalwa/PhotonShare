import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import https from 'node:https';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const webRoot = path.resolve(__dirname, '..');
const distDir = path.join(webRoot, 'dist');
const certDir = path.join(webRoot, '.certs');
const certFile = path.join(certDir, 'dev-cert.pem');
const keyFile = path.join(certDir, 'dev-key.pem');
const port = Number(process.env.PORT || 4173);
const host = process.env.HOST || '0.0.0.0';

if (!fs.existsSync(path.join(distDir, 'index.html'))) {
  console.error('Missing web/dist/index.html. Run `npm run build` inside web/ first.');
  process.exit(1);
}

function getLanIpv4s() {
  const ips = [];
  for (const ifaces of Object.values(os.networkInterfaces())) {
    for (const info of ifaces ?? []) {
      if (info.family === 'IPv4' && !info.internal) ips.push(info.address);
    }
  }
  return [...new Set(ips)];
}

function findOpenssl() {
  const candidates = [
    'openssl',
    'C:\\Program Files\\Git\\usr\\bin\\openssl.exe',
    'C:\\Program Files (x86)\\Git\\usr\\bin\\openssl.exe',
  ];
  for (const bin of candidates) {
    try {
      execFileSync(bin, ['version'], { stdio: 'ignore' });
      return bin;
    } catch {
      // try next candidate
    }
  }
  return null;
}

function ensureCert(lanIps) {
  if (fs.existsSync(certFile) && fs.existsSync(keyFile)) return;
  const openssl = findOpenssl();
  if (!openssl) {
    console.error(
      'Could not find openssl to generate a local HTTPS dev certificate.\n' +
        'Install openssl or mkcert and place dev-cert.pem / dev-key.pem in web/.certs/.',
    );
    process.exit(1);
  }
  fs.mkdirSync(certDir, { recursive: true });
  const sanEntries = ['DNS:localhost', 'IP:127.0.0.1', ...lanIps.map((ip) => `IP:${ip}`)];
  execFileSync(
    openssl,
    [
      'req',
      '-x509',
      '-newkey',
      'rsa:2048',
      '-sha256',
      '-days',
      '30',
      '-nodes',
      '-keyout',
      keyFile,
      '-out',
      certFile,
      '-subj',
      '/CN=PhotonShare Local Dev',
      '-addext',
      `subjectAltName=${sanEntries.join(',')}`,
    ],
    { stdio: 'ignore' },
  );
  console.log(`Generated self-signed dev certificate in ${certDir}`);
}

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.webmanifest': 'application/manifest+json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
  '.wasm': 'application/wasm',
  '.ico': 'image/x-icon',
};

const CSP =
  "default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self' 'unsafe-inline'; " +
  "img-src 'self' data: blob:; font-src 'self' data:; media-src 'self' blob:; " +
  "connect-src 'self'; worker-src 'self' blob:; object-src 'none'; base-uri 'self'; form-action 'none';";

function sendFile(res, filePath) {
  const ext = path.extname(filePath).toLowerCase();
  const contentType = MIME_TYPES[ext] || 'application/octet-stream';
  const rel = path.relative(distDir, filePath).replace(/\\/g, '/');
  const cacheControl =
    rel === 'sw.js' || rel === 'index.html' || rel === 'manifest.webmanifest'
      ? 'no-cache'
      : rel.startsWith('assets/')
        ? 'public, max-age=31536000, immutable'
        : 'public, max-age=3600';

  res.writeHead(200, {
    'Content-Type': contentType,
    'Cache-Control': cacheControl,
    'Content-Security-Policy': CSP,
    'X-Content-Type-Options': 'nosniff',
    'Referrer-Policy': 'no-referrer',
    'Permissions-Policy': 'camera=(self), microphone=()',
    'Cross-Origin-Opener-Policy': 'same-origin',
    'Cross-Origin-Embedder-Policy': 'require-corp',
  });
  fs.createReadStream(filePath).pipe(res);
}

const lanIps = getLanIpv4s();
ensureCert(lanIps);

const server = https.createServer(
  {
    key: fs.readFileSync(keyFile),
    cert: fs.readFileSync(certFile),
  },
  (req, res) => {
    const rawUrl = (req.url || '/').split('?')[0];
    let decoded;
    try {
      decoded = decodeURIComponent(rawUrl);
    } catch {
      res.writeHead(400);
      res.end('Bad request');
      return;
    }

    const safeRel = path.normalize(decoded).replace(/^(\.\.(\/|\\|$))+/, '');
    let candidate = path.resolve(distDir, '.' + path.sep + safeRel);
    if (!candidate.startsWith(distDir + path.sep) && candidate !== distDir) {
      res.writeHead(403);
      res.end('Forbidden');
      return;
    }

    if (fs.existsSync(candidate) && fs.statSync(candidate).isDirectory()) {
      candidate = path.join(candidate, 'index.html');
    }
    if (fs.existsSync(candidate) && fs.statSync(candidate).isFile()) {
      sendFile(res, candidate);
      return;
    }

    // SPA fallback for routes without a file extension
    if (!path.extname(decoded)) {
      sendFile(res, path.join(distDir, 'index.html'));
      return;
    }

    res.writeHead(404);
    res.end('Not found');
  },
);

server.listen(port, host, () => {
  console.log('\nPhotonShare HTTPS preview ready:');
  console.log(`  Local:   https://localhost:${port}`);
  for (const ip of lanIps) {
    console.log(`  Network: https://${ip}:${port}`);
  }
  console.log('\nNote: Self-signed certs show a browser warning on first visit.');
  console.log('For trusted certs & full PWA install on phones, deploy web/dist/ to HTTPS hosting or use mkcert.');
});
