# 04 · Apple iOS 27 Liquid Glass — Deep Static & Motion Specification

> Grounded in Apple's Liquid Glass HIG & iOS 27 (2026) refinements: **more uniform refraction, deeper edge darkening, stronger specular diffusion, and the continuous Clear ↔ Default ↔ Tinted user transparency slider.**

## 1. Architectural Placement Law (Where Glass Belongs — and Where It Does NOT)
Liquid Glass is a **floating functional material layer** suspended above content—never a generic card background.
- **USE Liquid Glass on**: Floating navigation bars, tab bars, floating toolbars, pill/capsule action controls, compact media/HUD controls, and transient interactive control clusters.
- **DO NOT use Liquid Glass on**: Long-form article bodies, dense data tables, standard content list rows, or nested glass-on-top-of-glass stacks (double refraction destroys legibility and tanks GPU fill-rate).
- **Scroll-Edge Separation (iOS 27 HIG)**: When scrolling content passes underneath a top toolbar or bottom tab bar, apply an automatic soft gradient scrim / edge separation (`scrollEdgeEffect` in SwiftUI/UIKit; subtle masked backdrop scrim on Web) so toolbar controls stay crisp even over chaotic text or bright photos.

## 2. iOS 27 Static Optical Anatomy (The 5 Layers of Real Liquid Glass)
Plain `background: rgba(255,255,255,0.2); backdrop-filter: blur(12px)` is **frosted plastic**, NOT Liquid Glass. Authentic iOS 27 Liquid Glass combines five distinct optical layers:

1. **Continuous Optical Spectrum (`Clear ↔ Default ↔ Tinted`)**:
   - In iOS 27, Apple replaced the binary Clear/Tinted toggle with a **continuous Transparency Slider** (`Settings > Appearance > Liquid Glass`):
     - **Clear (`0.0`)**: Maximum optical pass-through (`alpha ~0.16–0.24`, `blur(14px) saturate(165%)`), reserved for rich media/photo backdrops with adaptive scrims.
     - **Default (`0.5`, Apple Midpoint)**: Balanced legibility + vibrant light bleed (`alpha ~0.42–0.52`, `blur(20px) saturate(180%)`).
     - **Tinted (`1.0`)**: High-diffusion frosted legibility (`alpha ~0.72–0.84`, `blur(28px) saturate(140%)`), safe over dense text or bright photography.
2. **Edge Refraction & Darkening (iOS 27 Upgrade)**:
   - Real curved glass bends light near its perimeter, creating a **subtle darker inner-rim contrast band** (which iOS 27 strengthened for legibility) paired with a crisp directional specular rim highlight.
3. **Directional Specular Rim & Inner Diffusion**:
   - Dual-layer inset rim: bright top-left specular catchlight (`inset 0 1px 0.5px rgba(255,255,255,0.75)`) + soft bottom-right bounced fill (`inset 0 -1px 1px rgba(255,255,255,0.22)`) + subtle dark outer edge hairline (`0 0 0 0.5px rgba(0,0,0,0.12)` in light mode).
4. **Optical Lensing (Edge Bending)**:
   - On Web, approximate curved perimeter lensing on hero/pill controls using an **SVG `<feDisplacementMap>`** filter with a radial-edge normal map (neutral displacement `128` in the center so text stays razor-sharp; gentle radial bend only along the outer perimeter). Never ripple the text foreground—apply lensing only to the glass backdrop layer!
5. **Environmental Color Infusion**:
   - Glass subtly picks up the hue and luminance of content passing behind it (`backdrop-filter: saturate(170–190%) brightness(...)`) and dynamically shifts foreground ink (`#111317` vs `#F8FAFC`) to maintain WCAG AA (`≥4.5:1`) contrast.

## 3. iOS 27 Liquid Glass Motion & Morphing Physics
Static glass is only half of Liquid Glass. Its signature identity comes from **fluid, light-reactive motion**:
- **Interactive Touch/Pointer Illumination (`.interactive()`)**:
  - On `pointerdown` / hover, the glass capsule exhibits a **localized specular sheen** tracking the pointer coordinates (`radial-gradient` light spot constrained inside the rim) and a **micro-elastic scale + stretch** (`scale(1.03)` on focused lift or `scale(0.97)` on firm press).
- **Fluid Shape Morphing (`GlassEffectContainer` + `glassEffectID`)**:
  - When a button expands into a toolbar, menu, or pill group, it **does not fade out and fade in**—the glass boundary continuously morphs its `border-radius`, dimensions, and position via spring physics (`stiffness: 400, damping: 30`) while inner icons crossfade cleanly.
- **Interruptible Velocity-Preserving State Changes**:
  - Rapidly tapping a glass toggle or dragging a glass slider mid-morph immediately redirects the spring from its live interpolated frame without snapping.

## 4. Native SwiftUI Reference (iOS 26/27+)
```swift
GlassEffectContainer(spacing: 24) {
    HStack(spacing: 16) {
        Button("Search", systemImage: "magnifyingglass") { /* ... */ }
            .buttonStyle(.glass)
            .glassEffectID("search", in: ns)

        if isExpanded {
            TextField("Ask anything...", text: $query)
                .padding(.horizontal, 14)
                .glassEffect(.regular.interactive(), in: .capsule)
                .glassEffectID("input", in: ns)
        }
    }
}
```

## 5. Production Web CSS + Accessibility Overrides (Mandatory)
```css
:root {
  /* 0 = Clear, 0.5 = iOS 27 Default, 1 = Tinted */
  --lg-tint: 0.5;
  --lg-bg-alpha: calc(0.18 + var(--lg-tint) * 0.58);
  --lg-blur: calc(14px + var(--lg-tint) * 14px);
  --lg-sat: calc(185% - var(--lg-tint) * 35%);
}

.liquid-glass {
  position: relative;
  border-radius: 999px;
  background: rgb(255 255 255 / var(--lg-bg-alpha));
  backdrop-filter: blur(var(--lg-blur)) saturate(var(--lg-sat));
  -webkit-backdrop-filter: blur(var(--lg-blur)) saturate(var(--lg-sat));
  border: 0.5px solid rgb(255 255 255 / calc(0.45 + var(--lg-tint) * 0.25));
  box-shadow:
    inset 0 1px 0.5px rgb(255 255 255 / 0.78),
    inset 0 -1px 1px rgb(15 23 42 / 0.08),
    0 10px 30px -8px rgb(15 23 42 / 0.18),
    0 0 0 0.5px rgb(15 23 42 / 0.09);
  transition: transform 280ms cubic-bezier(0.22, 1, 0.36, 1), box-shadow 220ms ease;
}

/* Mandatory iOS 27 Independent Accessibility Overrides */
@media (prefers-reduced-transparency: reduce) {
  .liquid-glass {
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
    background: #f5f5f7;
    border-color: rgba(0, 0, 0, 0.16);
  }
}

@media (prefers-contrast: more) {
  .liquid-glass {
    background: #ffffff;
    color: #000000;
    border: 1.5px solid #000000;
  }
}
```


## 6. Dual-Axis Multi-Item Liquid Glass Card Stack (上下 / 左右双模式液态玻璃堆叠规范)
When displaying multiple concurrent notifications, AI generation cards, media items, or stacked alerts, **do not dump a noisy vertical list**—collapse them into an interactive **iOS 27 Liquid Glass Card Stack**:
- **3-Layer Visible Depth Cap (GPU Redline)**: Render at most **3 visible glass layers** in collapsed state (excess items collapse into a crisp `+N more` counter pill) so `backdrop-filter` never tanks mobile GPU fill-rate.
- **Depth Stepping**:
  - Card 0 (Front): `transform: translateY(0) scale(1); opacity: 1; z-index: 3;`
  - Card 1 (Mid): `transform: translateY(12px) scale(0.95); opacity: 0.86; z-index: 2;`
  - Card 2 (Back): `transform: translateY(24px) scale(0.90); opacity: 0.70; z-index: 1;`
- **Spring Fan-Out Expansion**: On click/tap, expand all cards smoothly into a clean vertical stack (`gap: 10px`, `scale(1)`) using `cubic-bezier(0.22, 1, 0.36, 1)` (`300ms`) or critically damped spring (`stiffness: 380, damping: 32`), allowing instant collapse or mid-flight interruption.

- **Sleek Proportions & Generous Concentric Radii**: Floating pills and notification cards must stay slim (fixed compact height `54–60px` for notification cards, `40–44px` for floating docks/search pills) with smooth Apple-like curvature (`border-radius: 24px` for cards, `999px` for pills) and `white-space: nowrap; text-overflow: ellipsis` to prevent awkward vertical bloat or card-to-card overlap.
- **Two First-Class Stacking Modes (Pixel-Aligned)**:
  - **Vertical Stack (上下堆叠 — 顶卡锚定不动)**: Card 0 (top/primary) MUST stay strictly pinned at `translate3d(0, 0, 0) scale(1)` across both collapsed and expanded states—NEVER jumping vertically! Only the cards beneath it expand downward (`0 -> 64px -> 128px`, fixed compact `54px` height, `24px` radius) with elastic overshoot (`cubic-bezier(0.34, 1.38, 0.64, 1)`).
  - **Horizontal / Diagonal Perspective Stack (左右纵深主卡堆叠)**: Primary card (`主`) sits in front at full scale (`0, 0, scale(1)`), while trailing cards step back toward the upper-left with progressive scale-down and gentle perspective tilt (`translate3d(-24px, -14px, 0) scale(0.92) rotate(-3deg)` → `-46px, -26px, scale(0.84) rotate(-6deg)` → `-66px, -36px, scale(0.76) rotate(-9deg)`). Clicking fans them out horizontally with elastic spring recoil, and tapping any trailing card promotes it smoothly to the front.

- **Expanded Partial-Overlap Continuity (展开态仍保留轻量重叠压边)**: Even when expanded, stacked glass decks should NOT break into cold disconnected boxes—retain a subtle `10–18%` edge overlap (keeping text strictly in the unobstructed zone) so the tactile stacked depth persists in both collapsed and expanded states.
- **Side-Deck Fly-Out & Fade-In Cycling (侧面堆叠点下一张：前卡飞走 + 尾卡渐隐浮出)**: In diagonal/side stack mode, clicking any trailing card (or "Next") launches the front primary card smoothly off-stage (`translate3d(130px, 34px, 0) rotate(10deg) scale(0.92); opacity: 0`), springs every remaining card forward one slot (promoting the next card to primary), and gently fades the incoming back card into the top-left slot (`opacity 0 -> 0.72`, `scale(0.76) -> 0.84`, subtle `blur(4px) -> 0`).

## v5 correction: what NOT to do (the "AI gradient" trap)
Blurred pink/orange/teal blobs drifting behind frosted cards is the cliché, and it is not liquid glass. Glass only reads as glass when (1) there is **crisp content behind it** (posterised flat colour bands, hairline linework, type, photography) and (2) the **edges bend that content** — use `backdrop-filter:url(#lens)` with an `feDisplacementMap` fed by a bezel-only map (see `assets/styles/liquid-glass-ios27.html`, Chromium; fall back to `blur(14px) saturate(1.3)` elsewhere). Add a specular rim (inset 1.5px white box-shadow), a faint dark tint for legibility, and let the big numerals sit directly on the scene instead of in cards. No CSS gradients, no aurora, no glass-on-glass.
