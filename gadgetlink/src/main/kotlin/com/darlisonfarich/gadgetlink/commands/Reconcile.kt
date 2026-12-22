// phone.reconcile — leitura pura do diário de auditoria local (InvokeAuditLog): procura o
// request_id (id da invocação registrado) e devolve o desfecho. NUNCA executa nem repete.
// A auditoria não guarda parâmetros por desenho, então o fingerprint dos `commands` de um
// batch não é verificável aqui: devolvemos fingerprintVerified=false em vez de fingir.
package com.darlisonfarich.gadgetlink.commands

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

object Reconcile {
    const val NAME = "phone.reconcile"
    private val REQUEST_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")

    /** [lines] = linhas do audit (mais antigas primeiro, incluindo a geração .1). */
    fun lookup(params: JsonObject, lines: List<String>): JsonObject {
        val requestId = (params["request_id"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: throw CommandException(ErrorCode.EXECUTOR_ERROR, "request_id_required")
        if (!REQUEST_ID.matches(requestId)) throw CommandException(ErrorCode.EXECUTOR_ERROR, "request_id_invalid")
        val kind = (params["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: throw CommandException(ErrorCode.EXECUTOR_ERROR, "kind_required")
        if (kind != "action" && kind != "batch") throw CommandException(ErrorCode.EXECUTOR_ERROR, "kind_invalid")
        if (kind == "batch") {
            val commands = params["commands"]
            if (commands != null && commands !is JsonArray)
                throw CommandException(ErrorCode.EXECUTOR_ERROR, "commands_invalid")
        }
        // Formato: receivedAtMs|id|command|outcome|durationMs|resultBytes[|detail=..][|dedup]
        val matches = lines.mapNotNull { line ->
            val f = line.split("|")
            if (f.size < 4 || f[1] != requestId) return@mapNotNull null
            if (kind == "batch" && f[2] != RunBatch.NAME) return@mapNotNull null
            if (kind == "action" && f[2] == RunBatch.NAME) return@mapNotNull null
            f
        }
        val last = matches.lastOrNull()
        return buildJsonObject {
            put("ok", true)
            put("request_id", requestId)
            put("kind", kind)
            put("found", last != null)
            put("entries", matches.size)
            if (last != null) {
                last[0].toLongOrNull()?.let { put("receivedAtMs", it) }
                put("command", last[2].take(64))
                put("outcome", last[3].take(40))
                put("executed", last[3] == "ok" || last[3] !in setOf("local_gate_denied", "unavailable", "not_implemented"))
                put("deduplicated", last.any { it == "dedup" })
            }
            if (kind == "batch") put("fingerprintVerified", false)
            put("retried", false)
        }
    }
}
