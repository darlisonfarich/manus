package com.wangzan101.mika.core.shell

import com.wangzan101.mika.core.shell.HelperlessRouting.KeyPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HelperlessRoutingTest {
    private val helperA = Any()
    private val helperB = Any()

    @Test fun callsWithoutADisplayGoToTheHelperOnlyWhenItIsAlive() {
        assertEquals(ShellOwner.Helper, HelperlessRouting.globalOwner(true))
        assertEquals(ShellOwner.InApp, HelperlessRouting.globalOwner(false))
    }

    @Test fun anAppScreenIsAnsweredByTheAppUntilTheHelperTakesItOver() {
        val ledger = DisplayLedger()
        ledger.record(9)
        // Helper up but the screen not taken over yet: the app answers (tap/read/capture through accessibility).
        assertEquals(ShellOwner.InApp, HelperlessRouting.displayOwner(ledger, 9, helperA))
        ledger.adopt(9, helperA)
        assertEquals(ShellOwner.Helper, HelperlessRouting.displayOwner(ledger, 9, helperA))
    }

    @Test fun theScreenSurvivesTheHelperAndIsAnsweredByTheAppWhileItIsGone() {
        val ledger = DisplayLedger()
        ledger.record(9)
        ledger.adopt(9, helperA)
        assertEquals(ShellOwner.InApp, HelperlessRouting.displayOwner(ledger, 9, null))
        assertTrue("the screen is still the session's", ledger.known(9))
        assertEquals(DisplayMode.AppOwned, ledger.modeOf(9))
    }

    @Test fun aReturningHelperIsHandedTheSameScreenWithNothingRebuilt() {
        val ledger = DisplayLedger()
        ledger.record(9)
        ledger.adopt(9, helperA)
        // helperA died; helperB is a new process (a new connection): the old identity no longer counts.
        assertFalse(ledger.adoptedBy(9, helperB))
        assertEquals(listOf(9), ledger.pending(helperB))
        assertEquals(ShellOwner.InApp, HelperlessRouting.displayOwner(ledger, 9, helperB))
        ledger.adopt(9, helperB)
        assertTrue(ledger.pending(helperB).isEmpty())
        assertEquals(ShellOwner.Helper, HelperlessRouting.displayOwner(ledger, 9, helperB))
        assertTrue(ledger.known(9))
    }

    @Test fun nothingIsPendingWithoutAHelper() {
        val ledger = DisplayLedger()
        ledger.record(1)
        ledger.record(2)
        assertTrue(ledger.pending(null).isEmpty())
        assertEquals(listOf(1, 2), ledger.pending(helperA))
    }

    @Test fun aHelperScreenIsHeldByTheHelperThatMadeItAndByNobodyAfter() {
        val ledger = DisplayLedger()
        ledger.recordHelperOwned(7, helperA)
        assertEquals(DisplayMode.HelperOwned, ledger.modeOf(7))
        assertEquals(ShellOwner.Helper, HelperlessRouting.displayOwner(ledger, 7, helperA))
        assertEquals(ShellOwner.InApp, HelperlessRouting.displayOwner(ledger, 7, null))
        assertEquals(ShellOwner.InApp, HelperlessRouting.displayOwner(ledger, 7, helperB))
        // A helper screen is never "pending": a new helper cannot take another helper's screen over.
        assertTrue(ledger.pending(helperB).isEmpty())
        // ...and adopt() does not turn it into an app screen.
        ledger.adopt(7, helperB)
        assertFalse(ledger.adoptedBy(7, helperB))
    }

    @Test fun anUnknownDisplayIsAnsweredByTheApp() {
        val ledger = DisplayLedger()
        assertEquals(ShellOwner.InApp, HelperlessRouting.displayOwner(ledger, 3, helperA))
        assertEquals(ShellOwner.InApp, HelperlessRouting.displayOwner(ledger, 3, null))
        assertNull(ledger.modeOf(3))
    }

    @Test fun forgetAndClearDropEntries() {
        val ledger = DisplayLedger()
        ledger.record(1)
        ledger.recordHelperOwned(2, helperA)
        ledger.forget(1)
        assertFalse(ledger.known(1))
        assertEquals(setOf(2), ledger.ids())
        ledger.clear()
        assertTrue(ledger.ids().isEmpty())
    }

    @Test fun withTheHelperAliveEveryKeyKeepsGoingThroughIt() {
        for (code in listOf(4, 3, 24, 85, 66)) assertEquals(KeyPath.Helper, HelperlessRouting.keyPath(code, helperUp = true))
    }

    @Test fun withoutTheHelperVolumeAndMediaUseAudioAndBackUsesTheGuardedGlobalAction() {
        for (code in listOf(24, 25, 164, 79, 85, 86, 87, 88, 89, 90, 126, 127)) assertEquals(KeyPath.AppAudio, HelperlessRouting.keyPath(code, helperUp = false))
        assertEquals(KeyPath.AppGlobalBack, HelperlessRouting.keyPath(4, helperUp = false))
    }

    @Test fun theDpadKeysUseTheAccessibilityGlobalActionFromAndroid13Only() {
        for (code in 19..23) {
            assertEquals("key $code on Android 12", KeyPath.NeedsHelper, HelperlessRouting.keyPath(code, helperUp = false, sdk = 32))
            assertEquals("key $code on Android 13", KeyPath.AppGlobalDpad, HelperlessRouting.keyPath(code, helperUp = false, sdk = 33))
            assertEquals("key $code with the helper", KeyPath.Helper, HelperlessRouting.keyPath(code, helperUp = true, sdk = 34))
        }
        assertTrue(HelperlessRouting.keyWorksWithoutHelper(23, sdk = 34))
        assertFalse(HelperlessRouting.keyWorksWithoutHelper(23, sdk = 30))
    }

    @Test fun theOwnerOfTheDisplayDecidesWhetherAKeyNeedsTheMissingHelperNotWhetherAHelperIsUpNow() {
        // A screen the helper has not taken over is still answered by the app, even with a helper process up.
        val ledger = DisplayLedger()
        ledger.record(5)
        ledger.record(6)
        ledger.adopt(6, helperA)
        val untaken = HelperlessRouting.displayOwner(ledger, 5, helperA)
        val taken = HelperlessRouting.displayOwner(ledger, 6, helperA)
        assertEquals(ShellOwner.InApp, untaken)
        assertEquals(ShellOwner.Helper, taken)
        for (home in listOf(67, 61)) {
            assertTrue("key $home on a screen the helper has not taken over", HelperlessRouting.keyNeedsMissingHelper(untaken, home))
            assertFalse("key $home on a screen the helper holds", HelperlessRouting.keyNeedsMissingHelper(taken, home))
        }
        // Keys the app can deliver are never refused on its own route.
        for (ok in listOf(24, 85, 4)) assertFalse(HelperlessRouting.keyNeedsMissingHelper(untaken, ok))
        assertFalse(HelperlessRouting.keyNeedsMissingHelper(untaken, 23, sdk = 34))
        assertTrue(HelperlessRouting.keyNeedsMissingHelper(untaken, 23, sdk = 30))
        // The helper died: the same screen is the app's again, and keys that need the helper say so.
        val afterDeath = HelperlessRouting.displayOwner(ledger, 6, null)
        assertEquals(ShellOwner.InApp, afterDeath)
        assertTrue(HelperlessRouting.keyNeedsMissingHelper(afterDeath, 67))
    }

    @Test fun editingKeysGoThroughTheAccessibilityInputMethodFromAndroid13() {
        for (code in listOf(67, 112, 61, 62, 111, 122, 123, 92, 93)) {
            assertEquals("key $code", KeyPath.AppImeKey, HelperlessRouting.keyPath(code, helperUp = false, sdk = 33))
            assertEquals("key $code on Android 12", KeyPath.NeedsHelper, HelperlessRouting.keyPath(code, helperUp = false, sdk = 32))
            assertFalse(HelperlessRouting.keyNeedsMissingHelper(ShellOwner.InApp, code, sdk = 35))
        }
        // MENU has no route without the helper.
        assertEquals(KeyPath.NeedsHelper, HelperlessRouting.keyPath(82, helperUp = false, sdk = 35))
    }

    @Test fun enterIsTheFocusedFieldsKeyboardActionWithoutTheHelper() {
        // Build 58: ACTION_IME_ENTER (Android 11+) presses the keyboard's action on the focused field.
        for (code in listOf(66, 160)) {
            assertEquals("key $code", KeyPath.AppImeEnter, HelperlessRouting.keyPath(code, helperUp = false, sdk = 30))
            assertFalse(HelperlessRouting.keyNeedsMissingHelper(ShellOwner.InApp, code, sdk = 35))
            assertTrue(HelperlessRouting.keyWorksWithoutHelper(code, sdk = 30))
        }
        assertEquals(KeyPath.NeedsHelper, HelperlessRouting.keyPath(66, helperUp = false, sdk = 29))
        assertEquals(KeyPath.Helper, HelperlessRouting.keyPath(66, helperUp = true, sdk = 35))
    }

    @Test fun withoutTheHelperOnlyKeysWithNoAccessibilityOrAppRouteAreRefused() {
        for (code in listOf(67, 61, 82, 111)) {
            assertEquals("key $code", KeyPath.NeedsHelper, HelperlessRouting.keyPath(code, helperUp = false))
            assertFalse(HelperlessRouting.keyWorksWithoutHelper(code))
        }
        for (code in listOf(187, 19)) {
            assertEquals("key $code", if (code == 19) KeyPath.AppGlobalDpad else KeyPath.AppGlobalAction,
                HelperlessRouting.keyPath(code, helperUp = false, sdk = 34))
            assertTrue(HelperlessRouting.keyWorksWithoutHelper(code, sdk = 34))
        }
        assertTrue(HelperlessRouting.keyWorksWithoutHelper(24))
        assertTrue(HelperlessRouting.keyWorksWithoutHelper(4))
    }

    @Test fun globalBackIsOnlySafeWhenTheAgentDisplayHoldsTheFocusAndTheMainScreenDoesNot() {
        assertTrue(HelperlessRouting.backIsSafe(agentDisplayActive = true, mainDisplayActive = false))
        assertFalse(HelperlessRouting.backIsSafe(agentDisplayActive = true, mainDisplayActive = true))
        assertFalse(HelperlessRouting.backIsSafe(agentDisplayActive = false, mainDisplayActive = false))
        assertFalse(HelperlessRouting.backIsSafe(agentDisplayActive = false, mainDisplayActive = true))
    }

    @Test fun everyAccessibilityGlobalActionUsesTheSameFailClosedFocusProofAsBack() {
        for (action in HelperlessRouting.GlobalAction.entries) {
            assertTrue("$action with agent-only focus", HelperlessRouting.globalActionIsSafe(action, true, false))
            assertFalse("$action when main screen is active", HelperlessRouting.globalActionIsSafe(action, true, true))
            assertFalse("$action without agent focus", HelperlessRouting.globalActionIsSafe(action, false, false))
        }
    }

    @Test fun remainingGlobalNavigationKeyCodesAreRoutedThroughAccessibility() {
        // HOME, notification shade, Recents, screenshot, lock screen.
        for (code in listOf(3, 83, 187, 120, 223, 10_001)) {
            assertEquals("key $code", KeyPath.AppGlobalAction, HelperlessRouting.keyPath(code, helperUp = false))
            assertTrue("key $code is available app-side", HelperlessRouting.keyWorksWithoutHelper(code))
        }
        assertEquals(KeyPath.Helper, HelperlessRouting.keyPath(3, helperUp = true))
        assertEquals(KeyPath.AppGlobalAction, HelperlessRouting.keyPath(10_001, helperUp = true))
    }

    @Test fun appDisplayFlagsNeverAskForTrustedOnlyBitsAndEndWithThePlainPublicSet() {
        val trustedOnly = (1 shl 10) or (1 shl 11) or (1 shl 12) or (1 shl 14) or (1 shl 16)
        for (sdk in listOf(30, 33, 34)) {
            val sets = InAppDisplayFlags.candidates(sdk)
            assertTrue(sets.isNotEmpty())
            for (f in sets) {
                assertEquals("trusted-only bits in $f", 0, f and trustedOnly)
                assertTrue("public + own content", f and 1 != 0 && f and (1 shl 3) != 0)
            }
            assertEquals(1 or (1 shl 3) or (1 shl 8), sets.last())
            // M2: every set closes the display's tasks with it (DESTROY_CONTENT_ON_REMOVAL).
            for (f in sets) assertTrue("destroy-on-removal in $f", f and (1 shl 8) != 0)
            assertEquals(sets.size, sets.toSet().size)
        }
        assertEquals(3, InAppDisplayFlags.candidates(34).size)
        assertEquals(2, InAppDisplayFlags.candidates(30).size)
        assertTrue("touch feedback only from Android 13", InAppDisplayFlags.candidates(30).none { it and (1 shl 13) != 0 })
    }

    @Test fun readinessNamesTheFirstThingThePersonCanFix() {
        fun b(remote: Boolean = true, link: Boolean = true, a11y: Boolean = true) = SessionReadiness.blocker(remote, link, a11y)
        assertNull(b())
        assertEquals("remote_access_disabled", b(remote = false, link = false, a11y = false))
        assertEquals("gadget_link_down", b(link = false, a11y = false))
        assertEquals("accessibility_off", b(a11y = false))
    }

    @Test fun aLockedOrDarkPhoneBlocksActionsByName_notTheSession() {
        // M4: reads on the virtual display work with the screen off, so only the physical-phone actions ask the person.
        assertNull(PhoneState.cause(accessibilityUp = true, deviceLocked = false, screenInteractive = true))
        assertEquals("accessibility_off", PhoneState.cause(accessibilityUp = false, deviceLocked = true, screenInteractive = false))
        assertEquals("device_locked", PhoneState.cause(accessibilityUp = true, deviceLocked = true, screenInteractive = false))
        assertEquals("screen_off", PhoneState.cause(accessibilityUp = true, deviceLocked = false, screenInteractive = false))
    }

    @Test fun withoutTheHelperTheWindowVerdictComesFromWhatTheAppSees() {
        assertEquals(HelperlessRouting.VERDICT_CLEAR, HelperlessRouting.appWindowVerdict(accessibilityUp = true, windowCount = 2))
        assertEquals(HelperlessRouting.VERDICT_EMPTY, HelperlessRouting.appWindowVerdict(accessibilityUp = true, windowCount = 0))
        // Cannot see anything at all: unknown, which the reads treat as fail-closed.
        assertEquals(HelperlessRouting.VERDICT_UNKNOWN, HelperlessRouting.appWindowVerdict(accessibilityUp = false, windowCount = 3))
        // The codes are the ones `VirtualWindowProtection` decodes: 0 unknown, 1 empty, 2 clear.
        assertEquals(listOf(0, 1, 2), listOf(HelperlessRouting.VERDICT_UNKNOWN, HelperlessRouting.VERDICT_EMPTY, HelperlessRouting.VERDICT_CLEAR))
    }

    @Test fun anApplicationWindowWithAnUnreadableRootCountsAsTheUsersAppInUse() {
        // A2: fail-closed. Opening the user's own app elsewhere would pull its task onto the virtual display.
        assertTrue(HelperlessRouting.inUseOnMain("a.b", setOf("a.b"), 0))
        assertFalse(HelperlessRouting.inUseOnMain("a.b", setOf("c.d"), 0))
        assertTrue(HelperlessRouting.inUseOnMain("a.b", setOf("c.d"), 1))
        assertTrue(HelperlessRouting.inUseOnMain("a.b", emptySet(), 1))
        assertFalse(HelperlessRouting.inUseOnMain("a.b", emptySet(), 0))
    }

    /**
     * Cold start (build 51): no display, no owner, a cold service. The first opening finds nothing recorded and a route
     * for the display it is about to create; nothing may need an earlier opening of the app.
     */
    @Test fun aColdStartHasNoDisplayNoModeAndStillRoutesTheFirstOpeningToTheApp() {
        val ledger = DisplayLedger()
        assertTrue("nothing recorded yet", ledger.ids().isEmpty())
        assertNull(ledger.modeOf(1))
        // Before the record is visible, routing the newly allocated id still has a safe app default.
        assertEquals(ShellOwner.InApp, HelperlessRouting.displayOwner(ledger, 12, null))
        ledger.record(12)
        assertEquals(ShellOwner.InApp, HelperlessRouting.displayOwner(ledger, 12, null))
        assertEquals(DisplayMode.AppOwned, ledger.modeOf(12))
    }

    @Test fun aNamedColdOpeningFailureIsTheFixedBackgroundTokenOnlyWhenTheStartWasInTheBackground() {
        val recent = BackgroundSurvival.backgroundLaunchSuffix(launchedFromBackgroundAtMs = 1_000L, nowMs = 5_000L)
        assertTrue(recent.contains(BackgroundSurvival.BACKGROUND_LAUNCH_TOKEN))
        assertEquals("", BackgroundSurvival.backgroundLaunchSuffix(null, 5_000L))
        assertEquals("", BackgroundSurvival.backgroundLaunchSuffix(1_000L, 1_000L + BackgroundSurvival.BACKGROUND_LAUNCH_WINDOW_MS + 1))
    }
}
