package com.wangzan101.mika.cap.phone.shell

import com.wangzan101.mika.cap.phone.shell.MainScreenClaim.Row
import org.junit.Assert.assertEquals
import org.junit.Test

class MainScreenClaimTest {
    @Test fun noTaskOnTheOwnersScreenClosesNothing() {
        assertEquals(MainScreenClaim.Free(emptyList()), MainScreenClaim.decide(emptyList()))
        assertEquals(MainScreenClaim.Free(emptyList()), MainScreenClaim.decide(listOf(Row(5, sameCopy = false, visible = true))))
    }

    @Test fun aVisibleTaskMeansTheOwnerIsUsingIt() {
        val rows = listOf(Row(5, sameCopy = false, visible = true), Row(9, sameCopy = true, visible = true))
        assertEquals(MainScreenClaim.InUse, MainScreenClaim.decide(rows))
    }

    @Test fun aBackgroundTaskIsClosedSoTheAppOpensOnTheAgentsWindow() {
        val rows = listOf(Row(5, sameCopy = false, visible = true), Row(9, sameCopy = true, visible = false))
        assertEquals(MainScreenClaim.Free(listOf(9)), MainScreenClaim.decide(rows))
    }

    @Test fun withoutIsVisibleTheTopTaskCountsAsInUse() {
        assertEquals(MainScreenClaim.InUse, MainScreenClaim.decide(listOf(Row(9, sameCopy = true, visible = null))))
        val behind = listOf(Row(5, sameCopy = false, visible = null), Row(9, sameCopy = true, visible = null))
        assertEquals(MainScreenClaim.Free(listOf(9)), MainScreenClaim.decide(behind))
    }

    @Test fun anotherCopyOfTheAppIsNeverClosed() {
        val rows = listOf(Row(5, sameCopy = false, visible = false), Row(9, sameCopy = true, visible = false))
        assertEquals(MainScreenClaim.Free(listOf(9)), MainScreenClaim.decide(rows))
    }
}
