package com.wangzan101.mika.gadget

import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import com.wangzan101.mika.core.shell.BackgroundSurvival
import com.darlisonfarich.gadgetlink.Vm
import com.darlisonfarich.gadgetlink.noise.AttachOnRegisterLauncher
import com.darlisonfarich.gadgetlink.noise.LinkOutcome
import com.darlisonfarich.gadgetlink.noise.PairingRecord
import com.darlisonfarich.gadgetlink.noise.SessionLauncher
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.PhoneServices
import com.wangzan101.mika.mcp.GadgetPhoneLease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import com.darlisonfarich.gadgetlink.GadgetState
import com.darlisonfarich.gadgetlink.commands.CommandCatalog
import com.darlisonfarich.gadgetlink.commands.CommandDispatcher
import com.darlisonfarich.gadgetlink.noise.DeviceDescription
import com.darlisonfarich.gadgetlink.noise.GadgetPairingStore
import com.darlisonfarich.gadgetlink.noise.LinkClock
import com.darlisonfarich.gadgetlink.noise.LinkScheduler
import com.darlisonfarich.gadgetlink.noise.LinkSupervisor
import com.darlisonfarich.gadgetlink.noise.LinkWake
import com.darlisonfarich.gadgetlink.noise.OkHttpLinkLauncher
import com.darlisonfarich.gadgetlink.noise.RealMuseApi
import com.darlisonfarich.gadgetlink.noise.SupervisorListener
import com.darlisonfarich.gadgetlink.noise.SupervisorState
import com.darlisonfarich.gadgetlink.noise.X25519
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.R
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Serviço em primeiro plano que mantém o celular registrado no Muse (passo 4 do gadget-link) depois do
 * pareamento: renova o token, busca a VM, abre o WebSocket Noise e se registra como homehub anunciando o
 * catálogo do Gadget Link ([GadgetLinkCommands]: linktest.* e, só na medição, os stubs phone.*); os
 * link.invoke vão para o [CommandDispatcher], que vive o serviço inteiro (a deduplicação atravessa as
 * reconexões) e a cada conexão recebe o catálogo que aquele link.register anunciou.
 * Só roda enquanto o usuário deixa ligado ("Conectar ao Muse" na Diagnostics); toda a lógica de decisão
 * está no [LinkSupervisor] (testado na JVM), aqui só mora a cola com o Android.
 */
class GadgetConnectService : Service() {
    companion object {
        const val ACTION_START = "com.wangzan101.mika.gadget.CONNECT_START"
        const val ACTION_STOP = "com.wangzan101.mika.gadget.CONNECT_STOP"
        /** The one-shot restart left by [onTaskRemoved]: unlike ACTION_START it still checks that the user wants the link. */
        const val ACTION_RESTART = "com.wangzan101.mika.gadget.CONNECT_RESTART"
        private const val CHANNEL = "gadget_link"
        private const val NOTIFICATION_ID = 0x6d76
        private const val RESTART_INSURANCE_MS = 5_000L

        /** O serviço de pé neste processo, para o alarme do vigia (null = nenhum, ou o processo acabou de nascer). */
        @Volatile private var live: GadgetConnectService? = null

        /** O alarme do vigia do link (build 61, ver [LinkWatchdogPlan]). */
        /** Build 86: vivo de verdade = instância presente, não destruída e já iniciada. */
        internal fun isLive(): Boolean = live?.let { !it.destroyed && it.started } ?: false

        internal fun onWatchdog(context: Context) {
            val app = context.applicationContext
            val service = live
            GadgetBackgroundLog.record(app, "watchdog_fire", "live=${isLive()} state=${service?.lastState}")
            GadgetBackgroundLog.heartbeat(app, "watchdog state=${service?.lastState}")
            when (LinkWatchdogPlan.onFire(isLive(), GadgetLink.linkEnabled(app), GadgetLink.pairingPresence(app))) {
                LinkWatchdogPlan.Fire.NUDGE -> service?.watchdogTick()
                // Sem serviço vivo (morto ou zumbi started/destroyed): religa; resume mata o zumbi
                // porque onStartCommand com started=true mas supervisor morto reinicia (ver abaixo).
                LinkWatchdogPlan.Fire.RESUME -> {
                    if (service != null && !service.destroyed) service.restartLink()
                    else GadgetLink.resumeLinkAfterBoot(app, "watchdog")
                    LinkWatchdog.arm(app, "watchdog_resume")
                    LinkRescueJob.schedule(app, "watchdog_resume")
                }
                LinkWatchdogPlan.Fire.END -> {
                    LinkWatchdog.cancel(app, "watchdog_end"); LinkRescueJob.cancel(app, "watchdog_end")
                }
            }
        }

        /**
         * Build 65: a cópia de resgate do ajudante acabou de trazer o pareamento de volta (ver PairingRescue.onHelperUp). O link
         * de pé ainda fala com a identidade nova e sem pareamento: religa com a trazida. Sem serviço, o link sobe como depois de
         * um boot (link ligado, pareamento salvo). Na thread principal.
         */
        internal fun restartAfterRescue(context: Context) {
            val service = live
            if (service != null) service.restartLink() else GadgetLink.resumeLinkAfterBoot(context.applicationContext, "helper_rescue")
        }
    }

    private fun restartLink() {
        if (destroyed) return
        started = true
        GadgetLink.log("link: restarting with the rescued pairing")
        stopControl(lease)
        supervisor?.stop()
        supervisor = null
        executor?.let { exec -> runCatching { exec.schedule({ exec.shutdownNow() }, 3, TimeUnit.SECONDS) } }
        executor = null
        dispatcher?.close()
        dispatcher = null
        begin()
    }

    private var executor: ScheduledExecutorService? = null
    private var supervisor: LinkSupervisor? = null
    private var dispatcher: CommandDispatcher? = null
    private val controlScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var controlJob: Job? = null
    private var lease: GadgetPhoneLease? = null
    private val phoneHost get() = (applicationContext as MikaApp).mcp.directHost
    private var started = false
    @Volatile private var destroyed = false
    /** Build 61: the link holds the CPU while it is up or coming back (see `LinkWake`), so its timers run with the screen off. */
    private var cpuHold: LinkCpuHold? = null
    @Volatile private var lastState: SupervisorState? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        cpuHold = LinkCpuHold(this) { GadgetLink.log(it) }
        live = this
    }

    /**
     * The watchdog's pass with the service up: the CPU hold renewed, and a reconnect wait the sleep stalled run now
     * (`LinkSupervisor.nudge`). With nothing to keep alive (not paired, link stopped) the watchdog simply ends here.
     */
    private fun watchdogTick() {
        // Build 86: estado terminal NÃO cancela vigia/job (pareamento pode voltar/resgate);
        // só disconnect explícito ou link-off/sem-pareamento no disparo encerra.
        LinkWatchdog.arm(applicationContext, "tick")
        LinkRescueJob.schedule(applicationContext, "tick")
        GadgetBackgroundLog.heartbeat(applicationContext, "tick state=$lastState")
        if (destroyed) { GadgetLink.resumeLinkAfterBoot(applicationContext, "watchdog"); return }
        // Build 86: nudge sempre (gate needsCpu barraria estados mortos); CPU só quando precisa.
        if (LinkWake.needsCpu(lastState)) cpuHold?.hold()
        if (supervisor == null) { restartLink(); return }
        supervisor?.nudge { late -> GadgetBackgroundLog.record(this, "watchdog_nudge", "late_s=${late / 1000}") }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Null intent = the system restarted this sticky service after killing the process (low memory, OEM cleanup).
        // The user's choice still rules: a link turned off, or never paired, is not resurrected by a restart.
        val systemRestart = intent == null
        val decision = BackgroundSurvival.onStart(
            stopRequested = intent?.action == ACTION_STOP,
            explicitStart = intent?.action == ACTION_START,
            linkEnabled = GadgetLink.linkEnabled(this),
            hasPairing = GadgetLink.pairingPresence(this) != LinkWatchdogPlan.PairingPresence.Absent,
        )
        if (decision == BackgroundSurvival.StartDecision.Stop) {
            if (intent?.action == ACTION_STOP) GadgetBackgroundLog.record(this, "user_disconnect")
            else GadgetBackgroundLog.record(this, "restart_dropped", "link_off_or_unpaired")
            destroyed = true
            stopControl(lease)
            // A start made with startForegroundService (the restart insurance) must still promise its notification
            // before leaving, or the system raises an error for a service that never entered the foreground.
            if (intent?.action == ACTION_RESTART) runCatching { startForegroundCompat("Muse: parando…") }
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }
        if (systemRestart) GadgetBackgroundLog.record(this, "sticky_restart")
        val foreground = runCatching { startForegroundCompat("Conectando ao Muse…") }
        if (foreground.isFailure) {
            val reason = foreground.exceptionOrNull()?.javaClass?.simpleName
            GadgetLink.setLinkError("foreground refused: $reason")
            GadgetBackgroundLog.record(this, "foreground_refused", "$reason:${foreground.exceptionOrNull()?.message?.take(80)}", critical = true)
            // Build 85: camadas ficam armadas — vigia/job tentam de novo; recusar FGS não é disconnect.
            LinkWatchdog.arm(applicationContext)
            LinkRescueJob.schedule(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }
        LinkWatchdog.arm(applicationContext)
        LinkRescueJob.schedule(applicationContext)
        if (!started || supervisor == null) {
            // Build 86: started=true com supervisor morto é zumbi — RESUME reinicia de verdade.
            started = true
            begin()
        }
        // The link has to outlive Mika's screen and the recents list: if the system kills the process, it is brought
        // back (and the decision above re-checks that the user still wants it).
        return START_STICKY
    }

    /**
     * Type specialUse, not connectedDevice: the link is plain internet, and from Android 14 a connectedDevice
     * foreground service refuses to start unless a Bluetooth/Wi-Fi/NFC permission is held at that moment, which a boot
     * resume cannot ask for. specialUse is allowed from BOOT_COMPLETED (Android 15 lists dataSync, camera,
     * mediaPlayback, phoneCall, mediaProjection and microphone as blocked there) and McpService already runs as such.
     */
    private fun startForegroundCompat(text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification(text))
        }
    }

    /**
     * The user swiped Mika away from the recents list. Stock Android keeps a foreground service running; some
     * skins (HyperOS) kill the process anyway. This only leaves the trace and, when exact alarms are allowed, a
     * one-shot restart in a few seconds: best effort, a force-stop cancels alarms and nothing here can undo that.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        GadgetBackgroundLog.record(this, "task_removed")
        if (!destroyed && GadgetLink.linkEnabled(this) && GadgetLink.hasPairing(this)) scheduleRestartInsurance()
        super.onTaskRemoved(rootIntent)
    }

    private fun scheduleRestartInsurance() {
        runCatching {
            val alarms = getSystemService(AlarmManager::class.java)
            val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()
            val restart = PendingIntent.getForegroundService(
                this, 0, Intent(this, GadgetConnectService::class.java).setAction(ACTION_RESTART),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            // Build 85: sem permissão de alarme exato, cai para o inexato em vez de desistir.
            if (exact) alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + RESTART_INSURANCE_MS, restart)
            else alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + RESTART_INSURANCE_MS, restart)
            GadgetBackgroundLog.record(this, "restart_insurance_set", if (exact) "exact" else "inexact")
        }.onFailure { GadgetBackgroundLog.record(this, "restart_insurance_failed", it.javaClass.simpleName) }
    }

    private fun begin() {
        GadgetLink.setLinkError(null)
        // O X25519 do provedor devia existir a partir do Android 13+; se não existir mesmo em Android
        // mais novo, a causa é outra — por isso o diagnóstico (2026-11-12, Claude) mostra a exceção real
        // em vez de presumir "versão antiga" sem checar.
        val x25519Problem = X25519.unavailableReason()
        if (x25519Problem != null) {
            GadgetLink.setLinkError("X25519 unavailable: $x25519Problem")
            started = false // saída precoce não deixa started=true zumbi (build 86)
            stopSelf()
            return
        }
        // Reinstalação: a cópia de resgate tem de voltar ANTES de uma identidade nova ser sorteada aqui, senão o Muse
        // veria outro gadget e a cópia nunca mais seria usada. Espera limitada, fora da thread principal.
        if (PairingRescue.pending(this)) {
            PairingRescue.restoreThen(this) { if (!destroyed) begin() }
            return
        }
        val state = GadgetLink.state(this)
        val identity = try {
            state.loadOrCreateIdentity()
        } catch (e: IOException) {
            GadgetLink.setLinkError("identity unreadable (${e.javaClass.simpleName})")
            started = false
            stopSelf()
            return
        }
        val sdkToken = runCatching { state.sdkToken() }.getOrNull()
        val exec = Executors.newSingleThreadScheduledExecutor { Thread(it, "gadget-link-net") }.also { executor = it }
        val scheduler = object : LinkScheduler {
            override fun schedule(delayMs: Long, task: () -> Unit) {
                // Depois do shutdown o agendamento é recusado; nesse ponto já não há o que fazer.
                runCatching {
                    exec.schedule({
                        runCatching(task).onFailure { GadgetLink.log("link: step failed (${it.javaClass.simpleName})") }
                    }, delayMs, TimeUnit.MILLISECONDS)
                }.onFailure {
                    // Build 86: executor morto não engole o heartbeat em silêncio.
                    GadgetBackgroundLog.record(applicationContext, "executor_rejected", it.javaClass.simpleName, critical = true)
                    GadgetBackgroundLog.heartbeat(applicationContext, "executor_dead")
                    LinkWatchdog.arm(applicationContext, "executor_dead")
                    LinkRescueJob.schedule(applicationContext, "executor_dead")
                }
            }
        }
        val clock = object : LinkClock {
            override fun nowMs(): Long = SystemClock.elapsedRealtime()
            override fun wallSeconds(): Long = System.currentTimeMillis() / 1000
        }
        val commands = GadgetLinkCommands.dispatcher(this, CommandCatalog(emptyList())).also { dispatcher = it }
        val displayName = "${Build.MODEL} (Manus)"
        val client = OkHttpClient()
        val launcher = object : SessionLauncher {
            override fun launch(vm: Vm, pairing: PairingRecord, events: SessionLauncher.Events): SessionLauncher.Handle {
                val account = (state.pairing()?.get("username") as? JsonPrimitive)?.content.orEmpty()
                val registration = GadgetPhoneLease(identity.deviceId, pairing.noiseHost, account, vm.vmId.ifBlank { vm.vmUrl })
                val catalog = GadgetLinkCommands.catalog(this@GadgetConnectService, registration)
                commands.catalog = catalog
                val bytes = CommandCatalog.registerBytes(catalog, identity.nodeId, displayName, BuildConfig.VERSION_NAME)
                GadgetLink.onAnnounced(GadgetLink.Announced(catalog.announced.size, catalog.announcedStubs, bytes))
                GadgetLink.log("link: commands_v2 ${catalog.announced.size} commands (${catalog.announcedStubs} stubs), link.register $bytes bytes")
                val device = DeviceDescription(identity.nodeId, displayName, BuildConfig.VERSION_NAME, catalog.commandsV2())
                // Build 78: a delegação Mika -> Shaun sobe por ESTA sessão registrada (openRequest
                // /chat/stream); o hub recebe o handle no registro e perde na queda (desfecho honesto).
                // O AttachOnRegisterLauncher guarda o handle nullable: noiseHost salvo inválido faz o
                // OkHttpLinkLauncher entregar CLOSED síncrono, antes de launch() retornar — ler o
                // handle de um lateinit nesse ponto derrubava o processo (bug do juiz, build 78).
                return AttachOnRegisterLauncher(
                    delegate = OkHttpLinkLauncher(client, { device }, clock, log = { GadgetLink.log("link: $it") }, invokes = commands),
                    onAttach = { DelegationHub.attach(it, identity.nodeId) },
                    onDetach = { DelegationHub.detach(it) },
                ).launch(vm, pairing, object : SessionLauncher.Events {
                    override fun onRegistered() {
                        startControl(registration)
                        events.onRegistered()
                    }

                    override fun onEnded(outcome: LinkOutcome, lastedMs: Long) {
                        stopControl(registration)
                        events.onEnded(outcome, lastedMs)
                    }
                })
            }
        }
        val sup = LinkSupervisor(
            deviceId = identity.nodeId,
            sdkToken = sdkToken,
            sdkTokenHint = GadgetState.sdkTokenHint(sdkToken),
            store = GadgetPairingStore(state),
            api = RealMuseApi(),
            launcher = launcher,
            scheduler = scheduler,
            clock = clock,
            authStore = object : com.darlisonfarich.gadgetlink.noise.AuthRejectionStore {
                private val prefs get() = applicationContext.getSharedPreferences("gadget_link_auth", Context.MODE_PRIVATE)
                override fun load(): Pair<Int, Long> = prefs.getInt("count", 0) to prefs.getLong("last_wall_ms", 0L)
                override fun save(count: Int, lastWallMs: Long) {
                    prefs.edit().putInt("count", count).putLong("last_wall_ms", lastWallMs).commit()
                }
                override fun clear() { prefs.edit().clear().commit() }
            },
            listener = object : SupervisorListener {
                override fun onState(state: SupervisorState, detail: String) {
                    lastState = state
                    // Build 85: estado terminal (sem pareamento/inválido) encerra as camadas;
                    // qualquer outro estado as mantém armadas.
                    if (state == SupervisorState.NOT_PAIRED || state == SupervisorState.INVALID_PAIRING) {
                        // Build 86: terminal não cancela as camadas; só publica o desejo.
                        GadgetLink.publishLinkWanted(applicationContext)
                        LinkWatchdog.arm(applicationContext, "terminal_state")
                        LinkRescueJob.schedule(applicationContext, "terminal_state")
                    }
                    GadgetBackgroundLog.heartbeat(applicationContext, "state=$state")
                    // First the CPU: a session that just dropped with the screen off must not lose the CPU before
                    // its reconnect is even scheduled.
                    if (!destroyed && LinkWake.needsCpu(state)) cpuHold?.hold() else cpuHold?.release()
                    GadgetLink.onLinkState(state, detail)
                    updateNotification(GadgetLink.linkLabel(state, detail))
                }

                override fun log(line: String) = GadgetLink.log("link: $line")
            },
        )
        supervisor = sup
        sup.start()
        // onDestroy pode ter chegado antes do supervisor existir: quem o criou o para.
        if (destroyed) sup.stop()
    }

    @Synchronized private fun startControl(registration: GadgetPhoneLease) {
        if (destroyed || lease === registration) return
        stopControl(lease)
        lease = registration
        registration.connected = true
        controlJob = controlScope.launch {
            val phone = PhoneServices.of(this@GadgetConnectService)
            var lastStatus: String? = null
            var lastHelper: String? = null
            var lastAskAt: Long? = null
            var lastWarmWord: String? = null
            // One "warm-up asked" line per helper-down stretch: the event log keeps only the last few lines, and an ask
            // every 30 s (the local adb port is watched for as long as the helper is down) would push everything else out.
            var warmAskLogged = false
            var lastOff: com.wangzan101.mika.core.shell.AutoOffOutcome? = phone.shellManager.wirelessAutoOn.lastOff.value
            try {
                while (isActive) {
                    val ready = try {
                        phoneHost.maintainGadget(registration)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { false }
                    // The helper is an optional accelerator: the session is built without it, so a missing helper
                    // is never the reason the session is not ready. It is only noted on its own log line.
                    if (phone.hub.shell.value == null) {
                        // Proactive wake-up: only when the phone already lets the helper in (debugging reachable on a Wi-Fi
                        // that is already connected). Otherwise dormant, without insisting and without touching Wi-Fi or any
                        // radio; the accessibility channel carries everything meanwhile. The watchdog keeps its own backoff.
                        val sinceAsk = lastAskAt?.let { android.os.SystemClock.elapsedRealtime() - it }
                        val warm = phone.shellManager.engine.warm(sinceAsk)
                        if (warm is com.wangzan101.mika.core.shell.HelperWarmup.Decision.Ask) {
                            lastAskAt = android.os.SystemClock.elapsedRealtime()
                            if (!warmAskLogged) GadgetLink.log("link: helper warm-up asked")
                            warmAskLogged = true
                        }
                        val warmWord = (warm as? com.wangzan101.mika.core.shell.HelperWarmup.Decision.Dormant)?.reason
                        if (warmWord != lastWarmWord && warmWord != null) GadgetLink.log("link: helper dormant $warmWord")
                        lastWarmWord = warmWord
                        val helper = GadgetHelperDiagnosis.helperStatus(
                            phone.shellManager.engine.status.value, phone.hub.lastHandoffRejection,
                            developerOptions = runCatching {
                                com.wangzan101.mika.cap.phone.setup.DeveloperSettings.developerOptions(contentResolver)
                            }.getOrDefault(true),
                        )
                        if (helper != lastHelper) GadgetLink.log("link: helper (optional) $helper")
                        lastHelper = helper
                    } else {
                        lastHelper = null
                        warmAskLogged = false
                    }
                    val status = when {
                        ready -> "ready"
                        !GadgetPhoneAccess.controlEnabled(applicationContext) -> "remote_access_disabled"
                        com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility.instance.value == null -> "accessibility_off"
                        else -> "awaiting_slot"
                    }
                    val off = phone.shellManager.wirelessAutoOn.lastOff.value
                    if (off != lastOff && off != null) GadgetLink.log("link: wireless debugging after helper launch: ${off.name}")
                    lastOff = off
                    if (status != lastStatus) GadgetLink.log("link: phone session $status")
                    lastStatus = status
                    delay(if (ready) 5_000L else 1_000L)
                }
            } finally {
                withContext(NonCancellable) { phoneHost.releaseGadget(registration) }
            }
        }
    }

    @Synchronized private fun stopControl(registration: GadgetPhoneLease?) {
        if (registration == null || lease !== registration) return
        registration.connected = false
        controlJob?.cancel()
        controlJob = null
        lease = null
    }

    override fun onDestroy() {
        GadgetBackgroundLog.record(this, "service_destroyed", critical = true)
        // Build 86: morte limpa não cancela o resgate — vigia/job trazem de volta.
        val actions = LinkWatchdogPlan.onServiceDeath(GadgetLink.linkEnabled(this), GadgetLink.pairingPresence(this))
        if (LinkWatchdogPlan.LayerAction.KEEP in actions) {
            LinkWatchdog.arm(applicationContext, "service_death")
            LinkRescueJob.schedule(applicationContext, "service_death")
        }
        destroyed = true
        cpuHold?.close()
        if (live === this) live = null
        stopControl(lease)
        controlScope.cancel()
        supervisor?.stop()
        // O stop() devolve o desfecho pelo agendador; dá um instante para ele rodar antes de fechar a thread.
        executor?.let { exec -> runCatching { exec.schedule({ exec.shutdownNow() }, 3, TimeUnit.SECONDS) } }
        dispatcher?.close()
        GadgetLink.onLinkState(SupervisorState.STOPPED, "")
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Pareamento Muse Gadget", NotificationManager.IMPORTANCE_LOW))
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Conexão com o Muse")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(label: String) {
        if (destroyed) return
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification("Muse: $label")) }
    }
}

internal object GadgetHelperDiagnosis {
    /** Diagnostics label for a missing helper; fixed vocabulary, no addresses or error text. */
    fun helperStatus(
        status: com.wangzan101.mika.core.shell.BuiltinShellStatus, rejection: String?, developerOptions: Boolean = true,
    ): String = when {
        rejection == "StaleApk" && status == com.wangzan101.mika.core.shell.BuiltinShellStatus.Connecting -> "helper_upgrading"
        !developerOptions -> "helper_needs_developer_options"
        status is com.wangzan101.mika.core.shell.BuiltinShellStatus.Failed -> when (status.reason) {
            com.wangzan101.mika.core.shell.BuiltinShellFailure.NoWifi -> "helper_needs_wifi"
            com.wangzan101.mika.core.shell.BuiltinShellFailure.WifiNotAllowed -> "helper_wifi_not_allowed"
            com.wangzan101.mika.core.shell.BuiltinShellFailure.AuthorizationRevoked,
            com.wangzan101.mika.core.shell.BuiltinShellFailure.KeyUnreadable -> "helper_needs_pairing"
            else -> if (rejection == "StaleApk") "stale_helper" else "helper_unavailable"
        }
        status == com.wangzan101.mika.core.shell.BuiltinShellStatus.NotPaired -> "helper_not_set_up"
        status == com.wangzan101.mika.core.shell.BuiltinShellStatus.WirelessDebuggingOff -> "helper_needs_wireless_debugging"
        rejection == "StaleApk" -> "helper_upgrading"
        status == com.wangzan101.mika.core.shell.BuiltinShellStatus.Connecting -> "helper_starting"
        else -> "helper_unavailable"
    }
}
