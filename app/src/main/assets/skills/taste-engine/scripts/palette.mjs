#!/usr/bin/env node
/**
 * Taste Engine v3.5 — Zero-Dep OKLCH Palette & WCAG 2.2 Contrast Generator (`palette.mjs`)
 * Converts a single brand hex into a perceptually uniform 11-step tonal scale + Light/Dark CSS tokens,
 * verifying >= 4.5:1 WCAG AA contrast automatically.
 *
 * Usage:
 *   node scripts/palette.mjs --seed #C96442
 *   node scripts/palette.mjs --check
 */
const args = process.argv.slice(2);
const getArg = (flag, fallback = null) => {
  const i = args.indexOf(flag);
  return i !== -1 && args[i + 1] ? args[i + 1] : fallback;
};

const clamp01 = (x) => Math.max(0, Math.min(1, x));
const hexToRgb = (hex) => {
  const h = hex.replace('#', '');
  const n = h.length === 3 ? h.split('').map((c) => c + c).join('') : h;
  return [parseInt(n.slice(0, 2), 16) / 255, parseInt(n.slice(2, 4), 16) / 255, parseInt(n.slice(4, 6), 16) / 255];
};
const rgbToHex = ([r, g, b]) => '#' + [r, g, b].map((v) => Math.round(clamp01(v) * 255).toString(16).padStart(2, '0')).join('').toUpperCase();
const srgbToLin = (c) => (c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4);
const linToSrgb = (c) => (c <= 0.0031308 ? 12.92 * c : 1.055 * (Math.max(0, c) ** (1 / 2.4)) - 0.055);

function rgbToOklch([r, g, b]) {
  const lr = srgbToLin(r), lg = srgbToLin(g), lb = srgbToLin(b);
  const l = Math.cbrt(0.4122214708 * lr + 0.5363325363 * lg + 0.0514459929 * lb);
  const m = Math.cbrt(0.2119034982 * lr + 0.6806995451 * lg + 0.1073969566 * lb);
  const s = Math.cbrt(0.0883024619 * lr + 0.2817188376 * lg + 0.6299787005 * lb);
  const L = 0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s;
  const a = 1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s;
  const b2 = 0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s;
  const C = Math.hypot(a, b2);
  const H = ((Math.atan2(b2, a) * 180) / Math.PI + 360) % 360;
  return [L, C, H];
}

function oklchToRgb([L, C, H]) {
  const rad = (H * Math.PI) / 180;
  const a = C * Math.cos(rad), b = C * Math.sin(rad);
  const l = (L + 0.3963377774 * a + 0.2158037573 * b) ** 3;
  const m = (L - 0.1055613458 * a - 0.0638541728 * b) ** 3;
  const s = (L - 0.0894841775 * a - 1.2914855480 * b) ** 3;
  return [
    linToSrgb(+4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s),
    linToSrgb(-1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s),
    linToSrgb(-0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s),
  ];
}

const relLum = (hex) => {
  const [r, g, b] = hexToRgb(hex).map(srgbToLin);
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
};
const contrast = (h1, h2) => {
  const l1 = relLum(h1), l2 = relLum(h2);
  return (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05);
};

function ensureContrast(accentLch, bgHex, minRatio = 4.5, lighter = false) {
  let [L, C, H] = accentLch;
  for (let i = 0; i < 40; i++) {
    const hex = rgbToHex(oklchToRgb([L, C, H]));
    if (contrast(hex, bgHex) >= minRatio) return { hex, ratio: Number(contrast(hex, bgHex).toFixed(2)) };
    L = clamp01(L + (lighter ? 0.02 : -0.02));
  }
  const hex = rgbToHex(oklchToRgb([L, C, H]));
  return { hex, ratio: Number(contrast(hex, bgHex).toFixed(2)) };
}

const seed = getArg('--seed', '#C96442');
const [L, C, H] = rgbToOklch(hexToRgb(seed));

const steps = [
  ['50', 0.97, C * 0.14], ['100', 0.93, C * 0.26], ['200', 0.86, C * 0.44],
  ['300', 0.77, C * 0.68], ['400', 0.68, C * 0.88], ['500', L, C],
  ['600', Math.max(0.42, L - 0.08), C * 0.96], ['700', Math.max(0.34, L - 0.16), C * 0.84],
  ['800', Math.max(0.26, L - 0.24), C * 0.66], ['900', Math.max(0.20, L - 0.30), C * 0.48],
  ['950', 0.14, C * 0.30],
];

const lightBg = '#F7F5F0';
const darkBg = '#0B0B0D';
const lightAccent = ensureContrast([L, C, H], lightBg, 4.5, false);
const darkAccent = ensureContrast([L, C, H], darkBg, 4.5, true);

if (args.includes('--check')) {
  if (lightAccent.ratio < 4.5 || darkAccent.ratio < 4.5) {
    console.error('Contrast self-test failed!');
    process.exit(1);
  }
  console.log(`Taste Engine OKLCH Palette: OK (seed ${seed} -> Light ${lightAccent.hex} ${lightAccent.ratio}:1 | Dark ${darkAccent.hex} ${darkAccent.ratio}:1).`);
  process.exit(0);
}

console.log(`/* Taste Engine v3.5 OKLCH Palette — Seed ${seed} (L=${L.toFixed(2)} C=${C.toFixed(3)} H=${H.toFixed(1)}°) */`);
console.log(':root {');
for (const [k, sL, sC] of steps) {
  console.log(`  --accent-${k}: ${rgbToHex(oklchToRgb([sL, sC, H]))};`);
}
console.log(`  --surface-light: ${lightBg};`);
console.log(`  --accent-on-light: ${lightAccent.hex}; /* WCAG ${lightAccent.ratio}:1 */`);
console.log(`  --surface-dark: ${darkBg};`);
console.log(`  --accent-on-dark: ${darkAccent.hex}; /* WCAG ${darkAccent.ratio}:1 */`);
console.log('}');
