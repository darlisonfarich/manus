package com.wangzan101.mika.cap.phone.display

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LazyDisplayTest {
    private class Screen

    @Test fun notCreatedUntilAsked() {
        var made = 0
        val d = LazyDisplay(720, 1600) { made++; Screen() }
        assertNull(d.current)
        assertEquals(0, made)
        assertEquals(720, d.width)
        assertEquals(1600, d.height)
    }

    @Test fun createdOnceOnFirstGet() = runTest {
        var made = 0
        val d = LazyDisplay(720, 1600) { made++; delay(10); Screen() }
        val got = (1..5).map { async { d.get() } }.awaitAll()
        assertEquals(1, made)
        assertTrue(got.all { it === got[0] })
        assertSame(got[0], d.current)
        assertSame(got[0], d.get())
        assertEquals(1, made)
    }

    @Test fun failedCreationIsRetried() = runTest {
        var tries = 0
        val d = LazyDisplay(720, 1600) { if (++tries == 1) throw IllegalStateException("createDisplay failed"); Screen() }
        runCatching { d.get() }
        assertNull(d.current)
        d.get()
        assertEquals(2, tries)
    }

    // ---- build 57: a display that died is dropped and rebuilt ----

    private class Live(val id: Int, var cause: String? = null) { var released = false }

    @Test fun aDeadDisplayIsDroppedAndTheNextGetBuildsANewOne() = runTest {
        var made = 0
        val d = LazyDisplay(720, 1600, unhealthy = { it.cause }, dispose = { it.released = true }) { Live(++made) }
        val first = d.get()
        assertEquals(null, d.check())
        first.cause = "helper_gone"
        assertEquals("helper_gone", d.check())
        assertTrue(first.released)
        assertNull(d.current)
        val second = d.get()
        assertEquals(2, second.id)
        assertEquals(1, d.replaced)
        assertEquals("helper_gone", d.lastCause)
    }

    @Test fun getReplacesADeadDisplayEvenWithoutAnExplicitCheck() = runTest {
        var made = 0
        val d = LazyDisplay(720, 1600, unhealthy = { it.cause }, dispose = { it.released = true }) { Live(++made) }
        d.get().cause = "display_gone"
        assertEquals(2, d.get().id)
    }

    @Test fun aHealthyDisplayIsNeverReplaced() = runTest {
        var made = 0
        val d = LazyDisplay(720, 1600, unhealthy = { it.cause }, dispose = { it.released = true }) { Live(++made) }
        val first = d.get()
        repeat(5) { assertNull(d.check()); assertSame(first, d.get()) }
        assertEquals(1, made)
        assertEquals(0, d.replaced)
    }

    @Test fun checkWithNoDisplayYetDoesNothing() {
        val d = LazyDisplay(720, 1600, unhealthy = { _: Live -> "display_gone" }) { Live(1) }
        assertNull(d.check())
        assertEquals(0, d.replaced)
    }

    @Test fun aFailingDisposeStillDropsTheDisplay() = runTest {
        var made = 0
        val d = LazyDisplay(720, 1600, unhealthy = { it.cause }, dispose = { error("release failed") }) { Live(++made) }
        d.get().cause = "display_not_owned"
        assertEquals("display_not_owned", d.check())
        assertNull(d.current)
        assertEquals(2, d.get().id)
    }
}
