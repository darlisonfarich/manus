package com.wangzan101.mika.assistant

/**
 * Sonda de pré-requisitos do DSP/hotword (build 81) — diagnóstico honesto,
 * NÃO é detecção de hotword.
 *
 * AlwaysOnHotwordDetector é @SystemApi desde o Android 12: não compila
 * contra o SDK público e o papel ASSISTANT não concede
 * CAPTURE_AUDIO_HOTWORD (permissão de assinatura/privilegiada). Logo, para
 * um app comum, DSP via API oficial está bloqueado — e esta sonda diz isso
 * em vez de afirmar um sucesso falso. Sem reflexão pra contornar, sem
 * escuta contínua de fallback, hotword desligado por padrão.
 */
object DspProbe {
    data class Inputs(
        val sdkInt: Int,
        val assistantRoleHeld: Boolean,
        val recordAudioGranted: Boolean,
        val captureAudioHotwordGranted: Boolean,
        val manageHotwordDetectionGranted: Boolean,
        /** Wake local em software ('oi Muse') ativo agora — reflete o estado real. */
        val wakeLocalActive: Boolean = false,
    )

    /** Linhas chave->valor pro diagnóstico; nenhuma linha afirma DSP funcionando. */
    fun lines(i: Inputs): List<Pair<String, String>> = listOf(
        "sdk" to i.sdkInt.toString(),
        "papel ASSISTANT" to simNao(i.assistantRoleHeld),
        "RECORD_AUDIO" to simNao(i.recordAudioGranted),
        "CAPTURE_AUDIO_HOTWORD" to simNao(i.captureAudioHotwordGranted),
        "MANAGE_HOTWORD_DETECTION" to simNao(i.manageHotwordDetectionGranted),
        "DSP via API oficial" to verdict(i),
        "hotword" to if (i.wakeLocalActive)
            "DSP desligado; escuta local em software ('oi Muse') ativa"
        else "desligado (sem escuta contínua)",
    )

    fun verdict(i: Inputs): String = when {
        // Mesmo com tudo concedido, a API é @SystemApi: app comum não a usa.
        // Só um aparelho que concedesse as permissões privilegiadas mudaria o
        // quadro, e isso teria de ser provado no aparelho — nunca assumido aqui.
        i.captureAudioHotwordGranted && i.manageHotwordDetectionGranted ->
            "permissões privilegiadas presentes (inesperado); uso da API ainda não provado no aparelho"
        else -> "bloqueado para app comum (API @SystemApi; papel ASSISTANT não concede CAPTURE_AUDIO_HOTWORD)"
    }

    private fun simNao(v: Boolean) = if (v) "sim" else "não"
}
