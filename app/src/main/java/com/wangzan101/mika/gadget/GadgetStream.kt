package com.wangzan101.mika.gadget

import com.darlisonfarich.gadgetlink.commands.CommandException
import com.darlisonfarich.gadgetlink.commands.ErrorCode
import com.darlisonfarich.gadgetlink.commands.StreamConnect
import com.darlisonfarich.gadgetlink.commands.StreamControl
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString

/**
 * phone.stream_start/stop — cliente WebSocket de SAÍDA (nenhuma porta local aberta):
 * frames JPEG da tela virtual (host.streamFrameJpeg) até o lease expirar, o gate fechar
 * ou stream_stop. Autenticação: HMAC-SHA256(segredo, timestamp) em header; o segredo
 * nunca é logado, ecoado nem guardado além da sessão (zerado ao parar).
 */
internal object GadgetStream {
    private val running = AtomicBoolean(false)
    private val sent = AtomicLong(0)
    private val dropped = AtomicLong(0)
    @Volatile private var socket: WebSocket? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var leaseDeadlineMs: Long = 0
    @Volatile private var state: String = "stopped"

    @Synchronized
    fun start(host: GadgetPhoneHost, args: StreamControl.StartArgs): JsonObject {
        host.checkAccess(writes = true)
        stopLocked()
        val secret = args.secretB64?.let {
            runCatching { Base64.getUrlDecoder().decode(it) }.getOrNull()
                ?: throw CommandException(ErrorCode.EXECUTOR_ERROR, "stream_secret_invalid")
        }
        val timestamp = System.currentTimeMillis().toString()
        val request = Request.Builder().url(args.url.replaceFirst("ws://", "http://").replaceFirst("wss://", "https://"))
            .apply {
                if (secret != null) {
                    header("X-Stream-Timestamp", timestamp)
                    header("X-Stream-Hmac", hmacHex(secret, timestamp))
                }
            }.build()
        val client = OkHttpClient()
        state = "connecting"; sent.set(0); dropped.set(0)
        leaseDeadlineMs = System.currentTimeMillis() + args.leaseMs
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { state = "streaming" }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                state = "failed"; running.set(false)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (state == "streaming" || state == "connecting") state = "closed"
                running.set(false)
            }
        })
        socket = ws
        running.set(true)
        worker = Thread({
            val intervalMs = 1000L / args.fps
            try {
                while (running.get() && System.currentTimeMillis() < leaseDeadlineMs) {
                    val frameStart = System.currentTimeMillis()
                    val jpeg = try {
                        runBlocking { host.streamFrameJpeg(args.quality) }
                    } catch (e: CommandException) {
                        state = "gate_denied"; break // gate fechou: para, sem frame novo
                    } catch (e: Exception) { null }
                    if (jpeg == null) dropped.incrementAndGet()
                    else if (ws.send(jpeg.toByteString())) sent.incrementAndGet()
                    else { dropped.incrementAndGet(); if (state == "failed" || state == "closed") break }
                    val wait = intervalMs - (System.currentTimeMillis() - frameStart)
                    if (wait > 0) Thread.sleep(wait)
                }
                if (running.get() && System.currentTimeMillis() >= leaseDeadlineMs) state = "lease_expired"
            } catch (e: InterruptedException) {
                // stream_stop
            } finally {
                running.set(false)
                runCatching { ws.close(1000, "stream_end") }
                secret?.fill(0)
                if (state == "streaming" || state == "connecting") state = "stopped"
            }
        }, "gadget-stream").apply { isDaemon = true; start() }
        val deadline = System.currentTimeMillis() + StreamConnect.WAIT_MS
        while (System.currentTimeMillis() < deadline && !StreamConnect.ready(state) && !StreamConnect.failed(state)) {
            Thread.sleep(25)
        }
        if (!StreamConnect.ready(state)) {
            stopLocked()
            throw CommandException(ErrorCode.UNAVAILABLE, if (StreamConnect.failed(state)) "stream_connect_failed" else "stream_connect_timeout")
        }
        return buildJsonObject {
            put("ok", true); put("state", state)
            put("url_host", StreamControl.safeHost(args.url))
            put("fps", args.fps); put("quality", args.quality); put("lease_ms", args.leaseMs)
        }
    }

    @Synchronized
    fun stop(): JsonObject {
        stopLocked()
        return buildJsonObject {
            put("ok", true); put("state", state)
            put("sent", sent.get()); put("dropped", dropped.get())
        }
    }

    private fun stopLocked() {
        running.set(false)
        worker?.interrupt(); worker = null
        runCatching { socket?.close(1000, "stream_stop") }; socket = null
        if (state == "streaming" || state == "connecting") state = "stopped"
    }

    private fun hmacHex(secret: ByteArray, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
