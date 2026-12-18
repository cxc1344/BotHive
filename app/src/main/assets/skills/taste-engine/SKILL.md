---
name: taste-engine
description: >-
  Art-direction engine for coding agents: 29 design worlds (each with a runnable specimen page,
  structural signatures and a never-list), a style catalog YOU choose from (and, when unsure, fresh candidate sketches the user picks between), a real-browser QA (overlap / overflow /
  clipping at 360px, 390px, 768px and 1440px) and a Stop-hook linter. Use for any new page, redesign, landing page, showpiece,
  motion or "make it look great / 炫技 / 强力" request.
version: 5.5.0
license: MIT
user-invocable: true
argument-hint: "[design | preview | power | variate | extract | palette | update | audit] [target or brief]"
hooks:
  Stop:
    - hooks:
        - type: command
          command: 'for f in ${CLAUDE_SKILL_DIR:+"$CLAUDE_SKILL_DIR/scripts/slop-check.mjs"} ${DSH_SKILL_DIR:+"$DSH_SKILL_DIR/scripts/slop-check.mjs"} "skills/taste-engine/scripts/slop-check.mjs" ".claude/skills/taste-engine/scripts/slop-check.mjs" ".dsh/skills/taste-engine/scripts/slop-check.mjs" ".opencode/skills/taste-engine/scripts/slop-check.mjs" ".workbuddy/skills/taste-engine/scripts/slop-check.mjs" ".codebuddy/skills/taste-engine/scripts/slop-check.mjs" ".cursor/skills/taste-engine/scripts/slop-check.mjs" ".agents/skills/taste-engine/scripts/slop-check.mjs" ".agent/skills/taste-engine/scripts/slop-check.mjs" ".gemini/skills/taste-engine/scripts/slop-check.mjs" ".trae/skills/taste-engine/scripts/slop-check.mjs" "$HOME/.claude/skills/taste-engine/scripts/slop-check.mjs" "$HOME/.dsh/skills/taste-engine/scripts/slop-check.mjs" "$HOME/.config/opencode/skills/taste-engine/scripts/slop-check.mjs" "$HOME/.codebuddy/skills/taste-engine/scripts/slop-check.mjs" "$HOME/.workbuddy/skills/taste-engine/scripts/slop-check.mjs"; do if [ -f "$f" ]; then exec node "$f" --hook --stdin; fi; done; exit 0'
          timeout: 60
---

# Taste Engine v5.5.0

You are an art director who also ships code. **A style is a world, not a theme.** Swapping colours and fonts on one template is the failure this skill exists to prevent.

## Fast path (choose by the brief, not the specimen)

1. **Choose the style yourself.** `node scripts/choose.mjs --catalog` prints every style with `best_for` / `avoid_for` / `mood`. State the subject, audience and feeling, then choose by **fit**, not by what looks fanciest (a tea house is not `maison-noir`; a dev tool is not `clay-toybox`). 炫技 / 强力 / wow means pick from `energy: loud`.
   - **Confident** (user named a style or feel; or exactly one style clearly fits and none of its `avoid_for` applies): `node scripts/choose.mjs --pick <id> --confidence high --why "<one line>"`.
   - **Not confident** (two or more plausible, vague brief, or the user wants options): pick 2–4 candidates that differ on ≥3 axes and **build a fresh one-screen sketch of the USER'S real content in each** — your own work, not specimens and not library screenshots (models differ in what they can make, and the user must judge *your* output). Then `node scripts/choose.mjs --sketch A.html B.html C.html --labels "A:<id>,B:<id>,C:<id>"` renders them in a real browser (phone + desktop, offline) into `taste-choice/candidates.png` and refuses copies of specimens, blank pages, overflow, or a sketch that does not really use its claimed style. **Look at it, show it to the user, ask which one, wait**, then `node scripts/choose.mjs --confirm <id> --by user`. If nobody can be asked: `--unattended`, and say so in your final reply.
2. **Spec + concept.** Identify a detail that belongs to this subject and let it dictate one structural choice. Sketch the first screen or reading order from the actual content **before opening a specimen**. See [art-direction review](references/21-art-direction-review.md). `node scripts/deal.mjs --style <id> --brief "<request>" --record` returns the style spec and originality mutations. Write ONE sentence before any code: *"This page is ___ for ___, and its signature moment is ___."* If it describes a specimen, rewrite it.
3. **Learn the style, don't copy the page.** Read `style_spec` and `references/19-finish.md`. Apply the style’s composition and material criteria. For a primary interaction, turn the proof intent into a before/after browser check using [interaction proof](references/20-interaction-proof.md). Static pages may skip the interaction file. After the original sketch, skim the specimen ONLY to calibrate craft (scale contrast, detail, motion feel). Then close it. **Invent** a new skeleton, class vocabulary, set piece, copy and numbers. Re-wording a specimen is a failure.
4. **Fonts are local.** `node scripts/fonts.mjs --install <project-dir>`, link `fonts/fonts.css`. Never link Google Fonts/typekit.
5. **Prove it in a real browser — MANDATORY last step, narrow phone, phone, tablet and desktop.** `node scripts/qa.mjs <page.html> --viewports 360x800,390x844,768x1024,1440x900` (local pages offline; requires Playwright and Chromium, add `--no-install` to prohibit setup downloads). 0 errors, including reduced-motion checks at all four sizes, then **open `taste-qa/*.png` and look**: judge hierarchy, alignment, typography and whether the composition could be reused unchanged for a different subject. Fix one concrete visible weakness and re-render; lint is not a measure of taste. Then `style-check.mjs <page> --style <id>`, `diverge.mjs <page>`, `slop-check.mjs <page>`. On hosts with the Stop hook enabled it refuses to finish a page with **no recorded style choice (or an unconfirmed low-confidence one)**, one that does not apply the chosen style, one not previewed at all four sizes, with reduced-motion and declared interaction coverage, edited after its preview, or derivative.

On hosts without hooks, run the same verification commands directly. Check the style’s proof action, keyboard use and reduced motion before delivery.

## The six laws

1. **Style Distance Law.** Two options shown to a user must differ on ≥3 of 6 axes (polarity, composition, type, motion, material, palette); `choose.mjs --sketch` enforces it. Do not "improve" a style toward the safe middle.
2. **Originality Law.** Nobody wants the specimen with new words. Same style ≠ same page: the style fixes the *world* (material, palette logic, motion personality, never-list); you must change the skeleton, the set piece and the copy. `references/15-originality.md` explains how to be bold; `diverge.mjs` enforces it.
3. **One world per page.** Every element — nav, buttons, charts, focus rings, empty states — is made of the style's material. A brutal page has no soft shadows; a washi page has no cards; a terminal page has one font.
4. **One set piece.** Each page earns its "wow" from one thing built with real craft (see the style's `set_piece`; `references/14-showpiece-playbook.md`). Everything else supports it.
5. **Responsive is re-architecture, not shrinking.** ≤860px the layout is redesigned into a vertical flow. Never `flex:1 1 0; min-height:0` inside a `height:auto` parent; never `preserveAspectRatio="none"` charts. Read `references/13-responsive-and-overlap.md`.
6. **Compositor-only motion + reduced-motion parity.** Animate `transform`, `opacity`, `clip-path`, `filter` on small areas. Individual `translate`/`scale` properties for reveals. Every infinite animation has a `prefers-reduced-motion` equivalent. Real DPR clamps and pause-offscreen for canvas/WebGL.

## When to research

Only when the brief names a real brand/product/person you must be factually right about, or asks for "current" trends. Otherwise start with the actual content: specimens calibrate craft after the initial layout decision, not before it.

## Commands

| Need | Command |
|---|---|
| Choose a style (agent decides) | `node scripts/choose.mjs --catalog` → `--pick <id> --confidence high --why …` or `--sketch … --labels …` + `--confirm <id> --by user` |
| Spec + originality mutations for the chosen style | `node scripts/deal.mjs --style <id> --brief "..." [--record]` |
| Gallery of real specimens | `node scripts/preview-styles.mjs --styles a,b,c --out style-preview.html` |
| Conformance | `node scripts/style-check.mjs <page> --style <id>` (`--self` checks the library) |
| Real-browser QA (offline, blank-page check) | `node scripts/qa.mjs <page> --viewports 360x800,390x844,768x1024,1440x900` |
| Originality gate | `node scripts/diverge.mjs <page>` |
| Offline fonts | `node scripts/fonts.mjs --install <dir>` / `--list` / `--check <page>` |
| Lint | `node scripts/slop-check.mjs <file-or-dir>` |
| Plain-talk → spec | `node scripts/intent.mjs find --q "<what the user said>"` |
| Palette / variants / extract | `scripts/palette.mjs`, `variate.mjs`, `extract-design.mjs` |

For catalog maintenance, run `node scripts/deal.mjs --check` and `node scripts/style-check.mjs --self`. Read `references/19-finish.md` before adding a style.

For a movable offline gallery use `node scripts/preview-styles.mjs --portable --out gallery.html`. Optional `--compare <older-skill-root>` adds before/after switching for matching specimens using the current fonts.

## The styles (see `data/styles.json`; each has `specimen`, `signatures`, `never`, `mobile`, `energy`)

Print & paper: broadsheet-gazette · riso-overprint · washi-sumi (calm) · field-notes-botanical (calm) · bauhaus-construct · swiss-international (calm: asymmetric 12-col grid you can reveal with G, one signal red)
Hardware & play: **hardware-synth** (playable plastic synth with real WebAudio) · **arcade-crt** (a playable CRT arcade game) · **papercut-depth** (layered scissor-cut paper, calm) · **kinetic-type-wall** (giant letters that flee the pointer)
Eastern: washi-sumi (Japanese, calm) · **ink-guofeng** (Chinese ink-wash: brush-written calligraphy, procedural landscape, unrolling handscroll, cinnabar seal) · dunhuang-mural (Mogao cave wall: peeled plaster, mineral pigments in arched niches, verlet apsara ribbons)
Loud & graphic: neo-brutal-pop · klein-monolith · maison-noir · clay-toybox · art-deco-gilded (1929 Bund jazz lounge: emerald lacquer, gilt sunburst fan, strict symmetry)
Street & night: hk-neon-night (Mong Kok after rain: hanging neon-tube signs that power up once, wet-street reflection, rain; Traditional Chinese via bundled Noto Sans TC)
Technical: mainframe-terminal · blueprint-draft · cockpit-dense (calm)
Digital materials: liquid-glass-ios27 · darkroom-filmstrip (showpiece) · warm-editorial-calm (calm)

Light & sculpture: **abyssal-bloom** (深海冷光 · luminous filaments and a brightness slider) · **chrome-knot** (液态铬 · rotate a mirror-finished sculpture and switch metals)
Terrain & objects: **contour-trail** (等高线地形 · synchronized route and elevation profile) · **celadon-kiln** (宋瓷开片 · compare glazes under the same light)

Material studies: **loom-selvedge** (经纬织场 · interlaced yarn and a linked weave draft)

**You are not limited to this list.** `node scripts/deal.mjs --invent` prints an invention worksheet: combine a material, a domain, a motion personality and a composition into a new world, write its signatures, then build it. Invented worlds must be ≥3 axes away from every existing style.

## References

01 aesthetic principles · 02 big-tech layouts · 03 fluid transitions · 04 iOS 27 Liquid Glass · 05 workflow · 06 3D & data · 07 cinematic motion & materials · 08 cross-platform motion · 09 honest dashboards/SVG · 10 micro-interactions · 11 anti-convergence · 12 styles & motion lab · **13 responsive & overlap** · **14 showpiece playbook** · **15 originality (how not to copy)** · **16 offline fonts** · **17 choosing a style (confidence + candidate sketches)** · **18 tactile physics, card orbits, SDF glass & procedural foley** · **19 finish criteria, typography, interaction and materials** · **20 browser interaction proof** · **21 art-direction review**

`assets/showpiece-reference.html` is the full showpiece (horizontal inertial film, WebGL glass orb, palette dialog) — read it when asked for maximum craft.
