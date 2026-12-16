package com.wangzan101.mika.assistant

/**
 * Ponte do serviço de assistente (build 81): o Manus é só ouvido/gatilho e
 * mão/olhos; o cérebro é o Shaun (Muse, nuvem). Nada de modelo aqui dentro.
 *
 * A ida-e-volta real já existe e é reusada, não reinventada:
 * - fala/texto -> Shaun: [com.wangzan101.mika.gadget.DelegationHub.start]
 *   (sessão Noise registrada, /chat/stream; mesmo caminho da cápsula, build 78)
 *   e a tela VoiceMode (canal de voz pro Muse) quando o assistente abre o app;
 * - comandos de volta executam no aparelho pelos caminhos existentes
 *   (delegação/gadgetlink), não por esta ponte.
 *
 * Este arquivo é a parte pura e testável: montar o payload de encaminhamento
 * e decidir, sem fingir sucesso, se dá pra encaminhar agora.
 */
object AssistantBridge {
    /** Extra que marca a abertura do MainActivity vinda do assistente do sistema. */
    const val EXTRA_OPEN_ASSISTANT = "open_assistant"
    const val SOURCE = "assistente-sistema"

    data class Payload(val source: String, val text: String)

    sealed interface Decision {
        data class Forward(val payload: Payload) : Decision
        data class Blocked(val reason: String) : Decision
    }

    /** Texto vazio não sobe; sem link registrado não finge que delegou. */
    fun decide(rawText: String?, linkAvailable: Boolean): Decision {
        val text = rawText?.trim().orEmpty()
        if (text.isEmpty()) return Decision.Blocked("sem texto pra encaminhar")
        if (!linkAvailable) return Decision.Blocked("link com o Shaun não registrado; nada foi enviado")
        return Decision.Forward(Payload(SOURCE, text))
    }

    /** Trava anti-duplo-launch da sessão: uma abertura por janela curta. */
    class LaunchGate(private val windowMs: Long = 1_500L) {
        private var lastLaunchMs: Long? = null
        @Synchronized
        fun tryLaunch(nowMs: Long): Boolean {
            val last = lastLaunchMs
            if (last != null && nowMs - last in 0 until windowMs) return false
            lastLaunchMs = nowMs
            return true
        }
    }
}
