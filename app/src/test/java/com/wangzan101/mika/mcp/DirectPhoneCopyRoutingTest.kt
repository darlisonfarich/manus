package com.wangzan101.mika.mcp

import com.wangzan101.mika.mcp.DirectPhoneCopyRouting.Route
import org.junit.Assert.assertEquals
import org.junit.Test

class DirectPhoneCopyRoutingTest {
    private val wa = "com.whatsapp"
    private fun route(copyOnly: Boolean, user: Int?, copies: List<Int>?, known: Set<String> = emptySet(), pkg: String = wa) =
        DirectPhoneCopyRouting.route(copyOnly, pkg, user, ownUser = 0, copies = copies, known = known)

    @Test fun withTheSwitchOnTheCopyIsUsedEvenWhenTheMuseForgetsUser() {
        assertEquals(Route.Open(999), route(true, null, listOf(999)))
        assertEquals(Route.Open(999), route(true, 999, listOf(999)))
    }

    @Test fun withTheSwitchOnTheOwnersCopyNeverOpensInTheAgentsWindow() {
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.MAIN_RESERVED), route(true, 0, listOf(999)))
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.MAIN_RESERVED), route(true, 0, null))
    }

    @Test fun aLostHelperIsNotAMissingCopy() {
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.NEEDS_HELPER), route(true, null, null, known = setOf(wa)))
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.NEEDS_HELPER), route(false, 999, null))
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.UNAVAILABLE), route(true, null, emptyList(), known = setOf(wa)))
    }

    @Test fun appsWithoutACopyOpenAsBefore() {
        assertEquals(Route.Open(null), route(true, null, emptyList(), pkg = "com.android.calculator"))
        assertEquals(Route.Open(null), route(true, null, null, known = setOf(wa), pkg = "com.android.calculator"))
    }

    @Test fun twoCopiesNeedAChoice() {
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.CHOICE_REQUIRED), route(true, null, listOf(10, 999)))
    }

    @Test fun withTheSwitchOffTheMuseChoosesAsBefore() {
        assertEquals(Route.Open(null), route(false, null, listOf(999)))
        assertEquals(Route.Open(999), route(false, 999, listOf(999)))
        assertEquals(Route.Refuse(DirectPhoneCopyRouting.NOT_FOUND), route(false, 10, listOf(999)))
    }
}
