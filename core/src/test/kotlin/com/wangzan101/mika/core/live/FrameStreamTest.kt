package com.wangzan101.mika.core.live

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FrameStreamTest {

    private class FakeClock(var now: Long = 0L) {
        val clock: () -> Long = { now }
    }

    private fun stream(clock: FakeClock, ttlMs: Long = 100) =
        FrameStream<String>(clock.clock, ttlMs, width = 640, height = 480)

    @Test
    fun seqIsStrictlyMonotonicFromOne() {
        val clock = FakeClock()
        val s = stream(clock)
        val seqs = (1..5).map { s.offer("f$it", 640, 480)!!.seq }
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), seqs)
        assertEquals(5L, s.lastSeq)
    }

    @Test
    fun stampComesFromInjectedClockAndNeverRewinds() {
        val clock = FakeClock(now = 1_000)
        val s = stream(clock)
        assertEquals(1_000L, s.offer("a", 640, 480)!!.stampMs)
        clock.now = 250 // clock jumps backwards: stamp clamps, never decreases
        assertEquals(1_000L, s.offer("b", 640, 480)!!.stampMs)
        clock.now = 1_500
        assertEquals(1_500L, s.offer("c", 640, 480)!!.stampMs)
    }

    @Test
    fun latestWinsQueueOfOne() {
        val clock = FakeClock()
        val s = stream(clock)
        s.offer("old", 640, 480)
        s.offer("new", 640, 480)
        assertEquals("new", s.poll()!!.payload)
        assertNull(s.poll())
        assertEquals(1L, s.droppedCount) // the replaced frame
        assertEquals(1L, s.deliveredCount)
    }

    @Test
    fun staleFrameIsDroppedAfterTtlBoundaryIsFresh() {
        val clock = FakeClock(now = 0)
        val s = stream(clock, ttlMs = 100)
        s.offer("a", 640, 480)
        clock.now = 100 // age == ttl: still fresh
        assertEquals("a", s.peek()!!.payload)
        clock.now = 101 // age > ttl: stale
        assertNull(s.poll())
        assertEquals(1L, s.droppedCount)
        assertEquals(0L, s.deliveredCount)
        assertNull(s.poll()) // already gone, not double-counted
        assertEquals(1L, s.droppedCount)
    }

    @Test
    fun peekDoesNotConsume() {
        val clock = FakeClock()
        val s = stream(clock)
        s.offer("a", 640, 480)
        assertEquals("a", s.peek()!!.payload)
        assertTrue(s.hasPending)
        assertEquals("a", s.poll()!!.payload)
        assertNull(s.peek())
    }

    @Test
    fun resizeInvalidatesPendingAndRejectsOldSize() {
        val clock = FakeClock()
        val s = stream(clock)
        s.offer("before", 640, 480)
        s.resize(320, 240)
        assertNull(s.poll()) // pending was captured at the old size
        assertEquals(1L, s.droppedCount)
        // Late frame at the old size: dropped on arrival, consumes no seq.
        assertNull(s.offer("late", 640, 480))
        assertEquals(2L, s.droppedCount)
        assertEquals(1L, s.lastSeq)
        val accepted = s.offer("after", 320, 240)
        assertNotNull(accepted)
        assertEquals(2L, accepted!!.seq)
        assertEquals("after", s.poll()!!.payload)
    }

    @Test
    fun resizeToSameSizeKeepsPending() {
        val clock = FakeClock()
        val s = stream(clock)
        s.offer("a", 640, 480)
        s.resize(640, 480)
        assertEquals("a", s.poll()!!.payload)
        assertEquals(0L, s.droppedCount)
    }

    @Test
    fun clearDropsPendingOnce() {
        val clock = FakeClock()
        val s = stream(clock)
        s.clear() // nothing pending: no count
        s.offer("a", 640, 480)
        s.clear()
        assertNull(s.poll())
        assertEquals(1L, s.droppedCount)
    }

    @Test
    fun invalidArgumentsRejected() {
        val clock = FakeClock()
        try {
            FrameStream<String>(clock.clock, ttlMs = -1, width = 640, height = 480)
            fail("negative ttl accepted")
        } catch (expected: IllegalArgumentException) {
        }
        try {
            FrameStream<String>(clock.clock, ttlMs = 0, width = 0, height = 480)
            fail("zero width accepted")
        } catch (expected: IllegalArgumentException) {
        }
        val s = stream(clock)
        try {
            s.resize(640, -1)
            fail("negative height accepted")
        } catch (expected: IllegalArgumentException) {
        }
    }

    @Test
    fun concurrentOffersAndPollsKeepInvariants() {
        val tick = AtomicLong(0)
        val s = FrameStream<Int>({ tick.incrementAndGet() }, ttlMs = Long.MAX_VALUE / 2, 640, 480)
        val producers = 4
        val perProducer = 2_500
        val total = producers * perProducer
        val deliveredSeqs = ConcurrentLinkedQueue<Long>()
        val pool = Executors.newFixedThreadPool(producers + 2)
        val start = CountDownLatch(1)
        val done = CountDownLatch(producers)
        repeat(producers) { p ->
            pool.execute {
                start.await()
                repeat(perProducer) { s.offer(p, 640, 480) }
                done.countDown()
            }
        }
        repeat(2) {
            pool.execute {
                start.await()
                while (done.count > 0 || s.hasPending) {
                    s.poll()?.let { deliveredSeqs.add(it.seq) }
                }
            }
        }
        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS))

        // Every offered frame was either delivered or dropped exactly once
        // (a frame still pending at the end counts as neither, so drain it first).
        s.poll()?.let { deliveredSeqs.add(it.seq) }
        assertEquals(total.toLong(), s.lastSeq)
        assertEquals(total.toLong(), s.deliveredCount + s.droppedCount)
        assertEquals(s.deliveredCount, deliveredSeqs.size.toLong())
        assertEquals("duplicate seq delivered", deliveredSeqs.size, deliveredSeqs.toSet().size)
        assertTrue(deliveredSeqs.all { it in 1..total.toLong() })
    }
}
