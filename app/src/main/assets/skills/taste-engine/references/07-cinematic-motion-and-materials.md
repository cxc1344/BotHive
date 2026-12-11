# 07 · Cinematic Motion, Secondary Inertia & Hardware Material Craft (Universal UI Playbook)

Distilled from time-deterministic film-grade choreography, optical WebGL shaders, and industrial hardware material studies — translated into **universal, framework-agnostic engineering rules** for any Web, Mobile, or Interactive UI.

---

## 1. Pure-Function Progress Motion (`u = ph(t, a, b)`)
Imperative animation chains drift when interrupted by rapid clicks, scroll reversals, or gesture scrubs. Model complex UI choreography as **pure functions of normalized progress `u ∈ [0, 1]`**:

```js
export const clamp = (x, a = 0, b = 1) => Math.min(b, Math.max(a, x));
export const lerp = (a, b, u) => a + (b - a) * u;
export const ph = (t, a, b) => clamp((t - a) / (b - a));

// Zero start velocity, explosive launch peaking at 15%, long silky settle tail
export const snap = (u) => 1 - Math.pow(1 - Math.pow(u, 1.5), 4);

// ~6% tactile physical overshoot settle (ideal for cards, pills, and drawers)
export const back = (u, c = 1.1) =>
  1 + (c + 1) * Math.pow(u - 1, 3) + c * Math.pow(u - 1, 2);

// Analytical damped harmonic spring (0 -> 1 with natural oscillation)
export const spring = (u, freq = 9, damp = 5.5) =>
  u <= 0 ? 0 : 1 - Math.exp(-damp * u) * Math.cos(freq * u);
```

- **Why it beats brittle timelines**: The exact same math drives CSS `animation-timeline: scroll()`, touch/pointer drag scrubbers, interactive product tours, and state transitions — with zero external library lock-in.

---

## 2. Secondary Inertia, Anticipation & Velocity-Coupled Tilt
Mechanical UI moves every element at once and stops dead. Real objects have mass:

1. **Delayed Secondary Follow-Through (`40–55ms` lag)**:
   - Let the outer container/card reach its destination first, while the inner face, icon, or label trails by `45ms` with a subtle damped overshoot (`1 - exp(-13x) * cos(17x)`).
   - Creates tactile "whip-and-settle" responsiveness without adding total wait time.
2. **Anticipation (起势 / Counter-Wind)**:
   - Before major directional leaps (deck flips, carousel jumps, modal launches), allow a tiny `4–8%` counter-movement (`~60–90ms`) in the opposite direction before launching forward.
3. **Velocity-Coupled Roll / Tilt**:
   - Compute instantaneous velocity during drag or fast horizontal scroll:
     `v = (pos(t + dt) - pos(t - dt)) / (2 * dt)`
   - Tilt the moving card/item gently into its motion vector (`clamp(-v * k, -10deg, 10deg)`), returning smoothly to `0deg` as velocity decays to zero.
4. **Focal Staging & Background Recede (`kitDim`)**:
   - When a hero card expands into a detail sheet, inspector, or command palette, do **not** slap a flat `#00000080` overlay over a frozen page.
   - Physically recede the background stage (`scale(0.965)` or `-Z` push + subtle brightness/contrast dim + optional soft scrim) so the foreground detail commands full visual authority.

---

## 3. Cursor Pressure Depression & Cross-Device Masked Border Glow
Replace flat hover/tap states with **two synchronized tactile systems** that feel physically responsive on both desktop mice and mobile touchscreens:

### 3A. Localized Cursor Pressure (光标压感 / 点哪哪陷)
Wherever the cursor hovers or a finger presses on a card, **that exact corner/region physically depresses inward** into the screen instead of lifting uniformly:
- Compute normalized offset from the card center: `nx = ((x - rect.left) / rect.width) * 2 - 1` (`-1..1`), `ny = ((y - rect.top) / rect.height) * 2 - 1` (`-1..1`).
- **Exact CSS 3D Depression Sign Rule** (`perspective: 900px`):
  - `rotateX = -ny * maxDeg` (hovering top `ny = -1` yields `+deg`, pushing the top edge *into* `-Z`; hovering bottom `ny = +1` yields `-deg`, pushing the bottom edge *into* `-Z`).
  - `rotateY = +nx * maxDeg` (hovering right `nx = +1` yields `+deg`, pushing the right edge *into* `-Z`; hovering left `nx = -1` yields `-deg`, pushing the left edge *into* `-Z`).
- **Calibrated Intensity**:
  - Desktop hover (`is-pointer-active`): `maxDeg = 5.5°`, `translateZ(-2px)`.
  - Active press / mobile tap (`is-pressing`): amplify depression to `maxDeg = 7.5°`, `translateZ(-5px) scale(0.986)` — then release with elastic spring recovery (`cubic-bezier(0.34, 1.38, 0.64, 1)`, `360ms`).
  - Disable 3D tilt automatically under `prefers-reduced-motion: reduce` (keep calm opacity/border feedback).

### 3B. Dual-Layer Masked Pointer-Glow (Desktop Hover + Mobile Touch-Pulse)
Use a two-layer GPU-composited optical sheen where `::before` illuminates the surface softly and `::after` illuminates **only the 1px border ring** via `mask-composite: exclude` — **upgraded for mobile touch** so tapping a card fires an instant radial light pulse right from the fingertip and decays cleanly without sticky `:hover` bugs:

```css
.ui-surface {
  position: relative;
  transform-style: preserve-3d;
  transform: perspective(900px) rotateX(var(--rx, 0deg)) rotateY(var(--ry, 0deg)) translateZ(var(--tz, 0px)) scale(var(--sc, 1));
  transition: transform 360ms cubic-bezier(0.34, 1.38, 0.64, 1);
}
.ui-surface.is-pointer-active,
.ui-surface.is-pressing {
  transition: transform 90ms cubic-bezier(0.2, 0.8, 0.2, 1);
}

.ui-surface::before,
.ui-surface::after {
  content: "";
  position: absolute;
  inset: 0;
  z-index: 2;
  border-radius: inherit;
  pointer-events: none;
  opacity: 0;
  transition: opacity 420ms cubic-bezier(0.2, 0.7, 0.1, 1);
}
.ui-surface::before {
  background: radial-gradient(var(--glow-r, 340px) circle at var(--mx, 50%) var(--my, 50%), rgb(255 255 255 / 0.09), transparent 62%);
}
.ui-surface::after {
  padding: 1px;
  background: radial-gradient(var(--glow-r, 340px) circle at var(--mx, 50%) var(--my, 50%), rgb(255 255 255 / 0.34), transparent 62%);
  mask: linear-gradient(#fff 0 0) content-box, linear-gradient(#fff 0 0);
  mask-composite: exclude;
  -webkit-mask: linear-gradient(#fff 0 0) content-box, linear-gradient(#fff 0 0);
  -webkit-mask-composite: xor;
}

/* Desktop fine-pointer continuous illumination */
@media (hover: hover) and (pointer: fine) {
  .ui-surface.is-pointer-active::before,
  .ui-surface.is-pointer-active::after {
    opacity: 1;
    transition-duration: 200ms;
  }
}

/* Cross-device tap/click bright flash (Mobile & Desktop pointerdown) */
.ui-surface.is-touch-pulse::before {
  opacity: 1;
  transition-duration: 90ms;
  background: radial-gradient(280px circle at var(--mx, 50%) var(--my, 50%), rgb(255 255 255 / 0.16), transparent 64%);
}
.ui-surface.is-touch-pulse::after {
  opacity: 1;
  transition-duration: 90ms;
  background: radial-gradient(280px circle at var(--mx, 50%) var(--my, 50%), rgb(255 255 255 / 0.56), transparent 64%);
}

@media (prefers-reduced-motion: reduce) {
  .ui-surface { transform: none !important; }
}
```

- **Unified Delegated JS Rule**:
  1. Bind **one** delegated listener set on the container (`pointermove` via `rAF`, `pointerleave`, `pointerdown`, `pointerup`, `pointercancel`).
  2. On desktop `pointermove` (`e.pointerType === 'mouse'`): update `--mx`, `--my`, `--rx`, `--ry`, `--tz: -2px` with scroll compensation.
  3. On `pointerdown` (both **mobile touch** and desktop click): immediately stamp `--mx / --my` at exact tap coordinates, apply deeper depression (`--rx`, `--ry` × 1.35, `--tz: -5px`, `--sc: 0.986`), add `.is-pressing` + `.is-touch-pulse`, and on `pointerup` / `pointercancel` release depression immediately while letting `.is-touch-pulse` decay smoothly after `220ms` (never leaving a stuck glow on mobile!).

## 4. Hardware-Grounded Material & Stage-to-Surface Separation
Stop picking disconnected hex colors. Separate **Stage** (environment lighting, canvas ground, dual-tone ambient glow, readability scrim) from **Surface** (material finish, specular edge, roughness/metalness):

- **Neutral Dark Canvas Law**: *"The platform has no hue of its own; colour comes from the works."* Use pure neutral darks (`#050506`, `#0b0b0d`, `#121214`, `#1a1a1d`) with `#f5f5f7` foreground so product imagery and accents carry the chroma.
- **4 Hardware-Inspired Material Presets** (CSS / WebGL PBR):
  1. **Polished Obsidian (`玄黑镜银`)**: Deep `#090A0C` / `#202124` body + crisp narrow specular reflection band (`#C9CDD4`, `metalness: 0.58`, `roughness: 0.38`), top-lit cove backdrop.
  2. **Machined Grooved Metal (`烟金刻光`)**: Quiet matte graphite field (`#242323`) with subtle directional grazing highlight confined to one corner/edge + micro warm-gold accent (`#C8AE79`, never flood-filled).
  3. **Refractive Optical Glass (`暮紫冷银` / Liquid Glass)**: Low roughness (`0.18`), clearcoat (`0.65`), `ior: 1.46`; in WebGL/canvas shaders, add subtle RGB chromatic dispersion (`offset * 1.025 / 1.0 / 0.975`), Fresnel rim (`exp(-depth / 21)`), and soft internal warm caustics.
  4. **Satin Matte (`砂金暗场`)**: High roughness (`0.68`), low metalness (`0.06`), smooth directional satin gradient without harsh artificial noise grain.
- **Anti-Banding Subpixel Dithering**: In dark-mode WebGL/Canvas gradients, add subpixel interleaved gradient noise (`dither / 255.0`) to eliminate ugly 8-bit color banding on OLED screens.
- **Seeded Balanced Distribution**: When assigning accent/surface variants across a grid or card deck, use a deterministic seeded shuffle (e.g., Mulberry32) with balanced quotas (max count delta ≤ 1) instead of `Math.random()` so SSR/CSR stay identical and clusters never clump.

---

## 5. Optical Typography & Layout Guards
1. **CJK vs Latin Optical Split**:
   - Latin display headlines benefit from tight tracking (`-0.055em`) and tight leading (`0.98–1.06`).
   - Under `:lang(zh)`, automatically relax display tracking to `-0.02em`, `line-height: 1.12`, `word-break: keep-all; overflow-wrap: anywhere`, and raise Chinese body/lead `line-height` to `1.7–1.8`.
2. **Auto-Contrast Luminance Threshold**:
   - For dynamic badges, pills, or accent buttons, compute perceived luminance:
     `L = (0.299 * R + 0.587 * G + 0.114 * B) / 255`
   - When `L > 0.6`, automatically switch label ink and inner border ring to dark charcoal (`#15110f`).
3. **Balanced Multi-Row Chip Wrapping**:
   - Never let a tag/chip row wrap into 5 items on line 1 and 1 lonely orphan chip on line 2. Measure widths and split at the break index that minimizes `max(width(row1), width(row2))` (or apply CSS `text-wrap: balance` for text blocks).
4. **Masked Line-Rise Reveal**:
   - Reveal hero display lines from inside `overflow: hidden` masks (`translateY(105%) -> 0`) with `40–80ms` per-line stagger, rather than fading floating text in from thin air.

---

## 6. Restrained Ambient Horizon Glow & Micro-Audio / Haptic Grammar
- **Optical Horizon Glow (Anti-Neon Rule)**: When rendering an atmospheric hero arc or ambient light pool, keep the core flare near-white and tint **only the chroma halo** (`chroma = max(0, r - min(g, b))`). Never smear oversaturated magenta/cyan radial blobs behind UI text.
- **Optional Micro-Audio & Haptic Cue Grammar**:
  - When tactile feedback is explicitly requested (interactive showcases, native apps, spatial UI), map events to 4 crisp micro-cues:
    - `whoosh` (panel glide / deck sweep)
    - `card` (item focus / tab snap)
    - `pop` (chip / detail part unfold)
    - `stamp` (final confirmation / seal lock)
  - Pan stereo subtly with the trigger's normalized screen X position (`-0.4 .. +0.4`), keep gain restrained (`≤ 0.35` in UI), require explicit user gesture unlock, and silence completely under `prefers-reduced-motion` or mute.

---

## 7. 3-Tier Proof-First Motion QA Gate
Never approve an animated UI from a single static screenshot. Separate verification into **three explicit proofs**:
1. **Keyframe State Proof**: Verify `idle`, `hover/focus`, `mid-transition` (checking clipping/overlap), and `settled` states across `1440px` desktop and `390px` mobile.
2. **Continuous Motion & Interruption Proof**: Rapidly toggle/click/scroll mid-animation to confirm zero teleporting, zero stuck states, and smooth velocity handoff.
3. **Final Aesthetic Sign-Off**: Audit contrast over moving backdrops, dark-mode banding, CJK line breaks, and `prefers-reduced-motion` parity.
