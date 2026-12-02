package com.darlisonfarich.gadgetlink.noise

import org.junit.Assert.assertEquals
import org.junit.Test

class LinkWakeTest {
    @Test fun theCpuIsHeldWhileTheLinkIsUpOrComingBack() {
        val held = SupervisorState.entries.filter { LinkWake.needsCpu(it) }.toSet()
        assertEquals(
            setOf(
                SupervisorState.IDLE, SupervisorState.REFRESHING_TOKEN, SupervisorState.FETCHING_VMS, SupervisorState.NO_VM,
                SupervisorState.CONNECTING, SupervisorState.REGISTERED, SupervisorState.WAITING_TO_RECONNECT,
            ),
            held,
        )
    }

    @Test fun nothingToKeepAliveLetsTheCpuSleep() {
        for (state in listOf(null, SupervisorState.STOPPED, SupervisorState.NOT_PAIRED, SupervisorState.INVALID_PAIRING)) {
            assertEquals("$state", false, LinkWake.needsCpu(state))
        }
    }
}
