package com.wangzan101.mika.mcp

import com.wangzan101.mika.task.GerIntentAttempt
import com.wangzan101.mika.task.GerIntentOutcome
import com.wangzan101.mika.task.GerIntentQueue
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectPhoneLaunchPreflightTest {
    @Test fun mainScreenUseNeverBlocksBuild89() {
        // No userVisible input exists anymore: owner using the app on main is free to open virtual.
        assertNull(DirectPhoneLaunchPreflight.blockedCause(false, -1, null))
        assertNull(DirectPhoneLaunchPreflight.blockedCause(false, 7, 7))
    }

    @Test fun protectedVirtualAppCannotBeTakenFromAnotherExecutor() {
        assertEquals("app_busy", DirectPhoneLaunchPreflight.blockedCause(true, -1, null))
        assertEquals("app_busy", DirectPhoneLaunchPreflight.blockedCause(false, 5, 7))
        assertEquals("app_busy", DirectPhoneLaunchPreflight.blockedCause(false, 5, null))
    }

    @Test fun reservedAppWaitsWithoutAuditingThenRunsExactlyOnce() = runTest {
        val q = GerIntentQueue(pollMs = 100L, nowMs = { testScheduler.currentTime })
        var reserved = true
        var durablePendingCount = 0
        var executions = 0
        val call = async {
            q.dispatch("mcp:muse", "spotify-request-1", 120_000L) {
                val cause = DirectPhoneLaunchPreflight.blockedCause(reserved, -1, null)
                if (cause != null) GerIntentAttempt.Blocked(cause)
                else GerIntentAttempt.Done("opened".also { durablePendingCount++; executions++ })
            }
        }
        runCurrent()
        assertEquals(1, q.pendingCount("mcp:muse"))
        assertEquals(0, durablePendingCount)
        reserved = false
        q.notifyChanged()
        runCurrent()
        assertEquals(GerIntentOutcome.Completed("opened"), call.await())
        assertEquals(1, durablePendingCount)
        assertEquals(1, executions)
    }

    @Test fun reservedAppTimesOutWithRealCauseAndNeverJournals() = runTest {
        val q = GerIntentQueue(pollMs = 50L, nowMs = { testScheduler.currentTime })
        var audited = 0
        val waiting = async {
            q.dispatch("mcp:muse", "spotify-request-2", 1_000L) {
                val cause = DirectPhoneLaunchPreflight.blockedCause(true, -1, null)
                if (cause != null) GerIntentAttempt.Blocked(cause)
                else GerIntentAttempt.Done("opened".also { audited++ })
            }
        }
        runCurrent()
        advanceTimeBy(1_010L)
        runCurrent()
        assertEquals(GerIntentOutcome.TimedOut("app_busy"), waiting.await())
        assertEquals(0, audited)
    }

    @Test fun blockedWaitCanBeCancelledWithoutLaunching() = runTest {
        val q = GerIntentQueue(pollMs = 50L, nowMs = { testScheduler.currentTime })
        var executed = false
        val waiting = async {
            q.dispatch("mcp:muse", "spotify-request-3", 120_000L) {
                GerIntentAttempt.Blocked("app_busy").also { executed = false }
            }
        }
        runCurrent()
        assertEquals(1, q.cancelOwner("mcp:muse"))
        runCurrent()
        assertEquals(GerIntentOutcome.Cancelled, waiting.await())
        assertTrue(!executed)
    }
}
