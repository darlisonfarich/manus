package com.wangzan101.mika.cap.phone.shell

import org.junit.Assert.assertEquals
import org.junit.Test

class ColdStartTest {
    private val agent = 7

    @Test fun forceStopsOnlyWhenEveryTaskIsOnMikasScreen() {
        assertEquals(ColdStart.RESTART, ColdStart.decide(emptyList(), agent, inUseOnMain = false))
        assertEquals(ColdStart.RESTART, ColdStart.decide(listOf(agent, agent), agent, inUseOnMain = false))
    }

    @Test fun backgroundTaskOnAnotherScreenFallsBackToWarmStart() {
        assertEquals(ColdStart.WARM, ColdStart.decide(listOf(0), agent, inUseOnMain = false))
        assertEquals(ColdStart.WARM, ColdStart.decide(listOf(agent, 3), agent, inUseOnMain = false))
    }

    @Test fun inUseOnMainDegradesToWarmNeverRefuses() {
        // Visible / just used / playing on the main screen: no force-stop, the task is moved over warm.
        assertEquals(ColdStart.WARM, ColdStart.decide(listOf(0), agent, inUseOnMain = true))
        assertEquals(ColdStart.WARM, ColdStart.decide(emptyList(), agent, inUseOnMain = true))
    }
}
