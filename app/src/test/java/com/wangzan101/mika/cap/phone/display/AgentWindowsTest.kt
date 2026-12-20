package com.wangzan101.mika.cap.phone.display

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentWindowsTest {
    /** A fake screen: a number, alive until marked dead. */
    private class Screen(val id: Int) { var dead = false; var on = true }

    private var made = 0
    private val released = mutableListOf<Int>()
    private val logs = mutableListOf<String>()

    private fun windows(max: Int = 5) = AgentWindows(
        max, 1080, 2400,
        newSlot = { LazyDisplay(1080, 2400, unhealthy = { s: Screen -> if (s.dead) "gone" else null }) { Screen(++made) } },
        release = { released += it.id },
        log = { logs += it },
        activate = { screen, on -> screen.on = on },
    )

    /** Only the principal window's screen is on. */
    private fun AgentWindows<Screen>.onlyPrincipalOn() {
        val front = current
        all().forEach { assertEquals("screen ${it.id}", it === front, it.on) }
    }

    /** An opening that happened: the window is chosen, its screen built, the launch reports success. */
    private fun AgentWindows<Screen>.open(app: String): AgentWindows.Placement =
        prepareOpen(app).also { runBlocking { get() }; settleOpen(opened = true) }

    @Test fun theFirstAppTakesThePrincipalWindowAndTheNextOnesOpenInFront() {
        val w = windows()
        runBlocking { w.get() } // a session that read before opening anything
        assertEquals(AgentWindows.Placement.FirstInWindow, w.open("calc"))
        assertEquals(AgentWindows.Placement.NewWindow, w.open("notes"))
        assertEquals(listOf("notes", "calc"), w.apps)
        assertEquals(2, w.current?.id) // reads and taps go to the principal window
    }

    @Test fun anAppHeldBehindComesToTheFrontWithoutOpeningAgain() {
        val w = windows()
        w.open("calc"); w.open("notes")
        val calcScreen = w.all().first { it.id == 1 }
        assertEquals(AgentWindows.Placement.BroughtToFront, w.prepareOpen("calc"))
        assertEquals(calcScreen, w.current)
        assertEquals(listOf("calc", "notes"), w.apps)
        assertEquals(AgentWindows.Placement.InFront, w.prepareOpen("calc"))
        assertEquals(2, made) // no new screen for an app already held
    }

    @Test fun whenAllWindowsAreTakenTheOldestBehindIsReleased() {
        val w = windows(max = 5)
        for (app in listOf("a", "b", "c", "d", "e")) w.open(app)
        assertEquals(listOf("e", "d", "c", "b", "a"), w.apps)
        // "a" is used again: it is the most recent now, "b" is the oldest behind.
        w.prepareOpen("a")
        assertEquals(AgentWindows.Placement.Rotated("b"), w.prepareOpen("f"))
        assertTrue(released.isEmpty()) // nothing closes before the opening happened
        runBlocking { w.get() }
        w.settleOpen(opened = true)
        assertEquals(listOf("f", "a", "e", "d", "c"), w.apps)
        assertEquals(listOf(2), released) // b's screen was the second made
        assertTrue(logs.last().startsWith("link: windows principal=f fundo=a,e,d,c (5/5)"))
    }

    @Test fun aDeadWindowBehindIsDroppedAndThePrincipalOneSaysWhy() {
        val w = windows()
        w.open("calc"); w.open("notes")
        w.all().first { it.id == 1 }.dead = true
        assertNull(w.check())
        assertEquals(listOf("notes"), w.apps)
        w.current!!.dead = true
        assertEquals("gone", w.check())
        assertNull(w.current) // rebuilt on next use
        runBlocking { w.get() }
        assertEquals(3, w.current?.id)
    }

    @Test fun everyHeldScreenIsListedForTheEndOfTheSession() {
        val w = windows()
        w.open("a"); w.open("b"); w.open("c")
        assertEquals(setOf(1, 2, 3), w.all().map { it.id }.toSet())
    }

    @Test fun aRefusedOpeningWithAllWindowsTakenClosesNothing() {
        val w = windows(max = 3)
        for (app in listOf("a", "b", "c")) w.open(app)
        assertEquals(AgentWindows.Placement.Rotated("a"), w.prepareOpen("blocked.app"))
        runBlocking { w.get() } // the new window's screen was already built when the refusal came
        w.settleOpen(opened = false)
        assertEquals(listOf("c", "b", "a"), w.apps)
        assertEquals(listOf(4), released) // only the new, empty window's screen
        assertEquals(3, w.current?.id) // the principal window is the one before the attempt
    }

    @Test fun anOpeningRefusedBeforeTheLaunchIsUndoneAtTheNextOne() {
        val w = windows(max = 2)
        w.open("a"); w.open("b")
        w.prepareOpen("never.launched") // refused before the launch: nobody settles it
        assertEquals(AgentWindows.Placement.Rotated("a"), w.prepareOpen("c"))
        runBlocking { w.get() }
        w.settleOpen(opened = true)
        assertEquals(listOf("c", "b"), w.apps)
        assertEquals(listOf(1), released) // only "a", which gave way to an opening that happened
    }

    @Test fun theEmptyPrincipalWindowGivesBackTheNameOfAnAppThatDidNotOpen() {
        val w = windows()
        runBlocking { w.get() }
        assertEquals(AgentWindows.Placement.FirstInWindow, w.prepareOpen("blocked.app"))
        w.settleOpen(opened = false)
        assertEquals(listOf(null), w.apps)
        assertTrue(released.isEmpty())
        assertEquals(AgentWindows.Placement.FirstInWindow, w.open("calc"))
    }

    @Test fun onlyThePrincipalWindowCostsTheWindowsBehindAreOff() {
        val w = windows(max = 3)
        w.open("a"); w.open("b"); w.open("c")
        w.onlyPrincipalOn()
        w.prepareOpen("a") // held behind: comes to the front and on, the others off
        w.onlyPrincipalOn()
        assertEquals(1, w.current?.id)
        w.prepareOpen("blocked.app"); runBlocking { w.get() }; w.settleOpen(opened = false)
        w.onlyPrincipalOn() // a refused opening leaves the previous principal on
        assertEquals(1, w.current?.id)
        w.prepareOpen("d"); runBlocking { w.get() }; w.settleOpen(opened = true)
        w.onlyPrincipalOn() // after a rotation too
    }

    @Test fun theNormalVersionAndACopyOfAnAppAreTwoWindowsNamedByUser() {
        // Build 68 (owner, 06/12): both are "WhatsApp" on the phone; the log and the status say which is which.
        val w = windows(max = 3)
        runBlocking { w.get() }
        assertEquals(AgentWindows.Placement.FirstInWindow, w.prepareOpen("com.whatsapp", 0))
        runBlocking { w.get() }; w.settleOpen(opened = true)
        assertEquals(AgentWindows.Placement.NewWindow, w.prepareOpen("com.whatsapp", 999))
        runBlocking { w.get() }; w.settleOpen(opened = true)
        assertEquals(listOf("com.whatsapp" to 999, "com.whatsapp" to 0), w.held)
        assertTrue(logs.last(), logs.last().startsWith("link: windows principal=com.whatsapp@u999 fundo=com.whatsapp@u0 (2/3)"))
        assertEquals(AgentWindows.Placement.BroughtToFront, w.prepareOpen("com.whatsapp", 0))
        w.forget("com.whatsapp")
        assertEquals(emptyList<Pair<String, Int?>>(), w.held)
    }

    @Test fun closingOneAppReleasesOnlyItsWindow() {
        // Build 74 (phone.close_app): YT Music, YouTube and the calculator open; only YT Music closes.
        val w = windows()
        w.open("calc"); w.open("youtube"); w.open("ytmusic")
        assertEquals(listOf("ytmusic", "youtube", "calc"), w.apps)
        val music = w.screenOf("ytmusic", null)!!
        assertTrue(w.close("ytmusic", null))
        assertEquals(listOf(music.id), released)
        assertEquals(listOf("youtube", "calc"), w.apps) // the most recent behind is the principal now
        assertEquals(w.screenOf("youtube", null), w.current)
        w.onlyPrincipalOn()
        assertTrue(logs.last().startsWith("link: windows principal=youtube fundo=calc (2/5)"))
    }

    @Test fun closingAnAppNotHeldChangesNothing() {
        val w = windows()
        w.open("calc")
        assertEquals(false, w.close("ytmusic", null))
        assertEquals(false, w.close("calc", 999)) // the copy is another app for the windows
        assertEquals(listOf("calc"), w.apps)
        assertTrue(released.isEmpty())
    }

    @Test fun closingTheOnlyAppLeavesAWindowToBeMadeOnNextUse() {
        val w = windows()
        w.open("calc")
        assertTrue(w.close("calc", null))
        assertEquals(emptyList<String?>(), w.apps)
        assertNull(w.current)
        runBlocking { w.get() } // the session goes on: a new principal window is made
        assertEquals(2, w.current?.id)
        assertEquals(AgentWindows.Placement.FirstInWindow, w.prepareOpen("notes"))
    }

    @Test fun closingTheCopyLeavesTheNormalVersion() {
        val w = windows()
        w.prepareOpen("whatsapp", 999).also { runBlocking { w.get() }; w.settleOpen(opened = true) }
        w.prepareOpen("whatsapp").also { runBlocking { w.get() }; w.settleOpen(opened = true) }
        assertTrue(w.holds("whatsapp", 999))
        assertTrue(w.close("whatsapp", 999))
        assertEquals(listOf("whatsapp" to null), w.held)
    }

    @Test fun closeWithoutUserClosesTheOwnVersionLabeledUserZero() {
        // Build 89 (99/Spotify): open labels own user 0, close_app omits user (null) — must still close.
        val w = windows()
        w.prepareOpen("com.taxis99", 0).also { runBlocking { w.get() }; w.settleOpen(opened = true) }
        assertTrue(w.holds("com.taxis99", null))
        assertEquals(0, w.resolvedUser("com.taxis99", null))
        assertTrue(w.screenOf("com.taxis99", null) != null)
        assertTrue(w.close("com.taxis99", null))
        assertFalse(w.holds("com.taxis99", null))
    }

    @Test fun closeWithoutUserClosesTheOnlyCopyHeldButNotAnAmbiguousOne() {
        val w = windows()
        w.prepareOpen("com.spotify.music", 999).also { runBlocking { w.get() }; w.settleOpen(opened = true) }
        assertEquals(999, w.resolvedUser("com.spotify.music", null)) // provenance: agent opened that copy
        assertTrue(w.close("com.spotify.music", null))
        // Two non-own copies: null names neither.
        w.prepareOpen("app", 999).also { runBlocking { w.get() }; w.settleOpen(opened = true) }
        w.prepareOpen("app", 998).also { runBlocking { w.get() }; w.settleOpen(opened = true) }
        assertFalse(w.holds("app", null))
        assertFalse(w.close("app", null))
        assertTrue(w.close("app", 998))
    }
}
