# 11 · GPT / Codex / Dots Bold Override & Anti-Convergence Constitution

Distilled from `huashu-design` (Look Ledger + Physical Object Metaphors), `nothing-design-skill` (Subtract Don't Add / Color as Event), and `gpt-taste` (Forced Layout Variance & Motion Dials) — specifically engineered to cure **GPT / Codex / Dots's overly safe, conservative UI defaults**.

---

## 1. Why GPT / Codex Ships "Boring Safe UI" — And How to Break It
GPT and Codex excel at code correctness and strict instruction following, so without a bold Art Direction Contract they converge to the safest statistical median (flat boxes, centered hero + 3 icon cards, default borders, zero motion). **Never give GPT vague advice like "make it modern."** Instead, lock three hard dials before coding:
- `DESIGN_VARIANCE = 8 / 10` (asymmetric editorial splits, triptychs, full-bleed product stages — ban generic centered 3-card grids)
- `MOTION_INTENSITY = 8 / 10` (localized cursor pressure, mobile touch-pulse border glow, elastic spring overshoot, 45ms follow-through)
- `VISUAL_DENSITY = 5 / 10` (generous breathing room, crisp hairlines, zero cluttered walls of text)

## 2. Mandatory Pre-Flight Dealing (`scripts/deal.mjs --bold --record`)
Before writing a single line of HTML/CSS/TSX in GPT, Codex, or Dots:
1. Run `node "<skill-root>/scripts/deal.mjs" --brief "<user request>" --bold --record`.
2. It reads the persistent **Look Ledger** (`~/.taste-engine-ledger.json`) to ensure you NEVER repeat the same layout, polarity, or typography from the last 4 builds.
3. Obey the dealt `hero_layout`, `material_stage`, `typography`, and `mandatory_signature_moments` strictly — do NOT silently drift back to a safe centered white box.

## 3. Four Anti-Convergence Design Laws
1. **Real-World Physical Metaphor First** (from `huashu-design` 90 Apple Design Award studies): Before drawing any App or tool screen, state in 1 sentence what this domain looks like in physical reality (e.g., a recipe app → an editorial cookbook page with margin notes; an audio tool → a machined aluminum deck with tactile detents).
2. **Borrow One Layer, Never The Whole Outfit**: When studying a live reference site via `extract-design.mjs`, borrow **one** structural or lighting layer (e.g., its hairline grid rhythm or cove top-light) and combine it with an original material palette — never clone a template wholesale.
3. **Subtract, Don't Add · Color Is An Event** (from `nothing-design-skill`): Every element must earn its pixel. Treat neutral monochrome (warm off-white or OLED obsidian) as the canvas, expose crisp structural grids as ornament, and reserve chromatic color strictly for active status or primary interaction events.
4. **Hard Bans on GPT's 5 Classic UI Blunders**:
   - Ban narrow containers that force `<h1>` headlines to wrap onto 4–6 ugly lines (keep `<h1>` to 1–2 crisp lines).
   - Ban ragged Bento grids with leftover empty corner holes (every row's grid spans must sum cleanly to 12 columns).
   - Ban cheap robotic meta-labels (`SECTION 01`, `QUESTION 05`, `FEATURE 03`, `✨ New`).
   - Ban invisible low-contrast button text (verify ≥ 4.5:1 via `scripts/palette.mjs`).
   - Ban "minimal-diff skeleton cowardice" — when asked to design or polish UI, ship the complete visual finish, tactile states, and responsive breakpoints in one pass.
