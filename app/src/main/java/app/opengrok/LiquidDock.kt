package app.opengrok

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.opengrok.liquid.GlassRenderer
import app.opengrok.liquid.GlassSpec
import app.opengrok.liquid.LiquidCaps
import app.opengrok.liquid.LocalGlassBackdrops
import app.opengrok.liquid.drawGlassRim
import app.opengrok.liquid.sourcesFor
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Pure geometry of the dock (unit-tested). Positions are px along the bar's inner width. */
object DockMath {
    /** The tab under [x] on a bar [width] wide with [count] equal slots. */
    fun indexAt(x: Float, width: Float, count: Int): Int {
        if (count <= 0 || width <= 0f || x.isNaN()) return 0
        return (x / (width / count)).toInt().coerceIn(0, count - 1)
    }

    fun centerOf(index: Int, width: Float, count: Int): Float {
        if (count <= 0) return 0f
        val i = index.coerceIn(0, count - 1)
        return (i + 0.5f) * width / count
    }

    /** Where the droplet centre may go: it stays inside the first / last slot centres. */
    fun clampCenter(x: Float, width: Float, count: Int): Float {
        if (count <= 0) return x
        val lo = centerOf(0, width, count)
        val hi = centerOf(count - 1, width, count)
        return x.coerceIn(lo, hi)
    }

    /** Horizontal stretch 0..0.45 from the droplet's speed (px/s); [ref] is the speed of a full stretch. */
    fun stretch(velocity: Float, ref: Float): Float =
        if (ref <= 0f) 0f else (abs(velocity) / ref * 0.45f).coerceIn(0f, 0.45f)

    /** Droplet scale while pressed: 1 at rest, [lift] (about 1.3) fully pressed. */
    fun swell(press: Float, lift: Float = 1.3f): Float = 1f + (lift - 1f) * press.coerceIn(0f, 1f)
}

private class DockCoords { var c: LayoutCoordinates? = null }

/**
 * The floating dock: a glass capsule with [count] tabs and one liquid droplet marking the selection.
 *
 * Tap or drag anywhere on the bar. On touch the droplet swells (~1.3x, even for a plain tap), grows past
 * the bar's edges and turns into a clear lens over the page (Android 13+: refraction; at「极透」also
 * magnification and colour dispersion). Dragging, it follows the finger on a spring and stretches with
 * its speed; on release it springs into the tab it is over. The accent-coloured icons are revealed only
 * inside the droplet. With animations removed (system setting) the selection just changes tint.
 */
@Composable
fun LiquidDock(
    count: Int,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 64.dp,
    labels: List<String> = emptyList(),
    item: @Composable (index: Int, highlighted: Boolean) -> Unit
) {
    if (count <= 0) return
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val slop = LocalViewConfiguration.current.touchSlop
    val scope = rememberCoroutineScope()
    val motion = GlassStyle.motionEnabled
    val tier = GlassStyle.tier.value
    val chain = LocalGlassBackdrops.current
    val selState by rememberUpdatedState(selected)
    val onSelectState by rememberUpdatedState(onSelect)
    val motionState by rememberUpdatedState(motion)

    BoxWithConstraints(modifier.height(height)) {
        val padPx = with(density) { 4.dp.toPx() }
        val widthPx = (constraints.maxWidth.toFloat() - padPx * 2f).coerceAtLeast(1f)
        val cx = remember { Animatable(Float.NaN) }
        val press = remember { Animatable(0f) }
        var hover by remember { mutableIntStateOf(-1) }

        // follow external selection changes (back gesture, deep links) when not touching
        LaunchedEffect(selected, widthPx, motion) {
            val target = DockMath.centerOf(selected, widthPx, count)
            if (cx.value.isNaN() || !motion) cx.snapTo(target)
            else if (press.value < 0.01f) cx.animateTo(target, spring(dampingRatio = 0.72f, stiffness = 420f))
        }

        val settle = spring<Float>(dampingRatio = 0.62f, stiffness = 380f)
        val follow = spring<Float>(dampingRatio = 0.82f, stiffness = 1100f)
        val gestures = Modifier.pointerInput(count, widthPx) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val tracker = VelocityTracker()
                tracker.addPosition(down.uptimeMillis, down.position)
                val m = motionState
                if (m) scope.launch { press.animateTo(1f, spring(dampingRatio = 0.55f, stiffness = 650f)) }
                var dragging = false
                var lastX = down.position.x - padPx
                var released = false
                while (true) {
                    val ev = awaitPointerEvent()
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                    if (!ch.pressed) { released = true; lastX = ch.position.x - padPx; break }
                    tracker.addPosition(ch.uptimeMillis, ch.position)
                    lastX = ch.position.x - padPx
                    if (!dragging && abs(ch.position.x - down.position.x) > slop) dragging = true
                    if (dragging) {
                        ch.consume()
                        val t = DockMath.clampCenter(lastX, widthPx, count)
                        if (m) scope.launch { cx.animateTo(t, follow) } else scope.launch { cx.snapTo(t) }
                        val h = DockMath.indexAt(t, widthPx, count)
                        if (h != hover) {
                            if (hover >= 0) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            hover = h
                        }
                    }
                }
                val idx = if (released || dragging) DockMath.indexAt(lastX.coerceIn(0f, widthPx - 0.5f), widthPx, count) else selState
                hover = -1
                if (released || dragging) {
                    if (idx != selState) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelectState(idx)
                    }
                }
                val v = runCatching { tracker.calculateVelocity().x }.getOrDefault(0f)
                val target = DockMath.centerOf(idx, widthPx, count)
                if (m) {
                    scope.launch { cx.animateTo(target, settle, initialVelocity = if (dragging) v else 0f) }
                    scope.launch { press.animateTo(0f, spring(dampingRatio = 0.5f, stiffness = 300f)) }
                } else {
                    scope.launch { cx.snapTo(target); press.snapTo(0f) }
                }
            }
        }

        val dark = HiveTheme.isDark
        val accent = HiveColors.accent
        val slotW = widthPx / count
        val baseH = with(density) { (height - 8.dp).toPx() }
        val stretchRef = with(density) { 2400.dp.toPx() }
        val highest = tier.shader
        val lensSpec = GlassSpec(
            blur = if (LiquidCaps.runtimeShader) 0.6.dp else 2.dp,
            refractionHeight = 14.dp,
            refractionAmount = 16.dp,
            zoom = if (highest) 1.16f else 1.06f,
            dispersion = if (highest) 0.9f else 0f,
            saturation = 1.25f,
            tint = (if (dark) Color.White else Color.White).copy(alpha = if (dark) 0.04f else 0.10f),
            rim = 1.2f,
            glow = 0f,
            dark = dark,
            lens = true
        )
        val layer = if (LiquidCaps.renderEffect) rememberGraphicsLayer() else null
        val renderer = remember(layer) { layer?.let { GlassRenderer(it) } }
        val coords = remember { DockCoords() }
        val path = remember { Path() }

        fun dropletRect(boxH: Float): Rect {
            val c = (if (cx.value.isNaN()) DockMath.centerOf(selState, widthPx, count) else cx.value) + padPx
            val p = press.value
            val s = DockMath.swell(p)
            val st = if (motion) DockMath.stretch(cx.velocity, stretchRef) else 0f
            val w = (slotW - padPx) * s * (1f + st)
            val h = baseH * s * (1f - 0.22f * st)
            val cy = boxH / 2f
            return Rect(c - w / 2f, cy - h / 2f, c + w / 2f, cy + h / 2f)
        }

        // 1) the glass bar with the plain icons
        Box(
            Modifier.fillMaxSize().floatingGlass(thickness = ImmersiveThickness.THICK, radius = height / 2)
        ) {
            Row(Modifier.fillMaxSize().padding(horizontal = 4.dp)) {
                for (i in 0 until count) {
                    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) { item(i, false) }
                }
            }
        }
        // 2) the droplet (accent wash at rest, clear lens while touched), may extend past the bar
        Box(
            Modifier.fillMaxSize()
                .onGloballyPositioned { coords.c = it }
                .drawBehind {
                    val rect = dropletRect(size.height)
                    val r = rect.height / 2f
                    val p = press.value
                    val cr = CornerRadius(r, r)
                    val washA = if (dark) 0.20f else 0.24f
                    if (p < 0.99f) drawRoundRect(accent.copy(alpha = washA * (1f - p)), rect.topLeft, rect.size, cr)
                    if (p > 0.02f && tier.glassLayers) {
                        val srcs = if (LiquidCaps.renderEffect) sourcesFor(chain, coords.c) else null
                        val live = srcs != null && renderer != null && renderer.draw(this, srcs, rect, r, lensSpec.copy(glow = p), alpha = p)
                        if (!live) {
                            // Android 8-11: a bright clear-ish bead with a rim, no sampling
                            drawRoundRect(Color.White.copy(alpha = (if (dark) 0.14f else 0.40f) * p), rect.topLeft, rect.size, cr)
                            drawRoundRect(accent.copy(alpha = 0.10f * p), rect.topLeft, rect.size, cr)
                        }
                        drawGlassRim(rect, r, 1.1f * p, dark)
                    } else if (p > 0.02f) {
                        drawRoundRect(accent.copy(alpha = washA * p), rect.topLeft, rect.size, cr)
                    }
                }
        )
        // 3) accent icons, visible only inside the droplet
        Row(
            Modifier.fillMaxSize().padding(horizontal = 4.dp).drawWithContent {
                val rect = dropletRect(size.height).translate(-padPx, 0f)
                path.reset()
                path.addRoundRect(RoundRect(rect, CornerRadius(rect.height / 2f, rect.height / 2f)))
                clipPath(path) { this@drawWithContent.drawContent() }
            }
        ) {
            for (i in 0 until count) {
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) { item(i, true) }
            }
        }
        // 4) touch + accessibility
        Row(Modifier.fillMaxSize().then(gestures)) {
            for (i in 0 until count) {
                val label = labels.getOrNull(i) ?: "${i + 1}"
                val isSel = i == selState
                Box(
                    Modifier.weight(1f).fillMaxHeight().semantics {
                        role = Role.Tab
                        this.selected = isSel
                        onClick(label) { onSelectState(i); true }
                    }
                )
            }
        }
    }
}

