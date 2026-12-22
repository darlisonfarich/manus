// phone.run_batch — lote ordenado de ações atômicas predefinidas (máx. 30), sem decisão
// autônoma: cada passo vai pelo mesmo caminho gated da macro (host reconfere o portão a
// cada passo) e o lote para no primeiro erro. Allowlist fechada: nada de unlock, stream,
// macro/run_batch aninhado, close_app ou leitura — só ações atômicas já existentes.
package com.darlisonfarich.gadgetlink.commands

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

object RunBatch {
    const val NAME = "phone.run_batch"
    const val MAX_STEPS = 30
    val ALLOWED = setOf(
        "phone.open_app", "phone.tap", "phone.type_text", "phone.scroll", "phone.swipe",
        "phone.press_key", "phone.press_back", "phone.volume", "phone.media",
    )
    private val REQUEST_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{7,63}")

    data class Step(val name: String, val arguments: JsonObject)

    /** Valida o lote inteiro ANTES de executar qualquer passo (fail-closed). */
    fun parse(params: JsonObject): Pair<String, List<Step>> {
        val requestId = (params["request_id"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: throw CommandException(ErrorCode.EXECUTOR_ERROR, "request_id_required")
        if (!REQUEST_ID.matches(requestId)) throw CommandException(ErrorCode.EXECUTOR_ERROR, "request_id_invalid")
        val commands = params["commands"] as? JsonArray
            ?: throw CommandException(ErrorCode.EXECUTOR_ERROR, "commands_required")
        if (commands.isEmpty() || commands.size > MAX_STEPS)
            throw CommandException(ErrorCode.EXECUTOR_ERROR, "commands_size_invalid")
        val steps = commands.map { item ->
            val obj = item as? JsonObject ?: throw CommandException(ErrorCode.EXECUTOR_ERROR, "step_invalid")
            val name = (obj["name"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?: throw CommandException(ErrorCode.EXECUTOR_ERROR, "step_name_required")
            if (name !in ALLOWED) throw CommandException(ErrorCode.LOCAL_GATE_DENIED, "step_not_allowed")
            val args = obj["arguments"] as? JsonObject ?: JsonObject(emptyMap())
            // Sem request_id/approval_token por passo: o lote tem o seu, passos não forjam gate.
            if ("request_id" in args || "approval_token" in args)
                throw CommandException(ErrorCode.EXECUTOR_ERROR, "step_args_invalid")
            Step(name, args)
        }
        return requestId to steps
    }

    /** Executa em ordem via [act] (caminho gated do host); para no 1º erro, relatório por passo. */
    fun execute(params: JsonObject, act: (String, JsonObject) -> CommandResult): JsonObject {
        val (requestId, steps) = parse(params)
        var completed = 0
        var failure: Pair<Int, CommandResult.Err>? = null
        val results = mutableListOf<JsonObject>()
        for ((index, step) in steps.withIndex()) {
            when (val r = act(step.name, step.arguments)) {
                is CommandResult.Ok -> {
                    completed++
                    results += buildJsonObject {
                        put("index", index); put("name", step.name); put("ok", true)
                        (r.payload as? JsonObject)?.let { put("result", it) }
                    }
                }
                is CommandResult.Err -> {
                    failure = index to r
                    results += buildJsonObject {
                        put("index", index); put("name", step.name); put("ok", false)
                        put("error", r.code.wire); r.detail?.takeIf { SAFE.matches(it) }?.let { put("detail", it) }
                    }
                    break
                }
            }
        }
        return buildJsonObject {
            put("ok", failure == null)
            put("request_id", requestId)
            put("completed", completed)
            put("total", steps.size)
            failure?.let { put("failedIndex", it.first) }
            putJsonArray("steps") { results.forEach { add(it) } }
        }
    }

    private val SAFE = Regex("[a-z0-9_]{1,40}")
}
