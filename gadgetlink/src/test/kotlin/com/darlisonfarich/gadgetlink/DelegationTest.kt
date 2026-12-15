package com.darlisonfarich.gadgetlink

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DelegationTest {
    private fun task(goal: String = "abre a calculadora e soma 7+8") =
        Delegation.Task(taskId = "t-1", goal = goal)

    @Test fun pedidoSobeComoChatStreamNaSideChatDaTarefa() {
        val body = Json.parseToJsonElement(
            Delegation.chatRequestBody(task(), "homelink-a3029f").toString(Charsets.UTF_8)
        ).jsonObject
        assertEquals("homelink-a3029f", body["device_id"]!!.jsonPrimitive.content)
        assertEquals("manus-delegacao-t-1", body["session_id"]!!.jsonPrimitive.content)
        val message = body["message"]!!.jsonPrimitive.content
        assertTrue(message.startsWith(Delegation.MARKER))
        assertTrue("7+8" in message)
        // O contrato ensina o marcador de pergunta: sem ele, não há WAITING_OWNER.
        assertTrue(Delegation.QUESTION_MARKER in message)
    }

    @Test fun corpoDoSubscribeNomeiaASideChat() {
        val body = Json.parseToJsonElement(
            Delegation.subscribeBody(task()).toString(Charsets.UTF_8)
        ).jsonObject
        assertEquals("manus-delegacao-t-1", body["session_id"]!!.jsonPrimitive.content)
    }

    @Test fun pedidoInvalidoNaoSobe() {
        for (bad in listOf(task(""), task("x".repeat(Delegation.MAX_GOAL_CHARS + 1)))) {
            try {
                Delegation.chatRequestBody(bad, "dev")
                fail("devia recusar: ${bad.goal.length}")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    // ---- ACK do /chat/stream (só vincula, não é resposta) ---------------------

    @Test fun ackComResultVinculaMessageId() {
        val ack = Delegation.parseAck(
            """{"result":{"message_id":"u1","reply_to_message_id":"u0","session_id":"manus-delegacao-t-1","is_thread":true}}"""
                .toByteArray(),
        )!!
        assertEquals("u1", ack.messageId)
        assertEquals(setOf("u1", "u0"), ack.userMessageIds)
        assertEquals("manus-delegacao-t-1", ack.sessionId)
    }

    @Test fun ackDiretoSemResultTambemVincula() {
        val ack = Delegation.parseAck("""{"message_id":"u1","session_id":"main"}""".toByteArray())!!
        assertEquals("u1", ack.messageId)
    }

    @Test fun ackSemMessageIdNaoEhAck() {
        assertNull(Delegation.parseAck("""{"result":{"ok":true}}""".toByteArray()))
        assertNull(Delegation.parseAck("""{"result":{"message_id":""}}""".toByteArray()))
        assertNull(Delegation.parseAck("não é json".toByteArray()))
        assertNull(Delegation.parseAck(ByteArray(0)))
    }

    // ---- eventos reais do /chat/subscribe --------------------------------------

    @Test fun eventoRealDeltaTextAppend() {
        val e = Delegation.parseChatEvent(
            """{"type":"event","event":"delta.text_append","seq":102,"payload":{"session_id":"side","message_id":"r1","parent_message_id":"r1","text":"Four"}}""",
        )!!
        assertEquals("delta.text_append", e.name)
        assertEquals(102L, e.seq)
        assertEquals("side", e.sessionId)
        assertEquals("r1", e.messageId)
        assertEquals("r1", e.parentMessageId)
        assertEquals("Four", e.text)
        assertEquals(false, e.isMessageRow)
    }

    @Test fun eventoRealMessageUserEhLinhaDeMensagem() {
        val e = Delegation.parseChatEvent(
            """{"type":"event","event":"message.user","seq":91,"payload":{"session_id":"main","message_id":"u1","role":"user","text":"what is 2 + 2?"}}""",
        )!!
        assertEquals(true, e.isMessageRow)
        assertEquals("u1", e.messageId)
        assertEquals("user", e.role)
    }

    @Test fun eventoRealMessageDoneDisplayTextEControlesFora() {
        val e = Delegation.parseChatEvent(
            "{\"type\":\"event\",\"event\":\"delta.message_done\",\"payload\":{\"message_id\":\"r1\",\"display_text\":\"Let me check.\\u001b[2J\"}}",
        )!!
        assertEquals("Let me check.[2J", e.finalText)
    }

    @Test fun eventoRealMessageAssistantTranscriptEstruturado() {
        val e = Delegation.parseChatEvent(
            """{"type":"event","event":"message.assistant","payload":{"message_id":"r1","transcript":{"messages":[{"id":"r1","role":"assistant","content":[{"type":"text","text":"It is four."}]},{"id":"r2","role":"assistant","content":[{"type":"text","text":"outra"}]}]}}}""",
        )!!
        assertEquals("It is four.", e.finalText)
    }

    @Test fun eventoRealStatus() {
        val agent = Delegation.parseChatEvent(
            """{"type":"event","event":"agent.status","payload":{"session_id":"side","activity_code":"thinking","activity_text":"pensando"}}""",
        )!!
        assertEquals("thinking", agent.activityCode)
        assertEquals("pensando", agent.activityText)
        val taskStatus = Delegation.parseChatEvent(
            """{"type":"event","event":"task.status","payload":{"session_id":"side","status":"completed","task_id":"task-1"}}""",
        )!!
        assertEquals("completed", taskStatus.status)
        assertEquals("task-1", taskStatus.taskId)
    }

    @Test fun linhaQueNaoEhEventoRealEhIgnorada() {
        assertNull(Delegation.parseChatEvent("não é json"))
        assertNull(Delegation.parseChatEvent("""{"type":"final","text":"15"}"""))
        assertNull(Delegation.parseChatEvent("""{"type":"question","text":"qual aba?"}"""))
        assertNull(Delegation.parseChatEvent("""{"type":"event","event":"delta.text_append","payload":null}"""))
        assertNull(Delegation.parseChatEvent("""{"event":"delta.text_append","payload":{}}"""))
    }

    // ---- fechamento do turno / pergunta -----------------------------------------

    @Test fun fluxoFelizProgressoRespostaFinal() {
        var t = Delegation.markSent(task())
        assertEquals(Delegation.State.SENT, t.state)
        t = Delegation.progress(t, "abrindo")
        assertEquals(Delegation.State.RUNNING, t.state)
        t = Delegation.finishWithAnswer(t, "15")
        assertEquals(Delegation.State.DONE, t.state)
        assertEquals("15", t.answer)
    }

    @Test fun marcadorDePerguntaEsperaDonoSemMarcadorFecha() {
        val waiting = Delegation.finishWithAnswer(
            task(), "Abri.\n[pergunta-ao-dono] qual aba?",
        )
        assertEquals(Delegation.State.WAITING_OWNER, waiting.state)
        assertEquals("qual aba?", waiting.question)
        assertEquals("Abri.", waiting.answer)
        assertNull(waiting.gate)
        val answered = Delegation.ownerAnswer(waiting, "a segunda")!!
        assertEquals(Delegation.State.RUNNING, answered.state)
        // "?" sem marcador é resposta, não pergunta.
        val done = Delegation.finishWithAnswer(task(), "qual aba você quer?")
        assertEquals(Delegation.State.DONE, done.state)
        // Marcador sem pergunta não espera ninguém.
        assertEquals(
            Delegation.State.DONE,
            Delegation.finishWithAnswer(task(), "pronto\n[pergunta-ao-dono]").state,
        )
    }

    @Test fun portaoNuncaSeRespondePeloLink() {
        for ((text, gate) in listOf(
            "confirma o pagamento do pix?" to Delegation.Gate.PAYMENT,
            "digita a senha pra mim" to Delegation.Gate.PASSWORD,
            "posso apagar a conversa?" to Delegation.Gate.DELETE,
            "enviar para o Luan agora?" to Delegation.Gate.SEND_TO_THIRD,
        )) {
            val t = Delegation.finishWithAnswer(task(), "[pergunta-ao-dono] $text")
            assertEquals(text, Delegation.State.WAITING_OWNER, t.state)
            assertEquals(text, gate, t.gate)
            assertNull(text, Delegation.ownerAnswer(t, "sim"))
        }
    }

    @Test fun terminalNaoMudaECancelamentoVenceEventoAtrasado() {
        val done = Delegation.finishWithAnswer(task(), "ok")
        assertEquals(done, Delegation.finishWithAnswer(done, "outro"))
        assertEquals(done, Delegation.cancel(done))
        val cancelled = Delegation.cancel(task())
        assertEquals(cancelled, Delegation.progress(cancelled, "tarde"))
        assertEquals(cancelled, Delegation.finishWithAnswer(cancelled, "tarde"))
    }

    // Build 78 (crítico): portões amplos, objetivo classificado, estados que não vazam.
    @Test fun verbosDePortaoAmplosNaoPassam() {
        for ((text, gate) in listOf(
            "paga o boleto da luz" to Delegation.Gate.PAYMENT,
            "compra um celular novo" to Delegation.Gate.PAYMENT,
            "transfere 100 reais pra conta dele" to Delegation.Gate.PAYMENT,
            "manda pro Luan que cheguei" to Delegation.Gate.SEND_TO_THIRD,
            "envia a foto pra ela" to Delegation.Gate.SEND_TO_THIRD,
            "exclui essa conversa" to Delegation.Gate.DELETE,
            "qual é o código que chegou?" to Delegation.Gate.PASSWORD,
            "me passa o token" to Delegation.Gate.PASSWORD,
            "aprova aí pra mim" to Delegation.Gate.CONFIRMATION,
            "confirma pra mim" to Delegation.Gate.CONFIRMATION,
        )) assertEquals(text, gate, Delegation.gateOf(text))
        // Fronteira de palavra: página não é paga, apagar não é pagar.
        assertNull(Delegation.gateOf("abre a página do jornal"))
        assertEquals(Delegation.Gate.DELETE, Delegation.gateOf("apagar a foto"))
        assertNull(Delegation.gateOf("abre a calculadora e soma 7+8"))
    }

    @Test fun objetivoDePortaoNaoSobe() {
        val t = Delegation.begin(task("paga o boleto da luz"))
        assertEquals(Delegation.State.WAITING_OWNER, t.state)
        assertEquals(Delegation.Gate.PAYMENT, t.gate)
        try {
            Delegation.chatRequestBody(t, "homelink-a3029f")
            fail("objetivo de portão não pode virar corpo")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(Delegation.State.QUEUED, Delegation.begin(task()).state)
    }

    @Test fun progressoNaoLimpaPortaoEFinalNaoFechaEsperandoDono() {
        var t = Delegation.finishWithAnswer(task(), "[pergunta-ao-dono] posso pagar o pix?")
        assertEquals(Delegation.Gate.PAYMENT, t.gate)
        t = Delegation.progress(t, "pensando")
        assertEquals(Delegation.State.WAITING_OWNER, t.state)
        assertEquals(Delegation.Gate.PAYMENT, t.gate)
        t = Delegation.finishWithAnswer(t, "paguei")
        assertEquals(Delegation.State.WAITING_OWNER, t.state)
        assertNull(t.answer)
    }

    @Test fun finalVazioEhRecusado() {
        val t = Delegation.finishWithAnswer(task(), "  ")
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals(Delegation.FailureStage.RESPOSTA_FINAL_VAZIA, t.failureStage)
    }

    @Test fun taskIdSanitizadoEDeviceIdVazioRecusado() {
        for (bad in listOf("", "a/b", "a b", "../x", "x".repeat(65))) {
            assertEquals(bad, false, Delegation.isValidTaskId(bad))
            try {
                Delegation.chatRequestBody(Delegation.Task(taskId = bad, goal = "abre a calculadora"), "dev")
                fail("taskId inválido subiu: $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
        try {
            Delegation.chatRequestBody(task(), "  ")
            fail("deviceId vazio subiu")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test fun respostaDePortaoTambemNaoSobe() {
        val t = Delegation.finishWithAnswer(task(), "[pergunta-ao-dono] qual aba?")
        assertNull(Delegation.ownerAnswer(t, "pode pagar"))
        assertNull(Delegation.ownerAnswer(t, "  "))
    }

    @Test fun timeoutEhHonestoERetomavel() {
        val sent = Delegation.markSent(task())
        val t = Delegation.timeout(sent)
        assertEquals(Delegation.State.FAILED, t.state)
        assertTrue(t.error!!.contains("não sei se chegou"))
        assertTrue(t.error!!.contains("manus-delegacao-t-1"))
    }

    @Test fun falhaDoShaunFechaComErroEEtapa() {
        val t = Delegation.failedByShaun(task(), "sem rede")
        assertEquals(Delegation.State.FAILED, t.state)
        assertEquals("sem rede", t.error)
        assertEquals(Delegation.FailureStage.EVENTO_FAILED, t.failureStage)
    }
}
