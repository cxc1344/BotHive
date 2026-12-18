#!/usr/bin/env node
/** Specimen gallery: renders the REAL specimen pages (not swatches) as scaled live thumbnails; click to open full size.
 *  node preview-styles.mjs [--styles id1,id2] [--title T] [--out style-preview.html] [--portable] [--compare path/to/old/taste-engine] */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
const root = path.join(path.dirname(fileURLToPath(import.meta.url)), '..');
const catalog = JSON.parse(fs.readFileSync(path.join(root, 'data/styles.json'), 'utf-8'));
const STYLES = catalog.styles;
const a = process.argv.slice(2); const g = (f, d) => { const i = a.indexOf(f); return i > -1 && a[i + 1] ? a[i + 1] : d; };
const ids = g('--styles', '').split(',').filter(Boolean); const out = g('--out', 'style-preview.html'); const title = g('--title', 'preview');
if (a.includes('--check')) { const miss = STYLES.filter((s) => !fs.existsSync(path.join(root, s.specimen))); if (miss.length) { console.error('missing specimens: ' + miss.map((m) => m.id)); process.exit(1); } console.log(`preview-styles: OK (${STYLES.length} specimens)`); process.exit(0); }
const pick = ids.length ? ids.map((i) => STYLES.find((s) => s.id === i)).filter(Boolean) : STYLES;
if (!pick.length || (ids.length && pick.length !== ids.length)) {
  console.error('Unknown style ID. Run choose.mjs --catalog for the list.');
  process.exit(1);
}
if (a.includes('--portable')) {
  const originalRoot = g('--compare', '');
  if (originalRoot && !fs.existsSync(path.join(originalRoot, 'data/styles.json'))) {
    throw new Error('--compare requires the root of an earlier Taste Engine package');
  }
  const fontDir = path.join(root, 'assets/fonts');
  const fonts = fs.readFileSync(path.join(fontDir, 'fonts.css'), 'utf8').replace(
    /url\((files\/[\w.-]+\.woff2)\)/g,
    (_, filename) => 'url(data:font/woff2;base64,' + fs.readFileSync(path.join(fontDir, filename)).toString('base64') + ')'
  );
  const pages = pick.map(({name, en, specimen}) => {
    const source = fs.readFileSync(path.join(root, specimen),'utf8');
    const earlier = path.join(originalRoot, specimen);
    const original = originalRoot && fs.existsSync(earlier) ? fs.readFileSync(earlier, 'utf8') : null;
    return {name, en, source, original, fresh: Boolean(originalRoot && !original)};
  });
  const license = fs.readFileSync(path.join(fontDir, 'LICENSE-OFL.txt'), 'utf8');
  const payload = JSON.stringify({version: catalog.version, pages, fonts, license}).replaceAll('<', '\\u003c');
  const gallery = fs.readFileSync(path.join(root,'assets/gallery.html'), 'utf8');
  fs.writeFileSync(out, gallery.replace('__BUNDLE__', () => payload));
  console.log('Portable gallery:', out, pages.length, 'styles');
  process.exit(0);
}
const e = (t) => String(t).replace(/[&<>]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;' }[c]));
const cards = pick.map((s) => `<figure><a target="_blank" rel="noopener" aria-label="打开${e(s.name)}" href="${pathToFileURL(path.join(root, s.specimen)).href}" class="v"><iframe loading="lazy" tabindex="-1" title="${e(s.name)}" src="${pathToFileURL(path.join(root, s.specimen)).href}"></iframe></a><figcaption><b>${e(s.name)}</b> <i>${e(s.en)}</i><span>${e(s.world)}</span><small>${e(s.set_piece)}</small></figcaption></figure>`).join('');
fs.writeFileSync(out, `<!doctype html><html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>${e(title)} — 风格样板</title><style>
:root{--bg:#f3f1ec;--ink:#17171a;--mut:#6b6a66}@media(prefers-color-scheme:dark){:root{--bg:#121214;--ink:#eceae4;--mut:#9a978f}}
*{box-sizing:border-box;margin:0}body{background:var(--bg);color:var(--ink);font:15px/1.5 system-ui,"PingFang SC",sans-serif;padding:24px clamp(16px,4vw,48px) 64px}
h1{font:600 22px/1.2 system-ui;margin-bottom:6px}p.s{color:var(--mut);margin-bottom:24px}
main{display:grid;grid-template-columns:repeat(auto-fill,minmax(min(100%,420px),1fr));gap:24px}
.v{display:block;position:relative;aspect-ratio:16/10;overflow:hidden;border-radius:10px;box-shadow:0 0 0 1px rgb(128 128 128 / .3)}
.v iframe{position:absolute;left:0;top:0;width:1440px;height:900px;border:0;transform-origin:0 0;scale:var(--k,.3);pointer-events:none;background:#fff}
figcaption{padding-top:10px;display:grid;gap:2px}figcaption i{color:var(--mut);font-style:normal;font-size:13px}figcaption span{font-size:14px}figcaption small{color:var(--mut);font-size:12.5px}
</style><h1>${e(title)} — 选一个世界</h1><p class="s">每张都是真实运行的页面，不是色板。告诉我编号/名字即可。</p><main>${cards}</main>
<script>const f=()=>document.querySelectorAll('.v').forEach(v=>v.style.setProperty('--k',v.clientWidth/1440));f();addEventListener('resize',f);</script></html>`);
console.log('wrote', out, `(${pick.length} specimens)`);
