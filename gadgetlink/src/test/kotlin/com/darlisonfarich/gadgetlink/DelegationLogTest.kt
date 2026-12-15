package com.darlisonfarich.gadgetlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A linha da delegação no log do link: FAILED sempre com etapa + motivo
 * resumido, sem objetivo/resposta e sem segredo — era o diagnóstico mudo
 * da build 78 (SENT/FAILED sem motivo).
 */
class DelegationLogTest {
    private fun failed(stage: Delegation.FailureStage?, error: String?) = Delegation.Task(
        taskId = "t-78", goal = "abre a calculadora e soma 7+8",
        state = Delegation.State.FAILED, error = error, failureStage = stage,
    )

    @Test fun failedSaiComEtapaEMotivo() {
        val line = DelegationLog.line(
            failed(Delegation.FailureStage.ABRIR_STREAM, "sessão não aceitou abrir o stream"),
        )
        assertEquals(
            "link: delegacao t-78 FAILED etapa=abrir-stream motivo=sessão não aceitou abrir o stream",
            line,
        )
    }

    @Test fun failedSemEtapaNemMotivoRegistradosNaoEhMudo() {
        val line = DelegationLog.line(failed(null, null))
        assertTrue(line, line.contains("etapa=desconhecida"))
        assertTrue(line, line.contains("motivo=sem motivo registrado"))
    }

    @Test fun estadosSemFalhaSeguemCurtosESemPayload() {
        val sent = Delegation.Task(taskId = "t-78", goal = "segredo do dono", state = Delegation.State.SENT)
        assertEquals("link: delegacao t-78 SENT", DelegationLog.line(sent))
        val waiting = sent.copy(
            state = Delegation.State.WAITING_OWNER, gate = Delegation.Gate.PAYMENT,
            question = "posso pagar o boleto?",
        )
        val line = DelegationLog.line(waiting)
        assertEquals("link: delegacao t-78 WAITING_OWNER gate=PAYMENT", line)
        assertFalse(line.contains("boleto"))
        val done = sent.copy(state = Delegation.State.DONE, answer = "resposta do dono", progress = "andando")
        assertEquals("link: delegacao t-78 DONE", DelegationLog.line(done))
    }

    @Test fun motivoDoServidorEhSanitizadoETruncado() {
        val line = DelegationLog.line(
            failed(
                Delegation.FailureStage.EVENTO_FAILED,
                "falhou\nBearer abcdefgh12345678 token=xyz987 senha: hunter2 " +
                    "sk-1234567890abcdefghij dono@exemplo.com 192.168.1.23 " +
                    "https://api.exemplo.com/chat?token=segredo " + "x".repeat(300),
            ),
        )
        assertFalse(line.contains("\n"))
        assertFalse(line.contains("abcdefgh12345678"))
        assertFalse(line.contains("xyz987"))
        assertFalse(line.contains("hunter2"))
        assertFalse(line.contains("sk-1234567890"))
        assertFalse(line.contains("dono@exemplo.com"))
        assertFalse(line.contains("192.168.1.23"))
        assertFalse(line.contains("token=segredo"))
        assertTrue(line, line.length < 260)
    }

    @Test fun sideChatDaTarefaSobreviveAoResumo() {
        val t = Delegation.timeout(
            Delegation.Task(taskId = "t-78", goal = "abre", state = Delegation.State.SENT),
        )
        val line = DelegationLog.line(t)
        assertTrue(line, line.contains("etapa=prazo-esgotado"))
        assertTrue(line, line.contains("manus-delegacao-t-78"))
    }

    @Test fun excecaoResumidaNomeiaClasseSemStackNemSegredo() {
        val summary = DelegationLog.exceptionSummary(
            IllegalArgumentException("request body too large, token=abc123"),
        )
        assertTrue(summary, summary.startsWith("IllegalArgumentException: request body too large"))
        assertFalse(summary.contains("abc123"))
        assertEquals("IllegalStateException", DelegationLog.exceptionSummary(IllegalStateException()))
    }

    @Test fun recusaHttpNomeiaStatusCodigoEChavesSemOCorpo() {
        val body = """{"code":"chat_not_allowed","detail":"objetivo do dono ecoado aqui"}"""
            .toByteArray(Charsets.UTF_8)
        val error = DelegationLog.httpRefusal(403, body, end = true)
        assertTrue(error, error.contains("HTTP 403"))
        assertTrue(error, error.contains("codigo=chat_not_allowed"))
        assertTrue(error, error.contains("chaves=[code,detail]"))
        assertFalse(error.contains("ecoado"))
        // Frase no campo error não é código: não entra.
        val sentence = DelegationLog.httpRefusal(
            500, """{"error":"algo quebrou feio no servidor"}""".toByteArray(Charsets.UTF_8), end = true,
        )
        assertTrue(sentence, sentence.contains("HTTP 500"))
        assertFalse(sentence.contains("quebrou"))
        // Corpo que não é JSON: só status e tamanho.
        val plain = DelegationLog.httpRefusal(502, "bad gateway".toByteArray(Charsets.UTF_8), end = false)
        assertTrue(plain, plain.contains("primeiro corpo 11 bytes"))
        assertFalse(plain.contains("gateway"))
    }

    @Test fun formaDaLinhaDesconhecidaSoChavesETipo() {
        assertEquals(
            "type=delta chaves=[type,content]",
            DelegationLog.shapeOf("""{"type":"delta","content":"texto do dono"}"""),
        )
        assertNull(DelegationLog.shapeOf("texto puro"))
        val unsafeType = DelegationLog.shapeOf("""{"type":"frase com espacos","x":1}""")
        assertEquals("chaves=[type,x]", unsafeType)
    }
}
