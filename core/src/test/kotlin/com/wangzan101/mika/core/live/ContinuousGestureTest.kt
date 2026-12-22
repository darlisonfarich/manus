package com.wangzan101.mika.core.live

import com.wangzan101.mika.core.live.ContinuousGesture.Point
import com.wangzan101.mika.core.live.ContinuousGesture.Segment
import com.wangzan101.mika.core.live.ContinuousGesture.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContinuousGestureTest {

    /** Records segments; completions are driven manually by the test. */
    private class FakeDispatch {
        val segments = mutableListOf<Segment>()
        private val callbacks = ArrayDeque<(Boolean) -> Unit>()
        val dispatch: (Segment, (Boolean) -> Unit) -> Unit = { segment, cb ->
            segments += segment
            callbacks.addLast(cb)
        }
        fun complete(success: Boolean = true) = callbacks.removeFirst()(success)
        val pendingCount get() = callbacks.size
    }

    private class FakeScheduler : ContinuousGesture.Scheduler {
        class Task(val atMs: Long, val run: () -> Unit) { var cancelled = false }
        var nowMs = 0L; private set
        val tasks = mutableListOf<Task>()
        override fun schedule(delayMs: Long, task: () -> Unit): ContinuousGesture.Cancellable {
            val t = Task(nowMs + delayMs, task).also { tasks += it }
            return ContinuousGesture.Cancellable { t.cancelled = true }
        }
        fun advanceBy(ms: Long) {
            nowMs += ms
            tasks.filter { !it.cancelled && it.atMs <= nowMs }.forEach {
                it.cancelled = true; it.run()
            }
        }
    }

    private val fake = FakeDispatch()
    private val scheduler = FakeScheduler()
    private val gesture = ContinuousGesture(fake.dispatch, scheduler)

    private fun downActive(id: Long = 1, x: Float = 10f, y: Float = 20f) {
        assertTrue(gesture.down(id, x, y)); fake.complete()
        assertEquals(State.ACTIVE, gesture.currentState)
    }

    @Test fun downDispatches16msWillContinueAndRequiresIncreasingId() {
        assertTrue(gesture.down(5, 10f, 20f))
        assertEquals(listOf(Segment(listOf(Point(10f, 20f)), 16, true)), fake.segments)
        fake.complete()
        assertTrue(gesture.up(5)); fake.complete()
        assertFalse(gesture.down(5, 0f, 0f))  // reused id
        assertFalse(gesture.down(4, 0f, 0f))  // older id
        assertEquals(2, fake.segments.size)
        assertTrue(gesture.down(6, 0f, 0f))
    }

    @Test fun moveDispatches32msFromLastPoint() {
        downActive()
        assertTrue(gesture.move(1, 30f, 40f))
        assertEquals(Segment(listOf(Point(10f, 20f), Point(30f, 40f)), 32, true), fake.segments.last())
        fake.complete()
        assertTrue(gesture.move(1, 31f, 41f))
        assertEquals(Point(30f, 40f), fake.segments.last().points.first())
    }

    @Test fun moveToSamePointIsNoOpTrue() {
        downActive()
        assertTrue(gesture.move(1, 10f, 20f))
        assertEquals(1, fake.segments.size)
        assertEquals(State.ACTIVE, gesture.currentState)
    }

    @Test fun upReleasesAtLastCoordinate1msNoContinue() {
        downActive()
        assertTrue(gesture.move(1, 30f, 40f)); fake.complete()
        assertTrue(gesture.up(1))
        assertEquals(Segment(listOf(Point(30f, 40f), Point(30f, 40f)), 1, false), fake.segments.last())
        fake.complete()
        assertEquals(State.IDLE, gesture.currentState)
    }

    @Test fun pendingBlocksConcurrentOperations() {
        assertTrue(gesture.down(1, 10f, 20f)) // pending down
        assertTrue(gesture.isPending)
        assertFalse(gesture.down(2, 0f, 0f))
        assertFalse(gesture.move(1, 11f, 20f))
        assertFalse(gesture.up(1))
        assertEquals(1, fake.segments.size)
        fake.complete()
        assertTrue(gesture.move(1, 30f, 20f)) // pending move
        assertFalse(gesture.move(1, 30f, 20f)) // even same-point: blocked
        assertFalse(gesture.up(1))
        assertFalse(gesture.down(2, 0f, 0f))
        assertEquals(2, fake.segments.size)
        fake.complete()
        assertTrue(gesture.up(1)) // pending release
        assertFalse(gesture.move(1, 31f, 20f))
        assertFalse(gesture.down(2, 0f, 0f))
        fake.complete()
        assertTrue(gesture.down(2, 0f, 0f))
    }

    @Test fun wrongIdMoveAndUpRejected() {
        downActive(id = 3)
        assertFalse(gesture.move(2, 0f, 0f))
        assertFalse(gesture.up(4))
        assertEquals(1, fake.segments.size)
        assertEquals(State.ACTIVE, gesture.currentState)
    }

    @Test fun cancelActiveReleasesAndIsIdempotentAndTombstones() {
        downActive(id = 3)
        assertTrue(gesture.cancel(3))
        assertEquals(Segment(listOf(Point(10f, 20f), Point(10f, 20f)), 1, false), fake.segments.last())
        assertTrue(gesture.cancel(3)) // pending release: idempotent, no extra segment
        assertEquals(2, fake.segments.size)
        fake.complete()
        assertTrue(gesture.cancel(3))
        assertFalse(gesture.down(3, 0f, 0f))
        assertEquals(State.IDLE, gesture.currentState)
    }

    @Test fun cancelFutureIdTombstonesIt() {
        assertTrue(gesture.cancel(7))
        assertTrue(gesture.cancel(7))
        assertFalse(gesture.down(7, 0f, 0f))
        assertFalse(gesture.down(6, 0f, 0f))
        assertTrue(gesture.down(8, 0f, 0f))
    }

    @Test fun cancelOldIdDoesNotDisturbActiveGesture() {
        downActive(id = 3)
        assertTrue(gesture.cancel(2))
        assertEquals(1, fake.segments.size)
        assertEquals(State.ACTIVE, gesture.currentState)
        assertTrue(gesture.move(3, 11f, 20f))
    }

    @Test fun cancelDuringPendingDownReleasesAfterCompletion() {
        assertTrue(gesture.down(1, 10f, 20f))
        assertTrue(gesture.cancel(1))
        assertTrue(gesture.cancel(1))
        assertEquals(1, fake.segments.size) // latched, not dispatched yet
        fake.complete() // down lands -> release dispatched immediately
        assertEquals(2, fake.segments.size)
        assertEquals(Segment(listOf(Point(10f, 20f), Point(10f, 20f)), 1, false), fake.segments.last())
        fake.complete()
        assertEquals(State.IDLE, gesture.currentState)
        assertFalse(gesture.down(1, 0f, 0f))
    }

    @Test fun cancelDuringPendingMoveReleasesAtNewPoint() {
        downActive()
        assertTrue(gesture.move(1, 30f, 40f))
        assertTrue(gesture.cancel(1))
        fake.complete()
        assertEquals(Segment(listOf(Point(30f, 40f), Point(30f, 40f)), 1, false), fake.segments.last())
        fake.complete()
        assertEquals(State.IDLE, gesture.currentState)
    }

    @Test fun watchdogIsAbsolute10sAndMovesDoNotRenewIt() {
        downActive()
        scheduler.advanceBy(9_000)
        assertTrue(gesture.move(1, 30f, 20f)); fake.complete()
        scheduler.advanceBy(999)
        assertEquals(State.ACTIVE, gesture.currentState)
        assertEquals(2, fake.segments.size)
        scheduler.advanceBy(1) // 10 s from down, despite the move at 9 s
        assertEquals(3, fake.segments.size)
        assertEquals(Segment(listOf(Point(30f, 20f), Point(30f, 20f)), 1, false), fake.segments.last())
        fake.complete()
        assertEquals(State.IDLE, gesture.currentState)
    }

    @Test fun watchdogLatchedDuringPendingSegment() {
        assertTrue(gesture.down(1, 10f, 20f)) // still pending at expiry
        scheduler.advanceBy(10_000)
        assertEquals(1, fake.segments.size)
        fake.complete()
        assertEquals(2, fake.segments.size)
        assertFalse(fake.segments.last().willContinue)
        fake.complete()
        assertEquals(State.IDLE, gesture.currentState)
    }

    @Test fun watchdogCancelledAfterNormalUp() {
        downActive()
        assertTrue(gesture.up(1)); fake.complete()
        scheduler.advanceBy(60_000)
        assertEquals(2, fake.segments.size)
        assertEquals(State.IDLE, gesture.currentState)
    }

    @Test fun failedReleaseNeverRetriesNorTapsAndPoisons() {
        downActive()
        assertTrue(gesture.up(1))
        fake.complete(success = false)
        assertEquals(2, fake.segments.size) // no retry, no new tap segment
        assertEquals(0, fake.pendingCount)
        assertEquals(State.FAILED, gesture.currentState)
        assertFalse(gesture.down(2, 0f, 0f)) // finger may still be down
        assertFalse(gesture.move(1, 0f, 0f))
        assertTrue(gesture.cancel(1)) // still idempotent
        scheduler.advanceBy(60_000)
        assertEquals(2, fake.segments.size)
    }

    @Test fun failedWatchdogReleaseAlsoPoisonsWithoutRetry() {
        downActive()
        scheduler.advanceBy(10_000)
        fake.complete(success = false)
        assertEquals(2, fake.segments.size)
        assertEquals(State.FAILED, gesture.currentState)
    }

    @Test fun failedDownEndsGestureWithoutRetry() {
        assertTrue(gesture.down(1, 10f, 20f))
        fake.complete(success = false)
        assertEquals(State.IDLE, gesture.currentState)
        assertEquals(1, fake.segments.size)
        assertFalse(gesture.down(1, 0f, 0f)) // tombstoned
        scheduler.advanceBy(60_000) // old watchdog was cancelled, fires nothing
        assertEquals(1, fake.segments.size)
        assertTrue(gesture.down(2, 0f, 0f))
        fake.complete()
        assertEquals(State.ACTIVE, gesture.currentState)
    }

    @Test fun failedMovePoisonsWithoutRetryOrRelease() {
        downActive()
        assertTrue(gesture.move(1, 30f, 20f))
        fake.complete(success = false)
        assertEquals(State.FAILED, gesture.currentState) // posição real desconhecida
        assertEquals(2, fake.segments.size)
        assertFalse(gesture.move(1, 31f, 20f))
        assertFalse(gesture.down(2, 0f, 0f))
    }

    @Test fun nonFiniteCoordinatesRejectedWithoutTombstoning() {
        assertFalse(gesture.down(1, Float.NaN, 0f))
        assertFalse(gesture.down(1, 0f, Float.POSITIVE_INFINITY))
        assertEquals(0, fake.segments.size)
        assertEquals(State.IDLE, gesture.currentState)
        downActive() // mesmo id ainda vale
        assertFalse(gesture.move(1, Float.NEGATIVE_INFINITY, 20f))
        assertFalse(gesture.move(1, 10f, Float.NaN))
        assertEquals(1, fake.segments.size)
        assertEquals(State.ACTIVE, gesture.currentState)
        assertTrue(gesture.move(1, 11f, 20f))
    }

    @Test fun dispatchExceptionPoisonsInsteadOfTrapping() {
        val g = ContinuousGesture({ _, _ -> throw RuntimeException("boom") }, scheduler)
        assertFalse(g.down(1, 0f, 0f))
        assertEquals(State.FAILED, g.currentState)
        assertFalse(g.down(2, 0f, 0f))
        assertTrue(g.cancel(1))
    }

    @Test fun schedulerExceptionPoisonsInsteadOfTrapping() {
        val throwing = ContinuousGesture.Scheduler { _, _ -> throw RuntimeException("boom") }
        val g = ContinuousGesture(fake.dispatch, throwing)
        assertFalse(g.down(1, 0f, 0f))
        assertEquals(State.FAILED, g.currentState)
        assertEquals(0, fake.segments.size)
    }

    @Test fun missingCallbackTimesOutAndPoisons() {
        assertTrue(gesture.down(1, 10f, 20f)) // callback nunca vem
        scheduler.advanceBy(ContinuousGesture.WATCHDOG_MS) // watchdog só trava release
        assertEquals(State.PENDING_DOWN, gesture.currentState)
        scheduler.advanceBy(
            ContinuousGesture.CALLBACK_TIMEOUT_MS - ContinuousGesture.WATCHDOG_MS)
        assertEquals(State.FAILED, gesture.currentState)
        fake.complete() // callback tardio é ignorado
        assertEquals(State.FAILED, gesture.currentState)
        assertFalse(gesture.down(2, 0f, 0f))
    }

    @Test fun duplicateCallbackIgnored() {
        var callback: ((Boolean) -> Unit)? = null
        val g = ContinuousGesture({ _, cb -> callback = cb }, scheduler)
        assertTrue(g.down(1, 0f, 0f))
        callback!!(true); callback!!(false)
        assertEquals(State.ACTIVE, g.currentState)
    }
}
