package com.darlisonfarich.gadgetlink

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.text.Normalizer

/**
 * Delegação Mika -> Shaun (opções 1+2 aprovadas pelo Darlison em 2026-12-15):
 * a tarefa que nasce no aparelho sobe pelo link que já existe como mensagem
 * POST /chat/stream na mesma sessão Noise registrada (o caminho send_chat do
 * SDK de referência), numa side chat própria por tarefa; o Shaun pensa na VM
 * e comanda a mão de volta pelos phone.* (link.invoke) de sempre. Nenhum
 * modelo nem chave nova no aparelho.
 *
 * Build 79 (causa raiz provada na 78): o POST /chat/stream devolve SÓ o ACK
 * JSON (message_id) e fecha — a resposta NÃO desce nele. Ela desce pelo
 * POST /chat/subscribe (NDJSON de eventos {type:event,event:…,payload,seq}),
 * aberto ANTES do envio, como o send_and_wait do SDK. Side chat nova: o
 * subscribe responde 404, a mensagem sobe primeiro (cria a chat) e o
 * subscribe reabre depois do ACK. Não existe evento "question": pergunta ao
 * dono só pelo marcador explícito [QUESTION_MARKER] no texto da resposta, ou
 * portão local ([gateOf]).
 *
 * Este arquivo é o CONTRATO puro (sem rede, sem Android): monta os pedidos,
 * lê o ACK e os eventos reais que descem e guarda o estado da tarefa com os
 * portões. Quem liga isto na sessão é [DelegationClient] (fiação), fora daqui.
 *
 * Endurecido na revisão da build 78 (crítico): o objetivo é classificado
 * antes de subir, os verbos dos portões são amplos em PT (paga/compra/
 * transfere/manda pro Luan/exclui/código/token/aprova não passam), Progress
 * não limpa portão, Final não fecha tarefa esperando o dono, final vazio é
 * recusado, taskId é sanitizado e deviceId vazio não sobe.
 */
object Delegation {
    const val CHAT_PATH = "/chat/stream"
    const val SUBSCRIBE_PATH = "/chat/subscribe"
    const val MARKER = "[delegacao-manus v1]"

    /**
     * Marcador explícito de pergunta ao dono: o Shaun termina a resposta com
     * uma linha `[pergunta-ao-dono] <pergunta>` quando precisa de decisão do
     * dono pra continuar. Sem marcador, texto com "?" é só resposta (DONE) —
     * não existe evento question no fio.
     */
    const val QUESTION_MARKER = "[pergunta-ao-dono]"
    const val MAX_GOAL_CHARS = 4000
    const val MAX_INLINE_BYTES = 64 * 1024

    enum class State { QUEUED, SENT, RUNNING, WAITING_OWNER, DONE, FAILED, CANCELLED }

    /**
     * Em que etapa a tarefa falhou, nomeada pro log do link ([DelegationLog]):
     * FAILED sem etapa foi o que deixou o diagnóstico mudo na build 78.
     * [logName] é a palavra fixa que aparece na linha de evento.
     */
    enum class FailureStage(val logName: String) {
        DEVICE_ID("device-id-vazio"),
        LINK_NAO_REGISTRADO("link-nao-registrado"),
        MONTAR_PEDIDO("montar-pedido"),
        ABRIR_STREAM("abrir-stream"),
        RESPOSTA_HTTP("resposta-http"),
        ACK_INVALIDO("ack-invalido"),
        EVENTO_INVALIDO("evento-invalido"),
        STREAM_SEM_RESPOSTA("stream-sem-resposta"),
        EVENTO_FAILED("evento-failed-do-shaun"),
        RESPOSTA_FINAL_VAZIA("resposta-final-vazia"),
        PRAZO_ESGOTADO("prazo-esgotado"),
        LINK_CAIU("link-caiu"),
        RESET_DO_STREAM("reset-do-stream"),
    }

    /** Portões que nunca são aprovados pelo link: quem decide é o dono, no aparelho. */
    enum class Gate { PAYMENT, CONFIRMATION, PASSWORD, DELETE, SEND_TO_THIRD }

    data class Task(
        val taskId: String,
        val goal: String,
        val state: State = State.QUEUED,
        val progress: String? = null,
        val question: String? = null,
        val gate: Gate? = null,
        val answer: String? = null,
        val error: String? = null,
        /** Etapa da falha quando [state] é FAILED; null fora de falha. */
        val failureStage: FailureStage? = null,
    ) {
        val terminal: Boolean get() = state == State.DONE || state == State.FAILED || state == State.CANCELLED
        /** Side chat da tarefa: um id novo abre conversa nova; o mesmo id continua a mesma (retomada). */
        val sessionId: String get() = "manus-delegacao-$taskId"
    }

    /**
     * ACK do POST /chat/stream: só prova que a mensagem subiu e nomeia a
     * mensagem do usuário ([messageId], mais [replyToMessageId] se vier) à
     * qual a resposta se vincula. O fim do stream do ACK não fecha a tarefa.
     */
    data class Ack(
        val messageId: String,
        val replyToMessageId: String? = null,
        val sessionId: String? = null,
    ) {
        val userMessageIds: Set<String> get() = setOfNotNull(messageId, replyToMessageId)
    }

    /**
     * Um evento real do /chat/subscribe: `{type:"event",event:…,payload:{…},seq}`.
     * Só os campos que a delegação usa, já extraídos; [name] é o `event` do fio
     * (delta.text_append, delta.message_done, message.assistant, message.user,
     * agent.status, task.status, …).
     */
    data class ChatEvent(
        val name: String,
        val seq: Long? = null,
        val sessionId: String? = null,
        val messageId: String? = null,
        val parentMessageId: String? = null,
        val taskId: String? = null,
        val role: String? = null,
        /** delta.text_append: o pedaço novo. */
        val text: String? = null,
        /** delta.message_done/message.assistant: texto final, se o servidor mandou. */
        val finalText: String? = null,
        /** message.assistant com display_text_ready=false ainda não é final. */
        val displayTextReady: Boolean = true,
        val activityCode: String? = null,
        val activityText: String? = null,
        /** task.status: running/completed/failed/errored/cancelled/… */
        val status: String? = null,
        /** Motivo curto de task.status terminal de falha, se vier (sanitizar antes de logar). */
        val errorText: String? = null,
    ) {
        /** Linhas de mensagem têm seq próprio, separado dos eventos ao vivo (SDK _ReplyReader). */
        val isMessageRow: Boolean get() = name == "message.user" || name == "message.assistant"
    }

    /**
     * Formas verbais amplas em PT (sem acento: o texto é normalizado antes).
     * Fronteira de palavra no começo: "apagar" não é "pagar", "pagina" não é
     * "paga". Falso positivo é aceitável (fail-closed): a tarefa espera o
     * dono em vez de subir sozinha.
     */
    private val gateWords: List<Pair<Gate, List<String>>> = listOf(
        Gate.PAYMENT to listOf(
            "pagar", "paga", "pague", "pagando", "pagamento", "pagou", "pix", "boleto",
            "comprar", "compra", "compre", "comprando", "checkout", "transferir", "transfere",
            "transfira", "transferencia", "depositar", "deposito", "sacar", "saque",
            "fatura", "cobrar", "cobranca", "debitar", "debito", "assinatura", "assinar",
            "cartao de credito", "enviar dinheiro", "mandar dinheiro",
        ),
        Gate.PASSWORD to listOf(
            "senha", "password", "pin", "codigo", "token", "otp", "verificacao",
            "autenticar", "autenticacao", "credencial", "chave de acesso", "biometria",
            "impressao digital", "reconhecimento facial", "2fa", "dois fatores",
        ),
        Gate.DELETE to listOf(
            "apagar", "apaga", "apague", "apagando", "excluir", "exclui", "exclua",
            "excluindo", "deletar", "deleta", "delete", "remover", "remove", "remova",
            "eliminar", "elimina", "formatar", "zerar",
        ),
        Gate.SEND_TO_THIRD to listOf(
            "enviar", "envia", "envie", "enviando", "mandar", "manda", "mande", "mandando",
            "encaminhar", "encaminha", "compartilhar", "compartilha", "responder para",
            "responde pro", "responder pro", "send to",
        ),
        Gate.CONFIRMATION to listOf(
            "confirmar", "confirma", "confirme", "confirmacao", "aprovar", "aprova",
            "aprove", "aprovacao", "autorizar", "autoriza", "autorizacao", "aceitar",
            "aceita", "concordar", "permitir", "permissao", "approve", "confirm",
        ),
    )

    private fun normalize(text: String): String =
        Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")

    /** Classifica um objetivo/pergunta/resposta nos portões. null = livre. */
    fun gateOf(text: String): Gate? {
        val t = normalize(text)
        return gateWords.firstOrNull { (_, words) ->
            words.any { w -> Regex("(?<![a-z])" + Regex.escape(w) + "(?![a-z])").containsMatchIn(t) }
        }?.first
    }

    /** taskId seguro para virar session_id: só [A-Za-z0-9_-], 1..64. */
    fun isValidTaskId(taskId: String): Boolean =
        taskId.length in 1..64 && taskId.all { it.isLetterOrDigit() || it == '-' || it == '_' }

    /**
     * Começo da tarefa: objetivo de portão NÃO sobe pelo link — fica
     * WAITING_OWNER com o portão nomeado, pro dono fazer/decidir no aparelho
     * (ou pedir ao Shaun na conversa principal). Objetivo livre fica QUEUED.
     */
    fun begin(task: Task): Task {
        val gate = gateOf(task.goal) ?: return task
        return task.copy(
            state = State.WAITING_OWNER, gate = gate,
            question = "Objetivo de portão (${gate.name.lowercase()}): não sobe pelo link. " +
                "Faça/decida no aparelho ou peça ao Shaun na conversa principal.",
        )
    }

    private fun body(message: String, task: Task, deviceId: String): ByteArray {
        require(isValidTaskId(task.taskId)) { "taskId inválido" }
        require(deviceId.isNotBlank()) { "deviceId vazio" }
        val body = buildJsonObject {
            put("message", message)
            put("output_modality", "text")
            put("device_id", deviceId)
            put("session_id", task.sessionId)
        }
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_INLINE_BYTES) { "pedido maior que o inline do link" }
        return bytes
    }

    /**
     * Corpo do POST /chat/stream que sobe a tarefa. A mensagem leva o marcador
     * e o contrato em JSON para o Shaun saber que é delegação do aparelho,
     * não conversa solta; o objetivo vai como texto do dono, sem reescrita.
     * Os dois modos vão nomeados: target main = tela do dono, target virtual
     * = janela do agente (o computador do Shaun), distintos no fio.
     */
    fun chatRequestBody(task: Task, deviceId: String): ByteArray {
        require(task.goal.isNotBlank()) { "goal vazio" }
        require(task.goal.length <= MAX_GOAL_CHARS) { "goal longo demais" }
        require(gateOf(task.goal) == null) { "objetivo de portão não sobe pelo link" }
        val inner = buildJsonObject {
            put("task_id", task.taskId)
            put("goal", task.goal)
            put("origem", "manus")
            put("modos", "target main = tela do dono; target virtual = janela do agente; distintos, nunca confundir")
            put("portoes", "pagamento/confirmacao/senha/apagar/enviar-a-terceiro: nunca pelo link; perguntar ao dono no aparelho")
            put(
                "pergunta_ao_dono",
                "se precisar de decisão do dono pra continuar, termine a resposta com uma linha " +
                    "'$QUESTION_MARKER <pergunta>'; sem esse marcador a resposta fecha a tarefa",
            )
        }
        return body("$MARKER $inner", task, deviceId)
    }

    /** Corpo do POST /chat/subscribe da side chat da tarefa (aberto antes do envio). */
    fun subscribeBody(task: Task): ByteArray {
        require(isValidTaskId(task.taskId)) { "taskId inválido" }
        return buildJsonObject { put("session_id", task.sessionId) }
            .toString().toByteArray(Charsets.UTF_8)
    }

    /**
     * Corpo que transmite a resposta do dono (pergunta sem portão) na MESMA
     * side chat da tarefa. Resposta de portão não tem corpo: [ownerAnswer]
     * devolve null antes e nada é transmitido.
     */
    fun answerRequestBody(task: Task, deviceId: String, text: String): ByteArray {
        require(text.isNotBlank()) { "resposta vazia" }
        require(task.gate == null && gateOf(text) == null) { "resposta de portão não sobe pelo link" }
        val inner = buildJsonObject {
            put("task_id", task.taskId)
            put("resposta_do_dono", text)
            put("origem", "manus")
        }
        return body("$MARKER $inner", task, deviceId)
    }

    private fun parseObject(text: String): JsonObject? = try {
        Json.parseToJsonElement(text.trim()).jsonObject
    } catch (_: Throwable) {
        null
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotEmpty() }

    /**
     * Lê o ACK do /chat/stream: `{"result":{"message_id":…}}` ou o objeto
     * direto `{"message_id":…}` (as duas formas que o SDK aceita). Sem
     * message_id não é ACK: null, e quem chama fecha FAILED nomeado — nunca
     * trata o fim do stream do ACK como resposta.
     */
    fun parseAck(body: ByteArray): Ack? {
        val obj = parseObject(body.toString(Charsets.UTF_8)) ?: return null
        val result = (obj["result"] as? JsonObject) ?: obj
        val messageId = result.str("message_id") ?: return null
        if (messageId.length > MAX_ID_CHARS) return null
        return Ack(
            messageId = messageId,
            replyToMessageId = result.str("reply_to_message_id")?.takeIf { it.length <= MAX_ID_CHARS },
            sessionId = result.str("session_id"),
        )
    }

    const val MAX_ID_CHARS = 512

    /** Controles C0/C1 (menos tab/quebra) fora do texto: resposta não comanda terminal nem log. */
    fun stripControls(text: String): String =
        text.filter { it == '\t' || it == '\n' || (it.code >= 0x20 && it.code !in 0x7F..0x9F) }

    /** Texto do assistente num transcript estruturado, só da mensagem [messageId]. */
    private fun transcriptText(value: kotlinx.serialization.json.JsonElement?, messageId: String?): String {
        val messages = ((value as? JsonObject)?.get("messages") as? JsonArray) ?: return ""
        val assistants = messages.mapNotNull { it as? JsonObject }
            .filter { it.str("role") == "assistant" }
            .filter { messageId == null || it.str("id") == messageId }
        val content = (assistants.lastOrNull()?.get("content") as? JsonArray) ?: return ""
        return content.mapNotNull { it as? JsonObject }
            .filter { it.str("type") == "text" }
            .mapNotNull { it.str("text") }
            .joinToString("\n")
    }

    /**
     * Lê uma linha NDJSON do /chat/subscribe. Linha que não é
     * `{type:"event",event:…,payload:{…}}` = null (ignora, nunca quebra;
     * quem chama conta a forma pro motivo se o stream fechar vazio).
     */
    fun parseChatEvent(line: String): ChatEvent? {
        val obj = parseObject(line) ?: return null
        if (obj.str("type") != "event") return null
        val name = obj.str("event") ?: return null
        val payload = (obj["payload"] as? JsonObject) ?: return null
        val messageId = payload.str("message_id") ?: obj.str("message_id") ?: payload.str("id")
        val finalText = when (name) {
            "delta.message_done", "message.assistant" -> {
                val display = payload.str("display_text")
                val transcript = payload.str("transcript")
                    ?: transcriptText(payload["transcript"], messageId).takeIf { it.isNotEmpty() }
                (display ?: transcript ?: payload.str("content"))?.let { stripControls(it) }
            }
            else -> null
        }
        return ChatEvent(
            name = name,
            seq = (obj["seq"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull(),
            sessionId = payload.str("session_id") ?: obj.str("session_id"),
            messageId = messageId?.takeIf { it.length <= MAX_ID_CHARS },
            parentMessageId = (payload.str("reply_to_message_id") ?: payload.str("parent_message_id"))
                ?.takeIf { it.length <= MAX_ID_CHARS },
            taskId = payload.str("task_id")?.takeIf { it.length <= MAX_ID_CHARS },
            role = payload.str("role"),
            text = if (name == "delta.text_append") payload.str("text")?.let { stripControls(it) } else null,
            finalText = finalText,
            displayTextReady = (payload["display_text_ready"] as? JsonPrimitive)
                ?.contentOrNull != "false",
            activityCode = payload.str("activity_code"),
            activityText = payload.str("activity_text")?.let { stripControls(it) },
            status = payload.str("status"),
            errorText = payload.str("error") ?: payload.str("error_message") ?: payload.str("message"),
        )
    }

    /**
     * Separa a pergunta ao dono do texto da resposta: a última linha que
     * começa com [QUESTION_MARKER] vira a pergunta e sai da resposta.
     * Sem marcador (ou marcador sem pergunta) devolve (texto, null).
     */
    fun extractQuestion(answer: String): Pair<String, String?> {
        val lines = answer.lines()
        val idx = lines.indexOfLast { it.trimStart().startsWith(QUESTION_MARKER) }
        if (idx < 0) return answer to null
        val question = lines[idx].trimStart().removePrefix(QUESTION_MARKER).trim()
        if (question.isBlank()) return answer to null
        val rest = (lines.subList(0, idx) + lines.subList(idx + 1, lines.size))
            .joinToString("\n").trim()
        return rest to question
    }

    /** Progresso não limpa portão/pergunta de WAITING_OWNER nem ressuscita terminal. */
    fun progress(task: Task, note: String): Task = when {
        task.terminal -> task
        task.state == State.WAITING_OWNER -> task.copy(progress = note)
        else -> task.copy(state = State.RUNNING, progress = note, question = null, gate = null)
    }

    /**
     * Fecha o turno com o texto acumulado da resposta: marcador de pergunta
     * vira WAITING_OWNER (portão classificado localmente), texto sem
     * marcador vira DONE, texto vazio é recusado (FAILED nomeado, nunca
     * DONE). WAITING_OWNER/terminal não fecham por aqui — quem fecha é a
     * resposta do dono (follow-up) ou cancelamento.
     */
    fun finishWithAnswer(task: Task, answer: String): Task {
        if (task.terminal || task.state == State.WAITING_OWNER) return task
        val (text, question) = extractQuestion(answer.trim())
        return when {
            question != null -> task.copy(
                state = State.WAITING_OWNER, question = question, gate = gateOf(question),
                answer = text.takeIf { it.isNotBlank() }, progress = null,
            )
            text.isBlank() -> task.copy(
                state = State.FAILED, error = "resposta final vazia recusada", question = null, gate = null,
                failureStage = FailureStage.RESPOSTA_FINAL_VAZIA,
            )
            else -> task.copy(state = State.DONE, answer = text, question = null, gate = null, progress = null)
        }
    }

    /** Falha reportada pelo Shaun (task.status terminal de falha). Terminal não muda. */
    fun failedByShaun(task: Task, error: String): Task =
        if (task.terminal) task else task.copy(
            state = State.FAILED, error = error, question = null, gate = null,
            failureStage = FailureStage.EVENTO_FAILED,
        )

    fun markSent(task: Task): Task =
        if (task.state == State.QUEUED) task.copy(state = State.SENT) else task

    /** Cancelar depois de terminal não desfaz nada; antes, encerra e eventos seguintes são ignorados. */
    fun cancel(task: Task): Task =
        if (task.terminal) task else task.copy(state = State.CANCELLED, question = null, gate = null)

    /**
     * Timeout honesto: o desfecho é desconhecido (pode ter chegado/terminado
     * do outro lado), nunca "não foi feito". A retomada é pela mesma side
     * chat ([Task.sessionId]), com o mesmo taskId.
     */
    fun timeout(task: Task): Task {
        if (task.terminal) return task
        val where = when (task.state) {
            State.QUEUED -> "não saiu do aparelho"
            State.SENT -> "não sei se chegou ao Shaun"
            State.WAITING_OWNER -> "esperando o dono; o Shaun pode seguir esperando na side chat"
            else -> "não sei se terminou"
        }
        return task.copy(
            state = State.FAILED, question = null, gate = null,
            failureStage = FailureStage.PRAZO_ESGOTADO,
            error = "tempo esgotado ($where); retome pela mesma conversa ${task.sessionId}",
        )
    }

    /**
     * Link caiu no meio: mesmo desfecho honesto do timeout, nomeando a queda.
     * [detail] é o fato nomeado de quem viu a queda (ex.: o código do reset
     * que o servidor mandou); sem ele, a etapa é a queda genérica da sessão.
     */
    fun linkDown(
        task: Task,
        stage: FailureStage = FailureStage.LINK_CAIU,
        detail: String? = null,
    ): Task {
        if (task.terminal) return task
        val where = if (task.state == State.SENT) "não sei se chegou ao Shaun" else "não sei se terminou"
        val named = detail?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""
        return task.copy(
            state = State.FAILED, question = null, gate = null,
            failureStage = stage,
            error = "link caiu no meio$named ($where); retome pela mesma conversa ${task.sessionId}",
        )
    }

    /**
     * Resposta do dono a uma pergunta. Pergunta de portão (pagamento, senha…)
     * NUNCA se responde pelo link: devolve null e a tarefa segue esperando o
     * dono agir no aparelho — o mesmo desenho do answer_task atual. Resposta
     * que ela mesma é de portão ("pode pagar") também não sobe.
     */
    fun ownerAnswer(task: Task, text: String): Task? {
        if (task.state != State.WAITING_OWNER) return null
        if (task.gate != null) return null
        if (text.isBlank() || gateOf(text) != null) return null
        return task.copy(state = State.RUNNING, progress = "dono respondeu", question = null)
    }
}
