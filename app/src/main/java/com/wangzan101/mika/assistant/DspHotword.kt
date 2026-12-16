package com.wangzan101.mika.assistant

import android.content.Context
import android.content.Intent
import android.service.voice.VoiceInteractionService
import android.util.Log
import com.wangzan101.mika.ui.MainActivity
import java.lang.reflect.Proxy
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
        attempt = 0
        tryNext(service)
    }

    private fun tryNext(service: VoiceInteractionService) {
        if (attempt >= CANDIDATES.size) {
            save(service, "nenhum candidato ENROLLED", evento = "fim candidatos")
            return
        }
        val phrase = CANDIDATES[attempt++]
        try {
            val callbackClass = Class.forName(
                "android.service.voice.AlwaysOnHotwordDetector\$Callback",
            )
            val callback = Proxy.newProxyInstance(
                callbackClass.classLoader, arrayOf(callbackClass),
            ) { _, method, args ->
                when (method.name) {
                    "onAvailabilityChanged" -> {
                        val status = (args?.get(0) as? Int) ?: -999
                        save(service, "availability=$status", phrase, "onAvailabilityChanged")
                        if (status == 2) { // STATE_KEYPHRASE_ENROLLED
                            startRecognition(service, phrase)
                        } else {
                            runCatching {
                                detector?.javaClass?.getMethod("destroy")?.invoke(detector)
                            }
                            detector = null
                            tryNext(service)
                        }
                    }
                    "onDetected" -> {
                        val p = service.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        p.edit().putInt("deteccoes", p.getInt("deteccoes", 0) + 1).apply()
                        save(service, "DETECTADO", phrase, "onDetected")
                        service.startActivity(
                            Intent(service, MainActivity::class.java)
                                .putExtra(AssistantBridge.EXTRA_OPEN_ASSISTANT, true)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                    "onError" -> save(service, "onError", phrase, "onError")
                    "onRecognitionPaused", "onRecognitionResumed" ->
                        save(service, method.name, phrase, method.name)
                }
                null
            }
            val factory = VoiceInteractionService::class.java.getMethod(
                "createAlwaysOnHotwordDetector",
                String::class.java, Locale::class.java,
                java.util.concurrent.Executor::class.java, callbackClass,
            )
            detector = factory.invoke(
                service, phrase, Locale("pt", "BR"),
                Executors.newSingleThreadExecutor(), callback,
            )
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
