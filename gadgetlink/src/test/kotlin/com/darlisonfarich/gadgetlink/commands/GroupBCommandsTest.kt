package com.darlisonfarich.gadgetlink.commands

import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GroupBCommandsTest {
    private fun secret(bytes: Int = 32): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes) { it.toByte() })

    // ---- stream: gate de destino/segredo, segredo nunca ecoado/logado
    @Test fun streamPublicWsDeniedAndSecretRequired() {
        fun denied(url: String, secretB64: String?, detail: String) {
            try {
                StreamControl.validate(StreamControl.StartArgs(url, secretB64, 5, 70, 60_000))
                fail("expected denial for $url")
            } catch (e: CommandException) { assertEquals(detail, e.detail) }
        }
        denied("ws://example.com/stream", secret(), "stream_ws_public_denied")
        denied("wss://example.com/stream", null, "stream_secret_required")
        denied("ws://192.168.1.10:9000/s", null, "stream_ws_public_denied")
        denied("wss://example.com/s", secret(8), "stream_secret_invalid")
        denied("http://127.0.0.1/s", null, "stream_url_invalid")
        denied("wss://user:pass@example.com/s", secret(), "stream_url_invalid")
        // Permitidos: wss+segredo, ws LAN+segredo, ws loopback sem segredo.
        StreamControl.validate(StreamControl.StartArgs("wss://example.com/s", secret(), 5, 70, 60_000))
        denied("ws://192.168.1.10:9000/s", secret(), "stream_ws_public_denied") // LAN ws = frame cru sem TLS
        StreamControl.validate(StreamControl.StartArgs("ws://127.0.0.1:9000/s", null, 5, 70, 60_000))
    }

    @Test fun streamSecretNeverInNoteOrResult() {
        val notes = mutableListOf<String>()
        val spec = StreamControl.startSpec(
            start = { buildJsonObject { put("ok", true); put("state", "streaming") } },
            note = { notes += it },
        )
        val s = secret()
        val result = spec.handler.run(buildJsonObject {
            put("url", "wss://example.com/s?token=abc"); put("secret_b64", s)
        })
        assertTrue(result is CommandResult.Ok)
        assertFalse(notes.joinToString().contains(s))
        assertFalse(notes.joinToString().contains("token"))
        assertEquals("example.com", StreamControl.safeHost("wss://example.com/s?token=abc"))
    }

    // ---- run_batch: allowlist, teto, para no erro, valida antes de executar
    private fun batch(vararg names: String): JsonObject = buildJsonObject {
        put("request_id", "batch-12345678")
        putJsonArray("commands") {
            names.forEach { n -> add(buildJsonObject { put("name", n); putJsonObject("arguments") {} }) }
        }
    }

    @Test fun runBatchExecutesInOrderAndStopsOnError() {
        val seen = mutableListOf<String>()
        val out = RunBatch.execute(batch("phone.media", "phone.volume", "phone.media")) { name, _ ->
            seen += name
            if (name == "phone.volume") CommandResult.Err(ErrorCode.EXECUTOR_ERROR, "volume_failed")
            else CommandResult.Ok(buildJsonObject { put("ok", true) })
        }
        assertEquals(listOf("phone.media", "phone.volume"), seen)
        assertEquals(false, (out["ok"] as JsonPrimitive).content.toBoolean())
        assertEquals(1, (out["completed"] as JsonPrimitive).content.toInt())
        assertEquals(3, (out["total"] as JsonPrimitive).content.toInt())
    }

    @Test fun runBatchRejectsForbiddenAndOversizeBeforeExecuting() {
        for (bad in listOf("phone.unlock", "phone.stream_start", "phone.run_batch", "phone.macro", "phone.close_app", "phone.get_tree")) {
            var executed = false
            try {
                RunBatch.execute(batch("phone.media", bad)) { _, _ -> executed = true; CommandResult.Ok(JsonObject(emptyMap())) }
                fail("expected denial for $bad")
            } catch (e: CommandException) {
                assertEquals("step_not_allowed", e.detail); assertFalse(executed)
            }
        }
        try {
            RunBatch.execute(batch(*Array(31) { "phone.media" })) { _, _ -> CommandResult.Ok(JsonObject(emptyMap())) }
            fail("expected size denial")
        } catch (e: CommandException) { assertEquals("commands_size_invalid", e.detail) }
    }

    // ---- reconcile: só leitura da auditoria, kind separa action/batch
    @Test fun reconcileFindsOutcomeWithoutRetrying() {
        val lines = listOf(
            "1000|req-1|phone.media|ok|12ms|100B",
            "2000|req-2|phone.run_batch|executor_error|30ms|120B|detail=step_failed",
            "3000|req-3|phone.tap|local_gate_denied|1ms|80B",
        )
        fun lookup(id: String, kind: String) = Reconcile.lookup(buildJsonObject {
            put("request_id", id); put("kind", kind)
        }, lines)
        val a = lookup("req-1", "action")
        assertEquals(true, (a["found"] as JsonPrimitive).content.toBoolean())
        assertEquals("ok", (a["outcome"] as JsonPrimitive).content)
        assertEquals(false, (a["retried"] as JsonPrimitive).content.toBoolean())
        val b = lookup("req-2", "batch")
        assertEquals(true, (b["found"] as JsonPrimitive).content.toBoolean())
        assertEquals(false, (b["fingerprintVerified"] as JsonPrimitive).content.toBoolean())
        assertEquals(false, (lookup("req-2", "action")["found"] as JsonPrimitive).content.toBoolean())
        assertEquals(false, (lookup("req-9", "action")["found"] as JsonPrimitive).content.toBoolean())
        val denied = lookup("req-3", "action")
        assertEquals(false, (denied["executed"] as JsonPrimitive).content.toBoolean())
    }

    @Test fun reconcileRejectsBadKindAndId() {
        try {
            Reconcile.lookup(buildJsonObject { put("request_id", "x|y"); put("kind", "action") }, emptyList())
            fail("expected denial")
        } catch (e: CommandException) { assertEquals("request_id_invalid", e.detail) }
        try {
            Reconcile.lookup(buildJsonObject { put("request_id", "req-1"); put("kind", "retry") }, emptyList())
            fail("expected denial")
        } catch (e: CommandException) { assertEquals("kind_invalid", e.detail) }
    }
}
