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

    // ---- build 80: seq síncrono, TOCTOU no store, prova no ponto de escrita, clear pós-ação ----
    // A prova da 79 era vacuosa em composição: seq assíncrono (coletor IO + DROP_OLDEST +
    // notificationTimeout) servia tela pré-mudança dentro do TTL, e o store carimbava seq novo
    // em árvore velha. Estes testes simulam as sequências na bancada (política pura).

    @Test fun syncSeqCountsInCallbackBeforeAnyCollectorRuns() {
        // Máscaras falsas: hover=1 ignorado, notificação=64 excluída, conteúdo=2048 conta.
        val counter = SyncEventCounter(ignoredMask = 1, excludedType = 64)
        val seqAtCapture = counter.get()
        // A tela muda; o callback conta na hora — nenhum coletor drenou, nenhum tryEmit houve,
        // e app negado nem entra na conta (o contador não conhece pacote: conta antes do retorno).
        assertTrue(counter.onEvent(2048))
        // Mesmo com o coletor atrasado pra sempre, o seq já andou: carimbo velho não serve.
        val cache = CaptureCache().apply {
            store(stamp(eventSeq = seqAtCapture), watcherConfirmed = true)
        }
        assertNull(cache.reusable(7, 3, counter.get(), nowMs = 1_200, watcherConfirmed = true))
    }

    @Test fun syncSeqIgnoresHoverAndNotificationOnly() {
        val counter = SyncEventCounter(ignoredMask = 1 or 2, excludedType = 64)
        assertFalse(counter.onEvent(1)) // hover
        assertFalse(counter.onEvent(64)) // notificação não é conteúdo da tela
        assertEquals(0L, counter.get())
        assertTrue(counter.onEvent(32)) // janela mudou
        assertTrue(counter.onEvent(2048)) // conteúdo mudou
        assertEquals(2L, counter.get())
    }

    @Test fun storeCheckedStampsBeforeValuesWhenNothingMoved() {
        val cache = CaptureCache()
        val stored = cache.storeChecked(
            displayBefore = 7, displayAfter = 7,
            generationBefore = 3, generationAfter = 3,
            hash = 42L, seqBefore = 10, seqAfter = 10,
            atMs = 1_000, frameAtNs = null, watcherConfirmed = true,
        )
        assertNotNull(stored)
        assertEquals(10L, stored!!.eventSeq)
        assertEquals(3L, stored.generation)
        assertNotNull(cache.reusable(7, 3, 10, nowMs = 1_200, watcherConfirmed = true))
    }

    @Test fun storeCheckedRefusesEventDuringReadToctou() {
        // Sequência do furo: lê árvore velha (seq 10), evento cai durante a leitura (seq 11),
        // store antigo carimbava 11 na árvore velha e ela servia como fresca pelo TTL.
        val cache = CaptureCache()
        val stored = cache.storeChecked(
            displayBefore = 7, displayAfter = 7,
            generationBefore = 3, generationAfter = 3,
            hash = 42L, seqBefore = 10, seqAfter = 11,
            atMs = 1_000, frameAtNs = null, watcherConfirmed = true,
        )
        assertNull(stored)
        assertEquals(null, cache.current())
        assertNull(cache.reusable(7, 3, 11, nowMs = 1_100, watcherConfirmed = true))
    }

    @Test fun storeCheckedRefusesWindowOrDisplayChangeDuringRead() {
        val cache = CaptureCache()
        assertNull(cache.storeChecked(7, 7, 3, 4, 42L, 10, 10, 1_000, null, watcherConfirmed = true))
        assertNull(cache.storeChecked(7, 8, 3, 3, 42L, 10, 10, 1_000, null, watcherConfirmed = true))
        assertEquals(null, cache.current())
    }

    @Test fun writeProofCatchesSilentChangeWithinTtl() {
        // Composição stale: captura baseou o passo, tela mudou sem evento (ou coletor atrasado),
        // seq/generation/TTL todos "ok" — só o hash fresco no ponto de escrita pega.
        val cache = cacheWithStamp() // hash 42
        val proof = cache.proofStamp(displayId = 7, nowMs = 1_200)
        assertNotNull(proof)
        assertEquals(CaptureCache.WriteVerdict.Stale, CaptureCache.writeVerdict(proof, freshHash = 43L))
        assertEquals(CaptureCache.WriteVerdict.Match, CaptureCache.writeVerdict(proof, freshHash = 42L))
    }

    @Test fun writeProofSurvivesBenignEventWithSameContent() {
        // Evento andou o seq (carimbo não é mais reusável pra leitura), mas o conteúdo é o
        // mesmo: a prova compara hash, não seq — gesto segue, sem stale falso.
        val cache = cacheWithStamp()
        assertNull(cache.reusable(7, 3, eventSeq = 11, nowMs = 1_200, watcherConfirmed = true))
        val proof = cache.proofStamp(displayId = 7, nowMs = 1_200)
        assertEquals(CaptureCache.WriteVerdict.Match, CaptureCache.writeVerdict(proof, freshHash = 42L))
        assertEquals(CaptureCache.WriteVerdict.Stale, CaptureCache.writeVerdict(proof, freshHash = 99L))
    }

    @Test fun writeProofHasNoStampOutsideTtlOrOtherDisplay() {
        val cache = cacheWithStamp()
        // Fora do TTL o carimbo não é base deste passo: sem prova, gesto segue como antes
        // (toque por coordenada sem observação prévia não trava em stale eterno).
        assertNull(cache.proofStamp(7, nowMs = 1_000 + CaptureCache.TTL_MS + 1))
        assertNull(cache.proofStamp(8, nowMs = 1_200))
        assertEquals(
            CaptureCache.WriteVerdict.NoStamp,
            CaptureCache.writeVerdict(cache.proofStamp(7, nowMs = 9_999), freshHash = 43L),
        )
    }

    @Test fun clearAfterExecutedActionDropsProofAndReuse() {
        // verified limpa após QUALQUER ação executada (mudou ou não, falhou ou não): o passo
        // seguinte não reusa a captura pré-toque nem prova contra ela.
        val cache = cacheWithStamp()
        assertNotNull(cache.reusable(7, 3, 10, nowMs = 1_100, watcherConfirmed = true))
        cache.clear() // o clear do finally do verified / das primitivas de toque
        assertNull(cache.reusable(7, 3, 10, nowMs = 1_100, watcherConfirmed = true))
        assertNull(cache.proofStamp(7, nowMs = 1_100))
    }
}
