package com.wangzan101.mika.mcp

import com.wangzan101.mika.mcp.DirectPhoneCopyRouting.Route
import org.junit.Assert.assertEquals
import org.junit.Test

class DirectPhoneCopyRoutingTest {
    private val wa = "com.whatsapp"
    private fun route(copyOnly: Boolean, user: Int?, copies: List<Int>?, known: Set<String> = emptySet(), pkg: String = wa, helperUp: Boolean = false) =
        DirectPhoneCopyRouting.route(copyOnly, pkg, user, ownUser = 0, copies = copies, known = known, helperUp = helperUp)

    @Test fun withTheSwitchOnTheCopyIsUsedEvenWhenTheMuseForgetsUser() {
        assertEquals(Route.Open(999), route(true, null, listOf(999)))
        assertEquals(Route.Open(999), route(true, 999, listOf(999)))
    }

    @Test fun withTheSwitchOnTheOwnersCopyNeverOpensInTheAgentsWindow() {
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.MAIN_RESERVED), route(true, 0, listOf(999)))
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.NEEDS_HELPER), route(true, 0, null))
    }

    @Test fun withTheSwitchOnCopiesThatCannotBeReadFailClosed() {
        // Review A item 1 / review B item 8: unknown is not "no copy" when the helper answers or the app had a copy before.
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.NEEDS_HELPER), route(true, null, null, known = setOf(wa)))
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.UNREADABLE), route(true, null, null, helperUp = true))
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.UNREADABLE), route(true, null, null, pkg = "com.android.calculator", helperUp = true))
        // No helper and never seen with a copy: opens as without the switch (on the app's own screen).
        assertEquals(Route.Open(null), route(true, null, null, pkg = "com.android.calculator"))
    }

    @Test fun aLostHelperIsNotAMissingCopy() {
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.NEEDS_HELPER), route(false, 999, null))
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.UNAVAILABLE), route(true, null, emptyList(), known = setOf(wa)))
        assertEquals(Route.Open(null), route(false, null, null))
    }

    @Test fun appsWithoutACopyOpenAsBefore() {
        assertEquals(Route.Open(null), route(true, null, emptyList(), pkg = "com.android.calculator"))
        // Review A, item 9: naming the owner's user for an app with no copy is not refused.
        assertEquals(Route.Open(null), route(true, 0, emptyList(), pkg = "com.android.calculator"))
    }

    @Test fun twoCopiesNeedAChoice() {
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.CHOICE_REQUIRED), route(true, null, listOf(10, 999)))
    }

    @Test fun withTheSwitchOffTheMuseChoosesAsBefore() {
        assertEquals(Route.Open(null), route(false, null, listOf(999)))
        assertEquals(Route.Open(999), route(false, 999, listOf(999)))
        assertEquals(Route.Open(null), route(false, 0, listOf(999)))
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.NOT_FOUND), route(false, 10, listOf(999)))
    }
}
