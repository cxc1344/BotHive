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
            if (animate) {
                cameraDistance = 14f * density
                rotationX = rotX
                rotationY = rotY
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
): Modifier = this
    .clip(RoundedCornerShape(radius))
    .background(Color(0xFF12141A))
    .border(
        width = 0.75.dp,
        brush = Brush.linearGradient(
            colors = if (accentBorder != null) {
                listOf(accentBorder.copy(alpha = 0.55f), Color(0x16FFFFFF), accentBorder.copy(alpha = 0.18f))
            } else {
                listOf(Color(0x2EFFFFFF), Color(0x0EFFFFFF), Color(0x18FFFFFF))
            }
        ),
        shape = RoundedCornerShape(radius)
    )

/**
 * iOS 27 Scroll-Edge Separation Scrim (`04-ios27-liquid-glass.md`):
 * Soft Titanium Obsidian gradient behind floating headers so scrolling content glides cleanly
 * underneath without fighting the floating glass controls.
 */
fun Modifier.tasteScrollEdgeScrim(fromTop: Boolean = true): Modifier = this.drawBehind {
    val colors = if (fromTop) {
        listOf(Color(0xF50B0C0E), Color(0xC80B0C0E), Color(0x000B0C0E))
    } else {
        listOf(Color(0x000B0C0E), Color(0xC80B0C0E), Color(0xF50B0C0E))
    }
    drawRect(
        brush = Brush.verticalGradient(colors = colors, startY = 0f, endY = size.height)
    )
}

/**
 * Directional Specular Rim Catchlight overlay for Hero Liquid Glass surfaces (iOS 27 5-layer spec).
 */
fun Modifier.tasteSpecularRim(radius: Dp = 22.dp, accent: Color = Color.White): Modifier = this.drawBehind {
    val r = CornerRadius(radius.toPx(), radius.toPx())
    drawRoundRect(
        brush = Brush.linearGradient(
            colors = listOf(
                accent.copy(alpha = 0.34f),
                Color.Transparent,
                Color(0x1CFFFFFF)
            ),
            start = Offset.Zero,
            end = Offset(size.width, size.height)
        ),
        cornerRadius = r,
        style = Stroke(width = 1.dp.toPx())
    )
}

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
