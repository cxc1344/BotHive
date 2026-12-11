# 05 · Mandatory Pre-Design Research, Goal & TodoList Execution Gate

This workflow prevents lazy one-shot AI generations by forcing every design task through **live research → explicit architectural intent → step-by-step execution → deterministic verification**.

## Step 1: Plain-Talk Decoding + Live Web Research
Before proposing or coding any UI:
1. Run `node <skill-root>/scripts/intent.mjs find --q "<user prompt>"` if the user used colloquial/symptom language.
2. Perform **targeted web searches** for:
   - The target domain's top real-world visual benchmarks (e.g., Stripe/Linear/Anthropic/Apple current pages, industry-specific references).
   - Up-to-date platform specs if relevant (e.g., iOS 27 Liquid Glass HIG, CSS View Transitions Level 2, WCAG contrast ratios).
3. Consult the exact reference files inside `<skill-root>/references/` that match the task.

## Step 2: Emit the Design Brief (`Goal` + `TodoList`)
Write a concise, concrete execution plan before touching code:
```markdown
### Design Goal
- **Product & Audience**: [Exact product + primary user]
- **Aesthetic & Layout Grammar**: [e.g., Anthropic Warm Editorial + Vercel 1px Hairline Grid]
- **Surface & Color Polarity**: [Canvas / Surface / Ink / Single Accent]
- **Signature Focal Moment**: [The 1–2 elements carrying the visual craft]
- **Motion & Material Spec**: [View Transition strategy + Spring parameters + Liquid Glass scope if applicable]
- **Live References Checked**: [2–3 concrete insights from web search & skill references]

### Execution TodoList
- [ ] 1. Build structural HTML/component skeleton & outer alignment grid
- [ ] 2. Apply optical typography scale, color tokens & quiet chrome surfaces
- [ ] 3. Craft the 1–2 signature focal interactive/visual moments
- [ ] 4. Wire fluid view transitions, origin-anchored popovers & interruptible springs
- [ ] 5. Apply iOS 27 Liquid Glass layers + accessibility overrides (if applicable)
- [ ] 6. Run `scripts/slop-check.mjs` & verify 1440px / 390px + reduced-motion
```

## Step 3: Progressive Execution & Finish Gate
- Complete each TodoList item in order without skipping typography, motion, or accessibility.
- Run `node <skill-root>/scripts/slop-check.mjs <target>` before concluding.
- Zero `ERROR` violations allowed at handoff.
