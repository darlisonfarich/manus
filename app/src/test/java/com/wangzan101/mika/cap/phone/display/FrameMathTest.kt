package com.wangzan101.mika.cap.phone.display

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameMathTest {
    private val w = 360
    private val h = 800
    private val black = 0xff000000.toInt()
    private val white = 0xffffffff.toInt()

    @Test fun allBlackIsBlack() {
        assertTrue(FrameMath.isBlack(w, h) { _, _ -> black })
        assertTrue(FrameMath.isBlack(w, h) { _, _ -> 0xff070707.toInt() })
    }

    @Test fun darkThemeWithTextIsNotBlack() {
        // 黑底上有一行白字
        assertFalse(FrameMath.isBlack(w, h) { _, y -> if (y in 300..340) white else black })
        assertFalse(FrameMath.isBlack(w, h) { _, _ -> 0xff202020.toInt() })
    }

    /** Dark mode as the preview really is (360x800): black page, a few thin text strokes between the old 24x24 grid points. */
    private fun sparseDarkText(x: Int, y: Int): Int {
        val inLine = (y in 52..53 || y in 122..123) && x in 20..200 && x % 7 != 0
        val stem = (x == 18 || x == 210) && y in 40..130
        return if (inLine || stem) 0xffd0d0d0.toInt() else black
    }

    @Test fun thinTextOnTrueBlackIsNotBlack() {
        // The HyperOS dark theme paints pure black: what the old grid called "black" was a readable page.
        assertFalse(FrameMath.isBlack(360, 800, ::sparseDarkText))
    }

    @Test fun aSecureLayerIsStillBlackEvenWithAFewStrayPixels() {
        // SurfaceFlinger paints a FLAG_SECURE layer solid black on our display; a handful of odd pixels does not save it.
        assertTrue(FrameMath.isBlack(360, 800) { x, y -> if (x == 100 && y in 10..20) white else black })
    }

    @Test fun pageChangeDiffers() {
        val a = FrameMath.lumaGrid(w, h) { _, _ -> white }
        val b = FrameMath.lumaGrid(w, h) { _, y -> if (y < h / 2) black else white }
        assertTrue(FrameMath.differs(a, b))
    }

    @Test fun cursorBlinkDoesNotDiffer() {
        val a = FrameMath.lumaGrid(w, h) { _, _ -> white }
        // 2 像素宽的光标
        val b = FrameMath.lumaGrid(w, h) { x, y -> if (x in 100..101 && y in 200..240) black else white }
        assertFalse(FrameMath.differs(a, b))
        assertFalse(FrameMath.differs(a, null))
    }
}
