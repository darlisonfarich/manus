package com.wangzan101.mika.assistant

import android.content.Context
import android.content.Intent
import android.service.voice.VoiceInteractionService
import android.util.Log
import com.wangzan101.mika.ui.MainActivity
import android.os.Bundle
import android.service.voice.AlwaysOnHotwordDetector
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Build 83 — probe da porta DSP (ordem Darlison 2026-12-15).
 * Factory simples AlwaysOnHotwordDetector (@SystemApi, via reflexão isolada
 * neste arquivo) reutilizando modelo já enrolado no aparelho. Estado e
 * detecções gravados em prefs p/ diagnóstico; nada afirma sucesso sem
 * ENROLLED + onDetected reais no aparelho.
 */
object DspHotword {
    private const val TAG = "ManusDsp83"
    private const val PREFS = "dsp83"
    // Rótulo no dump é "X Google" pt-BR; texto exato incerto: tentar candidatos
    // em ordem, parar no primeiro ENROLLED (2).
    val CANDIDATES = listOf("Ok Google", "Hey Google", "X Google")
    private var detector: Any? = null
    private var attempt = 0
    private var generation = 0
    private val executor = Executors.newSingleThreadExecutor()
    private fun destroyDetector() { runCatching { detector?.javaClass?.getMethod("destroy")?.invoke(detector) }; detector = null }

    fun stateLines(context: Context): List<Pair<String, String>> {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return listOf(
            "DSP83 estado" to (p.getString("estado", "nunca tentou") ?: "?"),
            "DSP83 frase" to (p.getString("frase", "-") ?: "-"),
            "DSP83 detecções" to p.getInt("deteccoes", 0).toString(),
            "DSP83 último evento" to (p.getString("evento", "-") ?: "-"),
        )
    }

    private fun save(context: Context, estado: String, frase: String? = null, evento: String? = null) {
        val e = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        e.putString("estado", estado)
        frase?.let { e.putString("frase", it) }
        evento?.let { e.putString("evento", "${System.currentTimeMillis()} $it") }
        e.apply()
        Log.i(TAG, "estado=$estado frase=$frase evento=$evento")
    }

    fun start(service: VoiceInteractionService) {
        generation++; destroyDetector(); attempt = 0
        tryNext(service)
        startLogPiggyback(service)
    }

    private var logThread: Thread? = null
    fun startLogReader(context: Context) {
        // leitor vive no processo do AccessibilityService (chamado de onServiceConnected)
        if (logThread?.isAlive == true) return
        logThread = Thread {
            var backoff = 1000L
            while (true) {
                runCatching {
                    val proc = Runtime.getRuntime().exec(arrayOf(
                        "logcat", "-b", "main", "-v", "tag", "-T", "1",
                        "SoundTriggerMiddlewareLogging:V", "HotwordDetectionConnection:V", "*:S"))
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        if (line.contains("RECOGNITION") || line.contains("onDetected")) {
                            lastDetectAt = System.currentTimeMillis()
                            save(context, "PIGGYBACK T0 log", evento = line.take(160))
                            wakeLock5s(context)
                        }
                    }
                }
                // EOF: dialogo pos-reboot/HyperOS pode ter cortado; watchdog religa com backoff
                save(context, "piggyback EOF watchdog ${backoff}ms", evento = "logcat EOF")
                Thread.sleep(backoff); backoff = minOf(backoff * 2, 30000L)
            }
        }.apply { isDaemon = true; start() }
    }
    private fun wakeLock5s(context: Context) {
        runCatching {
            val pm = context.getSystemService(android.os.PowerManager::class.java)
            pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "manus:dsp83")
                ?.acquire(5000)
        }
    }
    @Volatile var lastDetectAt: Long = 0
    /** Porta B: janela Google logo apos T0 -> BACK fecha sessao Google, abre Manus. */
    fun onGoogleWindow(a11y: android.accessibilityservice.AccessibilityService): Boolean {
        val dt = System.currentTimeMillis() - lastDetectAt
        if (lastDetectAt == 0L || dt > 3000) return false
        lastDetectAt = 0
        save(a11y, "PIGGYBACK B janela Google dt=${dt}ms", evento = "BACK+Manus")
        a11y.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        a11y.startActivity(Intent(a11y, MainActivity::class.java)
            .putExtra(AssistantBridge.EXTRA_OPEN_ASSISTANT, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }
            }, android.os.Handler(android.os.Looper.getMainLooper()))
        }
    }
    /** Porta A (Gemini): READ_LOGS concedido via cabo; observa deteccao do Google no log. */
    private fun startLogPiggyback(service: VoiceInteractionService) {
        if (logThread?.isAlive == true) return
        logThread = Thread {
            runCatching {
                val proc = Runtime.getRuntime().exec(arrayOf(
                    "logcat", "-b", "main", "-v", "tag", "-T", "1",
                    "SoundTriggerMiddlewareLogging:V", "HotwordDetectionConnection:V", "*:S"))
                proc.inputStream.bufferedReader().forEachLine { line ->
                    if (line.contains("onRecognition") || line.contains("onDetected")) {
                        lastDetectAt = System.currentTimeMillis() // T0 pre-warm
                        wakeLock5s(service)
                        save(service, "PIGGYBACK T0 log", evento = line.take(160))
                        runCatching { service.showSession(Bundle(), 0) }
                    }
                }
            }.onFailure { save(service, "piggyback log falhou: ${it.message}", evento = "logcat erro") }
        }.apply { isDaemon = true; start() }
    }

    private fun tryNext(service: VoiceInteractionService) {
        if (attempt >= CANDIDATES.size) {
            save(service, "nenhum candidato ENROLLED", evento = "fim candidatos")
            return
        }
        val phrase = CANDIDATES[attempt++]
        try {
            val gen = generation
            val callback = object : AlwaysOnHotwordDetector.Callback() {
                override fun onAvailabilityChanged(status: Int) {
                    if (gen != generation) return
                    save(service, "availability=$status", phrase, "onAvailabilityChanged")
                    if (status == 2) startRecognition(service, phrase)
                    else if (status == -2) save(service, "STATE_HARDWARE_UNAVAILABLE", phrase, "parar")
                    else { destroyDetector(); tryNext(service) }
                }
                override fun onDetected(payload: EventPayload) {
                    val p = service.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    p.edit().putInt("deteccoes", p.getInt("deteccoes", 0) + 1).apply()
                    save(service, "DETECTADO", phrase, "onDetected")
                    runCatching { service.showSession(Bundle(), 0) }
                        .onFailure { save(service, "DETECTADO abertura falhou: ${it.message}", phrase, "showSession erro") }
                }
                override fun onError() { save(service, "onError", phrase, "onError") }
                override fun onRecognitionPaused() { save(service, "paused", phrase, "onRecognitionPaused") }
                override fun onRecognitionResumed() { save(service, "resumed", phrase, "onRecognitionResumed") }
            }
            val factory = VoiceInteractionService::class.java.getMethod(
                "createAlwaysOnHotwordDetector",
                String::class.java, Locale::class.java,
                java.util.concurrent.Executor::class.java,
                AlwaysOnHotwordDetector.Callback::class.java,
            )
            detector = factory.invoke(service, phrase, Locale("pt", "BR"), executor, callback)
            save(service, "detector criado, aguardando availability", phrase, "factory ok")
        } catch (e: Exception) {
            val cause = e.cause ?: e
            save(service, "factory falhou: ${cause.javaClass.simpleName}: ${cause.message}", phrase, "factory erro")
            Log.w(TAG, "factory falhou p/ $phrase", cause)
            tryNext(service)
        }
    }

    private fun startRecognition(service: VoiceInteractionService, phrase: String) {
        try {
            val ok = detector?.javaClass?.getMethod("startRecognition")?.invoke(detector)
            save(service, "ENROLLED startRecognition=$ok", phrase, "startRecognition")
        } catch (e: Exception) {
            val cause = e.cause ?: e
            save(
                service,
                "ENROLLED mas startRecognition falhou: ${cause.javaClass.simpleName}: ${cause.message}",
                phrase, "startRecognition erro",
            )
        }
    }
}
