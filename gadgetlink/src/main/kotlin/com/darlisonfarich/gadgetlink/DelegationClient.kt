package com.darlisonfarich.gadgetlink

import com.darlisonfarich.gadgetlink.noise.Header
import com.darlisonfarich.gadgetlink.noise.ResetCode
import com.darlisonfarich.gadgetlink.noise.StreamSink
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Fiação da delegação (build 79): liga o contrato [Delegation] na sessão
 * Noise REGISTRADA, no desenho provado do SDK (send_and_wait):
 *
 * 1. Abre POST /chat/subscribe (NDJSON) ANTES de enviar — é por ele que a
 *    resposta desce. 404 = side chat nova: a mensagem sobe primeiro (cria a
 *    chat) e o subscribe reabre depois do ACK.
 * 2. POST /chat/stream devolve só o ACK JSON e fecha: valida HTTP 200 exato
 *    + result.message_id e vincula a resposta a essa mensagem. O fim do
 *    stream do ACK NÃO fecha a tarefa (era a causa raiz da build 78:
 *    SENT -> FAILED no mesmo segundo).
 * 3. Eventos reais do subscribe ({type:event,event:…,payload,seq}) acumulam
 *    o texto (delta.text_append/delta.message_done/message.assistant),
 *    progresso (agent.status) e fecham em task.status terminal ou
 *    idle + quiet ([quietMs] sem evento após a resposta pronta). Replay
 *    (seq repetido, turno anterior aposentado, outra session_id, resposta
 *    de outra mensagem) é descartado; status sem vínculo nenhum só conta
 *    depois de atividade vinculada do turno (nossa message.user/reply).
 * 4. Não existe evento question: WAITING_OWNER só pelo marcador explícito
 *    [Delegation.QUESTION_MARKER] no texto ou portão local. Resposta do dono
 *    é um novo send_chat na mesma side chat (subscribe antes, de novo).
 *
 * Callback síncrono dentro de open() (head/ACK/reset antes de open retornar
 * o id) nunca é sobrescrito: SENT é publicado antes de abrir qualquer
 * stream, e o id que volta depois de um fechamento síncrono é resetado em
 * vez de virar stream vazado (bug FAILED->SENT da bancada da build 78).
 *
 * Deadline e cancelamento resetam os dois streams de verdade
 * ([Transport.reset]); link caído no meio fecha com desfecho honesto
 * ("não sei se chegou/terminou"), retomável pela mesma side chat
 * ([retry], mesmo taskId).
 */
class DelegationClient(
    /** A sessão registrada de agora, ou null sem link registrado. */
    private val transport: () -> Transport?,
    /** device_id do aparelho (homelink-…); vazio = não sobe. */
    private val deviceId: () -> String?,
    private val scheduler: Scheduler,
    private val deadlineMs: Long = DEFAULT_DEADLINE_MS,
    /** Silêncio após resposta pronta + idle (ou graça após task terminal) pra fechar. */
    private val quietMs: Long = DEFAULT_QUIET_MS,
    private val newTaskId: () -> String = { UUID.randomUUID().toString() },
    private val newRequestId: () -> String = { UUID.randomUUID().toString() },
    private val onUpdate: (Delegation.Task) -> Unit = {},
) {
    /** O pedaço da sessão registrada que a delegação usa: POST genérico na sessão. */
    interface Transport {
        /** openRequest POST [path] com [headers] e [body]; id do stream, ou null se a sessão não está ativa. */
        fun open(path: String, headers: List<Header>, body: ByteArray, sink: StreamSink): Long?
        /** resetStream do stream aberto (cancelamento/timeout/fechamento). */
        fun reset(streamId: Long)
    }

    fun interface Cancellable {
        fun cancel()
    }

    fun interface Scheduler {
        fun schedule(delayMs: Long, task: () -> Unit): Cancellable
    }

    companion object {
        /** Tarefa delegada sem desfecho em 10 min fecha honesta (timeout), com reset dos streams. */
        const val DEFAULT_DEADLINE_MS = 10 * 60_000L

        /** Idle + 3 s de silêncio após a resposta pronta fecha DONE (REPLY_QUIET_S do SDK). */
        const val DEFAULT_QUIET_MS = 3_000L
        private const val MAX_LINE_BYTES = 256 * 1024
        private const val MAX_ACK_BYTES = 256 * 1024
        private const val MAX_ANSWER_CHARS = 64 * 1024
        private const val MAX_HELD_EVENTS = 64
        private const val MAX_REPLIES = 32
        private const val APP_ID = "musegadget"
        private val TERMINAL_TASK_STATUSES = setOf("completed", "failed", "errored", "cancelled", "canceled")
        private val FAILED_TASK_STATUSES = setOf("failed", "errored", "cancelled", "canceled")

        /** Headers do subscribe, como o SDK: JSON + NDJSON + x-request-id novo + x-app-id. */
        fun subscribeHeaders(requestId: String): List<Header> = listOf(
            Header("Content-Type", "application/json"),
            Header("Accept", "application/x-ndjson"),
            Header("x-request-id", requestId),
            Header("x-app-id", APP_ID),
        )

        /** Headers do envio (send_chat do SDK): JSON + x-request-id novo + x-app-id. */
        fun chatHeaders(requestId: String): List<Header> = listOf(
            Header("Content-Type", "application/json"),
            Header("x-request-id", requestId),
            Header("x-app-id", APP_ID),
        )
    }

    private enum class SubscribePhase { NONE, EXPECT_HEAD, OPEN, CLOSED }

    private class Reply(var text: String = "", var done: Boolean = false)

    private var task: Delegation.Task? = null

    /** Geração do turno: callback de turno fechado/substituído é ignorado. */
    private var gen = 0
    private var activeTransport: Transport? = null
    private var deadline: Cancellable? = null
    private var quiet: Cancellable? = null

    // Streams do turno.
    private var subscribeId: Long? = null
    private var ackId: Long? = null
    private var subscribePhase = SubscribePhase.NONE
    private var subscribeOpenSeq = 0
    private var ackOpenSeq = 0
    private var chatOpened = false
    private var pendingChatBody: ByteArray? = null

    // ACK.
    private var ackStatus: Int? = null
    private var ackEnded = false
    private var ackDone = false
    private val ackBody = ByteArrayOutputStream()
    private var ackedIds: Set<String> = emptySet()

    // Turno no subscribe.
    private var freshChat = false
    private var afterNote = false
    /**
     * Atividade vinculada deste turno já desceu (nossa message.user ou reply nossa): só depois
     * dela um status sem vínculo nenhum (sem pai/message_id/task_id) conta como nosso. Antes,
     * é replay do turno anterior (ou estado inicial) e não fecha o turno novo — era o furo do
     * crítico: idle/failed de replay contava sempre e fechava o turno recém-aberto.
     */
    private var turnLinked = false
    private var busy = false
    private var sawIdle = false
    private var taskFinished = false
    private val replies = LinkedHashMap<String, Reply>()
    private val ignoredMessageIds = LinkedHashSet<String>()
    private val runningTaskIds = LinkedHashSet<String>()
    private val observedTaskIds = LinkedHashSet<String>()
    private val held = mutableListOf<Delegation.ChatEvent>()
    private var heldTextChars = 0
    private var lastSeq = 0L
    private var lastRowSeq = 0L
    private val pendingBytes = ByteArrayOutputStream()
    private var lastPublishedAnswerLen = -1

    /** IDs de turnos anteriores da mesma tarefa: replay deles nunca vira resposta nova. */
    private val retiredIds = LinkedHashSet<String>()

    // O que desceu no subscribe desta tentativa, só contagem e forma (nunca
    // conteúdo): separa "nada chegou" de "chegou em outro formato" quando o
    // stream termina sem resposta. Zerado a cada envio.
    private var lastSubscribeStatus: Int? = null
    private var bytesReceived = 0L
    private var ignoredLines = 0
    private val ignoredShapes = LinkedHashSet<String>()

    @Synchronized fun current(): Delegation.Task? = task

    /** Há link registrado pra delegar agora. */
    fun available(): Boolean = transport() != null && !deviceId().isNullOrBlank()

    /**
     * Delega [goal]. Objetivo de portão não sobe (WAITING_OWNER nomeado);
     * sem link, falha nomeada sem fingir envio. Uma tarefa ativa por vez:
     * com uma em andamento, devolve ela sem abrir outra.
     */
    @Synchronized fun start(goal: String): Delegation.Task {
        task?.takeIf { !it.terminal }?.let { return it }
        val fresh = Delegation.begin(Delegation.Task(taskId = newTaskId(), goal = goal.trim()))
        if (fresh.taskId != task?.taskId) retiredIds.clear()
        task = fresh
        if (fresh.state == Delegation.State.WAITING_OWNER) return publish(fresh)
        return send(fresh) { Delegation.chatRequestBody(it, deviceId().orEmpty()) }
    }

    /** Retoma a tarefa que falhou (timeout/link) pela MESMA side chat: mesmo taskId, objetivo de novo. */
    @Synchronized fun retry(): Delegation.Task? {
        val failed = task?.takeIf { it.state == Delegation.State.FAILED } ?: return task
        val again = Delegation.begin(
            Delegation.Task(taskId = failed.taskId, goal = failed.goal),
        )
        task = again
        if (again.state == Delegation.State.WAITING_OWNER) return publish(again)
        return send(again) { Delegation.chatRequestBody(it, deviceId().orEmpty()) }
    }

    /**
     * Resposta do dono a pergunta sem portão: novo send_chat na mesma side
     * chat (subscribe antes do envio, como sempre). Portão (pergunta ou
     * resposta) devolve false e nada sobe pelo link.
     */
    @Synchronized fun answer(text: String): Boolean {
        val waiting = task ?: return false
        val answered = Delegation.ownerAnswer(waiting, text.trim()) ?: return false
        val sent = send(answered) { Delegation.answerRequestBody(waiting, deviceId().orEmpty(), text.trim()) }
        return sent.state != Delegation.State.FAILED
    }

    /** Cancela: timers fora, reset nos streams abertos, estado CANCELLED. */
    @Synchronized fun cancel(): Delegation.Task? {
        val current = task ?: return null
        if (current.terminal) return current
        gen++
        resetStreams()
        return publish(Delegation.cancel(withPartial(current)))
    }

    /** A sessão registrada caiu: desfecho honesto, nunca "não foi feito". */
    @Synchronized fun onLinkDown() {
        val current = task ?: return
        if (current.terminal) return
        gen++
        // Link morto: os ids não são resetados (a próxima sessão pode reusar
        // o número); só esquecidos.
        subscribeId = null; ackId = null; subscribePhase = SubscribePhase.CLOSED
        publish(Delegation.linkDown(withPartial(current)))
    }

    private fun resetTurn() {
        subscribeId = null; ackId = null
        subscribePhase = SubscribePhase.NONE
        chatOpened = false; pendingChatBody = null
        ackStatus = null; ackEnded = false; ackDone = false
        ackBody.reset(); ackedIds = emptySet()
        freshChat = false; afterNote = false; turnLinked = false
        busy = false; sawIdle = false; taskFinished = false
        replies.clear(); ignoredMessageIds.clear()
        runningTaskIds.clear(); observedTaskIds.clear()
        held.clear(); heldTextChars = 0
        lastSeq = 0; lastRowSeq = 0
        pendingBytes.reset()
        lastPublishedAnswerLen = -1
        lastSubscribeStatus = null; bytesReceived = 0; ignoredLines = 0; ignoredShapes.clear()
    }

    private fun send(base: Delegation.Task, bodyOf: (Delegation.Task) -> ByteArray): Delegation.Task {
        gen++
        resetTurn()
        fun failed(stage: Delegation.FailureStage, error: String) = publish(
            base.copy(state = Delegation.State.FAILED, question = null, gate = null, failureStage = stage, error = error),
        )
        val device = deviceId()
        if (device.isNullOrBlank()) {
            return failed(Delegation.FailureStage.DEVICE_ID, "deviceId vazio: delegação não subiu")
        }
        val link = transport() ?: return failed(
            Delegation.FailureStage.LINK_NAO_REGISTRADO, "link não registrado: delegação não subiu",
        )
        val body = try {
            bodyOf(base)
        } catch (e: Throwable) {
            // Recusa do contrato (IllegalArgumentException) ou defeito nosso:
            // os dois fecham nomeados, nenhum sobe como exceção muda pro chamador.
            return failed(
                Delegation.FailureStage.MONTAR_PEDIDO,
                "pedido recusado antes de subir (${DelegationLog.exceptionSummary(e)})",
            )
        }
        activeTransport = link
        pendingChatBody = body
        // SENT antes de abrir qualquer stream: callback síncrono dentro de
        // open() avança o estado pra frente e nunca é sobrescrito por um
        // SENT atrasado (FAILED->SENT da bancada).
        publish(
            base.copy(
                state = Delegation.State.SENT, question = null, gate = null,
                error = null, failureStage = null,
            ),
        )
        armDeadline()
        openSubscribe()
        return task ?: base
    }

    /** Abre (ou reabre, após ACK em side chat nova) o subscribe. Chamado sob o monitor. */
    private fun openSubscribe() {
        val current = task ?: return
        if (current.terminal || current.state == Delegation.State.WAITING_OWNER) return
        val link = activeTransport ?: return
        subscribePhase = SubscribePhase.EXPECT_HEAD
        val seq = ++subscribeOpenSeq
        val genAtOpen = gen
        val id = try {
            link.open(
                Delegation.SUBSCRIBE_PATH, subscribeHeaders(newRequestId()),
                Delegation.subscribeBody(current), subscribeSink(genAtOpen, seq),
            )
        } catch (e: Throwable) {
            failOpen(Delegation.SUBSCRIBE_PATH, "exceção ao abrir: nada subiu (${DelegationLog.exceptionSummary(e)})")
            return
        }
        if (id == null) {
            failOpen(Delegation.SUBSCRIBE_PATH, "sessão não aceitou abrir (open devolveu null: sessão não ativa ou envio recusado): nada subiu")
            return
        }
        val now = task
        if (seq != subscribeOpenSeq || gen != genAtOpen || now == null || now.terminal ||
            now.state == Delegation.State.WAITING_OWNER || subscribePhase == SubscribePhase.CLOSED
        ) {
            // Fechou (ou reabriu) sincronicamente dentro do open: este id é
            // de um stream já encerrado/substituído, reseta pra não vazar.
            runCatching { link.reset(id) }
            return
        }
        subscribeId = id
    }

    /** Envia a mensagem (POST /chat/stream, só ACK). Chamado sob o monitor. */
    private fun openChat() {
        val current = task ?: return
        if (current.terminal || current.state == Delegation.State.WAITING_OWNER || chatOpened) return
        val link = activeTransport ?: return
        val body = pendingChatBody ?: return
        chatOpened = true
        val seq = ++ackOpenSeq
        val genAtOpen = gen
        val id = try {
            link.open(Delegation.CHAT_PATH, chatHeaders(newRequestId()), body, ackSink(genAtOpen, seq))
        } catch (e: Throwable) {
            failOpen(Delegation.CHAT_PATH, "exceção ao enviar: não sei se chegou (${DelegationLog.exceptionSummary(e)})")
            return
        }
        if (id == null) {
            failOpen(Delegation.CHAT_PATH, "sessão não aceitou enviar (open devolveu null): nada subiu")
            return
        }
        val now = task
        if (seq != ackOpenSeq || gen != genAtOpen || now == null || now.terminal ||
            now.state == Delegation.State.WAITING_OWNER
        ) {
            if (!ackEnded) runCatching { link.reset(id) }
            return
        }
        if (!ackEnded) ackId = id
    }

    private fun failOpen(path: String, detail: String) {
        val current = task ?: return
        if (current.terminal) return
        publish(
            current.copy(
                state = Delegation.State.FAILED, question = null, gate = null,
                failureStage = Delegation.FailureStage.ABRIR_STREAM,
                error = "não consegui abrir o stream $path: $detail",
            ),
        )
    }

    private fun armDeadline() {
        deadline?.cancel()
        val genAtArm = gen
        deadline = scheduler.schedule(deadlineMs) {
            synchronized(this) {
                if (gen != genAtArm) return@synchronized
                val current = task ?: return@synchronized
                if (current.terminal || current.state == Delegation.State.WAITING_OWNER) return@synchronized
                gen++
                resetStreams()
                publish(Delegation.timeout(withPartial(current)))
            }
        }
    }

    private fun publish(next: Delegation.Task): Delegation.Task {
        task = next
        if (next.terminal || next.state == Delegation.State.WAITING_OWNER) {
            // Turno encerrado (ou esperando o dono): timers fora, streams
            // resetados, ids aposentados contra replay, callbacks tardios
            // ignorados pela geração.
            deadline?.cancel(); deadline = null
            quiet?.cancel(); quiet = null
            retireTurnIds()
            resetStreams()
            gen++
        }
        onUpdate(next)
        return next
    }

    private fun retireTurnIds() {
        retiredIds += ackedIds
        retiredIds += replies.keys
        retiredIds += observedTaskIds
        while (retiredIds.size > 512) retiredIds.remove(retiredIds.first())
    }

    private fun resetStreams() {
        val sub = subscribeId; val ack = ackId
        subscribeId = null; ackId = null
        if (subscribePhase != SubscribePhase.CLOSED) subscribePhase = SubscribePhase.CLOSED
        val link = activeTransport ?: return
        sub?.let { runCatching { link.reset(it) } }
        ack?.let { runCatching { link.reset(it) } }
    }

    private fun answerText(): String =
        replies.values.map { it.text.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")

    private fun withPartial(current: Delegation.Task): Delegation.Task {
        val partial = answerText()
        return if (partial.isBlank() || !current.answer.isNullOrBlank()) current
        else current.copy(answer = partial)
    }

    private fun fail(next: Delegation.Task) {
        if (task?.terminal == true) return
        publish(withPartial(next))
    }

    // ---- subscribe ----------------------------------------------------------

    private fun subscribeSink(sinkGen: Int, sinkSeq: Int) = object : StreamSink {
        override fun onResponse(status: Int, body: ByteArray, end: Boolean) {
            synchronized(this@DelegationClient) {
                if (sinkGen != gen || sinkSeq != subscribeOpenSeq) return
                val current = task ?: return
                if (current.terminal || current.state == Delegation.State.WAITING_OWNER) return
                if (subscribePhase == SubscribePhase.OPEN) {
                    feedSubscribe(body, end)
                    return
                }
                if (subscribePhase != SubscribePhase.EXPECT_HEAD) return
                lastSubscribeStatus = status
                when {
                    status in 200..299 -> {
                        subscribePhase = SubscribePhase.OPEN
                        // Eventos que já vieram no head são pré-ACK: ficam
                        // segurados até o ACK vincular a mensagem.
                        if (body.isNotEmpty()) feedSubscribe(body, false)
                        if (task?.terminal == true || task?.state == Delegation.State.WAITING_OWNER) return
                        if (end) {
                            subscribePhase = SubscribePhase.CLOSED
                            subscribeEnded()
                            return
                        }
                        if (!chatOpened) openChat()
                    }
                    status == 404 && !chatOpened && !ackDone -> {
                        // Side chat nova: a mensagem cria a chat; o subscribe
                        // reabre depois do ACK. Este stream 404 fecha aqui
                        // (síncrono: o id ainda nem voltou, quem reseta é o
                        // pós-open; assíncrono: reseta agora pra não vazar).
                        freshChat = true
                        subscribePhase = SubscribePhase.CLOSED
                        val deadId = subscribeId
                        subscribeId = null
                        deadId?.let { id -> runCatching { activeTransport?.reset(id) } }
                        openChat()
                    }
                    else -> {
                        subscribePhase = SubscribePhase.CLOSED
                        fail(
                            current.copy(
                                state = Delegation.State.FAILED, question = null, gate = null,
                                failureStage = Delegation.FailureStage.RESPOSTA_HTTP,
                                error = DelegationLog.httpRefusal(status, body, end, Delegation.SUBSCRIBE_PATH) +
                                    if (chatOpened) "" else "; a mensagem não foi enviada",
                            ),
                        )
                    }
                }
            }
        }

        override fun onBody(data: ByteArray, end: Boolean) {
            synchronized(this@DelegationClient) {
                if (sinkGen != gen || sinkSeq != subscribeOpenSeq) return
                val current = task ?: return
                if (current.terminal || current.state == Delegation.State.WAITING_OWNER) return
                if (subscribePhase != SubscribePhase.OPEN) {
                    if (subscribePhase == SubscribePhase.EXPECT_HEAD) {
                        subscribePhase = SubscribePhase.CLOSED
                        fail(
                            current.copy(
                                state = Delegation.State.FAILED, question = null, gate = null,
                                failureStage = Delegation.FailureStage.STREAM_SEM_RESPOSTA,
                                error = "subscribe mandou corpo antes do head HTTP: a mensagem não foi enviada",
                            ),
                        )
                    }
                    return
                }
                feedSubscribe(data, end)
            }
        }

        override fun onReset(code: ResetCode, reason: String) {
            synchronized(this@DelegationClient) {
                if (sinkGen != gen || sinkSeq != subscribeOpenSeq) return
                val current = task ?: return
                if (current.terminal || current.state == Delegation.State.WAITING_OWNER) return
                if (subscribePhase == SubscribePhase.CLOSED) return
                subscribePhase = SubscribePhase.CLOSED
                val detail = "reset ${code.name} no ${Delegation.SUBSCRIBE_PATH}" +
                    reason.takeIf { it.isNotBlank() }?.let { " (${DelegationLog.safe(it, 80)})" }.orEmpty()
                if (!chatOpened) {
                    fail(
                        current.copy(
                            state = Delegation.State.FAILED, question = null, gate = null,
                            failureStage = Delegation.FailureStage.RESET_DO_STREAM,
                            error = "link caiu antes do envio ($detail): nada subiu",
                        ),
                    )
                } else if (answerReady()) {
                    finishTurn()
                } else {
                    fail(Delegation.linkDown(current, Delegation.FailureStage.RESET_DO_STREAM, detail))
                }
            }
        }
    }

    /** Pedaços do subscribe: linhas NDJSON (bytes, pra não quebrar UTF-8 no meio). Sob o monitor. */
    private fun feedSubscribe(data: ByteArray, end: Boolean) {
        bytesReceived += data.size
        pendingBytes.write(data)
        val buf = pendingBytes.toByteArray()
        pendingBytes.reset()
        var offset = 0
        while (true) {
            var nl = -1
            for (i in offset until buf.size) {
                if (buf[i] == '\n'.code.toByte()) { nl = i; break }
            }
            if (nl < 0) {
                if (buf.size - offset > MAX_LINE_BYTES) {
                    subscribePhase = SubscribePhase.CLOSED
                    val current = task ?: return
                    fail(
                        current.copy(
                            state = Delegation.State.FAILED, question = null, gate = null,
                            failureStage = Delegation.FailureStage.EVENTO_INVALIDO,
                            error = "evento do subscribe maior que 256 KiB sem quebra de linha: turno abandonado",
                        ),
                    )
                    return
                }
                pendingBytes.write(buf, offset, buf.size - offset)
                break
            }
            val line = buf.copyOfRange(offset, nl).toString(Charsets.UTF_8).trimEnd('\r')
            offset = nl + 1
            consumeLine(line)
            val now = task ?: return
            if (now.terminal || now.state == Delegation.State.WAITING_OWNER) return
        }
        if (!end) return
        subscribePhase = SubscribePhase.CLOSED
        val rest = pendingBytes.toString(Charsets.UTF_8).trim()
        pendingBytes.reset()
        if (rest.isNotEmpty()) consumeLine(rest)
        val now = task ?: return
        if (now.terminal || now.state == Delegation.State.WAITING_OWNER) return
        subscribeEnded()
    }

    /** Subscribe fechou (fim de stream) sem fechar o turno antes. Sob o monitor. */
    private fun subscribeEnded() {
        val current = task ?: return
        if (current.terminal || current.state == Delegation.State.WAITING_OWNER) return
        when {
            !chatOpened -> fail(
                current.copy(
                    state = Delegation.State.FAILED, question = null, gate = null,
                    failureStage = Delegation.FailureStage.STREAM_SEM_RESPOSTA,
                    error = "subscribe fechou antes do envio (${streamSummary()}): a mensagem não foi enviada",
                ),
            )
            answerReady() -> finishTurn()
            else -> fail(
                current.copy(
                    state = Delegation.State.FAILED, question = null, gate = null,
                    failureStage = Delegation.FailureStage.STREAM_SEM_RESPOSTA,
                    error = "subscribe terminou sem resposta completa do Shaun (${streamSummary()}); " +
                        "retome pela mesma conversa ${current.sessionId}",
                ),
            )
        }
    }

    /** Contagem e forma do que desceu, sem conteúdo: status, bytes e linhas ignoradas. */
    private fun streamSummary(): String {
        val status = lastSubscribeStatus?.let { "HTTP $it" } ?: "sem status HTTP"
        val ignored = if (ignoredLines == 0) "" else
            ", $ignoredLines linha(s) em formato desconhecido ignorada(s)" +
                ignoredShapes.takeIf { it.isNotEmpty() }
                    ?.joinToString("; ", " [", "]")?.let { " $it" }.orEmpty()
        return "$status, $bytesReceived bytes recebidos$ignored"
    }

    private fun consumeLine(line: String) {
        if (line.isBlank()) return
        val current = task ?: return
        val event = Delegation.parseChatEvent(line)
        if (event == null) {
            // JSON de outro formato: ignora (não vira resposta), mas conta e
            // guarda a forma — se o stream fechar vazio, o motivo diz que
            // algo desceu e em que formato, sem logar valores.
            ignoredLines++
            if (ignoredShapes.size < 4) DelegationLog.shapeOf(line)?.let { ignoredShapes += it }
            return
        }
        // Replay: seq repetido/atrasado cai. Linhas de mensagem têm seq
        // próprio, separado dos eventos ao vivo (SDK _ReplyReader).
        event.seq?.let { seq ->
            if (event.isMessageRow) {
                if (seq <= lastRowSeq) return
                lastRowSeq = seq
            } else {
                if (seq <= lastSeq) return
                lastSeq = seq
            }
        }
        // Outra side chat nunca entra, mesmo no nosso subscribe.
        if (event.sessionId != null && event.sessionId != current.sessionId) return
        // Turno anterior da mesma tarefa (replay na retomada/follow-up).
        if (event.messageId != null && event.messageId in retiredIds) return
        if (event.taskId != null && event.taskId in retiredIds) return
        if (!ackDone) {
            // Antes do ACK não dá pra vincular: segura (limitado) e roteia
            // quando o ACK nomear a nossa mensagem. Cheio, descarta progresso
            // (status/início) — nunca falha o turno por excesso pré-ACK: a
            // resposta essencial expulsa progresso segurado pra caber.
            holdBeforeAck(event)
            return
        }
        route(event)
    }

    /** Progresso descartável no held pré-ACK: status e início de mensagem, nunca a resposta. */
    private fun isHeldProgress(event: Delegation.ChatEvent): Boolean =
        event.name == "agent.status" || event.name == "delta.message_start" ||
            (event.name == "task.status" && event.status == "running")

    private fun heldChars(event: Delegation.ChatEvent): Int =
        (event.text?.length ?: 0) + (event.finalText?.length ?: 0)

    /**
     * Segura evento pré-ACK com teto ([MAX_HELD_EVENTS]/[MAX_ANSWER_CHARS]) sem nunca falhar o
     * turno: progresso que chega com o held cheio cai; evento essencial expulsa o progresso mais
     * antigo (depois o não-essencial mais antigo, preservando a nossa message.user, que abre o
     * turno) até caber; se mesmo assim não couber, o próprio evento cai. Sob o monitor.
     */
    private fun holdBeforeAck(event: Delegation.ChatEvent) {
        val chars = heldChars(event)
        fun fits() = held.size < MAX_HELD_EVENTS && heldTextChars + chars <= MAX_ANSWER_CHARS
        if (!fits()) {
            if (isHeldProgress(event)) return
            while (!fits()) {
                val evictAt = held.indexOfFirst { isHeldProgress(it) }
                    .takeIf { it >= 0 }
                    ?: held.indexOfFirst { it.name != "message.user" }.takeIf { it >= 0 }
                    ?: return // só sobrou a nossa mensagem: o evento novo cai, o turno não
                heldTextChars -= heldChars(held.removeAt(evictAt))
            }
        }
        held += event
        heldTextChars += chars
    }

    /** Roteia um evento já vinculado ao ACK: só o que segue a nossa mensagem conta. Sob o monitor. */
    private fun route(event: Delegation.ChatEvent) {
        val current = task ?: return
        if (current.terminal || current.state == Delegation.State.WAITING_OWNER) return
        if (event.name == "message.user") {
            // A nossa mensagem abre a resposta; outra mensagem do usuário fecha.
            val ours = event.messageId != null && event.messageId in ackedIds
            if (ours) {
                if (!afterNote) {
                    // Abertura do turno: idle/busy de replay ou de estado inicial não valem
                    // pra este turno — zeram aqui, só contam os que descerem daqui pra frente.
                    sawIdle = false
                    busy = false
                }
                turnLinked = true
            } else {
                // Turno de outro usuário no meio: status sem vínculo volta a não contar até
                // atividade vinculada nossa (reply com pai nosso) reabrir o vínculo.
                turnLinked = false
            }
            afterNote = ours
            return
        }
        val parent = event.parentMessageId
        val linked = (parent != null && (parent in ackedIds || parent in replies)) ||
            (event.messageId != null && event.messageId in replies) ||
            (event.taskId != null && event.taskId in runningTaskIds)
        val counts = if (event.name == "agent.status" || event.name == "task.status") {
            // Status vinculado conta pelo vínculo. Status sem vínculo nenhum (sem
            // pai/message_id; task_id novo é a tarefa se anunciando) só conta depois de
            // atividade vinculada do turno (nossa message.user/reply): antes disso é replay
            // do turno anterior e não fecha o turno novo (furo do crítico, build 79).
            // Status com pai ou message_id estrangeiro nunca conta.
            linked || (turnLinked && parent == null && event.messageId == null)
        } else {
            afterNote || linked
        }
        if (!counts) return
        when (event.name) {
            "delta.message_start", "delta.text_append", "delta.message_done", "message.assistant" ->
                onMessage(event)
            "agent.status" -> onAgentStatus(event)
            "task.status" -> onTaskStatus(event)
            else -> {
                ignoredLines++
                if (ignoredShapes.size < 4) ignoredShapes += "event=${event.name}"
            }
        }
    }

    private fun onMessage(event: Delegation.ChatEvent) {
        val current = task ?: return
        val messageId = event.messageId ?: return
        if (event.role == "user") return
        if (messageId in ignoredMessageIds) return
        val parent = event.parentMessageId
        if (parent != null && parent !in ackedIds && parent !in replies && parent != messageId) {
            // Resposta de outra mensagem: ignora esta e tudo dela depois.
            if (messageId !in replies) {
                ignoredMessageIds += messageId
                while (ignoredMessageIds.size > 256) ignoredMessageIds.remove(ignoredMessageIds.first())
            }
            return
        }
        val reply = replies[messageId] ?: run {
            if (replies.size >= MAX_REPLIES) {
                fail(
                    current.copy(
                        state = Delegation.State.FAILED, question = null, gate = null,
                        failureStage = Delegation.FailureStage.EVENTO_INVALIDO,
                        error = "respostas demais do Shaun num turno só: turno abandonado",
                    ),
                )
                return
            }
            Reply().also { replies[messageId] = it }
        }
        // Reply nossa é atividade vinculada do turno: daqui pra frente, status sem vínculo
        // (idle/terminal) conta como nosso.
        turnLinked = true
        cancelQuiet()
        when (event.name) {
            "delta.text_append" -> {
                if (!reply.done && !event.text.isNullOrEmpty()) {
                    reply.text += event.text
                    if (answerText().length > MAX_ANSWER_CHARS) {
                        fail(
                            current.copy(
                                state = Delegation.State.FAILED, question = null, gate = null,
                                failureStage = Delegation.FailureStage.EVENTO_INVALIDO,
                                error = "resposta do Shaun maior que 64 KiB: turno abandonado",
                            ),
                        )
                        return
                    }
                }
                publishAnswerProgress()
            }
            "delta.message_done", "message.assistant" -> {
                event.finalText?.let { reply.text = it }
                if (event.name == "delta.message_done" || event.displayTextReady) reply.done = true
                publishAnswerProgress(force = true)
            }
            else -> publishRunning(current.progress ?: "Shaun trabalhando…")
        }
        checkComplete()
    }

    private fun onAgentStatus(event: Delegation.ChatEvent) {
        val current = task ?: return
        val code = event.activityCode
        if (code != null) {
            busy = code.isNotEmpty() && code != "online" && code != "idle" && code !in TERMINAL_TASK_STATUSES
            if (code == "idle" || code == "online") sawIdle = true
        }
        cancelQuiet()
        val note = event.activityText?.takeIf { it.isNotBlank() }?.trim()?.take(200)
            ?: code?.takeIf { it.isNotBlank() }
        if (note != null && !answerReady()) publishRunning(note)
        checkComplete()
    }

    private fun onTaskStatus(event: Delegation.ChatEvent) {
        val current = task ?: return
        val status = event.status ?: return
        event.taskId?.let { observedTaskIds += it }
        when {
            status == "running" -> {
                event.taskId?.let { runningTaskIds += it }
                taskFinished = false
                busy = true
                cancelQuiet()
                publishRunning(current.progress ?: "Shaun trabalhando…")
            }
            status in TERMINAL_TASK_STATUSES -> {
                // Terminal de tarefa que nunca vimos rodar e sem vínculo com
                // a nossa mensagem é replay de outro turno: não fecha este.
                val parent = event.parentMessageId
                val linked = (parent != null && (parent in ackedIds || parent in replies)) ||
                    (event.messageId != null && event.messageId in replies)
                if (event.taskId != null && event.taskId !in runningTaskIds && !linked) return
                event.taskId?.let { runningTaskIds.remove(it) }
                if (runningTaskIds.isNotEmpty()) return
                taskFinished = true
                busy = false
                cancelQuiet()
                if (status in FAILED_TASK_STATUSES) {
                    val detail = event.errorText?.takeIf { it.isNotBlank() }
                        ?.let { " (${DelegationLog.safe(it, 120)})" }.orEmpty()
                    fail(
                        Delegation.failedByShaun(
                            current,
                            "Shaun reportou falha na tarefa (task.status=$status)$detail; " +
                                "retome pela mesma conversa ${current.sessionId}",
                        ),
                    )
                } else {
                    checkComplete()
                }
            }
            else -> {
                busy = status != "idle"
                if (status == "idle") sawIdle = true
                cancelQuiet()
                checkComplete()
            }
        }
    }

    private fun answerReady(): Boolean =
        replies.isNotEmpty() && replies.values.all { it.done } && answerText().isNotBlank()

    /**
     * Fecha o turno quando dá: task.status terminal com resposta pronta
     * fecha na hora; sem terminal, idle + quiet fecha; terminal sem texto
     * espera a graça do quiet por texto atrasado antes de falhar nomeado.
     */
    private fun checkComplete() {
        val current = task ?: return
        if (current.terminal || current.state == Delegation.State.WAITING_OWNER || !ackDone) return
        when {
            taskFinished && answerReady() -> finishTurn()
            taskFinished -> armQuiet()
            answerReady() && !busy && sawIdle -> armQuiet()
        }
    }

    private fun armQuiet() {
        if (quiet != null) return
        val genAtArm = gen
        quiet = scheduler.schedule(quietMs) {
            synchronized(this) {
                quiet = null
                if (gen != genAtArm) return@synchronized
                val current = task ?: return@synchronized
                if (current.terminal || current.state == Delegation.State.WAITING_OWNER) return@synchronized
                when {
                    answerText().isNotBlank() && (taskFinished || (answerReady() && !busy && sawIdle)) ->
                        finishTurn()
                    taskFinished -> fail(
                        current.copy(
                            state = Delegation.State.FAILED, question = null, gate = null,
                            failureStage = Delegation.FailureStage.STREAM_SEM_RESPOSTA,
                            error = "tarefa terminou sem resposta do Shaun (${streamSummary()}); " +
                                "retome pela mesma conversa ${current.sessionId}",
                        ),
                    )
                }
            }
        }
    }

    private fun cancelQuiet() {
        quiet?.cancel()
        quiet = null
    }

    private fun finishTurn() {
        val current = task ?: return
        if (current.terminal || current.state == Delegation.State.WAITING_OWNER) return
        publish(Delegation.finishWithAnswer(current, answerText()))
    }

    private fun publishRunning(note: String) {
        val current = task ?: return
        if (current.terminal || current.state == Delegation.State.WAITING_OWNER) return
        val next = Delegation.progress(current, note)
        if (next != current) publish(next)
    }

    /** Progresso com o texto acumulado a cada delta (o log deduplica no Hub). */
    private fun publishAnswerProgress(force: Boolean = false) {
        val current = task ?: return
        if (current.terminal || current.state == Delegation.State.WAITING_OWNER) return
        val answer = answerText()
        if (!force && answer.length == lastPublishedAnswerLen && current.answer == answer) return
        lastPublishedAnswerLen = answer.length
        val note = answer.lines().lastOrNull { it.isNotBlank() }?.trim()?.take(200)
            ?: current.progress ?: "Shaun trabalhando…"
        publish(
            Delegation.progress(current, note).copy(answer = answer.takeIf { it.isNotBlank() }),
        )
    }

    // ---- ACK do envio ---------------------------------------------------------

    private fun ackSink(sinkGen: Int, sinkSeq: Int) = object : StreamSink {
        override fun onResponse(status: Int, body: ByteArray, end: Boolean) {
            synchronized(this@DelegationClient) {
                if (sinkGen != gen || sinkSeq != ackOpenSeq) return
                val current = task ?: return
                if (current.terminal || current.state == Delegation.State.WAITING_OWNER) return
                ackStatus = status
                when {
                    status == 200 -> {
                        appendAck(body)
                        if (end) ackComplete()
                    }
                    status in 200..299 -> fail(
                        current.copy(
                            state = Delegation.State.FAILED, question = null, gate = null,
                            failureStage = Delegation.FailureStage.ACK_INVALIDO,
                            error = "ACK inesperado do ${Delegation.CHAT_PATH}: HTTP $status (esperado 200 exato); " +
                                "não sei se a tarefa foi aceita",
                        ),
                    )
                    else -> fail(
                        current.copy(
                            state = Delegation.State.FAILED, question = null, gate = null,
                            failureStage = Delegation.FailureStage.RESPOSTA_HTTP,
                            error = DelegationLog.httpRefusal(status, body, end, Delegation.CHAT_PATH),
                        ),
                    )
                }
            }
        }

        override fun onBody(data: ByteArray, end: Boolean) {
            synchronized(this@DelegationClient) {
                if (sinkGen != gen || sinkSeq != ackOpenSeq) return
                val current = task ?: return
                if (current.terminal || current.state == Delegation.State.WAITING_OWNER) return
                if (ackStatus != 200) {
                    if (ackStatus == null) {
                        fail(
                            current.copy(
                                state = Delegation.State.FAILED, question = null, gate = null,
                                failureStage = Delegation.FailureStage.ACK_INVALIDO,
                                error = "ACK do ${Delegation.CHAT_PATH} mandou corpo antes do head HTTP; " +
                                    "não sei se a tarefa foi aceita",
                            ),
                        )
                    }
                    return
                }
                appendAck(data)
                if (end) ackComplete()
            }
        }

        override fun onReset(code: ResetCode, reason: String) {
            synchronized(this@DelegationClient) {
                if (sinkGen != gen || sinkSeq != ackOpenSeq || ackDone) return
                val current = task ?: return
                if (current.terminal || current.state == Delegation.State.WAITING_OWNER) return
                val detail = "reset ${code.name} no ${Delegation.CHAT_PATH} (ACK)" +
                    reason.takeIf { it.isNotBlank() }?.let { " (${DelegationLog.safe(it, 80)})" }.orEmpty()
                fail(Delegation.linkDown(current, Delegation.FailureStage.RESET_DO_STREAM, detail))
            }
        }
    }

    private fun appendAck(data: ByteArray) {
        if (ackBody.size() + data.size > MAX_ACK_BYTES) {
            val current = task ?: return
            fail(
                current.copy(
                    state = Delegation.State.FAILED, question = null, gate = null,
                    failureStage = Delegation.FailureStage.ACK_INVALIDO,
                    error = "ACK do ${Delegation.CHAT_PATH} maior que 256 KiB; não sei se a tarefa foi aceita",
                ),
            )
            return
        }
        ackBody.write(data)
    }

    /**
     * Fim do stream do ACK: valida e vincula — NÃO fecha a tarefa. A
     * resposta segue descendo pelo subscribe (reaberto aqui se a side chat
     * era nova). Sob o monitor.
     */
    private fun ackComplete() {
        val current = task ?: return
        if (current.terminal || current.state == Delegation.State.WAITING_OWNER || ackDone) return
        ackEnded = true
        ackId = null
        val body = ackBody.toByteArray()
        val ack = Delegation.parseAck(body)
        if (ack == null) {
            val shape = DelegationLog.shapeOf(body.toString(Charsets.UTF_8))
                ?.let { " [$it]" }.orEmpty()
            fail(
                current.copy(
                    state = Delegation.State.FAILED, question = null, gate = null,
                    failureStage = Delegation.FailureStage.ACK_INVALIDO,
                    error = "ACK do ${Delegation.CHAT_PATH} sem result.message_id " +
                        "(${body.size} bytes$shape); não sei se a tarefa foi aceita",
                ),
            )
            return
        }
        if (ack.sessionId != null && ack.sessionId != current.sessionId) {
            fail(
                current.copy(
                    state = Delegation.State.FAILED, question = null, gate = null,
                    failureStage = Delegation.FailureStage.ACK_INVALIDO,
                    error = "ACK do ${Delegation.CHAT_PATH} de outra side chat; a resposta não se vincula a esta tarefa",
                ),
            )
            return
        }
        ackDone = true
        ackedIds = ack.userMessageIds
        // Chat nova: a reply conta pela posição (afterNote), mas status sem vínculo continua
        // esperando atividade vinculada (message.user/reply) — idle inicial do subscribe
        // reaberto não fecha o turno antes da resposta.
        if (freshChat) afterNote = true
        publishRunning("Shaun recebeu a tarefa…")
        // Eventos segurados de antes do ACK, agora vinculados.
        val pending = held.toList()
        held.clear(); heldTextChars = 0
        for (event in pending) {
            route(event)
            val now = task ?: return
            if (now.terminal || now.state == Delegation.State.WAITING_OWNER) return
        }
        if (freshChat && subscribePhase == SubscribePhase.CLOSED) {
            // Side chat criada pela mensagem: agora o subscribe abre.
            openSubscribe()
            val now = task ?: return
            if (now.terminal || now.state == Delegation.State.WAITING_OWNER) return
        }
        checkComplete()
    }
}
