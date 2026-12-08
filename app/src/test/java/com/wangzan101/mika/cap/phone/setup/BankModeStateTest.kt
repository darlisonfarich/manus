package com.wangzan101.mika.cap.phone.setup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** fullyPaused is measured: overlay windows and a launch in flight both block the claim. */
class BankModeStateTest {
    private fun state(
        active: Boolean = true,
        accessibilityOn: Boolean = false,
        helperRunning: Boolean = false,
        overlayOn: Boolean = false,
        launchInFlight: Boolean = false,
    ) = BuiltinShellManager.BankModeState(
        active = active,
        accessibilityOn = accessibilityOn,
        helperRunning = helperRunning,
        wirelessDebuggingOn = true,
        usbDebuggingOn = true,
        canWriteSecureSettings = true,
        overlayOn = overlayOn,
        launchInFlight = launchInFlight,
    )

    @Test
    fun fullyPausedOnlyWhenEveryLegMeasuredOff() {
        assertTrue(state().fullyPaused)
        assertFalse(state(active = false).fullyPaused)
        assertFalse(state(accessibilityOn = true).fullyPaused)
        assertFalse(state(helperRunning = true).fullyPaused)
        assertFalse(state(overlayOn = true).fullyPaused)
        assertFalse(state(launchInFlight = true).fullyPaused)
    }
}
