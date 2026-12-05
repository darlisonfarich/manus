package com.wangzan101.mika.cap.phone.shell

import com.wangzan101.mika.cap.phone.shell.MainScreenClaim.Row
import org.junit.Assert.assertEquals
import org.junit.Test

class MainScreenClaimTest {
    private fun mine(id: Int, visible: Boolean?, idleMs: Long? = null) = Row(id, base = true, top = true, visible = visible, idleMs = idleMs)
    private fun other(id: Int, visible: Boolean?) = Row(id, base = false, top = false, visible = visible)

    @Test fun noTaskOnTheOwnersScreenClosesNothing() {
        assertEquals(MainScreenClaim.Free(emptyList()), MainScreenClaim.decide(emptyList()))
        assertEquals(MainScreenClaim.Free(emptyList()), MainScreenClaim.decide(listOf(other(5, visible = true))))
    }

    @Test fun aVisibleTaskMeansTheOwnerIsUsingIt() {
        val rows = listOf(other(5, visible = true), mine(9, visible = true))
        assertEquals(MainScreenClaim.InUse(MainScreenClaim.IN_USE_VISIBLE), MainScreenClaim.decide(rows))
    }

    @Test fun aBackgroundTaskIsClosedSoTheAppOpensOnTheAgentsWindow() {
        val rows = listOf(other(5, visible = true), mine(9, visible = false, idleMs = 600_000))
        assertEquals(MainScreenClaim.Free(listOf(9)), MainScreenClaim.decide(rows))
    }

    @Test fun withoutIsVisibleTheTopTaskCountsAsInUse() {
        assertEquals(MainScreenClaim.InUse(MainScreenClaim.IN_USE_VISIBLE), MainScreenClaim.decide(listOf(mine(9, visible = null))))
        val behind = listOf(other(5, visible = null), mine(9, visible = null))
        assertEquals(MainScreenClaim.Free(listOf(9)), MainScreenClaim.decide(behind))
    }

    @Test fun anotherCopyOfTheAppIsNeverClosed() {
        val rows = listOf(other(5, visible = false), mine(9, visible = false))
        assertEquals(MainScreenClaim.Free(listOf(9)), MainScreenClaim.decide(rows))
    }

    @Test fun anotherAppsTaskShowingThisAppOnTopIsNotClosed() {
        // Review B, item 2: the Gallery's task with WhatsApp's share screen on top is the Gallery's.
        val rows = listOf(other(5, visible = true), Row(7, base = false, top = true, visible = false), mine(9, visible = false))
        assertEquals(MainScreenClaim.Free(listOf(9)), MainScreenClaim.decide(rows))
        assertEquals(MainScreenClaim.InUse(MainScreenClaim.IN_USE_VISIBLE),
            MainScreenClaim.decide(listOf(Row(7, base = false, top = true, visible = true))))
    }

    @Test fun aTaskTheOwnerLeftAMomentAgoIsStillTheirs() {
        // Review B, item 3: the owner left a login for ten seconds to copy a code.
        val rows = listOf(other(5, visible = true), mine(9, visible = false, idleMs = 10_000))
        assertEquals(MainScreenClaim.InUse(MainScreenClaim.IN_USE_RECENT), MainScreenClaim.decide(rows))
        val old = listOf(other(5, visible = true), mine(9, visible = false, idleMs = MainScreenClaim.RECENT_MS))
        assertEquals(MainScreenClaim.Free(listOf(9)), MainScreenClaim.decide(old))
    }

    @Test fun anAppPlayingInTheBackgroundIsNotClosed() {
        // Review B, item 4: music or navigation in the background stops when its task is closed.
        val rows = listOf(other(5, visible = true), mine(9, visible = false))
        assertEquals(MainScreenClaim.InUse(MainScreenClaim.IN_USE_PLAYING), MainScreenClaim.decide(rows, playing = true))
        assertEquals(MainScreenClaim.Free(emptyList()), MainScreenClaim.decide(listOf(other(5, visible = true)), playing = true))
    }
}
