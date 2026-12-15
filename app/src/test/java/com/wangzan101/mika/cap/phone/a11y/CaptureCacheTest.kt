package com.wangzan101.mika.cap.phone.a11y

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Build 79: a captura checada do passo só serve de novo se nada mexeu — tela, geração, eventos, idade. */
class CaptureCacheTest {
    private fun stamp(
        displayId: Int = 7, generation: Long = 3, eventSeq: Long = 10, atMs: Long = 1_000,
    ) = CaptureCache.Stamp(displayId, generation, hash = 42L, eventSeq = eventSeq, atMs = atMs, frameAtNs = null)

    @Test fun sameScreenSameGenerationNoEventsReuses() {
        val cache = CaptureCache().apply { store(stamp()) }
        assertNotNull(cache.reusable(displayId = 7, generation = 3, eventSeq = 10, nowMs = 1_200))
    }

    @Test fun anyEventInvalidates() {
        val cache = CaptureCache().apply { store(stamp()) }
        assertNull(cache.reusable(displayId = 7, generation = 3, eventSeq = 11, nowMs = 1_200))
    }

    @Test fun windowGenerationChangeInvalidates() {
        val cache = CaptureCache().apply { store(stamp()) }
        assertNull(cache.reusable(displayId = 7, generation = 4, eventSeq = 10, nowMs = 1_200))
    }

    @Test fun otherDisplayNeverReuses() {
        val cache = CaptureCache().apply { store(stamp()) }
        assertNull(cache.reusable(displayId = 8, generation = 3, eventSeq = 10, nowMs = 1_200))
    }

    @Test fun oldCaptureExpires() {
        val cache = CaptureCache().apply { store(stamp()) }
        assertNull(cache.reusable(7, 3, 10, nowMs = 1_000 + CaptureCache.TTL_MS + 1))
        assertNotNull(cache.reusable(7, 3, 10, nowMs = 1_000 + CaptureCache.TTL_MS))
    }

    @Test fun clearDropsTheStamp() {
        val cache = CaptureCache().apply { store(stamp()) }
        cache.clear()
        assertNull(cache.reusable(7, 3, 10, nowMs = 1_100))
        assertEquals(null, cache.current())
    }
}
