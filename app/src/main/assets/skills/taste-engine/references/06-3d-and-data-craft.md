# 06 · High-Craft 3D/WebGL & Editorial Data Visualization

When a page includes a 3D product hero, interactive canvas, or data chart, it is almost always one of the **1–2 signature focal moments** carrying the entire page's taste. Never let it collapse into primitive slop.

## 1. Anti-Slop 3D / WebGL Discipline
- **Only Use 3D When Earned**: Reserve 3D/WebGL for hardware, spatial tools, developer/gaming visuals, or interactive product teardowns—never float a random purple metaball behind a plain SaaS form.
- **No Primitive Cube-Stacking**: Bevel/chamfer hard edges, layer secondary mechanical details (fasteners, recesses, subtle surface grain), and calibrate physically plausible `roughness` / `metalness` values rather than shiny default Phong plastic.
- **Studio Lighting Over Disco Neon**: Use calm neutral three-point or HDRI studio lighting with one warm/cool rim key light; avoid magenta/cyan cyber-neon wash.
- **Performance & Calm Motion**: Clamp `devicePixelRatio` to `Math.min(window.devicePixelRatio, 2)`, use damped inertia (`OrbitControls` damping), pause `requestAnimationFrame` when offscreen (`IntersectionObserver`), and honor `prefers-reduced-motion`.

## 2. Editorial Data Visualization (No Default Rainbow Charts)
- **Kill Visual Clutter**: Remove heavy chart borders, 3D pie effects, and dark gridlines. Keep only ultra-subtle horizontal reference lines (`rgba(24,24,22,0.08)`).
- **Monochrome + Single Highlight**: Render baseline series in warm muted stone/slate and reserve the brand's single accent color exclusively for the key series or anomaly the reader should notice.
- **Direct Labeling Over Legend Ping-Pong**: Label key data points directly at line ends or bar tops with `tabular-nums` so readers don't bounce back and forth to a detached legend box.
