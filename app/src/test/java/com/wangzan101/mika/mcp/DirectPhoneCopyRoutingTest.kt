package com.wangzan101.mika.mcp

import com.wangzan101.mika.mcp.AgentAppVersion.Copy
import com.wangzan101.mika.mcp.AgentAppVersion.Normal
import com.wangzan101.mika.mcp.DirectPhoneCopyRouting.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DirectPhoneCopyRoutingTest {
    private val wa = "com.whatsapp"
    private fun route(version: AgentAppVersion, user: Int?, copies: List<Int>?, known: Set<String> = emptySet(), pkg: String = wa, helperUp: Boolean = false) =
        DirectPhoneCopyRouting.route(version, pkg, user, ownUser = 0, copies = copies, known = known, helperUp = helperUp)

    @Test fun anAppOnItsCopyOpensTheCopyEvenWhenTheMuseForgetsUser() {
        assertEquals(Route.Open(999), route(Copy, null, listOf(999)))
        assertEquals(Route.Open(999), route(Copy, 999, listOf(999)))
    }

    @Test fun anAppOnItsCopyNeverOpensTheOwnersOneInTheAgentsWindow() {
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.MAIN_RESERVED), route(Copy, 0, listOf(999)))
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.NEEDS_HELPER), route(Copy, 0, null))
    }

    @Test fun anAppOnItsCopyFailsClosedWhenCopiesCannotBeRead() {
        // Review A item 1 / review B item 8: unknown is not "no copy" when the helper answers or the app had a copy before.
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.NEEDS_HELPER), route(Copy, null, null, known = setOf(wa)))
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.UNREADABLE), route(Copy, null, null, helperUp = true))
        // No helper and never seen with a copy: opens as an app with no copy (on the app's own screen).
        assertEquals(Route.Open(null), route(Copy, null, null, pkg = "com.android.calculator"))
    }

    @Test fun aLostHelperIsNotAMissingCopy() {
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.NEEDS_HELPER), route(Normal, 999, null))
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.UNREADABLE), route(Normal, 999, null, helperUp = true))
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.UNAVAILABLE), route(Copy, null, emptyList(), known = setOf(wa)))
        assertEquals(Route.Open(null), route(Normal, null, null))
    }

    @Test fun appsWithoutACopyOpenAsBeforeWhateverTheChoice() {
        for (v in AgentAppVersion.entries) {
            assertEquals(Route.Open(null), route(v, null, emptyList(), pkg = "com.android.calculator"))
            // Review A, item 9: naming the owner's user for an app with no copy is not refused.
            assertEquals(Route.Open(null), route(v, 0, emptyList(), pkg = "com.android.calculator"))
        }
    }

    @Test fun twoCopiesNeedAChoice() {
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.CHOICE_REQUIRED), route(Copy, null, listOf(10, 999)))
    }

    @Test fun anAppOnItsNormalVersionOpensTheOwnersOneAndRefusesTheCopySayingWhy() {
        assertEquals(Route.Open(null), route(Normal, null, listOf(999)))
        assertEquals(Route.Open(null), route(Normal, 0, listOf(999)))
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.NORMAL_CHOSEN), route(Normal, 999, listOf(999)))
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.NOT_FOUND), route(Normal, 10, listOf(999)))
    }

    @Test fun aRefusalOfTheOwnersOneNamesTheCopyToUse() {
        assertEquals(999, DirectPhoneCopyRouting.hintUser(DirectPhoneCopyRouting.MAIN_RESERVED, listOf(999)))
        assertNull(DirectPhoneCopyRouting.hintUser(DirectPhoneCopyRouting.MAIN_RESERVED, listOf(10, 999)))
        assertNull(DirectPhoneCopyRouting.hintUser(DirectPhoneCopyRouting.NORMAL_CHOSEN, listOf(999)))
    }
}
