package com.wangzan101.mika.gadget

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.darlisonfarich.gadgetlink.GadgetState
import com.darlisonfarich.gadgetlink.SetupEvent
import com.darlisonfarich.gadgetlink.SetupNetwork
import com.darlisonfarich.gadgetlink.noise.SupervisorState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Ponto único do gadget-link no app (docs/gadget-link.md, passo 3): permissões,
 * estado do pareamento e o que a Diagnostics mostra. O trabalho de rádio fica no
 * [GadgetLinkService]; a lógica de protocolo no módulo :gadgetlink.
 *
 * O diretório de estado tem o MESMO formato do SDK oficial (identity.json,
 * pairing.json, sdk_token), para o próprio SDK poder usá-lo depois.
 */
object GadgetLink {
    enum class Phase(val label: String) {
        OFF("off"),
        STARTING("starting"),
        ADVERTISING("waiting for the Muse app"),
        CONNECTED("phone connected"),
        HELLO("hello received, waiting for client-finished"),
        CONFIRMED("paired (confirmed), waiting for provisioning"),
        PROVISIONING("provisioning"),
        PAIRED("paired and provisioned"),
        ERROR("error"),
    }

    /** Janela de setup, como o SDK (pair.SETUP_WINDOW_S): não deixa o rádio anunciando para sempre. */
    const val SETUP_WINDOW_MS = 10 * 60 * 1000L
    /** Build 61 acceptance: 14 lines did not hold one network drop and its reconnection; 100 hold a long outage. */
    private const val MAX_EVENTS = 100

    private val _phase = MutableStateFlow(Phase.OFF)
    val phase: StateFlow<Phase> = _phase
    @Volatile var lastError: String? = null
        private set
    /** Build 65: repeated lines become one with a count (see [LinkEventLog]). */
    private val events = LinkEventLog(MAX_EVENTS)
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    fun stateDir(context: Context) = File(context.applicationContext.filesDir, "gadgetlink/state")
    /** O estado do link; cada gravação ou remoção regrava a cópia de resgate do pareamento ([PairingRescue.mirror]). */
    fun state(context: Context): GadgetState {
        val app = context.applicationContext
        return GadgetState(stateDir(app)) { PairingRescue.mirror(app) }
    }

    /** Android 12+: anunciar e servir GATT são runtime ("Dispositivos próximos"). SCAN não é usado. */
    fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            emptyArray()
        }

    fun missingPermissions(context: Context): List<String> = requiredPermissions().filter {
        context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
    }

    fun bluetoothOn(context: Context): Boolean =
        context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true

    val running: Boolean get() = _phase.value != Phase.OFF && _phase.value != Phase.ERROR && _phase.value != Phase.PAIRED

    /** Abre o setup. Só chamar depois de conferir permissões e Bluetooth (a UI faz isso no toque). */
    fun open(context: Context) {
        val app = context.applicationContext
        app.startForegroundService(Intent(app, GadgetLinkService::class.java).setAction(GadgetLinkService.ACTION_START))
    }

    fun close(context: Context) {
        val app = context.applicationContext
        app.startService(Intent(app, GadgetLinkService::class.java).setAction(GadgetLinkService.ACTION_STOP))
    }

    // -- Conexão com o Muse (passo 4) ---------------------------------------------------

    private val _link = MutableStateFlow<SupervisorState?>(null)

    /** null = desligada; senão o que o supervisor está fazendo (a última coisa que ele contou). */
    val link: StateFlow<SupervisorState?> = _link
    @Volatile var linkDetail: String = ""
        private set

    val linkRunning: Boolean get() = _link.value != null

    /** Por que a conexão não subiu (ex.: Android sem X25519); some no próximo "Conectar". */
    @Volatile var linkError: String? = null
        private set

    internal fun setLinkError(message: String?) {
        linkError = message
        message?.let { log("LINK ERROR: $it") }
    }

    /** O commands_v2 que o link.register da conexão atual levou ao Muse (o que foi anunciado, não a preferência). */
    data class Announced(val commands: Int, val stubs: Int, val registerBytes: Int)

    private val _announced = MutableStateFlow<Announced?>(null)

    /** null = nada anunciado (serviço parado ou ainda sem conexão). */
    val announced: StateFlow<Announced?> = _announced

    internal fun onAnnounced(announced: Announced?) {
        _announced.value = announced
    }

    // A intenção do usuário sobre o link fica gravada: é ela que manda no retorno depois do boot.
    // Sem gravação nenhuma (build antiga), pareamento salvo conta como ligado — parear foi a adesão;
    // um "Desconectar" explícito grava false e é respeitado até o próximo "Conectar".
    private const val PREFS = "gadget_link"
    private const val KEY_LINK_ENABLED = "link_enabled"

    internal fun linkEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_LINK_ENABLED, true)

    /** An active paired gadget never asks recovery to enable wireless debugging. */
    internal fun ownsPhoneRecovery(context: Context): Boolean =
        linkEnabled(context) && File(stateDir(context), GadgetState.PAIRING_FILE).isFile

    private fun setLinkEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_LINK_ENABLED, enabled).commit()
    }

    /** Liga o celular ao Muse e o mantém registrado. Só depois de conferir as permissões (a UI faz isso no toque). */
    /** Build 85: link ligado E pareado — o desejo que o helper e as camadas de ressurreição leem. */
    internal fun linkWanted(context: Context): Boolean =
        linkEnabled(context.applicationContext) && hasPairing(context.applicationContext)

    /** Build 85: mudanças do desejo do link, para o RestoreWish não ficar velho no helper. */
    private val _linkWanted = MutableStateFlow<Boolean?>(null)
    val linkWantedChanges: StateFlow<Boolean?> = _linkWanted
    internal fun publishLinkWanted(context: Context) { _linkWanted.value = linkWanted(context) }

    fun connect(context: Context) {
        val app = context.applicationContext
        setLinkEnabled(app, true)
        publishLinkWanted(app)
        // Build 85: arma as camadas ANTES de subir o serviço — se ele morrer no caminho, o
        // vigia de 2 min e o job de 15 min já existem para trazer de volta.
        LinkExitDiagnostics.collect(app, "connect")
        ExactAlarmLink.requestIfNeeded(app, userConnect = true)
        LinkWatchdog.arm(app, "connect"); LinkRescueJob.schedule(app, "connect") // connect explícito arma mesmo pré-pareamento (ensure cancela Absent)
        app.startForegroundService(Intent(app, GadgetConnectService::class.java).setAction(GadgetConnectService.ACTION_START))
    }

    fun disconnect(context: Context) {
        val app = context.applicationContext
        setLinkEnabled(app, false)
        publishLinkWanted(app)
        // Disconnect explícito é o único fim das camadas (build 85).
        LinkWatchdog.cancel(app, "user_disconnect")
        LinkRescueJob.cancel(app, "user_disconnect")
        app.startService(Intent(app, GadgetConnectService::class.java).setAction(GadgetConnectService.ACTION_STOP))
    }

    /** A decisão do retorno, pura para testar: só religa se o usuário deixou ligado e há pareamento salvo. */
    fun shouldResumeLink(linkEnabled: Boolean, hasPairing: Boolean): Boolean = linkEnabled && hasPairing

    /**
     * Chamado no boot (e na atualização do próprio app): religa o link sozinho quando o usuário o
     * deixou ligado e existe pareamento salvo. Sem pareamento não há o que religar — parear é manual.
     * O link é internet pura (o serviço não depende de Bluetooth), então não passa pelo portão de
     * permissões do setup; se o sistema recusar o serviço em primeiro plano, o erro aparece na
     * Diagnostics como em qualquer outra subida.
     */
    fun resumeLinkAfterBoot(context: Context, reason: String = "boot") {
        val app = context.applicationContext
        val presence = pairingPresence(app)
        // Build 86: Unknown (ilegível) não é ausência: arma as camadas e tenta subir;
        // o supervisor faz poll e se recupera quando a leitura voltar.
        if (!linkEnabled(app) || presence == LinkWatchdogPlan.PairingPresence.Absent) {
            GadgetBackgroundLog.record(app, "${reason}_resume_skipped", if (presence != LinkWatchdogPlan.PairingPresence.Absent) "link_off" else "no_pairing")
            return
        }
        if (presence == LinkWatchdogPlan.PairingPresence.Unknown)
            GadgetBackgroundLog.record(app, "${reason}_resume", "pairing_unknown", critical = true)
        LinkExitDiagnostics.collect(app, reason)
        ExactAlarmLink.requestIfNeeded(app, userConnect = false)
        LinkLayers.ensure(app, reason)
        log("LINK resume after $reason")
        GadgetBackgroundLog.record(app, "${reason}_resume")
        // A refusal of the foreground start (Android 14+ checks the service type's prerequisites) must leave a trace
        // that survives the process: nobody is looking at the screen when this runs.
        // Resume automático usa ação distinta sem force (connect do usuário força);
        // e não re-liga linkEnabled por cima de um disconnect concorrente.
        runCatching {
            app.startForegroundService(Intent(app, GadgetConnectService::class.java)
                .setAction(GadgetConnectService.ACTION_RESUME))
        }.onFailure {
            GadgetBackgroundLog.record(app, "${reason}_resume_failed", "${it.javaClass.simpleName}:${it.message?.take(80)}", critical = true)
            log("LINK resume failed: ${it.javaClass.simpleName}")
        }
    }

    internal fun hasPairing(context: Context): Boolean =
        pairingPresence(context) == LinkWatchdogPlan.PairingPresence.Paired

    /** Build 86 tri-state: exceção de leitura = Unknown, nunca Absent. */
    internal fun pairingPresence(context: Context): LinkWatchdogPlan.PairingPresence =
        runCatching {
            if (state(context.applicationContext).pairing() != null) LinkWatchdogPlan.PairingPresence.Paired
            else LinkWatchdogPlan.PairingPresence.Absent
        }.getOrDefault(LinkWatchdogPlan.PairingPresence.Unknown)

    internal fun onLinkState(state: SupervisorState, detail: String) {
        _link.value = if (state == SupervisorState.STOPPED) null else state
        if (state == SupervisorState.STOPPED) _announced.value = null
        linkDetail = if (state == SupervisorState.STOPPED) "" else detail
        log("LINK ${state.name}${if (detail.isEmpty()) "" else " $detail"}")
    }

    /** Texto da Diagnostics e da notificação; nunca leva token nem dado da conta. */
    /**
     * As três linhas de estado da Diagnostics (build 58). `link` é o estado real da conexão com o Muse; antes era a fase
     * do pareamento por Bluetooth, que fica "off" o tempo todo depois de pareado e fazia um link de pé parecer caído.
     * A fase do Bluetooth tem linha própria (`link ble setup`); `link to Muse` continua igual para quem já lê essa linha.
     */
    internal fun stateLines(
        phase: Phase, phaseError: String?, link: SupervisorState?, detail: String, linkError: String?,
    ): List<Pair<String, String>> {
        val real = linkLabel(link, detail) + (linkError?.let { " — error: $it" } ?: "")
        val ble = (if (phase == Phase.OFF) "idle (only used to pair)" else phase.label) +
            (phaseError?.let { " — last error: $it" } ?: "")
        return listOf("link" to real, "link to Muse" to real, "link ble setup" to ble)
    }

    fun linkLabel(state: SupervisorState?, detail: String): String = when (state) {
        null, SupervisorState.STOPPED -> "off"
        SupervisorState.IDLE -> "starting"
        SupervisorState.NOT_PAIRED -> "not paired yet (pair first)"
        SupervisorState.INVALID_PAIRING -> "saved pairing is unusable: $detail"
        SupervisorState.REFRESHING_TOKEN -> "refreshing the device token"
        SupervisorState.FETCHING_VMS -> "looking up your Muse"
        SupervisorState.NO_VM -> "no usable Muse on the account, retrying in $detail"
        SupervisorState.CONNECTING -> "connecting to $detail"
        SupervisorState.REGISTERED -> "registered with the Muse"
        SupervisorState.WAITING_TO_RECONNECT -> "reconnecting in $detail"
    }

    // -- Estado e eventos ---------------------------------------------------------------

    internal fun setPhase(phase: Phase, note: String? = null) {
        _phase.value = phase
        if (phase == Phase.ERROR) lastError = note
        if (phase == Phase.STARTING) lastError = null
        note?.let { log("${phase.name}: $it") }
    }

    @Synchronized
    internal fun log(text: String) {
        events.add(clock.format(Date()), text)
    }

    /** Evento do protocolo: anda a fase e entra no registro (sem segredos — o controller não manda nenhum). */
    internal fun onSetupEvent(event: SetupEvent, detail: String) {
        log(if (detail.isEmpty()) event.name else "${event.name} $detail")
        when (event) {
            SetupEvent.HELLO_OK -> _phase.value = Phase.HELLO
            SetupEvent.CONFIRMED -> _phase.value = Phase.CONFIRMED
            SetupEvent.PROVISION_STARTED -> _phase.value = Phase.PROVISIONING
            SetupEvent.PROVISIONED -> {
                _phase.value = Phase.PAIRED
                lastError = null // erro de tentativa anterior não gruda num pareamento que deu certo
            }
            SetupEvent.DECRYPT_FAILED, SetupEvent.CONFIRM_REJECTED, SetupEvent.HELLO_REJECTED,
            SetupEvent.PROVISION_FAILED, SetupEvent.PROVISION_OFFLINE,
            -> lastError = "${event.name} $detail".trim()
            SetupEvent.DISCONNECTED -> if (_phase.value != Phase.PAIRED && _phase.value != Phase.OFF) _phase.value = Phase.ADVERTISING
            else -> Unit
        }
    }

    internal fun onClientConnected() {
        if (_phase.value == Phase.ADVERTISING) _phase.value = Phase.CONNECTED
    }

    /**
     * As linhas da seção "Gadget link (spike)" da Diagnostics. Nada de token de conta:
     * do token do SDK só o prefixo que o próprio site mostra.
     */
    fun diagnosticsLines(context: Context): List<Pair<String, String>> {
        val lines = mutableListOf<Pair<String, String>>()
        val state = state(context)
        lines += stateLines(_phase.value, lastError, _link.value, linkDetail, linkError)
        runCatching { state.loadJson(GadgetState.IDENTITY_FILE) }.getOrNull()
            ?.let { (it["mac"] as? JsonPrimitive)?.content }
            ?.takeIf { com.darlisonfarich.gadgetlink.Identity.isValidMac(it) }
            ?.let { com.darlisonfarich.gadgetlink.Identity(it) }
            ?.let { lines += "link identity" to "${it.bleName} / ${it.nodeId}" }
            ?: run { lines += "link identity" to "not created yet (created on first open)" }
        lines += "link sdk token" to runCatching { GadgetState.sdkTokenHint(state.sdkToken()) }.getOrElse { "invalid — paste it again" }
        val pairing = runCatching { state.pairing() }.getOrNull()
        lines += "link saved pairing" to if (pairing == null) "none" else {
            val saved = (pairing["access_token_saved_at"] as? JsonPrimitive)?.let { runCatching { it.long }.getOrNull() }
            val host = (pairing["api_url_v2"] as? JsonPrimitive)?.content?.removePrefix("https://")?.ifEmpty { null } ?: "api.muse.ai"
            "yes (saved ${saved?.let { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(it * 1000)) } ?: "?"}, $host)"
        }
        // Build 65: what each rescue copy did last, on a fixed line the event log can never push out.
        lines += "link rescue" to PairingRescue.diagnosticsLine { SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(it)) }
        val missing = missingPermissions(context)
        lines += "link permissions" to if (missing.isEmpty()) "ok" else "missing ${missing.joinToString { it.substringAfterLast('.') }}"
        lines += "link bluetooth" to if (bluetoothOn(context)) "on" else "off"
        // Os interruptores do link, separados dos do MCP: é esta linha que mostra de qual sistema é uma negação.
        lines += "link phone control" to ((if (GadgetPhoneAccess.controlEnabled(context)) "on" else "off") +
            " · link phone writes: " + (if (GadgetPhoneAccess.writesEnabled(context)) "on" else "off"))
        // Build 70: a rota do phone.now_playing (sessões de mídia do ajudante), só o estado — nunca
        // pacote, título ou artista na Diagnostics.
        lines += "link now playing" to GadgetNowPlaying.helperRouteLine(
            runCatching { com.wangzan101.mika.cap.phone.PhoneServices.of(context).hub.shell.value != null }.getOrDefault(false),
        )
        AdapterName.pendingRestore(context)?.let { lines += "link bt name" to "renamed for setup (will restore \"$it\")" }
        events.lines().forEach { lines += "link event" to it }
        return lines
    }

    /**
     * The link log as plain text for the "copy" button: app version and commit, the phone helper's state
     * (fixed vocabulary: status, launch stage, refusal, exception class only) and every diagnostics line.
     * Same privacy rules as [diagnosticsLines]: no account token, no addresses, no error text.
     */
    fun copyableLog(context: Context): String {
        val phone = com.wangzan101.mika.cap.phone.PhoneServices.of(context)
        val manager = phone.shellManager
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val bootedAt = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()
        val helper = listOf(
            "phone booted" to stamp.format(Date(bootedAt)),
            "usb debugging now" to runCatching {
                if (com.wangzan101.mika.cap.phone.setup.DeveloperSettings.usbDebugging(context.contentResolver)) "on" else "off"
            }.getOrDefault("unknown"),
            // Read from the settings, so the warning is there BEFORE the helper needs to rise (an update can reset them).
            "debugging warning" to com.wangzan101.mika.core.shell.DebuggingWarning.line(
                com.wangzan101.mika.core.shell.DebuggingWarning.state(
                    runCatching { com.wangzan101.mika.cap.phone.setup.DeveloperSettings.usbDebugging(context.contentResolver) }.getOrNull(),
                    runCatching { com.wangzan101.mika.cap.phone.setup.DeveloperSettings.developerOptions(context.contentResolver) }.getOrNull(),
                ),
            ),
            "wireless debugging now" to runCatching {
                if (com.wangzan101.mika.cap.phone.setup.DeveloperSettings.wirelessDebugging(context.contentResolver)) "on" else "off"
            }.getOrDefault("unknown"),
            "helper" to if (phone.hub.shell.value != null) "running" else "not running",
            "helper status" to manager.engine.status.value.toString(),
            "helper launch stage" to (manager.lastHelperLaunchStage ?: "none"),
            "helper handoff rejection" to com.wangzan101.mika.core.shell.HandoffStatus.describe(
                phone.hub.rejectionState(), android.os.SystemClock.elapsedRealtime(), phone.hub.shell.value != null,
            ),
            "helper session epoch" to phone.hub.epoch.toString(),
            "shell_internal_system_window" to com.wangzan101.mika.cap.phone.setup.ShellPermissionProbe.read(context.packageManager),
            "helper last error" to (manager.engine.lastError?.substringBefore(':')?.substringBefore('(') ?: "none"),
            "wireless debugging after launch" to (manager.wirelessAutoOn.lastOff.value?.name ?: "none"),
        ) + phone.hub.lifecycleLines { stamp.format(Date(it)) } + backgroundLines(context)
        return logText(
            "Manus ${com.wangzan101.mika.BuildConfig.VERSION_NAME} (${com.wangzan101.mika.BuildConfig.VERSION_CODE}, " +
                "${com.wangzan101.mika.BuildConfig.GIT_HASH})",
            helper + diagnosticsLines(context),
        )
    }

    /**
     * What decides whether the link outlives Mika's screen: the user-side switches (battery, notifications) and the
     * persisted lifecycle (boot resumes, sticky restarts, swipes from recents, refused foreground starts).
     */
    internal fun backgroundLines(context: Context): List<Pair<String, String>> {
        val lines = mutableListOf<Pair<String, String>>()
        lines += "background battery unrestricted" to GadgetBackgroundState.batteryUnrestricted(context)
        lines += "background notifications" to GadgetBackgroundState.notificationsAllowed(context)
        lines += "background link intent" to (if (linkEnabled(context)) "on" else "off")
        GadgetBackgroundLog.lines(context).forEach { lines += "background event" to it }
        return lines
    }

    /** Pure formatting of [copyableLog]: a header line, then one "key: value" line each. */
    internal fun logText(header: String, lines: List<Pair<String, String>>): String =
        (listOf(header) + lines.map { (k, v) -> "$k: $v" }).joinToString("\n")
}

/** Rede do aparelho para o setup: o celular já está online, então só informa a "rede atual". */
class AndroidSetupNetwork(private val context: Context) : SetupNetwork {
    override fun isOnline(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /**
     * O SSID de verdade exige permissão de localização; o device ignora os campos de
     * Wi-Fi do provision_v2 de qualquer jeito, então mostra um nome fixo.
     */
    override fun currentConnectionEntry(): JsonObject = buildJsonObject {
        put("ssid", "Rede atual (Manus)")
        put("rssi", -40)
        put("secure", true)
    }
}

/**
 * O Android só anuncia o nome do adaptador. Durante o setup o nome vira
 * MuseGadgetXXXXXX (como o SDK faz com o Alias do BlueZ) e depois volta. O nome
 * original fica gravado antes da troca, para voltar mesmo se o app morrer no meio
 * (ver [restoreIfStale], chamado ao abrir o setup e ao fechar o serviço).
 */
@SuppressLint("MissingPermission")
object AdapterName {
    private const val PREFS = "gadget_link"
    private const val KEY_ORIGINAL = "original_bt_name"
    private const val KEY_SETUP = "setup_bt_name"

    fun pendingRestore(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ORIGINAL, null)

    /** Troca o nome e espera ele valer (até ~3 s). Falso se não deu; o setup segue sem nome no anúncio. */
    fun apply(context: Context, setupName: String): Boolean {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return false
        val current = runCatching { adapter.name }.getOrNull() ?: return false
        if (current == setupName) return true
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_ORIGINAL, null) == null) {
            prefs.edit().putString(KEY_ORIGINAL, current).putString(KEY_SETUP, setupName).commit()
        }
        if (runCatching { adapter.setName(setupName) }.getOrDefault(false) != true) return false
        repeat(30) {
            if (runCatching { adapter.name }.getOrNull() == setupName) return true
            Thread.sleep(100)
        }
        return false
    }

    /** Devolve o nome original, se ele foi trocado por nós e ainda não voltou. */
    fun restoreIfStale(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val original = prefs.getString(KEY_ORIGINAL, null) ?: return
        val setupName = prefs.getString(KEY_SETUP, null)
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        val current = runCatching { adapter.name }.getOrNull() ?: return // sem permissão: tenta na próxima
        // Só devolve se o nome ainda é o nosso; se o usuário trocou por conta própria, respeita.
        if (current == setupName) {
            if (runCatching { adapter.setName(original) }.getOrDefault(false) != true) return
        }
        prefs.edit().remove(KEY_ORIGINAL).remove(KEY_SETUP).commit()
    }
}
