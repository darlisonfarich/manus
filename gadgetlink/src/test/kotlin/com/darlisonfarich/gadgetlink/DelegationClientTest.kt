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
        var openThrows: Throwable? = null
        override fun open(body: ByteArray, sink: StreamSink): Long? {
            openThrows?.let { throw it }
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

    // -- Log com motivo: nenhum FAILED mudo (build 78: SENT/FAILED sem etapa) --

    @Test fun semLinkFechaComEtapa() {
        linkUp = false
        val t = client.start("abre a calculadora")
        assertEquals(Delegation.FailureStage.LINK_NAO_REGISTRADO, t.failureStage)
        assertTrue(DelegationLog.line(t).contains("etapa=link-nao-registrado"))
    }

    @Test fun deviceIdVazioFechaComEtapa() {
        val noDevice = DelegationClient(
            transport = { transport }, deviceId = { " " }, scheduler = scheduler,
            newTaskId = { "t-78" },
        )
        val t = noDevice.start("abre a calculadora")
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.DEVICE_ID, t.failureStage)
    }

    @Test fun excecaoAoAbrirNaoViraOMesmoFailedDaSessaoInativa() {
        transport.openThrows = IllegalArgumentException("request body too large for one frame")
        val thrown = client.start("abre a calculadora")
        assertEquals(Delegation.State.FAILED, thrown.state)
        assertEquals(Delegation.FailureStage.ABRIR_STREAM, thrown.failureStage)
        assertTrue(thrown.error!!, thrown.error!!.contains("IllegalArgumentException"))
        assertTrue(thrown.error!!, thrown.error!!.contains("request body too large"))

        transport.openThrows = null
        transport.openFails = true
        val refused = client.retry()!!
        assertEquals(Delegation.State.FAILED, refused.state)
        assertEquals(Delegation.FailureStage.ABRIR_STREAM, refused.failureStage)
        assertTrue(refused.error!!, refused.error!!.contains("open devolveu null"))
        assertFalse(refused.error!!.contains("IllegalArgumentException"))
    }

    @Test fun httpRecusadoGuardaCodigoEChavesSemOCorpo() {
        client.start("abre a calculadora")
        val body = """{"code":"chat_not_allowed","detail":"eco do objetivo do dono"}"""
        transport.sink!!.onResponse(403, body.toByteArray(Charsets.UTF_8), true)
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.RESPOSTA_HTTP, t.failureStage)
        assertTrue(t.error!!, t.error!!.contains("HTTP 403"))
        assertTrue(t.error!!, t.error!!.contains("codigo=chat_not_allowed"))
        assertFalse(t.error!!.contains("eco do objetivo"))
        assertFalse(DelegationLog.line(t).contains("eco do objetivo"))
    }

    @Test fun resetNomeiaCodigoEMotivoResumido() {
        client.start("abre a calculadora")
        transport.sink!!.onReset(ResetCode.REFUSED_STREAM, "chat stream refused")
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.RESET_DO_STREAM, t.failureStage)
        assertTrue(t.error!!, t.error!!.contains("reset REFUSED_STREAM"))
        assertTrue(t.error!!, t.error!!.contains("chat stream refused"))
        assertTrue(t.error!!, t.error!!.contains("link caiu"))
    }

    @Test fun streamVazioContaOQueChegouSemConteudo() {
        client.start("abre a calculadora")
        transport.sink!!.onResponse(200, ByteArray(0), false)
        transport.body("""{"type":"delta","content":"pedaço do dono"}""" + "\n")
        transport.body("", end = true)
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.STREAM_SEM_RESPOSTA, t.failureStage)
        assertTrue(t.error!!, t.error!!.contains("HTTP 200"))
        assertTrue(t.error!!, t.error!!.contains("bytes recebidos"))
        assertTrue(t.error!!, t.error!!.contains("1 linha(s) em formato desconhecido"))
        assertTrue(t.error!!, t.error!!.contains("type=delta"))
        assertFalse(t.error!!.contains("pedaço do dono"))
    }

    @Test fun eventoFailedDoShaunFechaComEtapa() {
        client.start("abre a calculadora")
        transport.body("""{"type":"failed","text":"não consegui abrir o app"}""" + "\n", end = true)
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.EVENTO_FAILED, t.failureStage)
        assertTrue(DelegationLog.line(t).contains("etapa=evento-failed-do-shaun"))
    }
}
