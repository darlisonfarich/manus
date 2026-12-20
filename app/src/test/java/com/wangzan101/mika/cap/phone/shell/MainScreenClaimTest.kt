package com.wangzan101.mika.cap.phone.shell

import com.wangzan101.mika.cap.phone.shell.MainScreenClaim.Row
import org.junit.Assert.assertEquals
import org.junit.Test

class MainScreenClaimTest {
    private fun mine(id: Int, visible: Boolean?, idleMs: Long? = null) = Row(id, base = true, top = true, visible = visible, idleMs = idleMs)
    private fun other(id: Int, visible: Boolean?) = Row(id, base = false, top = false, visible = visible)
    private fun plan(move: List<Int> = emptyList(), close: List<Int> = emptyList(), inUse: Boolean = false) =
        MainScreenClaim(move, close, inUse)

    @Test fun noTaskOnTheOwnersScreenMovesAndClosesNothing() {
        assertEquals(plan(), MainScreenClaim.decide(emptyList()))
        assertEquals(plan(), MainScreenClaim.decide(listOf(other(5, visible = true))))
    }

    @Test fun aVisibleTaskIsMovedNotRefused() {
        val rows = listOf(other(5, visible = true), mine(9, visible = true))
        assertEquals(plan(move = listOf(9), inUse = true), MainScreenClaim.decide(rows))
    }

    @Test fun aBackgroundTaskIsClosedSoTheAppOpensOnTheAgentsWindow() {
        val rows = listOf(other(5, visible = true), mine(9, visible = false, idleMs = 600_000))
        assertEquals(plan(close = listOf(9)), MainScreenClaim.decide(rows))
    }

    @Test fun withoutIsVisibleTheTopTaskIsMovedAndTheOneBehindIsClosed() {
        assertEquals(plan(move = listOf(9), inUse = true), MainScreenClaim.decide(listOf(mine(9, visible = null))))
        val behind = listOf(other(5, visible = null), mine(9, visible = null))
        assertEquals(plan(close = listOf(9)), MainScreenClaim.decide(behind))
    }

    @Test fun anotherAppsTaskShowingThisAppOnTopIsNeitherMovedNorClosed() {
        val rows = listOf(other(5, visible = true), Row(7, base = false, top = true, visible = false), mine(9, visible = false))
        assertEquals(plan(close = listOf(9)), MainScreenClaim.decide(rows))
        // Visible on top of another app's task: still counts as in use (cold degrades to warm), but that task is not ours to move.
        assertEquals(plan(inUse = true),
            MainScreenClaim.decide(listOf(Row(7, base = false, top = true, visible = true))))
    }

    @Test fun aTaskTheOwnerLeftAMomentAgoIsMovedAnOldOneIsClosed() {
        val rows = listOf(other(5, visible = true), mine(9, visible = false, idleMs = 10_000))
        assertEquals(plan(move = listOf(9), inUse = true), MainScreenClaim.decide(rows))
        val old = listOf(other(5, visible = true), mine(9, visible = false, idleMs = MainScreenClaim.RECENT_MS))
        assertEquals(plan(close = listOf(9)), MainScreenClaim.decide(old))
    }

    @Test fun playingAloneDoesNotDragAnOldBackgroundTaskOver() {
        val rows = listOf(other(5, visible = true), mine(9, visible = false, idleMs = 600_000))
        assertEquals(plan(close = listOf(9), inUse = true), MainScreenClaim.decide(rows, playing = true))
        assertEquals(plan(), MainScreenClaim.decide(listOf(other(5, visible = true)), playing = true))
        // Visible/recent still moves even while playing; the old one behind it closes.
        val mixed = listOf(mine(9, visible = true), mine(10, visible = false, idleMs = 600_000))
        assertEquals(plan(move = listOf(9), close = listOf(10), inUse = true), MainScreenClaim.decide(mixed, playing = true))
    }

    @Test fun mixedTasksMoveTheInUseAndCloseTheBackground() {
        val rows = listOf(mine(9, visible = true), mine(10, visible = false, idleMs = 600_000), mine(11, visible = false, idleMs = 5_000))
        assertEquals(plan(move = listOf(9, 11), close = listOf(10), inUse = true), MainScreenClaim.decide(rows))
    }

    @Test fun homeLauncherTaskIsNeverMovedOrClosed() {
        val visible = Row(9, base = true, top = true, visible = true, protectedHome = true)
        assertEquals(plan(inUse = true), MainScreenClaim.decide(listOf(visible)))
        val background = Row(9, base = true, top = true, visible = false, idleMs = 600_000, protectedHome = true)
        assertEquals(plan(inUse = true), MainScreenClaim.decide(listOf(background), playing = true))
        // A normal app behind the protected home task still moves/closes as before.
        assertEquals(plan(move = listOf(10), inUse = true),
            MainScreenClaim.decide(listOf(visible, mine(10, visible = true))))
    }
}
