package app.opengrok.liquid

/**
 * What the glass can do on this phone. Pure (no Android calls) so it is unit-tested.
 *
 *  - [Lens]    Android 13+ (API 33): live blur of the content behind + one-pass AGSL lens (edge refraction,
 *              magnification, dispersion, rim).
 *  - [Blur]    Android 12 / 12L (API 31-32): live RenderEffect blur + tint + drawn rim, no lens.
 *  - [Frosted] Android 8-11 (API 26-30): no live blur. Glass samples a pre-frosted 1/8-size copy of the
 *              wallpaper + tint + rim, so nothing is blurred per frame.
 *  - [Flat]    glass switched off in settings (intensity at「纯色」): opaque surfaces.
 */
enum class LiquidTier {
    Lens, Blur, Frosted, Flat;

    val liveBackdrop: Boolean get() = this == Lens || this == Blur
}

object LiquidTiers {
    const val API_LENS = 33
    const val API_BLUR = 31

    fun forSdk(sdk: Int): LiquidTier = when {
        sdk >= API_LENS -> LiquidTier.Lens
        sdk >= API_BLUR -> LiquidTier.Blur
        else -> LiquidTier.Frosted
    }

    /** [glassOn] false = the user chose flat surfaces. */
    fun resolve(sdk: Int, glassOn: Boolean): LiquidTier = if (!glassOn) LiquidTier.Flat else forSdk(sdk)

    /** Chinese label used in settings. */
    fun label(t: LiquidTier): String = when (t) {
        LiquidTier.Lens -> "完整液态玻璃（实时折射）"
        LiquidTier.Blur -> "实时磨砂 + 高光"
        LiquidTier.Frosted -> "壁纸磨砂 + 高光（省电）"
        LiquidTier.Flat -> "纯色"
    }
}
