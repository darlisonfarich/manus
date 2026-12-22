// O WebSocket real do link (passo 4): liga o LinkSession a uma conexão OkHttp com o Muse. Equivale ao
// _open e à parte de conexão de LinkSession.run em musegadget/link_client.py do
// facebookincubator/muse-gadget-sdk (Copyright (c) Meta Platforms, Inc. and affiliates; Apache
// License 2.0). Mudanças: OkHttp no lugar do pacote websockets do Python; ping de 20 s como o SDK;
// o desfecho de um upgrade recusado (401/403) vem do status HTTP do onFailure.
package com.darlisonfarich.gadgetlink.noise

import com.darlisonfarich.gadgetlink.MuseApi
import com.darlisonfarich.gadgetlink.Vm
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.internal.ws.RealWebSocket
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit

class OkHttpLinkLauncher(
    private val client: OkHttpClient,
    private val device: (PairingRecord) -> DeviceDescription,
    private val clock: LinkClock,
    /** wss em produção; os testes usam ws contra um servidor local. */
    private val secure: Boolean = true,
    private val log: (String) -> Unit = {},
    private val userAgent: String = MuseApi.USER_AGENT,
    /**
     * app_id da URL do Noise (fixo por conexão, vai no upgrade). null = sem app_id, como o link do
     * gadget sempre foi; a voz usa "hatch-web" (a única identidade nomeada no SDK).
     */
    private val appId: String? = null,
    /** O despachante dos link.invoke da instância registrada; null = sem comandos (como antes). */
    private val invokes: InvokeHandler? = null,
) : SessionLauncher {
    companion object {
        const val PING_INTERVAL_S = 20L
        const val HANDSHAKE_TIMEOUT_S = 20L

        /**
         * Os pings que uma conexão trocou, para o log do fim dela (build 61): os nossos enviados, os pongs que voltaram
         * e os pings que o servidor mandou. Diz, numa queda, se os nossos pings ainda eram respondidos e se o servidor
         * também pinga o celular. null se o OkHttp não expõe a contagem (outra implementação de WebSocket).
         */
        internal fun pingSummary(webSocket: WebSocket): String? = (webSocket as? RealWebSocket)?.let {
            "pings: sent ${it.sentPingCount()}, pongs ${it.receivedPongCount()}, from server ${it.receivedPingCount()}"
        }
    }

    private class Done : SessionLauncher.Handle {
        override fun stop() {}
    }

    override fun launch(vm: Vm, pairing: PairingRecord, events: SessionLauncher.Events): SessionLauncher.Handle {
        var registeredAtMs: Long? = null
        val socketRef = java.util.concurrent.atomic.AtomicReference<WebSocket?>(null)
        val session = open(vm, pairing, registerDevice = true, onSocket = { socketRef.set(it) }, listener = object : LinkListener {
            override fun onRegistered() {
                registeredAtMs = clock.nowMs()
                events.onRegistered()
            }

            override fun onOutcome(outcome: LinkOutcome) {
                val lasted = registeredAtMs?.let { clock.nowMs() - it } ?: 0L
                events.onEnded(outcome, lasted)
            }

            override fun log(line: String) = this@OkHttpLinkLauncher.log(line)
        }) ?: return Done()
        return object : SessionLauncher.Handle {
            override fun stop() = session.stop()
            override fun openChatStream(body: ByteArray, sink: StreamSink): Long? =
                openChatRequest(
                    com.darlisonfarich.gadgetlink.Delegation.CHAT_PATH,
                    com.darlisonfarich.gadgetlink.DelegationClient.chatHeaders(java.util.UUID.randomUUID().toString()),
                    body, sink,
                )
            override fun openChatRequest(path: String, headers: List<Header>, body: ByteArray, sink: StreamSink): Long? =
                if (!session.isRegistered) null
                else session.openRequest("POST", path, headers, body, sink)
            override fun resetChatStream(streamId: Long): Boolean = session.resetStream(streamId, "delegation")
            override fun pongCount(): Long? =
                (socketRef.get() as? RealWebSocket)?.let { runCatching { it.receivedPongCount().toLong() }.getOrNull() }
        }
    }

    /**
     * Abre o WebSocket Noise e devolve a [LinkSession] que o roda. [registerDevice] falso é a sessão da
     * voz (sem /link-control). [onUpgrade] recebe o status HTTP do upgrade: 101 quando abriu, o código
     * quando foi recusado, null quando caiu sem resposta HTTP. Devolve null (e já entregou CLOSED ao
     * [listener]) se o noise_host salvo não vira URL.
     */
    fun open(
        vm: Vm,
        pairing: PairingRecord,
        registerDevice: Boolean,
        listener: LinkListener,
        onUpgrade: (Int?) -> Unit = {},
        onSocket: (WebSocket) -> Unit = {},
    ): LinkSession? {
        val host = pairing.noiseHost.ifEmpty { LinkWire.DEFAULT_NOISE_HOST }
        val vmId = vm.vmId.ifEmpty { vm.vmName }
        val url = try {
            LinkWire.noiseUrl(host, vmId, appId).let { if (secure) it else it.replaceFirst("wss://", "ws://") }
        } catch (e: IllegalArgumentException) {
            // O noise_host vem do celular que pareou: só host:porta puro vira URL (nada de caminho, usuário, consulta).
            log("invalid noise host; not connecting")
            listener.onOutcome(LinkOutcome.CLOSED)
            return null
        }

        // A sessão nasce antes do WebSocket existir e onOpen pode chegar de outra thread antes de
        // newWebSocket retornar: envios nesse intervalo ficam enfileirados (ordem preservada) e
        // são entregues no attach, em vez de virarem falha terminal falsa (race do teste :223).
        val socket = PendingSocket()
        val session = LinkSession(
            device = device(pairing), socket = socket, listener = listener, registerDevice = registerDevice,
            invokes = if (registerDevice) invokes else null,
        )

        // O bearer da VM vai no cabeçalho do upgrade, nunca na URL nem no log.
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${vm.vmAuthToken}")
            .header("User-Agent", userAgent)
            .build()
        val http = client.newBuilder()
            .pingInterval(PING_INTERVAL_S, TimeUnit.SECONDS)
            .connectTimeout(HANDSHAKE_TIMEOUT_S, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // o ping de 20 s é quem acusa uma conexão morta
            .build()
        log("connecting to ${vm.vmName.ifEmpty { vm.vmId }}" + if (appId != null) " (app $appId)" else "")
        val ws = http.newWebSocket(request, object : WebSocketListener() {
            @Volatile private var opened = false
            private val pingsLogged = java.util.concurrent.atomic.AtomicBoolean(false)

            /** Uma vez por conexão aberta, antes do desfecho (ver [pingSummary]). */
            private fun logPings(webSocket: WebSocket) {
                if (!opened || !pingsLogged.compareAndSet(false, true)) return
                runCatching { pingSummary(webSocket) }.getOrNull()?.let(log)
            }

            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened = true
                onUpgrade(response.code)
                session.onOpen()
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = session.onBinary(bytes.toByteArray())

            override fun onMessage(webSocket: WebSocket, text: String) = session.onText()

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                logPings(webSocket)
                webSocket.close(code, reason)
                session.onClosed("closing $code")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                logPings(webSocket)
                session.onClosed("closed $code")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                logPings(webSocket)
                // Antes de abrir, uma resposta HTTP é o upgrade recusado; depois, é a conexão que caiu.
                if (!opened) onUpgrade(response?.code)
                if (!opened && response != null) session.onUpgradeRejected(response.code) else session.onClosed(t.javaClass.simpleName)
            }
        })
        if (!socket.attach(ws)) session.onClosed("send failed")
        onSocket(ws)
        return session
    }

    /** LinkSocket que enfileira envios até o WebSocket real ser anexado. */
    private class PendingSocket : LinkSocket {
        private val lock = Any()
        private var ws: WebSocket? = null
        private var closed = false
        private val pending = ArrayDeque<ByteArray>()

        override fun sendBinary(data: ByteArray): Boolean = synchronized(lock) {
            if (closed) false else ws?.send(data.toByteString()) ?: run { pending.addLast(data); true }
        }

        override fun close() {
            val current = synchronized(lock) { closed = true; pending.clear(); ws }
            current?.close(1000, "done")
        }

        fun attach(webSocket: WebSocket): Boolean = synchronized(lock) {
            ws = webSocket
            if (closed) { webSocket.close(1000, "done"); return true }
            while (pending.isNotEmpty()) {
                if (!webSocket.send(pending.removeFirst().toByteString())) { pending.clear(); return false }
            }
            true
        }
    }
}
