# 09 · Honest Dashboards, Crisp 1x SVG Icons & Progressive Blur Craft

Distilled from 127 shipped production dashboards, pixel-grid icon engineering, and modern optical CSS treatments.

---

## 1. Honest Analytics & Dashboard Rules (Zero Fake-Smart Charts)
Before drawing a single KPI card, name **the 1 core question** the screen answers and choose only **3–6 numbers** that answer it:

1. **No Alarmist Small-Base Percentages**: When a metric drops from `1` to `0`, NEVER flash a terrifying crimson `-100%`. Display a quiet muted label (`was 1` / `上期 1`).
2. **No Distorted Geometry**:
   - Ban **trapezoid funnels** (their area distorts conversion ratios) → use aligned **horizontal step bars** highlighting the worst drop-off step with its concrete action beside it.
   - Ban **oversized radial speedometer gauges** → use compact **bullet graphs** (actual bar + target tick + quiet muted range bands).
3. **Color & Series Discipline**:
   - Maximum **6 distinct series** in any stacked chart; roll the long tail into a single neutral `Other` bucket.
   - Use **round axis ticks** (`0, 1k, 2k`, never `0, 1,402, 2,103`).
   - Put color **only where action is needed** (e.g., a warm amber/terracotta alert on below-target outliers); keep baseline data calm monochrome/neutral.
4. **Concise KPI Tiles & Tooltip Context**:
   - Never stuff a full paragraph under every KPI number. Show the primary figure + compact delta + one-word baseline (`vs 7d`), and tuck explanatory copy into an accessible tooltip/popover.
5. **Wide-Screen & Mobile Adaptation**:
   - On ultrawide monitors (`≥1600px`), expand grid columns cleanly instead of floating a narrow column in empty space.
   - On mobile (`390px`), avoid cramped horizontal-scrolling tab strips where a compact segmented control or clean 2-row grid works better.
   - Replace raw `<input type="date">` browser defaults in custom SaaS UIs with a clean range popover (`7d / 30d / Custom` + clear Apply state).

---

## 2. Crisp 1x SVG Icons (Zero Half-Pixel Blur)
AI-generated inline SVGs frequently look fuzzy or mismatched across a page:
- **Integer Grid**: Draw line icons on an exact `24×24` `viewBox` with consistent `stroke-width` (`1.5` or `1.75`), `stroke-linecap="round"`, `stroke-linejoin="round"`.
- **Ban Fractional Transforms on Icons**: Never center an icon (or its parent) with `transform: translate(-50%, -50%)` on odd-pixel boxes — subpixel offsets destroy ~30% of crisp 1x stroke pixels. Always center icons with `display: inline-flex; align-items: center; justify-content: center` or CSS Grid.
- **Same-Hand Consistency Check**: Audit all icons on a page side-by-side to ensure identical stroke weight, corner radius, and optical padding (`2px` safe inset inside `24×24`).

---

## 3. Apple-Grade Progressive Blur & Layered Natural Shadows
- **Progressive Edge Blur** (seamless fade under sticky headers or floating bottom bars instead of a harsh 1px divider cut):
  ```css
  .progressive-blur-top {
    position: fixed;
    top: 0; left: 0; right: 0;
    height: 84px;
    pointer-events: none;
    z-index: 45;
    backdrop-filter: blur(16px) saturate(140%);
    -webkit-backdrop-filter: blur(16px) saturate(140%);
    mask-image: linear-gradient(to bottom, rgba(0,0,0,1) 0%, rgba(0,0,0,0.82) 48%, rgba(0,0,0,0) 100%);
    -webkit-mask-image: linear-gradient(to bottom, rgba(0,0,0,1) 0%, rgba(0,0,0,0.82) 48%, rgba(0,0,0,0) 100%);
  }
  ```
- **3-Layer Natural Elevation Shadows** (replaces muddy single `box-shadow: 0 10px 30px rgba(0,0,0,0.2)`):
  ```css
  box-shadow:
    0 1px 1px rgba(0, 0, 0, 0.04),   /* contact shadow */
    0 6px 16px rgba(0, 0, 0, 0.06),  /* key directional shadow */
    0 18px 38px rgba(0, 0, 0, 0.05); /* soft ambient dispersion */
  ```
- **Zero-Latency Optimistic UI**: For likes, toggles, copy buttons, and filters, update visual state on `pointerdown` / `click` immediately (0ms perceived latency) with calm confirmation, reverting gracefully only if an async request fails.
