# 10 · Awwwards Micro-Interactions, Real-Browser Visual QA & 60+ Component Craft

Distilled from Studio Freight / Locomotive / Vercel Web Interface Guidelines & Microsoft's Web Design Reviewer loop.

---

## 1. Signature High-Craft Micro-Interactions
1. **Magnetic Buttons (磁吸按钮)**:
   - On `(hover: hover) and (pointer: fine)` with `prefers-reduced-motion: no-preference`, gently pull primary CTA pills toward the cursor (`tx = dx * 0.22`, `ty = dy * 0.22`, clamped to `±10px`) while hovered, then spring back (`420ms cubic-bezier(0.34, 1.48, 0.64, 1)`) on `pointerleave`. Never magnetize dense inline text links or table buttons.
2. **Gooey Liquid Island Morph (灵动岛粘液融合)**:
   - Wrap two merging pills/badges in an SVG filter container (`feGaussianBlur stdDeviation="8"` + `feColorMatrix values="1 0 0 0 0  0 1 0 0 0  0 0 1 0 0  0 0 0 20 -9"`) so expanding/splitting islands exhibit organic surface-tension cohesion before snapping cleanly apart.
3. **Right-Click Brand Logo Menu (大厂隐藏彩蛋)**:
   - Intercept `contextmenu` on the navbar `.brand` logo to reveal a compact Liquid Glass popover offering **Copy Logo SVG**, **Download Logo**, and **Copy Brand Palette** — zero visual clutter until right-clicked.

---

## 2. Real-Browser 1440px + 390px Visual Review Loop
Never ship on static code reading alone. Run a 4-step visual review cycle on desktop (`1440px`) and mobile (`390px`):
1. **Overflow Check**: Verify `document.documentElement.scrollWidth <= window.innerWidth` on every view/tab (zero accidental horizontal scrollbars).
2. **Header & Anchor Clearance**: Ensure anchored sections set `scroll-margin-top: 84px` so sticky headers never slice section titles.
3. **Resilient Copy Stress**: Confirm short, medium, and long strings (plus CJK + English switches) never clip buttons or break card grids (`min-width: 0; max-width: 100%`).
4. **Complete State Matrix**: Every interactive data view must explicitly design **Empty**, **Loading (1:1 skeleton)**, **Error (with retry)**, and **Populated** states — zero dead-end screens.

---

## 3. 60+ Component Craft Rules (Vercel Web Interface Guidelines)
- **Tabular Figures**: Always apply `font-variant-numeric: tabular-nums` to KPIs, prices, timestamps, progress counters, and table columns so numbers never jitter horizontally.
- **Shield Brand Names from Auto-Translate**: Add `translate="no"` to brand names, product names, CLI commands, and code tokens so browser translation never mangles them.
- **Glue Units & Shortcuts**: Use non-breaking spaces (`&nbsp;`) inside `10&nbsp;MB`, `⌘&nbsp;+&nbsp;K`, and `iOS&nbsp;27` so paired tokens never split across two lines.
- **Hue-Consistent Shadows & Borders**: On tinted or warm-paper surfaces, tint shadows and hairline borders toward the surface hue (`rgba(24, 24, 22, ...)` instead of cold `#000` or muddy grey).
- **Accessible Semantics First**: Use native `<button>`, `<a>`, `<dialog>`, `<label>` before `aria-*`; give icon-only buttons descriptive `aria-label`; hide decorative SVGs with `aria-hidden="true"`.
