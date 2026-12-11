# 16 · Offline fonts

Remote font stylesheets are **render-blocking**. On a blocked, slow or offline network the browser waits and the page stays blank (a black page on dark designs). This skill therefore ships its own fonts in `assets/fonts` (SIL OFL): Latin subsets (2–3 weights per family) + the ~3,700 most common Chinese characters (GB2312 level 1) as two static weights each of Noto Serif SC (300/700) and Noto Sans SC (400/800); rarer characters fall back to the system CJK font.

- Install into a project: `node scripts/fonts.mjs --install .` → `<link rel="stylesheet" href="fonts/fonts.css">`
- List families: `node scripts/fonts.mjs --list` · check a page: `node scripts/fonts.mjs --check page.html`
- Always `font-display:swap` and a full fallback stack, e.g. `"Bodoni Moda","Noto Serif SC","Songti SC",Didot,serif`.
- Never ship content that is hidden until an animation/JS runs: write reveals as `animation: x … backwards` (visible if the animation never runs) or gate them behind a `.js` class.
- `qa.mjs` renders local files OFFLINE by default and fails on `remote-font-dependency` and on `blank-page`.
