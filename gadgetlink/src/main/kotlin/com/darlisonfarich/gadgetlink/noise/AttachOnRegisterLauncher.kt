package com.darlisonfarich.gadgetlink.noise

import com.darlisonfarich.gadgetlink.Vm
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Build 78 (delegação Mika -> Shaun): anexa o [SessionLauncher.Handle] da sessão quando ela
 * registra ([onAttach]) e desanexa quando ela cai ([onDetach]), repassando os eventos a quem
 * chamou. Mora aqui, e não no serviço Android, para o caminho ser testável na JVM.
 *
 * O handle é nullable de propósito: o delegate pode entregar o fim SÍNCRONO, dentro do
 * [launch] e antes de ele retornar — é o que o [OkHttpLinkLauncher] faz quando o noiseHost
 * salvo é inválido (`onOutcome(CLOSED)` na hora, sem conectar). Nesse ponto o handle ainda
 * não existe para quem chamou; lê-lo de um `lateinit` derrubava o processo com
 * UninitializedPropertyAccessException em vez da queda graciosa. Aqui, fim antes do handle =
 * nada anexado, nada desanexado, evento repassado. Registro que chegue antes do retorno
 * (delegate síncrono) anexa assim que o handle aparece, uma vez só; sessão que registrou e
 * já caiu antes do retorno nunca anexa.
 */
class AttachOnRegisterLauncher(
    private val delegate: SessionLauncher,
    private val onAttach: (SessionLauncher.Handle) -> Unit,
    private val onDetach: (SessionLauncher.Handle) -> Unit,
) : SessionLauncher {
    override fun launch(vm: Vm, pairing: PairingRecord, events: SessionLauncher.Events): SessionLauncher.Handle {
        val handle = AtomicReference<SessionLauncher.Handle?>(null)
        val registered = AtomicBoolean(false)
        val ended = AtomicBoolean(false)
        val attached = AtomicBoolean(false)

        fun attachOnce() {
            val current = handle.get() ?: return
            if (attached.compareAndSet(false, true)) onAttach(current)
        }

        val launched = delegate.launch(vm, pairing, object : SessionLauncher.Events {
            override fun onRegistered() {
                registered.set(true)
                attachOnce()
                events.onRegistered()
            }

            override fun onEnded(outcome: LinkOutcome, lastedMs: Long) {
                ended.set(true)
                handle.get()?.let(onDetach)
                events.onEnded(outcome, lastedMs)
            }
        })
        handle.set(launched)
        // Registro entregue antes de o handle existir: anexa agora (se a sessão não já caiu).
        if (registered.get() && !ended.get()) attachOnce()
        return launched
    }
}
