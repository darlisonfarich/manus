package com.wangzan101.mika.core.remote

/**
 * The three honest states of the voice channel, derived only from [VoiceA2State].
 *
 * homelink/DelegationHub being online is a different channel and says nothing
 * here: voice is usable only after a sender attaches (WebSocket
 * /api/v1/voice/channel or relay voice_offer) AND its HELLO v1 sets ready.
 */
enum class VoiceChannelPhase(val label: String, val detail: String) {
    NO_CHANNEL(
        "Sem canal de voz — nenhum canal anexado",
        "Homelink online não é canal de voz: a voz precisa do canal próprio " +
            "(WebSocket /api/v1/voice/channel via Tailscale/LAN ou relay voice_offer).",
    ),
    AWAITING_HELLO(
        "Canal de voz anexado — aguardando HELLO da VM",
        "O canal chegou, mas ainda não está pronto: falta o HELLO v1 da VM. " +
            "Homelink online não substitui esse canal.",
    ),
    READY(
        "Canal de voz pronto — HELLO recebido",
        "Pronto para gravar e conversar pelo canal de voz.",
    ),
    ;

    /** Voice actions (record / live) may only be enabled in [READY]. */
    val canUseVoice: Boolean get() = this == READY

    companion object {
        fun of(state: VoiceA2State): VoiceChannelPhase = when {
            state.ready -> READY
            state.connected -> AWAITING_HELLO
            else -> NO_CHANNEL
        }
    }
}
