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
        /** Build 65 (revisão): a cópia do ajudante foi apagada porque esta instalação desfez o link. */
        CLEARED("cleared_unlinked"),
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
    private val retryTimer = Executors.newSingleThreadScheduledExecutor { Thread(it, "gadget-rescue-retry").apply { isDaemon = true } }
    private val main by lazy { Handler(Looper.getMainLooper()) }
    /** Como um resultado volta para a thread principal; os testes rodam direto. */
    @Volatile internal var post: (() -> Unit) -> Unit = { main.post(it) }
    private val mirrorQueued = AtomicBoolean(false)
    private val lock = Any()
    private var settled = false
    /** Já houve uma tentativa nesta execução, com ou sem resposta do cofre: o link não espera de novo. */
    private var attempted = false
    private var running = false
    private var unavailableRetries = 0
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
            blockStoreWord = outcome.word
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
            // Build 86: UNAVAILABLE tem retry com backoff (antes: só na próxima abertura/helper).
            if (outcome == Outcome.UNAVAILABLE && unavailableRetries < 5) {
                unavailableRetries++
                val delay = 30_000L * unavailableRetries
                synchronized(lock) { attempted = false }
                retryTimer.schedule({ restoreThen(dir, vault) { } }, delay, TimeUnit.MILLISECONDS)
            } else if (outcome != Outcome.UNAVAILABLE) unavailableRetries = 0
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
        mirrorHelperDir(GadgetLink.stateDir(app), { helperVaultFactory(app) }, { markFactory(app) })
    }

    // -- Build 65: a segunda cópia, com o ajudante -----------------------------------------------------------------------
    //
    // A reinstalação de 03/12 voltou sem pareamento: a Block Store não devolveu nada (nunca provada neste aparelho) e o
    // motivo saiu do registro. A segunda cópia fica com o ajudante (shell), fora dos dados do app ([HelperRescueVault]).
    // Regras, para nunca trazer de volta o que não devia:
    //  - ela só guarda link PAREADO: a identidade nova e sem pareamento de uma reinstalação nunca a sobrescreve;
    //  - ela é apagada quando o pareamento some com o app aberto (o dono desfez o link, ou o Muse o recusou), então um
    //    link desfeito não volta;
    //  - ela volta só por cima de link SEM pareamento e com o pareamento por Bluetooth parado ([setupIdle]), e o link
    //    religa com a identidade trazida.

    @Volatile internal var helperVaultFactory: (Context) -> RescueVault = { HelperRescueVault(it) }
    @Volatile internal var markFactory: (Context) -> PairedMark = { PrefsPairedMark(it) }
    private val helperQueued = AtomicBoolean(false)
    @Volatile private var blockStoreWord: String? = null
    @Volatile private var helperWord: String? = null
    @Volatile private var helperAt: Long = 0L

    /**
     * "Esta instalação teve o link pareado" (revisão do PR 53): sobrevive ao processo morrer e só some com os dados do app.
     * Na memória do processo ela se perdia: o dono desfazia o link, o app morria antes de a limpeza chegar ao ajudante, e
     * a cópia do ajudante voltava por cima, desfazendo o desfazer. Com ela gravada, um link sem pareamento numa instalação
     * que JÁ teve pareamento é um link desfeito (a cópia é apagada, nunca trazida); sem ela, é uma instalação nova.
     */
    internal interface PairedMark {
        fun get(): Boolean?
        fun set(paired: Boolean)
    }

    private class PrefsPairedMark(context: Context) : PairedMark {
        private val prefs = context.applicationContext.getSharedPreferences("link_rescue", Context.MODE_PRIVATE)
        override fun get(): Boolean? = if (prefs.contains(KEY_PAIRED)) prefs.getBoolean(KEY_PAIRED, false) else null
        // Síncrono: a marca tem de estar no disco antes de qualquer outra coisa acontecer com a cópia.
        override fun set(paired: Boolean) { prefs.edit().putBoolean(KEY_PAIRED, paired).commit() }
    }

    private const val KEY_PAIRED = "installHadPairing"

    /**
     * Puro: acompanha a cópia do ajudante. Pareado: marca e grava. Sem pareamento numa instalação que já teve ([mark]):
     * apaga, e só desmarca depois de apagada (com o ajudante fora, a limpeza fica pendente para quando ele voltar). Sem
     * pareamento desde o começo (reinstalação, link nunca pareado): não toca, e a resposta é null.
     */
    fun mirrorHelperOnce(state: GadgetState, vault: RescueVault, mark: PairedMark): String? = try {
        when {
            GadgetStateSnapshot.isPaired(state) -> {
                mark.set(true)
                GadgetStateSnapshot.capture(state, vault.maxBytes)?.let { vault.write(it); "stored" } ?: "too_big"
            }
            mark.get() == true -> { vault.clear(); mark.set(false); "cleared" }
            else -> null
        }
    } catch (_: Exception) {
        "unavailable"
    }

    /**
     * Puro: o ajudante subiu e o link está sem pareamento. Instalação que já teve pareamento ([mark]): link desfeito, a
     * cópia é apagada ([Outcome.CLEARED]). Instalação nova: a cópia volta ([restoreFromHelperOnce]) e a marca é posta.
     */
    fun helperOnUnpaired(state: GadgetState, vault: RescueVault, mark: PairedMark): Outcome {
        if (GadgetStateSnapshot.isPaired(state)) return Outcome.LOCAL_STATE
        if (mark.get() == true) return try {
            vault.clear()
            mark.set(false)
            Outcome.CLEARED
        } catch (_: Exception) {
            Outcome.UNAVAILABLE
        }
        return restoreFromHelperOnce(state, vault).also { if (it == Outcome.RESTORED) mark.set(true) }
    }

    /** Puro: traz a cópia do ajudante para um link sem pareamento (ver [GadgetStateSnapshot.restoreOverUnpaired]). */
    fun restoreFromHelperOnce(state: GadgetState, vault: RescueVault): Outcome {
        if (GadgetStateSnapshot.isPaired(state)) return Outcome.LOCAL_STATE
        val bytes = try {
            vault.read(READ_TIMEOUT_MS)
        } catch (_: Exception) {
            return Outcome.UNAVAILABLE
        }?.takeIf { it.isNotEmpty() } ?: return Outcome.NO_COPY
        return when (GadgetStateSnapshot.restoreOverUnpaired(state, bytes)) {
            GadgetStateSnapshot.Restore.Restored -> Outcome.RESTORED
            GadgetStateSnapshot.Restore.LocalStateExists -> Outcome.LOCAL_STATE
            is GadgetStateSnapshot.Restore.Invalid -> Outcome.INVALID
        }
    }

    internal fun mirrorHelperDir(dir: File, vault: () -> RescueVault, mark: () -> PairedMark) {
        if (!helperQueued.compareAndSet(false, true)) return
        worker.execute {
            helperQueued.set(false)
            val word = runCatching { mirrorHelperOnce(GadgetState(dir), vault(), mark()) }.getOrDefault("unavailable")
            word?.let { noteHelper("copy $it") }
        }
    }

    /** O pareamento por Bluetooth não está em andamento: trocar a identidade agora não atrapalha o dono. */
    private fun setupIdle(): Boolean = GadgetLink.phase.value.let { it == GadgetLink.Phase.OFF || it == GadgetLink.Phase.ERROR }

    /**
     * O ajudante acabou de subir (ver MikaApp). Link pareado: a cópia dele é gravada agora (o token pode ter girado com o
     * ajudante fora). Sem pareamento e sem pareamento por Bluetooth em andamento: a cópia volta e o link religa sozinho.
     */
    fun onHelperUp(context: Context) {
        val app = context.applicationContext
        val dir = GadgetLink.stateDir(app)
        worker.execute {
            val state = GadgetState(dir)
            if (GadgetStateSnapshot.isPaired(state)) {
                mirrorHelperDir(dir, { helperVaultFactory(app) }, { markFactory(app) })
                return@execute
            }
            if (!setupIdle()) return@execute
            val outcome = runCatching { helperOnUnpaired(state, helperVaultFactory(app), markFactory(app)) }.getOrDefault(Outcome.UNAVAILABLE)
            noteHelper(outcome.word)
            if (outcome == Outcome.UNAVAILABLE) {
                retryTimer.schedule({ onHelperUp(app) }, 60_000L, TimeUnit.MILLISECONDS)
            }
            if (outcome == Outcome.RESTORED) {
                // A Block Store passa a acompanhar o gadget trazido.
                synchronized(lock) { settled = true }
                mirrorDir(dir) { vaultFactory(app) }
                post { runCatching { GadgetConnectService.restartAfterRescue(app) } }
            }
        }
    }

    private fun noteHelper(word: String) {
        val changed = word != helperWord
        helperWord = word
        helperAt = System.currentTimeMillis()
        if (changed) runCatching { GadgetLink.log("link: rescue helper $word") }
    }

    /** A linha fixa do Diagnóstico: o que cada cópia fez por último nesta execução, em vocabulário fixo. */
    fun diagnosticsLine(format: (Long) -> String): String =
        "block store: ${blockStoreWord ?: "not needed"}${lastMirror?.let { " (copy $it)" } ?: ""} · " +
            "helper: ${helperWord?.let { "$it at ${format(helperAt)}" } ?: "waiting for the helper"}"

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
        helperWord = null
        blockStoreWord = null
    }
}
