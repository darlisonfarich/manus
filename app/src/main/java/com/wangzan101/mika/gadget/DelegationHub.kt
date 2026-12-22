package com.wangzan101.mika.gadget

import com.darlisonfarich.gadgetlink.Delegation
import com.darlisonfarich.gadgetlink.DelegationClient
import com.darlisonfarich.gadgetlink.DelegationLog
import com.darlisonfarich.gadgetlink.noise.SessionLauncher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Delegação Mika -> Shaun no aparelho (build 78): o ponto único que a
 * cápsula, o chat e o cartão da aba Conectar usam. O transporte é a sessão
 * Noise registrada de agora ([attach], chamado pelo GadgetConnectService
 * quando o link.register fecha; [detach] quando a sessão cai, fechando a
 * tarefa com desfecho honesto). Sem sessão registrada, [available] é falso
 * e quem chama mantém o comportamento antigo (sem modelo local, bloqueia).
 */
object DelegationHub {
    private val _task = MutableStateFlow<Delegation.Task?>(null)
    val task: StateFlow<Delegation.Task?> = _task

    @Volatile private var handle: SessionLauncher.Handle? = null
    @Volatile private var deviceId: String? = null

    private val schedulerExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "manus-delegacao").apply { isDaemon = true }
    }

    @Volatile private var lastLogged: String? = null

    private val client = DelegationClient(
        transport = {
            handle?.let { h ->
                object : DelegationClient.Transport {
                    override fun open(
                        path: String,
                        headers: List<com.darlisonfarich.gadgetlink.noise.Header>,
                        body: ByteArray,
                        sink: com.darlisonfarich.gadgetlink.noise.StreamSink,
                    ) = h.openChatRequest(path, headers, body, sink)
                    override fun reset(streamId: Long) { h.resetChatStream(streamId) }
                }
            }
        },
        deviceId = { deviceId },
        scheduler = { delayMs, task ->
            val future = schedulerExecutor.schedule(Runnable { task() }, delayMs, TimeUnit.MILLISECONDS)
            DelegationClient.Cancellable { future.cancel(false) }
        },
        onUpdate = { next ->
            _task.value = next
            // FAILED com etapa + motivo resumido (DelegationLog): a linha só
            // com o estado era o diagnóstico mudo da build 78. Progresso em
            // delta não vira linha nova: só mudança de estado/portão/falha.
            val line = DelegationLog.line(next)
            if (line != lastLogged) {
                lastLogged = line
                GadgetLink.log(line)
            }
        },
    )

    /** Sessão registrada de pé: delegação pode subir por ela. */
    internal fun attach(handle: SessionLauncher.Handle, deviceId: String) {
        this.handle = handle
        this.deviceId = deviceId
    }

    /** Sessão caiu: tarefa em andamento fecha honesta (não sei se chegou/terminou). */
    internal fun detach(handle: SessionLauncher.Handle) {
        if (this.handle !== handle) return
        this.handle = null
        client.onLinkDown()
    }

    /** Rodada6-1: teardown derruba o handle atual sob o lock do gate (detach da geração
     * morta seria ignorado e deixaria handle zumbi). */
    internal fun detachCurrent() {
        if (handle == null) return
        handle = null
        client.onLinkDown()
    }

    fun available(): Boolean = client.available()

    fun start(goal: String): Delegation.Task = client.start(goal)

    fun answer(text: String): Boolean = client.answer(text)

    fun cancel(): Delegation.Task? = client.cancel()

    fun retry(): Delegation.Task? = client.retry()
}
