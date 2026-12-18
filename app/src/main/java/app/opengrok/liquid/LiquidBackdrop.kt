package app.opengrok.liquid

import android.graphics.RuntimeShader
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toIntSize
import kotlinx.coroutines.launch
import kotlin.math.ceil

// =====================================================================================================
// BotHive 0.9.1「水珠」liquid glass engine.
//
// Approach (after Kyant0/AndroidLiquidGlass "Backdrop", Apache-2.0): the CONTENT that should show through
// glass is drawn by a [liquidSource] node, which records it into a GraphicsLayer (a RenderNode) and draws
// that layer on screen. A glass surface that sits ABOVE the source (a sibling drawn later, never a child)
// records the source layer, translated to its own position, into its own GraphicsLayer whose RenderEffect
// is blur -> one-pass lens shader, and draws that clipped to its rounded shape. Because the glass layer
// references the source RenderNode, scrolling content shows up in the glass in the same frame, with no
// bitmap read-back, no capture loop and no feedback (the glass is never inside the layer it samples).
//
// Tiers: Android 13+ (API 33) full lens; Android 12/12L (API 31-32) blur + tint + rim; Android 8-11
// (API 26-30) frosted wallpaper sample + tint + rim (static, no per-frame blur).
// =====================================================================================================

object LiquidCaps {
    /** RenderEffect blur on a GraphicsLayer (Android 12+). */
    val renderEffect: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !app.opengrok.StartupHealth.recovery
    /** AGSL RuntimeShader lens (Android 13+). */
    val runtimeShader: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    @Volatile private var logged = false
    internal fun logOnce(stage: String, t: Throwable) {
        if (!logged) {
            logged = true
            Log.d("LiquidGlass", "fallback at $stage: ${t.javaClass.simpleName}: ${t.message}")
        }
    }
}

/** A recorded layer of content that glass above it can sample. */
@Stable
class LiquidBackdrop internal constructor(val layer: GraphicsLayer?) {
    internal var coords: LayoutCoordinates? by mutableStateOf(null, neverEqualPolicy())
    internal var recorded: Boolean = false
    /** True while this backdrop's own content is being recorded: glass drawn inside it must not sample it. */
    internal var recording: Boolean = false
    val isReady: Boolean get() = recorded && coords?.isAttached == true
}

@Composable
fun rememberLiquidBackdrop(): LiquidBackdrop {
    val layer = if (LiquidCaps.renderEffect) rememberGraphicsLayer() else null
    return remember(layer) { LiquidBackdrop(layer) }
}

/**
 * The chain of backdrops a glass surface at this point of the tree may sample, bottom first. Content
 * inside a source never sees that source here (see [GlassBox]), which is what rules out feedback.
 */
val LocalGlassBackdrops = compositionLocalOf<List<LiquidBackdrop>> { emptyList() }

/** Records this node's drawing into [backdrop] (and still draws it, unless [drawToScreen] is false). */
fun Modifier.liquidSource(backdrop: LiquidBackdrop, drawToScreen: Boolean = true): Modifier =
    this
        .onGloballyPositioned { if (it.isAttached) backdrop.coords = it }
        .drawWithContent {
            if (!drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                // View.draw(Bitmap) and software windows cannot replay a RenderNode.
                if (drawToScreen) drawContent()
                return@drawWithContent
            }
            val layer = backdrop.layer
            if (layer == null) {
                // Nothing samples a live layer below Android 12: skip the extra recording.
                if (drawToScreen) drawContent()
                return@drawWithContent
            }
            val sz = size.toIntSize()
            if (sz.width <= 0 || sz.height <= 0) {
                if (drawToScreen) drawContent()
                return@drawWithContent
            }
            backdrop.recording = true
            try {
                layer.record(size = sz) { this@drawWithContent.drawContent() }
            } finally {
                backdrop.recording = false
            }
            backdrop.recorded = true
            if (drawToScreen) drawLayer(layer)
        }

/**
 * [content] is recorded as a backdrop; [overlay] is drawn above it and its glass samples it.
 * [replaceChain] = the recorded content is opaque and already contains everything below (the app root).
 */
@Composable
fun GlassBox(
    modifier: Modifier = Modifier,
    replaceChain: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
    overlay: @Composable BoxScope.() -> Unit
) {
    val bd = rememberLiquidBackdrop()
    val outer = LocalGlassBackdrops.current
    Box(modifier) {
        Box(Modifier.fillMaxSize().liquidSource(bd), content = content)
        val chain = remember(outer, bd, replaceChain) { if (replaceChain) listOf(bd) else outer + bd }
        CompositionLocalProvider(LocalGlassBackdrops provides chain) { overlay() }
    }
}

/** Optical parameters of one glass surface. Lengths in dp. */
@Immutable
data class GlassSpec(
    val blur: Dp = 8.dp,
    val refractionHeight: Dp = 16.dp,
    val refractionAmount: Dp = 14.dp,
    val zoom: Float = 1f,
    val dispersion: Float = 0f,
    val saturation: Float = 1.4f,
    /** Material tint mixed over the sampled backdrop; its alpha is the mix amount. */
    val tint: Color = Color(0x55101012),
    val brightness: Float = 0f,
    val rim: Float = 1f,
    val glow: Float = 0f,
    val dark: Boolean = true,
    /** Use the lens shader when available (false = blur + tint only, e.g. very large sheets). */
    val lens: Boolean = true
)

/** Draws glass sampling one or more recorded layers. One instance per glass surface. */
class GlassRenderer(val layer: GraphicsLayer) {
    private var shader: Any? = null
    private var shaderFailed = false
    private var key: Any? = null
    private var pathKey: Any? = null
    private val path = Path()

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun lensShader(): RuntimeShader? {
        if (shaderFailed) return null
        (shader as? RuntimeShader)?.let { return it }
        return runCatching { RuntimeShader(LiquidShaders.LENS) }
            .onFailure { shaderFailed = true; LiquidCaps.logOnce("compile", it) }
            .getOrNull()?.also { shader = it }
    }

    /**
     * @param sources each layer and the position of this DrawScope's origin inside it.
     * @return false when the live path is unavailable (caller draws its fallback).
     */
    fun draw(scope: DrawScope, sources: List<Pair<GraphicsLayer, Offset>>, rect: Rect, radiusPx: Float, spec: GlassSpec, alpha: Float = 1f): Boolean {
        if (!scope.drawContext.canvas.nativeCanvas.isHardwareAccelerated) return false
        if (!LiquidCaps.renderEffect || sources.isEmpty() || rect.width < 1f || rect.height < 1f) return false
        with(scope) {
            val blurPx = spec.blur.toPx()
            val pad = ceil(blurPx + 2f)
            val w = ceil(rect.width + pad * 2f).toInt()
            val h = ceil(rect.height + pad * 2f).toInt()
            val r = radiusPx.coerceAtMost(minOf(rect.width, rect.height) / 2f)
            val k = listOf(w, h, rect.width, rect.height, r, pad, spec)
            if (k != key) {
                key = k
                layer.renderEffect = runCatching { buildEffect(blurPx, Size(rect.width, rect.height), pad, r, spec) }
                    .onFailure { LiquidCaps.logOnce("effect", it) }.getOrNull()
            }
            layer.record(size = IntSize(w, h)) {
                for ((src, off) in sources) {
                    translate(pad - rect.left - off.x, pad - rect.top - off.y) { drawLayer(src) }
                }
            }
            layer.topLeft = IntOffset((rect.left - pad).toInt(), (rect.top - pad).toInt())
            val pk = listOf(rect, r)
            if (pk != pathKey) {
                pathKey = pk
                path.reset()
                path.addRoundRect(RoundRect(rect, CornerRadius(r, r)))
            }
            layer.alpha = alpha.coerceIn(0f, 1f)
            clipPath(path) { drawLayer(layer) }
            if (!LiquidCaps.runtimeShader || !spec.lens || shaderFailed) {
                // Android 12: the shader did not tint; do it here.
                drawRoundRect(spec.tint, rect.topLeft, rect.size, CornerRadius(r, r), alpha = alpha.coerceIn(0f, 1f))
                drawGlassRim(rect, r, spec.rim * alpha, spec.dark)
            }
        }
        return true
    }

    private fun DrawScope.buildEffect(blurPx: Float, size: Size, pad: Float, r: Float, spec: GlassSpec): androidx.compose.ui.graphics.RenderEffect? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        var eff: android.graphics.RenderEffect? =
            if (blurPx > 0.5f) android.graphics.RenderEffect.createBlurEffect(blurPx, blurPx, android.graphics.Shader.TileMode.CLAMP) else null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && spec.lens) {
            val s = lensShader()
            if (s != null) {
                s.setFloatUniform("size", size.width, size.height)
                s.setFloatUniform("origin", pad, pad)
                s.setFloatUniform("radius", r)
                s.setFloatUniform("refH", spec.refractionHeight.toPx().coerceAtLeast(0.001f))
                s.setFloatUniform("refAmt", spec.refractionAmount.toPx())
                s.setFloatUniform("zoom", spec.zoom.coerceAtLeast(1f))
                s.setFloatUniform("disp", spec.dispersion.coerceIn(0f, 1.5f) * 4.dp.toPx() / 4f)
                s.setFloatUniform("sat", spec.saturation)
                s.setFloatUniform("tint", spec.tint.red, spec.tint.green, spec.tint.blue, spec.tint.alpha)
                s.setFloatUniform("bright", spec.brightness)
                s.setFloatUniform("rim", spec.rim)
                s.setFloatUniform("rimW", 1.4.dp.toPx())
                s.setFloatUniform("light", -0.55f, -0.85f)
                s.setFloatUniform("glow", spec.glow)
                s.setFloatUniform("dark", if (spec.dark) 1f else 0f)
                val lensEff = android.graphics.RenderEffect.createRuntimeShaderEffect(s, "content")
                eff = if (eff != null) android.graphics.RenderEffect.createChainEffect(lensEff, eff) else lensEff
                return eff.asComposeRenderEffect()
            }
        }
        // Android 12 (or shader unavailable): saturation boost only; tint and rim are drawn on top.
        val sat = android.graphics.ColorMatrix().apply { setSaturation(spec.saturation) }
        val cf = android.graphics.RenderEffect.createColorFilterEffect(android.graphics.ColorMatrixColorFilter(sat))
        eff = if (eff != null) android.graphics.RenderEffect.createChainEffect(cf, eff) else cf
        return eff.asComposeRenderEffect()
    }
}

/** Thin specular rim: bright at the top-left, a faint bounce at the bottom-right. */
fun DrawScope.drawGlassRim(rect: Rect, r: Float, strength: Float = 1f, dark: Boolean = true) {
    if (strength <= 0.01f) return
    val a = (if (dark) 0.34f else 0.62f) * strength
    val brush = Brush.linearGradient(
        0f to Color.White.copy(alpha = a.coerceAtMost(1f)),
        0.35f to Color.White.copy(alpha = a * 0.22f),
        0.7f to Color.White.copy(alpha = a * 0.10f),
        1f to Color.White.copy(alpha = a * 0.55f),
        start = rect.topLeft, end = rect.bottomRight
    )
    val sw = 1.dp.toPx()
    val inset = sw / 2f
    drawRoundRect(
        brush = brush,
        topLeft = Offset(rect.left + inset, rect.top + inset),
        size = Size(rect.width - sw, rect.height - sw),
        cornerRadius = CornerRadius((r - inset).coerceAtLeast(0f)),
        style = androidx.compose.ui.graphics.drawscope.Stroke(sw)
    )
    if (!dark) {
        // light mode: a faint dark outline keeps the white rim visible on white backgrounds
        drawRoundRect(
            color = Color.Black.copy(alpha = 0.06f * strength),
            topLeft = rect.topLeft, size = rect.size, cornerRadius = CornerRadius(r),
            style = androidx.compose.ui.graphics.drawscope.Stroke(sw * 0.8f)
        )
    }
}

/**
 * Fades scrolling content out at its top / bottom edges (iOS "scroll edge effect"), so text never reads
 * as a sharp ghost next to or below floating glass. Applied INSIDE a source, the glass sees the fade too.
 */
fun Modifier.scrollEdgeFade(top: Dp = 0.dp, bottom: Dp = 0.dp): Modifier {
    if (top <= 0.dp && bottom <= 0.dp) return this
    return this
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val t = top.toPx()
            val b = bottom.toPx()
            if (t > 0f) {
                drawRect(
                    Brush.verticalGradient(0f to Color.Transparent, 1f to Color.Black, startY = 0f, endY = t),
                    topLeft = Offset.Zero, size = Size(size.width, t), blendMode = BlendMode.DstIn
                )
            }
            if (b > 0f && size.height > b) {
                drawRect(
                    Brush.verticalGradient(0f to Color.Black, 1f to Color.Transparent, startY = size.height - b, endY = size.height),
                    topLeft = Offset(0f, size.height - b), size = Size(size.width, b), blendMode = BlendMode.DstIn
                )
            }
        }
}

/**
 * Interactive glass response (Apple: "elements lift up into glass when you interact"): on touch the
 * element swells slightly and a soft light blooms under the finger; it springs back on release.
 * Never consumes the touch, so it combines with clickable / pointer handlers placed after it.
 * [motion] false (system "remove animations") keeps only the light.
 */
fun Modifier.glassPress(enabled: Boolean = true, swell: Float = 0.04f, motion: () -> Boolean = { true }): Modifier = if (!enabled) this else composed {
    val scope = rememberCoroutineScope()
    val p = remember { Animatable(0f) }
    var at by remember { mutableStateOf(Offset.Unspecified) }
    this
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                at = down.position
                scope.launch { p.animateTo(1f, spring(dampingRatio = 0.6f, stiffness = 700f)) }
                do {
                    val ev = awaitPointerEvent(PointerEventPass.Initial)
                    ev.changes.firstOrNull { it.id == down.id }?.let { at = it.position }
                } while (ev.changes.any { it.pressed })
                scope.launch { p.animateTo(0f, spring(dampingRatio = 0.5f, stiffness = 320f)) }
            }
        }
        .graphicsLayer {
            val s = if (motion()) 1f + swell * p.value else 1f
            scaleX = s
            scaleY = s
        }
        .drawWithContent {
            drawContent()
            val v = p.value
            if (v > 0.01f) {
                val c = if (at.isSpecified) at else center
                drawRect(
                    Brush.radialGradient(
                        listOf(Color.White.copy(alpha = 0.20f * v), Color.Transparent),
                        center = c, radius = (size.maxDimension * 0.9f).coerceAtLeast(1f)
                    ),
                    blendMode = BlendMode.Plus
                )
            }
        }
}

/** Positions of this DrawScope's origin in each ready backdrop of [chain]; null if any is not ready. */
fun sourcesFor(chain: List<LiquidBackdrop>, me: LayoutCoordinates?): List<Pair<GraphicsLayer, Offset>>? {
    if (me == null || !me.isAttached || chain.isEmpty()) return null
    val out = ArrayList<Pair<GraphicsLayer, Offset>>(chain.size)
    for (bd in chain) {
        // Glass drawn while its own source is recording sits INSIDE that source: skip it (no feedback loop).
        if (bd.recording) continue
        val c = bd.coords ?: return null
        if (!bd.isReady) return null
        val off = runCatching { c.localPositionOf(me, Offset.Zero) }.getOrNull() ?: return null
        out.add((bd.layer ?: return null) to off)
    }
    return out.ifEmpty { null }
}
