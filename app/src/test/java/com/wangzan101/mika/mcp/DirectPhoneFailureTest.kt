package com.wangzan101.mika.mcp

import com.darlisonfarich.gadgetlink.commands.CommandException
import com.darlisonfarich.gadgetlink.commands.ErrorCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 80 (FAILED nunca mudo): as traduções/linhas de falha do host, um teste por furo. */
class DirectPhoneFailureTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test fun surfaceRefusalPreservesWindowCheckFailed() {
        val refused = DirectPhoneFailure.surfaceRefusal(
            CommandException(ErrorCode.EXECUTOR_ERROR, DirectPhoneReads.WINDOW_CHECK_FAILED))
        assertEquals("window_check_failed", refused["error"]!!.jsonPrimitive.content)
        // As outras traduções seguem as de antes.
        assertEquals("surface_check_failed", DirectPhoneFailure.surfaceRefusal(
            CommandException(ErrorCode.EXECUTOR_ERROR, "outra_coisa"))["error"]!!.jsonPrimitive.content)
        assertEquals("phone_unavailable", DirectPhoneFailure.surfaceRefusal(
            CommandException(ErrorCode.UNAVAILABLE))["error"]!!.jsonPrimitive.content)
        assertEquals("app_in_use_by_user", DirectPhoneFailure.surfaceRefusal(
            CommandException(ErrorCode.APP_IN_USE_BY_USER))["error"]!!.jsonPrimitive.content)
    }

    @Test fun batchCompletedCountsSuccessesOnly() {
        assertEquals(0, DirectPhoneFailure.batchCompleted(listOf(json("""{"ok":false,"error":"ref_not_found"}"""))))
        assertEquals(1, DirectPhoneFailure.batchCompleted(listOf(
            json("""{"ok":true}"""), json("""{"ok":false,"error":"ref_not_found"}"""))))
        assertEquals(2, DirectPhoneFailure.batchCompleted(listOf(json("""{"ok":true}"""), json("""{"ok":true}"""))))
    }

    @Test fun executorThrowLineMotivoIsOnlyTheExceptionClass() {
        // Crítico B4: motivo é só a classe; a mensagem (tela/token/e-mail) não entra na linha.
        val line = DirectPhoneFailure.threwLine("executor", "phone_tap",
            IllegalStateException("Saldo secreto token=abc alguem@exemplo.com"))
        assertEquals("link: phone_tap etapa=executor threw IllegalStateException motivo=IllegalStateException", line)
        assertFalse(line, "Saldo" in line)
        assertFalse(line, "@" in line)
    }

    @Test fun proofStaleRetryOnlyForProvenNotExecutedStaleWithinLimit() {
        val stale = json("""{"ok":false,"error":"stale_snapshot","executed":false}""")
        assertTrue(DirectPhoneFailure.isProofStale(stale))
        assertTrue(DirectPhoneFailure.canRetryProofStale(stale, attempt = 0, approvalPresented = false))
        assertTrue(DirectPhoneFailure.canRetryProofStale(stale, attempt = 1, approvalPresented = false))
        // Limitado: depois de MAX_PROOF_RETRIES retries, o stale volta pro chamador.
        assertFalse(DirectPhoneFailure.canRetryProofStale(stale, attempt = 2, approvalPresented = false))
        // Token de aprovação é uso único: não repete por dentro.
        assertFalse(DirectPhoneFailure.canRetryProofStale(stale, attempt = 0, approvalPresented = true))
        // Stale sem prova de não-execução, falha executada e sucesso nunca repetem.
        assertFalse(DirectPhoneFailure.canRetryProofStale(
            json("""{"ok":false,"error":"stale_snapshot"}"""), 0, false))
        assertFalse(DirectPhoneFailure.canRetryProofStale(
            json("""{"ok":false,"error":"action_failed_gesture","executed":false}"""), 0, false))
        assertFalse(DirectPhoneFailure.canRetryProofStale(json("""{"ok":true}"""), 0, false))
    }

    @Test fun failureLineNamesEtapaMotivoAndCompletedOrSaysNoMotivo() {
        assertEquals("link: etapa=batch motivo=ref_not_found completed=0",
            DirectPhoneFailure.line("batch",
                json("""{"ok":false,"error":"ref_not_found","completed":0}""")))
        // Batch parado num passo: o motivo é o erro do passo, dentro de results.
        assertEquals("link: etapa=batch motivo=window_check_failed completed=0",
            DirectPhoneFailure.line("batch",
                json("""{"ok":false,"completed":0,"results":[{"ok":false,"error":"window_check_failed"}]}""")))
        assertEquals("link: etapa=tap motivo=sem_motivo_registrado",
            DirectPhoneFailure.line("tap",
                json("""{"ok":false,"error":"Texto da tela token=sk-1234567890abcdef"}""")))
    }
}
