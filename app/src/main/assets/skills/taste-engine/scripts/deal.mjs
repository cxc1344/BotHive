#!/usr/bin/env node
/**
 * Taste Engine v5 — Art-Direction Dealer & Look Ledger (`deal.mjs`)
 * v5.1: the AGENT chooses the style (choose.mjs). Pass --style <id> to get that style's spec + originality mutations; random dealing is legacy.
 * Reads every style from `data/styles.json` + `~/.taste-engine-ledger.json` (override with $TASTE_LEDGER) so consecutive
 * projects never repeat the same look.
 *
 *   --brief "<text>"   the user's request. Words like 炫技 / 强力 / 拉满 / awwwards / wow / showpiece IMPLY power mode.
 *   --power | --bold   force power mode (variance 8, motion 8, density 5)
 *   --standard         force calm mode even if the brief sounds loud
 *   --record           append the dealt look to the ledger
 *   --check            validate styles.json (ids unique, required fields, hex colours) and exit
 */
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const catalog = JSON.parse(fs.readFileSync(path.join(__dirname, '../data/styles.json'), 'utf-8'));
const STYLES = catalog.styles;
const ledgerPath = process.env.TASTE_LEDGER || path.join(os.homedir(), '.taste-engine-ledger.json');

const args = process.argv.slice(2);
const getArg = (flag, fallback = null) => {
  const i = args.indexOf(flag);
  return i !== -1 && args[i + 1] ? args[i + 1] : fallback;
};

const brief = getArg('--brief', 'modern product interface');
const LOUD = /炫技|强力|拉满|惊艳|震撼|酷炫|绝了|极致|awwwards|showpiece|show[- ]?off|wow|flex|jaw[- ]?dropping|mind[- ]?blowing|bold|超级|顶级/i;
const forcedPower = args.includes('--power') || args.includes('--bold');
const isPower = args.includes('--standard') ? false : (forcedPower || LOUD.test(brief));
const powerInferred = isPower && !forcedPower;
const shouldRecord = args.includes('--record');

function hashStr(str) {
  let h = 2166136261 >>> 0;
  for (let i = 0; i < str.length; i++) { h ^= str.charCodeAt(i); h = Math.imul(h, 16777619) >>> 0; }
  return h;
}
function loadLedger() {
  try { if (fs.existsSync(ledgerPath)) return JSON.parse(fs.readFileSync(ledgerPath, 'utf-8')); } catch {}
  return { recent: [] };
}

const ledger = loadLedger();
const recentStyles = ledger.recent.slice(-5).map((r) => r.style);
const seed = hashStr(brief + (isPower ? ':POWER' : '') + ':' + ledger.recent.length);

const energetic = isPower ? STYLES.filter((s) => s.energy === 'loud') : STYLES;
const freshStyles = energetic.filter((s) => !recentStyles.includes(s.id));
const pool = freshStyles.length >= 3 ? freshStyles : energetic;
const forcedId = getArg('--style');
const forced = forcedId ? STYLES.find((s) => s.id === forcedId) : null;
if (forcedId && !forced) { console.error(`deal.mjs: unknown --style "${forcedId}". ids: ${STYLES.map((s) => s.id).join(', ')}`); process.exit(1); }
const primary = forced || pool[seed % pool.length];
// Pick 3 more candidates that are FAR from the primary (Style Distance Law: >=4 of 6 fingerprint axes differ)
const AXES = ['polarity', 'composition', 'type', 'motion', 'material', 'palette'];
const dist = (x, y) => AXES.filter((k) => (x.fingerprint || {})[k] !== (y.fingerprint || {})[k]).length;
const candidates = [primary];
const far = STYLES.filter((c) => c.id !== primary.id).map((c, i) => ({ c, d: dist(primary, c), r: hashStr(c.id + seed) })).sort((p, q) => q.d - p.d || p.r - q.r);
for (const { c } of far) {
  if (candidates.length >= 4) break;
  if (candidates.every((x) => dist(x, c) >= 4) || candidates.length < 2) candidates.push(c);
}
for (const { c } of far) if (candidates.length < 4 && !candidates.includes(c)) candidates.push(c);
const layout = { id: primary.fingerprint?.composition || 'custom', desc: primary.heroAnatomy };

// Originality: seeded mutations so two agents given the same style still build different pages
const MUT = JSON.parse(fs.readFileSync(path.join(__dirname, '..', 'data', 'mutations.json'), 'utf-8'));
const pickN = (arr, n, salt) => arr.map((x, i) => ({ x, r: hashStr(String(x) + seed + salt + i) })).sort((p, q) => p.r - q.r).slice(0, n).map((o) => o.x);
const originality = {
  law: 'The specimen shows the QUALITY BAR and the style\'s rules — it is not a template. A page that keeps its skeleton, selectors or copy fails `diverge.mjs` and is rejected.',
  concept_prompt: 'Before any code, write ONE sentence: "This page is ___ for ___, and its signature moment is ___." It must not describe any specimen.',
  suggested_domain: pickN(MUT.domains, 1, 'd')[0],
  mutations: { composition: pickN(MUT.composition_twists, 1, 'c')[0], set_piece: pickN(MUT.set_piece_swaps, 1, 's')[0], constraint: pickN(MUT.constraints, 1, 'k')[0] },
  forbidden: MUT.forbidden_moves,
  gate: 'node ' + JSON.stringify(path.join(__dirname, 'diverge.mjs')) + ' <page.html>'
};

if (args.includes('--invent')) {
  const ING = { materials: ['cut paper', 'wet ink', 'brushed steel', 'frosted acrylic', 'woven textile', 'neon tube', 'chalk on slate', 'film emulsion', 'terrazzo', 'thermal paper', 'stained glass', 'sand'],
    motion: ['stop-motion 8fps', 'viscous ease (slow in, slow out)', 'mechanical ratchet (stepped)', 'elastic overshoot', 'pendulum swing', 'ink-bleed reveal', 'scroll-scrubbed morph', 'magnetic cursor pull'],
    composition: ['single long scroll-strip', 'radial / orbital', 'diagonal 20° axis', 'stacked drawers', 'ledger columns', 'collage with overlaps', 'tower (vertical monolith)', 'map with legend'] };
  const take = (a, n, salt) => pickN(a, n, salt);
  const used = STYLES.map((x) => `${x.id}: ${AXES.map((k) => (x.fingerprint || {})[k]).join(' / ')}`);
  console.log(JSON.stringify({ worksheet: 'Invent a NEW style world. Fill every field, then build the specimen page first.', ingredients: { material: take(ING.materials, 2, 'm'), domain: take(MUT.domains, 2, 'd'), motion: take(ING.motion, 2, 'o'), composition: take(ING.composition, 2, 'c') }, fields: ['world (1 sentence)', 'material', 'palette logic (1 ink + 1 paper + 1 accent?)', 'composition', 'type system', 'motion personality', 'set piece', '4 signatures (regex-testable in CSS/DOM)', 'never-list', 'mobile re-architecture'], axes: AXES, must_differ: 'from every existing style on >=3 axes', existing_fingerprints: used }, null, 1));
  process.exit(0);
}
const contract = {
  mode: isPower ? `POWER MODE${powerInferred ? ' (inferred from the brief — no need to ask the user)' : ''}` : 'STANDARD MODE',
  brief,
  dials: isPower
    ? { DESIGN_VARIANCE: 8, MOTION_INTENSITY: 8, VISUAL_DENSITY: 5 }
    : { DESIGN_VARIANCE: 6, MOTION_INTENSITY: 7, VISUAL_DENSITY: 5 },
  hero_layout: layout,
  recommended_style: primary,
  preview_candidates: candidates.map((c) => ({ id: c.id, name: c.name, en: c.en, polarity: c.polarity, world: c.world, set_piece: c.set_piece, specimen: path.join(__dirname, '..', c.specimen) })),
  originality,
  style_spec: {
    finish: primary.finish,
    typography: { display: primary.displayFont, body: primary.bodyFont, treatment: primary.artType },
    grid: primary.gridGrammar,
    motion: primary.motion,
    foregrounds: {
      canvas: primary.ink,
      secondary: primary.muted,
      surface: primary.surfaceInk || primary.ink
    },
    world: primary.world, material: primary.material, set_piece: primary.set_piece, voice: primary.voice, never: primary.never, mobile: primary.mobile, signatures: (primary.signatures || []).map((x) => x.label), specimen: path.join(__dirname, '..', primary.specimen) },
  preview_command: ['node', JSON.stringify(path.join(__dirname, 'preview-styles.mjs')), '--title', JSON.stringify(brief.replace(/["`$\\\n\r]/g, ' ').trim().slice(0, 28) || 'preview'), '--styles', candidates.map((c) => c.id).join(','), '--out', 'style-preview.html'].join(' '),
  verify_commands: [`node ${JSON.stringify(path.join(__dirname, 'diverge.mjs'))} <page.html>`, `node ${JSON.stringify(path.join(__dirname, 'style-check.mjs'))} <page.html> --style ${primary.id}`, `node ${JSON.stringify(path.join(__dirname, 'slop-check.mjs'))} <target>`, `node ${JSON.stringify(path.join(__dirname, 'qa.mjs'))} <page.html> --viewports 360x800,390x844,768x1024,1440x900`],
  note: forced ? 'Style was chosen by the agent/user (choose.mjs) — this dealer only supplies the spec and originality mutations.' : 'DEPRECATED as a chooser: the agent picks the style itself (node choose.mjs --catalog). Use --style <id> to get the spec for the chosen style.',
  next: 'Write the concept sentence (originality.concept_prompt). Design a NEW reading order, skeleton and focal event from the real content before skimming style_spec.specimen for the quality bar; then invent the vocabulary, set piece and copy — apply originality.mutations. A re-skin fails diverge.mjs. Ask the user to pick a style ONLY if they named none AND the choice is expensive to redo; otherwise lock recommended_style, write a 6-line Goal, and build. Use references/13 and 19. Test the three finish criteria on this design.',
};

if (args.includes('--check')) {
  const req = ['id', 'archetype', 'name', 'polarity', 'bg', 'surface', 'ink', 'muted', 'accent', 'navTopology', 'heroAnatomy', 'gridGrammar', 'motion', 'artType', 'fingerprint', 'signatures', 'specimen', 'mobile', 'best_for', 'avoid_for', 'world', 'set_piece', 'energy', 'never', 'displayFont', 'bodyFont'];
  const ids = new Set();
  const problems = [];
  if (catalog.count !== STYLES.length) problems.push('catalog count disagrees with style list');
  const signatures = new Set();
  function luminance(hex) {
    const channels = hex.slice(1).match(/../g).map(pair => parseInt(pair, 16) / 255);
    const [r, g, b] = channels.map(v => v <= .04045 ? v / 12.92 : ((v + .055) / 1.055) ** 2.4);
    return r * .2126 + g * .7152 + b * .0722;
  }
  function contrast(style, foreground, background) {
    const fg = style[foreground], bg = style[background];
    if (![fg, bg].every(c => /^#[0-9a-f]{6}$/i.test(c))) {
      problems.push(style.id + ': provide opaque 6-digit sRGB for ' + foreground + ' and ' + background);
      return;
    }
    const a = luminance(fg), b = luminance(bg);
    const ratio = (Math.max(a,b)+.05)/(Math.min(a,b)+.05);
    if (ratio < 4.5) problems.push(style.id + ': ' + foreground + '/' + background + ' contrast ' + ratio.toFixed(2) + ' below 4.5');
  }
  for (const st of STYLES) {
    for (const k of ['composition','material','proof']) {
      if (!st.finish?.[k]?.trim()) problems.push(st.id + ': missing finish.' + k);
    }
    for (const axis of AXES) {
      if (!st.fingerprint?.[axis]) problems.push(st.id + ': missing axis ' + axis);
    }
    if (st.signatures?.length < 3) problems.push(st.id + ': at least 3 signatures required');
    for (const signature of st.signatures || []) {
      const key = st.id + '/' + signature.id;
      if (signatures.has(key)) problems.push('duplicate signature ' + key);
      signatures.add(key);
      try { new RegExp(signature.test, 'i'); } catch { problems.push(key + ': invalid pattern'); }
    }
    contrast(st, 'ink', 'bg');
    contrast(st, 'muted', 'bg');
    contrast(st, st.surfaceInk ? 'surfaceInk' : 'ink', 'surface');
    if (ids.has(st.id)) problems.push(`duplicate id ${st.id}`); ids.add(st.id);
    for (const k of req) if (!st[k]) problems.push(`${st.id}: missing ${k}`);
    for (const k of ['bg', 'surface', 'ink', 'muted', 'accent']) if (st[k] && !/^(#[0-9a-f]{3,8}|rgba?\([^)]+\)|hsla?\([^)]+\))$/i.test(st[k])) problems.push(`${st.id}: ${k} is not a hex colour (${st[k]})`);
  }
  for (const st of STYLES) if (!fs.existsSync(path.join(__dirname, '..', st.specimen))) problems.push(`${st.id}: specimen missing ${st.specimen}`);
  const archetypes = new Set(STYLES.map((x) => x.archetype));
  if (problems.length) { console.error('Art-Direction Dealer: FAILED\n  ' + problems.join('\n  ')); process.exit(1); }
  console.log(`Taste Engine Art-Direction Dealer: OK (${STYLES.length} styles · ${archetypes.size} archetypes · dealt=${primary.id}, layout=${layout.id}, power=${isPower}).`);
  process.exit(0);
}
if (shouldRecord) {
  ledger.recent.push({ at: new Date().toISOString(), style: primary.id, layout: layout.id });
  ledger.recent = ledger.recent.slice(-12);
  try { fs.writeFileSync(ledgerPath, JSON.stringify(ledger, null, 2), 'utf-8'); } catch {}
}
console.log(JSON.stringify(contract, null, 2));
