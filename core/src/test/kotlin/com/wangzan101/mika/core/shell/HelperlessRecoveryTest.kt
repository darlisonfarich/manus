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

    // ---- build 68: always the trusted screen while a helper is up ----

    @Test fun preferringTrustedWantsTheHelperScreenFromTheStart() {
        val wish = ScreenWish(preferTrusted = true)
        assertEquals(DisplayMode.HelperOwned, wish.mode)
        assertFalse("already the helper's screen: nothing to fall back to", wish.fallBack(helperUp = true))
    }

    @Test fun preferringTrustedKeepsThePreferenceAcrossAHelperDeath() {
        val wish = ScreenWish(preferTrusted = true)
        wish.lost() // the helper died with its screen; the session makes the app's own while there is no helper
        assertEquals("the next helper makes the trusted screen again", DisplayMode.HelperOwned, wish.mode)
    }

    @Test fun aHelperThatCannotMakeTheTrustedScreenDoesNotLoop() {
        val wish = ScreenWish(preferTrusted = true)
        wish.refused()
        assertEquals("the app's own until another helper comes: no rebuild loop", DisplayMode.AppOwned, wish.mode)
        wish.newHelper()
        assertEquals(DisplayMode.HelperOwned, wish.mode)
        wish.refused()
        assertTrue("a refused opening may still ask the helper's screen again", wish.fallBack(helperUp = true))
        assertEquals(DisplayMode.HelperOwned, wish.mode)
    }

    @Test fun withoutThePreferenceARefusedHelperScreenStillEndsTheFallbackAsBefore() {
        val wish = ScreenWish()
        wish.fallBack(helperUp = true)
        wish.refused()
        assertEquals(DisplayMode.AppOwned, wish.mode)
        wish.newHelper()
        assertEquals("a new helper alone does not change the build 57 order", DisplayMode.AppOwned, wish.mode)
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

    // ---- B1: the list reading is cross-checked with the per-uid answer (build 57, review B1) ----

    @Test fun theUidAnswerGrantsWhatTheListMissed() {
        // The false negative the review names: the shared shell uid holds the permission, the package's own list
        // does not show it granted. dumpsys on the real device (2026-12-01) says granted=true.
        assertEquals("granted", ShellWindowPermission.resolve(byList = false, byUid = true))
    }

    @Test fun missingIsOnlyDeclaredWhenBothReadingsAgree() {
        assertEquals("missing", ShellWindowPermission.resolve(byList = false, byUid = false))
        assertEquals("missing", ShellWindowPermission.resolve(byList = null, byUid = false))
    }

    @Test fun anUnconfirmedListMissReadsUnknown() {
        assertEquals("unknown", ShellWindowPermission.resolve(byList = false, byUid = null))
        assertEquals("unknown", ShellWindowPermission.resolve(byList = null, byUid = null))
    }

    @Test fun aListGrantTheUidDeniesReadsUnknownNotGranted() {
        assertEquals("unknown", ShellWindowPermission.resolve(byList = true, byUid = false))
    }

    @Test fun anUncontestedGrantReadsGrantedEitherWay() {
        assertEquals("granted", ShellWindowPermission.resolve(byList = true, byUid = true))
        assertEquals("granted", ShellWindowPermission.resolve(byList = true, byUid = null))
        assertEquals("granted", ShellWindowPermission.resolve(byList = null, byUid = true))
    }

    // ---- B2: the mode switch must not flash hands=ausentes (build 57, review B2) ----

    @Test fun aScreenOfTheWrongKindStillCountsAsStandingForTheHands() {
        assertTrue(DisplayHealth.screenAlive(null))
        assertTrue(DisplayHealth.screenAlive(DisplayHealth.MODE_CHANGED))
        assertEquals(Hands.Partial, Hands.of(helperUp = false, adopted = false, screenAlive = DisplayHealth.screenAlive(DisplayHealth.MODE_CHANGED)))
        assertEquals(Hands.Complete, Hands.of(helperUp = true, adopted = true, screenAlive = DisplayHealth.screenAlive(DisplayHealth.MODE_CHANGED)))
    }

    @Test fun aScreenReallyLostDoesNotCountAsStanding() {
        assertFalse(DisplayHealth.screenAlive(DisplayHealth.GONE))
        assertFalse(DisplayHealth.screenAlive(DisplayHealth.NOT_OWNED))
        assertFalse(DisplayHealth.screenAlive(DisplayHealth.UNKNOWN))
        assertEquals(Hands.Absent, Hands.of(helperUp = true, adopted = true, screenAlive = DisplayHealth.screenAlive(DisplayHealth.GONE)))
    }

    // ---- M2: adoption refusals back off, then fall back by name (build 57, review M2) ----

    @Test fun adoptionRefusalsBackOffAndFireTheFallbackOnce() {
        val policy = AdoptPolicy()
        val helper = Any()
        assertTrue(policy.shouldTry(helper, 7, nowMs = 0))
        assertFalse(policy.noteRefusal(helper, 7, nowMs = 0))
        assertEquals(1, policy.refusals(helper, 7))
        assertFalse(policy.shouldTry(helper, 7, nowMs = 1_999)) // first backoff: 2 s
        assertTrue(policy.shouldTry(helper, 7, nowMs = 2_000))
        assertFalse(policy.noteRefusal(helper, 7, nowMs = 2_000))
        assertFalse(policy.shouldTry(helper, 7, nowMs = 5_999)) // second backoff: 4 s
        assertTrue(policy.noteRefusal(helper, 7, nowMs = 6_000)) // third refusal: the fallback fires
        assertFalse(policy.shouldTry(helper, 7, nowMs = 1_000_000)) // and stays quiet for this screen
        assertFalse(policy.noteRefusal(helper, 7, nowMs = 1_000_000)) // the fallback never fires twice
    }

    @Test fun anAcceptedAdoptionResetsTheRefusalHistory() {
        val policy = AdoptPolicy()
        val helper = Any()
        policy.noteRefusal(helper, 7, nowMs = 0)
        policy.noteRefusal(helper, 7, nowMs = 2_000)
        policy.noteAccepted(helper, 7)
        assertEquals(0, policy.refusals(helper, 7))
        assertTrue(policy.shouldTry(helper, 7, nowMs = 2_001))
    }

    @Test fun aNewHelperStartsWithACleanRefusalCount() {
        val policy = AdoptPolicy()
        val first = Any()
        val second = Any()
        repeat(3) { policy.noteRefusal(first, 7, nowMs = it * 10_000L) }
        assertFalse(policy.shouldTry(first, 7, nowMs = 100_000))
        assertTrue(policy.shouldTry(second, 7, nowMs = 100_000))
        assertEquals(0, policy.refusals(second, 7))
    }

    @Test fun refusalStateIsPerScreenAndForgettable() {
        val policy = AdoptPolicy()
        val helper = Any()
        policy.noteRefusal(helper, 7, nowMs = 0)
        assertTrue(policy.shouldTry(helper, 8, nowMs = 0))
        policy.forget(7)
        assertEquals(0, policy.refusals(helper, 7))
        assertTrue(safeWord.matches(AdoptPolicy.CAUSE))
    }

    // ---- M3: a screen is gone by time, and rebuilds are budgeted (build 57, review M3) ----

    @Test fun aScreenMissingForLessThanTheGraceIsKept() {
        val watch = DisplayListingWatch()
        assertEquals(true, watch.listed(7, present = false, nowMs = 0))
        assertEquals(true, watch.listed(7, present = false, nowMs = 1_999))
        assertEquals(false, watch.listed(7, present = false, nowMs = 2_000))
    }

    @Test fun aScreenThatReappearsRestartsItsGrace() {
        val watch = DisplayListingWatch()
        watch.listed(7, present = false, nowMs = 0)
        assertEquals(true, watch.listed(7, present = true, nowMs = 1_500))
        assertEquals(true, watch.listed(7, present = false, nowMs = 1_600))
        assertEquals(true, watch.listed(7, present = false, nowMs = 3_599))
        assertEquals(false, watch.listed(7, present = false, nowMs = 3_600))
    }

    @Test fun anUnanswerableListingAsksNothingOfTheWatch() {
        val watch = DisplayListingWatch()
        assertNull(watch.listed(7, present = null, nowMs = 0))
        assertEquals(true, watch.listed(7, present = false, nowMs = 0))
    }

    @Test fun theRebuildBudgetCapsAndThenTheWindowSlides() {
        val watch = DisplayListingWatch()
        // Three screens go missing for good inside the window: three rebuilds are spent.
        for (id in 7..9) {
            watch.listed(id, present = false, nowMs = 0)
            assertEquals(false, watch.listed(id, present = false, nowMs = 2_000))
        }
        assertFalse(watch.capped)
        // The fourth one would loop forever on a system that never lists the app's screens: it is kept, by name.
        watch.listed(10, present = false, nowMs = 3_000)
        assertEquals(true, watch.listed(10, present = false, nowMs = 5_000))
        assertTrue(watch.capped)
        assertTrue(safeWord.matches(DisplayListingWatch.CAPPED))
        // After the window the budget is back.
        watch.listed(11, present = false, nowMs = 63_000)
        assertEquals(false, watch.listed(11, present = false, nowMs = 65_000))
        assertFalse(watch.capped)
    }

    // ---- R3: both policies are called from several threads (build 57, re-review R3) ----

    /** Runs [work] on [threads] threads released together; returns the first failure any of them threw. */
    private fun hammer(threads: Int, work: (Int) -> Unit): Throwable? {
        val start = java.util.concurrent.CountDownLatch(1)
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val pool = (0 until threads).map { n ->
            Thread {
                start.await()
                try { work(n) } catch (t: Throwable) { failures.add(t) }
            }.also { it.start() }
        }
        start.countDown()
        pool.forEach { it.join() }
        return failures.firstOrNull()
    }

    @Test fun adoptPolicySurvivesConcurrentCallers() {
        val policy = AdoptPolicy(maxRefusals = 1_000_000)
        val helper = Any()
        val failure = hammer(threads = 8) { n ->
            for (i in 0 until 20_000) {
                val id = (n * 31 + i) % 64
                policy.shouldTry(helper, id, i.toLong())
                policy.noteRefusal(helper, id, i.toLong())
                policy.refusals(helper, id)
                if (i % 7 == 0) policy.forget(id)
                if (i % 11 == 0) policy.noteAccepted(helper, id)
            }
        }
        assertNull("concurrent AdoptPolicy use must not throw: $failure", failure)
    }

    @Test fun displayListingWatchSurvivesConcurrentCallers() {
        val watch = DisplayListingWatch(maxRebuilds = 1_000_000)
        val failure = hammer(threads = 8) { n ->
            for (i in 0 until 20_000) {
                val id = (n * 31 + i) % 64
                watch.listed(id, present = i % 3 == 0, nowMs = i.toLong() * 100)
                if (i % 7 == 0) watch.forget(id)
            }
        }
        assertNull("concurrent DisplayListingWatch use must not throw: $failure", failure)
    }
}
