package com.wangzan101.mika.assistant

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log
import com.wangzan101.mika.gadget.DelegationHub
import com.wangzan101.mika.ui.MainActivity

/**
 * Serviço de assistente digital do Manus (build 81). Só ouvido/gatilho:
 * ao acionar, abre o Manus na tela de voz (VoiceMode), que já fala com o
 * Shaun/Muse pela nuvem; texto vindo no acionamento sobe pela delegação
 * existente ([DelegationHub], mesmo caminho da cápsula). Nenhum cérebro,
 * modelo ou escuta contínua aqui; serviço leve, nada pesado em onCreate.
 */
class ManusVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        // Hotword desligado por padrão; sonda DSP só sob demanda (diagnóstico).
        Log.i(TAG, "assistente pronto; probe DSP83")
        runCatching { DspHotword.start(this) }
    }

    companion object { private const val TAG = "ManusAssistente" }
}

class ManusVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = ManusSession(this)
}

class ManusSession(context: Context) : VoiceInteractionSession(context) {
    private var opened = false

    override fun onPrepareShow(args: Bundle?, showFlags: Int) {
        super.onPrepareShow(args, showFlags)
        setUiEnabled(false) // sem UI própria: quem mostra/fala é o Manus (VoiceMode)
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        openManus(args)
    }

    override fun onHandleAssist(state: AssistState) {
        super.onHandleAssist(state)
        // Sem usesAssistData/screenshots: não lemos conteúdo da tela.
        openManus(null)
    }

    private fun openManus(args: Bundle?) {
        // Uma abertura por sessão (onShow + onHandleAssist não duplicam) e
        // trava estática contra acionamentos rápidos em sessões distintas.
        if (opened || !staticGate.tryLaunch(System.currentTimeMillis())) { finish(); return }
        opened = true
        // Texto que porventura venha no acionamento sobe pro Shaun pela
        // delegação existente; sem link, nada é fingido (só abre a tela).
        // Na prática o sistema não popula EXTRA_TEXT aqui: o caminho real
        // é a VoiceMode aberta abaixo.
        val text = args?.getCharSequence(Intent.EXTRA_TEXT)?.toString()
        when (val d = AssistantBridge.decide(text, DelegationHub.available())) {
            is AssistantBridge.Decision.Forward -> {
                val task = runCatching { DelegationHub.start(d.payload.text) }.getOrNull()
                Log.i(TAG, "delegação pro Shaun: estado=${task?.state ?: "falhou ao iniciar"}")
            }
            is AssistantBridge.Decision.Blocked -> Log.i(TAG, "sem encaminhamento: ${d.reason}")
        }
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(AssistantBridge.EXTRA_OPEN_ASSISTANT, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startAssistantActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "startAssistantActivity falhou", e)
        }
        finish()
    }

    companion object {
        private const val TAG = "ManusAssistente"
        private val staticGate = AssistantBridge.LaunchGate()
    }
}

/**
 * Stub honesto: o Manus não é motor de reconhecimento. selectableAsDefault=false
 * no XML; qualquer pedido responde ERROR_CLIENT em vez de fingir transcrição.
 */
class ManusRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        runCatching { listener?.error(SpeechRecognizer.ERROR_CLIENT) }
    }
    override fun onCancel(listener: Callback?) = Unit
    override fun onStopListening(listener: Callback?) = Unit
}

/** Coleta os pré-requisitos da sonda DSP. Só sob demanda (diagnóstico). */
object DspProbeCollector {
    fun collect(context: Context): List<Pair<String, String>> {
        fun granted(permission: String) =
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        val roleHeld = runCatching {
            val rm = context.getSystemService(RoleManager::class.java)
            rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)
        }.getOrDefault(false)
        val lines = DspProbe.lines(
            DspProbe.Inputs(
                sdkInt = Build.VERSION.SDK_INT,
                assistantRoleHeld = roleHeld,
                recordAudioGranted = granted(Manifest.permission.RECORD_AUDIO),
                captureAudioHotwordGranted = granted("android.permission.CAPTURE_AUDIO_HOTWORD"),
                manageHotwordDetectionGranted = granted("android.permission.MANAGE_HOTWORD_DETECTION"),
            ),
        )
        return lines + DspHotword.stateLines(context)
        // Log.i("ManusAssistente", "sonda DSP: " + lines.joinToString("; ") { "${it.first}=${it.second}" })
    }
}
