package com.darlisonfarich.gadgetlink

import com.darlisonfarich.gadgetlink.noise.Header
import com.darlisonfarich.gadgetlink.noise.ResetCode
import com.darlisonfarich.gadgetlink.noise.StreamSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * Fiação da delegação (build 79): subscribe antes do envio, ACK só vincula,
 * resposta desce pelos eventos reais do /chat/subscribe (fixtures no formato
 * do SDK: test_send_and_wait.py/test_muse_turn.py). 404 = side chat nova.
 */
class DelegationClientTest {
    private class Open(
        val path: String,
        val headers: List<Header>,
        val body: String,
        val sink: StreamSink,
        val id: Long,
    )

    private class FakeTransport : DelegationClient.Transport {
        val opens = mutableListOf<Open>()
        val resets = mutableListOf<Long>()
        var nextId = 41L
        var openNullFor: String? = null
        var openThrowsFor: Pair<String, Throwable>? = null

        /** Callback disparado SINCRONAMENTE dentro de open(), antes de retornar o id. */
        var syncHook: ((Open) -> Unit)? = null

        override fun open(path: String, headers: List<Header>, body: ByteArray, sink: StreamSink): Long? {
            openThrowsFor?.takeIf { it.first == path }?.let { throw it.second }
            if (openNullFor == path) return null
            val open = Open(path, headers, body.toString(Charsets.UTF_8), sink, nextId++)
            opens += open
            syncHook?.invoke(open)
            return open.id
        }

        override fun reset(streamId: Long) { resets += streamId }
        fun opensFor(path: String) = opens.filter { it.path == path }
        fun last(path: String) = opensFor(path).last()
    }

    private class FakeScheduler : DelegationClient.Scheduler {
        class Timer(val delayMs: Long, val task: () -> Unit) { var cancelled = false }
        val timers = mutableListOf<Timer>()
        override fun schedule(delayMs: Long, task: () -> Unit): DelegationClient.Cancellable {
            val timer = Timer(delayMs, task)
            timers += timer
            return DelegationClient.Cancellable { timer.cancelled = true }
        }
        fun pendingDelays() = timers.filter { !it.cancelled }.map { it.delayMs }
        fun fire(delayMs: Long) {
            val timer = timers.first { !it.cancelled && it.delayMs == delayMs }
            timer.cancelled = true
            timer.task()
        }
    }

    private val transport = FakeTransport()
    private val scheduler = FakeScheduler()
    private var linkUp = true
    private var device: String? = "homelink-a3029f"
    private val updates = mutableListOf<Delegation.Task>()
    private val client = DelegationClient(
        transport = { if (linkUp) transport else null },
        deviceId = { device },
        scheduler = scheduler,
        deadlineMs = 60_000,
        quietMs = 3_000,
        newTaskId = { "t-79" },
        onUpdate = { updates += it },
    )

    private val session = "manus-delegacao-t-79"

    private fun subHead(status: Int, body: String = "", end: Boolean = false, which: Int = -1) {
        val open = if (which < 0) transport.last(Delegation.SUBSCRIBE_PATH)
        else transport.opensFor(Delegation.SUBSCRIBE_PATH)[which]
        open.sink.onResponse(status, body.toByteArray(Charsets.UTF_8), end)
    }

    private fun subBody(text: String, end: Boolean = false) =
        transport.last(Delegation.SUBSCRIBE_PATH).sink.onBody(text.toByteArray(Charsets.UTF_8), end)

    private fun ack(
        status: Int = 200,
        body: String = """{"result":{"message_id":"u1","session_id":"$session","is_thread":true}}""",
        end: Boolean = true,
    ) = transport.last(Delegation.CHAT_PATH).sink
        .onResponse(status, body.toByteArray(Charsets.UTF_8), end)

    /** Evento no formato real do SDK: {type:event,event:…,payload:{session_id,…},seq}. */
    private fun ev(name: String, seq: Long? = null, payload: String): String {
        val seqPart = seq?.let { ""","seq":$it""" } ?: ""
        return """{"type":"event","event":"$name","payload":{"session_id":"$session",$payload}$seqPart}""" + "\n"
    }

    private fun note(userId: String = "u1", seq: Long? = null) =
        ev("message.user", seq, """"message_id":"$userId","role":"user","text":"abre a calculadora"""")

    private fun answerEvents(text: String = "15"): String =
        note() +
            ev("agent.status", payload = """"activity_code":"thinking"""") +
            ev("delta.message_start", payload = """"message_id":"r1"""") +
            ev("delta.text_append", payload = """"message_id":"r1","parent_message_id":"r1","text":"$text"""") +
            ev("delta.message_done", payload = """"message_id":"r1","display_text":"$text"""")

    /** start + subscribe 404 (chat nova) + ACK + subscribe reaberto 200: pronto pra eventos. */
    private fun startFresh(goal: String = "abre a calculadora e soma 7+8"): Delegation.Task {
        val sent = client.start(goal)
        assertEquals(Delegation.State.SENT, sent.state)
        subHead(404)
        ack()
        subHead(200)
        return client.current()!!
    }

    /** start + subscribe 200 (chat existe) + ACK: pronto pra eventos. */
    private fun startExisting(goal: String = "abre a calculadora e soma 7+8"): Delegation.Task {
        client.start(goal)
        subHead(200)
        ack()
        return client.current()!!
    }

    // ---- fluxo principal ----------------------------------------------------

    @Test fun sideChatNova404EnviaEReabreSubscribeAposAck() {
        val sent = client.start("abre a calculadora e soma 7+8")
        assertEquals(Delegation.State.SENT, sent.state)
        // Subscribe primeiro, nada enviado ainda.
        assertEquals(listOf(Delegation.SUBSCRIBE_PATH), transport.opens.map { it.path })
        assertTrue(transport.opens[0].body.contains(session))
        subHead(404)
        assertEquals(
            listOf(Delegation.SUBSCRIBE_PATH, Delegation.CHAT_PATH),
            transport.opens.map { it.path },
        )
        assertTrue(transport.last(Delegation.CHAT_PATH).body.contains("[delegacao-manus v1]"))
        assertTrue(transport.last(Delegation.CHAT_PATH).body.contains(session))
        ack()
        // Fim do stream do ACK NÃO fecha a tarefa: segue rodando e reabre o subscribe.
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        assertEquals(
            listOf(Delegation.SUBSCRIBE_PATH, Delegation.CHAT_PATH, Delegation.SUBSCRIBE_PATH),
            transport.opens.map { it.path },
        )
        subHead(200)
        subBody(answerEvents())
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        subBody(ev("task.status", payload = """"status":"completed","task_id":"task-1""""))
        // task.status de tarefa nunca vista rodando e sem vínculo = replay, não fecha.
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        assertTrue(scheduler.pendingDelays().contains(3_000L))
        scheduler.fire(3_000)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
        assertEquals("15", client.current()!!.answer)
    }

    @Test fun headersDoSubscribeEDoEnvioComoSdk() {
        client.start("abre a calculadora")
        val sub = transport.last(Delegation.SUBSCRIBE_PATH).headers.associate { it.key to it.value }
        assertEquals("application/json", sub["Content-Type"])
        assertEquals("application/x-ndjson", sub["Accept"])
        assertEquals("musegadget", sub["x-app-id"])
        UUID.fromString(sub["x-request-id"]) // uuid de verdade
        subHead(404)
        val chat = transport.last(Delegation.CHAT_PATH).headers.associate { it.key to it.value }
        assertEquals("application/json", chat["Content-Type"])
        assertEquals("musegadget", chat["x-app-id"])
        UUID.fromString(chat["x-request-id"])
        assertFalse(sub["x-request-id"] == chat["x-request-id"])
    }

    @Test fun chatExistenteSubscribeAntesDoEnvioEEventosPreAckSegurados() {
        client.start("quanto é 2+2?")
        assertEquals(1, transport.opens.size)
        subHead(200)
        assertEquals(2, transport.opens.size)
        // Eventos chegam antes do ACK: segurados, não perdidos nem aplicados.
        subBody(answerEvents("4"))
        assertEquals(Delegation.State.SENT, client.current()!!.state)
        ack(body = """{"message_id":"u1","session_id":"$session"}""") // ACK sem result também vale
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        assertEquals("4", client.current()!!.answer)
        subBody(ev("task.status", payload = """"status":"running","task_id":"task-1""""))
        subBody(ev("task.status", payload = """"status":"completed","task_id":"task-1""""))
        assertEquals(Delegation.State.DONE, client.current()!!.state)
        assertEquals("4", client.current()!!.answer)
    }

    @Test fun deltasAcumulamEMessageDoneSubstituiPeloTextoFinal() {
        startExisting()
        subBody(note())
        subBody(ev("delta.text_append", payload = """"message_id":"r1","parent_message_id":"r1","text":"Fo""""))
        subBody(ev("delta.text_append", payload = """"message_id":"r1","parent_message_id":"r1","text":"ur""""))
        assertEquals("Four", client.current()!!.answer)
        subBody(ev("delta.message_done", payload = """"message_id":"r1","display_text":"Four.""""))
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
        assertEquals("Four.", client.current()!!.answer)
    }

    @Test fun messageAssistantSemDeltaFechaEProgressoDoAgentStatus() {
        startExisting()
        subBody(note())
        subBody(ev("agent.status", payload = """"activity_code":"working","activity_text":"abrindo a calculadora""""))
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        assertEquals("abrindo a calculadora", client.current()!!.progress)
        subBody(ev("message.assistant", payload = """"message_id":"r1","parent_message_id":"u1","display_text":"pronto""""))
        subBody(ev("task.status", payload = """"status":"completed","parent_message_id":"u1""""))
        assertEquals(Delegation.State.DONE, client.current()!!.state)
        assertEquals("pronto", client.current()!!.answer)
    }

    @Test fun displayTextReadyFalseAindaNaoEhFinal() {
        startExisting()
        subBody(note())
        subBody(ev("agent.status", payload = """"activity_code":"working""""))
        subBody(
            ev(
                "message.assistant",
                payload = """"message_id":"r1","display_text":"","display_text_ready":false""",
            ),
        )
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        assertFalse(scheduler.pendingDelays().contains(3_000L))
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        subBody(
            ev(
                "message.assistant",
                payload = """"message_id":"r1","display_text":"Done.","display_text_ready":true""",
            ),
        )
        scheduler.fire(3_000)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
        assertEquals("Done.", client.current()!!.answer)
    }

    @Test fun taskStatusFalhaFechaComEtapaEMotivoSanitizado() {
        startExisting()
        subBody(note())
        subBody(ev("task.status", payload = """"status":"running","task_id":"task-1""""))
        subBody(
            ev(
                "task.status",
                payload = """"status":"failed","task_id":"task-1","error":"token=abc123 quebrou"""",
            ),
        )
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.EVENTO_FAILED, t.failureStage)
        assertTrue(t.error!!, t.error!!.contains("task.status=failed"))
        assertFalse(t.error!!.contains("abc123"))
        assertTrue(DelegationLog.line(t).contains("etapa=evento-failed-do-shaun"))
    }

    @Test fun taskTerminalSemTextoEsperaGracaEFalhaNomeado() {
        startExisting()
        subBody(note())
        subBody(ev("task.status", payload = """"status":"running","task_id":"task-1""""))
        subBody(ev("task.status", payload = """"status":"completed","task_id":"task-1""""))
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        scheduler.fire(3_000)
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.STREAM_SEM_RESPOSTA, t.failureStage)
        assertTrue(t.error!!, t.error!!.contains("sem resposta"))
    }

    // ---- ACK ----------------------------------------------------------------

    @Test fun ackStatusNao200ExatoFalha() {
        client.start("abre a calculadora")
        subHead(404)
        ack(status = 201, body = """{"result":{"message_id":"u1"}}""")
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.ACK_INVALIDO, t.failureStage)
        assertTrue(t.error!!, t.error!!.contains("201"))
    }

    @Test fun ackSemMessageIdFalhaNomeado() {
        client.start("abre a calculadora")
        subHead(404)
        ack(body = """{"result":{"ok":true}}""")
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.ACK_INVALIDO, t.failureStage)
        assertTrue(t.error!!, t.error!!.contains("result.message_id"))
    }

    @Test fun ackDeOutraSideChatFalha() {
        client.start("abre a calculadora")
        subHead(404)
        ack(body = """{"result":{"message_id":"u1","session_id":"outra-chat"}}""")
        assertEquals(Delegation.State.FAILED, client.current()!!.state)
        assertEquals(Delegation.FailureStage.ACK_INVALIDO, client.current()!!.failureStage)
    }

    @Test fun ackHttpRecusadoGuardaCodigoSemOCorpo() {
        client.start("abre a calculadora")
        subHead(404)
        ack(status = 403, body = """{"code":"chat_not_allowed","detail":"eco do objetivo do dono"}""")
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.RESPOSTA_HTTP, t.failureStage)
        assertTrue(t.error!!, t.error!!.contains("HTTP 403"))
        assertTrue(t.error!!, t.error!!.contains("codigo=chat_not_allowed"))
        assertFalse(t.error!!.contains("eco do objetivo"))
    }

    @Test fun ackEmPedacosSoVinculaNoFim() {
        client.start("abre a calculadora")
        subHead(200)
        val sink = transport.last(Delegation.CHAT_PATH).sink
        sink.onResponse(200, """{"result":{"message_""".toByteArray(), false)
        assertEquals(Delegation.State.SENT, client.current()!!.state)
        sink.onBody("""id":"u1","session_id":"$session"}}""".toByteArray(), true)
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
    }

    // ---- subscribe recusado/quebrado -----------------------------------------

    @Test fun subscribeRecusadoNaoEnviaMensagem() {
        client.start("abre a calculadora")
        subHead(403, body = """{"code":"nope"}""", end = true)
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.RESPOSTA_HTTP, t.failureStage)
        assertTrue(t.error!!, t.error!!.contains("/chat/subscribe"))
        assertTrue(t.error!!, t.error!!.contains("não foi enviada"))
        assertTrue(transport.opensFor(Delegation.CHAT_PATH).isEmpty())
    }

    @Test fun subscribeResetAntesDoEnvioNadaSubiu() {
        client.start("abre a calculadora")
        transport.last(Delegation.SUBSCRIBE_PATH).sink.onReset(ResetCode.REFUSED_STREAM, "gone")
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.RESET_DO_STREAM, t.failureStage)
        assertTrue(t.error!!, t.error!!.contains("reset REFUSED_STREAM"))
        assertTrue(t.error!!, t.error!!.contains("nada subiu"))
        assertTrue(transport.opensFor(Delegation.CHAT_PATH).isEmpty())
    }

    @Test fun subscribeFechaSemRespostaContaOQueChegou() {
        startExisting()
        subBody("""{"type":"delta","content":"pedaço do dono"}""" + "\n")
        subBody("", end = true)
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.STREAM_SEM_RESPOSTA, t.failureStage)
        assertTrue(t.error!!, t.error!!.contains("HTTP 200"))
        assertTrue(t.error!!, t.error!!.contains("bytes recebidos"))
        assertTrue(t.error!!, t.error!!.contains("1 linha(s) em formato desconhecido"))
        assertTrue(t.error!!, t.error!!.contains("type=delta"))
        assertFalse(t.error!!.contains("pedaço do dono"))
    }

    @Test fun subscribeFechaComRespostaProntaFechaDone() {
        startExisting()
        subBody(answerEvents(), end = true)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
        assertEquals("15", client.current()!!.answer)
    }

    @Test fun resetDoSubscribeComRespostaProntaFechaDoneSemRespostaFalha() {
        startExisting()
        subBody(answerEvents())
        transport.last(Delegation.SUBSCRIBE_PATH).sink.onReset(ResetCode.CANCELLED, "gone")
        assertEquals(Delegation.State.DONE, client.current()!!.state)
    }

    @Test fun resetDoSubscribeSemRespostaFechaHonesto() {
        startExisting()
        subBody(note())
        transport.last(Delegation.SUBSCRIBE_PATH).sink.onReset(ResetCode.CANCELLED, "gone")
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertTrue(t.error!!, t.error!!.contains("link caiu"))
        assertTrue(t.error!!, t.error!!.contains("reset CANCELLED"))
    }

    // ---- replay / vínculo -----------------------------------------------------

    @Test fun replaySeqRepetidoEOutraSessionSaoDescartados() {
        startExisting()
        subBody(note(seq = 10))
        subBody(ev("delta.text_append", seq = 100, payload = """"message_id":"r1","parent_message_id":"r1","text":"15""""))
        // Replay do mesmo seq com texto diferente não entra.
        subBody(ev("delta.text_append", seq = 100, payload = """"message_id":"r1","parent_message_id":"r1","text":"99""""))
        // Outra side chat não entra.
        subBody(
            """{"type":"event","event":"message.assistant","payload":{"session_id":"outra","message_id":"x1","display_text":"errado"}}""" + "\n",
        )
        subBody(ev("delta.message_done", seq = 101, payload = """"message_id":"r1""""))
        subBody(ev("agent.status", seq = 102, payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
        assertEquals("15", client.current()!!.answer)
    }

    @Test fun respostaDeOutraMensagemNaoConta() {
        startExisting()
        subBody(note())
        subBody(ev("delta.message_start", payload = """"message_id":"other","parent_message_id":"someone-else""""))
        subBody(ev("delta.text_append", payload = """"message_id":"other","parent_message_id":"other","text":"Not yours""""))
        subBody(ev("delta.message_done", payload = """"message_id":"other","display_text":"Not yours""""))
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        assertTrue(client.current()!!.answer.isNullOrBlank())
        subBody(answerEvents().substringAfter("\n")) // sem o note repetido
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        assertEquals("15", client.current()!!.answer)
    }

    @Test fun mensagemDeOutroUsuarioFechaAResposta() {
        startExisting()
        subBody(note())
        subBody(note(userId = "app-1"))
        subBody(ev("delta.message_done", payload = """"message_id":"app-answer","display_text":"For the app""""))
        assertTrue(client.current()!!.answer.isNullOrBlank())
        // Delta vinculado à nossa mensagem ainda conta.
        subBody(ev("message.assistant", payload = """"message_id":"r1","parent_message_id":"u1","display_text":"Named.""""))
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        assertEquals("Named.", client.current()!!.answer)
    }

    @Test fun ndjsonQuebradoNoMeioDaLinhaEDoUtf8() {
        startExisting()
        val bytes = (note() + ev(
            "delta.message_done",
            payload = """"message_id":"r1","display_text":"ação feita"""",
        )).toByteArray(Charsets.UTF_8)
        val sink = transport.last(Delegation.SUBSCRIBE_PATH).sink
        // Corta no meio do 'ç' (2 bytes) e no meio de uma linha.
        val cut = bytes.indexOf(0xC3.toByte()) + 1
        sink.onBody(bytes.copyOfRange(0, cut), false)
        sink.onBody(bytes.copyOfRange(cut, bytes.size), false)
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
        assertEquals("ação feita", client.current()!!.answer)
    }

    // ---- pergunta / portão -----------------------------------------------------

    @Test fun perguntaSoComMarcadorExplicito() {
        startExisting()
        subBody(answerEvents("qual aba você quer?"))
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        // Sem marcador, "?" é só resposta: DONE, não WAITING_OWNER.
        assertEquals(Delegation.State.DONE, client.current()!!.state)
    }

    @Test fun marcadorDePerguntaEsperaDonoERespostaSegueNaMesmaSideChat() {
        startExisting("abre a calculadora")
        subBody(
            note() + ev(
                "delta.message_done",
                payload = """"message_id":"r1","display_text":"Abri a calculadora.\n[pergunta-ao-dono] qual aba?"""",
            ),
        )
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        var t = client.current()!!
        assertEquals(Delegation.State.WAITING_OWNER, t.state)
        assertEquals("qual aba?", t.question)
        assertEquals("Abri a calculadora.", t.answer)
        assertEquals(null, t.gate)
        // Follow-up: subscribe antes, novo send_chat na mesma side chat.
        val opensBefore = transport.opens.size
        assertTrue(client.answer("a segunda"))
        assertEquals(Delegation.SUBSCRIBE_PATH, transport.opens[opensBefore].path)
        subHead(200)
        val chat = transport.last(Delegation.CHAT_PATH)
        assertTrue(chat.body.contains("a segunda"))
        assertTrue(chat.body.contains(session))
        ack(body = """{"result":{"message_id":"u2","session_id":"$session"}}""")
        // Replay da resposta anterior (r1 aposentado) não fecha o turno novo.
        subBody(ev("delta.message_done", payload = """"message_id":"r1","display_text":"Abri a calculadora.""""))
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        subBody(note(userId = "u2"))
        subBody(ev("delta.message_done", payload = """"message_id":"r2","display_text":"pronto""""))
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        t = client.current()!!
        assertEquals(Delegation.State.DONE, t.state)
        assertEquals("pronto", t.answer)
    }

    @Test fun marcadorDePortaoNuncaSeRespondePeloLink() {
        startExisting("abre o app do banco")
        subBody(
            note() + ev(
                "delta.message_done",
                payload = """"message_id":"r1","display_text":"[pergunta-ao-dono] confirma o pagamento do pix?"""",
            ),
        )
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        val t = client.current()!!
        assertEquals(Delegation.State.WAITING_OWNER, t.state)
        assertEquals(Delegation.Gate.PAYMENT, t.gate)
        val opensBefore = transport.opens.size
        assertFalse(client.answer("sim"))
        assertEquals(opensBefore, transport.opens.size)
    }

    @Test fun objetivoDePortaoNaoAbreStream() {
        val t = client.start("paga o boleto da luz")
        assertEquals(Delegation.State.WAITING_OWNER, t.state)
        assertEquals(Delegation.Gate.PAYMENT, t.gate)
        assertTrue(transport.opens.isEmpty())
        assertFalse(client.answer("pode pagar"))
        assertTrue(transport.opens.isEmpty())
    }

    // ---- callback síncrono (bug FAILED->SENT da bancada) ------------------------

    @Test fun callbackSincronoSubscribe403NaoViraSentDepois() {
        transport.syncHook = { open ->
            if (open.path == Delegation.SUBSCRIBE_PATH) {
                open.sink.onResponse(403, ByteArray(0), true)
            }
        }
        val t = client.start("abre a calculadora")
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(
            listOf(Delegation.State.SENT, Delegation.State.FAILED),
            updates.map { it.state },
        )
        assertTrue(transport.opensFor(Delegation.CHAT_PATH).isEmpty())
    }

    @Test fun callbackSincrono404EAckDentroDoOpen() {
        transport.syncHook = { open ->
            when (open.path) {
                Delegation.SUBSCRIBE_PATH -> {
                    // 1º subscribe: 404 (chat nova); reabertura: 200.
                    val status = if (transport.opensFor(Delegation.SUBSCRIBE_PATH).size == 1) 404 else 200
                    open.sink.onResponse(status, ByteArray(0), false)
                }
                Delegation.CHAT_PATH -> open.sink.onResponse(
                    200,
                    """{"result":{"message_id":"u1","session_id":"$session"}}""".toByteArray(),
                    true,
                )
            }
        }
        val t = client.start("abre a calculadora")
        assertEquals(Delegation.State.RUNNING, t.state)
        assertEquals(
            listOf(Delegation.SUBSCRIBE_PATH, Delegation.CHAT_PATH, Delegation.SUBSCRIBE_PATH),
            transport.opens.map { it.path },
        )
        assertFalse(updates.map { it.state }.zipWithNext().any {
            it.first == Delegation.State.FAILED && it.second == Delegation.State.SENT
        })
        // E o turno segue vivo pelo subscribe reaberto.
        transport.syncHook = null
        subBody(answerEvents())
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
    }

    @Test fun callbackSincronoAck403DentroDoOpenNaoViraSent() {
        transport.syncHook = { open ->
            if (open.path == Delegation.CHAT_PATH) open.sink.onResponse(403, ByteArray(0), true)
        }
        client.start("abre a calculadora")
        subHead(200) // abre o chat, que falha sincronicamente
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.State.FAILED, updates.last().state)
        assertFalse(updates.map { it.state }.zipWithNext().any {
            it.first == Delegation.State.FAILED && it.second == Delegation.State.SENT
        })
    }

    @Test fun callbackSincronoResetDoSubscribeNaoViraSent() {
        transport.syncHook = { open ->
            if (open.path == Delegation.SUBSCRIBE_PATH) {
                open.sink.onReset(ResetCode.CANCELLED, "gone")
            }
        }
        val t = client.start("abre a calculadora")
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.State.FAILED, updates.last().state)
    }

    // ---- deadline / cancel / link / retry ---------------------------------------

    @Test fun deadlineResetaOsDoisStreamsEFechaHonesto() {
        startExisting()
        val subId = transport.last(Delegation.SUBSCRIBE_PATH).id
        scheduler.fire(60_000)
        assertTrue(transport.resets.contains(subId))
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.PRAZO_ESGOTADO, t.failureStage)
        assertTrue(t.error!!, t.error!!.contains("tempo esgotado"))
        // Retomada pela mesma side chat: mesmo taskId, subscribe de novo.
        val again = client.retry()!!
        assertEquals("t-79", again.taskId)
        assertEquals(Delegation.State.SENT, again.state)
        assertEquals(Delegation.SUBSCRIBE_PATH, transport.opens.last().path)
        subHead(200)
        ack(body = """{"result":{"message_id":"u9","session_id":"$session"}}""")
        subBody(note(userId = "u9"))
        subBody(ev("delta.message_done", payload = """"message_id":"r9","display_text":"15""""))
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
    }

    @Test fun cancelarResetaStreamsEEventoAtrasadoNaoRessuscita() {
        startExisting()
        val subId = transport.last(Delegation.SUBSCRIBE_PATH).id
        val t = client.cancel()!!
        assertEquals(Delegation.State.CANCELLED, t.state)
        assertTrue(transport.resets.contains(subId))
        subBody(answerEvents(), end = true)
        assertEquals(Delegation.State.CANCELLED, client.current()!!.state)
    }

    @Test fun linkCaiuNoMeioFechaHonesto() {
        startExisting()
        client.onLinkDown()
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.LINK_CAIU, t.failureStage)
        assertTrue(t.error!!, t.error!!.contains("link caiu"))
    }

    @Test fun semLinkNaoFingeEnvio() {
        linkUp = false
        val t = client.start("abre a calculadora")
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.LINK_NAO_REGISTRADO, t.failureStage)
        assertTrue(t.error!!.contains("não registrado"))
        assertTrue(transport.opens.isEmpty())
        assertTrue(DelegationLog.line(t).contains("etapa=link-nao-registrado"))
    }

    @Test fun deviceIdVazioFechaComEtapa() {
        device = " "
        val t = client.start("abre a calculadora")
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.DEVICE_ID, t.failureStage)
        assertTrue(transport.opens.isEmpty())
    }

    @Test fun excecaoAoAbrirSubscribeNaoViraOMesmoFailedDoOpenNull() {
        transport.openThrowsFor =
            Delegation.SUBSCRIBE_PATH to IllegalArgumentException("request body too large for one frame")
        val thrown = client.start("abre a calculadora")
        assertEquals(Delegation.State.FAILED, thrown.state)
        assertEquals(Delegation.FailureStage.ABRIR_STREAM, thrown.failureStage)
        assertTrue(thrown.error!!, thrown.error!!.contains("/chat/subscribe"))
        assertTrue(thrown.error!!, thrown.error!!.contains("IllegalArgumentException"))

        transport.openThrowsFor = null
        transport.openNullFor = Delegation.SUBSCRIBE_PATH
        val refused = client.retry()!!
        assertEquals(Delegation.State.FAILED, refused.state)
        assertEquals(Delegation.FailureStage.ABRIR_STREAM, refused.failureStage)
        assertTrue(refused.error!!, refused.error!!.contains("open devolveu null"))
        assertFalse(refused.error!!.contains("IllegalArgumentException"))
    }

    @Test fun freshChatReaberturaDoSubscribeRecusadaFalhaNomeado() {
        client.start("abre a calculadora")
        subHead(404)
        ack()
        subHead(404, end = true)
        val t = client.current()!!
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.RESPOSTA_HTTP, t.failureStage)
        assertTrue(t.error!!, t.error!!.contains("HTTP 404"))
    }

    // ---- replay de status sem vínculo (furo do crítico, build 79) ---------------
    // Status sem pai/message_id/task_id contava sempre: idle/failed do turno anterior,
    // replayado no subscribe do turno novo, fechava o turno recém-aberto. Agora só conta
    // depois de atividade vinculada (nossa message.user/reply), e nossa mensagem zera
    // sawIdle/busy ao abrir o turno.

    @Test fun replayDeStatusSemVinculoAntesDaNossaMensagemNaoFechaTurnoNovo() {
        startExisting()
        // Replay do turno anterior, antes da nossa message.user descer.
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        subBody(ev("task.status", payload = """"status":"failed","error":"turno velho""""))
        subBody(ev("task.status", payload = """"status":"completed""""))
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        subBody(note())
        subBody(ev("delta.message_done", payload = """"message_id":"r1","display_text":"15""""))
        // O idle de replay não arma o quiet: resposta pronta sozinha não fecha.
        assertFalse(scheduler.pendingDelays().contains(3_000L))
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        // Idle DEPOIS da atividade vinculada conta e fecha.
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
        assertEquals("15", client.current()!!.answer)
    }

    @Test fun nossaMensagemZeraBusyDeReplayAoAbrirTurno() {
        startExisting()
        // Busy de replay antes da nossa mensagem não pode travar o fechamento depois.
        subBody(ev("agent.status", payload = """"activity_code":"working","activity_text":"turno velho""""))
        subBody(note())
        subBody(ev("delta.message_done", payload = """"message_id":"r1","display_text":"15""""))
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
        assertEquals("15", client.current()!!.answer)
    }

    @Test fun statusSemVinculoSeguradoPreAckTambemNaoFecha() {
        client.start("quanto é 2+2?")
        subHead(200)
        // Replay desce antes do ACK e fica segurado; ao rotear, ainda não há vínculo.
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        subBody(ev("task.status", payload = """"status":"failed","error":"turno velho""""))
        subBody(answerEvents("4"))
        ack()
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        assertEquals("4", client.current()!!.answer)
        assertFalse(scheduler.pendingDelays().contains(3_000L))
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
        assertEquals("4", client.current()!!.answer)
    }

    @Test fun statusComPaiEstrangeiroNuncaContaMesmoComTurnoVinculado() {
        startExisting()
        subBody(note())
        subBody(ev("delta.message_done", payload = """"message_id":"r1","display_text":"15""""))
        subBody(ev("agent.status", payload = """"activity_code":"idle","parent_message_id":"outra""""))
        subBody(ev("task.status", payload = """"status":"failed","parent_message_id":"outra""""))
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        assertFalse(scheduler.pendingDelays().contains(3_000L))
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
    }

    // ---- held pré-ACK cheio: descarta progresso, nunca falha o turno -------------

    @Test fun heldPreAckCheioDescartaProgressoENaoFalhaTurno() {
        client.start("quanto é 2+2?")
        subHead(200)
        // 100 status de progresso antes do ACK: passa do teto de 64 segurados.
        repeat(100) {
            subBody(ev("agent.status", payload = """"activity_code":"working","activity_text":"passo $it""""))
        }
        assertEquals(Delegation.State.SENT, client.current()!!.state)
        // A resposta essencial expulsa progresso segurado e entra.
        subBody(answerEvents("4"))
        ack()
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        assertEquals("4", client.current()!!.answer)
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
        assertEquals("4", client.current()!!.answer)
    }

    @Test fun heldPreAckComTextoDemaisNaoFalhaTurno() {
        client.start("conta até muito")
        subHead(200)
        subBody(note())
        // Deltas segurados além do teto de texto: os velhos caem, o turno não.
        val chunk = "x".repeat(4_096)
        repeat(40) {
            subBody(ev("delta.text_append", payload = """"message_id":"r1","parent_message_id":"r1","text":"$chunk""""))
        }
        subBody(ev("delta.message_done", payload = """"message_id":"r1","display_text":"fim""""))
        ack()
        assertEquals(Delegation.State.RUNNING, client.current()!!.state)
        assertEquals("fim", client.current()!!.answer)
        subBody(ev("agent.status", payload = """"activity_code":"idle""""))
        scheduler.fire(3_000)
        assertEquals(Delegation.State.DONE, client.current()!!.state)
        assertEquals("fim", client.current()!!.answer)
    }
}
