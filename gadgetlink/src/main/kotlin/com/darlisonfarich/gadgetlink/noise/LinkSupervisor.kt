// Supervisor do link (passo 4): o laço que mantém o celular registrado no Muse. Port do laço de
// Service.run e de _maybe_refresh em musegadget/service.py do facebookincubator/muse-gadget-sdk
// (Copyright (c) Meta Platforms, Inc. and affiliates; Apache License 2.0). Mudanças: Kotlin; em vez
// de asyncio, passos agendados num único executor (agendador, relógio, armazenamento, API e
// lançador de sessão são injetados, então cada decisão é testável sem rede nem relógio real); a
// sessão roda fora daqui (o lançador abre o WebSocket) e avisa o desfecho por callback.
package com.darlisonfarich.gadgetlink.noise

import com.darlisonfarich.gadgetlink.MuseApi
import com.darlisonfarich.gadgetlink.RefreshResult
import com.darlisonfarich.gadgetlink.Vm
import com.darlisonfarich.gadgetlink.VmList
import com.darlisonfarich.gadgetlink.VmListWithFields

/** O que o supervisor lê do pairing.json. Tempos em segundos de relógio de parede, como o SDK. */
data class PairingRecord(
    val accessToken: String,
    val refreshToken: String,
    val apiUrlV2: String,
    val noiseHost: String,
    val accessTokenSavedAt: Long,
    val sdkTokenHint: String?,
)

sealed interface PairingLoad {
    data object NotPaired : PairingLoad
    class Invalid(val problem: String) : PairingLoad
    class Paired(val record: PairingRecord) : PairingLoad
}

interface PairingStore {
    fun load(): PairingLoad
    fun save(record: PairingRecord)
    fun delete()
}

/** A API do Muse; a implementação real chama [MuseApi]. */
interface MuseApiPort {
    fun fetchVmList(accessToken: String, apiRoot: String): VmList

    /** A lista mais os nomes dos campos de cada entrada. Padrão: a mesma lista, nomes desconhecidos (null). */
    fun fetchVmListWithFields(accessToken: String, apiRoot: String): VmListWithFields =
        VmListWithFields(fetchVmList(accessToken, apiRoot), null)

    fun refreshDeviceToken(refreshToken: String, deviceId: String, apiRoot: String, sdkToken: String?): RefreshResult
}

class RealMuseApi : MuseApiPort {
    override fun fetchVmList(accessToken: String, apiRoot: String) = MuseApi.fetchVmList(accessToken, apiRoot)
    override fun fetchVmListWithFields(accessToken: String, apiRoot: String) = MuseApi.fetchVmListWithFields(accessToken, apiRoot)
    override fun refreshDeviceToken(refreshToken: String, deviceId: String, apiRoot: String, sdkToken: String?) =
        MuseApi.refreshDeviceToken(refreshToken, deviceId, apiRoot, sdkToken)
}

/** Passos agendados sempre na MESMA thread, um por vez. */
/** Build 86: contador de 401 persistido (sobrevive à morte do processo) + último instante (parede, ms). */
interface AuthRejectionStore {
    data class Entry(val count: Int, val lastWallMs: Long, val pairingKey: String)
    fun load(): Entry?
    /** false = commit falhou; quem chama loga (nunca silêncio). */
    fun save(count: Int, lastWallMs: Long, pairingKey: String): Boolean
    fun clear(): Boolean
}

interface LinkScheduler {
    fun schedule(delayMs: Long, task: () -> Unit)
}

interface LinkClock {
    /** Relógio monotônico, em ms. */
    fun nowMs(): Long

    /** Relógio de parede, em segundos (idade do token). */
    fun wallSeconds(): Long
}

/** Quem abre a conexão de verdade (OkHttp) e roda a [LinkSession]. */
interface SessionLauncher {
    interface Handle {
        fun stop()

        /** Build 85: pongs recebidos nesta conexão (null = launcher não expõe). O supervisor usa a
         * variação da contagem para saber quando foi o último pong ([LinkSupervisor.lastPongAtMs]). */
        fun pongCount(): Long? = null

        /**
         * Build 78 (delegação Mika -> Shaun): abre POST /chat/stream NA sessão registrada desta
         * conexão (openRequest), sem canal novo. null = sessão não ativa / rota não suportada.
         */
        fun openChatStream(body: ByteArray, sink: StreamSink): Long? = null

        /**
         * Build 79 (delegação): POST genérico na sessão registrada — /chat/subscribe (resposta
         * NDJSON, aberto antes do envio) e /chat/stream (só ACK). null = sessão não ativa.
         */
        fun openChatRequest(path: String, headers: List<Header>, body: ByteArray, sink: StreamSink): Long? = null

        /** resetStream de um stream aberto por [openChatStream]/[openChatRequest] (cancelamento/timeout). */
        fun resetChatStream(streamId: Long): Boolean = false
    }

    interface Events {
        fun onRegistered()

        /** @param lastedMs quanto durou DESDE o registro (0 se nunca registrou). */
        fun onEnded(outcome: LinkOutcome, lastedMs: Long)
    }

    fun launch(vm: Vm, pairing: PairingRecord, events: Events): Handle
}

enum class SupervisorState { IDLE, NOT_PAIRED, INVALID_PAIRING, REFRESHING_TOKEN, FETCHING_VMS, NO_VM, CONNECTING, REGISTERED, WAITING_TO_RECONNECT, STOPPED }

interface SupervisorListener {
    fun onState(state: SupervisorState, detail: String = "") {}
    fun log(line: String) {}
}

class LinkSupervisor(
    private val deviceId: String,
    private val sdkToken: String?,
    /** Dica do token do SDK atual (config.sdk_token_hint), para avisar se o pareamento usou outro. */
    private val sdkTokenHint: String?,
    private val store: PairingStore,
    private val api: MuseApiPort,
    private val launcher: SessionLauncher,
    private val scheduler: LinkScheduler,
    private val clock: LinkClock,
    private val listener: SupervisorListener = object : SupervisorListener {},
    private val authStore: AuthRejectionStore? = null,
) {
    companion object {
        const val BACKOFF_BASE_MS = 2_000L
        const val BACKOFF_MAX_MS = 60_000L
        const val AUTH_BACKOFF_MIN_MS = 15_000L
        const val HEALTHY_SESSION_MS = 30_000L
        const val HEALTHY_RECONNECT_MS = 1_000L
        const val UNPAIRED_POLL_MS = 30_000L

        /** O token do device vive ~4 h; gira com 3 h. */
        const val TOKEN_REFRESH_AGE_S = 3 * 3600L
        const val TOKEN_RETRY_MS = 300_000L

        /** Uma espera atrasada além disto é rodada pelo vigia ([nudge]); atraso menor é só o agendador normal. */
        const val NUDGE_GRACE_MS = 5_000L

        /** Build 85: teto de sessão travada. CONNECTING sem registrar, ou REGISTERED sem pong novo,
         * além disto = sessão zumbi: o vigia mata e reconecta. 90 s = 4-5 pings de 20 s perdidos. */
        const val SESSION_DEADLINE_MS = 90_000L

        /** Build 85: 401 no refresh só apaga o pareamento após este número de confirmações espaçadas. */
        const val AUTH_CONFIRMATIONS = 3

        /** Build 86: espaçamento mínimo entre tentativas que podem contar 401 (nudge não fura). */
        const val AUTH_SPACING_MS = 300_000L

        /** Build 86: REGISTERED sem contagem de pong (null) morre por idade além disto. */
        const val REGISTERED_NO_PONG_DEADLINE_MS = 10 * 60_000L
    }

    /** Espera crescente: 2 s, 4 s, ... até 60 s; o piso sobe depois de recusa de auth. */
    private class Backoff {
        var failures = 0
        var floorMs = 0L

        fun nextDelay(): Long {
            // Expoente limitado a 16: o resultado já satura em 60 s bem antes.
            val delay = minOf(BACKOFF_BASE_MS * (1L shl minOf(failures, 16)), BACKOFF_MAX_MS)
            failures++
            return maxOf(delay, floorMs)
        }

        fun reset() {
            failures = 0
            floorMs = 0
        }
    }

    // Tudo abaixo, menos [stopped] e [current], só é tocado pela thread do agendador: os passos, as
    // chamadas de rede e os callbacks da sessão (que voltam por scheduler.schedule) rodam nela. Por isso
    // nenhum método daqui é sincronizado: um stop() vindo da thread principal NÃO pode esperar uma
    // chamada de rede de 20 s.
    private val backoff = Backoff()
    private var started = false
    private var stoppedAnnounced = false
    private var tokenRejected = false
    private var lastRefreshAttemptMs: Long? = null
    private var sdkTokenChangeWarned = false

    @Volatile private var stopped = false
    @Volatile private var current: SessionLauncher.Handle? = null

    /**
     * A espera em curso ([later]): a ficha que o temporizador dela confere e quando ela vence no [clock] (que conta o
     * tempo do celular dormindo, ao contrário do temporizador). null = nenhuma espera pendente. Só a thread do
     * agendador mexe nos dois.
     */
    private var waitToken = 0L
    private var waitDueMs: Long? = null
    private var stepPending = false
    private var generation = 0L

    // Build 85: relógio da sessão em curso, para o deadline do vigia. Só a thread do agendador mexe.
    private var connectingSinceMs: Long? = null
    private var registeredSinceMs: Long? = null
    private var lastPongCount: Long? = null
    private var authRejections = 0
    private var lastAuthWallMs = 0L
    private var authLoadedForKey: String? = null
    private var authLoadFailedForKey: String? = null
    private var everSawPongCount = false
    private var lastPongCountSeenMs: Long? = null
    private var terminalPolls = 0
    private var tokenTimerToken = 0L

    /** Quando o último pong desta sessão foi visto pelo vigia (null = nenhum ainda / sem contagem). */
    @Volatile var lastPongAtMs: Long? = null
        private set

    /** Começa o laço. Os passos seguintes se agendam sozinhos. */
    fun start() {
        scheduler.schedule(0) {
            if (started || stopped) return@schedule
            started = true
            listener.onState(SupervisorState.IDLE)
            step()
        }
    }

    /**
     * Para o laço e a sessão em andamento (o desfecho STOPPED chega pelo callback da sessão). Pode ser
     * chamado de qualquer thread e nunca bloqueia.
     */
    fun isStopped(): Boolean = stopped

    fun stop() {
        stopped = true
        val handle = current
        if (handle != null) handle.stop() else scheduler.schedule(0) { announceStopped() }
    }

    private fun announceStopped() {
        if (stoppedAnnounced) return
        stoppedAnnounced = true
        listener.onState(SupervisorState.STOPPED)
    }

    private fun later(delayMs: Long, state: SupervisorState = SupervisorState.WAITING_TO_RECONNECT, detail: String = "") {
        listener.onState(state, detail.ifEmpty { "${delayMs / 1000} s" })
        val token = ++waitToken
        waitDueMs = clock.nowMs() + delayMs
        scheduler.schedule(delayMs) {
            if (token != waitToken) return@schedule // o vigia já rodou esta espera ([nudge])
            waitDueMs = null
            step()
        }
    }

    /**
     * O vigia (build 61), de qualquer thread: uma espera que devia ter acabado há [NUDGE_GRACE_MS] ou mais e não
     * acabou roda agora. O temporizador do agendador só conta o tempo em que o processador esteve acordado; com o
     * celular dormindo e nada segurando o processador, uma reconexão de 1 s esperava até alguém acordar o aparelho
     * (a queda das 02:21 voltou só às 02:34, quando o dono mexeu no celular). Sem espera pendente, sem atraso ou
     * depois do [stop], não faz nada. [onLate] recebe o atraso, na thread do agendador, quando rodou.
     */
    fun nudge(onLate: (lateMs: Long) -> Unit = {}) {
        scheduler.schedule(0) {
            if (stopped || !started) return@schedule
            // Build 85: sessão travada tem teto. O relógio conta o sono, mas o vigia só roda com a
            // CPU acordada (alarme + wake lock) e o ping é de 20 s: 90 s sem registrar / sem pong
            // novo, com o vigia passando a cada 2 min, é zumbi — mata e reconecta pelo backoff.
            if (current != null && sessionStuck()) {
                val h = current; current = null; generation++
                connectingSinceMs = null; registeredSinceMs = null; lastPongCount = null; lastPongAtMs = null; lastPongCountSeenMs = null; everSawPongCount = false
                listener.log("watchdog: stuck session killed; reconnecting")
                runCatching { h?.stop() }
                later(backoff.nextDelay())
                return@schedule
            }
            val due = waitDueMs
            if (due == null) {
                if (current == null && !stepPending) { listener.log("watchdog: idle supervisor revived"); step() }
                return@schedule
            }
            val late = clock.nowMs() - due
            if (late < NUDGE_GRACE_MS) return@schedule
            waitToken++ // o temporizador parado vira nada quando enfim disparar
            waitDueMs = null
            listener.log("watchdog: wait ${late / 1000} s late; running it now")
            runCatching { onLate(late) }
            step()
        }
    }

    /** Build 85: true se a sessão em curso passou do teto (ver [SESSION_DEADLINE_MS]). Atualiza
     * [lastPongAtMs] quando a contagem de pongs avança. Sem contagem de pong, REGISTERED não é
     * morto por idade: só CONNECTING tem teto nesse caso. */
    private fun sessionStuck(): Boolean {
        val now = clock.nowMs()
        connectingSinceMs?.let { return now - it >= SESSION_DEADLINE_MS }
        val reg = registeredSinceMs ?: return false
        val count = runCatching { current?.pongCount() }.getOrNull()
        if (count == null) {
            // Rodada 2: null desde sempre (build sem contagem) não é evidência de morte: nunca
            // entra no ciclo kill de 10 min. Só mata se já vimos contagem nesta instalação
            // (supervisor) e ela sumiu por tempo demais.
            if (!everSawPongCount) return false
            val since = lastPongCountSeenMs ?: reg
            val stuck = now - since >= REGISTERED_NO_PONG_DEADLINE_MS
            if (stuck) listener.log("watchdog: pong count vanished for ${(now - since) / 1000} s; killing")
            return stuck
        }
        everSawPongCount = true; lastPongCountSeenMs = now
        if (lastPongCount == null || count > (lastPongCount ?: Long.MIN_VALUE)) {
            if (lastPongCount != null) lastPongAtMs = now
            lastPongCount = count
            return false
        }
        val last = lastPongAtMs ?: reg
        return now - last >= SESSION_DEADLINE_MS
    }

    /** Build 85: gira o token também com a sessão registrada, sem reusar step()/later(): timer
     * próprio que só renova e se reagenda enquanto houver sessão registrada. */
    private fun armTokenTimer() {
        val token = ++tokenTimerToken
        scheduler.schedule(TOKEN_RETRY_MS) {
            if (token != tokenTimerToken || stopped || registeredSinceMs == null) return@schedule
            // Build 86: try/finally — exceção fora do runCatching não mata o timer sem rearmar.
            try {
                runCatching {
                    val loaded = store.load()
                    if (loaded is PairingLoad.Paired) maybeRefresh(loaded.record, force = false)
                }.onFailure { listener.log("token timer failed: ${it.javaClass.simpleName}") }
                if (runCatching { store.load() }.getOrNull() is PairingLoad.NotPaired) {
                    listener.onState(SupervisorState.NOT_PAIRED)
                    return@schedule
                }
                if (!stopped && registeredSinceMs != null) listener.onState(SupervisorState.REGISTERED)
            } catch (e: Exception) {
                listener.log("token timer failed: ${e.javaClass.simpleName}")
            } finally {
                if (token == tokenTimerToken && !stopped && registeredSinceMs != null &&
                    runCatching { store.load() }.getOrNull() !is PairingLoad.NotPaired
                ) armTokenTimer()
            }
        }
    }

    private fun step() {
        stepPending = false
        try { stepInner() } catch (e: Exception) {
            if (stopped) { announceStopped(); return }
            listener.log("supervisor step failed: ${e.javaClass.simpleName}: ${e.message}; retrying")
            val h=current; current = null; generation++; runCatching{h?.stop()}
            later(backoff.nextDelay())
        }
    }

    private fun stepInner() {
        if (stopped) {
            announceStopped()
            return
        }
        val pairing = when (val loaded = store.load()) {
            PairingLoad.NotPaired -> {
                if (terminalPolls == 0) listener.log("not paired")
                later(terminalPollDelay(), SupervisorState.NOT_PAIRED)
                return
            }
            is PairingLoad.Invalid -> {
                if (terminalPolls == 0) listener.log("saved pairing is unusable: ${loaded.problem}")
                later(terminalPollDelay(), SupervisorState.INVALID_PAIRING, loaded.problem)
                return
            }
            is PairingLoad.Paired -> loaded.record
        }
        terminalPolls = 0
        warnIfSdkTokenChanged(pairing)
        val fresh = maybeRefresh(pairing, force = false)
        if (fresh == null) {
            later(TOKEN_RETRY_MS)
            return
        }

        listener.onState(SupervisorState.FETCHING_VMS)
        val root = MuseApi.apiRoot(fresh.apiUrlV2)
        val list = api.fetchVmList(fresh.accessToken, root)
        if (list.status == 401) {
            listener.log("device token rejected by the API; refreshing")
            if (maybeRefresh(fresh, force = true) == null) {
                later(TOKEN_RETRY_MS)
            } else if (tokenRejected) {
                // Uma nova tentativa imediata com o primeiro token renovado; recusa repetida não pode
                // ficar girando renovações bem-sucedidas.
                backoff.floorMs = AUTH_BACKOFF_MIN_MS
                later(backoff.nextDelay())
            } else {
                stepPending = true; scheduler.schedule(0) { step() }
            }
            tokenRejected = true
            return
        }
        tokenRejected = false
        val vm = list.vms.firstOrNull { it.isDefault } ?: list.vms.firstOrNull()
        if (vm == null) {
            // No HTTP answer at all is the network (Wi-Fi off, no signal), not the account.
            listener.log(if (list.status == null) "the Muse API did not answer (no network?)" else "the account has no usable VM")
            later(backoff.nextDelay(), SupervisorState.NO_VM)
            return
        }

        listener.onState(SupervisorState.CONNECTING, vm.vmName.ifEmpty { vm.vmId })
        val gen = ++generation
        val handle = launcher.launch(vm, fresh, object : SessionLauncher.Events {
            override fun onRegistered() {
                scheduler.schedule(0) { if (gen == generation) registered() }
            }
            override fun onEnded(outcome: LinkOutcome, lastedMs: Long) {
                scheduler.schedule(0) { if (gen == generation) ended(outcome, lastedMs) }
            }
        })
        current = handle
        connectingSinceMs = clock.nowMs(); registeredSinceMs = null; lastPongCount = null; lastPongAtMs = null
        everSawPongCount = false; lastPongCountSeenMs = null // evidência é DESTA sessão/launcher
        // Um stop() que chegou entre o launch e esta linha não viu o handle: quem para a sessão é este teste.
        if (stopped) handle.stop()
    }

    private fun registered() {
        if (stopped) return
        connectingSinceMs = null; registeredSinceMs = clock.nowMs()
        lastPongCount = runCatching { current?.pongCount() }.getOrNull(); lastPongAtMs = null
        // Rodada 3: sessão nova parte do próprio registro — timestamp da sessão anterior
        // não mata esta; null nesta sessão só morre 10 min depois DESTE registro.
        lastPongCountSeenMs = registeredSinceMs
        everSawPongCount = lastPongCount != null
        authRejections = 0; lastAuthWallMs = 0L; authLoadedForKey = null; authLoadFailedForKey = null
        runCatching { if (authStore?.clear() == false) listener.log("auth spacing clear commit failed") }
        listener.onState(SupervisorState.REGISTERED)
        armTokenTimer()
    }

    private fun ended(outcome: LinkOutcome, lastedMs: Long) {
        current = null
        connectingSinceMs = null; registeredSinceMs = null; lastPongCount = null; lastPongAtMs = null; lastPongCountSeenMs = null; everSawPongCount = false
        tokenTimerToken++
        listener.log("session ended: ${outcome.name.lowercase()} after ${lastedMs / 1000} s")
        if (outcome == LinkOutcome.STOPPED || stopped) {
            announceStopped()
            return
        }
        if (outcome == LinkOutcome.UNPAIRED) {
            store.delete()
            listener.log("pairing removed; pair again to set up")
            stepPending = true; scheduler.schedule(0) { step() }
            return
        }
        val healthy = lastedMs >= HEALTHY_SESSION_MS
        if (healthy) backoff.reset()
        if (outcome == LinkOutcome.AUTH_REJECTED || outcome == LinkOutcome.FORBIDDEN) backoff.floorMs = AUTH_BACKOFF_MIN_MS
        val delay = if (healthy && outcome == LinkOutcome.CLOSED) HEALTHY_RECONNECT_MS else backoff.nextDelay()
        later(delay)
    }

    private fun warnIfSdkTokenChanged(pairing: PairingRecord) {
        val paired = pairing.sdkTokenHint
        if (sdkTokenChangeWarned || paired == null) return
        if (paired != sdkTokenHint) {
            sdkTokenChangeWarned = true
            listener.log("paired with SDK token $paired, not the current one; pair again to use it")
        }
    }

    /**
     * O pareamento atual, girando os tokens antes se estiver na hora. Devolve null só quando uma
     * renovação devida falhou e o token velho não deve ser usado agora; o pareamento é apagado quando
     * ele mesmo foi revogado (401).
     */
    /** Terminal persistente espaça até 15 min (cadência do job), sem loop de 30 s para sempre. */
    private fun terminalPollDelay(): Long {
        val d = minOf(UNPAIRED_POLL_MS shl minOf(terminalPolls, 5), 15 * 60_000L)
        terminalPolls++
        if (terminalPolls == 6) listener.log("watchdog: terminal state persists; polling every 15 min (job cadence)")
        return d
    }

    private fun pairingKey(pairing: PairingRecord): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest((deviceId + ":" + pairing.refreshToken).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(32)

    /** Contador 401 é do pareamento que o gerou: re-pair (refreshToken novo) não herda. */
    private fun loadAuthFor(pairing: PairingRecord): Boolean {
        val key = pairingKey(pairing)
        if (authLoadedForKey == key) return true
        // Só marca carregado após load sem exceção: falha de leitura tenta de novo no
        // próximo passo em vez de fingir contador zerado p/ sempre.
        val e = try { authStore?.load() } catch (ex: Exception) {
            // Rodada5-5: load falho NÃO herda contador/timestamp de outro pareamento
            // (re-pair em memória): zera e veta deleção até um load ok (authLoadedForKey
            // fica null p/ reler; 401 neste estado não incrementa p/ apagar nem salva).
            authRejections = 0; lastAuthWallMs = 0L; authLoadFailedForKey = key
            listener.log("auth spacing load failed, proceeding: ${ex.javaClass.simpleName}"); return true
        }
        authLoadFailedForKey = null
        authLoadedForKey = key
        if (e != null && e.pairingKey == key) { authRejections = e.count; lastAuthWallMs = e.lastWallMs }
        else { if (e != null) runCatching { if (authStore?.clear() == false) listener.log("auth spacing clear commit failed") }; authRejections = 0; lastAuthWallMs = 0L }
        return true
    }

    private fun maybeRefresh(pairing: PairingRecord, force: Boolean): PairingRecord? {
        // Load do contador 401 só quando refresh é devido: token fresco não lê store.
        if (!force && pairing.accessTokenSavedAt > clock.wallSeconds() - TOKEN_REFRESH_AGE_S) return pairing
        val last = lastRefreshAttemptMs
        if (!force && last != null && clock.nowMs() - last < TOKEN_RETRY_MS) return pairing
        loadAuthFor(pairing)
        // Build 86: 401 recente (persistido) espaça qualquer nova tentativa, mesmo force/nudge.
        val sinceAuthMs = clock.wallSeconds() * 1000 - lastAuthWallMs
        // Relógio para trás (diferença negativa) = espaçamento vencido, nunca lockout eterno.
        if (authRejections > 0 && lastAuthWallMs > 0 && sinceAuthMs in 0 until AUTH_SPACING_MS) {
            listener.log("token refresh spaced after 401 ($authRejections/$AUTH_CONFIRMATIONS)")
            return null
        }
        lastRefreshAttemptMs = clock.nowMs()
        listener.onState(SupervisorState.REFRESHING_TOKEN)
        val result = api.refreshDeviceToken(pairing.refreshToken, deviceId, MuseApi.apiRoot(pairing.apiUrlV2), sdkToken)
        val tokens = result.tokens
        if (tokens != null) {
            val updated = pairing.copy(
                accessToken = tokens.accessToken,
                refreshToken = tokens.refreshToken,
                accessTokenSavedAt = clock.wallSeconds(),
            )
            store.save(updated)
            authRejections = 0; lastAuthWallMs = 0L
            runCatching { if (authStore?.clear() == false) listener.log("auth spacing clear commit failed") }
            listener.log("device token rotated")
            return updated
        }
        if (result.status == 401) {
            // Build 85: um 401 isolado não apaga o pareamento (pode ser rotação concorrente/servidor).
            // Só apaga após AUTH_CONFIRMATIONS confirmações espaçadas pelo retry; sucesso zera a conta.
            if (authLoadFailedForKey == pairingKey(pairing)) {
                // Load nunca ok p/ este pareamento: não conta, não salva por cima, não apaga.
                authRejections = 0; lastAuthWallMs = 0L
                listener.log("token refresh rejected; auth load failed, keeping pairing until load succeeds")
                return null
            }
            authRejections++
            lastAuthWallMs = clock.wallSeconds() * 1000
            runCatching {
                if (authStore?.save(authRejections, lastAuthWallMs, pairingKey(pairing)) == false)
                    listener.log("auth spacing save commit failed")
            }
            if (authRejections >= AUTH_CONFIRMATIONS) {
                runCatching { if (authStore?.clear() == false) listener.log("auth spacing clear commit failed") }
                store.delete()
                listener.log("pairing revoked after $authRejections confirmations; pair again to set up")
            } else {
                listener.log("token refresh rejected ($authRejections/$AUTH_CONFIRMATIONS); keeping pairing, retrying")
            }
            return null
        }
        // Falha passageira: segue com o token atual enquanto ele ainda funcionar.
        return if (force) null else pairing
    }
}
