# 03 · Fluid View Transitions & Motion Engineering

> Synthesized from Apple's *Designing Fluid Interfaces*, Emil Kowalski's Design Engineering principles, and native Web View Transitions API.

## 1. The Five Laws of Fluid Interfaces
1. **Kill Perceived Latency**: Respond on `pointerdown` (not just `click` release). Tactile press feedback (`scale(0.97)`) fires within `≤100ms`.
2. **Interruptibility Is King**: Users never wait for animations to finish. Any drawer, modal, tab switch, or hover card must be immediately grab-able or reversible mid-flight—starting from its **current on-screen value**, never snapping back to `0`.
3. **Velocity Handoff & Momentum**: When a gesture (drag/swipe) ends, inherit the pointer's release velocity into a spring simulation instead of resetting velocity to zero.
4. **Spatial Continuity**: Every transition must answer *"where did this come from, and where did it go?"* Use shared-element morphs, directional slide-fades for peer tabs, and origin-anchored scaling for popovers (`transform-origin` locked to the trigger).
5. **Stillness Makes Motion Count**: Animate only the elements that change state or carry narrative continuity. If everything moves at once, nothing feels deliberate.

## 2. Exact Timing & Spring Calibration Table

| Interaction Type | Target Feel | Duration / Physics | Curve / Parameters |
| :--- | :--- | :--- | :--- |
| **Button Press / Micro-toggle** | Crisp, physical | `90–140ms` | `cubic-bezier(0.2, 0, 0, 1)` + `scale(0.97)` |
| **Hover / Focus State** | Quiet, immediate | `150–180ms` | `cubic-bezier(0.22, 1, 0.36, 1)` |
| **Popover / Dropdown / Tooltip** | Origin-anchored | `160–220ms` | `scale(0.95) -> 1`, `opacity 0 -> 1`, `cubic-bezier(0.16, 1, 0.3, 1)` |
| **Tab / View Switch (Peer)** | Directional continuity | `220–280ms` | Native `startViewTransition` or `translateX(±12px)` + crossfade |
| **Card → Detail Shared Morph** | Continuous geometry | Spring (no fixed ms) | `stiffness: 380, damping: 32, mass: 0.9` (critically damped, zero cheap bounce) |
| **Bottom Sheet / Drawer** | Weighty, swipeable | Spring + velocity | `stiffness: 420, damping: 36` + rubber-banding at overscroll edges |
| **Staggered List Entrance** | Unified wave | `25–45ms` stagger cap | Total stagger budget `≤200ms` so lists never feel sluggish |

## 3. Native Web View Transitions Pattern (Zero-Library Smooth Page/State Switching)
Use `document.startViewTransition()` with graceful fallback so every state/tab/view change glides natively at 60/120fps:

```js
function switchView(updateDom, direction = 'forward') {
  if (!document.startViewTransition || window.matchMedia('(prefers-reduced-motion: reduce)').matches) {
    updateDom();
    return;
  }
  document.documentElement.dataset.transitionDir = direction;
  const vt = document.startViewTransition(() => updateDom());
  vt.finished.finally(() => delete document.documentElement.dataset.transitionDir);
}
```

```css
/* Shared element morph: give source card and destination header the same view-transition-name */
.morph-hero {
  view-transition-name: active-panel;
}

::view-transition-old(active-panel),
::view-transition-new(active-panel) {
  animation-duration: 280ms;
  animation-timing-function: cubic-bezier(0.22, 1, 0.36, 1);
}

/* Directional peer transitions */
[data-transition-dir="forward"]::view-transition-old(page-stage) {
  animation: 220ms cubic-bezier(0.22, 1, 0.36, 1) both slide-out-left;
}
[data-transition-dir="forward"]::view-transition-new(page-stage) {
  animation: 260ms cubic-bezier(0.22, 1, 0.36, 1) both slide-in-right;
}
```

## 4. Compositor-Only Performance & Accessibility Redlines
- **ONLY animate** `transform`, `opacity`, and `clip-path`.
- **NEVER animate** `width`, `height`, `top`, `left`, `margin`, `padding`, or `transition: all`.
- **ALWAYS wrap** non-essential motion in `@media (prefers-reduced-motion: reduce)`—replace spatial travel with an instant or `120ms` opacity crossfade while preserving all functional state changes.


## 5. Progressive Loading: Skeleton Preview → Crossfade Image/Content Reveal (鱼骨/骨架屏渐进出图)
Never show a blank white box or an abrupt pop-in when images, cards, or async panels load:
1. **1:1 Geometric Skeleton First**: Render a quiet, low-contrast warm neutral skeleton matching the exact `aspect-ratio` and text line heights of the final layout (zero CLS). Use a calm `1.6s` subtle luminance pulse (`opacity: 0.55 <-> 0.85`), never harsh neon shimmer sweeps.
2. **Smooth Blur-Up Crossfade Reveal**: Once loaded (`img.complete` or data ready), crossfade the skeleton out (`opacity: 0`) while revealing the real visual with `opacity: 0 -> 1`, `filter: blur(6px) -> blur(0)`, and `transform: scale(1.015) -> scale(1)` over `280ms cubic-bezier(0.22, 1, 0.36, 1)`.
3. **Reduced-Motion Fallback**: Under `prefers-reduced-motion: reduce`, skip blur/scale and perform a clean `120ms` opacity crossfade.


## 6. Elastic Expand & Collapse Recoil (展开/缩回必带伸缩回弹)
Every container that expands or collapses (morphing search pills, stacked glass decks, accordions, floating menus) MUST feel physically elastic rather than sliding to a dead stop:
- **Expand Curve (Spring Overshoot)**: `380ms cubic-bezier(0.34, 1.38, 0.64, 1)` — stretches slightly past the target width/position and settles cleanly.
- **Collapse Curve (Taut Recoil)**: `320ms cubic-bezier(0.32, 1.24, 0.56, 1)` — snaps back with a subtle tactile recoil.
- **Zero Text-Wrap Bloating**: Always enforce `white-space: nowrap; flex-shrink: 0` on pill buttons and single-line notification rows so containers never inflate vertically into chubby boxes during morphing.
