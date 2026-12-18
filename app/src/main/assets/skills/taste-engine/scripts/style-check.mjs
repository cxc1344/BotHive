#!/usr/bin/env node
/**
 * Taste Engine v5 — Style conformance (`style-check.mjs`)
 * A style is only "applied" if its structural signatures are present in the output.
 *   node style-check.mjs <page.html> --style <id>     check one page against one style
 *   node style-check.mjs --self                       every specimen must pass its own style, and must NOT read as another style
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
const root = path.join(path.dirname(fileURLToPath(import.meta.url)), '..');
const STYLES = JSON.parse(fs.readFileSync(path.join(root, 'data/styles.json'), 'utf-8')).styles;
const run = (st, src) => st.signatures.map((s) => ({ ...s, ok: new RegExp(s.test, 'i').test(src) }));
const args = process.argv.slice(2);
const flag = (f) => { const i = args.indexOf(f); return i > -1 ? args[i + 1] : null; };

if (args.includes('--self')) {
  let bad = 0;
  for (const st of STYLES) {
    const src = fs.readFileSync(path.join(root, st.specimen), 'utf-8');
    const res = run(st, src), miss = res.filter((r) => !r.ok);
    if (miss.length) { bad++; console.error(`✗ ${st.id}: missing ${miss.map((m) => m.id).join(', ')}`); }
    // cross-read: another style's signature set must not be fully satisfied
    for (const other of STYLES) if (other.id !== st.id && run(other, src).every((r) => r.ok)) { bad++; console.error(`✗ ${st.id} specimen also satisfies every signature of ${other.id} — styles are not distinct`); }
    if (!miss.length) console.log(`✓ ${st.id} (${res.length} signatures)`);
  }
  // fingerprint distance: any two styles must differ on >=3 of 6 axes
  const axes = ['polarity', 'composition', 'type', 'motion', 'material', 'palette'];
  for (let i = 0; i < STYLES.length; i++) for (let j = i + 1; j < STYLES.length; j++) {
    const d = axes.filter((a) => STYLES[i].fingerprint[a] !== STYLES[j].fingerprint[a]).length;
    if (d < 3) { bad++; console.error(`✗ ${STYLES[i].id} ~ ${STYLES[j].id}: only ${d} differing axes`); }
  }
  if (bad) process.exit(1);
  console.log(`style-check --self: OK (${STYLES.length} styles)`); process.exit(0);
}
const file = args.find((a) => !a.startsWith('--') && a !== flag('--style'));
const id = flag('--style');
const st = STYLES.find((s) => s.id === id);
if (!file || !st) { console.error('usage: style-check.mjs <page.html> --style <id>\nstyles: ' + STYLES.map((s) => s.id).join(', ')); process.exit(2); }
const src = fs.readFileSync(file, 'utf-8');
const res = run(st, src);
for (const r of res) console.log(`${r.ok ? '✓' : '✗'} ${r.label}`);
const lookalike = STYLES.filter((o) => o.id !== st.id && run(o, src).every((r) => r.ok)).map((o) => o.id);
if (lookalike.length) console.log('! also satisfies:', lookalike.join(', '));
const miss = res.filter((r) => !r.ok);
if (miss.length) { console.error(`\nStyle "${st.id}" NOT applied: add ${miss.map((m) => m.label).join(' / ')}. Read the specimen: ${st.specimen}`); process.exit(1); }
console.log(`\nStyle "${st.id}": conformant.`);
