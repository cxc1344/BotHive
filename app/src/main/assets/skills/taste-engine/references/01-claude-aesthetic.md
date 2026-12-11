# 01 · Claude-Grade Editorial Taste & Anti-Slop Constitution

> *"The difference between slop and craft is where the richness goes. Slop spreads color and effects over the chrome. Craft keeps the chrome quiet and puts the richness into one or two moments of content people remember."*

## 1. The Claude / Anthropic Aesthetic DNA
What makes Anthropic / Claude interfaces feel unmistakably calm, intelligent, and timeless—unlike generic SaaS templates?
- **Warm Neutral Canvas, Never Sterile Harsh White**:
  - Light polarity: Warm stone/paper canvas (`#F7F5F0` or `#FAF9F6`), elevated surface (`#FFFFFF` or `#F2EFE9`), deep warm ink (`#181816`), secondary ink (`#5C5A54`), hairline border (`rgba(24, 24, 22, 0.10)`).
  - Dark polarity: Charcoal slate (`#0E0F11` or `#121211`), elevated surface (`#18191C`), warm alabaster text (`#ECEAE4`), muted text (`#8E8C84`), hairline (`rgba(255, 255, 255, 0.09)`).
- **One Signature Accent, Used Like Punctuation**:
  - Pick **one** grounded accent (e.g., terracotta `#C96442`, cobalt `#2563EB`, forest `#1F6F54`, or acid-industrial `#B8E61E` for technical hardware tools).
  - Restrict accent usage to `<8%` of visible pixels: primary CTA, active indicator, or a single data highlight. Never paint entire hero backgrounds or 6 icon badges in neon gradients.
- **Typographic Authority Over Decorative Icons**:
  - Pair a characterful editorial serif or sharp geometric grotesque for Display headlines with a clean humanist sans for UI body and a crisp monospace for metadata/numbers.
  - Let scale contrast (`48–72px` display vs `15–16px` body) and generous whitespace carry hierarchy instead of boxing every paragraph in a shadowed card.
- **Honest Surfaces**:
  - Prefer 1px translucent hairlines + subtle surface luminance shifts over muddy `box-shadow: 0 20px 50px rgba(0,0,0,0.2)`.

## 2. The 15 Classic AI-Slop Tells (Automatic Rejection)
Never ship any of the following unless explicitly mandated by an existing brand spec:
1. Unmotivated purple / indigo / cyan / magenta mesh gradients (`from-purple-500 via-pink-500 to-cyan-500`).
2. `background-clip: text` rainbow or purple gradient headings on generic cards.
3. Glowing neon halos (`box-shadow: 0 0 30px rgba(139, 92, 246, 0.5)`) around buttons or pricing cards.
4. `"✨ New / AI-Powered"` pill badges stamped above every hero headline.
5. Emoji bullets (`🚀`, `🔥`, `💡`, `⚡`) used in place of disciplined iconography or clean typographic markers.
6. The default centered Hero + 3 equal icon-in-colored-circle cards + 3-tier pricing table with a glowing middle card.
7. Glassmorphism slapped on opaque cards over flat white/black backgrounds (blurring nothing).
8. `animate-pulse` or `animate-bounce` running indefinitely on static marketing badges.
9. All-caps `letter-spacing: 0.25em` micro-eyebrows stacked above every single heading.
10. Identical `gap-4` / `p-6` spacing everywhere so section boundaries blur together.
11. Pure `#000000` cards on `#000000` backgrounds with heavy white borders.
12. Fake abstract floating 3D blobs instead of real product UI, real photography, or real interactive demos.
13. Generic placeholder copy ("Supercharge your workflow", "Unlock the power of AI", "Seamless synergy").
14. `transition: all 0.3s ease` on interactive elements.
15. Non-tabular digits (`font-variant-numeric` omitted) in dashboards, timers, or pricing toggles.

## 3. Nine-Pass Redline Polish Order (Inspired by Unslop)
When refining an existing screen, fix layers in this exact order so earlier fixes unlock later ones:
1. **Direction**: Define the product's single-sentence visual POV and the 1–2 focal moments.
2. **Spacing**: Establish strict 8px rhythm, widen section separation, tighten related groups.
3. **Color**: Strip decorative gradients/glows; snap to 3 neutral surface steps + 1 restrained accent.
4. **Typography**: Tighten display tracking (`-0.03em`), set body measure (`58–66ch`), enable `tabular-nums`.
5. **Layout**: Align outer edges cleanly; break monotonous 3-column symmetry with deliberate editorial proportions.
6. **Copy**: Replace hype buzzwords with plain, concrete, verifiable phrasing.
7. **Icons & Hairlines**: Unify stroke weight (`1.5px`), replace decorative icon circles with clean alignment.
8. **Focal Visual**: Upgrade the 1–2 hero/product moments to real interactive UI or crisp visuals.
9. **Motion**: Replace stiff transitions with interruptible springs and spatial view transitions.

## 4. Strict Single-Language Purity (Zero Bilingual Salad)
Never mix English marketing headlines with Chinese body paragraphs on the same screen. Keep every visible label, heading, button, and placeholder strictly in one cohesive language—and if serving global audiences, provide a clean top-bar `中文 / EN` language switcher that swaps the entire page atomically.
