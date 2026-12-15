package com.wangzan101.mika.cap.phone.a11y

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 79: a captura checada do passo só serve de novo se nada mexeu — tela, geração, eventos, idade. */
class CaptureCacheTest {
    private fun stamp(
        displayId: Int = 7, generation: Long = 3, eventSeq: Long = 10, atMs: Long = 1_000,
    ) = CaptureCache.Stamp(displayId, generation, hash = 42L, eventSeq = eventSeq, atMs = atMs, frameAtNs = null)

    private fun cacheWithStamp() = CaptureCache().apply { store(stamp(), watcherConfirmed = true) }

    @Test fun sameScreenSameGenerationNoEventsReuses() {
        val cache = cacheWithStamp()
        assertNotNull(cache.reusable(displayId = 7, generation = 3, eventSeq = 10, nowMs = 1_200, watcherConfirmed = true))
    }

    @Test fun anyEventInvalidates() {
        val cache = cacheWithStamp()
        assertNull(cache.reusable(displayId = 7, generation = 3, eventSeq = 11, nowMs = 1_200, watcherConfirmed = true))
    }

    @Test fun windowGenerationChangeInvalidates() {
        val cache = cacheWithStamp()
        assertNull(cache.reusable(displayId = 7, generation = 4, eventSeq = 10, nowMs = 1_200, watcherConfirmed = true))
    }

    @Test fun otherDisplayNeverReuses() {
        val cache = cacheWithStamp()
        assertNull(cache.reusable(displayId = 8, generation = 3, eventSeq = 10, nowMs = 1_200, watcherConfirmed = true))
    }

    @Test fun oldCaptureExpires() {
        val cache = cacheWithStamp()
        assertNull(cache.reusable(7, 3, 10, nowMs = 1_000 + CaptureCache.TTL_MS + 1, watcherConfirmed = true))
        assertNotNull(cache.reusable(7, 3, 10, nowMs = 1_000 + CaptureCache.TTL_MS, watcherConfirmed = true))
    }

    @Test fun clearDropsTheStamp() {
        val cache = cacheWithStamp()
        cache.clear()
        assertNull(cache.reusable(7, 3, 10, nowMs = 1_100, watcherConfirmed = true))
        assertEquals(null, cache.current())
    }

    // ---- vigia confirmada (furo do crítico, build 79) --------------------------
    // A vigia nascia assíncrona e o carimbo entrava antes da assinatura: mudança sem troca de
    // janela no vão não gerava evento e a captura velha servia como nova. Sem confirmação,
    // nem guarda nem reusa — na primeira assinatura e na religada pós-idle, igual.

    @Test fun stampStoredBeforeWatcherConfirmedNeverServes() {
        val cache = CaptureCache()
        assertFalse(cache.store(stamp(), watcherConfirmed = false))
        // Nem depois que a vigia confirma: o carimbo do vão não entrou.
        assertNull(cache.reusable(7, 3, 10, nowMs = 1_200, watcherConfirmed = true))
        assertEquals(null, cache.current())
    }

    @Test fun stampDoesNotServeWhileWatcherUnconfirmed() {
        val cache = cacheWithStamp()
        // Vão sem assinatura (religada pós-idle, troca de tela): evento perdido não anda o
        // contador, então o mesmo eventSeq não prova nada sem a vigia confirmada.
        assertNull(cache.reusable(7, 3, 10, nowMs = 1_200, watcherConfirmed = false))
        assertNotNull(cache.reusable(7, 3, 10, nowMs = 1_200, watcherConfirmed = true))
    }

    @Test fun watcherGateOpensOnlyOnConfirmOfCurrentToken() {
        val gate = WatcherGate()
        assertFalse(gate.confirmedFor(7))
        val token = gate.begin()
        assertFalse(gate.confirmedFor(7)) // assinando ainda: portão fechado
        assertTrue(gate.confirm(token, 7))
        assertTrue(gate.confirmedFor(7))
        assertFalse(gate.confirmedFor(8)) // outra tela não herda a confirmação
    }

    @Test fun watcherGateRelightAfterIdleNeedsNewConfirm() {
        val gate = WatcherGate()
        val first = gate.begin()
        assertTrue(gate.confirm(first, 7))
        assertTrue(gate.end(first)) // idle desligou
        assertFalse(gate.confirmedFor(7))
        val relit = gate.begin() // religada: fechado até a nova assinatura confirmar
        assertFalse(gate.confirmedFor(7))
        assertTrue(gate.confirm(relit, 7))
        assertTrue(gate.confirmedFor(7))
    }

    @Test fun staleWatcherTokenNeitherConfirmsNorClosesTheNewOne() {
        val gate = WatcherGate()
        val old = gate.begin()
        val current = gate.begin() // troca de tela substituiu a vigia
        assertFalse(gate.confirm(old, 7)) // confirmação atrasada da antiga não abre
        assertFalse(gate.confirmedFor(7))
        assertTrue(gate.confirm(current, 9))
        assertFalse(gate.end(old)) // morte atrasada da antiga não fecha a nova
        assertTrue(gate.confirmedFor(9))
    }
}
