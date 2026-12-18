#!/usr/bin/env node
/**
 * Taste Engine v5 — Real-Browser Visual QA Gate (`qa.mjs`)
 *
 * Opens a page in real Chromium at several viewports, walks the WHOLE page (vertical scroll, or
 * ArrowRight for horizontal "film" pages), and reports what a static linter cannot see:
 *   ERROR  horizontal overflow · text-on-text overlap · JS exceptions · broken <img> · missing viewport meta · reduced-motion loops
 *   WARN   clipped text · console errors · failed non-font requests
 *   INFO   tap targets < 32px (mobile) · blocked font CDN requests
 *
 * Usage:
 *   node qa.mjs <file.html | http(s)://url> [--out ./taste-qa] [--viewports 360x800,390x844,768x1024,1440x900]
 *                [--wait 1600] [--steps 14] [--press ArrowRight] [--json] [--no-shots] [--online] [--no-install] [--proof contract.json]
 *   Local files are rendered OFFLINE by default (all http(s) requests aborted) — the page must look right on blocked/slow networks.
 *   node qa.mjs --check          # verifies Playwright + Chromium are available
 *
 * Opt a deliberate overlap out with `data-qa-ignore` on the element (or any ancestor).
 * Needs `playwright` (or `playwright-core`) resolvable from Node; no other dependencies.
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { REQUIRED_VIEWPORTS, readProof, runProof } from './qa-contract.mjs';

const argv = process.argv.slice(2);
const VALUE_FLAGS = new Set(['--out', '--viewports', '--wait', '--steps', '--press', '--proof']);
const opts = {}; let target = null;
for (let i = 0; i < argv.length; i++) {
  const a = argv[i];
  if (a.startsWith('--')) { if (VALUE_FLAGS.has(a)) {
      if (!argv[i + 1] || argv[i + 1].startsWith('--')) { console.error(a + ' requires a value'); process.exit(2); }
      opts[a] = argv[++i];
    } else opts[a] = true; }
  else if (!target) target = a;
}

import { resolvePlaywright, ensure, launchChromium } from './ensure-browser.mjs';
const loadPlaywright = resolvePlaywright;
const getPlaywright = () => opts['--no-install'] ? Promise.resolve(loadPlaywright()) : ensure();

async function launch(pw) {
  try { return await launchChromium(pw, { args: ['--enable-unsafe-swiftshader', '--enable-webgl', '--ignore-gpu-blocklist'] }); }
  catch { return await launchChromium(pw); }
}

if (opts['--check']) {
  let pw; try { pw = await getPlaywright(); if (!pw) throw new Error('Playwright unavailable; --no-install forbids dependency downloads'); } catch (e) { console.error('qa.mjs: ' + e.message); process.exit(1); }
  try { const b = await launch(pw); const v = b.version(); await b.close(); console.log(`Taste QA: OK (Chromium ${v}).`); process.exit(0); }
  catch (e) { console.error('qa.mjs: Playwright found but Chromium failed to launch: ' + e.message.split('\n')[0] + '\n  Run `npx playwright install chromium`.'); process.exit(1); }
}

if (!target) { console.error('Usage: node qa.mjs <file.html|url> [--viewports 360x800,390x844,768x1024,1440x900] [--out dir] [--json]'); process.exit(1); }

const url = /^https?:\/\//i.test(target) || target.startsWith('file://') ? target : pathToFileURL(path.resolve(target)).href;
if (url.startsWith('file://') && !fs.existsSync(new URL(url))) { console.error('File not found: ' + target); process.exit(1); }
const viewports = (opts['--viewports'] || REQUIRED_VIEWPORTS.join(',')).split(',').map((s) => { const [w, h] = s.trim().toLowerCase().split('x').map(Number); return { w, h }; });
if (!viewports.length || viewports.some(v => !Number.isInteger(v.w) || !Number.isInteger(v.h) || v.w < 1 || v.h < 1 || v.w > 4096 || v.h > 4096)) {
  console.error('Provide viewport sizes such as 390x844,1440x900');
  process.exit(1);
}
const outDir = path.resolve(opts['--out'] || './taste-qa');
const settle = Number(opts['--wait'] || 1600);
const maxSteps = Number(opts['--steps'] || 14);
const pressKey = opts['--press'] || 'ArrowRight';
const shots = !opts['--no-shots'];
const defaultProof = url.startsWith('file://') ? fileURLToPath(url) + '.taste-proof.json' : null;
const proofFile = opts['--proof'] || (defaultProof && fs.existsSync(defaultProof) ? defaultProof : null);
let proof = null;
try { if (proofFile) proof = readProof(proofFile); }
catch (error) { console.error('qa.mjs: invalid interaction proof: ' + error.message); process.exit(2); }
const proofResults = [], reducedMotionChecked = [], screenshotViewports = [];
const viewportSizes = viewports.map((v) => v.w + 'x' + v.h);
if (shots) fs.mkdirSync(outDir, { recursive: true });

let pw; try { pw = await getPlaywright(); if (!pw) throw new Error('Playwright unavailable; --no-install forbids dependency downloads'); } catch (e) { console.error('qa.mjs: ' + e.message); process.exit(2); }

/* ───────────── in-page analysis (self-contained: serialised into the page) ───────────── */
function analyzeInPage({ mobile }) {
  const vw = innerWidth, vh = innerHeight;
  const res = { overflow: null, overlaps: [], clipped: [], tiny: [], brokenImgs: [], meta: !!document.querySelector('meta[name=viewport]') };
  const desc = (el) => { let s = el.tagName.toLowerCase(); if (el.id) s += '#' + el.id; else if (el.classList && el.classList.length) s += '.' + [...el.classList].slice(0, 2).join('.'); return s; };
  const skip = (el) => !!el.closest('[data-qa-ignore],[aria-hidden="true"],script,style,noscript,canvas,defs,symbol');
  const shown = (el) => { for (let e = el; e && e !== document.documentElement; e = e.parentElement) { const cs = getComputedStyle(e); if (cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity) < 0.05) return false; } return true; };

  // 1 ─ horizontal overflow
  const sw = document.documentElement.scrollWidth;
  if (sw > vw + 1) {
    const bad = [];
    for (const el of document.body.querySelectorAll('*')) {
      const r = el.getBoundingClientRect(); if (r.width === 0 || r.right <= vw + 1) continue;
      if (!shown(el)) continue;
      let clipped = false;
      for (let p = el.parentElement; p && p !== document.documentElement; p = p.parentElement) {
        const cs = getComputedStyle(p);
        if (/(hidden|clip|auto|scroll)/.test(cs.overflowX) && p.getBoundingClientRect().right <= vw + 1) { clipped = true; break; }
      }
      if (!clipped) bad.push({ el: desc(el), right: Math.round(r.right) });
    }
    bad.sort((a, b) => b.right - a.right);
    res.overflow = { scrollWidth: sw, innerWidth: vw, culprits: bad.slice(0, 5) };
  }

  // 2 ─ text-on-text overlap (visible, hit-tested)
  // Walk the paint stack top→down at the text's centre: reaching the element itself = visible; meeting an
  // opaque box / image / canvas first = covered. Transparent wrappers (and other text) do not hide it.
  const opaque = (e) => {
    if (/^(IMG|VIDEO|CANVAS)$/.test(e.tagName)) return true;
    const cs = getComputedStyle(e); if (cs.backgroundImage !== 'none') return true;
    if ((cs.backdropFilter && cs.backdropFilter !== 'none') || (cs.webkitBackdropFilter && cs.webkitBackdropFilter !== 'none')) return true;   // frosted glass blurs what is behind it
    const m = cs.backgroundColor.match(/rgba?\(([^)]+)\)/); if (!m) return false;
    const p = m[1].split(/[ ,\/]+/).filter(Boolean); const a = p.length > 3 ? parseFloat(p[3]) : 1; return a >= 0.6;
  };
  const reachable = (el, x, y) => {
    for (const e of document.elementsFromPoint(x, y)) {
      if (e === el || el.contains(e)) return true;
      if (e === document.documentElement || e === document.body) return false;
      if (!e.contains(el) && opaque(e)) return false;     // an ancestor's own background sits BEHIND its text, so it never covers it
    }
    return false;
  };
  const st = document.createElement('style'); st.textContent = '*{pointer-events:auto!important}'; document.head.appendChild(st);
  const items = []; const tw = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT); let n;
  while ((n = tw.nextNode())) {
    const t = n.nodeValue.trim(); if (!t) continue;
    const el = n.parentElement; if (!el || skip(el) || !shown(el)) continue;
    const rg = document.createRange(); rg.selectNodeContents(n);
    for (const rc of rg.getClientRects()) {
      if (rc.width < 3 || rc.height < 3) continue;
      const pad = rc.height * 0.18;                       // glyph core, so tight display leading is not a false positive
      let x1 = Math.max(0, rc.left), x2 = Math.min(vw, rc.right), y1 = Math.max(0, rc.top + pad), y2 = Math.min(vh, rc.bottom - pad);
      for (let p = el; p && p !== document.documentElement; p = p.parentElement) {   // text hidden by an ancestor's overflow clip is not visible
        const pc = getComputedStyle(p);
        if (pc.overflowX !== 'visible' || pc.overflowY !== 'visible') { const pr = p.getBoundingClientRect(); x1 = Math.max(x1, pr.left); x2 = Math.min(x2, pr.right); y1 = Math.max(y1, pr.top); y2 = Math.min(y2, pr.bottom); }
      }
      if (x2 - x1 < 3 || y2 - y1 < 3) continue;
      if (!reachable(el, (x1 + x2) / 2, (y1 + y2) / 2)) continue;        // covered by an opaque layer / clipped away → not visible
      items.push({ el, t: t.slice(0, 22), x1, y1, x2, y2 });
    }
  }
  st.remove();
  const seen = new Set();
  for (let i = 0; i < items.length; i++) for (let j = i + 1; j < items.length; j++) {
    const a = items[i], b = items[j]; if (a.el === b.el) continue;
    const ox = Math.min(a.x2, b.x2) - Math.max(a.x1, b.x1), oy = Math.min(a.y2, b.y2) - Math.max(a.y1, b.y1);
    if (ox <= 2 || oy <= 2) continue;
    const area = ox * oy, minA = Math.min((a.x2 - a.x1) * (a.y2 - a.y1), (b.x2 - b.x1) * (b.y2 - b.y1));
    if (area < Math.max(30, minA * 0.25)) continue;
    const key = desc(a.el) + '|' + desc(b.el) + '|' + a.t + '|' + b.t; if (seen.has(key)) continue; seen.add(key);
    res.overlaps.push({ a: `${desc(a.el)} “${a.t}”`, b: `${desc(b.el)} “${b.t}”`, at: [Math.round(Math.max(a.x1, b.x1)), Math.round(Math.max(a.y1, b.y1))] });
    if (res.overlaps.length >= 8) break;
  }

  // 3 ─ clipped text
  for (const el of document.body.querySelectorAll('*')) {
    if (res.clipped.length >= 6) break;
    if (skip(el) || !shown(el)) continue;
    const cs = getComputedStyle(el);
    if (!/(hidden|clip)/.test(cs.overflowX) || cs.textOverflow === 'ellipsis') continue;   // overflow:auto/scroll is deliberate scrolling, not clipping
    if (el.scrollWidth > el.clientWidth + 2 && [...el.childNodes].some((c) => c.nodeType === 3 && c.nodeValue.trim())) {
      const r = el.getBoundingClientRect(); if (r.right < 0 || r.left > vw || r.bottom < 0 || r.top > vh) continue;
      res.clipped.push({ el: desc(el), text: el.textContent.trim().slice(0, 28) });
    }
  }

  // 4 ─ tap targets (mobile)
  if (mobile) {
    for (const el of document.querySelectorAll('button,a[href],[role=button],input,select,textarea,summary')) {
      if (res.tiny.length >= 6) break;
      if (skip(el) || !shown(el)) continue;
      const cs = getComputedStyle(el); if (cs.display === 'inline') continue;
      const r = el.getBoundingClientRect(); if (r.bottom < 0 || r.top > vh || r.right < 0 || r.left > vw) continue;
      if (r.width < 32 || r.height < 32) res.tiny.push({ el: desc(el), size: `${Math.round(r.width)}×${Math.round(r.height)}` });
    }
  }

  // 5 ─ broken images
  for (const im of document.images) if (im.complete && im.naturalWidth === 0 && im.getAttribute('src')) res.brokenImgs.push(im.getAttribute('src').slice(0, 60));
  return res;
}

/* ───────────── run ───────────── */
const findings = []; const seenKey = new Set(); const files = [];
const add = (f) => { const k = `${f.severity}|${f.vp}|${f.id}|${f.detail}`; if (seenKey.has(k)) return; seenKey.add(k); findings.push(f); };
const FONT_HOST = /fonts\.(googleapis|gstatic)\.com|use\.typekit|fonts\.bunny|cdn\.jsdelivr.*font/i;
let browser;
try { browser = await launch(pw); }
catch (e) { console.error('qa.mjs: browser unavailable: ' + e.message.split('\n')[0]); process.exit(2); }
const testProof = async (page, size, motion) => {
  if (!proof) return;
  const snap = shots ? async () => {
    const file = path.join(outDir, size + '-proof-' + motion + '.png');
    await page.screenshot({ path: file, timeout: 5000 });
    files.push(file);
    return file;
  } : null;
  const result = await runProof(page, proof, size, motion, snap);
  proofResults.push(result);
  if (!result.ok) add({ severity: 'ERROR', id: 'interaction-proof-failed', vp: size,
    detail: motion + ' · ' + proof.label + ' · ' + result.error });
};

for (const vp of viewports) {
  const mobile = vp.w <= 480;
  const ctx = await browser.newContext({ viewport: { width: vp.w, height: vp.h }, deviceScaleFactor: 1, isMobile: mobile, hasTouch: mobile });
  const size = vp.w + 'x' + vp.h;
  const page = await ctx.newPage(); const tag = `${vp.w}×${vp.h}`;
  if (!opts['--online'] && url.startsWith('file:')) await page.route(/^(?!file:|data:|blob:|about:)/, (r) => r.abort());
  page.on('pageerror', (e) => add({ severity: 'ERROR', id: 'js-exception', vp: tag, detail: e.message.split('\n')[0] }));
  page.on('console', (m) => { if (m.type() === 'error' && !/Failed to load resource/.test(m.text())) add({ severity: 'WARN', id: 'console-error', vp: tag, detail: m.text().slice(0, 140) }); });
  page.on('requestfailed', (r) => { const u = r.url(); if (/^(data|blob|file):/.test(u)) return; if (FONT_HOST.test(u)) add({ severity: 'ERROR', id: 'remote-font-dependency', vp: tag, detail: 'page loads fonts from ' + new URL(u).host + ' — a blocked/slow network leaves the page blank. Use bundled fonts: node scripts/fonts.mjs --install <dir>' }); else if (opts['--online']) add({ severity: 'WARN', id: 'request-failed', vp: tag, detail: u.slice(0, 120) }); else add({ severity: 'WARN', id: 'remote-dependency', vp: tag, detail: new URL(u).host + ' (blocked in offline QA — page must not need it to look right)' }); });
  try { await page.goto(url, { waitUntil: 'load', timeout: 30000 }); } catch (e) { add({ severity: 'ERROR', id: 'load-failed', vp: tag, detail: e.message.split('\n')[0] }); await ctx.close(); continue; }
  await page.evaluate(() => Promise.race([document.fonts && document.fonts.ready, new Promise((r) => setTimeout(r, 3000))])).catch(() => {});
  await page.waitForTimeout(settle);
  { const probe = await page.screenshot({ type: 'png' }); const txt = await page.evaluate(() => { let n = 0; const w = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT); let node; const r = document.createRange();
      while ((node = w.nextNode())) { const s = node.textContent.trim(); if (!s) continue; const el = node.parentElement; const cs = el && getComputedStyle(el); if (!cs || cs.visibility === 'hidden' || +cs.opacity < .05 || /^(SCRIPT|STYLE|NOSCRIPT)$/.test(el.tagName)) continue; r.selectNodeContents(node); const b = r.getBoundingClientRect(); if (b.width < 2 || b.height < 2 || b.bottom < 0 || b.top > innerHeight || b.right < 0 || b.left > innerWidth) continue; const hit = document.elementFromPoint(Math.min(innerWidth - 1, Math.max(0, b.left + b.width / 2)), Math.min(innerHeight - 1, Math.max(0, b.top + b.height / 2))); if (hit && (el.contains(hit) || hit.contains(el))) n += s.replace(/[\u3040-\u30ff\u3400-\u9fff\uac00-\ud7af]/g,'xx').length; } return n; }); if (probe.length < 7000 || txt < 30) add({ severity: 'ERROR', id: 'blank-page', vp: tag, detail: `first viewport looks empty (png ${probe.length}B, ${txt} visible text units) — content hidden by animation/JS/fonts?` }); }

  const controls = await page.locator('button, a[href], [role="button"], input:not([type=hidden]), textarea, select, [role="slider"]').all();
  for (const control of controls) {
    if (!(await control.isVisible())) continue;
    const label = await control.ariaSnapshot({ timeout: 1500 }).catch(() => '');
    if (!label && !await control.evaluate(el => el.closest('[aria-hidden="true"],[inert]') !== null)) {
      add({severity: 'WARN', id: 'control-name-unverified', vp: tag, detail: 'Inspect ' + await control.evaluate(el => el.outerHTML.slice(0, 90))});
    }
    if (/^- (?:button|link|slider|textbox|combobox|searchbox|checkbox|radio|spinbutton)(?:$|[: ](?!"))/.test(label)) {
      const detail = await control.evaluate(el => el.outerHTML.slice(0, 110));
      add({severity: 'ERROR', id: 'unnamed-control', vp: tag, detail});
    }
  }
  const missing = await page.evaluate(() => Array.from(document.fonts).filter(font => font.status === 'error').map(font => font.family + ' ' + font.weight));
  for (const family of missing) add({ severity: 'ERROR', id: 'font-load-failed', vp: tag, detail: family });
  const metrics = await page.evaluate(() => ({ sh: document.documentElement.scrollHeight, vh: innerHeight, ov: getComputedStyle(document.documentElement).overflow + ' ' + getComputedStyle(document.body).overflow }));
  const vertical = metrics.sh > metrics.vh + 3;
  const film = !vertical && /hidden/.test(metrics.ov);

  const checkpoint = async (label) => {
    const r = await page.evaluate(analyzeInPage, { mobile });
    if (!r.meta) add({ severity: 'ERROR', id: 'viewport-meta-missing', vp: tag, detail: 'No <meta name="viewport"> — mobile browsers will render a zoomed-out desktop page.' });
    if (r.overflow) add({ severity: 'ERROR', id: 'horizontal-overflow', vp: tag, detail: `scrollWidth ${r.overflow.scrollWidth} > ${r.overflow.innerWidth}; culprits: ${r.overflow.culprits.map((c) => `${c.el}→${c.right}px`).join(', ')}` });
    for (const o of r.overlaps) add({ severity: 'ERROR', id: 'text-overlap', vp: tag, detail: `${o.a}  ⟷  ${o.b}  @ (${o.at.join(',')}) [${label}]` });
    for (const c of r.clipped) add({ severity: 'WARN', id: 'clipped-text', vp: tag, detail: `${c.el} “${c.text}”` });
    for (const t of r.tiny) add({ severity: 'INFO', id: 'small-tap-target', vp: tag, detail: `${t.el} ${t.size}` });
    for (const s of r.brokenImgs) add({ severity: 'ERROR', id: 'broken-image', vp: tag, detail: s });
  };
  const snap = async (name) => { if (!shots) return null; const f = path.join(outDir, `${vp.w}x${vp.h}-${name}.png`); const buf = await page.screenshot({ path: f }); files.push(f); if (!screenshotViewports.includes(size)) screenshotViewports.push(size); return buf; };

  if (vertical) {
    const stepPx = Math.round(metrics.vh * 0.85); let i = 0;
    for (let y = 0; y < metrics.sh - metrics.vh + stepPx && i < maxSteps; y += stepPx, i++) {
      await page.evaluate((yy) => window.scrollTo(0, yy), y); await page.waitForTimeout(i === 0 ? 100 : 900);
      await checkpoint(`scroll ${y}px`); await snap(String(i).padStart(2, '0'));
    }
  } else if (film) {
    let prev = null;
    await checkpoint('frame 0'); prev = await snap('00');
    for (let i = 1; i <= maxSteps; i++) {
      await page.keyboard.press(pressKey); await page.waitForTimeout(1500);
      await checkpoint(`${pressKey} ×${i}`); const buf = await snap(String(i).padStart(2, '0'));
      if (buf && prev && Buffer.compare(buf, prev) === 0) break; prev = buf;
    }
  } else { await checkpoint('single screen'); await snap('00'); }
  if (proof) {
    // Fresh state: traversal may have scrolled, focused or advanced a horizontal film.
    try {
      await page.reload({ waitUntil: 'load', timeout: 30000 });
      await testProof(page, size, 'normal');
    } catch (error) { add({ severity: 'ERROR', id: 'proof-reload-failed', vp: size, detail: error.message.slice(0, 140) }); }
  }
  await ctx.close();
}

// Reduced motion must work at every viewport, not just the phone.
for (const vp of viewports) {
  const size = vp.w + 'x' + vp.h; const ctx = await browser.newContext({ viewport: { width: vp.w, height: vp.h }, reducedMotion: 'reduce', isMobile: vp.w <= 480, hasTouch: vp.w <= 480 });
  const page = await ctx.newPage();
  if (!opts['--online'] && url.startsWith('file:')) await page.route(/^https?:/, route => route.abort());
  try {
    await page.goto(url, { waitUntil: 'load', timeout: 30000 }); await page.waitForTimeout(settle);
    const loops = await page.evaluate(() => document.getAnimations().filter((a) => a.playState === 'running' && a.effect && a.effect.getComputedTiming().iterations === Infinity).map((a) => (a.animationName || a.constructor.name)));
    if (loops.length) add({ severity: 'ERROR', id: 'reduced-motion-ignored', vp: size, detail: `${loops.length} infinite animation(s) still running: ${[...new Set(loops)].slice(0, 4).join(', ')}` });
    reducedMotionChecked.push(size); await testProof(page, size, 'reduce');
  } catch (error) { add({ severity: 'ERROR', id: 'reduced-check-failed', vp: size, detail: error.message.slice(0, 140) }); }
  await ctx.close();
}
await browser.close();

/* ───────────── report ───────────── */
const order = { ERROR: 0, WARN: 1, INFO: 2 };
findings.sort((a, b) => order[a.severity] - order[b.severity]);
const errors = findings.filter((f) => f.severity === 'ERROR').length, warns = findings.filter((f) => f.severity === 'WARN').length;
if (opts['--json']) {
  console.log(JSON.stringify({ url, viewports: viewportSizes, reducedMotionChecked, errors, warnings: warns, findings, screenshots: files, proof: proof ? proofResults : null }, null, 2));
} else {
  console.log(`\nTaste QA — ${viewports.map((v) => `${v.w}×${v.h}`).join(' · ')} — ${files.length} screenshot(s)${shots ? ' → ' + outDir : ''}`);
  console.log(`  ${errors} error(s) · ${warns} warning(s) · ${findings.length - errors - warns} info\n`);
  for (const f of findings) console.log(`  [${f.severity}] ${f.vp.padEnd(9)} ${f.id}: ${f.detail}`);
  for (const p of proofResults) console.log('  [' + (p.ok ? 'PASS' : 'FAIL') + '] ' + p.viewport + ' ' + p.motion + ' · ' + p.label + ' · ' + p.expect.selector + ' ⇒ ' + JSON.stringify(p.observed) + (p.screenshot ? ' · ' + p.screenshot : ''));
  if (!findings.length) console.log('  Clean pass: no overflow, no overlap, no console errors.');
  if (files.length) console.log('\n  LOOK at the screenshots before reporting done — this gate finds geometry bugs, not ugliness.');
}
/* proof-of-preview stamp (the Stop hook requires it for every page) + side-by-side board */
try {
  if (url.startsWith('file://')) {
    const fp = fileURLToPath(url); const crypto = await import('node:crypto');
    const sha = crypto.createHash('sha256').update(fs.readFileSync(fp)).digest('hex');
    const stamp = { schema: 2, file: path.resolve(fp), sha, viewports: viewports.map((v) => v.w),
      viewportSizes, reducedMotionChecked, screenshotViewports, shots: files.length > 0, errors, warnings: warns,
      proof: proof ? { file: path.resolve(proofFile), sha: proof.sha, results: proofResults } : null, at: new Date().toISOString() };
    for (const dir of new Set([outDir, path.resolve('./taste-qa')])) {
      fs.mkdirSync(dir, { recursive: true }); const sf = path.join(dir, 'qa-stamp.json'); let all = {};
      try { all = JSON.parse(fs.readFileSync(sf, 'utf-8')); } catch {}
      all[stamp.file] = stamp; fs.writeFileSync(sf, JSON.stringify(all, null, 1));
    }
  }
  if (files.length) {
    const rel = (f) => path.relative(outDir, f);
    const phone = files.filter((f) => /\/(\d+)x/.test(f) && Number(path.basename(f).split('x')[0]) <= 480), desk = files.filter((f) => !phone.includes(f));
    const col = (t, fs_) => `<section><h2>${t}</h2><div>${fs_.map((f) => `<img loading="lazy" src="${rel(f)}" alt="${path.basename(f)}">`).join('')}</div></section>`;
    fs.writeFileSync(path.join(outDir, 'board.html'), `<!doctype html><meta charset="utf-8"><title>QA board</title><style>body{margin:0;padding:20px;background:#111;color:#eee;font:14px system-ui}h2{font-weight:500}section>div{display:flex;gap:12px;overflow:auto;align-items:flex-start}img{height:70vh;border-radius:8px;box-shadow:0 0 0 1px #444}</style>${col('Mobile', phone)}${col('Desktop', desk)}`);
  }
} catch {}
process.exit(errors > 0 ? 1 : 0);
