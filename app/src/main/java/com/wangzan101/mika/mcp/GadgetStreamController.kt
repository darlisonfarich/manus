package com.wangzan101.mika.mcp

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Base64
import com.darlisonfarich.gadgetlink.commands.CommandException
import com.darlisonfarich.gadgetlink.commands.ErrorCode
import com.darlisonfarich.gadgetlink.commands.StreamControl
import com.wangzan101.mika.cap.phone.display.AgentSurface
import java.net.URI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Liga LiveScreenStream na superfície do agente: tap ≤10fps (AgentDisplay já limita a
 * 100ms; aqui dedup por lastFrameAt + frame velho >2s vira null), posse do Bitmap
 * transferida ao stream (recicla após encode), watchdog de lease + lease do link vivo.
 */
class GadgetStreamController(
    private val surface: () -> AgentSurface?,
    private val live: () -> LiveSession?,
    private val leaseAlive: () -> Boolean,
    private val deviceId: String = "manus",
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var stream: LiveScreenStream? = null
    @Volatile private var watchdog: Job? = null
    @Volatile private var leaseUntilMs = 0L
    @Volatile private var lastSentFrameAt = 0L

    @Synchronized
    fun start(args: StreamControl.StartArgs): JsonObject {
        val uri = runCatching { URI(args.url) }.getOrNull()
            ?: throw CommandException(ErrorCode.EXECUTOR_ERROR, "bad_url")
        val host = uri.host ?: throw CommandException(ErrorCode.EXECUTOR_ERROR, "bad_url_host")
        val loopback = host == "127.0.0.1" || host == "localhost" || host == "::1"
        val privateLan = host.startsWith("192.168.") || host.startsWith("10.") ||
            Regex("""172\.(1[6-9]|2\d|3[01])\..*""").matches(host) || host.endsWith(".local")
        // TLS: wss em qualquer lugar; ws só loopback/LAN privada (rendezvous Oracle depois traz wss).
        if (uri.scheme == "ws" && !loopback && !privateLan)
            throw CommandException(ErrorCode.LOCAL_GATE_DENIED, "ws_requires_tls_outside_lan")
        if (uri.scheme != "ws" && uri.scheme != "wss")
            throw CommandException(ErrorCode.EXECUTOR_ERROR, "bad_url_scheme")
        val secret = args.secretB64?.let {
            runCatching { Base64.decode(it, Base64.URL_SAFE or Base64.NO_WRAP) }.getOrNull()
                ?: throw CommandException(ErrorCode.EXECUTOR_ERROR, "bad_secret_b64")
        } ?: ByteArray(0)
        if (!loopback && secret.size < 16)
            throw CommandException(ErrorCode.LOCAL_GATE_DENIED, "secret_required")
        if (surface() == null) throw CommandException(ErrorCode.UNAVAILABLE, "no_agent_display")

        stopInternal("restart")
        lastSentFrameAt = 0L
        val s = LiveScreenStream(
            url = args.url, deviceId = deviceId, secret = secret,
            frameSource = { tap() },
            initialFps = args.fps, initialQuality = args.quality,
        )
        stream = s
        leaseUntilMs = SystemClock.elapsedRealtime() + args.leaseMs
        live()?.begin()
        s.start()
        watchdog = scope.launch {
            while (isActive) {
                delay(1_000)
                if (SystemClock.elapsedRealtime() > leaseUntilMs || !leaseAlive()) {
                    stopInternal("lease_expired"); break
                }
            }
        }
        return JsonObject(mapOf(
            "ok" to JsonPrimitive(true), "state" to JsonPrimitive("starting"),
            "url_host" to JsonPrimitive(host), "fps" to JsonPrimitive(args.fps),
            "quality" to JsonPrimitive(args.quality), "lease_ms" to JsonPrimitive(args.leaseMs),
        ))
    }

    /** Tap: null se sem superfície, frame repetido (dedup) ou velho (>2s). Posse passa ao stream. */
    private fun tap(): Bitmap? {
        val surf = surface() ?: return null
        if (surf.secureWindow) return null
        val at = surf.lastFrameAt() ?: return null
        if (at == lastSentFrameAt) return null
        val ageMs = (System.nanoTime() - at) / 1_000_000
        if (ageMs > 2_000) return null
        val bmp = surf.latestFrameBitmap() ?: return null
        lastSentFrameAt = at
        return bmp
    }

    @Synchronized
    fun stop(): JsonObject {
        val st = stream?.stats()
        stopInternal("user_stop")
        return JsonObject(mapOf(
            "ok" to JsonPrimitive(true), "state" to JsonPrimitive("stopped"),
            "sent" to JsonPrimitive(st?.sent ?: 0), "dropped" to JsonPrimitive(st?.droppedLocal ?: 0),
        ))
    }

    @Synchronized
    private fun stopInternal(reason: String) {
        watchdog?.cancel(); watchdog = null
        stream?.stop(reason); stream = null
        if (reason != "restart") runCatching { live()?.stop() }
    }
}
