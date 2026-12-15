package com.darlisonfarich.gadgetlink

import com.darlisonfarich.gadgetlink.noise.ResetCode
import com.darlisonfarich.gadgetlink.noise.StreamSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fiação da delegação (build 78): stream real do contrato, deadline/cancel com reset, resposta transmitida. */
class DelegationClientTest {
    private class FakeTransport : DelegationClient.Transport {
        val bodies = mutableListOf<String>()
        val resets = mutableListOf<Long>()
        var sink: StreamSink? = null
        var nextId = 41L
        var openFails = false
        override fun open(body: ByteArray, sink: StreamSink): Long? {
            if (openFails) return null
            bodies += body.toString(Charsets.UTF_8)
            this.sink = sink
            return nextId++
        }
        override fun reset(streamId: Long) { resets += streamId }
        fun body(text: String, end: Boolean = false) = sink!!.onBody(text.toByteArray(Charsets.UTF_8), end)
    }

    private class FakeScheduler : DelegationClient.Scheduler {
        var pending: (() -> Unit)? = null
        var cancelled = false
        override fun schedule(delayMs: Long, task: () -> Unit): DelegationClient.Cancellable {
            pending = task
            cancelled = false
            return DelegationClient.Cancellable { cancelled = true; pending = null }
        }
        fun fire() { val t = pending; pending = null; t?.invoke() }
    }

    private val transport = FakeTransport()
    private val scheduler = FakeScheduler()
    private var linkUp = true
    private val updates = mutableListOf<Delegation.Task>()
    private val client = DelegationClient(
        transport = { if (linkUp) transport else null },
        deviceId = { "homelink-a3029f" },
        scheduler = scheduler,
        deadlineMs = 60_000,
        newTaskId = { "t-78" },
        onUpdate = { updates += it },
    )

    @Test fun objetivoLivreSobeERespostaFecha() {
        val sent = client.start("abre a calculadora e soma 7+8")
        assertEquals(Delegation.State.SENT, sent.state)
        assertEquals(1, transport.bodies.size)
        assertTrue(transport.bodies[0].contains("[delegacao-manus v1]"))
        assertTrue(transport.bodies[0].contains("manus-delegacao-t-78"))
        transport.body("{\"type\":\"progress\",\"text\":\"abrindo\"}\n")
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        transport.body("{\"type\":\"final\",\"text\":\"15\"}\n", end = true)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
        assertEquals("15", client.current()!!.answer)
    }

    @Test fun objetivoDePortaoNaoAbreStream() {
        val t = client.start("paga o boleto da luz")
        assertEquals(Delegation.State.WAITING_OWNER, t.state)
        assertEquals(Delegation.Gate.PAYMENT, t.gate)
        assertTrue(transport.bodies.isEmpty())
        assertFalse(client.answer("pode pagar"))
        assertTrue(transport.bodies.isEmpty())
    }

    @Test fun perguntaSemPortaoRespostaTransmitidaNaMesmaSideChat() {
        client.start("abre a calculadora")
        transport.body("{\"type\":\"question\",\"text\":\"qual aba?\"}\n", end = true)
        assertEquals(Delegation.State.WAITING_OWNER, client.current()!!.state)
        assertTrue(client.answer("a segunda"))
        assertEquals(2, transport.bodies.size)
        assertTrue(transport.bodies[1].contains("a segunda"))
        assertTrue(transport.bodies[1].contains("manus-delegacao-t-78"))
        transport.body("{\"type\":\"final\",\"text\":\"pronto\"}\n", end = true)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
    }

    @Test fun textoPuroAcumulaEViraRespostaNoFim() {
        client.start("quanto é 7+8?")
        transport.body("Somando aqui.\n", end = false)
        transport.body("15", end = true)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
        assertTrue(client.current()!!.answer!!.contains("15"))
    }

    @Test fun streamSemRespostaEhFalhaNomeada() {
        client.start("abre a calculadora")
        transport.body("", end = true)
        assertEquals(Delegation.State.FAILED, client.current()!!.state)
        assertTrue(client.current()!!.error!!.contains("sem resposta"))
    }

    @Test fun deadlineResetaStreamEFechaHonesto() {
        client.start("abre a calculadora")
        scheduler.fire()
        assertEquals(listOf(41L), transport.resets)
        assertEquals(Delegation.State.FAILED, client.current()!!.state)
        assertTrue(client.current()!!.error!!.contains("tempo esgotado"))
        // Retomada pela mesma side chat: mesmo taskId, corpo novo.
        val again = client.retry()!!
        assertEquals("t-78", again.taskId)
        assertEquals(Delegation.State.SENT, again.state)
        assertEquals(2, transport.bodies.size)
    }

    @Test fun cancelarResetaStream() {
        client.start("abre a calculadora")
        val t = client.cancel()!!
        assertEquals(Delegation.State.CANCELLED, t.state)
        assertEquals(listOf(41L), transport.resets)
        // Evento atrasado não ressuscita.
        transport.body("{\"type\":\"final\",\"text\":\"tarde\"}\n", end = true)
        assertEquals(Delegation.State.CANCELLED, client.current()!!.state)
    }

    @Test fun linkCaiuNoMeioFechaHonesto() {
        client.start("abre a calculadora")
        transport.sink!!.onReset(ResetCode.CANCELLED, "gone")
        assertEquals(Delegation.State.FAILED, client.current()!!.state)
        assertTrue(client.current()!!.error!!.contains("link caiu"))
    }

    @Test fun semLinkNaoFingeEnvio() {
        linkUp = false
        val t = client.start("abre a calculadora")
        assertEquals(Delegation.State.FAILED, t.state)
        assertTrue(t.error!!.contains("não registrado"))
        assertTrue(transport.bodies.isEmpty())
    }

    @Test fun httpRecusadoEhFalhaNomeada() {
        client.start("abre a calculadora")
        transport.sink!!.onResponse(403, ByteArray(0), true)
        assertEquals(Delegation.State.FAILED, client.current()!!.state)
        assertTrue(client.current()!!.error!!.contains("403"))
    }
}
