# 18 · Tactile Physics, Card Orbits, SDF Glass & Procedural Foley

> Distilled from **xiaxia-motion-library** (MIT, 25 themes / 228 standalone interactive motion studies). Every technique below runs **zero-dependency** in vanilla HTML/CSS/Canvas 2D/Web Audio and pairs with the Taste Engine catalog.

---

## 1. Strictly Interruptible Linear-Superposition Spring (`evalSpringPos`)

Standard CSS transitions or naive state-reset springs **snap or lose velocity** when a user clicks rapidly. Instead, keep an array of toggle events `{ snap: timeSec, to: 0|1 }` and **linearly superpose** analytical unit-step spring responses. Rapid 5×/s tapping stays strictly $C^1$-continuous (zero position jump, zero velocity jump):

```js
function springEval(dt, stiffness = 340, damping = 24, mass = 1.0) {
  if (dt <= 0) return 0;
  const w0 = Math.sqrt(stiffness / mass);
  const zeta = damping / (2 * Math.sqrt(stiffness * mass));
  if (zeta < 1) {
    const wd = w0 * Math.sqrt(1 - zeta * zeta);
    const env = Math.exp(-zeta * w0 * dt);
    return 1 - env * (Math.cos(wd * dt) + (zeta * w0 / wd) * Math.sin(wd * dt));
  }
  const env = Math.exp(-w0 * dt);
  return 1 - env * (1 + w0 * dt);
}

function evalSpringPos(events, t, stiffness = 340, damping = 24) {
  let pos = 0;
  for (let i = 0; i < events.length; i++) {
    const ev = events[i];
    if (t >= ev.snap) {
      pos += (ev.to === 1 ? 1 : -1) * springEval(t - ev.snap, stiffness, damping);
    }
  }
  return pos;
}
```

**Tuning presets by material personality:**
- **Minimalist Apple**: `stiffness = 340, damping = 24` (crisp, tiny overshoot)
- **Squishy Jelly**: `stiffness = 310, damping = 15.5` (juicy oscillation)
- **CNC Metal Toggle**: `stiffness = 540, damping = 22` (high-frequency metallic ring)
- **Diffused Light Dial**: `stiffness = 260, damping = 17` (smooth weighted settle)

---

## 2. Velocity-Coupled Volume-Conserving Squash & Stretch + Inertial Inner Lag

Real physical objects conserve volume when accelerating or hitting a boundary, and internal details (bubbles, icons, specular highlights) lag behind the outer shell:

```js
const pos = evalSpringPos(events, t, 310, 15.5);
const vel = (evalSpringPos(events, t + 0.014, 310, 15.5) - pos) / 0.014;
const speedStretch = Math.min(0.36, Math.abs(vel) * 0.068);

// Volume-conserving stretch along travel axis + press-charge pre-deformation
let stretchX = 1.0 + speedStretch + pressP * 0.24;
let stretchY = (1.0 / (1.0 + speedStretch * 0.78)) * (1 - pressP * 0.12);

// Secondary inertial lag for embedded highlight / bubble / glyph
const innerLagX = -Math.max(-26, Math.min(26, vel * 4.5));
```

- **Press-charge (`pointerdown` → hold → `pointerup`)**: Before release, stretch the thumb `12–24%` toward the travel direction (Apple switch micro-stretch or hold-to-charge sink). On release, fire the spring event so the stored tension converts into launch momentum.

---

## 3. Zero-WebGL Pixel-Exact Canvas 2D SDF Optical Refraction & RGB Dispersion

When you want **true crystal-lens refraction + rainbow chromatic dispersion** on a pill, switch, or badge without booting a WebGL context, render the background into a small offscreen canvas (`willReadFrequently: true`) and refract only pixels inside a Rounded-Box Signed Distance Field (`sdRoundedBox`):

```js
function sdRoundedBox(px, py, bx, by, r) {
  const qx = Math.abs(px) - bx + r;
  const qy = Math.abs(py) - by + r;
  return Math.hypot(Math.max(qx, 0), Math.max(qy, 0)) + Math.min(Math.max(qx, qy), 0) - r;
}

// Inside bounding box of lens: finite-difference SDF normal + RGB dispersion
const eps = 1.5;
const gx = sdRoundedBox(dlx + eps, ly, dBx, dBy, dR) - sdRoundedBox(dlx - eps, ly, dBx, dBy, dR);
const gy = sdRoundedBox(dlx, ly + eps, dBx, dBy, dR) - sdRoundedBox(dlx, ly - eps, dBx, dBy, dR);
const glen = Math.hypot(gx, gy) + 1e-6;
const nx = gx / glen, ny = gy / glen;

const edge = Math.max(0, Math.min(1, 1 + dtDrop / 52));
const bend = 10 + 48 * edge * edge * edge;           // strong edge refraction
const magX = -dlx * 0.16 * (1 - edge * edge);        // subtle center lens magnification
const magY = -ly  * 0.16 * (1 - edge * edge);

// Chromatic dispersion: R bends 1.38x, G 1.00x, B 0.62x
const r = sampleBilinear(src, w, h, x - nx * bend * 1.38 + magX, y - ny * bend * 1.38 + magY, 0);
const g = sampleBilinear(src, w, h, x - nx * bend * 1.00 + magX, y - ny * bend * 1.00 + magY, 1);
const b = sampleBilinear(src, w, h, x - nx * bend * 0.62 + magX, y - ny * bend * 0.62 + magY, 2);

// Fresnel rim + directional top specular + bottom bounce + caustic glow underneath
const fresnel = Math.pow(edge, 2.8);
const topLight = Math.max(0, -nx * 0.45 - ny * 0.89);
const botBounce = Math.max(0, nx * 0.35 + ny * 0.92);
const spec = Math.pow(topLight, 3.2) * fresnel * 210 + Math.pow(botBounce, 2.6) * fresnel * 105;
```

**Performance guard**: Restrict the pixel loop strictly to the lens bounding box (`minX..maxX, minY..maxY`) and pause when offscreen (`IntersectionObserver`).

---

## 4. Signature Card Motion Archetypes (Zero Fade-Cheat)

| Archetype | Core Mechanic | Anti-Slop Detail |
|---|---|---|
| **Opaque Card Swap** (`Card Swap`) | Front card stays **`alpha = 1.0`**, swings out left along a single $C^2$ arc (`x = lerp(x0, x4, s) - 398 * sin(π * u^0.9)`), tilts `rotZ = -14.5 * sin(πu)`, `rotY = 26 * sin(πu)`, and flips `zIndex: u < 0.463 ? 720 : 80` at the exact instant it clears the deck's left silhouette. | **Never** fake card-to-back with `opacity: 0` fade. Support click queuing for rapid taps. |
| **Arc Focus Gallery** (`Arc Carousel`) | Cards ride along a large circle radius; velocity couples a subtle extra tilt (`rotZ`) and slight arc-radius breathing. Center card scales up, levels to `0°`, and sweeps a diagonal glass specular sheen. | Keep keyboard `←`/`→` + pointer drag unified on the same inertial target value. |
| **3D Circular Ring** (`Circular Slider`) | `perspective` + `rotateX(16.5°→25°)` + `rotateY` + `translateZ(R)` with dynamic high-angle tilt during fast drags and calm breathing settle. | Interleave visual art cards and typography/quote cards so the ring has rhythm. |
| **Spotlight Carousel** (`防闪字`) | Center card enlarges into a crisp white gallery frame with caption + CTA pill. | **High-Speed Anti-Flicker**: whenever scroll/scrub velocity exceeds threshold, softly mute center caption & CTA opacity so fast multi-card slides never strobe text. |
| **Liquid Glass Pricing Card** | Pointer-tracked radial refraction highlight across tiers + monthly/annual toggle driving **dual-slot vertical odometer digit wheels** (not instant number replacement). | Highlighted tier carries subtle rim refraction; non-active tiers stay calm. |
| **Tech HUD Hover Card** | Hover lifts card, snaps 4 corner reticle brackets outward, and sweeps a reciprocating accent laser scanline across the surface. | Provide zero-flash light/dark polarity inversion (`mix-blend` or synced CSS custom properties). |

---

## 5. Diffused-Light & Tactile Micro-Controls

1. **Asymmetric Leading/Trailing Dock Pill (前沿先伸出、后沿追上)**:
   Animate `pillLeft` and `pillRight` with **two staggered springs** instead of one rigid `translateX`. When moving right, `pillRight` leads with higher stiffness and `pillLeft` trails behind, organically stretching and snapping into the target tab.
2. **Hold-to-Charge Confirm Button (蓄力发送)**:
   `pointerdown` sinks the pill (`press: 0→1`), sweeps a left-to-right gradient fill with live `%` readout; at `100%` apply a tiny `0.97` micro-recoil; releasing at `100%` morphs into a crisp checkmark (`sent`), releasing early smoothly drains and cancels.
3. **Damped Tick Dial (阻尼刻度旋钮)**:
   42 radial ticks sweeping `1.52π` radians; swept ticks illuminate with a soft iridescent gradient; releasing triggers an underdamped overshoot past target before settling cleanly on the value.
4. **Holographic Foil Pass (全息通行证)**:
   Map normalized pointer tilt (`-1..1`) to **two counter-moving specular bands** (outer card rim + inner circular seal) so the reflection shifts out of phase across the metallic hairline.

---

## 6. Zero-Asset Procedural Web Audio Micro-Foley

Never ship external `.mp3`/`.wav` sound effects for UI interactions. Synthesize tactile foley in ~35 lines of pure Web Audio API (**always muted by default** with an explicit user opt-in toggle, unlocked on first pointer gesture):

```js
// Minimal procedural foley primitives: StereoPanner + short noise burst + pitch-ramped osc
function tone(ctx, out, t0, dur, type, f0, f1, peak) {
  const osc = ctx.createOscillator(), g = ctx.createGain();
  osc.type = type;
  osc.frequency.setValueAtTime(Math.max(20, f0), t0);
  if (f1 && f1 !== f0) osc.frequency.exponentialRampToValueAtTime(Math.max(20, f1), t0 + dur);
  g.gain.setValueAtTime(0.0001, t0);
  g.gain.linearRampToValueAtTime(peak, t0 + Math.min(0.006, dur * 0.2));
  g.gain.exponentialRampToValueAtTime(0.0001, t0 + dur);
  osc.connect(g); g.connect(out); osc.start(t0); osc.stop(t0 + dur + 0.01);
}
```

| Material | Acoustic Recipe (0 external assets) |
|---|---|
| **Apple Soft Click** | `sine` 520→180 Hz (28ms, peak 0.14) + bandpass noise burst @ 2400 Hz (12ms) |
| **Squishy Jelly Pop** | `sine` 210→640 Hz upward chirp (55ms, peak 0.18) + soft secondary bubble @ +35ms (380→760 Hz) |
| **CNC Metal Toggle** | `triangle` 1650→920 Hz (18ms) + `square` 3200→1900 Hz (9ms, peak 0.08) + highpass noise @ 4200 Hz |
| **Liquid Glass Chime** | Dual detuned `sine` harmonics 1318 Hz + 1976 Hz (140ms exponential tail, peak 0.10) |
| **Mechanical Split-Flap** | Bandpass noise snap @ 1800 Hz (16ms) + low `triangle` thud 160→75 Hz (32ms) |
| **Typewriter / Piano Key** | Hard noise transient (8ms) + harmonic bell/chord (`E♭` major pentatonic) |

---

## 7. Pairing Tactile Physics to Selected Design Worlds

- `liquid-glass-ios27` → Canvas 2D SDF Optical Refraction + RGB Dispersion + Liquid Glass Chime
- `clay-toybox` → Volume-Conserving Squishy Jelly + Inertial Inner Bubble + Jelly Pop
- `hardware-synth` → CNC Metal Toggle + Damped 42-Tick Dial + Metal Detent Click
- `neo-brutal-pop` → Stepped Comic Speedlines + Hard-Shadow Stamp + Split-Flap Snap
- `arcade-crt` → Low-Res Nearest-Neighbor Quantized Motion (`imageSmoothingEnabled = false`) + 8-bit Chip Blip
- `maison-noir` / `darkroom-filmstrip` → C² Opaque Card Swap + Spotlight Anti-Flicker Carousel + Holographic Foil Pass
- `warm-editorial-calm` / `washi-sumi` → High-Damping Apple Spring + Asymmetric Dock Pill (silent by default)
- `hk-neon-night` → Ballast hum at 100 Hz (twice HK's 50 Hz mains) gated in sync with the CSS strike keyframes + highpass "tink" per strike + rain bed; toggle 聲 開/關
- `art-deco-gilded` → Vibraphone E♭maj9 (sine + 4× partial, 5.6 Hz tremolo LFO on the gain) spread across the sunburst rays at the same 45 ms stagger as the gilt; toggle 乐声 ON/OFF
- `swiss-international` → Grid reveal = CNC Metal Toggle (pitch ×0.78 when the grid turns off) + section index = Mechanical Split-Flap; toggle Ton 0/1
- `dunhuang-mural` → Silk air: looped noise → bandpass (700 → 3300 Hz) whose gain follows pointer speed over the verlet ribbons + bronze bell niches (inharmonic partials 1 · 2.76 · 5.4 · 8.93, pentatonic 宫商角徵羽); toggle 声 闭/启
- Rules for all four: muted until the toggle is pressed (the press unlocks the AudioContext), suspend on `visibilitychange`, ramp beds to 0 when their set piece scrolls offscreen, zero audio files.
