package com.wangzan101.mika.cap.phone.shell

import org.junit.Assert.assertEquals
import org.junit.Test

class LaunchRouteTest {
    @Test fun launcherWinsEvenForSettingsOwner() =
        assertEquals(LaunchRoute.LAUNCHER, LaunchRoute.decide(hasLauncher = true, isSettingsOwner = true))

    @Test fun settingsWithoutLauncherUsesActionSettings() =
        assertEquals(LaunchRoute.ACTION_SETTINGS, LaunchRoute.decide(hasLauncher = false, isSettingsOwner = true))

    @Test fun noLauncherNotSettingsIsNotFound() =
        assertEquals(LaunchRoute.NOT_FOUND, LaunchRoute.decide(hasLauncher = false, isSettingsOwner = false))
}
