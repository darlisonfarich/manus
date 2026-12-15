package com.wangzan101.mika.mcp

/**
 * Voltar para onde o dono estava (build 64). O Muse trabalhou na tela principal (abriu um app nela ou agiu com
 * `screen=main`) e, resolvendo ou não, deixava o dono no app dele: o dono tinha de voltar sozinho para o chat. Aqui: o
 * primeiro trabalho na tela principal guarda o app que estava na frente do dono ([front]); passados [idleMs] sem nenhum
 * trabalho novo lá, o app volta ([bringBack]). Não volta quando o pedido era para ficar ([touch] com `stay`, ou uma tela que
 * só o dono resolve entregue a ele), nem quando o dono já foi para outro app por conta própria (a tela é dele).
 */
internal class MainScreenReturn(
    private val idleMs: Long,
    private val now: () -> Long,
    /** O app na frente do dono agora, com a cópia dele; null quando não dá para saber. */
    private val front: () -> FrontApp?,
    private val bringBack: (FrontApp) -> Boolean,
) {
    /**
     * Um app na tela do dono com a versão dele (build 78, crítico, furo C): pacote sozinho não diz qual
     * cópia — voltar só pelo pacote abria o user 0 (o Muse da Sam) quando o dono estava na cópia (u999).
     * [user] null = cópia desconhecida (só o pacote foi nomeado antes do trabalho); a leitura da frente
     * em [end] troca pelo valor real.
     */
    data class FrontApp(val pkg: String, val user: Int? = null) {
        /** Mesmo app e mesma cópia; cópia desconhecida de um lado casa só pelo pacote. */
        fun sameAs(other: FrontApp): Boolean = pkg == other.pkg && (user == null || other.user == null || user == other.user)
    }

    private class Episode(val before: FrontApp, var worked: FrontApp?, var stay: Boolean, var lastAt: Long)

    private var episode: Episode? = null
    /** Trabalhos na tela principal em andamento (revisão do PR 52): enquanto houver um, nada volta. */
    private var inFlight = 0

    /**
     * Um trabalho na tela principal agora, no app [worked] (null: o que estiver na frente). O primeiro de uma sequência guarda
     * de onde o dono veio. [stay]: o dono quer ficar no app (não volta).
     */
    @Synchronized
    fun touch(worked: String?, stay: Boolean = false) {
        val e = episode ?: front()?.let { Episode(it, null, false, now()) }?.also { episode = it } ?: return
        worked?.let { e.worked = FrontApp(it) }
        if (stay) e.stay = true
        e.lastAt = now()
    }

    /** Começa um trabalho na tela principal ([touch]) que pode durar: até [end], a volta não acontece. */
    @Synchronized
    fun begin(worked: String?, stay: Boolean = false) {
        touch(worked, stay)
        inFlight++
    }

    /**
     * O trabalho de [begin] acabou: os [idleMs] passam a contar daqui, não de quando ele começou. O app na frente agora é o
     * que o Muse deixou ali (um lote pode ter aberto outro app): se na hora de voltar houver outro, foi o dono que trocou.
     */
    @Synchronized
    fun end() {
        if (inFlight > 0) inFlight--
        val e = episode ?: return
        e.lastAt = now()
        front()?.let { e.worked = it }
    }

    /** Quanto falta para [finish] decidir; null sem sequência aberta. Com trabalho em andamento, um [idleMs] inteiro. */
    @Synchronized
    fun dueInMs(): Long? = episode?.let { if (inFlight > 0) idleMs else maxOf(0L, it.lastAt + idleMs - now()) }

    /**
     * Fecha a sequência se já passou [idleMs] do último trabalho e diz o que fez: `returned`, `stay`, `already_back`,
     * `user_moved` (o dono foi para outro app), `unknown` (sem saber o que está na frente) ou `return_failed`. null quando
     * ainda não é hora ou não há sequência.
     */
    fun finish(): String? {
        val e = synchronized(this) {
            episode?.takeIf { inFlight == 0 && now() - it.lastAt >= idleMs }?.also { episode = null }
        } ?: return null
        if (e.stay) return "stay"
        val current = front() ?: return "unknown"
        if (current.sameAs(e.before)) return "already_back"
        if (e.worked != null && !current.sameAs(e.worked!!)) return "user_moved"
        return if (bringBack(e.before)) "returned" else "return_failed"
    }
}
