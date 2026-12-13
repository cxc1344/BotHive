package app.opengrok

import app.opengrok.liquid.LiquidTier
import app.opengrok.liquid.LiquidTiers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9.1「水珠」: pure logic behind the dock, the glass tiers, the top bar titles and the frost blur. */
class V091LiquidTest {

    @Test fun dockIndexFromDragX() {
        val w = 400f
        assertEquals(0, DockMath.indexAt(0f, w, 4))
        assertEquals(0, DockMath.indexAt(99.9f, w, 4))
        assertEquals(1, DockMath.indexAt(100f, w, 4))
        assertEquals(2, DockMath.indexAt(250f, w, 4))
        assertEquals(3, DockMath.indexAt(399f, w, 4))
        // a finger dragged past either end still lands on the first / last tab
        assertEquals(0, DockMath.indexAt(-80f, w, 4))
        assertEquals(3, DockMath.indexAt(560f, w, 4))
        // degenerate input never crashes
        assertEquals(0, DockMath.indexAt(10f, 0f, 4))
        assertEquals(0, DockMath.indexAt(Float.NaN, w, 4))
        assertEquals(0, DockMath.indexAt(10f, w, 0))
    }

    @Test fun dockCentresAndClamp() {
        assertEquals(50f, DockMath.centerOf(0, 400f, 4), 0.001f)
        assertEquals(350f, DockMath.centerOf(3, 400f, 4), 0.001f)
        assertEquals(350f, DockMath.centerOf(9, 400f, 4), 0.001f)
        assertEquals(50f, DockMath.clampCenter(-20f, 400f, 4), 0.001f)
        assertEquals(350f, DockMath.clampCenter(399f, 400f, 4), 0.001f)
        assertEquals(210f, DockMath.clampCenter(210f, 400f, 4), 0.001f)
        // every slot centre maps back to its own index
        for (i in 0 until 4) assertEquals(i, DockMath.indexAt(DockMath.centerOf(i, 400f, 4), 400f, 4))
    }

    @Test fun dropletStretchAndSwell() {
        assertEquals(0f, DockMath.stretch(0f, 3000f), 0.0001f)
        assertEquals(0.225f, DockMath.stretch(-1500f, 3000f), 0.0001f)
        assertEquals(0.45f, DockMath.stretch(99999f, 3000f), 0.0001f)
        assertEquals(0f, DockMath.stretch(500f, 0f), 0.0001f)
        assertEquals(1f, DockMath.swell(0f), 0.0001f)
        assertEquals(1.3f, DockMath.swell(1f), 0.0001f)
        assertEquals(1.3f, DockMath.swell(5f), 0.0001f)
    }

    @Test fun tierBySdk() {
        assertEquals(LiquidTier.Frosted, LiquidTiers.forSdk(26))
        assertEquals(LiquidTier.Frosted, LiquidTiers.forSdk(30))
        assertEquals(LiquidTier.Blur, LiquidTiers.forSdk(31))
        assertEquals(LiquidTier.Blur, LiquidTiers.forSdk(32))
        assertEquals(LiquidTier.Lens, LiquidTiers.forSdk(33))
        assertEquals(LiquidTier.Lens, LiquidTiers.forSdk(35))
        assertEquals(LiquidTier.Flat, LiquidTiers.resolve(35, glassOn = false))
        assertEquals(LiquidTier.Frosted, LiquidTiers.resolve(29, glassOn = true))
        assertTrue(LiquidTier.Lens.liveBackdrop)
        assertTrue(LiquidTier.Blur.liveBackdrop)
        assertFalse(LiquidTier.Frosted.liveBackdrop)
    }

    @Test fun largeAndSmallTitleNeverShowTogether() {
        var f = 0f
        while (f <= 1.0001f) {
            val big = largeTitleAlpha(f)
            val small = smallTitleAlpha(f)
            assertFalse("both titles visible at $f", big > 0f && small > 0f)
            f += 0.01f
        }
        assertEquals(1f, largeTitleAlpha(0f), 0.0001f)
        assertEquals(0f, smallTitleAlpha(0f), 0.0001f)
        assertEquals(1f, smallTitleAlpha(1f), 0.0001f)
    }

    @Test fun frostBlurKeepsFlatImageAndSoftensEdges() {
        val w = 16
        val h = 8
        val flat = IntArray(w * h) { 0xFF336699.toInt() }
        FrostBlur.blur(flat, w, h, radius = 3, passes = 3)
        assertTrue(flat.all { it == 0xFF336699.toInt() })
        val edge = IntArray(w * h) { i -> if (i % w < w / 2) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
        FrostBlur.blur(edge, w, h, radius = 2, passes = 2)
        val mid = edge[3 * w + w / 2] and 0xFF
        assertTrue("edge should be softened, was $mid", mid in 40..215)
    }
}
