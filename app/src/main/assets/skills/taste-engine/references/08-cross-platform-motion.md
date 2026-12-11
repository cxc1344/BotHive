# 08 · Motion-Only Retrofit (`cast`) & Cross-Platform Physics (Web · Jetpack Compose · SwiftUI)

Use this playbook when upgrading an **existing** interface with tactile motion without rewriting its layout, or when shipping Taste Engine motion physics to **Android Jetpack Compose** and **Apple SwiftUI**.

---

## 1. Three Execution Scales (Pick Before Coding)
1. **`cast` (Motion-Only Retrofit)**: The page or component already looks right; the user only wants it to *feel alive*.
   - **Strict Contract**: Do NOT rewrite layout structure, color tokens, or copy. First propose a 3-line **Interaction Thesis** (what moves, what physical metaphor governs it, what stays completely still), then attach GPU-only transforms, cursor pressure, spring morphs, and reduced-motion guards in place.
2. **`paint` (Full Visual & Motion Build)**: Building a new page/screen or full redesign with Gate 0 research + full token system + motion choreography.
3. **`variate` (4-Variant Live Blind-Selection)**: When the user is undecided on visual direction, generate 4 genuinely distinct, runnable HTML variants and launch `node scripts/variate.mjs --files v1.html,v2.html,v3.html,v4.html --out index.html` so they flip with `← / →` keys and press `Enter` to keep the winner.

---

## 2. Android Jetpack Compose + AGSL Liquid Glass Motion
Translate Taste Engine's exact elastic feel and cursor/touch pressure to native Android (Kotlin + Compose):

- **Calibrated Elastic Spring** (matches `cubic-bezier(0.34, 1.38, 0.64, 1)`):
  ```kotlin
  val TasteElasticSpring = spring<Float>(
      dampingRatio = 0.68f,   // crisp ~6-8% overshoot without mushy wobble
      stiffness = 380f        // snappy 280-360ms settle
  )
  ```
- **Localized Touch-Pressure Tilt (`graphicsLayer`)**:
  - Track `pointerInput(Unit)` tap offset relative to card center `(nx, ny) ∈ [-1f, 1f]`.
  - Apply `graphicsLayer { cameraDistance = 14f * density; rotationX = -ny * 6f; rotationY = nx * 6f; scaleX = pressScale; scaleY = pressScale }` animated with `animateFloatAsState(animationSpec = TasteElasticSpring)`.
  - Pair with `LocalHapticFeedback.current.performHapticFeedback(HapticFeedbackType.TextHandleMove)` on tap down.
- **AGSL Liquid Glass (`RuntimeShader`, Android 13+ / API 33+)**:
  - Feed `uResolution`, `uTouchPos`, `uPressProgress` into `RenderEffect.createRuntimeShaderEffect(shader, "composable")` for real edge refraction + fingertip radial border illumination. Always check `Build.VERSION.SDK_INT >= 33` and provide a clean translucent Surface fallback for older devices or `Settings.Global.ANIMATOR_DURATION_SCALE == 0f`.
- **Shared Element Continuity**: Use `SharedTransitionLayout` + `Modifier.sharedBounds(...)` with `boundsTransform = { _, _ -> spring(dampingRatio = 0.82f, stiffness = 420f) }` instead of hard screen cuts.

---

## 3. Apple SwiftUI & iOS 27 Liquid Glass Motion
- **Elastic Spring**:
  ```swift
  let tasteSpring = Animation.spring(response: 0.36, dampingFraction: 0.72)
  ```
- **Shared Element Morphing**: Pair `@Namespace private var ns` with `.matchedGeometryEffect(id: item.id, in: ns)` inside `withAnimation(tasteSpring)`.
- **iOS 27 Liquid Glass**: Apply native `.glassEffect(.regular.interactive(), in: .rect(cornerRadius: 24))` on floating toolbars, pills, and stacked decks — never nest glass inside glass, and respect `@Environment(\.accessibilityReduceTransparency)` & `@Environment(\.accessibilityReduceMotion)`.
- **Tactile Haptics**: Pair press-release transitions with `.sensoryFeedback(.impact(flexibility: .soft, intensity: 0.65), trigger: isPressed)`.
