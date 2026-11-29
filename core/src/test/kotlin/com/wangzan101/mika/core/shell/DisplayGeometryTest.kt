package com.wangzan101.mika.core.shell

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The screen size the session layer must use (build 56): the size of the display that
 * actually exists — the ladder's half rung creates it smaller than requested while the
 * frame surface keeps the requested size — falling back to the requested size when the
 * platform will not report a real one. Pure: the platform query itself lives in
 * `AgentDisplay`, which passes the platform's oriented size and rotation in.
 */
class DisplayGeometryTest {

    @Test fun fullRungKeepsTheRequestedSize() {
        // Display created at the requested size: the screen layer is unchanged.
        assertEquals(1268 to 2756, DisplayGeometry.resolve(1268, 2756, 1268, 2756, 0))
    }

    @Test fun halfRungUsesTheRealDisplaySize() {
        // The half rung wins: taps and accessibility bounds must be in the display's
        // real pixels, not the requested buffer's — otherwise every gesture aims 2x off.
        assertEquals(634 to 1378, DisplayGeometry.resolve(1268, 2756, 634, 1378, 0))
    }

    @Test fun unknownRealSizeFallsBackToRequested() {
        assertEquals(1268 to 2756, DisplayGeometry.resolve(1268, 2756, null, null, 0))
        assertEquals(1268 to 2756, DisplayGeometry.resolve(1268, 2756, 634, null, 0))
        assertEquals(1268 to 2756, DisplayGeometry.resolve(1268, 2756, null, 1378, 0))
    }

    @Test fun nonsenseRealSizeFallsBackToRequested() {
        assertEquals(1268 to 2756, DisplayGeometry.resolve(1268, 2756, 0, 1378, 0))
        assertEquals(1268 to 2756, DisplayGeometry.resolve(1268, 2756, 634, 0, 0))
        assertEquals(1268 to 2756, DisplayGeometry.resolve(1268, 2756, -1, 1378, 0))
    }

    @Test fun sidewaysRotationSwapsBackToNaturalOrientation() {
        // getRealSize reports the size in the current orientation: a 90°/270° display
        // reports 1378x634 for a 634x1378 display, and the screen geometry is kept
        // in natural orientation (DisplayFrameGeometry swaps on rotation itself).
        assertEquals(634 to 1378, DisplayGeometry.resolve(1268, 2756, 1378, 634, 1))
        assertEquals(634 to 1378, DisplayGeometry.resolve(1268, 2756, 1378, 634, 3))
        // 180° is not sideways: no swap.
        assertEquals(634 to 1378, DisplayGeometry.resolve(1268, 2756, 634, 1378, 2))
    }
}
