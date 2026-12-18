# Prove the main interaction
Layout screenshots do not show that a control works. A product page may need only layout QA. If your page has a main interaction, test a visible result, not just that a button exists. For example, select a new glaze and check that its selected state changes, or advance a storyboard with the keyboard and check its frame counter. Read the style's finish guidance before choosing the interaction.

Save a data-only proof beside your page as `page.html.taste-proof.json`:

```json
{
  "label": "Next frame works from the keyboard",
  "action": { "type": "press", "selector": "#next-frame", "key": "Enter" },
  "before": "1 / 4",
  "expect": { "selector": "#frame-count", "state": "text", "value": "2 / 4" }
}
```

Use a CSS selector for one unambiguous control and one expected target. Set `action.type` to `click` or `press`; only the latter takes a Playwright key. An assertion can check `visible`, `hidden`, exact trimmed `text`, or an exact `attribute` (add `name` and `value`, for instance `aria-pressed` and `true`). Use `before` for text or attributes when you can, so a pre-existing result cannot pass. For multi-step workflows, choose the decisive action and start from a page state in which it is available. Don't run a proof that sends data, makes a purchase, or changes real records; use a local preview/mock for those flows.

Run `node scripts/qa.mjs page.html` from your project. It discovers the adjacent proof automatically. For a different file location or a preview URL, pass `--proof path/to/contract.json`. Run on all four default viewports for the full gate; `--viewports` is useful for debugging but does not produce full coverage. Use `--no-install` to avoid dependency downloads if Playwright and Chromium are already provided. If the runtime cannot run a browser, say what could not be verified.

At each size the browser opens a fresh interaction state with both normal and reduced motion. It records the observed selector state and a screenshot. Check the screenshots in `taste-qa/`, including the proof PNGs, for clipping, legibility and motion alternatives. `--json` emits the full machine-readable report. The Stop gate requires all four screenshots and will reject stale proof files; keep the contract with the page and rerun after editing. This is evidence for an interaction, not a score for art direction or an exhaustive accessibility audit.
