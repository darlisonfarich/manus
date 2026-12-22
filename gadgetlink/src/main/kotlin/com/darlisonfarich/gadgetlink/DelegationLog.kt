package com.darlisonfarich.gadgetlink

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * A linha da delegação no log de eventos do link (o que a Diagnostics e o
 * "copy log" do aparelho mostram). Antes a linha era só
 * `delegacao <taskId> <STATE>`: um FAILED no mesmo segundo do SENT não dizia
 * etapa nem motivo, embora [Delegation.Task.error] tivesse o motivo — o log
 * descartava. Agora FAILED sempre sai com etapa nomeada + motivo resumido.
 *
 * Privacidade: objetivo, progresso, pergunta e resposta NUNCA entram na linha
 * (payload do dono). O motivo passa por [safe]: uma linha só, truncado, com
 * token/senha/JWT/e-mail/IP/query redigidos — o motivo pode vir do servidor
 * (evento failed, reason do reset) e ecoar conteúdo. Corpo de resposta HTTP
 * também não entra: [httpRefusal] só extrai status, tamanho, nomes de chave
 * e um código curto em formato de token, nunca o texto do corpo.
 */
object DelegationLog {
    private const val MAX_REASON_CHARS = 180
    private const val MAX_KEYS = 12
    private val SAFE_TOKEN = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
    private val SESSION_ID = Regex("manus-delegacao-[A-Za-z0-9_-]{1,64}")

    /** A linha de evento da tarefa. FAILED nunca mudo: sem etapa/motivo registrados, diz isso. */
    fun line(task: Delegation.Task): String {
        val base = "link: delegacao ${task.taskId} ${task.state}" +
            (task.gate?.let { " gate=$it" } ?: "")
        if (task.state != Delegation.State.FAILED) return base
        val etapa = task.failureStage?.logName ?: "desconhecida"
        val motivo = task.error?.takeIf { it.isNotBlank() }?.let { safe(it) } ?: "sem motivo registrado"
        return "$base etapa=$etapa motivo=$motivo"
    }

    /** Exceção resumida pra log/motivo: classe + mensagem sanitizada, nunca stack nem payload. */
    fun exceptionSummary(t: Throwable): String {
        val name = t.javaClass.simpleName.ifBlank { "Throwable" }
        val message = t.message?.takeIf { it.isNotBlank() } ?: return name
        return "$name: ${safe(message, 120)}"
    }

    /**
     * Motivo de recusa HTTP sem vazar o corpo: status, tamanho e, se o corpo
     * for JSON, os nomes das chaves e o código curto (`code`/`error_code`/
     * `type`/`error` só quando é um token curto, não uma frase).
     */
    fun httpRefusal(status: Int, body: ByteArray, end: Boolean, path: String = Delegation.CHAT_PATH): String {
        val size = if (end) "corpo ${body.size} bytes" else "primeiro corpo ${body.size} bytes"
        val obj = parseObject(body.toString(Charsets.UTF_8))
        val detail = obj?.let { o ->
            val code = listOf("code", "error_code", "type", "error")
                .firstNotNullOfOrNull { key ->
                    (o[key] as? JsonPrimitive)?.contentOrNull?.takeIf { SAFE_TOKEN.matches(it) }
                }
            listOfNotNull(
                code?.let { "codigo=$it" },
                keysOf(o)?.let { "chaves=$it" },
            ).joinToString(", ").takeIf { it.isNotEmpty() }
        }
        return "Shaun recusou a delegação (HTTP $status no $path, $size" +
            (detail?.let { ", $it" } ?: "") + ")"
    }

    /**
     * A forma de uma linha que desceu e não era do contrato: nomes de chave e
     * o `type` (se token curto), nunca valores. É o que distingue "servidor
     * respondeu em outro formato" de "não respondeu nada" sem logar conteúdo.
     * Linha que não é objeto JSON devolve null.
     */
    fun shapeOf(line: String): String? {
        val obj = parseObject(line) ?: return null
        val type = (obj["type"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { SAFE_TOKEN.matches(it) }
        val event = (obj["event"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { SAFE_TOKEN.matches(it) }
        return listOfNotNull(
            type?.let { "type=$it" },
            event?.let { "event=$it" },
            keysOf(obj)?.let { "chaves=$it" },
        ).joinToString(" ").takeIf { it.isNotEmpty() } ?: "objeto-json-sem-chaves"
    }

    private fun parseObject(text: String): JsonObject? = try {
        Json.parseToJsonElement(text.trim()).jsonObject
    } catch (_: Throwable) {
        null
    }

    private fun keysOf(obj: JsonObject): String? =
        obj.keys.filter { SAFE_TOKEN.matches(it) }.take(MAX_KEYS)
            .takeIf { it.isNotEmpty() }?.joinToString(",", "[", "]")

    /**
     * Texto seguro pra uma linha de log: espaços/quebras colapsados, segredos
     * redigidos, truncado. A side chat da tarefa (`manus-delegacao-…`) é id
     * nosso, não segredo: sobrevive à redação de sequências longas.
     */
    fun safe(text: String, maxChars: Int = MAX_REASON_CHARS): String {
        val sessions = mutableListOf<String>()
        var out = SESSION_ID.replace(text) { m ->
            sessions += m.value
            "\u0001${sessions.size - 1}\u0001"
        }
        out = out.replace(Regex("(?i)\\bBearer\\s+\\S+"), "Bearer ***")
        out = out.replace(
            Regex("(?i)\\b(token|senha|password|secret|api[_-]?key|authorization|credencial)\\b(\\s*[:=]\\s*)\\S+"),
        ) { m -> "${m.groupValues[1]}${m.groupValues[2]}***" }
        out = out.replace(Regex("\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"), "***")
        out = out.replace(Regex("\\b(sk|pk|ghp|gho|github_pat|xox[baprs])[-_][A-Za-z0-9_-]{8,}"), "***")
        out = out.replace(Regex("(://[^\\s?]+)\\?[^\\s]*"), "$1?***")
        out = out.replace(Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"), "<email>")
        out = out.replace(Regex("\\b\\d{1,3}(\\.\\d{1,3}){3}\\b"), "<ip>")
        out = out.replace(Regex("[A-Za-z0-9+/=_-]{48,}"), "***")
        // \u0001 é o marcador interno da side chat (restaurado abaixo): fica de fora.
        out = out.replace(Regex("[\\u0000\\u0002-\\u0008\\u000B-\\u001F\\u007F]"), " ")
        out = out.replace(Regex("\\s+"), " ").trim()
        sessions.forEachIndexed { i, id -> out = out.replace("\u0001$i\u0001", id) }
        return if (out.length <= maxChars) out else out.take(maxChars - 1).trimEnd() + "…"
    }
}
