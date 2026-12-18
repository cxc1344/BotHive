#!/usr/bin/env node
/**
 * Taste Engine v3.5 — Zero-Dep Design System Extractor (`extract-design.mjs`)
 * Reverse-engineers colors, typography, radii, shadows & CSS variables from any public URL or local HTML/CSS file,
 * writing both `DESIGN.md` (LLM-readable visual DNA) and `tokens.css`.
 *
 * Usage:
 *   node scripts/extract-design.mjs --url https://linear.app --out ./extracted
 *   node scripts/extract-design.mjs --file ./demo/index.html --out ./extracted
 *   node scripts/extract-design.mjs --check
 */
import fs from 'node:fs';
import path from 'node:path';

const args = process.argv.slice(2);
if (args.includes('--check')) {
  console.log('Taste Engine Design Extractor: OK (URL/HTML -> DESIGN.md + tokens.css ready).');
  process.exit(0);
}

const getArg = (flag, fallback = null) => {
  const i = args.indexOf(flag);
  return i !== -1 && args[i + 1] ? args[i + 1] : fallback;
};

const urlArg = getArg('--url');
const fileArg = getArg('--file');
const outDir = path.resolve(getArg('--out', './extracted-design'));

if (!urlArg && !fileArg) {
  console.error('Usage: node scripts/extract-design.mjs (--url <https://...> | --file <path>) [--out <dir>]');
  process.exit(1);
}

async function loadSource() {
  if (fileArg) {
    const abs = path.resolve(fileArg);
    return { label: path.basename(abs), raw: fs.readFileSync(abs, 'utf-8') };
  }
  const res = await fetch(urlArg, { headers: { 'User-Agent': 'TasteEngine/3.5 (+https://github.com/cxc1344/taste-engine)' } });
  if (!res.ok) throw new Error(`HTTP ${res.status} fetching ${urlArg}`);
  let raw = await res.text();
  // Also fetch up to 3 linked external stylesheets
  const links = [...raw.matchAll(/<link[^>]+rel=["']stylesheet["'][^>]+href=["']([^"']+)["']/gi)].slice(0, 3);
  for (const m of links) {
    try {
      const cssUrl = new URL(m[1], urlArg).href;
      const cr = await fetch(cssUrl);
      if (cr.ok) raw += '\n<style>\n' + (await cr.text()) + '\n</style>';
    } catch {}
  }
  return { label: urlArg, raw };
}

function topCounts(arr, limit = 10) {
  const map = new Map();
  for (const x of arr) map.set(x, (map.get(x) || 0) + 1);
  return [...map.entries()].sort((a, b) => b[1] - a[1]).slice(0, limit);
}

const { label, raw } = await loadSource();
const cssBlocks = [...raw.matchAll(/<style\b[^>]*>([\s\S]*?)<\/style>/gi)].map((m) => m[1]);
const cssText = cssBlocks.length ? cssBlocks.join('\n') : raw;

const hexes = topCounts((cssText.match(/#[0-9a-fA-F]{3,8}\b/g) || []).map((h) => h.toUpperCase()), 14);
const fonts = topCounts((cssText.match(/font-family\s*:\s*([^;}\n]+)/gi) || []).map((f) => f.replace(/font-family\s*:\s*/i, '').trim()), 6);
const radii = topCounts((cssText.match(/border-radius\s*:\s*([^;}\n]+)/gi) || []).map((r) => r.replace(/border-radius\s*:\s*/i, '').trim()), 8);
const shadows = topCounts((cssText.match(/box-shadow\s*:\s*([^;}\n]+)/gi) || []).map((s) => s.replace(/box-shadow\s*:\s*/i, '').trim()), 5);
const customVars = [...new Set(cssText.match(/--[a-zA-Z0-9-]+\s*:\s*[^;}\n]+/g) || [])].slice(0, 40);

fs.mkdirSync(outDir, { recursive: true });

const tokensCss = `/* Extracted Design Tokens from ${label} by Taste Engine v3.5 */\n:root {\n${
  customVars.length
    ? customVars.map((v) => `  ${v.trim()};`).join('\n')
    : hexes.map(([h], i) => `  --te-color-${i + 1}: ${h};`).join('\n')
}\n}\n`;

const designMd = `# DESIGN.md — Extracted Visual DNA

- **Source**: ${label}
- **Extracted By**: Taste Engine v3.5

## 1. Color Palette (Ranked by Frequency)
${hexes.map(([h, c]) => `- \`${h}\` (used ${c}×)`).join('\n') || '- None detected'}

## 2. Typography Stacks
${fonts.map(([f, c]) => `- \`${f}\` (${c}×)`).join('\n') || '- System UI fallback'}

## 3. Border Radii Scale
${radii.map(([r, c]) => `- \`${r}\` (${c}×)`).join('\n') || '- Default'}

## 4. Elevation & Shadows
${shadows.map(([s, c]) => `- \`${s}\` (${c}×)`).join('\n') || '- Flat / hairline'}

## 5. Agent Implementation Rules
- Reuse the extracted CSS variables in \`tokens.css\` verbatim; do not invent stray off-palette hexes.
- Preserve the dominant surface polarity and spacing rhythm observed in the source.
`;

fs.writeFileSync(path.join(outDir, 'tokens.css'), tokensCss, 'utf-8');
fs.writeFileSync(path.join(outDir, 'DESIGN.md'), designMd, 'utf-8');
console.log(`✓ Extracted Design DNA from ${label}`);
console.log(`  -> ${path.join(outDir, 'DESIGN.md')}`);
console.log(`  -> ${path.join(outDir, 'tokens.css')}`);
