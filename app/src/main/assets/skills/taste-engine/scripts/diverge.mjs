#!/usr/bin/env node
/**
 * Taste Engine v5 — Divergence gate (`diverge.mjs`)
 * Fails a page that is a re-skin of a specimen: same skeleton, same selectors, same copy, just new words/colours.
 *   node diverge.mjs <page.html> [--against <id,id>] [--json] [--quiet]   exit 0 ok · 3 derivative
 *   node diverge.mjs --self-test
 * Four independent measures (all 0..1, higher = more alike):
 *   structure  tag-path 3-grams of the DOM            (same layout skeleton)
 *   selectors  (selector, property) pairs of the CSS   (same stylesheet architecture, values ignored → recolouring doesn't hide it)
 *   names      class/id tokens                         (same vocabulary)
 *   copy       visible-text character 5-shingles       (same words)
 * Verdict: DERIVATIVE when selectors ≥ .42, or structure ≥ .55 && names ≥ .35, or copy ≥ .25, or the mean of the three layout
 * measures ≥ .40. Tune with TASTE_DIVERGE_MAX=<0..1> (applies to the layout mean).
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
const root = path.join(path.dirname(fileURLToPath(import.meta.url)), '..');
const args = process.argv.slice(2);
const flag = (f) => args.includes(f);
const val = (f) => { const i = args.indexOf(f); return i > -1 ? args[i + 1] : null; };

const jac = (a, b) => { if (!a.size || !b.size) return 0; let i = 0; for (const x of a) if (b.has(x)) i++; return i / (a.size + b.size - i); };
const strip = (h) => h.replace(/<!--[\s\S]*?-->/g, '');
function features(html) {
  html = strip(html);
  const css = [...html.matchAll(/<style[^>]*>([\s\S]*?)<\/style>/gi)].map((m) => m[1]).join('\n').replace(/\/\*[\s\S]*?\*\//g, '');
  const body = (html.match(/<body[^>]*>([\s\S]*)<\/body>/i) || [, html])[1].replace(/<script[\s\S]*?<\/script>/gi, '').replace(/<style[\s\S]*?<\/style>/gi, '').replace(/<svg[\s\S]*?<\/svg>/gi, '<svg/>');
  // structure: tag paths
  const stack = [], paths = []; const VOID = /^(meta|link|br|hr|img|input|source|path|circle|rect|line|use)$/;
  for (const m of body.matchAll(/<(\/?)([a-z][a-z0-9-]*)[^>]*?(\/?)>/gi)) {
    const [, close, tag, self] = m; const t = tag.toLowerCase();
    if (close) { const i = stack.lastIndexOf(t); if (i > -1) stack.length = i; } else { paths.push(stack.slice(-2).concat(t).join('>')); if (!self && !VOID.test(t)) stack.push(t); }
  }
  const structure = new Set(); for (let i = 0; i + 2 < paths.length; i++) structure.add(paths.slice(i, i + 3).join('|'));
  // names
  const names = new Set(); for (const m of body.matchAll(/\b(?:class|id)="([^"]+)"/g)) m[1].split(/\s+/).forEach((n) => n && names.add(n.toLowerCase()));
  // selectors×properties (values dropped); @media bodies flattened
  const sp = new Set(); const flat = css.replace(/@media[^{]*\{/g, '').replace(/@keyframes[^{]*\{[\s\S]*?\}\s*\}/g, '').replace(/@font-face\s*\{[^}]*\}/g, '');
  for (const m of flat.matchAll(/([^{}]+)\{([^{}]*)\}/g)) {
    const sels = m[1].split(',').map((s) => s.trim().replace(/\s+/g, ' ').toLowerCase()).filter(Boolean);
    const props = [...m[2].matchAll(/([a-z-]+)\s*:/gi)].map((p) => p[1].toLowerCase()).filter((p) => !p.startsWith('--'));
    for (const s of sels) for (const p of props) sp.add(s + '{' + p);
  }
  // copy
  const text = body.replace(/<[^>]+>/g, ' ').replace(/&[a-z#0-9]+;/gi, ' ').replace(/\s+/g, '').toLowerCase();
  const copy = new Set(); for (let i = 0; i + 5 <= text.length; i++) copy.add(text.slice(i, i + 5));
  return { structure, names, sp, copy };
}
const STYLES = JSON.parse(fs.readFileSync(path.join(root, 'data/styles.json'), 'utf-8')).styles;
const REFS = [...STYLES.map((s) => ({ id: s.id, file: path.join(root, s.specimen) }))].filter((r) => fs.existsSync(r.file));
function compare(a, b) {
  const m = { structure: jac(a.structure, b.structure), selectors: jac(a.sp, b.sp), names: jac(a.names, b.names), copy: jac(a.copy, b.copy) };
  m.layout = (m.structure + m.selectors + m.names) / 3;
  const MAX = Number(process.env.TASTE_DIVERGE_MAX || .40);
  m.derivative = m.selectors >= .42 || (m.structure >= .55 && m.names >= .35) || m.copy >= .25 || m.layout >= MAX;
  return m;
}
const r2 = (x) => Math.round(x * 100) / 100;

if (flag('--self-test')) {
  const fx = (r) => features(fs.readFileSync(r.file, 'utf-8'));
  const F = REFS.map((r) => ({ r, f: fx(r) })); let bad = 0;
  for (const x of F) { const self = compare(x.f, x.f); if (!self.derivative) { bad++; console.error('self-compare not flagged', x.r.id); } }
  for (const x of F) for (const y of F) if (x.r.id < y.r.id) { const m = compare(x.f, y.f); if (m.derivative) { bad++; console.error(`distinct specimens flagged as derivative: ${x.r.id} ~ ${y.r.id}`, JSON.stringify(m)); } }
  // a re-skin: same file, new copy + colours + fonts, identical skeleton → MUST be caught
  const src = fs.readFileSync(REFS[0].file, 'utf-8');
  const reskin = src.replace(/#[0-9a-fA-F]{6}\b/g, '#336699').replace(/>([^<>{}]{4,})</g, (_, t) => '>' + 'x'.repeat(0) + t.split('').reverse().join('') + '<').replace(/font-family:[^;}]+/g, 'font-family:serif');
  if (!compare(features(reskin), F[0].f).derivative) { bad++; console.error('re-skin of', REFS[0].id, 'was NOT caught'); }
  if (bad) process.exit(1);
  console.log(`diverge self-test: OK (${REFS.length} references; re-skin caught; no distinct pair flagged).`); process.exit(0);
}

const file = args.find((a) => !a.startsWith('--') && a !== val('--against'));
if (!file) { console.error('usage: diverge.mjs <page.html> [--against id,id] [--json] [--quiet] | --self-test'); process.exit(2); }
const mine = features(fs.readFileSync(file, 'utf-8'));
const only = (val('--against') || '').split(',').filter(Boolean);
const rows = REFS.filter((r) => path.resolve(r.file) !== path.resolve(file) && (!only.length || only.includes(r.id))).map((r) => ({ id: r.id, ...compare(mine, features(fs.readFileSync(r.file, 'utf-8'))) })).sort((a, b) => b.layout - a.layout);
const bad = rows.filter((r) => r.derivative);
if (flag('--json')) console.log(JSON.stringify({ derivative: bad.length > 0, rows }, null, 1));
else if (!flag('--quiet') || bad.length) {
  for (const r of rows.slice(0, 3)) console.log(`${r.derivative ? '✗' : '✓'} vs ${r.id.padEnd(22)} structure ${r2(r.structure)}  selectors ${r2(r.selectors)}  names ${r2(r.names)}  copy ${r2(r.copy)}`);
}
if (bad.length) {
  console.error(`\nDERIVATIVE of ${bad.map((b) => b.id).join(', ')} — this is the specimen with different words/colours.\nDo not edit it: start over from a one-line concept (see references/15-originality.md). Invent a new skeleton, new class vocabulary, new set piece, new copy.`);
  process.exit(3);
}
if (!flag('--quiet')) console.log('\nDivergence OK: structure, stylesheet and copy are your own.');
