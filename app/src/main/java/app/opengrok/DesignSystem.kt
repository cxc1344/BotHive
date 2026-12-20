package app.opengrok

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import app.opengrok.liquid.glassPress
import app.opengrok.liquid.scrollEdgeFade

/**
 * BotHive 0.9 design system「瘦身」.
 *
 * Concept: the command deck for one person running a hive of AI workers. Content surfaces are
 * matte, flat and opaque; glass lives only on the floating layer (dock, top bar once scrolled,
 * composer, sheets, Bix island). One accent (the user's accent, honey by default) marks primary
 * actions, selection, progress and the dock droplet. Everything here reads [HiveTheme.dark] so
 * the light and dark themes switch live with the system setting.
 */
object HiveTheme {
    /** Follows the system; App() updates it from isSystemInDarkTheme(). */
    val dark = mutableStateOf(true)
    val isDark: Boolean get() = dark.value
}

/** Colour tokens. Getters (not vals) so a theme switch recolours every reader. */
object HiveColors {
    val bg: Color get() = if (HiveTheme.isDark) Color(0xFF0B0B0C) else Color(0xFFF6F5F2)
    val surface: Color get() = if (HiveTheme.isDark) Color(0xFF151517) else Color(0xFFFFFFFF)
    val surfaceHigh: Color get() = if (HiveTheme.isDark) Color(0xFF1D1D20) else Color(0xFFEFEEEA)
    val hairline: Color get() = if (HiveTheme.isDark) Color(0x14FFFFFF) else Color(0x14000000)
    val ink: Color get() = if (HiveTheme.isDark) Color(0xFFF2F2F3) else Color(0xFF151517)
    val ink2: Color get() = if (HiveTheme.isDark) Color(0xFFA1A1A6) else Color(0xFF5F5F66)
    val ink3: Color get() = if (HiveTheme.isDark) Color(0xFF6B6B72) else Color(0xFF9A9AA1)
    val accent: Color get() = ThemeColor.currentColor
    /**
     * The accent when used as TEXT or a thin icon. On the light theme a bright accent (honey)
     * fails contrast on #F6F5F2, so it is darkened; fills keep [accent].
     */
    val accentInk: Color get() = if (HiveTheme.isDark) ThemeColor.currentColor
        else Color.hsv(ThemeColor.hue, ThemeColor.saturation.coerceAtLeast(0.6f), (ThemeColor.value * 0.58f).coerceIn(0f, 1f))
    /** Text/icon colour on top of the accent fill: near-black reads on every preset. */
    val onAccent: Color get() = Color(0xFF111112)
    val accentSoft: Color get() = accent.copy(alpha = if (HiveTheme.isDark) 0.16f else 0.20f)
    val success: Color get() = if (HiveTheme.isDark) Color(0xFF7FB98C) else Color(0xFF3E8A55)
    val warning: Color get() = if (HiveTheme.isDark) Color(0xFFD9A85B) else Color(0xFFA9711C)
    val danger: Color get() = if (HiveTheme.isDark) Color(0xFFD9776A) else Color(0xFFB8463A)
    /** Scrim under sheets and dialogs. */
    val scrim: Color get() = Color.Black.copy(alpha = if (HiveTheme.isDark) 0.52f else 0.28f)
    /** Glass veil colour for floating surfaces. */
    val glassVeil: Color get() = if (HiveTheme.isDark) Color(0xFF121214) else Color(0xFFFFFFFF)
}

/** Type scale: one sans family (the system CJK sans), fixed line heights, tabular numbers. */
object HiveType {
    private val family = FontFamily.Default
    private const val TNUM = "tnum"
    private fun s(size: Int, line: Int, w: FontWeight) = TextStyle(
        fontFamily = family, fontSize = size.sp, lineHeight = line.sp, fontWeight = w,
        fontFeatureSettings = TNUM
    )
    val display: TextStyle get() = s(34, 40, FontWeight.Light).copy(color = HiveColors.ink, letterSpacing = (-0.4).sp)
    val title1: TextStyle get() = s(28, 34, FontWeight.Normal).copy(color = HiveColors.ink, letterSpacing = (-0.2).sp)
    val title2: TextStyle get() = s(22, 28, FontWeight.SemiBold).copy(color = HiveColors.ink)
    val headline: TextStyle get() = s(17, 22, FontWeight.SemiBold).copy(color = HiveColors.ink)
    val body: TextStyle get() = s(15, 22, FontWeight.Normal).copy(color = HiveColors.ink)
    val bodyStrong: TextStyle get() = s(15, 22, FontWeight.Medium).copy(color = HiveColors.ink)
    val caption: TextStyle get() = s(13, 18, FontWeight.Normal).copy(color = HiveColors.ink2)
    val micro: TextStyle get() = s(11, 14, FontWeight.Medium).copy(color = HiveColors.ink3)
}

/** 4/8 spacing grid, radii and sizes. */
object HiveSpace {
    val xxs = 4.dp
    val xs = 8.dp
    val s = 12.dp
    val m = 16.dp
    val margin = 20.dp
    val l = 24.dp
    val xl = 32.dp
    val xxl = 40.dp
    val rowMin = 56.dp
    val touch = 48.dp
    val radiusRow = 12.dp
    val radiusSheet = 20.dp
    val radiusPill = 999.dp
    /** Room the floating dock occupies above the navigation bar. */
    val dockClearance = 96.dp
    /** v0.9.1: dock capsule height; the dock box adds 10dp above and below. */
    val dockHeight = 64.dp
    /** v0.9.1: how much of the page bottom fades out under the dock (dock box height). */
    val dockFade = 88.dp
    /** v0.9.1: floating top bar: 56dp capsule with 8dp margin above and below. */
    val topBarHeight = 56.dp
    val pageTop = 72.dp
}

// ------------------------------------------------------------------------------------ surfaces

/**
 * Matte content surface: opaque fill + 1dp hairline. This is what every card, row and chip uses.
 * (Formerly every surface was glass; 0.9 keeps glass for the floating layer only.)
 */
fun Modifier.matte(radius: Dp = HiveSpace.radiusRow, color: Color? = null, hairline: Boolean = true): Modifier =
    // v0.9.1: content cards are frosted「常规」glass over the wallpaper (opaque matte when glass is off).
    this.contentGlass(radius, color, hairline)

/**
 * Compatibility shim for the ~150 legacy call sites: same signature as the old glass modifier,
 * now renders a matte surface. Floating surfaces call [floatingGlass] explicitly.
 * [fallbackBg] keeps its meaning (the surface colour); an accent [tint] becomes a flat wash.
 */
@Composable
fun Modifier.harmonyGlass(
    thickness: ImmersiveThickness = ImmersiveThickness.REGULAR,
    radius: Dp = 20.dp,
    tint: Color = Color.Transparent,
    fallbackBg: Color = Card,
    lightEffect: Boolean = true,
    glowBoost: Float = 0f,
    light: Offset = Offset(-0.55f, -0.85f)
): Modifier {
    // Cap legacy radii to the 0.9 scale: rows/cards 12, sheets 20, pills stay pills.
    val r = when {
        radius >= 900.dp -> radius
        radius > 16.dp -> HiveSpace.radiusRow
        else -> radius
    }
    val shape = RoundedCornerShape(r)
    // v0.9.1: surfaces in the default surface colours become frosted content glass; any other fill
    // (accent buttons, status colours) stays solid so its meaning and contrast do not change.
    val surfaceLike = fallbackBg == HiveColors.surface || fallbackBg == HiveColors.surfaceHigh || fallbackBg == PILL
    var m = if (surfaceLike) this.contentGlass(r, fallbackBg, hairline = false) else this.clip(shape).background(fallbackBg)
    if (tint.alpha > 0.001f && tint != SheetGlassTint) m = m.background(tint.copy(alpha = tint.alpha.coerceAtMost(0.16f)))
    return m.border(BorderStroke(1.dp, HiveColors.hairline), shape)
}

// ------------------------------------------------------------------------------------ press

/** Press feedback for content: a quick, small scale dip (no overshoot, no tilt). */
fun Modifier.hivePress(enabled: Boolean = true, onClick: () -> Unit): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val motion = GlassStyle.motionEnabled
    val scale by animateFloatAsState(
        if (pressed && motion) 0.97f else 1f,
        spring(dampingRatio = 0.9f, stiffness = 900f), label = "hivePress"
    )
    this.graphicsLayer { scaleX = scale; scaleY = scale }
        .clickable(interactionSource = source, indication = null, enabled = enabled, onClick = onClick)
}

// ------------------------------------------------------------------------------------ top bar

/**
 * v0.9.1 top bar: a floating glass capsule (56dp, 12dp side margins, radius matching the dock) that
 * always sits above the page. The small title fades in as the large title ([HiveLargeTitle] with
 * `collapsed`) fades out, so the two are never visible at once. Pages put it in their GlassBox overlay
 * (see [HivePage]) and start their list at [HiveSpace.pageTop].
 */
@Composable
fun HiveTopBar(
    title: String,
    scrolled: Float,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    alwaysShowTitle: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {}
) {
    val f = scrolled.coerceIn(0f, 1f)
    Box(
        modifier.fillMaxWidth().statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .height(HiveSpace.topBarHeight)
            .floatingGlass(thickness = ImmersiveThickness.REGULAR, radius = HiveSpace.topBarHeight / 2)
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (onBack != null) {
                HiveIconButton(Ic.Back, "返回", onClick = onBack)
            } else {
                Spacer(Modifier.width(14.dp))
            }
            Box(Modifier.weight(1f), contentAlignment = if (onBack != null) Alignment.Center else Alignment.CenterStart) {
                val a = if (alwaysShowTitle) 1f else smallTitleAlpha(f)
                if (a > 0.01f) {
                    Text(
                        title, style = HiveType.headline, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.graphicsLayer { alpha = a }
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, content = actions)
            Spacer(Modifier.width(4.dp))
        }
    }
}

/** Small title in the bar: appears only in the second half of the collapse (no overlap with the large one). */
fun smallTitleAlpha(scrolled: Float): Float = ((scrolled.coerceIn(0f, 1f) - 0.5f) * 2f).coerceIn(0f, 1f)

/** Large title: gone by the middle of the collapse. */
fun largeTitleAlpha(scrolled: Float): Float = (1f - scrolled.coerceIn(0f, 1f) * 2f).coerceIn(0f, 1f)

/**
 * Page scaffold for 0.9.1: [content] is recorded as this page's backdrop (it fades out under the top bar
 * and, on dock tabs, under the dock); [topBar] and [overlay] (composer, sheets, buttons) float above it
 * and their glass samples the wallpaper and the page.
 */
@Composable
fun HivePage(
    modifier: Modifier = Modifier,
    dockTab: Boolean = false,
    topFade: Dp = HiveSpace.pageTop - 8.dp,
    topBar: @Composable BoxScope.() -> Unit = {},
    overlay: @Composable BoxScope.() -> Unit = {},
    content: @Composable BoxScope.() -> Unit
) {
    app.opengrok.liquid.GlassBox(
        modifier = modifier.fillMaxSize(),
        content = {
            Box(
                Modifier.fillMaxSize().scrollEdgeFade(top = topFade, bottom = if (dockTab) HiveSpace.dockFade else 0.dp),
                content = content
            )
        },
        overlay = {
            Box(Modifier.fillMaxWidth().align(Alignment.TopCenter)) { topBar() }
            overlay()
        }
    )
}

/** The large page title shown at the top of a scrolling page (collapses into [HiveTopBar]). */
@Composable
fun HiveLargeTitle(text: String, subtitle: String = "", modifier: Modifier = Modifier, collapsed: Float = 0f) {
    Column(
        modifier.fillMaxWidth().graphicsLayer { alpha = largeTitleAlpha(collapsed) }
            .padding(horizontal = HiveSpace.margin).padding(top = 4.dp, bottom = 12.dp)
    ) {
        Text(text, style = HiveType.display)
        if (subtitle.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(subtitle, style = HiveType.caption)
        }
    }
}

/** 48dp icon button without a container (sits on glass or on the page). */
@Composable
fun HiveIconButton(icon: ImageVector, desc: String?, tint: Color = HiveColors.ink, badge: Boolean = false, onClick: () -> Unit) {
    Box(Modifier.size(HiveSpace.touch).clip(CircleShape).glassPress(swell = 0.06f, motion = { GlassStyle.motionEnabled }).hivePress(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, desc, tint = tint, modifier = Modifier.size(22.dp))
        if (badge) Box(Modifier.align(Alignment.TopEnd).padding(top = 11.dp, end = 11.dp).size(8.dp).clip(CircleShape).background(HiveColors.danger))
    }
}

// ------------------------------------------------------------------------------------ lists

@Composable
fun HiveSectionHeader(text: String, modifier: Modifier = Modifier, action: String? = null, onAction: (() -> Unit)? = null) {
    Row(
        modifier.fillMaxWidth().padding(start = HiveSpace.margin, end = 8.dp, top = 24.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, style = HiveType.headline, modifier = Modifier.weight(1f))
        if (action != null && onAction != null) {
            Box(Modifier.heightIn(min = 40.dp).clip(RoundedCornerShape(HiveSpace.radiusPill)).clickable(onClick = onAction).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                Text(action, style = HiveType.caption.copy(color = HiveColors.accentInk, fontWeight = FontWeight.Medium))
            }
        }
    }
}

/**
 * Standard list row: 56dp minimum, optional leading slot, title + one-line subtitle, trailing slot,
 * chevron when tappable. Rows sit inside a [HiveGroup] (one matte card) or stand alone.
 */
@Composable
fun HiveListRow(
    title: String,
    subtitle: String = "",
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    chevron: Boolean = true,
    titleColor: Color = HiveColors.ink,
    onClick: (() -> Unit)? = null
) {
    Row(
        modifier.fillMaxWidth().defaultMinSize(minHeight = HiveSpace.rowMin)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = HiveSpace.m, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(HiveSpace.s))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = HiveType.body.copy(color = titleColor), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) Text(subtitle, style = HiveType.caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (trailing != null) {
            Spacer(Modifier.width(HiveSpace.xs))
            trailing()
        }
        if (onClick != null && chevron) {
            Spacer(Modifier.width(4.dp))
            Icon(Ic.Chevron, null, tint = HiveColors.ink3, modifier = Modifier.size(16.dp))
        }
    }
}

/** A matte card that groups rows with inset hairline dividers. */
@Composable
fun HiveGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = HiveSpace.margin).matte(),
        content = content
    )
}

@Composable
fun HiveDivider(inset: Dp = HiveSpace.m) {
    Box(Modifier.fillMaxWidth().padding(start = inset).height(1.dp).background(HiveColors.hairline))
}

/** Matte card with 16dp padding. */
@Composable
fun HiveCard(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth().then(if (onClick != null) Modifier.hivePress(onClick = onClick) else Modifier)
            .matte().padding(HiveSpace.m),
        content = content
    )
}

// ------------------------------------------------------------------------------------ buttons

enum class HiveButtonKind { Primary, Secondary, Tertiary, Danger }

@Composable
fun HiveButton(
    text: String,
    modifier: Modifier = Modifier,
    kind: HiveButtonKind = HiveButtonKind.Primary,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    compact: Boolean = false,
    onClick: () -> Unit
) {
    val (bg, fg) = when (kind) {
        HiveButtonKind.Primary -> HiveColors.accent to HiveColors.onAccent
        HiveButtonKind.Secondary -> HiveColors.surfaceHigh to HiveColors.ink
        HiveButtonKind.Tertiary -> Color.Transparent to HiveColors.accentInk
        HiveButtonKind.Danger -> HiveColors.danger.copy(alpha = 0.14f) to HiveColors.danger
    }
    Row(
        modifier.heightIn(min = if (compact) 36.dp else HiveSpace.touch)
            .clip(RoundedCornerShape(HiveSpace.radiusPill))
            .background(if (enabled) bg else HiveColors.surfaceHigh)
            .glassPress(enabled = enabled, motion = { GlassStyle.motionEnabled })
            .hivePress(enabled = enabled, onClick = onClick)
            .padding(horizontal = if (compact) 14.dp else 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        val c = if (enabled) fg else HiveColors.ink3
        if (icon != null) {
            Icon(icon, null, tint = c, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(text, style = (if (compact) HiveType.caption else HiveType.bodyStrong).copy(color = c, fontWeight = FontWeight.SemiBold), maxLines = 1)
    }
}

@Composable
fun HiveChipPill(text: String, selected: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier.heightIn(min = 36.dp)
            .clip(RoundedCornerShape(HiveSpace.radiusPill))
            .background(if (!enabled) HiveColors.surfaceHigh else if (selected) HiveColors.accentSoft else HiveColors.surface)
            .border(1.dp, if (selected && enabled) HiveColors.accent.copy(alpha = 0.55f) else HiveColors.hairline, RoundedCornerShape(HiveSpace.radiusPill))
            .glassPress(swell = 0.05f, motion = { GlassStyle.motionEnabled })
            .clickable(enabled = enabled, role = androidx.compose.ui.semantics.Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, style = HiveType.caption.copy(
            color = if (!enabled) HiveColors.ink3 else if (selected) HiveColors.ink else HiveColors.ink2,
            fontWeight = if (selected && enabled) FontWeight.SemiBold else FontWeight.Normal
        ), maxLines = 1)
    }
}

/** Matte segmented control for content (the glass droplet version is reserved for the dock). */
@Composable
fun HiveSegmented(options: List<String>, selected: Int, modifier: Modifier = Modifier, onSelect: (Int) -> Unit) {
    Row(
        modifier.height(40.dp).clip(RoundedCornerShape(HiveSpace.radiusPill)).background(HiveColors.surfaceHigh).padding(3.dp)
    ) {
        options.forEachIndexed { i, o ->
            val sel = i == selected
            Box(
                Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(HiveSpace.radiusPill))
                    .background(if (sel) HiveColors.surface else Color.Transparent)
                    .then(if (sel) Modifier.border(1.dp, HiveColors.hairline, RoundedCornerShape(HiveSpace.radiusPill)) else Modifier)
                    .glassPress(swell = 0.03f, motion = { GlassStyle.motionEnabled })
                    .clickable { onSelect(i) },
                contentAlignment = Alignment.Center
            ) {
                Text(o, style = HiveType.caption.copy(color = if (sel) HiveColors.ink else HiveColors.ink2, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal))
            }
        }
    }
}

@Composable
fun HiveTextField(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    singleLine: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default
) {
    BasicTextField(
        value = value, onValueChange = onChange, singleLine = singleLine,
        textStyle = HiveType.body, cursorBrush = SolidColor(HiveColors.accent),
        keyboardOptions = keyboardOptions,
        modifier = modifier.fillMaxWidth().heightIn(min = HiveSpace.touch).matte().padding(horizontal = 14.dp, vertical = 13.dp),
        decorationBox = { inner ->
            Box {
                if (value.isEmpty()) Text(placeholder, style = HiveType.body.copy(color = HiveColors.ink3))
                inner()
            }
        }
    )
}

// ------------------------------------------------------------------------------------ status

enum class HiveTone { Neutral, Accent, Success, Warning, Danger }

fun HiveTone.color(): Color = when (this) {
    HiveTone.Neutral -> HiveColors.ink2
    HiveTone.Accent -> HiveColors.accentInk
    HiveTone.Success -> HiveColors.success
    HiveTone.Warning -> HiveColors.warning
    HiveTone.Danger -> HiveColors.danger
}

@Composable
fun HiveStatusBadge(text: String, tone: HiveTone = HiveTone.Neutral) {
    val c = tone.color()
    Row(
        Modifier.clip(RoundedCornerShape(HiveSpace.radiusPill)).background(c.copy(alpha = 0.12f)).padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(c))
        Spacer(Modifier.width(5.dp))
        Text(text, style = HiveType.micro.copy(color = c))
    }
}

/** Count badge (numbers are tabular). */
@Composable
fun HiveCountBadge(n: Int, modifier: Modifier = Modifier) {
    if (n <= 0) return
    Box(
        modifier.defaultMinSize(minWidth = 18.dp, minHeight = 18.dp).clip(RoundedCornerShape(HiveSpace.radiusPill))
            .background(HiveColors.danger).padding(horizontal = 5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(if (n > 99) "99+" else "$n", style = HiveType.micro.copy(color = Color.White, fontSize = 10.sp, lineHeight = 12.sp))
    }
}

/** Thin progress bar in the accent colour. */
@Composable
fun HiveProgress(fraction: Float, modifier: Modifier = Modifier) {
    val f = fraction.coerceIn(0f, 1f)
    Box(modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(HiveColors.surfaceHigh)) {
        Box(Modifier.fillMaxWidth(f).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(HiveColors.accent))
    }
}

/** Empty state: the Bix pixel bee and one line. */
@Composable
fun HiveEmptyState(line: String, modifier: Modifier = Modifier, action: String? = null, onAction: (() -> Unit)? = null) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = HiveSpace.margin, vertical = HiveSpace.xl),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        PixelBeePet(size = 44.dp, mood = BeeMood.Cheerful)
        Spacer(Modifier.height(12.dp))
        Text(line, style = HiveType.caption, textAlign = TextAlign.Center)
        if (action != null && onAction != null) {
            Spacer(Modifier.height(16.dp))
            HiveButton(action, kind = HiveButtonKind.Secondary, compact = true, onClick = onAction)
        }
    }
}

/** v0.9.1: one slider look everywhere: accent fill, quiet track, a white bead thumb. */
@Composable
fun hiveSliderColors(): androidx.compose.material3.SliderColors = androidx.compose.material3.SliderDefaults.colors(
    thumbColor = if (HiveTheme.isDark) Color(0xFFF7F4EE) else Color.White,
    activeTrackColor = HiveColors.accent,
    inactiveTrackColor = HiveColors.ink3.copy(alpha = 0.28f),
    activeTickColor = HiveColors.onAccent.copy(alpha = 0.35f),
    inactiveTickColor = HiveColors.ink3.copy(alpha = 0.45f)
)
