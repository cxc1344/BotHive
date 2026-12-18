# Finish a design in its own visual language

Read the chosen style's `style_spec.finish` from `deal.mjs --style <id>`. Use the composition note before layout, the material note during implementation and the proof action on the rendered result. Each is specific to the style. Preserve the brief, existing product conventions and the real content.

## Composition

- Put the subject, the most important fact and the first action in an intentional reading order. Remove a label when the underlying control already says it. Use one focal event, leaving adjacent content quiet.
- Mark two strong alignment edges. At 25% scale, find the headline and the focal object without reading copy. Inspect at 100% for clipped descenders, weak secondary text, stray lines and awkward Chinese punctuation.
- Try the longest actual title and the smallest available width. Keep names, unit pairs and compact dates together. For Chinese, start from a natural phrase break, `line-break:strict` and a comfortable line height. Use `text-wrap:balance` for short headings and `pretty` for prose where supported. Avoid forcing the same break at every width.
- A mobile layout has its own order. Keep the action near the control it affects. Preserve touch scrolling around drag targets. Check the first screen, each transition between sections and the last item.

## Material and controls

- Choose one light direction and an actual surface. Compare the highlight, contact shadow and texture at rest and after interaction. Limit raw pixel work to the changing object. Cache expensive static geometry.
- Use `ink` and `muted` on `bg`, and `surfaceInk` when supplied on `surface`. The catalog check requires 4.5:1 for all three pairs. The accent is a decorative or state token. Check actual foregrounds again on images, glass, gradients and disabled or selected states.
- Check one primary action by keyboard and touch. Test repeated input, release outside the target, focus visibility, recovery and a reduced-motion state. Use native controls and visible labels. Aim for 44 CSS pixels on touch controls. Provide a quiet fallback for transparency and motion.
- Test real empty, loading, failure and populated states where applicable. Show synthetic data as illustrative. Never manufacture actions, testimonials, prices or metrics for a real product.

## New material studies

- **abyssal-bloom** / 深海冷光. Use successive translucent curves on a dark field. Let fine filaments die away before the text. Test brightness endpoints and freeze the drift with reduced motion. Good for exhibits and natural phenomena.
- **chrome-knot** / 液态铬. Give a reflective form volume with depth and normals. Rotate the geometry under fixed lights. Test the rear view and alternate materials, then verify a keyboard path to the same poses.
- **contour-trail** / 等高线地形. Derive the relief, intervals and profile from one elevation function or dataset. Drive both markers from accumulated distance. Check the first, middle and last positions, including their units. Label simulations.
- **celadon-kiln** / 宋瓷开片. Interpolate a continuous profile and project fine fracture patterns along the surface. Cache the geometry while changing glaze. Preserve silhouette, origin, shadow and light across all samples.

## Release checks

Use `node scripts/deal.mjs --check` to verify the data and token pairs. Use `node scripts/style-check.mjs --self` to verify positive matches, cross-style separation and six-axis distance. Source pattern matches are evidence to inspect. A visually unrelated page can still match a pattern.

Use `node scripts/qa.mjs page.html` for 360×800, 390×844, 768×1024 and 1440×900. Set `TASTE_CHROMIUM` to a locally installed browser executable when needed. Use a recent Playwright with locator ariaSnapshot. Local pages run offline by default. Check the screenshots, address errors and investigate warnings. The probe for missing accessible names, layout metrics and CSS animations covers a subset of accessibility. Run the [declared interaction proof](20-interaction-proof.md) where applicable and report any unverified behavior. For visual judgment beyond the machine checks, use [art-direction review](21-art-direction-review.md). After a fix, run QA again on the edited page.
