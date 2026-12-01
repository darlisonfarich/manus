package com.wangzan101.mika.core.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Build 57: the three states of the hands, the opening gate, display health, the screen wish (app owned first, the
 * helper's own screen as the named fallback), the debugging warning and the handoff rejection line. Pure, no Android.
 */
class HelperlessRecoveryTest {
    private val safeWord = Regex("[a-z_]{1,40}")
    private val helperA = Any()
    private val helperB = Any()

    // ---- the three states of the hands ----

    @Test fun withTheHelperHoldingTheScreenTheHandsAreComplete() {
        assertEquals(Hands.Complete, Hands.of(helperUp = true, adopted = true, screenAlive = true))
        assertEquals("completas", Hands.Complete.word)
    }

    @Test fun withoutTheHelperButWithTheScreenTheHandsArePartial() {
        assertEquals(Hands.Partial, Hands.of(helperUp = false, adopted = false, screenAlive = true))
        // A helper just back that has not taken the screen over yet is partial too, not complete.
        assertEquals(Hands.Partial, Hands.of(helperUp = true, adopted = false, screenAlive = true))
        assertEquals("parciais", Hands.Partial.word)
    }

    @Test fun withoutAScreenTheHandsAreAbsent() {
        assertEquals(Hands.Absent, Hands.of(helperUp = false, adopted = false, screenAlive = false))
        assertEquals(Hands.Absent, Hands.of(helperUp = true, adopted = true, screenAlive = false))
        assertEquals("ausentes", Hands.Absent.word)
    }

    @Test fun theHandsNeverCollapseIntoOneState() {
        assertEquals(setOf("completas", "parciais", "ausentes"), Hands.entries.map { it.word }.toSet())
    }

    // ---- opening a new app: the only operation the helper is irreplaceable for ----

    @Test fun openingNeedsTheHelperAndSaysSoByName() {
        assertEquals(OpenGate.HELPER_ABSENT, OpenGate.refusal(helperUp = false, adopted = false))
        assertEquals("helper_absent", OpenGate.HELPER_ABSENT)
    }

    @Test fun openingWaitsForTheScreenToBeTakenOverWhileTheHelperIsBack() {
        assertEquals(OpenGate.NOT_ADOPTED, OpenGate.refusal(helperUp = true, adopted = false))
    }

    @Test fun openingGoesAheadWithTheHelperHoldingTheScreen() {
        assertNull(OpenGate.refusal(helperUp = true, adopted = true))
    }

    @Test fun theRefusalIsNeverTheGenericLaunchFailed() {
        for (helper in listOf(true, false)) for (adopted in listOf(true, false)) {
            val word = OpenGate.refusal(helper, adopted) ?: continue
            assertTrue(word != "launch_failed" && safeWord.matches(word))
        }
    }

    @Test fun theRefusalFieldsNameTheHandsTheCauseAndWhatIsNeeded() {
        val fields = OpenGate.fields(Hands.Partial, OpenGate.HELPER_ABSENT)
        assertEquals("helper", fields["stage"])
        assertEquals("parciais", fields["hands"])
        assertEquals("helper_absent", fields["cause"])
        assertEquals("trusted_display", fields["need"])
        assertFalse(fields.containsKey("display_mode"))
        assertEquals("app_owned", OpenGate.fields(Hands.Partial, OpenGate.NOT_ADOPTED, "app_owned")["display_mode"])
        for ((k, v) in OpenGate.fields(Hands.Absent, OpenGate.HELPER_ABSENT, "helper_owned")) {
            assertTrue("$k=$v", safeWord.matches(k) && safeWord.matches(v))
        }
    }

    // ---- display health: the screen is the app's, so it outlives the helper ----

    private fun health(
        recorded: Boolean = true, mode: DisplayMode? = DisplayMode.AppOwned, held: Boolean = true,
        wanted: DisplayMode = DisplayMode.AppOwned, systemKnows: Boolean? = true,
    ) = DisplayHealth.verdict(recorded, mode, held, wanted, systemKnows)

    @Test fun aHealthyAppScreenHasNoVerdict() {
        assertNull(health())
    }

    @Test fun aScreenWhoseHelperDiedIsStillHealthyBecauseTheAppOwnsIt() {
        // The helper is not part of the verdict at all for an app owned screen.
        assertNull(health(held = true, systemKnows = true))
    }

    @Test fun aScreenNobodyRecordedIsUnknown() {
        assertEquals(DisplayHealth.UNKNOWN, health(recorded = false, mode = null))
    }

    @Test fun aScreenTheAppNoLongerHoldsIsNotOwned() {
        assertEquals(DisplayHealth.NOT_OWNED, health(held = false))
    }

    @Test fun aScreenTheSystemDroppedIsGone() {
        assertEquals(DisplayHealth.GONE, health(systemKnows = false))
    }

    @Test fun aScreenTheSystemCouldNotBeAskedAboutGetsTheBenefitOfTheDoubt() {
        assertNull(health(systemKnows = null))
    }

    @Test fun aHelperScreenIsLostWithItsHelper() {
        assertEquals(DisplayHealth.NOT_OWNED, health(mode = DisplayMode.HelperOwned, held = false, wanted = DisplayMode.HelperOwned, systemKnows = null))
        assertNull(health(mode = DisplayMode.HelperOwned, held = true, wanted = DisplayMode.HelperOwned, systemKnows = null))
    }

    @Test fun aScreenOfTheWrongKindAfterTheFallbackIsReplaced() {
        assertEquals(DisplayHealth.MODE_CHANGED, health(mode = DisplayMode.AppOwned, wanted = DisplayMode.HelperOwned))
    }

    @Test fun everyVerdictIsAFixedWord() {
        for (w in listOf(DisplayHealth.UNKNOWN, DisplayHealth.NOT_OWNED, DisplayHealth.GONE, DisplayHealth.MODE_CHANGED)) {
            assertTrue(w, safeWord.matches(w))
        }
    }

    // ---- where apps open: the app's screen first, the helper's own screen as the named fallback ----

    @Test fun theAppScreenIsTheDefault() {
        assertEquals(DisplayMode.AppOwned, ScreenWish().mode)
        assertEquals("app_owned", DisplayMode.AppOwned.word)
        assertEquals("helper_owned", DisplayMode.HelperOwned.word)
    }

    @Test fun aRefusedOpeningFallsBackToTheHelperScreenOnlyWithAHelper() {
        val wish = ScreenWish()
        assertFalse("no helper to fall back to", wish.fallBack(helperUp = false))
        assertEquals(DisplayMode.AppOwned, wish.mode)
        assertTrue(wish.fallBack(helperUp = true))
        assertEquals(DisplayMode.HelperOwned, wish.mode)
        assertFalse("already on the helper's screen: a second refusal is the end, not a loop", wish.fallBack(helperUp = true))
    }

    @Test fun theFallbackEndsWhenTheHelperScreenIsLost() {
        val wish = ScreenWish()
        wish.fallBack(helperUp = true)
        wish.lost()
        assertEquals(DisplayMode.AppOwned, wish.mode)
    }

    /** The whole fallback on the pure parts: refuse, switch, rebuild on the helper's screen, helper dies, back to the app's. */
    @Test fun theFallbackRebuildsTheScreenAndTheHelperDeathBringsTheAppScreenBack() {
        val ledger = DisplayLedger()
        val wish = ScreenWish()
        ledger.record(10)
        ledger.adopt(10, helperA)
        assertNull("the app's screen is fine", DisplayHealth.verdict(true, ledger.modeOf(10), true, wish.mode, true))
        // The opening on screen 10 was refused: the wish changes and screen 10 is now the wrong kind.
        assertTrue(wish.fallBack(helperUp = true))
        assertEquals(DisplayHealth.MODE_CHANGED, DisplayHealth.verdict(true, ledger.modeOf(10), true, wish.mode, true))
        ledger.forget(10)
        ledger.recordHelperOwned(11, helperA)
        assertEquals("helper_owned", ledger.modeOf(11)?.word)
        assertNull(DisplayHealth.verdict(true, ledger.modeOf(11), ledger.adoptedBy(11, helperA), wish.mode, null))
        // helperA dies: the screen it made is gone with it, and the next screen is the app's again.
        val held = ledger.adoptedBy(11, null)
        assertEquals(DisplayHealth.NOT_OWNED, DisplayHealth.verdict(true, ledger.modeOf(11), held, wish.mode, null))
        wish.lost()
        assertEquals(DisplayMode.AppOwned, wish.mode)
    }

    // ---- the debugging warning: read from the settings, before the helper needs to rise ----

    @Test fun debuggingOnIsNotAWarning() {
        val state = DebuggingWarning.state(usbDebugging = true, developerOptions = true)
        assertEquals(DebuggingWarning.OK, state)
        assertFalse(DebuggingWarning.warns(state))
        assertEquals("usb_debugging_on", DebuggingWarning.line(state))
    }

    @Test fun usbDebuggingOffIsNamedAsAWarning() {
        val state = DebuggingWarning.state(usbDebugging = false, developerOptions = true)
        assertEquals("usb_debugging_off", state)
        assertTrue(DebuggingWarning.warns(state))
        assertEquals("warning usb_debugging_off", DebuggingWarning.line(state))
    }

    @Test fun developerOptionsResetByAnUpdateIsNamedAsItsOwnWarning() {
        // USB debugging reads off too in that case; the cause is the one to show.
        val state = DebuggingWarning.state(usbDebugging = false, developerOptions = false)
        assertEquals("developer_options_off", state)
        assertEquals("warning developer_options_off", DebuggingWarning.line(state))
        assertEquals("developer_options_off", DebuggingWarning.state(usbDebugging = true, developerOptions = false))
    }

    @Test fun anUnreadableSwitchIsNotAWarning() {
        val state = DebuggingWarning.state(usbDebugging = null, developerOptions = null)
        assertEquals("usb_debugging_unknown", state)
        assertFalse(DebuggingWarning.warns(state))
        assertEquals("usb_debugging_unknown", DebuggingWarning.state(null, true))
    }

    @Test fun theWarningDoesNotDependOnWhetherTheHelperIsUpNow() {
        // The state is a function of the two settings alone: it shows before the helper has to rise, not after it fails.
        assertEquals(DebuggingWarning.USB_OFF, DebuggingWarning.state(false, true))
    }

    @Test fun everyDebuggingWordStaysInTheVocabulary() {
        for (w in listOf(DebuggingWarning.OK, DebuggingWarning.USB_OFF, DebuggingWarning.DEVELOPER_OFF, DebuggingWarning.UNKNOWN)) {
            assertTrue(w, safeWord.matches(w))
        }
    }

    // ---- handoff rejection: description ----

    private fun state(reason: String? = "BadProof", at: Long = 1_000, seq: Int = 1, accepted: Long = 0) =
        HandoffRejectionState(reason, at, seq, accepted)

    @Test fun noRejectionReadsNone() {
        assertEquals("none", HandoffStatus.describe(state(null, 0, 0), now = 5_000, helperUp = false))
    }

    @Test fun aFreshRejectionIsLabelledFreshWithItsAge() {
        assertEquals("bad_proof fresh age_s=4", HandoffStatus.describe(state(), now = 5_000, helperUp = false))
    }

    @Test fun anOldRejectionIsHistory() {
        assertEquals("bad_proof old age_s=600", HandoffStatus.describe(state(), now = 1_000 + 10 * 60_000, helperUp = false))
    }

    @Test fun aRejectionAnsweredByALaterHandoffIsNotAFault() {
        assertEquals("bad_proof answered age_s=4", HandoffStatus.describe(state(accepted = 2_000), now = 5_000, helperUp = true))
    }

    @Test fun aRejectionAfterTheLastAcceptStillCountsEvenWithAHelperUp() {
        // The helper in hand was accepted BEFORE this rejection: a second helper was turned away.
        assertEquals("stale_apk fresh age_s=1", HandoffStatus.describe(state("StaleApk", at = 4_000, accepted = 1_000), now = 5_000, helperUp = true))
    }

    @Test fun aVeryOldAgeIsCappedAtThreeDigits() {
        assertEquals("bad_proof old age_s=999", HandoffStatus.describe(state(), now = 1_000 + 5_000_000L, helperUp = false))
    }

    @Test fun describedWordsStayInTheVocabulary() {
        for (reason in listOf("NotShell", "IdMismatch", "StaleApk", "NoBinder", "BadProof", "BinderElsewhere")) {
            val line = HandoffStatus.describe(state(reason), now = 2_000, helperUp = false)
            assertTrue(line, Regex("[a-z_]{1,40} (fresh|old|answered) age_s=\\d{1,3}").matches(line))
        }
        assertEquals("unknown", HandoffStatus.snake("Bad Proof!"))
    }

    @Test fun everyRejectionTheHubCanGiveHasAWordInTheVocabulary() {
        for (r in HelperHandoff.Reject.entries) assertTrue(r.name, safeWord.matches(HandoffStatus.snake(r.name)))
        assertTrue(HelperHandoff.Reject.entries.any { it.name == "BadProof" })
        assertTrue("BadNonce is gone with the nonce", HelperHandoff.Reject.entries.none { it.name == "BadNonce" })
    }

    @Test fun aReturningHelperIsHandedTheSameScreenInsteadOfBeingRejectedOrRelaunched() {
        // The ledger part of the re-coupling: the screen stays recorded across the helper's death and the next helper is
        // told to take it over; no screen id changes and nothing is rebuilt.
        val ledger = DisplayLedger()
        ledger.record(21)
        ledger.adopt(21, helperA)
        assertEquals(Hands.Complete, Hands.of(true, ledger.adoptedBy(21, helperA), true))
        assertEquals(Hands.Partial, Hands.of(false, ledger.adoptedBy(21, null), true))
        assertEquals(Hands.Partial, Hands.of(true, ledger.adoptedBy(21, helperB), true))
        assertEquals(listOf(21), ledger.pending(helperB))
        ledger.adopt(21, helperB)
        assertEquals(Hands.Complete, Hands.of(true, ledger.adoptedBy(21, helperB), true))
        assertTrue(ledger.known(21))
    }

    // ---- the shell's INTERNAL_SYSTEM_WINDOW, read by the app (build 57, refino 4) ----

    private val window = ShellWindowPermission.PERMISSION

    @Test fun theShellWindowStateHasThreeNamedAnswers() {
        assertEquals("granted", ShellWindowPermission.state(true))
        assertEquals("missing", ShellWindowPermission.state(false))
        assertEquals("unknown", ShellWindowPermission.state(null))
        assertEquals("shell_internal_system_window=granted", ShellWindowPermission.line("granted"))
    }

    @Test fun aGrantedFlagOnTheListedPermissionReadsGranted() {
        val requested = arrayOf("android.permission.X", window)
        assertEquals(true, ShellWindowPermission.grantedIn(requested, intArrayOf(0, ShellWindowPermission.FLAG_GRANTED or 1)))
    }

    @Test fun aListedPermissionWithoutTheGrantedFlagReadsMissing() {
        assertEquals(false, ShellWindowPermission.grantedIn(arrayOf(window), intArrayOf(1)))
    }

    @Test fun aPermissionNobodyListedReadsMissingEvenForAPackageThatRequestsNothing() {
        assertEquals(false, ShellWindowPermission.grantedIn(arrayOf("android.permission.X"), intArrayOf(2)))
        assertEquals(false, ShellWindowPermission.grantedIn(null, null))
    }

    @Test fun aListWithoutItsFlagsCannotSayAndReadsUnknown() {
        assertNull(ShellWindowPermission.grantedIn(arrayOf(window), null))
        assertNull(ShellWindowPermission.grantedIn(arrayOf("a", window), intArrayOf(2)))
        assertEquals("unknown", ShellWindowPermission.state(ShellWindowPermission.grantedIn(arrayOf(window), null)))
    }

    @Test fun theShellWindowWordsStayInTheVocabularyAndTheLineLeaksNothing() {
        for (w in listOf(ShellWindowPermission.GRANTED, ShellWindowPermission.MISSING, ShellWindowPermission.UNKNOWN)) {
            assertTrue(w, safeWord.matches(w))
            assertTrue(Regex("shell_internal_system_window=[a-z_]{1,40}").matches(ShellWindowPermission.line(w)))
        }
        assertEquals("com.android.shell", ShellWindowPermission.PACKAGE)
    }
}
