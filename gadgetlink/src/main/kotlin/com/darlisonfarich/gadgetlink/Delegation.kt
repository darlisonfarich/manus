package com.darlisonfarich.gadgetlink

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
 * Este arquivo é o CONTRATO puro (sem rede, sem Android): monta os pedidos,
 * lê os eventos que descem e guarda o estado da tarefa com os portões.
 * Quem liga isto na sessão é [DelegationClient] (fiação), fora daqui.
 *
 * Endurecido na revisão da build 78 (crítico): o objetivo é classificado
 * antes de subir, os verbos dos portões são amplos em PT (paga/compra/
 * transfere/manda pro Luan/exclui/código/token/aprova não passam), Progress
 * não limpa portão, Final não fecha tarefa esperando o dono, final vazio é
 * recusado, taskId é sanitizado e deviceId vazio não sobe.
 */
object Delegation {
    const val CHAT_PATH = "/chat/stream"
    const val MARKER = "[delegacao-manus v1]"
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

    sealed interface Event {
        data class Progress(val note: String) : Event
        data class Question(val text: String, val gate: Gate?) : Event
        data class Final(val answer: String) : Event
        data class Failed(val error: String) : Event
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
        }
        return body("$MARKER $inner", task, deviceId)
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

    /**
     * Lê um evento NDJSON que desceu no stream. Linha desconhecida/malformada
     * = null (ignora, nunca quebra). Final/pergunta/progresso vazios também
     * são null: final vazio não fecha tarefa como DONE.
     */
    fun parseEvent(line: String): Event? {
        val obj: JsonObject = try {
            Json.parseToJsonElement(line.trim()).jsonObject
        } catch (_: Throwable) {
            return null
        }
        val type = (obj["type"] as? JsonPrimitive)?.contentOrNull ?: return null
        val text = (obj["text"] ?: obj["answer"] ?: obj["content"])
            ?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        return when (type) {
            "progress" -> text.takeIf { it.isNotBlank() }?.let { Event.Progress(it) }
            "question" -> text.takeIf { it.isNotBlank() }?.let { Event.Question(it, gateOf(it)) }
            "final" -> text.takeIf { it.isNotBlank() }?.let { Event.Final(it) }
            "failed" -> Event.Failed(text.ifBlank { "falhou sem detalhe" })
            else -> null
        }
    }

    /**
     * Aplica um evento. Tarefa terminal não muda mais (final duplicado/
     * atrasado é ignorado). Progress NÃO limpa portão nem pergunta de uma
     * tarefa WAITING_OWNER, e Final NÃO fecha WAITING_OWNER sem o dono —
     * quem fecha é a resposta dele (sem portão) ou o cancelamento/timeout.
     */
    fun apply(task: Task, event: Event): Task {
        if (task.terminal) return task
        return when (event) {
            is Event.Progress ->
                if (task.state == State.WAITING_OWNER) task.copy(progress = event.note)
                else task.copy(state = State.RUNNING, progress = event.note, question = null, gate = null)
            is Event.Question ->
                if (event.text.isBlank()) task
                else task.copy(state = State.WAITING_OWNER, question = event.text, gate = event.gate ?: gateOf(event.text))
            is Event.Final -> when {
                task.state == State.WAITING_OWNER -> task
                event.answer.isBlank() -> task.copy(
                    state = State.FAILED, error = "resposta final vazia recusada", question = null, gate = null,
                    failureStage = FailureStage.RESPOSTA_FINAL_VAZIA,
                )
                else -> task.copy(state = State.DONE, answer = event.answer, question = null, gate = null)
            }
            is Event.Failed -> task.copy(
                state = State.FAILED, error = event.error, question = null, gate = null,
                failureStage = FailureStage.EVENTO_FAILED,
            )
        }
    }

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
