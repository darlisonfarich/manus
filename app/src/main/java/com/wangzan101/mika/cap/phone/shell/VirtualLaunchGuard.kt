package com.wangzan101.mika.cap.phone.shell

/**
 * Guarda anti-vazamento do lançamento virtual (bug Dev99 2026-12-22: Calculadora
 * aberta com target=virtual apareceu na tela principal do dono).
 *
 * Causa tratada: task já existente do pacote na tela principal (atrás, não visível)
 * ressurge na principal quando o intent de lançamento chega — o HyperOS traz a task
 * existente pra frente no display dela e ignora o launchDisplayId. Por isso:
 *  - task visível na principal (o dono está usando) recusa, sem mexer nela;
 *  - task só atrás/oculta na principal é puxada de volta pra virtual antes do intent;
 *    se não der pra mover/verificar, falha fechada — nunca lança o intent;
 *  - depois de lançar, o display final e os recentes são verificados antes de declarar
 *    sucesso; task na principal = vazamento, sem declarar sucesso.
 */
object VirtualLaunchGuard {

    /** Uma task do pacote-alvo (mesma cópia/usuário) num display. */
    data class Row(val displayId: Int, val visible: Boolean, val taskId: Int = -1, val userId: Int = -1)

    enum class PreLaunch { PROCEED, MOVE_FROM_MAIN, IN_USE_ON_MAIN }

    enum class PostLaunch { OK, NO_TASK_YET, LEAKED_TO_MAIN }

    /** Cartao nos recentes do dono (identidade completa, nao so pacote). */
    data class RecentRow(val taskId: Int, val userId: Int, val packageName: String)

    // Cartao NOVO do alvo nos recentes durante/depois do lancamento virtual =
    // vazamento (Dev2 103: task na virtual, cartao na tela do dono). Cartao
    // pre-existente identico nao e novo; identidade ilegivel nunca aprova.
    fun recentsLeaked(before: List<RecentRow>, now: List<RecentRow>,
                      packageName: String, userId: Int): Boolean {
        val beforeIds = before.map { it.taskId to it.userId }.toSet()
        return now.any { it.packageName == packageName && it.userId == userId &&
            (it.taskId <= 0 || (it.taskId to it.userId) !in beforeIds) }
    }

    // Visível na principal = o dono está usando: recusa, sem tocar. Só atrás/oculta:
    // puxar de volta pra virtual (comportamento do Manus 96 / resumeKept).
    fun preLaunch(rows: List<Row>, mainDisplay: Int): PreLaunch = when {
        rows.any { it.displayId == mainDisplay && it.visible } -> PreLaunch.IN_USE_ON_MAIN
        rows.any { it.displayId == mainDisplay } -> PreLaunch.MOVE_FROM_MAIN
        else -> PreLaunch.PROCEED
    }

    // Identidade: sucesso exige task visivel na virtual cuja identidade foi
    // lancada agora (id fora de beforeTaskIds) ou ja era a visivel da virtual
    // antes (reuso declarado em beforeVisibleVirtualIds). Presenca de task
    // velha atras/outra nao aprova. Sem snapshot (sets vazios) = comportamento
    // antigo, chamadores novos sempre passam snapshot.
    // Identidade forte: chave (taskId,userId); taskId ilegivel (<=0) nunca aprova,
    // nem com snapshot vazio. Reuso so da identidade ja visivel na virtual antes.
    fun postLaunch(rows: List<Row>, mainDisplay: Int, virtualDisplay: Int,
                   beforeTaskIds: Set<Int> = emptySet(),
                   beforeVisibleVirtualIds: Set<Int> = emptySet()): PostLaunch = when {
        rows.any { it.displayId == mainDisplay } -> PostLaunch.LEAKED_TO_MAIN
        rows.any { it.displayId == virtualDisplay && it.visible && it.taskId > 0 &&
            (it.taskId !in beforeTaskIds || it.taskId in beforeVisibleVirtualIds) } -> PostLaunch.OK
        rows.isEmpty() -> PostLaunch.NO_TASK_YET
        // Task na virtual ainda não visível (subindo) ou noutro display: espera.
        else -> PostLaunch.NO_TASK_YET
    }

    // Handlers (link/share/system): sucesso exige o handler certo visível na virtual
    // (task nova, id fora de beforeIds) e nenhuma task do handler na principal.
    // Qualquer task nova na virtual que não seja o handler não aprova.
    fun handlerPostLaunch(handlerRows: List<Row>, mainDisplay: Int, virtualDisplay: Int,
                          beforeIds: Set<Int>, virtualVisibleIds: Set<Int>): PostLaunch = when {
        handlerRows.any { it.displayId == mainDisplay } -> PostLaunch.LEAKED_TO_MAIN
        handlerRows.any { it.displayId == virtualDisplay && it.visible && it.taskId > 0 &&
            it.taskId in virtualVisibleIds && it.taskId !in beforeIds } -> PostLaunch.OK
        else -> PostLaunch.NO_TASK_YET
    }
}
