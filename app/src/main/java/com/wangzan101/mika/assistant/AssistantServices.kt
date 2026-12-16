package com.wangzan101.mika.assistant

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.ui.MainActivity
import com.wangzan101.mika.voice.wake.VoiceWakeStatus

/**
 * Serviço de assistente digital do Manus. Só ouvido/gatilho: ao acionar,
 * abre o Manus na tela de voz (VoiceMode) já em auto-escuta, que fala com o
 * Shaun/Muse pela nuvem. Texto vindo no acionamento vira rascunho visível
 * na VoiceMode — nunca delegação silenciosa. Nenhum cérebro/modelo aqui.
 */
class ManusVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        // Canal de voz (listener LAN/Tailscale + relay) sobe com o serviço,
        // sem depender de tela aberta: McpService.sync() liga RemoteHost e
        // VoiceRelayClient (reconexão com backoff) se os toggles estiverem on.
        runCatching { (application as MikaApp).mcp.ensureRunning() }
            .onFailure { Log.w(TAG, "ensureRunning do canal de voz falhou", it) }
        Log.i(TAG, "assistente pronto (hotword DSP desligado)")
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
        // trava estática monotônica contra acionamentos rápidos. A trava só
        // é consumida após abertura com sucesso; falha dupla não consome.
        val reservedAt = SystemClock.elapsedRealtime()
        if (opened || !staticGate.tryReserve(reservedAt)) { finish(); return }
        // Garante listener/relay do canal de voz acordados antes da tela.
        runCatching { (context.applicationContext as MikaApp).mcp.ensureRunning() }
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(AssistantBridge.EXTRA_OPEN_ASSISTANT, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // EXTRA_TEXT não delega em silêncio: vai como rascunho visível.
        AssistantBridge.draftText(args?.getCharSequence(Intent.EXTRA_TEXT)?.toString())
            ?.let { intent.putExtra(AssistantBridge.EXTRA_ASSISTANT_TEXT, it) }
        val launched = try {
            startAssistantActivity(intent); true
        } catch (e: Exception) {
            Log.w(TAG, "startAssistantActivity falhou, tentando startActivity", e)
            try { context.startActivity(intent); true }
            catch (e2: Exception) { Log.w(TAG, "startActivity também falhou", e2); false }
        }
        if (launched) opened = true else staticGate.release(reservedAt) // falha não consome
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
                wakeLocalActive = VoiceWakeStatus.state.value.active,
            ),
        )
        Log.i("ManusAssistente", "sonda DSP: " + lines.joinToString("; ") { "${it.first}=${it.second}" })
        return lines
    }
}
