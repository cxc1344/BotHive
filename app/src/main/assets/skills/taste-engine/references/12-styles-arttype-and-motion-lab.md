# 12 · Art typography and motion studies

## 1. Choose for the brief

Use `node scripts/choose.mjs --catalog`. Read `references/17-choosing-a-style.md` for ambiguity and original candidate sketches. Use the live specimens for calibration or an explicit request to browse the collection.

## 2. Style index

Use the IDs from `data/styles.json`. Each record provides a working specimen, structural signatures, visual tokens, mobile composition and proof action. The catalog is the source of truth for IDs and counts.

## 3. 10 High-Craft Art-Typography Recipes (Pure CSS / SVG, Zero Slop)
1. **Outline-to-Fill Kinetic Stroke (镂空描边填充字)**: `-webkit-text-stroke: 1.2px currentColor; color: transparent;` transitioning smoothly to solid ink on hover/scroll progress.
2. **Masked Curtain Line-Rise (遮罩逐行升起大字)**: Wrap each line in `overflow: hidden` and lift `translateY(105%) -> 0` with `55ms` stagger.
3. **Variable Font Optical Weight Wave (可变字体呼吸字重)**: Animate `font-variation-settings: "wght" 320 -> 720` smoothly across hover/scroll on variable fonts (Geist / Inter / Newsreader).
4. **Risograph Dual-Channel Offset Type (孔版双色错位叠印字)**: `text-shadow: 2.5px 2px 0 rgba(255, 83, 53, 0.45)` paired with deep indigo ink `#17204A` on cream stock.
5. **Restrained Specular Sheen Sweep (金属掠射单次扫光字)**: A single calm diagonal light band (`background-size: 220%`) sweeping once across dark metallic display headlines on entry (never looping rainbow!).
6. **Vertical CJK Colophon + Seal Stamp (东方竖排题签与朱砂印)**: `writing-mode: vertical-rl; letter-spacing: 0.14em;` paired with a crisp `#B83B2A` square seal badge (`2px` border, `2px` radius).
7. **Kinetic Scramble / Matrix Decode (字符解码跳变字)**: Short `240ms` monospace character resolve on hover/reveal for technical hero labels (`tabular-nums` prevents width jitter).
8. **SVG `<textPath>` Circular Stamp (环形印章绕排字)**: Slow `28s` ambient rotation (`animation: spin 28s linear infinite` — paused on hover & disabled under `prefers-reduced-motion`).
9. **Optical Adaptive Ink (`mix-blend-mode: difference`)**: High-contrast editorial headline that inverts cleanly as photographic or dark cards scroll beneath it.
10. **Focal Blur-to-Sharp Reveal (光学焦深虚实聚焦大字)**: `filter: blur(8px); opacity: 0; transform: translateY(8px)` resolving cleanly to `blur(0)` in `420ms cubic-bezier(0.16, 1, 0.3, 1)`.

---

## 4. 12 Next-Gen GPU Motion Recipes (All Respect `prefers-reduced-motion`)
1. **Localized 3D Cursor Pressure Depression**: `rotateX = -ny * 5.5deg`, `rotateY = +nx * 5.5deg`, deeper on `pointerdown`, elastic spring release.
2. **Cross-Device Dual-Layer 1px Masked Border Glow**: Desktop continuous hover + mobile `pointerdown` fingertip `is-touch-pulse` flash (zero sticky hover).
3. **Magnetic Primary CTA Pull**: `±9px` proximity pull on fine pointers with `420ms` spring snapback.
4. **Gooey Liquid Island SVG Morph**: `feGaussianBlur` + `feColorMatrix` surface-tension pill merge/split.
5. **Scroll-Linked Sticky Deck Stack**: Cards pin and gently scale (`1 -> 0.94`) as the next card glides over them (`position: sticky` + scroll progress).
6. **Rubber-Band Overscroll / Pull Physics**: Logarithmic resistance `d / (1 + d * 0.004)` when pulling past bounds, snapping back with damped spring.
7. **Momentum Throw & Edge Bounce**: Capture release velocity `vx/vy` on card swipe and coast with exponential friction (`v *= 0.92`) before settling.
8. **1px Optical Ripple Ring**: On tap/click, expand a thin `1px` concentric border ring from tap coordinates (`scale(0.2) -> 1.8`, `opacity: 0.5 -> 0`, `420ms`).
9. **Odometer / Slot-Machine Number Roll**: Vertical digit strip (`tabular-nums`) rolling smoothly to target KPI values on viewport entry.
10. **3D Physical Flip Card**: `transform-style: preserve-3d` + `backface-visibility: hidden` with 45ms specular highlight shift across the flip apex.
11. **SVG Path Draw-In (`stroke-dashoffset`)**: Crisp hairline diagrams & signature marks drawing themselves smoothly in `650ms` ease-out.
12. **Focal Stage Recede (`kitDim`)**: Background stage scales to `0.965` and softly dims whenever a hero detail panel unfolds.

---

## 5. Crystal Ice-Cube Optical Formula (`aqua-ice-cube` · Pantone 2027 Aqua Splash)
Inspired by **Pantone 14-4812 Aqua Splash** (`#85C7C9` / `#D9F2F2` sunlit pool caustics + `#0B393E` high-contrast sea-glass ink):
- **Thick Faceted Ice Bevel**: Combine a crisp white top-left inner bevel (`inset 2px 3px 7px rgba(255,255,255,0.95)`) with a cool aqua bottom-right refractive edge (`inset -3px -4px 10px rgba(38,130,138,0.28)`), `backdrop-filter: blur(14px) saturate(165%) brightness(1.05)`, and a translucent **aqua-tinted water shadow** (`0 16px 34px -8px rgba(11,76,84,0.22)` — never muddy black!).
- **Buoyant Water-Dip Physics**: On hover/press, dip the cube into the water (`translateY(3px)` + localized 3D cursor pressure), fire a thin `1px` concentric water-ripple ring from the tap point, and bob back with buoyant overshoot (`cubic-bezier(0.34, 1.56, 0.64, 1)`).
