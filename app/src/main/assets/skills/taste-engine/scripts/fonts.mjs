#!/usr/bin/env node
/**
 * Bundled fonts (offline-safe). Everything under assets/fonts is SIL OFL, latin + Chinese slices (SC: GB2312 + punctuation; TC: Big5 level-1 + punctuation).
 *   node fonts.mjs --list                 families you can use in font-family
 *   node fonts.mjs --install <dir>        copies fonts.css + files/ to <dir>/fonts  → <link rel="stylesheet" href="fonts/fonts.css">
 *   node fonts.mjs --check <page.html>    verifies every font-family named in the page is bundled or a system stack
 * Rule: NEVER link fonts.googleapis.com / typekit — a blocked network leaves the page blank.
 */
import fs from 'node:fs'; import path from 'node:path'; import { fileURLToPath } from 'node:url';
const root = path.join(path.dirname(fileURLToPath(import.meta.url)), '..'); const FD = path.join(root, 'assets', 'fonts');
const css = fs.readFileSync(path.join(FD, 'fonts.css'), 'utf-8');
const fams = {}; for (const m of css.matchAll(/font-family:"([^"]+)";font-style:(\w+);font-weight:([\d ]+)/g)) { (fams[m[1]] ||= new Set()).add(`${m[3]}${m[2] === 'italic' ? 'i' : ''}`); }
const a = process.argv.slice(2);
if (a.includes('--list')) { for (const [k, v] of Object.entries(fams)) console.log(k.padEnd(22), [...v].join(' ')); process.exit(0); }
if (a.includes('--install')) {
  const dest = path.resolve(a[a.indexOf('--install') + 1] || '.', 'fonts'); fs.mkdirSync(path.join(dest, 'files'), { recursive: true });
  fs.copyFileSync(path.join(FD, 'fonts.css'), path.join(dest, 'fonts.css'));
  for (const f of fs.readdirSync(path.join(FD, 'files'))) fs.copyFileSync(path.join(FD, 'files', f), path.join(dest, 'files', f));
  console.log(`installed → ${dest}\nadd: <link rel="stylesheet" href="fonts/fonts.css">   (families: ${Object.keys(fams).join(', ')})`); process.exit(0);
}
if (a.includes('--check')) {
  const f = a[a.indexOf('--check') + 1]; const t = fs.readFileSync(f, 'utf-8'); const used = new Set();
  for (const m of t.matchAll(/font(?:-family)?\s*:[^;}]*?(?:["']([^"']+)["'])/g)) used.add(m[1]);
  for (const m of t.matchAll(/--f[\w-]*\s*:\s*([^;}]+)/g)) for (const q of m[1].matchAll(/["']([^"']+)["']/g)) used.add(q[1]);
  const SYS = /^(PingFang SC|PingFang TC|PingFang HK|Songti SC|STSong|Hiragino.*|Microsoft YaHei|SF Pro.*|SF Mono|Iowan Old Style|Didot|Georgia|Menlo|Consolas|system-ui|ui-monospace|-apple-system|BlinkMacSystemFont|Helvetica.*|Arial.*)$/i;
  const unknown = [...used].filter((n) => !fams[n] && !SYS.test(n));
  console.log('bundled:', [...used].filter((n) => fams[n]).join(', ') || '-'); if (unknown.length) { console.error('NOT bundled (will fall back): ' + unknown.join(', ')); process.exit(1); } console.log('fonts OK'); process.exit(0);
}
console.log('usage: fonts.mjs --list | --install <dir> | --check <page.html>');
