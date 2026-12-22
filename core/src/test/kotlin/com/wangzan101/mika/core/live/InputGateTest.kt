package com.wangzan101.mika.core.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Portão anti-frame-velho: token só despacha na geração em que foi observado e com frame dela; cancelar sempre passa. */
class InputGateTest {
    private val bounds = InputGate.Bounds(100, 200, 300, 400)

    /** Portão aberto, alvo observado e frame aceito: pronto para despachar. */
    private fun ready(cancels: MutableList<String> = mutableListOf()): Pair<InputGate, InputGate.ObservationToken> {
        val gate = InputGate { cancels += "cancel" }
        gate.begin()
        val token = gate.observe("btn-ok", bounds)!!
        assertTrue(gate.acceptFrame(epoch = 1, width = 1080, height = 2400))
        return gate to token
    }

    @Test fun closedGateRefusesEverythingExceptCancel() {
        var cancels = 0
        val gate = InputGate { cancels++ }
        assertEquals(InputGate.CLOSED, gate.generation)
        assertFalse(gate.isOpen)
        assertNull(gate.observe("btn-ok", bounds))
        assertNull(gate.currentToken())
        assertFalse(gate.acceptFrame(epoch = 1, width = 1080, height = 2400))
        var dispatched = false
        assertFalse(gate.dispatch(null) { dispatched = true })
        assertFalse(dispatched)
        // cancelar passa mesmo fechado
        var cancelled = false
        gate.cancel { cancelled = true }
        assertTrue(cancelled)
        assertEquals(1, cancels)
    }

    @Test fun dispatchPassesWithCurrentTokenAndFrameOfSameGeneration() {
        val (gate, token) = ready()
        assertTrue(gate.isOpen)
        assertTrue(gate.isCurrent(token))
        assertEquals(token, gate.currentToken())
        assertTrue(gate.canDispatch(token))
        var dispatched = false
        assertTrue(gate.dispatch(token) { dispatched = true })
        assertTrue(dispatched)
    }

    @Test fun dispatchWithoutFrameIsRefused() {
        val gate = InputGate()
        gate.begin()
        val token = gate.observe("btn-ok", bounds)!!
        assertFalse(gate.canDispatch(token))
        var dispatched = false
        assertFalse(gate.dispatch(token) { dispatched = true })
        assertFalse(dispatched)
        // frame aceito depois da observação, na mesma geração, libera
        assertTrue(gate.acceptFrame(epoch = 1, width = 1080, height = 2400))
        assertTrue(gate.dispatch(token) {})
    }

    @Test fun observingSameTargetAndBoundsDoesNotInvalidate() {
        val (gate, token) = ready()
        val again = gate.observe("btn-ok", bounds)
        assertEquals(token, again)
        assertEquals(token.generation, gate.generation)
        assertTrue(gate.canDispatch(token))
    }

    @Test fun observingMovedOrDifferentTargetInvalidatesOldTokenAndFrame() {
        val (gate, token) = ready()
        val moved = gate.observe("btn-ok", InputGate.Bounds(100, 500, 300, 700))!!
        assertTrue(moved.generation > token.generation)
        assertFalse(gate.isCurrent(token))
        assertFalse(gate.canDispatch(token))
        // nem o token novo despacha: o frame era de antes da mudança
        assertNull(gate.frame)
        assertFalse(gate.canDispatch(moved))
        assertTrue(gate.acceptFrame(epoch = 2, width = 1080, height = 2400))
        assertTrue(gate.canDispatch(moved))
        assertFalse(gate.canDispatch(token))

        val other = gate.observe("btn-cancel", InputGate.Bounds(100, 500, 300, 700))!!
        assertTrue(other.generation > moved.generation)
        assertFalse(gate.canDispatch(moved))
    }

    @Test fun physicalTouchInvalidatesAndCancelsGesture() {
        val cancels = mutableListOf<String>()
        val (gate, token) = ready(cancels)
        gate.interruptInput()
        assertEquals(listOf("cancel"), cancels)
        assertTrue(gate.isOpen)
        assertTrue(gate.generation > token.generation)
        assertNull(gate.currentToken())
        assertNull(gate.frame)
        assertFalse(gate.canDispatch(token))
        // observar de novo + frame novo volta a despachar, já noutra geração
        val fresh = gate.observe("btn-ok", bounds)!!
        assertFalse(gate.canDispatch(fresh))
        assertTrue(gate.acceptFrame(epoch = 2, width = 1080, height = 2400))
        assertTrue(gate.dispatch(fresh) {})
        assertFalse(gate.dispatch(token) {})
    }

    @Test fun physicalTouchOnClosedGateStillCancels() {
        var cancels = 0
        val gate = InputGate { cancels++ }
        gate.interruptInput()
        assertEquals(1, cancels)
        assertEquals(InputGate.CLOSED, gate.generation)
    }

    @Test fun resizeZeroesFrameAndInvalidatesButSameSizeIsNoOp() {
        val (gate, token) = ready()
        gate.resize(1080, 2400)
        assertTrue(gate.canDispatch(token))

        gate.resize(2400, 1080)
        assertNull(gate.frame)
        assertNull(gate.currentToken())
        assertFalse(gate.canDispatch(token))
        // tamanho inválido não mexe em nada
        val fresh = gate.observe("btn-ok", bounds)!!
        gate.resize(0, 1080)
        assertEquals(fresh, gate.currentToken())
        assertTrue(gate.acceptFrame(epoch = 2, width = 2400, height = 1080))
        assertTrue(gate.canDispatch(fresh))
    }

    @Test fun staleOrRepeatedEpochFrameIsRefused() {
        val (gate, token) = ready()
        assertFalse(gate.acceptFrame(epoch = 1, width = 1080, height = 2400))
        assertFalse(gate.acceptFrame(epoch = 0, width = 1080, height = 2400))
        assertEquals(1L, gate.frame!!.epoch)
        assertTrue(gate.canDispatch(token))
        assertTrue(gate.acceptFrame(epoch = 5, width = 1080, height = 2400))
        assertFalse(gate.acceptFrame(epoch = 3, width = 1080, height = 2400))
        assertEquals(5L, gate.frame!!.epoch)
        // tamanho inválido não aceita nem consome o epoch
        assertFalse(gate.acceptFrame(epoch = 6, width = 0, height = 2400))
        assertTrue(gate.acceptFrame(epoch = 6, width = 1080, height = 2400))
    }

    @Test fun frameWithNewSizeCountsAsResizeAndInvalidates() {
        val (gate, token) = ready()
        assertTrue(gate.acceptFrame(epoch = 2, width = 2400, height = 1080))
        assertFalse(gate.isCurrent(token))
        assertNull(gate.currentToken())
        // frame aceito antes de observar de novo NÃO libera: precisa frame depois
        val fresh = gate.observe("btn-ok", bounds)!!
        assertFalse(gate.canDispatch(fresh))
        assertTrue(gate.acceptFrame(epoch = 3, width = 2400, height = 1080))
        assertTrue(gate.canDispatch(fresh))
        assertFalse(gate.canDispatch(token))
    }

    @Test fun cancelAlwaysPassesEvenWithStaleTokenOrAfterEnd() {
        val cancels = mutableListOf<String>()
        val (gate, token) = ready(cancels)
        gate.interruptInput()
        var ran = 0
        gate.cancel { ran++ }
        gate.end()
        gate.cancel { ran++ }
        assertEquals(2, ran)
        // interrupt + end + 2 cancels
        assertEquals(4, cancels.size)
        assertFalse(gate.canDispatch(token))
    }

    @Test fun endClosesAndReopenNeverReusesGeneration() {
        val cancels = mutableListOf<String>()
        val (gate, token) = ready(cancels)
        gate.end()
        assertEquals(InputGate.CLOSED, gate.generation)
        assertFalse(gate.isOpen)
        assertNull(gate.frame)
        assertNull(gate.currentToken())
        assertEquals(listOf("cancel"), cancels)
        // end de novo é no-op, sem cancelar outra vez
        gate.end()
        assertEquals(1, cancels.size)

        val reopened = gate.begin()
        assertTrue(reopened.generation > token.generation)
        assertFalse(gate.isCurrent(token))
        // frame velho da sessão anterior não volta, nem com epoch repetido
        val fresh = gate.observe("btn-ok", bounds)!!
        assertFalse(gate.acceptFrame(epoch = 1, width = 1080, height = 2400))
        assertTrue(gate.acceptFrame(epoch = 2, width = 1080, height = 2400))
        assertTrue(gate.canDispatch(fresh))
        assertFalse(gate.dispatch(token) {})
    }

    @Test fun beginWhileOpenRestartsSessionAndInvalidates() {
        val (gate, token) = ready()
        val restarted = gate.begin()
        assertNotEquals(token.generation, restarted.generation)
        assertTrue(restarted.generation > token.generation)
        assertNull(gate.frame)
        assertNull(gate.currentToken())
        assertFalse(gate.canDispatch(token))
    }

    @Test fun generationsAreMonotonicAcrossInvalidations() {
        val gate = InputGate()
        val seen = mutableListOf<Long>()
        seen += gate.begin().generation
        gate.observe("a", bounds)
        seen += gate.observe("b", bounds)!!.generation
        gate.interruptInput()
        seen += gate.generation
        gate.observe("b", bounds)
        gate.resize(800, 600)
        seen += gate.generation
        gate.end()
        seen += gate.begin().generation
        // nunca volta nem repete (a observação igual à corrente é a única que repete, e não está aqui)
        assertEquals(seen.sorted(), seen)
        assertEquals(seen.distinct().size, seen.size)
        assertTrue(seen.all { it > InputGate.CLOSED })
    }

    @Test fun frameBeforeFirstObserveDoesNotReleaseDispatch() {
        val gate = InputGate()
        val initial = gate.begin()
        assertTrue(gate.acceptFrame(epoch = 1, width = 1080, height = 2400))
        assertFalse(gate.canDispatch(initial)) // token do begin não é observação
        val token = gate.observe("btn-ok", bounds)!!
        assertFalse(gate.canDispatch(token)) // frame era de antes de observar
        assertTrue(gate.acceptFrame(epoch = 2, width = 1080, height = 2400))
        assertTrue(gate.canDispatch(token))
        // token fabricado com a geração certa mas alvo diferente não passa
        assertFalse(gate.canDispatch(
            InputGate.ObservationToken(token.generation, "outro", bounds)))
    }

    @Test fun everyInvalidationCancelsGesture() {
        var cancels = 0
        val gate = InputGate { cancels++ }
        gate.begin()
        assertEquals(0, cancels) // abrir do fechado não invalida nada
        val token = gate.observe("btn-ok", bounds)!!
        gate.acceptFrame(epoch = 1, width = 1080, height = 2400)
        gate.observe("btn-ok", bounds) // mesmo alvo: sem invalidação
        assertEquals(0, cancels)
        gate.observe("btn-cancel", bounds) // alvo mudou
        assertEquals(1, cancels)
        gate.acceptFrame(epoch = 2, width = 1080, height = 2400)
        gate.resize(1080, 2400) // mesmo tamanho: no-op
        assertEquals(1, cancels)
        gate.resize(2400, 1080)
        assertEquals(2, cancels)
        gate.observe("btn-ok", bounds)
        gate.acceptFrame(epoch = 3, width = 1080, height = 2400) // tamanho novo
        assertEquals(3, cancels)
        gate.begin() // restart com portão aberto
        assertEquals(4, cancels)
        assertFalse(gate.canDispatch(token))
    }

    @Test fun nullTargetObservationIsStableUntilItChanges() {
        val gate = InputGate()
        gate.begin()
        val none = gate.observe(null, null)!!
        assertEquals(none, gate.observe(null, null))
        assertTrue(gate.acceptFrame(epoch = 1, width = 1080, height = 2400))
        assertTrue(gate.canDispatch(none))
        val found = gate.observe("btn-ok", bounds)!!
        assertTrue(found.generation > none.generation)
        assertFalse(gate.canDispatch(none))
    }
}
