package com.wangzan101.mika.mcp

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

/**
 * Emissor JPEG/WebSocket v1 conforme docs/stream-protocolo.md.
 *
 * Sem MediaProjection aqui: [frameSource] entrega o Bitmap atual (ou null se
 * indisponível/redacted — null simplesmente pula o tick). O Bitmap retornado
 * é transferida a esta classe: recicla a fonte após o encode (e o
 * redimensionado interno). Quem entrega não pode reusar o Bitmap.
 *
 * Auth: espera `challenge` do receptor e responde `hello` com
 * proof = base64url(HMAC-SHA256(segredo, nonceBytes ‖ deviceUtf8 ‖ "1"Utf8)).
 * O segredo nunca trafega nem é logado. Frames só fluem após `welcome`.
 */
class LiveScreenStream(
    private val url: String,
    private val deviceId: String,
    secret: ByteArray,
    private val frameSource: () -> Bitmap?,
    private val client: OkHttpClient = defaultClient(),
    private val onState: (State) -> Unit = {},
    initialFps: Int = 5,
    initialQuality: Int = 70,
) {
    enum class State { IDLE, CONNECTING, AUTHENTICATING, STREAMING, RECONNECTING, STOPPED, FAILED }

    data class Stats(
        val sent: Long, val droppedLocal: Long, val lastSeq: Long,
        val encodeMsLast: Long, val state: State,
    )

    // Cópia defensiva; zerada no stop().
    private val secret = secret.copyOf()

    @Volatile private var state: State = State.IDLE
    @Volatile private var fps = initialFps.coerceIn(1, 10)
    @Volatile private var quality = initialQuality.coerceIn(1, 85)
    @Volatile private var maxInflight = 2
    @Volatile private var lastAckSeq = -1L
    @Volatile private var lastAckAtMs = 0L
    @Volatile private var firstFramePending = true
    @Volatile private var wantFrameNow = false

    private val running = AtomicBoolean(false)
    private val seq = AtomicLong(0)
    private val sent = AtomicLong(0)
    private val dropped = AtomicLong(0)
    private val encodeMsLast = AtomicLong(0)

    /** Fila latest-wins: no máximo 1 frame aguardando envio (protocolo §5). */
    private val pending = AtomicReference<ByteString?>(null)
    private val socketRef = AtomicReference<WebSocket?>(null)

    private var scope: CoroutineScope? = null
    private var captureJob: Job? = null
    private var senderJob: Job? = null

    fun stats() = Stats(sent.get(), dropped.get(), seq.get() - 1, encodeMsLast.get(), state)

    @Synchronized
    fun start() {
        if (!running.compareAndSet(false, true)) return
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = s
        s.launch { connectLoop() }
    }

    /** Para captura e socket; não reconecta. Idempotente. */
    @Synchronized
    fun stop(reason: String = "user_stop") {
        if (!running.compareAndSet(true, false)) return
        runCatching {
            socketRef.get()?.send(JSONObject().put("t", "bye").put("reason", reason).toString())
        }
        socketRef.getAndSet(null)?.close(1000, reason)
        captureJob?.cancel(); senderJob?.cancel()
        scope?.cancel(); scope = null
        pending.set(null)
        secret.fill(0)
        setState(State.STOPPED)
    }

    private fun setState(s: State) { state = s; runCatching { onState(s) } }

    private suspend fun connectLoop() {
        var backoffMs = 500L
        while (running.get()) {
            setState(if (backoffMs == 500L) State.CONNECTING else State.RECONNECTING)
            val closed = kotlinx.coroutines.CompletableDeferred<Int>()
            val ws = client.newWebSocket(
                Request.Builder().url(url).build(),
                listener(closed),
            )
            socketRef.set(ws)
            val code = closed.await()
            socketRef.compareAndSet(ws, null)
            captureJob?.cancel(); senderJob?.cancel()
            pending.set(null)
            if (!running.get()) break
            // Auth recusada / protocolo: não insistir em loop (protocolo §7).
            if (code == 4401 || code == 4400 || code == 4403 || code == 4429) {
                running.set(false); setState(State.FAILED); return
            }
            val jitter = (backoffMs * 0.2 * (Math.random() * 2 - 1)).toLong()
            delay(backoffMs + jitter)
            backoffMs = minOf(backoffMs * 2, 10_000L)
        }
    }

    private fun listener(closed: kotlinx.coroutines.CompletableDeferred<Int>) =
        object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                setState(State.AUTHENTICATING) // aguarda challenge
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.length > 4096) return
                val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (msg.optString("t")) {
                    "challenge" -> sendHello(webSocket, msg)
                    "welcome" -> {
                        applyCfg(msg.optJSONObject("cfg"))
                        seq.set(0); lastAckSeq = -1; firstFramePending = true
                        setState(State.STREAMING)
                        startPumps(webSocket)
                    }
                    "cfg" -> applyCfg(msg)
                    "ack" -> { lastAckSeq = msg.optLong("seq", lastAckSeq); lastAckAtMs = SystemClock.elapsedRealtime() }
                    "want_frame" -> wantFrameNow = true
                    "stop" -> { webSocket.close(1000, "stop"); stop("done") }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
                closed.complete(code)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closed.complete(code)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                closed.complete(response?.code ?: -1)
            }
        }

    private fun sendHello(ws: WebSocket, challenge: JSONObject) {
        val nonceB64 = challenge.optString("nonce")
        val exp = challenge.optLong("exp", 0)
        if (nonceB64.isEmpty() || (exp > 0 && System.currentTimeMillis() > exp)) {
            ws.close(4401, "challenge expired"); return
        }
        val nonce = runCatching {
            Base64.decode(nonceB64, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        }.getOrNull() ?: run { ws.close(4401, "bad nonce"); return }
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(secret, "HmacSHA256"))
        }
        mac.update(nonce)
        mac.update(deviceId.toByteArray(Charsets.UTF_8))
        val proof = Base64.encodeToString(
            mac.doFinal("1".toByteArray(Charsets.UTF_8)),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        val hello = JSONObject()
            .put("t", "hello").put("v", 1).put("device", deviceId).put("proof", proof)
            .put("caps", JSONObject()
                .put("max_w", 1920).put("max_h", 1920)
                .put("codecs", org.json.JSONArray().put("jpeg"))
                .put("fps_max", 10))
        ws.send(hello.toString())
    }

    private fun applyCfg(cfg: JSONObject?) {
        cfg ?: return
        if (cfg.has("fps")) fps = cfg.optInt("fps", fps).coerceIn(1, 10)
        if (cfg.has("q")) quality = cfg.optInt("q", quality).coerceIn(1, 85)
        if (cfg.has("max_inflight")) maxInflight = cfg.optInt("max_inflight", maxInflight).coerceIn(1, 8)
    }

    private fun startPumps(ws: WebSocket) {
        val s = scope ?: return
        captureJob?.cancel(); senderJob?.cancel()
        captureJob = s.launch {
            while (isActive && running.get()) {
                val intervalMs = 1000L / fps
                val t0 = SystemClock.elapsedRealtime()
                captureOnce()
                // want_frame fura o intervalo (pós-toque, protocolo §3.2).
                var waited = SystemClock.elapsedRealtime() - t0
                while (waited < intervalMs && !wantFrameNow && isActive) {
                    delay(minOf(10L, intervalMs - waited))
                    waited = SystemClock.elapsedRealtime() - t0
                }
                wantFrameNow = false
            }
        }
        senderJob = s.launch {
            while (isActive && running.get()) {
                val frame = pending.getAndSet(null)
                if (frame == null) { delay(5); continue }
                // Backpressure: socket cheio ou inflight estourado sem ack velho → descarta.
                val ackStale = SystemClock.elapsedRealtime() - lastAckAtMs > 2L * (1000L / fps)
                val inflightOk = (seq.get() - 1) - lastAckSeq < maxInflight || ackStale
                if (ws.queueSize() > 256 * 1024 || !inflightOk) {
                    dropped.incrementAndGet(); continue
                }
                if (ws.send(frame)) sent.incrementAndGet() else dropped.incrementAndGet()
            }
        }
    }

    private fun captureOnce() {
        val src = runCatching { frameSource() }.getOrNull() ?: return
        if (src.isRecycled || src.width <= 0 || src.height <= 0) { if (!src.isRecycled) src.recycle(); return }
        val tsCapture = System.currentTimeMillis()
        val tsMono = SystemClock.elapsedRealtime()
        val t0 = SystemClock.elapsedRealtime()
        var scaled: Bitmap? = null
        try {
            val shortSide = minOf(src.width, src.height)
            val bmp = if (shortSide > SHORT_SIDE) {
                val scale = SHORT_SIDE.toFloat() / shortSide
                scaled = Bitmap.createScaledBitmap(
                    src,
                    max(1, (src.width * scale).roundToInt()),
                    max(1, (src.height * scale).roundToInt()),
                    true, // bilinear
                )
                scaled
            } else src // sem upscale
            val out = ByteArrayOutputStream(64 * 1024)
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)) return
            val jpeg = out.toByteArray()
            if (jpeg.size > 512 * 1024) { dropped.incrementAndGet(); return }
            val mySeq = seq.getAndIncrement()
            var flags = 0
            if (firstFramePending) { flags = flags or 0x01; firstFramePending = false }
            if (bmp.height >= bmp.width) flags = flags or 0x04 // retrato
            val header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN).apply {
                put(0x4D); put(0x4A)                 // magic "MJ"
                put(1)                               // versão
                put(0)                               // tipo jpeg
                putInt(mySeq.toInt())                // seq uint32
                putLong(tsCapture)                   // ts_capture uint64
                putInt(tsMono.toInt())               // ts_mono uint32
                putShort(bmp.width.toShort())
                putShort(bmp.height.toShort())
                put(quality.toByte())
                put(flags.toByte())
                putShort(0)                          // reserved
                putInt(jpeg.size)                    // payload_len
            }
            val frame = (header.array() + jpeg).toByteString()
            // Latest-wins: substitui o pendente não enviado.
            if (pending.getAndSet(frame) != null) dropped.incrementAndGet()
            encodeMsLast.set(SystemClock.elapsedRealtime() - t0)
        } finally {
            if (scaled != null && scaled !== src) scaled.recycle()
            if (!src.isRecycled) src.recycle() // posse transferida pelo frameSource
        }
    }

    companion object {
        private const val HEADER_SIZE = 32
        private const val SHORT_SIDE = 540

        /** Ping 10 s (protocolo §7); sem timeout de leitura (stream longo). */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(10, TimeUnit.SECONDS)
            .build()
    }
}
