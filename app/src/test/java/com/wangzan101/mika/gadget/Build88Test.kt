package com.wangzan101.mika.gadget

import android.app.ApplicationExitInfo
import com.wangzan101.mika.gadget.LinkWatchdogPlan.FinallyAction
import com.wangzan101.mika.gadget.LinkWatchdogPlan.PairingPresence
import org.junit.Assert.*
import org.junit.Test

class Build88Test {
    @Test fun exitDedupAndCritical() {
        val e = LinkExitPlan.Exit(100, 42, ApplicationExitInfo.REASON_USER_STOPPED, 0, 100, "force stop")
        val e2 = LinkExitPlan.Exit(200, 43, ApplicationExitInfo.REASON_EXIT_SELF, 0, 100, "x".repeat(200))
        assertEquals(listOf(e2), LinkExitPlan.fresh(listOf(e2, e), setOf(LinkExitPlan.key(e))))
        assertTrue(LinkExitPlan.critical(e.reason)); assertFalse(LinkExitPlan.critical(e2.reason))
        assertTrue(LinkExitPlan.detail(e).contains("reason=user_stopped"))
        assertFalse(LinkExitPlan.detail(e2).contains("desc=")) // texto livre longo fora
        assertTrue(LinkExitPlan.stoppedTransition(false, true))
        assertFalse(LinkExitPlan.stoppedTransition(null, true))
        assertFalse(LinkExitPlan.stoppedTransition(true, true))
    }
    @Test fun finallyNeverUndoesEnd() {
        assertEquals(FinallyAction.CANCEL, LinkWatchdogPlan.finallyAction(true, false, false, PairingPresence.Paired))
        assertEquals(FinallyAction.CANCEL, LinkWatchdogPlan.finallyAction(false, false, true, PairingPresence.Absent))
        assertEquals(FinallyAction.KEEP_SPACED, LinkWatchdogPlan.finallyAction(false, true, true, PairingPresence.Unknown))
        assertEquals(FinallyAction.ENSURE, LinkWatchdogPlan.finallyAction(true, true, true, PairingPresence.Paired))
        assertEquals(FinallyAction.ENSURE, LinkWatchdogPlan.finallyAction(false, false, true, PairingPresence.Unknown))
    }
    @Test fun exactPromptOnlyOnConnectNoSpam() {
        assertTrue(LinkWatchdogPlan.shouldRequestExact(false, 0, 1000, userConnect = true))
        assertFalse(LinkWatchdogPlan.shouldRequestExact(false, 0, 1000, userConnect = false))
        assertFalse(LinkWatchdogPlan.shouldRequestExact(true, 0, 1000, userConnect = true))
        assertFalse(LinkWatchdogPlan.shouldRequestExact(false, 1000, 2000, userConnect = true))
        assertTrue(LinkWatchdogPlan.shouldRequestExact(false, 1000, 1000 + 25 * 3600_000L, userConnect = true))
    }
}
