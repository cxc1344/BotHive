# 17 · Choosing a style (agent decides; user decides only when you are unsure)

A random dealer picks styles that are far apart, not styles that FIT. v5.1 moves the choice to you.

## 1. Read the brief as three lines
- **Subject**: what is it? (tea house, API gateway, children's toy, photography portfolio…)
- **Audience**: who looks at it, on what device, in what mood?
- **Feeling**: the user's adjectives (安静 / 炫技 / 可信 / 好玩 / 国风…). 炫技 / 强力 / wow ⇒ `energy: loud`.

## 2. Match against `choose.mjs --catalog`
Each style lists `best_for`, `avoid_for`, `mood`, `set_piece`. A style fits when the subject is in `best_for` and nothing in `avoid_for` applies.
Typical mappings: 国风/书画/茶墨/博物馆/非遗/诗词 → `ink-guofeng` (Chinese) or `washi-sumi` (Japanese, calmer); 开发者工具 → `mainframe-terminal` / `blueprint-draft` / `warm-editorial-calm`; 儿童 → `clay-toybox`; 时装/珠宝 → `maison-noir`; 摄影/影像 → `darkroom-filmstrip`; iOS 系统感 → `liquid-glass-ios27`.

## 3. Confident or not?
**Confident** = the user named a style/feel, or exactly one style clearly fits and none of its `avoid_for` applies.
→ `choose.mjs --pick <id> --confidence high --why "<subject + audience + reason>"`

**Not confident** = ≥2 plausible, vague brief, or the user wants to compare.
→ choose 2–4 candidates with ≥3 differing axes (a calm one next to a loud one, a light one next to a dark one).

## 4. Candidate sketches must be made fresh, by you
- One screen each (the hero, desktop 1440×900 and phone 390×844), using the **user's real content** (name, headline, a line of copy).
- Built from scratch in that style's world: apply its material, palette logic, type, one honest set piece. Not a specimen, not a library screenshot, not a swatch card. Different models make different things; the user is choosing what YOU can deliver.
- Keep each sketch small (≈60–150 lines) but real: local fonts, no network, no JS errors, no overflow.
- `choose.mjs --sketch` rejects: a specimen copy (diverge), a page that lacks half of the claimed style's signatures, blank/error/overflowing pages, two candidates <3 axes apart.
- Send `taste-choice/candidates.png` to the user and ask once (AskUserQuestion with the labels). Wait. Then `--confirm <id> --by user`.
- The sketch you built for the winning style may be grown into the final page — that is allowed and efficient.

## 5. After the choice
`deal.mjs --style <id>` gives the spec and the originality mutations; write the concept sentence; build; qa (phone + desktop); style-check; diverge; slop-check. The Stop hook verifies the choice record and that the finished page really applies the chosen style.
