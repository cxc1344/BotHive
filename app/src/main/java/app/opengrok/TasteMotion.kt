package app.opengrok

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Taste Engine v5.1 — Android Jetpack Compose Optical & Motion Primitives.
 *
 * Implements:
 *  - Calibrated Elastic Spring (`dampingRatio = 0.68f`, `stiffness = 380f`, crisp 6-8% overshoot).
 *  - Localized Touch-Pressure 3D Tilt + press-down Haptic Feedback (`08-cross-platform-motion.md`).
 *  - iOS 27 Architectural Placement Law: anti-glass-on-glass matte obsidian cards with directional
 *    top-left specular hairline & subtle edge darkening (`04-ios27-liquid-glass.md`).
 *  - iOS 27 Scroll-Edge Separation Scrim behind floating headers (`04-ios27-liquid-glass.md`).
 *  - "Subtract, Don't Add · Color Is An Event" semantic event badges (`11-gpt-bold-and-anti-convergence.md`).
 */
val TasteElasticSpring = spring<Float>(
    dampingRatio = 0.68f,
    stiffness = 380f
)

/**
 * Tactile 3D touch-pressure tilt + crisp elastic press scale + instant press-down haptic feedback.
 * Honours [GlassStyle.motionEnabled] (falls back to flat instant tap when motion is disabled).
 */
fun Modifier.tasteTouchTilt(
    maxTiltDeg: Float = 4.5f,
    pressScaleTarget: Float = 0.972f,
    onClick: () -> Unit
): Modifier = composed {
    val haptic = LocalHapticFeedback.current
    val animate = GlassStyle.motionEnabled
    var pressed by remember { mutableStateOf(false) }
    var normX by remember { mutableFloatStateOf(0f) }
    var normY by remember { mutableFloatStateOf(0f) }

    val scale by animateFloatAsState(
        targetValue = if (pressed && animate) pressScaleTarget else 1f,
        animationSpec = TasteElasticSpring,
        label = "taste-scale"
    )
    val rotX by animateFloatAsState(
        targetValue = if (pressed && animate) -normY * maxTiltDeg else 0f,
        animationSpec = TasteElasticSpring,
        label = "taste-rotx"
    )
    val rotY by animateFloatAsState(
        targetValue = if (pressed && animate) normX * maxTiltDeg else 0f,
        animationSpec = TasteElasticSpring,
        label = "taste-roty"
    )

    this
        .graphicsLayer {
            // v0.9.0: press feedback only (no 3D tilt).
            if (animate) {
                scaleX = scale
                scaleY = scale
            }
        }
        .pointerInput(onClick) {
            detectTapGestures(
                onPress = { offset ->
                    val w = size.width.coerceAtLeast(1).toFloat()
                    val h = size.height.coerceAtLeast(1).toFloat()
                    normX = ((offset.x / w) * 2f - 1f).coerceIn(-1f, 1f)
                    normY = ((offset.y / h) * 2f - 1f).coerceIn(-1f, 1f)
                    pressed = true
                    runCatching { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
                    val released = tryAwaitRelease()
                    pressed = false
                    if (released) onClick()
                }
            )
        }
}

/**
 * Taste Engine Anti-Glass-on-Glass Matte Obsidian Surface:
 * Used for nested rows, code blocks, and data tiles inside a Liquid Glass section so double
 * refraction never blurs legibility, while preserving a directional top-left specular hairline.
 */
fun Modifier.tasteMatteCard(
    radius: Dp = 16.dp,
    accentBorder: Color? = null
): Modifier = composed {
    // v0.9.0: a plain matte token surface (accent border kept as a flat 1dp line when asked for).
    val r = if (radius > 16.dp) HiveSpace.radiusRow else radius
    this.clip(RoundedCornerShape(r))
        .background(HiveColors.surfaceHigh)
        .border(1.dp, accentBorder?.copy(alpha = 0.5f) ?: HiveColors.hairline, RoundedCornerShape(r))
}

/**
 * iOS 27 Scroll-Edge Separation Scrim (`04-ios27-liquid-glass.md`):
 * Soft Titanium Obsidian gradient behind floating headers so scrolling content glides cleanly
 * underneath without fighting the floating glass controls.
 */
fun Modifier.tasteScrollEdgeScrim(fromTop: Boolean = true): Modifier = this.drawBehind {
    // v0.9.0: page headers sit on the flat page colour; no gradient scrim.
    drawRect(HiveColors.bg)
}

/** v0.9.0: no specular rims on content (matte surfaces carry a hairline instead). */
fun Modifier.tasteSpecularRim(radius: Dp = 22.dp, accent: Color = Color.White): Modifier = this

/** "Color Is An Event" crisp studio status pill. */
@Composable
fun TasteEventBadge(label: String, accent: Color, modifier: Modifier = Modifier) {
    Row(
        modifier
            .clip(RoundedCornerShape(999.dp))
            .background(accent.copy(alpha = 0.14f))
            .border(0.6.dp, accent.copy(alpha = 0.38f), RoundedCornerShape(999.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(Modifier.size(5.dp).clip(CircleShape).background(accent))
        Text(label, color = accent, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)
    }
}
