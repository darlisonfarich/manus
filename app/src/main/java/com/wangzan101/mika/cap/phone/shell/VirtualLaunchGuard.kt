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
    data class Row(val displayId: Int, val visible: Boolean)

    enum class PreLaunch { PROCEED, MOVE_FROM_MAIN, IN_USE_ON_MAIN }

    enum class PostLaunch { OK, NO_TASK_YET, LEAKED_TO_MAIN }

    // Fail-closed (critico+Sam): qualquer task do alvo na principal, visivel ou
    // oculta, recusa. Mover cria risco de mexer/expor na tela do dono (TOCTOU);
    // recusar e a unica posicao de exposicao zero. MOVE_FROM_MAIN fica so p/
    // resgate pos-vazamento de task oculta, nunca pre-lancamento.
    fun preLaunch(rows: List<Row>, mainDisplay: Int): PreLaunch = when {
        rows.any { it.displayId == mainDisplay } -> PreLaunch.IN_USE_ON_MAIN
        else -> PreLaunch.PROCEED
    }

    fun postLaunch(rows: List<Row>, mainDisplay: Int, virtualDisplay: Int): PostLaunch = when {
        // Qualquer task-alvo restando na principal (visível ou atrás) é vazamento/
        // risco de ressurgir nela: resgata. Sucesso exige visível NA virtual.
        rows.any { it.displayId == mainDisplay } -> PostLaunch.LEAKED_TO_MAIN
        rows.any { it.displayId == virtualDisplay && it.visible } -> PostLaunch.OK
        rows.isEmpty() -> PostLaunch.NO_TASK_YET
        // Task na virtual ainda não visível (subindo) ou noutro display: espera.
        else -> PostLaunch.NO_TASK_YET
    }
}
