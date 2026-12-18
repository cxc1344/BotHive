package app.opengrok

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.opengrok.liquid.GlassRenderer
import app.opengrok.liquid.GlassSpec
import app.opengrok.liquid.LiquidCaps
import app.opengrok.liquid.LiquidTier
import app.opengrok.liquid.LiquidTiers
import app.opengrok.liquid.LocalGlassBackdrops
import app.opengrok.liquid.drawGlassRim
import app.opengrok.liquid.sourcesFor

/**
 * BotHive 0.9.1「水珠」: glass for the FLOATING layer (dock, top bar, composer, sheets, dialogs, Bix island).
 *
 * The surface samples the backdrops published by the [app.opengrok.liquid.GlassBox] it sits in
 * ([LocalGlassBackdrops]) through one [GlassRenderer]:
 *  - Android 13+: live blur + one-pass AGSL lens (refraction at the rim, rim light, at「极透」also
 *    magnification and colour dispersion);
 *  - Android 12/12L: live blur + tint + drawn rim;
 *  - Android 8-11, or when no backdrop is ready: the pre-frosted wallpaper + tint + rim (static).
 * Glass intensity「纯色」(tier Off) draws an opaque surface.
 */
object LiquidGlassTier {
    val current: LiquidTier get() = LiquidTiers.resolve(Build.VERSION.SDK_INT, GlassStyle.tier.value.glassLayers)
}

/** Material for one floating surface, derived from thickness, theme and the user's glass intensity. */
internal fun floatingSpec(
    thickness: ImmersiveThickness,
    tint: Color,
    dark: Boolean,
    intensity: Float,
    highest: Boolean,
    glowBoost: Float,
    lightEffect: Boolean,
    lens: Boolean
): GlassSpec {
    val veil = HiveColors.glassVeil
    val tintColor = if (tint.alpha > 0.001f) lerp(veil, tint.copy(alpha = 1f), tint.alpha.coerceAtMost(0.45f)) else veil
    // Cover under text: thicker materials and lower intensity cover more. Never fully clear.
    val cover = ((if (dark) 0.30f else 0.40f) + thickness.veilAlpha * 0.62f + (1f - intensity) * 0.26f).coerceIn(0.26f, 0.84f)
    return GlassSpec(
        blur = (thickness.blurRadius * 0.55f).coerceIn(3f, 18f).dp,
        refractionHeight = (10f + thickness.edgePx * 0.22f).dp,
        refractionAmount = (8f + 10f * intensity).dp,
        zoom = if (highest) 1.04f else 1f,
        dispersion = if (highest) 0.45f else 0f,
        saturation = if (dark) 1.5f else 1.3f,
        tint = tintColor.copy(alpha = cover),
        brightness = 0f,
        rim = if (lightEffect) 1f else 0.6f,
        glow = glowBoost.coerceIn(0f, 1f),
        dark = dark,
        lens = lens
    )
}

private class GlassPos {
    var coords: LayoutCoordinates? = null
    var root by mutableStateOf(Offset.Zero)
}

/**
 * Floating liquid glass. [lens] false keeps blur + tint only (very large sheets: the lens would cost a
 * full-screen shader pass for an effect nobody sees in the middle of a sheet).
 */
@Composable
fun Modifier.floatingGlass(
    thickness: ImmersiveThickness = ImmersiveThickness.REGULAR,
    radius: Dp = 20.dp,
    tint: Color = Color.Transparent,
    fallbackBg: Color = HiveColors.glassVeil,
    lightEffect: Boolean = true,
    glowBoost: Float = 0f,
    @Suppress("UNUSED_PARAMETER") light: Offset = Offset(-0.55f, -0.85f),
    lens: Boolean = true
): Modifier {
    val tier = GlassStyle.tier.value
    val shape = RoundedCornerShape(radius)
    if (!tier.glassLayers) {
        return this.clip(shape).background(HiveColors.surface)
    }
    val density = LocalDensity.current
    val radiusPx = with(density) { radius.toPx() }
    val chain = LocalGlassBackdrops.current
    val layer = if (LiquidCaps.renderEffect) rememberGraphicsLayer() else null
    val renderer = remember(layer) { layer?.let { GlassRenderer(it) } }
    val pos = remember { GlassPos() }
    val dark = HiveTheme.isDark
    val spec = floatingSpec(
        thickness, tint, dark, GlassStyle.effectiveIntensity, tier.shader, glowBoost, lightEffect, lens
    )
    return this
        .onGloballyPositioned {
            pos.coords = it
            val p = it.positionInRoot()
            if (p != pos.root) pos.root = p
        }
        .drawWithContent {
            @Suppress("UNUSED_VARIABLE") val anchor = pos.root // redraw when the surface moves
            val rect = Rect(Offset.Zero, size)
            val r = radiusPx.coerceAtMost(size.minDimension / 2f)
            val live = LiquidCaps.renderEffect && run {
                val srcs = sourcesFor(chain, pos.coords)
                srcs != null && renderer != null && renderer.draw(this, srcs, rect, r, spec)
            }
            if (!live) drawStaticGlass(pos.root, rect, r, spec, fallbackBg)
            drawContent()
        }
        .clip(shape)
}

/** Android 8-11 (and "no backdrop yet"): frosted wallpaper + tint + rim, nothing blurred per frame. */
internal fun DrawScope.drawStaticGlass(root: Offset, rect: Rect, r: Float, spec: GlassSpec, fallbackBg: Color) {
    val cr = CornerRadius(r, r)
    val frosted = drawFrostedWallpaper(root, rect, r)
    if (!frosted) drawRoundRect(fallbackBg.copy(alpha = 0.94f), rect.topLeft, rect.size, cr)
    // the static sample hides what scrolls below, so the tint can stay lighter than the live path
    drawRoundRect(spec.tint.copy(alpha = (spec.tint.alpha * 0.85f + 0.08f).coerceAtMost(0.9f)), rect.topLeft, rect.size, cr)
    drawGlassRim(rect, r, spec.rim, spec.dark)
    if (spec.glow > 0.01f) drawRoundRect(Color.White.copy(alpha = 0.06f * spec.glow), rect.topLeft, rect.size, cr)
}
