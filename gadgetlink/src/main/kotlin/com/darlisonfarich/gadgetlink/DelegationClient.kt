package com.darlisonfarich.gadgetlink

import com.darlisonfarich.gadgetlink.noise.Header
import com.darlisonfarich.gadgetlink.noise.ResetCode
import com.darlisonfarich.gadgetlink.noise.StreamSink
import java.util.UUID

/**
 * Fiação da delegação (build 78): liga o contrato [Delegation] na sessão
 * Noise REGISTRADA — [Transport.open] é o `LinkSession.openRequest(POST,
 * /chat/stream, …)` da sessão que já existe, e o sink alimenta
 * [Delegation.parseEvent]/[Delegation.apply]. Nenhum canal novo, nenhuma
 * chave no aparelho: o Shaun responde no próprio stream e comanda a mão de
 * volta pelos phone.* de sempre.
 *
 * O formato que desce ainda não foi provado ao vivo com a conta do dono
 * (receita, item 3): o sink aceita NDJSON do contrato
 * (progress/question/final/failed) E texto puro em pedaços — texto puro
 * acumula como progresso e, no fim do stream, vira a resposta final.
 * Stream que termina sem resposta nenhuma é falha nomeada, nunca DONE.
 *
 * Deadline e cancelamento resetam o stream de verdade ([Transport.reset]);
 * link caído no meio fecha com desfecho honesto ("não sei se chegou/
 * terminou"), retomável pela mesma side chat ([retry], mesmo taskId).
 * Resposta do dono sem portão é transmitida de verdade, como nova mensagem
 * /chat/stream na mesma side chat; resposta de portão não transmite nada.
 */
class DelegationClient(
    /** A sessão registrada de agora, ou null sem link registrado. */
    private val transport: () -> Transport?,
    /** device_id do aparelho (homelink-…); vazio = não sobe. */
    private val deviceId: () -> String?,
    private val scheduler: Scheduler,
    private val deadlineMs: Long = DEFAULT_DEADLINE_MS,
    private val newTaskId: () -> String = { UUID.randomUUID().toString() },
    private val onUpdate: (Delegation.Task) -> Unit = {},
) {
    /** O pedaço da sessão registrada que a delegação usa. */
    interface Transport {
        /** openRequest POST /chat/stream; id do stream, ou null se a sessão não está ativa. */
        fun open(body: ByteArray, sink: StreamSink): Long?
        /** resetStream do stream aberto (cancelamento/timeout). */
        fun reset(streamId: Long)
    }

    fun interface Cancellable {
        fun cancel()
    }

    fun interface Scheduler {
        fun schedule(delayMs: Long, task: () -> Unit): Cancellable
    }

    companion object {
        /** Tarefa delegada sem desfecho em 10 min fecha honesta (timeout), com reset do stream. */
        const val DEFAULT_DEADLINE_MS = 10 * 60_000L
        private const val MAX_LINE_CHARS = 256 * 1024
        private const val MAX_ANSWER_CHARS = 64 * 1024
        val JSON_HEADERS: List<Header> = listOf(Header("Content-Type", "application/json; charset=utf-8"))
    }

    private var task: Delegation.Task? = null
    private var streamId: Long? = null
    private var deadline: Cancellable? = null
    private val pendingLine = StringBuilder()
    private val plainText = StringBuilder()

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
        task = fresh
        plainText.clear(); pendingLine.clear()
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
        plainText.clear(); pendingLine.clear()
        if (again.state == Delegation.State.WAITING_OWNER) return publish(again)
        return send(again) { Delegation.chatRequestBody(it, deviceId().orEmpty()) }
    }

    /**
     * Resposta do dono a pergunta sem portão: transmitida de verdade na
     * mesma side chat. Portão (pergunta ou resposta) devolve false e nada
     * sobe pelo link.
     */
    @Synchronized fun answer(text: String): Boolean {
        val waiting = task ?: return false
        val answered = Delegation.ownerAnswer(waiting, text.trim()) ?: return false
        plainText.clear(); pendingLine.clear()
        val sent = send(answered) { Delegation.answerRequestBody(waiting, deviceId().orEmpty(), text.trim()) }
        return sent.state != Delegation.State.FAILED
    }

    /** Cancela: deadline fora, resetStream no stream aberto, estado CANCELLED. */
    @Synchronized fun cancel(): Delegation.Task? {
        val current = task ?: return null
        if (current.terminal) return current
        deadline?.cancel(); deadline = null
        streamId?.let { id -> runCatching { transport()?.reset(id) } }
        streamId = null
        return publish(Delegation.cancel(current))
    }

    /** A sessão registrada caiu: desfecho honesto, nunca "não foi feito". */
    @Synchronized fun onLinkDown() {
        val current = task ?: return
        if (current.terminal) return
        deadline?.cancel(); deadline = null
        streamId = null
        publish(Delegation.linkDown(current))
    }

    private fun send(base: Delegation.Task, bodyOf: (Delegation.Task) -> ByteArray): Delegation.Task {
        val device = deviceId()
        if (device.isNullOrBlank()) {
            return publish(base.copy(state = Delegation.State.FAILED, error = "deviceId vazio: delegação não subiu"))
        }
        val link = transport() ?: return publish(
            base.copy(state = Delegation.State.FAILED, error = "link não registrado: delegação não subiu"),
        )
        val body = try {
            bodyOf(base)
        } catch (e: IllegalArgumentException) {
            return publish(base.copy(state = Delegation.State.FAILED, error = e.message ?: "pedido recusado"))
        }
        val id = try {
            link.open(body, sink)
        } catch (_: Throwable) {
            null
        } ?: return publish(
            base.copy(state = Delegation.State.FAILED, error = "não consegui abrir o stream /chat/stream: nada subiu"),
        )
        streamId = id
        armDeadline()
        return publish(Delegation.markSent(base).copy(state = Delegation.State.SENT))
    }

    private fun armDeadline() {
        deadline?.cancel()
        deadline = scheduler.schedule(deadlineMs) {
            synchronized(this) {
                val current = task ?: return@synchronized
                if (current.terminal) return@synchronized
                streamId?.let { id -> runCatching { transport()?.reset(id) } }
                streamId = null
                publish(Delegation.timeout(current))
            }
        }
    }

    private fun publish(next: Delegation.Task): Delegation.Task {
        task = next
        if (next.terminal) {
            deadline?.cancel(); deadline = null
            streamId = null
        }
        onUpdate(next)
        return next
    }

    private val sink = object : StreamSink {
        override fun onResponse(status: Int, body: ByteArray, end: Boolean) {
            synchronized(this@DelegationClient) {
                val current = task ?: return
                if (current.terminal) return
                if (status !in 200..299) {
                    publish(
                        current.copy(
                            state = Delegation.State.FAILED, question = null, gate = null,
                            error = "Shaun recusou a delegação (HTTP $status no /chat/stream)",
                        ),
                    )
                    return
                }
                feed(body, end)
            }
        }

        override fun onBody(data: ByteArray, end: Boolean) {
            synchronized(this@DelegationClient) { feed(data, end) }
        }

        override fun onReset(code: ResetCode, reason: String) {
            synchronized(this@DelegationClient) {
                val current = task ?: return
                if (current.terminal) return
                publish(Delegation.linkDown(current))
            }
        }
    }

    /** Pedaços do stream: linhas NDJSON do contrato ou texto puro acumulado. Chamado sob o monitor. */
    private fun feed(data: ByteArray, end: Boolean) {
        var current = task ?: return
        if (current.terminal) return
        pendingLine.append(data.toString(Charsets.UTF_8))
        while (true) {
            val nl = pendingLine.indexOf('\n')
            if (nl < 0) break
            val line = pendingLine.substring(0, nl).trimEnd('\r')
            pendingLine.delete(0, nl + 1)
            current = consumeLine(current, line)
            if (current.terminal) {
                publish(current)
                return
            }
        }
        if (pendingLine.length > MAX_LINE_CHARS) {
            // Linha gigante sem quebra: texto puro longo, não NDJSON — acumula e segue.
            appendPlain(pendingLine.toString())
            pendingLine.clear()
        }
        if (!end) {
            if (current != task) publish(current)
            return
        }
        // Fim do stream: o resto é a última linha (ou o texto puro inteiro).
        val rest = pendingLine.toString()
        pendingLine.clear()
        if (rest.isNotBlank()) current = consumeLine(current, rest)
        if (current.terminal || current.state == Delegation.State.WAITING_OWNER) {
            // Pergunta pendente: o turno acabou, a tarefa espera o dono (deadline segue correndo).
            publish(current)
            return
        }
        val answer = plainText.toString().trim()
        publish(
            if (answer.isEmpty()) {
                current.copy(
                    state = Delegation.State.FAILED, question = null, gate = null,
                    error = "stream terminou sem resposta do Shaun",
                )
            } else {
                Delegation.apply(current, Delegation.Event.Final(answer))
            },
        )
    }

    private fun consumeLine(current: Delegation.Task, line: String): Delegation.Task {
        if (line.isBlank()) return current
        Delegation.parseEvent(line)?.let { return Delegation.apply(current, it) }
        if (line.trimStart().startsWith("{")) return current // JSON de outro formato: ignora, não vira resposta
        appendPlain(line)
        return Delegation.apply(current, Delegation.Event.Progress(line.take(200)))
    }

    private fun appendPlain(text: String) {
        if (plainText.length >= MAX_ANSWER_CHARS) return
        if (plainText.isNotEmpty() && !plainText.endsWith("\n")) plainText.append('\n')
        plainText.append(text.take(MAX_ANSWER_CHARS - plainText.length))
    }
}
