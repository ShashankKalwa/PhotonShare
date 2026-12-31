#!/usr/bin/env node
/**
 * Generates PhotonShare favicon, PWA 192/512/maskable icons, and Android
 * adaptive/legacy launcher icons directly from assets/brand/logo.svg.
 * Does NOT redesign the SVG — only scales and adds safe-zone padding.
 */
import { readFileSync, mkdirSync, writeFileSync } from 'node:fs';
import { resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createRequire } from 'node:module';

const __dirname = dirname(fileURLToPath(import.meta.url));
const root = resolve(__dirname, '..');
const require = createRequire(resolve(root, 'web/package.json'));
const sharp = require('sharp');

const svgPath = resolve(root, 'assets/brand/logo.svg');
const svgBuffer = readFileSync(svgPath);

// For adaptive / maskable safe-zone: render foreground marks (transparent bg) scaled to 66% inside 108dp/512px canvas
const svgText = svgBuffer.toString('utf8');
// Strip only the outer rounded gradient rect to make a clean foreground layer for Android adaptive icon
// (preserves exact strokes, dots, beam, and amber photon unchanged)
const foregroundSvg = svgText.replace(
  /<rect width="512" height="512" rx="112" fill="url\(#bg\)"\s*\/>/,
  ''
);

function ensureDir(p) {
  mkdirSync(p, { recursive: true });
}

async function generatePng(inputBuf, size, outPath, paddingFraction = 0, bg = null) {
  ensureDir(dirname(outPath));
  if (paddingFraction > 0) {
    const innerSize = Math.round(size * (1 - 2 * paddingFraction));
    const inner = await sharp(inputBuf, { density: 384 })
      .resize(innerSize, innerSize, { fit: 'contain' })
      .png()
      .toBuffer();
    const background = bg ?? { r: 0, g: 0, b: 0, alpha: 0 };
    await sharp({
      create: { width: size, height: size, channels: 4, background },
    })
      .composite([{ input: inner, gravity: 'center' }])
      .png()
      .toFile(outPath);
  } else {
    await sharp(inputBuf, { density: 384 })
      .resize(size, size, { fit: 'contain' })
      .png()
      .toFile(outPath);
  }
}

// Create full-bleed background PNG (gradient from #4F35D2 to #0B1640 without rounded corners) for maskable & adaptive bg
const fullBleedBgSvg = Buffer.from(
  `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512"><defs><linearGradient id="bg" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="#4F35D2"/><stop offset="1" stop-color="#0B1640"/></linearGradient></defs><rect width="512" height="512" fill="url(#bg)"/></svg>`,
  'utf8'
);

async function buildMaskable(size, outPath) {
  ensureDir(dirname(outPath));
  // Safe zone for maskable icons is central 80% circle -> place original emblem at 76% inside full-bleed gradient
  const innerSize = Math.round(size * 0.72);
  const bgBuf = await sharp(fullBleedBgSvg, { density: 384 }).resize(size, size).png().toBuffer();
  const fgBuf = await sharp(Buffer.from(foregroundSvg, 'utf8'), { density: 384 })
    .resize(innerSize, innerSize)
    .png()
    .toBuffer();
  await sharp(bgBuf)
    .composite([{ input: fgBuf, gravity: 'center' }])
    .png()
    .toFile(outPath);
}

async function run() {
  const webPublic = resolve(root, 'web/public');
  ensureDir(webPublic);

  // Copy exact logo.svg to web/public/logo.svg and favicon.svg
  writeFileSync(resolve(webPublic, 'logo.svg'), svgBuffer);
  writeFileSync(resolve(webPublic, 'favicon.svg'), svgBuffer);

  // Favicons & PWA icons
  await generatePng(svgBuffer, 32, resolve(webPublic, 'favicon-32x32.png'));
  await generatePng(svgBuffer, 180, resolve(webPublic, 'apple-touch-icon.png'));
  await generatePng(svgBuffer, 192, resolve(webPublic, 'pwa-192x192.png'));
  await generatePng(svgBuffer, 512, resolve(webPublic, 'pwa-512x512.png'));
  await buildMaskable(512, resolve(webPublic, 'pwa-maskable-512x512.png'));

  // Android mipmap icons (legacy + adaptive foreground/background)
  const androidRes = resolve(root, 'android/app/src/main/res');
  const densities = [
    ['mdpi', 48, 108],
    ['hdpi', 72, 162],
    ['xhdpi', 96, 216],
    ['xxhdpi', 144, 324],
    ['xxxhdpi', 192, 432],
  ];

  for (const [density, legacySize, adaptiveSize] of densities) {
    const dir = resolve(androidRes, `mipmap-${density}`);
    await generatePng(svgBuffer, legacySize, resolve(dir, 'ic_launcher.png'));
    await generatePng(svgBuffer, legacySize, resolve(dir, 'ic_launcher_round.png'), 0.04);
    // Adaptive icon safe zone is inner 66dp of 108dp (~0.61); use 0.19 padding => 0.62 emblem scale
    await generatePng(Buffer.from(foregroundSvg, 'utf8'), adaptiveSize, resolve(dir, 'ic_launcher_foreground.png'), 0.17);
    await generatePng(fullBleedBgSvg, adaptiveSize, resolve(dir, 'ic_launcher_background.png'));
  }

  // Adaptive icon XML (API 26+)
  const anydpi = resolve(androidRes, 'mipmap-anydpi-v26');
  ensureDir(anydpi);
  const adaptiveXml = `<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@mipmap/ic_launcher_background" />
    <foreground android:drawable="@mipmap/ic_launcher_foreground" />
    <monochrome android:drawable="@mipmap/ic_launcher_foreground" />
</adaptive-icon>
`;
  writeFileSync(resolve(anydpi, 'ic_launcher.xml'), adaptiveXml, 'utf8');
  writeFileSync(resolve(anydpi, 'ic_launcher_round.xml'), adaptiveXml, 'utf8');

  console.log('Generated all PhotonShare brand icons for Web PWA and Android.');
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
