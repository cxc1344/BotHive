# 02 · Big-Tech Web Layout Blueprints

Never invent chaotic ad-hoc layouts. Pick **ONE** layout grammar that matches the product's actual category, and enforce its structural discipline across the entire site.

## Archetype Matrix

| Archetype | Best For | Canvas & Surface | Grid & Rhythm | Signature Structural Move |
| :--- | :--- | :--- | :--- | :--- |
| **1. Anthropic / Claude Editorial** | AI tools, writing, research, knowledge products | Warm paper `#F7F5F0` + deep ink `#181816` + 1 terracotta/sage accent | 12-col asymmetric editorial grid; generous `100–140px` section cadence; `62ch` prose measure | Asymmetric split hero (headline + live interactive prompt/canvas on right), crisp `1px` rules instead of heavy cards |
| **2. Apple Product Stage** | Consumer hardware, flagship apps, spatial/visual products | Pure light `#FBFBFD` or deep obsidian `#000000` stage; high-contrast product isolation | Full-bleed viewport chapters (`1 section ≈ 1 screen`); modular Bento spec grid with `24–28px` concentric radii | Oversized product visual anchors the fold; scroll-linked reveal chapters; Liquid Glass strictly on floating controls |
| **3. Linear Precision Dark** | Developer tools, issue trackers, technical SaaS | Near-black `#0A0B0D` + subtle radial top spotlight (`rgba(255,255,255,0.04)`) + `#141518` surfaces | Ultra-crisp `1px` hairline structural grid (`rgba(255,255,255,0.08)`), compact keyboard-first density | Real product UI frame tilted or framed cleanly with live keyboard shortcuts (`⌘K`), zero marketing fluff |
| **4. Vercel Swiss Grid** | Infrastructure, frameworks, design systems, CLIs | Crisp `#FAFAFA` / `#000000` monochrome with surgical accent dots | Exposed architectural grid lines (full-bleed vertical & horizontal `1px` hairlines dividing cells), strict geometric alignment | Edge-to-edge modular cells with zero gutter slop; interactive terminal/code blocks right inside the grid |
| **5. Stripe Modular Flow** | Fintech, APIs, developer platforms, payments | Clean white `#FFFFFF` alternating with cool slate `#F6F9FC` bands | Strict 12-col container (`max-width: 1080–1200px`), equal left/right edges, 2-column narrative + live interactive code/widget | Interactive live widget (real state changes, not static mockups) paired with concise left-aligned engineering copy |
| **6. Raycast / Craft Dense Utility** | Power-user desktop apps, productivity hubs, local-first tools | Smoked graphite `#111214` with subtle inner top-edge highlights (`inset 0 1px 0 rgba(255,255,255,0.08)`) | Compact command-palette-inspired cards, high signal-to-noise ratio, crisp `12px` mono shortcut keycaps | Live interactive command bar or instant interactive playground above the fold |

## Non-Negotiable Layout Rules (All Archetypes)
1. **Equal Outer Edges**: The navbar, hero content, feature grids, and footer share the exact same outer horizontal alignment rails (`max-width` + symmetric padding).
2. **One Section Per Viewport**: On `1440×900`, the hero stands cleanly on screen 1 without the next section's heading awkwardly peeking in; each major section owns its vertical rhythm cleanly.
3. **Asymmetry Over Generic 3-Column Symmetry**: Prefer `7:5` splits, `2fr 1fr` Bento grids, or numbered editorial rows over repeating 3 identical centered icon cards.
4. **Concentric Border Radii**: Whenever a rounded element sits inside a rounded container with padding `P`, enforce `R_outer = R_inner + P` (e.g., `12px` inner card + `8px` padding → `20px` outer shell).
5. **Optical Typography Scale**:
   - Display Hero: `clamp(2.5rem, 5vw, 4.5rem)`, `line-height: 1.04`, `letter-spacing: -0.035em`.
   - Section H2: `clamp(1.75rem, 3vw, 2.75rem)`, `line-height: 1.12`, `letter-spacing: -0.025em`.
   - Body: `15px–17px`, `line-height: 1.6`, max width `58–68ch`.
   - Metadata / Kicker / Numbers: `12px–13px` monospace with `font-variant-numeric: tabular-nums`.

6. **Mobile CSS Grid Anti-Clipping Law (`min-width: 0`)**: Every direct child of a CSS Grid container (`grid > *`) MUST set `min-width: 0; max-width: 100%`, and inline `<code>` / CLI boxes must wrap or scroll internally so long commands never blow out mobile viewports past `100vw`.

7. **Strict Information Architecture & Multi-Product Separation (分类明确铁律)**: Never dump two or more distinct products, tools, or unrelated modules into one endless vertical landing scroll. For personal studios or multi-product sites, build a clean **Overview Directory** + **dedicated per-product views/pages** connected by a persistent top-bar category switcher, URL hash/route deep links (`#overview`, `#product-a`, `#product-b`), and smooth View Transitions so each page carries one crisp, focused narrative.
