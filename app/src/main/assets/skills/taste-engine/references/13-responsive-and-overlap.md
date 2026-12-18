# 13 · Responsive is re-architecture (and how overlap really happens)

**Rule:** at ≤860px, redesign the layout into a vertical flow. Do not shrink the desktop composition.

## The traps that cause overlapping text
- `flex:1 1 0` + `min-height:0` inside a parent with `height:auto` → child collapses to 0, siblings paint over it. Give stacked children `flex:none` or normal flow.
- Absolutely-positioned "info cards" that fit at 1440px but sit on the headline at 390px → switch to `position:relative` in the mobile block.
- Horizontal film / pinned scroll sections: on mobile convert to a vertical list. Keep the effect as a small touch-friendly variant (scroll-snap) only if it cannot trap the page.
- `100vh` → `100svh` (mobile browser chrome). Fixed headers need `padding-top` on the content.
- Huge display type: `clamp(min, vw, max)` where min fits the longest word at 390px. Add `text-wrap:balance`; Chinese titles need `word-break:keep-all` off and `line-break:strict`.
- Vertical writing (`writing-mode`) needs an explicit `height` on mobile.
- Charts render at real pixel size; never `preserveAspectRatio="none"`.
- Letter-spaced uppercase text overflows first — reduce tracking on mobile.

## Proof
`node scripts/qa.mjs page.html --viewports 360x800,390x844,768x1024,1440x900` walks the paint stack with `elementsFromPoint` and reports text covered by an opaque sibling, clipped by an ancestor, or overflowing the viewport. 0 errors is the bar; open the screenshots too.
