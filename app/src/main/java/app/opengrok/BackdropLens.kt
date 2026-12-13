package app.opengrok

import app.opengrok.liquid.LiquidCaps

/**
 * BotHive 0.9.1: the old frame-capture lens (AppBackdrop: GPU read-back of the whole window ~20 times a
 * second, sampled by a bitmap shader) is gone. Glass now references the live content layer directly, see
 * [app.opengrok.liquid.GlassBox] / [app.opengrok.liquid.GlassRenderer]. This object only keeps the two
 * helpers other files still call.
 */
object BackdropLens {
    /** Whether the AGSL lens can run (Android 13+). */
    fun supported(): Boolean = LiquidCaps.runtimeShader

    internal fun logShaderFailureOnce(stage: String, error: Throwable) = LiquidCaps.logOnce(stage, error)
}
