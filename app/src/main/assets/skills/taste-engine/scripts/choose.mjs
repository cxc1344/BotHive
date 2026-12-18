#!/usr/bin/env node
/**
 * Taste Engine v5.1 — Style choice (`choose.mjs`). THE AGENT chooses the style (no random dealer).
 *
 *   --catalog [--json]                    compact catalog: id · world · best_for · avoid_for · mood · axes · energy
 *   --pick <id> --confidence high --why "…"      you are sure (user named it, or exactly one style fits the subject)
 *   --sketch a.html b.html [c.html d.html] --labels "A:id,B:id,C:id"   you are NOT sure: build 2-4 FRESH one-screen sketches of
 *                                          the user's real content (one per candidate style), this renders them in a real browser
 *                                          (offline; phone + desktop) and writes taste-choice/candidates.png for the user to look at
 *   --confirm <id> --by user              the user picked from candidates.png   (--by user is required after --sketch)
 *   --confirm <id> --by user --unattended    nobody is there to ask: record the best candidate and say so in your final reply
 *   --status                               print the current choice record
 * Records live in ./taste-choice/ ; the Stop hook requires choice.json before a page may be finished, and runs style-check against it.
 */
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { ensure, launchChromium } from './ensure-browser.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.join(here, '..');
const STYLES = JSON.parse(fs.readFileSync(path.join(root, 'data/styles.json'), 'utf-8')).styles;
const args = process.argv.slice(2);
const has = (f) => args.includes(f);
const val = (f) => { const i = args.indexOf(f); return i > -1 && args[i + 1] && !args[i + 1].startsWith('--') ? args[i + 1] : null; };
const dir = path.resolve(process.env.TASTE_CHOICE_DIR || 'taste-choice');
const AX = ['polarity', 'composition', 'type', 'motion', 'material', 'palette'];
const byId = (id) => STYLES.find((s) => s.id === id);
const die = (m, c = 1) => { console.error('choose.mjs: ' + m); process.exit(c); };
const sha = (f) => crypto.createHash('sha256').update(fs.readFileSync(f)).digest('hex');
const write = (n, o) => { fs.mkdirSync(dir, { recursive: true }); fs.writeFileSync(path.join(dir, n), JSON.stringify(o, null, 2)); };
const read = (n) => { try { return JSON.parse(fs.readFileSync(path.join(dir, n), 'utf-8')); } catch { return null; } };

if (has('--catalog')) {
  const rows = STYLES.map((s) => ({ id: s.id, name: s.name, en: s.en, group: s.category, energy: s.energy, world: s.world, best_for: s.best_for, avoid_for: s.avoid_for, mood: s.mood, set_piece: s.set_piece, axes: AX.map((a) => s.fingerprint[a]).join(' / ') }));
  if (has('--json')) { console.log(JSON.stringify(rows, null, 1)); process.exit(0); }
  console.log('STYLE CATALOG — choose by FIT to the subject, audience and feel; not by what looks fanciest.\n');
  for (const r of rows) console.log(`${r.id}  [${r.name} · ${r.energy}]\n   world: ${r.world}\n   best for: ${r.best_for}\n   avoid for: ${r.avoid_for}\n   mood: ${r.mood}\n   set piece: ${r.set_piece}\n   axes: ${r.axes}\n`);
  console.log(`HOW TO DECIDE
 1. Name the subject, the audience and the feeling in one line each.
 2. If the user named a style/feel, or exactly one style's best_for clearly matches and none of its avoid_for applies → CONFIDENT:
      node choose.mjs --pick <id> --confidence high --why "<one line>"
 3. Otherwise (two or more plausible, vague brief, user asked to see options) → NOT CONFIDENT. Pick 2-4 candidates that differ by >=3 axes,
    BUILD A FRESH ONE-SCREEN SKETCH OF THE USER'S REAL CONTENT IN EACH (your own work — the user must see what YOU can make; never reuse a specimen
    or its screenshot), then:
      node choose.mjs --sketch A.html B.html C.html --labels "A:<id>,B:<id>,C:<id>"
    Show taste-choice/candidates.png to the user (SendUserFile) and ask which one. Then:
      node choose.mjs --confirm <id> --by user
 4. You may also invent a new world (see deal.mjs --invent) — record it with --pick <new-id> only after adding it to data/styles.json.`);
  process.exit(0);
}

if (has('--status')) { const c = read('choice.json'); console.log(c ? JSON.stringify(c, null, 2) : 'no choice recorded'); process.exit(c ? 0 : 1); }

if (has('--pick')) {
  const id = val('--pick'); if (!byId(id)) die(`unknown style "${id}". ids: ${STYLES.map((s) => s.id).join(', ')}`);
  if (val('--confidence') !== 'high') die('--pick records a CONFIDENT choice: pass --confidence high. If you are not sure, use --sketch then --confirm.');
  const why = val('--why'); if (!why || why.length < 8) die('--why "<one line: subject + audience + why this style fits>" is required');
  write('choice.json', { style: id, confidence: 'high', why, at: new Date().toISOString() });
  console.log(`✓ style locked: ${id} (${byId(id).name}). Next: node deal.mjs --style ${id} --brief "<request>"  → concept sentence, then build.`);
  process.exit(0);
}

if (has('--sketch')) {
  const i0 = args.indexOf('--sketch'); const files = []; for (let i = i0 + 1; i < args.length && !args[i].startsWith('--'); i++) files.push(args[i]);
  const labels = (val('--labels') || '').split(',').map((s) => s.trim()).filter(Boolean).map((s) => { const [l, id] = s.split(':'); return { l: l.trim(), id: (id || '').trim() }; });
  if (files.length < 2 || files.length > 4) die('give 2-4 sketch files');
  if (labels.length !== files.length) die('--labels "A:id,B:id,…" must have one entry per file');
  const ids = labels.map((x) => x.id); if (new Set(ids).size !== ids.length) die('candidates must be different styles');
  for (const l of labels) if (!byId(l.id)) die(`unknown style "${l.id}"`);
  for (let i = 0; i < ids.length; i++) for (let j = i + 1; j < ids.length; j++) { const d = AX.filter((a) => byId(ids[i]).fingerprint[a] !== byId(ids[j]).fingerprint[a]).length; if (d < 3) die(`${ids[i]} and ${ids[j]} differ on only ${d} axes — pick candidates the user can actually tell apart (>=3)`); }
  const problems = [];
  files.forEach((f, i) => {
    if (!fs.existsSync(f)) { problems.push(`${f}: not found`); return; }
    const st = byId(ids[i]), src = fs.readFileSync(f, 'utf-8');
    if (!/<html[\s>]/i.test(src)) problems.push(`${f}: not a full HTML page`);
    const hit = st.signatures.filter((s) => new RegExp(s.test, 'i').test(src)).length;
    if (hit < Math.ceil(st.signatures.length / 2)) problems.push(`${f}: claims ${ids[i]} but only ${hit}/${st.signatures.length} of its signatures are present — it is not really that style`);
    try { execFileSync(process.execPath, [path.join(here, 'diverge.mjs'), f, '--quiet'], { stdio: ['ignore', 'pipe', 'pipe'] }); }
    catch (e) { if (e.status === 3) problems.push(`${f}: is a copy of a specimen. Sketches must be built fresh from the user's content — the user is choosing what YOU can make, not what the library already has.`); }
  });
  if (problems.length) die('sketch rejected:\n  - ' + problems.join('\n  - '), 3);
  const pw = await ensure(); const browser = await launchChromium(pw); const shots = [];
  try {
    for (let i = 0; i < files.length; i++) {
      const out = {};
      for (const [k, w, h] of [['desktop', 1440, 900], ['phone', 390, 844]]) {
        const ctx = await browser.newContext({ viewport: { width: w, height: h }, deviceScaleFactor: 1 }); const page = await ctx.newPage();
        await page.route(/^https?:/, (r) => r.abort()); const errs = []; page.on('pageerror', (e) => errs.push(e.message));
        await page.goto(pathToFileURL(path.resolve(files[i])).href); await page.waitForTimeout(2800);
        const m = await page.evaluate(() => ({ over: document.documentElement.scrollWidth - innerWidth, text: (document.body.innerText || '').trim().length }));
        const buf = await page.screenshot(); await ctx.close();
        if (errs.length) problems.push(`${files[i]} @${w}: JS error ${errs[0]}`);
        if (m.over > 1) problems.push(`${files[i]} @${w}: horizontal overflow ${m.over}px`);
        if (m.text < 10) problems.push(`${files[i]} @${w}: page has no visible text`);
        out[k] = buf.toString('base64');
      }
      shots.push(out);
    }
    if (problems.length) die('sketch rejected (fix, re-run):\n  - ' + problems.join('\n  - '), 3);
    const cells = files.map((f, i) => `<section><h2><b>${labels[i].l}</b> ${byId(ids[i]).name} <i>${byId(ids[i]).en}</i></h2><img class="d" src="data:image/png;base64,${shots[i].desktop}"><div class="p"><img src="data:image/png;base64,${shots[i].phone}"><p>${byId(ids[i]).mood}<br><small>${byId(ids[i]).world}</small></p></div></section>`).join('');
    const cols = files.length === 4 ? 2 : files.length;
    const html = `<!doctype html><meta charset=utf-8><style>*{box-sizing:border-box;margin:0}body{width:${cols * 700 + 40}px;background:#111;color:#f1eee6;font:16px/1.4 system-ui,"PingFang SC","Noto Sans SC",sans-serif;padding:20px;display:grid;grid-template-columns:repeat(${cols},1fr);gap:20px}section{background:#1b1b1b;padding:14px}h2{font-weight:600;font-size:22px;margin-bottom:10px}h2 b{display:inline-grid;place-items:center;width:40px;height:40px;background:#f7b928;color:#000;margin-right:8px}h2 i{font-size:14px;color:#9a978f;font-style:normal;margin-left:6px}.d{width:100%;display:block}.p{display:flex;gap:14px;align-items:flex-end;margin-top:12px}.p img{width:150px;display:block;outline:1px solid #444}.p p{font-size:15px;color:#cfcbc0}.p small{color:#8d897f}</style>${cells}`;
    const bp = await browser.newPage({ viewport: { width: cols * 700 + 40, height: 800 } }); await bp.setContent(html); fs.mkdirSync(dir, { recursive: true });
    await bp.screenshot({ path: path.join(dir, 'candidates.png'), fullPage: true });
  } finally { await browser.close(); }
  write('candidates.json', { at: new Date().toISOString(), candidates: files.map((f, i) => ({ label: labels[i].l, style: ids[i], file: path.resolve(f), sha: sha(f) })) });
  try { fs.unlinkSync(path.join(dir, 'choice.json')); } catch {}
  console.log(`✓ ${files.length} fresh sketches rendered (phone + desktop, offline) → ${path.join(dir, 'candidates.png')}\nNext: LOOK at it, send it to the user (SendUserFile) and ask which one (AskUserQuestion: ${labels.map((l) => `${l.l}=${l.id}`).join(', ')}).\nThen: node choose.mjs --confirm <id> --by user`);
  process.exit(0);
}

if (has('--confirm')) {
  const id = val('--confirm'); const c = read('candidates.json');
  if (!c) die('no candidates.json — run --sketch first (or --pick if you are confident)');
  if (!c.candidates.some((x) => x.style === id)) die(`"${id}" was not one of the sketched candidates: ${c.candidates.map((x) => x.style).join(', ')}`);
  if (c.candidates.some((x) => !fs.existsSync(x.file) || sha(x.file) !== x.sha)) die('a candidate was changed or moved; regenerate the candidate board before asking for a choice');
  const by = val('--by'); if (by !== 'user') die('--by user is required: after sketching, the USER picks. (If nobody can be asked, add --unattended and state the assumption in your final reply.)');
  write('choice.json', { style: id, confidence: 'low', confirmed_by: has('--unattended') ? 'unattended' : 'user', candidates: c.candidates.map((x) => x.style), at: new Date().toISOString() });
  console.log(`✓ style confirmed: ${id}. Next: node deal.mjs --style ${id} --brief "<request>" → concept sentence, then build the full page.`); process.exit(0);
}
die('usage: choose.mjs --catalog | --pick <id> --confidence high --why "…" | --sketch a.html b.html [..] --labels "A:id,B:id" | --confirm <id> --by user | --status');
