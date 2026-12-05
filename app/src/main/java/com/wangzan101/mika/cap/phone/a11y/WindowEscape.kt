package com.wangzan101.mika.cap.phone.a11y

/**
 * Build 67: o app em que o agente trabalha saiu sozinho da janela do agente e foi parar na tela do dono.
 *
 * A causa (WhatsApp, 05/12): a janela do agente feita pelo próprio app (`display_mode=app_owned`, build 57) é uma tela
 * virtual NÃO confiável. O ajudante abre a primeira tela de qualquer app nela (ele tem a permissão do sistema para isso),
 * mas quando o PRÓPRIO app abre a tela seguinte (o WhatsApp abre a tela de entrada e ela abre a principal; abrir uma
 * conversa abre outra), o Android só aceita a tela nova numa tela virtual não confiável se ela for `allowEmbedded`
 * (ActivityTaskSupervisor.isCallerAllowedToLaunchOnDisplay). Quase nenhum app é. O sistema então põe a tela, e com ela a
 * tarefa inteira do app, na tela principal (RootWindowContainer.getOrCreateRootTask cai na área padrão). A janela do
 * agente fica vazia (o Muse lê um quadro preto e a leitura é negada) e o app aparece na frente do dono, que fica com ele.
 * A vigia de "abriu na tela do dono" ([MainScreenSpill]) não pega: ela ignora de propósito tarefas que vieram de uma tela
 * do próprio Mika (`from` não é nova nem a principal).
 *
 * Na ponte antiga a janela era a tela confiável do ajudante (`helper_owned`): lá o app abre as telas que quiser.
 * Calculadora e YouTube não abrem uma segunda tela sozinhos, por isso funcionam na janela do app.
 *
 * Aqui só se decide se houve fuga. Puro.
 */
internal object WindowEscape {
    sealed interface Verdict
    /** Nada fugiu (ou o dono mexeu na tela dele no meio: é dele). */
    data object Stayed : Verdict
    /** A tarefa [taskId] do app está agora em cima, na tela do dono, e não mais na janela do agente. */
    data class Left(val taskId: Int) : Verdict
    /**
     * O app abriu uma tarefa NOVA na tela do dono e a vigia já a puxou de volta para a janela não confiável: na próxima tela
     * que ele abrir sozinho, foge de novo.
     */
    data object PulledBackNew : Verdict

    /**
     * [pkg] é o app em que o agente trabalha; [ourTask] a tarefa dele na janela do agente (-1 sem saber); [mainBefore] a
     * tarefa em cima da tela do dono antes do passo; [agentTop] o pacote em cima na janela do agente agora; [mainTask] e
     * [mainTop] a tarefa e o pacote em cima da tela do dono agora; [pulledBackNew] a vigia puxou de volta uma tarefa nova de
     * [pkg] neste passo; [ownerTapped] o dono tocou na tela dele durante o passo.
     */
    fun decide(
        pkg: String,
        ourTask: Int,
        mainBefore: Int,
        agentTop: String?,
        mainTask: Int,
        mainTop: String?,
        pulledBackNew: Boolean,
        ownerTapped: Boolean,
    ): Verdict {
        // O dono mexeu na tela dele: o que está lá é dele, nunca se tira dele.
        if (ownerTapped) return Stayed
        if (agentTop != pkg && mainTask >= 0 && mainTop == pkg && (mainTask == ourTask || mainTask != mainBefore)) return Left(mainTask)
        if (pulledBackNew && agentTop == pkg) return PulledBackNew
        return Stayed
    }
}
