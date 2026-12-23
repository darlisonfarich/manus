package com.wangzan101.mika.cap.phone.shell

/**
 * Guarda anti-vazamento do lançamento virtual (bug Dev99 2026-12-22: Calculadora
 * aberta com target=virtual apareceu na tela principal do dono).
 *
 * Causa tratada: task já existente do pacote na tela principal (atrás, não visível)
 * ressurge na principal quando o intent de lançamento chega — o HyperOS traz a task
 * existente pra frente no display dela e ignora o launchDisplayId. Por isso:
 *  - antes de lançar, task existente na principal é movida pra virtual e verificada;
 *    se não der pra mover/verificar, falha fechada — nunca lança o intent;
 *  - depois de lançar, o display final é verificado antes de declarar sucesso;
 *    task visível na principal = vazamento: resgata pra virtual e retorna erro.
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

    // Fail-closed (critico+Sam): qualquer task do alvo na principal, visivel ou
    // oculta, recusa. Mover cria risco de mexer/expor na tela do dono (TOCTOU);
    // recusar e a unica posicao de exposicao zero. MOVE_FROM_MAIN nao e mais retornado nem usado: nenhum caminho move task.
    fun preLaunch(rows: List<Row>, mainDisplay: Int): PreLaunch = when {
        rows.any { it.displayId == mainDisplay } -> PreLaunch.IN_USE_ON_MAIN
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

    // Handlers (link/share/system): sucesso exige task NOVA visivel na virtual
    // (handler ou chooser, id fora de beforeIds) e nenhuma na principal.
    // Sem pouso provado = NO_TASK_YET ate timeout (fail-closed, sem bypass).
    fun handlerPostLaunch(handlerRows: List<Row>, mainDisplay: Int, virtualDisplay: Int,
                          beforeIds: Set<Int>, virtualVisibleIds: Set<Int>): PostLaunch = when {
        handlerRows.any { it.displayId == mainDisplay } -> PostLaunch.LEAKED_TO_MAIN
        virtualVisibleIds.any { it > 0 && it !in beforeIds } -> PostLaunch.OK
        else -> PostLaunch.NO_TASK_YET
    }
}
