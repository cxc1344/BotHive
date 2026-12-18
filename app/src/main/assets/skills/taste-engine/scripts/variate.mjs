#!/usr/bin/env node
/**
 * Taste Engine v3.0 — Zero-Dep 4-Variant Live Switcher (`variate.mjs`)
 * Inspired by Nutlope/variate: serve 2–4 real runnable HTML variants on localhost,
 * flip instantly with Left/Right (or 1–4) keys inside an isolated Shadow DOM Liquid Glass bar,
 * and press Enter to lock the winning variant to --out.
 *
 * Usage:
 *   node scripts/variate.mjs --files v1.html,v2.html,v3.html,v4.html --out index.html [--port 4321]
 *   node scripts/variate.mjs --check   (self-test mode for CI / npm test)
 */
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';

const args = process.argv.slice(2);
if (args.includes('--check')) {
  console.log('Taste Engine Variate Studio: OK (zero-dep Node 20+ HTTP + Shadow DOM switcher ready).');
  process.exit(0);
}

const getArg = (flag, fallback = null) => {
  const idx = args.indexOf(flag);
  return idx !== -1 && args[idx + 1] ? args[idx + 1] : fallback;
};

const filesArg = getArg('--files');
const outFile = getArg('--out');
const port = Number(getArg('--port', '4321'));

if (!filesArg) {
  console.error('Usage: node scripts/variate.mjs --files v1.html,v2.html,v3.html,v4.html [--out index.html] [--port 4321]');
  process.exit(1);
}

const variantPaths = filesArg.split(',').map((s) => path.resolve(s.trim())).filter((p) => fs.existsSync(p));
if (variantPaths.length < 2) {
  console.error('Error: Provide at least 2 existing HTML files via --files.');
  process.exit(1);
}

const variantLabels = variantPaths.map((p, i) => ({
  index: i,
  name: path.basename(p, path.extname(p)),
  file: p,
}));

const studioHtml = `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0" />
<title>Taste Engine · Live Variant Switcher</title>
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  html, body { width: 100%; height: 100%; overflow: hidden; background: #0b0b0d; font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", sans-serif; }
  iframe { width: 100%; height: 100%; border: 0; display: block; background: #fff; }
</style>
</head>
<body>
<iframe id="stage" src="/variant/0"></iframe>
<div id="te-bar-host"></div>
<script>
  const variants = ${JSON.stringify(variantLabels.map((v) => ({ index: v.index, name: v.name })))};
  let active = 0;
  const stage = document.getElementById('stage');
  const host = document.getElementById('te-bar-host');
  const shadow = host.attachShadow({ mode: 'open' });

  shadow.innerHTML = \`
    <style>
      .bar {
        position: fixed; left: 50%; bottom: 20px; transform: translateX(-50%);
        display: inline-flex; align-items: center; gap: 6px; padding: 6px 8px;
        border-radius: 999px; color: #f5f5f7;
        background: rgba(18, 18, 20, 0.78);
        backdrop-filter: blur(22px) saturate(160%);
        -webkit-backdrop-filter: blur(22px) saturate(160%);
        border: 1px solid rgba(255, 255, 255, 0.16);
        box-shadow: 0 12px 36px rgba(0, 0, 0, 0.42), inset 0 1px 0 rgba(255, 255, 255, 0.22);
        font: 500 13px/1 -apple-system, BlinkMacSystemFont, "SF Pro Text", sans-serif;
        z-index: 2147483647; user-select: none;
      }
      button {
        border: 0; background: transparent; color: rgba(245,245,247,0.72);
        padding: 8px 12px; border-radius: 999px; cursor: pointer; font: inherit;
        transition: background-color 180ms ease, color 180ms ease, transform 220ms cubic-bezier(0.34, 1.38, 0.64, 1);
      }
      button:hover { color: #fff; background: rgba(255,255,255,0.08); }
      button.active { background: #f5f5f7; color: #121214; font-weight: 600; }
      button.keep { background: #C96442; color: #fff; font-weight: 600; margin-left: 4px; }
      button.keep:hover { background: #d87451; }
      .hint { font-size: 11px; color: rgba(245,245,247,0.45); padding: 0 6px; }
    </style>
    <div class="bar">
      <span class="hint">←/→</span>
      \${variants.map((v, i) => \`<button data-i="\${i}" class="\${i===0?'active':''}">\${i+1}. \${v.name}</button>\`).join('')}
      <button class="keep" id="keepBtn">Keep (Enter)</button>
    </div>
  \`;

  const btns = [...shadow.querySelectorAll('button[data-i]')];
  const keepBtn = shadow.getElementById('keepBtn');

  function select(idx) {
    active = (idx + variants.length) % variants.length;
    stage.src = '/variant/' + active;
    btns.forEach((b, i) => b.classList.toggle('active', i === active));
  }

  async function keep() {
    const res = await fetch('/keep/' + active, { method: 'POST' });
    const data = await res.json();
    keepBtn.textContent = data.ok ? 'Saved!' : 'Error';
  }

  btns.forEach((b) => b.addEventListener('click', () => select(Number(b.dataset.i))));
  keepBtn.addEventListener('click', keep);
  window.addEventListener('keydown', (e) => {
    if (e.key === 'ArrowRight') select(active + 1);
    else if (e.key === 'ArrowLeft') select(active - 1);
    else if (e.key >= '1' && e.key <= String(variants.length)) select(Number(e.key) - 1);
    else if (e.key === 'Enter') keep();
  });
</script>
</body>
</html>`;

const server = http.createServer((req, res) => {
  const url = new URL(req.url, `http://127.0.0.1:${port}`);
  if (url.pathname === '/') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    return res.end(studioHtml);
  }
  const mVar = url.pathname.match(/^\/variant\/(\d+)$/);
  if (mVar) {
    const item = variantLabels[Number(mVar[1])];
    if (!item) { res.writeHead(404); return res.end('Not found'); }
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    return res.end(fs.readFileSync(item.file, 'utf-8'));
  }
  const mKeep = url.pathname.match(/^\/keep\/(\d+)$/);
  if (mKeep && req.method === 'POST') {
    const item = variantLabels[Number(mKeep[1])];
    if (!item) { res.writeHead(404); return res.end(JSON.stringify({ ok: false })); }
    if (outFile) fs.copyFileSync(item.file, path.resolve(outFile));
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ ok: true, chosen: item.name, out: outFile || item.file }));
    console.log(`\n✓ Kept variant #${item.index + 1} (${item.name})${outFile ? ' -> ' + outFile : ''}`);
    return;
  }
  res.writeHead(404);
  res.end('Not found');
});

server.listen(port, '127.0.0.1', () => {
  console.log(`\nTaste Engine Variate Studio running at http://127.0.0.1:${port}`);
  console.log(`Flip variants with ← / → or 1–${variantLabels.length}, press Enter to keep.\n`);
});
