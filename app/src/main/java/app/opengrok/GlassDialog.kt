package app.opengrok

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.opengrok.liquid.LocalGlassBackdrops

/**
 * v0.9.1: the app's alert dialog, a frosted glass card. Same name and parameters as Material 3's
 * AlertDialog so every call site in this package picks it up unchanged. A dialog is its own window, so
 * its glass never samples the live page (layers are not shared across windows): it uses the frosted
 * wallpaper + a strong tint, which keeps text fully legible.
 */
@Composable
fun AlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    icon: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    @Suppress("UNUSED_PARAMETER") shape: Shape = RoundedCornerShape(28.dp),
    containerColor: Color = Color.Unspecified,
    iconContentColor: Color = Color.Unspecified,
    titleContentColor: Color = Color.Unspecified,
    textContentColor: Color = Color.Unspecified,
    @Suppress("UNUSED_PARAMETER") tonalElevation: Dp = 0.dp,
    properties: DialogProperties = DialogProperties()
) {
    Dialog(onDismissRequest = onDismissRequest, properties = properties) {
        CompositionLocalProvider(LocalGlassBackdrops provides emptyList()) {
            val tint = if (containerColor.isSpecifiedColor() && containerColor.alpha > 0.01f) containerColor.copy(alpha = 0.18f) else Color.Transparent
            Box(
                modifier.widthIn(min = 280.dp, max = 560.dp)
                    .floatingGlass(thickness = ImmersiveThickness.ULTRA_THICK, radius = 28.dp, tint = tint, lens = false)
                    .padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 16.dp)
            ) {
                Column(Modifier.fillMaxWidth()) {
                    if (icon != null) {
                        CompositionLocalProvider(LocalContentColor provides iconContentColor.or(HiveColors.accentInk)) {
                            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { icon() }
                        }
                        Spacer(Modifier.height(16.dp))
                    }
                    if (title != null) {
                        val c = titleContentColor.or(HiveColors.ink)
                        CompositionLocalProvider(
                            LocalContentColor provides c,
                            LocalTextStyle provides HiveType.title2.copy(color = c)
                        ) { title() }
                        Spacer(Modifier.height(12.dp))
                    }
                    if (text != null) {
                        val c = textContentColor.or(HiveColors.ink2)
                        Box(Modifier.weightless()) {
                            CompositionLocalProvider(
                                LocalContentColor provides c,
                                LocalTextStyle provides HiveType.body.copy(color = c)
                            ) { text() }
                        }
                        Spacer(Modifier.height(20.dp))
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CompositionLocalProvider(LocalContentColor provides HiveColors.accentInk) {
                            dismissButton?.invoke()
                            confirmButton()
                        }
                    }
                }
            }
        }
    }
}

private fun Color.isSpecifiedColor(): Boolean = this != Color.Unspecified
private fun Color.or(fallback: Color): Color = if (this == Color.Unspecified) fallback else this
private fun Modifier.weightless(): Modifier = this
