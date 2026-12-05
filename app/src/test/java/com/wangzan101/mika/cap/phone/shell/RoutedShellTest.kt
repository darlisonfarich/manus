package com.wangzan101.mika.cap.phone.shell

import android.view.Surface
import com.wangzan101.mika.core.shell.DisplayHealth
import com.wangzan101.mika.core.shell.Hands
import com.wangzan101.mika.core.shell.OpenGate
import com.wangzan101.mika.core.shell.ShellOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Build 57, the routing decisions of [RoutedShell] with fakes (the review asked for exactly this): re-attachment of a
 * returning helper, the named fallback to the helper's screen, refused adoption (M2: backoff, log brake, the exit to
 * `helper_owned`), the rebuild budget (M3) and the hands verdict across a mode switch (B2). The Android facts come
 * from [FakeMikaShell]; the clock is the test's, so backoff and grace are driven, not slept through.
 */
class RoutedShellTest {
    private var now = 0L
    private val notes = mutableListOf<String>()
    private val app = FakeMikaShell { now }
    private var helper: FakeMikaShell? = null
    private val shell = RoutedShell({ helper }, app, note = { notes += it }, nowMs = { now })

    /**
     * A Surface with no constructor run: the real one needs a SurfaceTexture/SurfaceControl (native), and the unit
     * tests run against the SDK stubs, so no constructor can run here. The fakes ignore the surface, and the
     * allocation is only a stand-in to reach [RoutedShell.createDisplay]. Reached by name, not by a direct
     * `sun.misc.Unsafe` reference: the Android toolchain compiles with `--release`, which hides `sun.misc`.
     */
    private fun surface(): Surface {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocate.invoke(field.get(null), Surface::class.java) as Surface
    }

    private fun makeScreen(): Int = shell.createDisplay(surface(), 720, 1600, 320)

    private fun newHelper(adopt: (Int) -> Boolean = { true }): FakeMikaShell =
        FakeMikaShell { now }.also { it.adoptAnswer = adopt; helper = it }

    // ---- re-attachment ----

    @Test fun aHelperThatArrivesLaterTakesOverTheSameScreen() {
        val id = makeScreen()
        assertEquals("app_owned", shell.displayMode(id))
        assertEquals(Hands.Partial, shell.hands(id))

        val h = newHelper()
        assertEquals(Hands.Complete, shell.hands(id)) // hands() re-attaches first
        assertEquals(listOf(id), h.adoptCalls)
        assertEquals(ShellOwner.Helper, shell.ownerOf(id))

        // The helper dies and another one comes: the SAME screen is handed over again, nothing rebuilt.
        helper = null
        assertEquals(Hands.Partial, shell.hands(id))
        val h2 = newHelper()
        assertEquals(Hands.Complete, shell.hands(id))
        assertEquals(listOf(id), h2.adoptCalls)
        assertEquals(setOf(id), app.held) // still the one screen in play: nothing was rebuilt
    }

    // ---- the named fallback, and the way back (M1's shell-level half) ----

    @Test fun theFallbackMakesTheNextScreenTheHelpersOwnAndItsDeathBringsTheAppsBack() {
        val h = newHelper()
        h.nextDisplayId = 200
        val id = makeScreen()
        assertEquals("app_owned", shell.displayMode(id))

        assertTrue(shell.fallBackToHelperScreen())
        assertTrue(notes.contains("shell: display_mode helper_owned cause=launch_refused"))
        assertEquals(DisplayHealth.MODE_CHANGED, shell.displayHealth(id)) // the old screen is of the wrong kind now
        assertEquals(Hands.Complete, shell.hands(id)) // ...but it is still standing: no `ausentes` flash (B2)

        val fallback = makeScreen()
        assertEquals(200, fallback)
        assertEquals("helper_owned", shell.displayMode(fallback))
        assertEquals(null, shell.displayHealth(fallback)) // alive while its helper is

        helper = null // the fallback screen dies with its helper; the wish returns to the app's screen
        assertEquals(DisplayHealth.NOT_OWNED, shell.displayHealth(fallback))
        assertEquals("app_owned", shell.wishMode())
        val back = makeScreen()
        assertEquals("app_owned", shell.displayMode(back))
    }

    // ---- M2: refused adoption backs off, logs once, then exits to the helper's screen ----

    @Test fun refusedAdoptionBacksOffAndFallsBackByName() {
        val h = newHelper { false }
        val id = makeScreen() // createDisplay's reattach is refusal nº 1, at t=0
        assertEquals(listOf(id), h.adoptCalls)
        assertEquals(1, notes.count { it == "shell: helper_adopt_refused" })
        assertEquals(OpenGate.NOT_ADOPTED, shell.openRefusal(id))

        shell.reattach() // t=0: inside the first backoff (2 s), no new attempt
        now = 1_999
        shell.reattach()
        assertEquals(1, h.adoptCalls.size)

        now = 2_000
        shell.reattach() // refusal nº 2; the next try is 4 s out
        assertEquals(2, h.adoptCalls.size)
        assertEquals(1, notes.count { it == "shell: helper_adopt_refused" }) // the log brake held

        now = 5_999
        shell.reattach()
        assertEquals(2, h.adoptCalls.size)

        now = 6_000
        shell.reattach() // refusal nº 3: the exit fires, by name
        assertEquals(3, h.adoptCalls.size)
        assertEquals("helper_owned", shell.wishMode())
        assertTrue(notes.contains("shell: display_mode helper_owned cause=adopt_refused"))

        now = 100_000
        shell.reattach() // and it stays quiet for this screen: no storm after the fallback
        assertEquals(3, h.adoptCalls.size)
    }

    @Test fun anAdoptionThatEventuallySucceedsNeverFallsBack() {
        var tries = 0
        newHelper { ++tries >= 2 }
        val id = makeScreen() // refusal nº 1 at t=0
        now = 2_000
        assertEquals(Hands.Complete, shell.hands(id)) // the retry inside hands() is accepted
        assertEquals("app_owned", shell.wishMode())
    }

    // ---- M3: gone by time, rebuilds budgeted, then the screen is kept by name ----

    @Test fun anUnlistedScreenIsGoneByTimeAndRebuildsAreCapped() {
        app.systemLists = false
        var id = makeScreen()
        assertEquals(null, shell.displayHealth(id)) // first miss: the grace is running
        now = 1_999
        assertEquals(null, shell.displayHealth(id))
        now = 2_000
        assertEquals(DisplayHealth.GONE, shell.displayHealth(id)) // missing continuously for the grace: gone

        // The session drops it and builds the next; the same story spends rebuilds nº 2 and nº 3.
        shell.releaseDisplay(id)
        id = makeScreen()
        assertEquals(null, shell.displayHealth(id))
        now = 4_000
        assertEquals(DisplayHealth.GONE, shell.displayHealth(id))
        shell.releaseDisplay(id)
        id = makeScreen()
        assertEquals(null, shell.displayHealth(id))
        now = 6_000
        assertEquals(DisplayHealth.GONE, shell.displayHealth(id))
        shell.releaseDisplay(id)

        // The fourth screen would loop forever on a system that never lists the app's screens: it is KEPT,
        // the capped state is named once, and the hands stay partial instead of churning.
        id = makeScreen()
        assertEquals(null, shell.displayHealth(id))
        now = 8_000
        assertEquals(null, shell.displayHealth(id))
        assertTrue(app.rebuildCapped())
        assertEquals(Hands.Partial, shell.hands(id))
        shell.displayHealth(id)
        shell.displayHealth(id)
        assertEquals(1, notes.count { it == "shell: display_rebuild_capped" })

        // After the window slides past, a screen missing for the grace is gone again.
        now = 62_000
        assertEquals(null, shell.displayHealth(id))
        now = 64_000
        assertEquals(DisplayHealth.GONE, shell.displayHealth(id))
    }

    // ---- B2: the switch itself never reads as no hands ----

    @Test fun theModeSwitchDoesNotFlashAbsentHands() {
        newHelper { false } // never adopts: the screen stays the app's, hands partial
        val id = makeScreen()
        assertTrue(shell.fallBackToHelperScreen())
        assertEquals(DisplayHealth.MODE_CHANGED, shell.displayHealth(id))
        assertEquals(Hands.Partial, shell.hands(id))
    }

    // ---- build 68: always the trusted screen while a helper is up ----

    private val trusted = RoutedShell({ helper }, app, note = { notes += it }, nowMs = { now }, preferTrusted = true)

    private fun makeTrustedScreen(): Int = trusted.createDisplay(surface(), 720, 1600, 320)

    @Test fun withAHelperUpTheFirstScreenIsTheHelpersTrustedOne() {
        newHelper().nextDisplayId = 300
        val id = makeTrustedScreen()
        assertEquals(300, id)
        assertEquals("helper_owned", trusted.displayMode(id))
        // The fake helper answers no flag reading (an older helper): trusted=unknown.
        assertTrue(notes.contains("shell: display_mode helper_owned cause=always_trusted trusted=unknown"))
        assertEquals(null, trusted.displayHealth(id))
        assertEquals(Hands.Complete, trusted.hands(id))
    }

    @Test fun withoutAHelperTheAppScreenServesUntilAHelperComes() {
        val id = makeTrustedScreen()
        assertEquals("app_owned", trusted.displayMode(id))
        assertTrue(notes.contains("shell: display_mode app_owned cause=no_helper"))
        assertEquals("app_owned", trusted.wishMode())
        assertEquals(null, trusted.displayHealth(id))

        newHelper().nextDisplayId = 301
        assertEquals("helper_owned", trusted.wishMode())
        assertEquals(DisplayHealth.MODE_CHANGED, trusted.displayHealth(id)) // the session rebuilds on the trusted screen
        assertEquals(Hands.Complete, trusted.hands(id)) // ...without an `ausentes` flash
        val next = makeTrustedScreen()
        assertEquals("helper_owned", trusted.displayMode(next))
    }

    @Test fun theTrustedScreenDiesWithItsHelperAndComesBackWithTheNext() {
        newHelper().nextDisplayId = 302
        val id = makeTrustedScreen()
        helper = null
        assertEquals(DisplayHealth.NOT_OWNED, trusted.displayHealth(id))
        assertEquals("app_owned", trusted.wishMode())
        val app1 = makeTrustedScreen()
        assertEquals("app_owned", trusted.displayMode(app1))

        newHelper().nextDisplayId = 303
        assertEquals(DisplayHealth.MODE_CHANGED, trusted.displayHealth(app1))
        assertEquals("helper_owned", trusted.displayMode(makeTrustedScreen()))
    }

    @Test fun aHelperThatCannotMakeTheTrustedScreenLeavesTheAppScreenWithoutALoop() {
        val h = newHelper()
        h.createRefusal = "refused"
        val id = makeTrustedScreen()
        assertEquals("app_owned", trusted.displayMode(id))
        assertTrue(notes.contains("shell: display_mode app_owned cause=helper_display_refused"))
        assertEquals("no rebuild loop on the same helper", null, trusted.displayHealth(id))
        assertEquals(Hands.Complete, trusted.hands(id)) // the helper still takes the app's screen over

        newHelper().nextDisplayId = 304 // another helper may make it
        assertEquals(DisplayHealth.MODE_CHANGED, trusted.displayHealth(id))
    }

    // ---- build 68: the owner's screen is the helper's to see ----

    @Test fun theOwnersScreenTopTaskIsAskedOfTheHelper() {
        app.topTasks[0] = -1 // the app's own shell sees no tasks on the phone's screen
        assertEquals("no helper: nothing known", -1, shell.topTaskId(0))
        val h = newHelper()
        h.topTasks[0] = 77
        assertEquals(77, shell.topTaskId(0))
        val id = makeScreen()
        app.topTasks[id] = 5
        h.topTasks[id] = 6
        assertEquals("the session's own screen still routes by who holds it", 6, shell.topTaskId(id))
    }
}
