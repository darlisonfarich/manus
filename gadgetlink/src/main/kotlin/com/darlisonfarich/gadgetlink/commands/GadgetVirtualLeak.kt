package com.darlisonfarich.gadgetlink.commands

/**
 * Vazamento de um lançamento virtual para a tela do dono: pacote na principal
 * (visível ou atrás), janela de acessibilidade na principal, ou cartão novo nos
 * recentes. Cartão que já existia antes do lançamento não conta como novo.
 */
object GadgetVirtualLeak {
    fun leaked(
        onMain: Boolean,
        a11yHasPackage: Boolean,
        inRecents: Boolean,
        recentsBefore: Boolean?,
    ): Boolean = onMain || a11yHasPackage || (inRecents && recentsBefore != true)
}
