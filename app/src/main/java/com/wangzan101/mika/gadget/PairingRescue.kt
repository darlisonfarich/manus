package com.wangzan101.mika.gadget

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.darlisonfarich.gadgetlink.GadgetState
import com.darlisonfarich.gadgetlink.GadgetStateSnapshot
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Onde a cópia de resgate do link mora: um lugar que sobrevive a desinstalar o app. No app é a Block Store
 * ([BlockStoreVault]); nos testes, um falso. [read] e as escritas podem lançar (sem Google Play services, sem resposta
 * no prazo): quem chama trata como "indisponível", nunca como "não há cópia".
 */
internal interface RescueVault {
    val maxBytes: Int
    fun read(timeoutMs: Long): ByteArray?
    fun write(bytes: ByteArray)
    fun clear()
}

/**
 * O pareamento que não morre (build 58). A cada mudança do estado do link ([GadgetState] onChange) a cópia é regravada
 * ([mirror]); numa instalação limpa, antes de o link criar uma identidade nova, a cópia é trazida de volta
 * ([restoreThen]) e o link religa sozinho na primeira abertura do app ([onAppStart]).
 *
 * Tudo fica na linha `link: rescue …` do log do link, em vocabulário fixo, sem token nem conteúdo.
 */
internal object PairingRescue {
    /** O resultado de uma tentativa de trazer a cópia de volta, em uma palavra para o log. */
    enum class Outcome(val word: String) {
        RESTORED("restored"), NO_COPY("no_copy"), LOCAL_STATE("local_state"), INVALID("invalid"), UNAVAILABLE("unavailable"),
    }

    const val READ_TIMEOUT_MS = 5_000L

    /** Puro: traz a cópia de [vault] para [state] numa instalação limpa. */
    fun restore(state: GadgetState, vault: RescueVault, timeoutMs: Long = READ_TIMEOUT_MS): Outcome {
        if (!GadgetStateSnapshot.isFresh(state)) return Outcome.LOCAL_STATE
        val bytes = try {
            vault.read(timeoutMs)
        } catch (_: Exception) {
            return Outcome.UNAVAILABLE
        } ?: return Outcome.NO_COPY
        return when (GadgetStateSnapshot.restore(state, bytes)) {
            GadgetStateSnapshot.Restore.Restored -> Outcome.RESTORED
            GadgetStateSnapshot.Restore.LocalStateExists -> Outcome.LOCAL_STATE
            is GadgetStateSnapshot.Restore.Invalid -> Outcome.INVALID
        }
    }

    /**
     * Puro: regrava a cópia com o estado atual. Nada local → a cópia é apagada (o dono apagou o link: reinstalar não
     * pode trazê-lo de volta). Estado que não cabe nem enxuto → a cópia anterior fica e o log diz `too_big`.
     */
    fun mirrorOnce(state: GadgetState, vault: RescueVault): String = try {
        if (GadgetStateSnapshot.isFresh(state)) {
            vault.clear()
            "cleared"
        } else {
            val bytes = GadgetStateSnapshot.capture(state, vault.maxBytes)
            if (bytes == null) "too_big" else {
                vault.write(bytes)
                "stored"
            }
        }
    } catch (e: Exception) {
        "unavailable"
    }

    // -- No app ----------------------------------------------------------------------------------------
    //
    // Ordem que protege a cópia: enquanto a cópia não teve a chance de voltar nesta execução, o espelho NÃO grava
    // (uma identidade nova criada por engano apagaria a cópia boa). "Teve a chance" = havia estado local na abertura,
    // ou uma tentativa de restaurar terminou com resposta do cofre. Cofre que não respondeu (sem Google Play services,
    // prazo estourado) não conta: a próxima abertura tenta de novo e nada é apagado.

    @Volatile internal var vaultFactory: (Context) -> RescueVault = { BlockStoreVault(it) }

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "gadget-rescue").apply { isDaemon = true } }
    private val main by lazy { Handler(Looper.getMainLooper()) }
    /** Como um resultado volta para a thread principal; os testes rodam direto. */
    @Volatile internal var post: (() -> Unit) -> Unit = { main.post(it) }
    private val mirrorQueued = AtomicBoolean(false)
    private val lock = Any()
    private var settled = false
    /** Já houve uma tentativa nesta execução, com ou sem resposta do cofre: o link não espera de novo. */
    private var attempted = false
    private var running = false
    private val waiting = mutableListOf<() -> Unit>()
    @Volatile private var lastMirror: String? = null

    private fun state(context: Context) = GadgetState(GadgetLink.stateDir(context))

    /** O link precisa esperar [restoreThen] antes de criar uma identidade (instalação limpa, cópia ainda não buscada). */
    fun pending(context: Context): Boolean = pending(GadgetLink.stateDir(context.applicationContext))

    /**
     * Uma tentativa só por execução: cofre que não responde (sem Google Play services, prazo estourado) não pode
     * segurar o link, senão begin → restoreThen → begin viraria um laço e o link nunca subiria.
     */
    internal fun pending(dir: File): Boolean = synchronized(lock) {
        running || (!settled && !attempted && GadgetStateSnapshot.isFresh(GadgetState(dir)))
    }

    /**
     * Fora da thread principal: traz a cópia (espera limitada), grava no log e então roda [then] na thread principal
     * com o resultado. Quem chama enquanto uma tentativa corre espera a mesma (recebe null); sem nada pendente, [then]
     * roda logo com null.
     */
    fun restoreThen(context: Context, then: (Outcome?) -> Unit) {
        val app = context.applicationContext
        restoreThen(GadgetLink.stateDir(app), { vaultFactory(app) }, then)
    }

    internal fun restoreThen(dir: File, vault: () -> RescueVault, then: (Outcome?) -> Unit) {
        synchronized(lock) {
            if (running) { waiting += { then(null) }; return }
            if (settled || attempted || !GadgetStateSnapshot.isFresh(GadgetState(dir))) {
                if (!GadgetStateSnapshot.isFresh(GadgetState(dir))) settled = true
                post { then(null) }
                return
            }
            running = true
        }
        worker.execute {
            val outcome = runCatching { restore(GadgetState(dir), vault()) }.getOrDefault(Outcome.UNAVAILABLE)
            runCatching { GadgetLink.log("link: rescue ${outcome.word}") }
            val queued = synchronized(lock) {
                running = false
                attempted = true
                if (outcome != Outcome.UNAVAILABLE) settled = true
                waiting.toList().also { waiting.clear() }
            }
            post {
                runCatching { then(outcome) }
                queued.forEach { runCatching(it) }
            }
            // A cópia teve sua chance: daqui em diante ela acompanha o estado local.
            if (outcome != Outcome.UNAVAILABLE) mirrorDir(dir, vault)
        }
    }

    /**
     * Primeira abertura depois de reinstalar (ou de apagar os dados): o Android não manda boot nem "atualizado" para um
     * app recém-instalado, então é aqui que a cópia volta e o link religa sozinho, como depois de um boot. Chamar no
     * começo do Application.onCreate, antes de qualquer coisa tocar no estado do link.
     */
    fun onAppStart(context: Context) {
        val app = context.applicationContext
        val fresh = GadgetStateSnapshot.isFresh(state(app))
        if (!fresh) {
            seed(GadgetLink.stateDir(app)) { vaultFactory(app) }
            return
        }
        restoreThen(app) { outcome ->
            if (outcome == Outcome.RESTORED) GadgetLink.resumeLinkAfterBoot(app, "reinstall")
        }
    }

    /**
     * Já havia estado do link na abertura: a cópia passa a acompanhar o estado e é gravada agora. Uma atualização do
     * app não muda o estado, então sem isto não haveria cópia até o próximo giro do token, e desinstalar logo depois
     * de atualizar voltaria sem nada (o Diagnóstico da 0.1.57 mostrou isso: nenhuma linha `rescue copy`).
     */
    internal fun seed(dir: File, vault: () -> RescueVault) {
        synchronized(lock) { settled = true }
        mirrorDir(dir, vault)
    }

    /** Depois de cada mudança do estado do link: regrava a cópia (a última vence), sem segurar quem gravou. */
    fun mirror(context: Context) {
        val app = context.applicationContext
        mirrorDir(GadgetLink.stateDir(app)) { vaultFactory(app) }
    }

    internal fun mirrorDir(dir: File, vault: () -> RescueVault) {
        if (!synchronized(lock) { settled && !running }) return
        if (!mirrorQueued.compareAndSet(false, true)) return
        worker.execute {
            mirrorQueued.set(false)
            val word = runCatching { mirrorOnce(GadgetState(dir), vault()) }.getOrDefault("unavailable")
            // Só as mudanças de resultado vão para o log: o giro do token não enche a lista de eventos.
            if (word != lastMirror) {
                lastMirror = word
                runCatching { GadgetLink.log("link: rescue copy $word") }
            }
        }
    }

    /** Testes: espera o que já está na fila do trabalhador. */
    internal fun awaitIdle() {
        worker.submit {}.get(5, TimeUnit.SECONDS)
    }

    /** Testes: volta ao estado de um processo recém-aberto. */
    internal fun resetForTest() {
        awaitIdle()
        synchronized(lock) {
            settled = false
            attempted = false
            running = false
            waiting.clear()
        }
        lastMirror = null
    }
}
