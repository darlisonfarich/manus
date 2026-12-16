package com.wangzan101.mika.assistant

/**
 * Ponte do serviço de assistente: o Manus é só ouvido/gatilho e mão/olhos;
 * o cérebro é o Shaun (Muse, nuvem). Nada de modelo aqui dentro.
 * Parte pura e testável: extras, matriz de auto-escuta e trava de abertura.
 */
object AssistantBridge {
    /** Extra que marca a abertura do MainActivity vinda do assistente do sistema. */
    const val EXTRA_OPEN_ASSISTANT = "open_assistant"
    /** Texto vindo no acionamento: vira rascunho visível na VoiceMode, nunca delegação silenciosa. */
    const val EXTRA_ASSISTANT_TEXT = "assistant_text"
    const val SOURCE = "assistente-sistema"
    /** Silêncio que encerra a gravação automática do gesto (igual ao wake local). */
    const val AUTO_SILENCE_STOP_MS = 1_300L
    /** Validade do gesto: auto-escuta armada expira em 90s (privacidade). */
    const val AUTO_ARM_TTL_MS = 90_000L
    const val AUTO_ARM_EXPIRED_REASON = "Auto-escuta expirou (90s sem gravar) — gesto cancelado, toque em Gravar se quiser falar"
    const val AUTO_ARM_BUSY_REASON = "Auto-escuta cancelada — já havia gravação/conversa em andamento no gesto"

    /** Armada só dentro da validade; relógio monotônico de quem chama. Futuro = inválido. */
    fun isArmValid(armedAtMs: Long?, nowMs: Long): Boolean =
        armedAtMs != null && nowMs - armedAtMs in 0 until AUTO_ARM_TTL_MS

    /** Normaliza o texto do acionamento pro rascunho; vazio = sem rascunho. */
    fun draftText(rawText: String?): String? = rawText?.trim()?.takeIf { it.isNotEmpty() }

    /** Decisão da auto-escuta do gesto. [reason] é o motivo mostrado na tela. */
    enum class AutoStartAction { NONE_WAKE_ACTIVE, REQUEST_PERMISSION, WAIT_CHANNEL, RECORD, EXPIRED, BUSY }
    data class AutoStartDecision(val action: AutoStartAction, val reason: String)

    /**
     * Matriz pura: wake local ativo já escuta (não duplicar); canal não-pronto
     * não grava (fica armado, dispara quando ready com a tela aberta); sem
     * RECORD_AUDIO e canal pronto pede permissão (quem chama pede 1x só);
     * pronto+permissão grava.
     */
    fun autoStart(wakeActive: Boolean, channelReady: Boolean, recordAudioGranted: Boolean): AutoStartDecision = when {
        wakeActive -> AutoStartDecision(AutoStartAction.NONE_WAKE_ACTIVE, "Escuta local 'oi Muse' já ativa — gesto não duplica a gravação")
        !channelReady -> AutoStartDecision(AutoStartAction.WAIT_CHANNEL, "Canal de voz ainda não pronto — auto-escuta armada, grava quando o Muse conectar")
        !recordAudioGranted -> AutoStartDecision(AutoStartAction.REQUEST_PERMISSION, "Microfone sem permissão — autorize para a auto-escuta gravar")
        else -> AutoStartDecision(AutoStartAction.RECORD, "Gravando — fale e pare; envio automático no silêncio")
    }

    /** Matriz completa com validade e ocupação: expirado/ocupado desarma, nunca dispara depois. */
    fun autoStartArmed(armedAtMs: Long?, nowMs: Long, busy: Boolean, wakeActive: Boolean,
                       channelReady: Boolean, recordAudioGranted: Boolean): AutoStartDecision = when {
        !isArmValid(armedAtMs, nowMs) -> AutoStartDecision(AutoStartAction.EXPIRED, AUTO_ARM_EXPIRED_REASON)
        busy -> AutoStartDecision(AutoStartAction.BUSY, AUTO_ARM_BUSY_REASON)
        else -> autoStart(wakeActive, channelReady, recordAudioGranted)
    }

    /** Onboarding nunca atropela abertura pelo gesto/auto-escuta. */
    fun onboardingMayStart(openAssistant: Boolean, autoStartPending: Boolean): Boolean =
        !openAssistant && !autoStartPending

    /**
     * Trava anti-duplo-launch: [canLaunch] só consulta, [recordLaunch] só é
     * chamado após abertura com sucesso — falha não consome a janela.
     * Relógio monotônico (elapsedRealtime) vem de quem chama.
     */
    class LaunchGate(private val windowMs: Long = 1_500L) {
        private var lastLaunchMs: Long? = null
        @Synchronized
        fun canLaunch(nowMs: Long): Boolean {
            val last = lastLaunchMs ?: return true
            return nowMs - last !in 0 until windowMs
        }
        /** Reserva atômica: consulta+consome num passo só (sem corrida entre sessões).
         *  Sucesso mantém a reserva; falha chama [release] e não consome a janela. */
        @Synchronized
        fun tryReserve(nowMs: Long): Boolean {
            if (!canLaunch(nowMs)) return false
            lastLaunchMs = nowMs
            return true
        }
        /** Libera só a própria reserva (falha na abertura); reserva alheia/velha intacta. */
        @Synchronized
        fun release(reservedAtMs: Long) {
            if (lastLaunchMs == reservedAtMs) lastLaunchMs = null
        }
        @Synchronized
        fun recordLaunch(nowMs: Long) { lastLaunchMs = nowMs }
    }
}
