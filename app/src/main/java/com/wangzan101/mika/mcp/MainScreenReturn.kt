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
    /** O pacote na frente do dono agora; null quando não dá para saber. */
    private val front: () -> String?,
    private val bringBack: (String) -> Boolean,
) {
    private class Episode(val before: String, var worked: String?, var stay: Boolean, var lastAt: Long)

    private var episode: Episode? = null

    /**
     * Um trabalho na tela principal agora, no app [worked] (null: o que estiver na frente). O primeiro de uma sequência guarda
     * de onde o dono veio. [stay]: o dono quer ficar no app (não volta).
     */
    @Synchronized
    fun touch(worked: String?, stay: Boolean = false) {
        val e = episode ?: front()?.let { Episode(it, null, false, now()) }?.also { episode = it } ?: return
        (worked ?: front())?.takeIf { it != e.before || e.worked == null }?.let { e.worked = it }
        if (stay) e.stay = true
        e.lastAt = now()
    }

    /** Quanto falta para [finish] decidir; null sem sequência aberta. */
    @Synchronized
    fun dueInMs(): Long? = episode?.let { maxOf(0L, it.lastAt + idleMs - now()) }

    /**
     * Fecha a sequência se já passou [idleMs] do último trabalho e diz o que fez: `returned`, `stay`, `already_back`,
     * `user_moved` (o dono foi para outro app), `unknown` (sem saber o que está na frente) ou `return_failed`. null quando
     * ainda não é hora ou não há sequência.
     */
    fun finish(): String? {
        val e = synchronized(this) {
            episode?.takeIf { now() - it.lastAt >= idleMs }?.also { episode = null }
        } ?: return null
        if (e.stay) return "stay"
        val current = front() ?: return "unknown"
        if (current == e.before) return "already_back"
        if (e.worked != null && current != e.worked) return "user_moved"
        return if (bringBack(e.before)) "returned" else "return_failed"
    }
}
