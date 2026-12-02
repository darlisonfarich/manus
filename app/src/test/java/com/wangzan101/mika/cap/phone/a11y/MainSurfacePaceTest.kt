package com.wangzan101.mika.cap.phone.a11y

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainSurfacePaceTest {
    @Test fun followsTheSystemsScreenshotInterval() {
        // Android 14+ refuses accessibility screenshots closer than 333 ms; before, 1 s.
        assertEquals(350L, MainSurfacePace.intervalMs(34))
        assertEquals(350L, MainSurfacePace.intervalMs(35))
        assertEquals(1_050L, MainSurfacePace.intervalMs(33))
    }

    @Test fun aLookIsDueOnlyWhenNoneIsRunningAndTheLastIsOldEnough() {
        assertTrue(MainSurfacePace.due(nowMs = 1_000, lastRequestMs = null, inFlight = false, intervalMs = 350))
        assertFalse(MainSurfacePace.due(nowMs = 1_000, lastRequestMs = null, inFlight = true, intervalMs = 350))
        assertFalse(MainSurfacePace.due(nowMs = 1_300, lastRequestMs = 1_000, inFlight = false, intervalMs = 350))
        assertTrue(MainSurfacePace.due(nowMs = 1_350, lastRequestMs = 1_000, inFlight = false, intervalMs = 350))
    }
}
