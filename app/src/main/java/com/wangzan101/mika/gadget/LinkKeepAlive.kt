package com.wangzan101.mika.gadget

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.app.Notification
import android.app.NotificationManager
import android.net.Uri
import android.provider.Settings

/**
 * O que o vigia do link faz quando o alarme dele toca (build 61). Puro, para as decisões rodarem na JVM.
 *
 * O vigia é o seguro do link vivo em segundo plano: a cada [INTERVAL_MS] um alarme exato que acorda o celular mesmo no
 * Doze. Com o serviço de pé ele cutuca o supervisor (uma espera de reconexão parada pelo sono roda na hora, ver
 * `LinkSupervisor.nudge`) e renova a trava do processador. Com o processo morto sem o serviço ter parado (o sistema
 * matou, o HyperOS limpou), ele traz o link de volta. Com o link desligado pelo dono ou sem pareamento, ele acaba.
 */
internal object LinkWatchdogPlan {
    enum class Fire { NUDGE, RESUME, END }

    /** Build 86: ilegível (Unknown) NÃO é ausência — nunca encerra as camadas por erro de leitura. */
    enum class PairingPresence { Paired, Absent, Unknown }

    const val INTERVAL_MS = 2 * 60_000L

    fun onFire(serviceAlive: Boolean, linkEnabled: Boolean, presence: PairingPresence): Fire = when {
        !linkEnabled || presence == PairingPresence.Absent -> Fire.END
        serviceAlive -> Fire.NUDGE
        else -> Fire.RESUME
    }

    /** Zumbi real: started=true mas supervisor/executor morto NÃO é vivo. */
    fun isLiveState(destroyed: Boolean, started: Boolean, hasSupervisor: Boolean, executorAlive: Boolean): Boolean =
        !destroyed && started && hasSupervisor && executorAlive

    /** Job periódico: só (re)agenda se ausente ou constraint velha — reagendar adia o fire. */
    fun shouldScheduleJob(exists: Boolean, periodic: Boolean, persisted: Boolean, networkRequired: Boolean,
                          periodMs: Long = LinkRescueJob.PERIOD_MS, componentOk: Boolean = true,
                          charging: Boolean = false, idle: Boolean = false,
                          flexMs: Long = LinkRescueJob.FLEX_MS): Boolean =
        !exists || !periodic || !persisted || networkRequired || periodMs != LinkRescueJob.PERIOD_MS ||
            !componentOk || charging || idle || flexMs != LinkRescueJob.FLEX_MS

    /** Rodada 4: ação de subida — só connect explícito do usuário força; resume automático não. */
    enum class StartKind { USER_CONNECT, AUTO_RESUME, SYSTEM }
    fun beginForce(kind: StartKind): Boolean = kind == StartKind.USER_CONNECT
    /** Callback de resgate só age na geração que o armou (Stop/disconnect incrementa). */
    fun rescueCallbackActs(gen: Long, currentGen: Long, destroyed: Boolean, linkEnabled: Boolean): Boolean =
        gen == currentGen && !destroyed && linkEnabled
    /** Restart só derruba o link atual se o begin seguinte já é devido (ou force). */
    fun restartMayTeardown(force: Boolean, failures: Int, lastFailureMs: Long, nowMs: Long): Boolean =
        force || beginDue(failures, lastFailureMs, nowMs)
    /** Rodada5-1: evento de supervisor/launcher antigo (geração != atual) é ignorado. */
    fun linkEventActs(eventGen: Long, currentGen: Long): Boolean = eventGen > 0 && eventGen == currentGen
    /** Rodada6-1: gate+efeito no MESMO lock (reentrante): teardown avança a geração sob o
     * lock, então evento antigo ou roda inteiro antes, ou recheck dentro falha — sem TOCTOU. */
    class LinkEventGate {
        val lock = Any()
        @Volatile var generation = 0L; private set
        fun next(): Long = synchronized(lock) { ++generation }
        fun invalidate(): Long = synchronized(lock) { ++generation }
        fun <T> runIf(gen: Long, effect: () -> T): T? = synchronized(lock) {
            if (linkEventActs(gen, generation)) effect() else null
        }
        fun acts(gen: Long): Boolean = synchronized(lock) { linkEventActs(gen, generation) }
    }
    /** Rodada6-2: retorno bloqueado (espaçado/beginInFlight/rescuePending) limpa bypass
     * velho; recém-armado no mesmo fluxo (retry/begin imediato vai consumir) preserva. */
    fun clearBypassOnBlockedReturn(justArmedSameFlow: Boolean): Boolean = !justArmedSameFlow
    const val FORCE_RETRY_DELAY_MS = 5_000L
    const val FORCE_RETRY_MAX = 36 // 3 min = TTL do rescuePending
    /** START force perdido p/ beginInFlight/rescuePending agenda retry force (dedup+teto). */
    fun scheduleForceRetry(force: Boolean, beginInFlight: Boolean, rescuePending: Boolean,
                           alreadyScheduled: Boolean, attempts: Int): Boolean =
        force && (beginInFlight || rescuePending) && !alreadyScheduled && attempts < FORCE_RETRY_MAX

    /** Rodada7-1: estado do retry force com token de geração. Teto não envenena:
     * STOP/onDestroy = cancel() (token morre, callback pendente não sobrevive
     * STOP->START, attempts zeram); último retry do teto reseta ao disparar;
     * saudável observado reseta. Sem isso attempts=MAX travava force p/ sempre. */
    class ForceRetryGate {
        var attempts = 0; private set
        var scheduled = false; private set
        private var generation = 0L
        /** Token do retry agendado, ou null (dedup/teto/sem bloqueio). */
        @Synchronized fun trySchedule(blocked: Boolean): Long? {
            if (!scheduleForceRetry(true, blocked, false, scheduled, attempts)) return null
            scheduled = true; attempts++; return generation
        }
        /** Callback disparou: false = cancelado (STOP/destroy) — não age. Último do
         * teto ou desbloqueado/saudável reseta o orçamento p/ episódio futuro. */
        @Synchronized fun onFire(token: Long, stillBlocked: Boolean, healthy: Boolean): Boolean {
            if (token != generation) return false
            scheduled = false
            if (healthy || !stillBlocked || attempts >= FORCE_RETRY_MAX) attempts = 0
            return true
        }
        @Synchronized fun cancel() { generation++; scheduled = false; attempts = 0 }
        @Synchronized fun noteHealthy() { attempts = 0 }
    }
    /** Rodada5-2: bypass do TTL só vale na janela curta após expirar; velho é descartado. */
    const val RESCUE_BYPASS_TTL_MS = 30_000L
    fun rescueBypassUsable(armedAtMs: Long, nowMs: Long): Boolean =
        armedAtMs > 0 && nowMs - armedAtMs in 0..RESCUE_BYPASS_TTL_MS
    /** Rodada5-3: started zumbi (supervisor parado/ausente ou executor morto) reinicia;
     * START força, RESUME/SYSTEM respeita beginDue (restartLink sem force). */
    enum class StartAction { BEGIN, RESTART_FORCE, RESTART_SPACED, KEEP }
    fun startAction(started: Boolean, supervisorAlive: Boolean, executorAlive: Boolean, kind: StartKind): StartAction = when {
        !started -> StartAction.BEGIN
        supervisorAlive && executorAlive -> StartAction.KEEP
        kind == StartKind.USER_CONNECT -> StartAction.RESTART_FORCE
        else -> StartAction.RESTART_SPACED
    }
    const val SPACED_REARM_MS = 15 * 60_000L

    const val RESCUE_PENDING_TTL_MS = 3 * 60_000L
    fun rescuePendingActive(sinceMs: Long, nowMs: Long): Boolean =
        sinceMs > 0 && nowMs - sinceMs in 0..RESCUE_PENDING_TTL_MS
    fun isLiveState(destroyed: Boolean, started: Boolean, hasSupervisor: Boolean, executorAlive: Boolean,
                    rescueSinceMs: Long, nowMs: Long): Boolean =
        !destroyed && (rescuePendingActive(rescueSinceMs, nowMs) ||
            isLiveState(destroyed, started, hasSupervisor, executorAlive))

    /** Falha permanente de begin espaça (30s..15min), não gira a cada fire de 2 min p/ sempre. */
    fun beginRetryDelayMs(failures: Int): Long =
        if (failures <= 0) 0 else minOf(15 * 60_000L, 30_000L shl minOf(failures - 1, 5))
    fun beginDue(failures: Int, lastFailureMs: Long, nowMs: Long): Boolean =
        failures <= 0 || lastFailureMs <= 0 || nowMs < lastFailureMs ||
            nowMs - lastFailureMs >= beginRetryDelayMs(failures)

    /** Seam de efeito: onWatchdog despacha por aqui; teste conta resume/nudge/end reais. */
    fun dispatchFire(fire: Fire, nudge: () -> Unit, resume: () -> Unit, end: () -> Unit) {
        when (fire) { Fire.NUDGE -> nudge(); Fire.RESUME -> resume(); Fire.END -> end() }
    }

    /** Espaçamento Unknown/terminal com estado (streak/reset/job bypass), usado pelo serviço. */
    class SpacedGate {
        var streak = 0; private set
        var lastAttemptMs = 0L; private set
        /** true = pode tentar agora. Job sempre pode (bypass); condição espaçável conta streak. */
        fun attempt(nowMs: Long, fromJob: Boolean, spacedCondition: Boolean): Boolean {
            if (!spacedCondition) { streak = 0; return true }
            if (!fromJob && !spacedAttemptDue(lastAttemptMs, nowMs, streak)) return false
            streak++; lastAttemptMs = nowMs; return true
        }
    }

    /** Unknown/terminal persistente: tentativas espaçadas p/ cadência do job (15 min). */
    fun spacedAttemptDue(lastAttemptMs: Long, nowMs: Long, streak: Int): Boolean =
        streak < 3 || lastAttemptMs == 0L || nowMs - lastAttemptMs >= 15 * 60_000L || nowMs < lastAttemptMs

    fun onFire(serviceAlive: Boolean, linkEnabled: Boolean, hasPairing: Boolean): Fire =
        onFire(serviceAlive, linkEnabled, if (hasPairing) PairingPresence.Paired else PairingPresence.Absent)

    /** Build 86, seam puro do job/cancelamentos: o que cada disparo/morte faz com as camadas. */
    enum class LayerAction { RESCHEDULE_JOB, ARM_WATCHDOG, RESUME_OR_NUDGE, CANCEL_ALL, KEEP }

    fun onJobFire(serviceAlive: Boolean, linkEnabled: Boolean, presence: PairingPresence): Set<LayerAction> =
        if (onFire(serviceAlive, linkEnabled, presence) == Fire.END) setOf(LayerAction.CANCEL_ALL)
        else setOf(LayerAction.RESCHEDULE_JOB, LayerAction.ARM_WATCHDOG, LayerAction.RESUME_OR_NUDGE)

    /** Morte limpa do serviço não cancela o resgate; só disconnect/link-off/sem-pareamento cancela. */
    fun onServiceDeath(linkEnabled: Boolean, presence: PairingPresence): Set<LayerAction> =
        if (!linkEnabled || presence == PairingPresence.Absent) setOf(LayerAction.CANCEL_ALL)
        else setOf(LayerAction.KEEP, LayerAction.RESCHEDULE_JOB, LayerAction.ARM_WATCHDOG)

    /** Estado terminal do supervisor (NOT_PAIRED/INVALID) não cancela: pareamento pode voltar. */
    fun onTerminalState(): Set<LayerAction> = setOf(LayerAction.KEEP, LayerAction.RESCHEDULE_JOB, LayerAction.ARM_WATCHDOG)


    /** Build 88 (3): finally do watchdog — rearma sem desfazer END/disconnect.
     * END (link off/sem pareamento) cancela; espaçado já armou 15 min (não encurtar);
     * exceção/nudge/resume garantem as camadas. Estado é relido no finally. */
    enum class FinallyAction { ENSURE, CANCEL, KEEP_SPACED }
    fun finallyAction(threw: Boolean, spaced: Boolean, linkEnabled: Boolean, presence: PairingPresence): FinallyAction = when {
        !linkEnabled || presence == PairingPresence.Absent -> FinallyAction.CANCEL
        spaced && !threw -> FinallyAction.KEEP_SPACED
        else -> FinallyAction.ENSURE
    }
    /** Build 88 (2): pedir exact alarm só no fluxo do link (connect do dono), sem spam:
     * já concedido ou já pedido e ainda negado há <24h = não pede de novo. */
    fun shouldRequestExact(granted: Boolean, lastPromptMs: Long, nowMs: Long, userConnect: Boolean): Boolean =
        userConnect && !granted && (lastPromptMs <= 0 || nowMs - lastPromptMs >= 24 * 3600_000L || nowMs < lastPromptMs)

    /** O alarme exato quando o sistema deixa (Android 11, permissão de alarme exato ou app fora da otimização de bateria). */
    fun exact(sdk: Int, canScheduleExact: () -> Boolean): Boolean = sdk < Build.VERSION_CODES.S || canScheduleExact()

    /** Linha do log para o fim da trava: os minutos inteiros que ela durou. */
    fun releaseLine(heldMs: Long): String = "link: cpu awake off after ${heldMs / 60_000} min"
}

/**
 * O link segurando o processador do celular (build 61): um wake lock parcial, sem tela, enquanto o link está de pé ou
 * voltando (ver `LinkWake`). É ele que deixa os temporizadores do link correrem com a tela apagada: o ping de 20 s
 * mantém a conexão viva e acusa uma conexão morta, e a espera de reconexão termina na hora. Renovado a cada mudança de
 * estado do link e a cada passagem do vigia; se ninguém renovar, solta sozinho em [MAX_HOLD_MS] (nunca fica preso).
 * Ligar e desligar vão para o log do link e para o registro de segundo plano, que sobrevive ao processo.
 */
internal class LinkCpuHold(context: Context, private val note: (String) -> Unit) {
    private val app = context.applicationContext
    private val lock: PowerManager.WakeLock? = runCatching {
        app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG)
            .apply { setReferenceCounted(false) }
    }.getOrNull()
    private var since: Long? = null
    private var closed = false

    @Synchronized fun hold() {
        if (closed) return
        val wake = lock ?: return
        val ok = runCatching { wake.acquire(MAX_HOLD_MS) }
            .onFailure { e -> if (since == null) note("link: cpu awake refused (${e.javaClass.simpleName})") }
            .isSuccess
        if (ok && since == null) {
            since = SystemClock.elapsedRealtime()
            note("link: cpu awake on")
            GadgetBackgroundLog.record(app, "cpu_awake_on")
        }
        // The watchdog runs while the link holds the CPU, and is pushed out at every renewal.
        LinkWatchdog.arm(app)
    }

    @Synchronized fun release() {
        lock?.let { wake -> runCatching { if (wake.isHeld) wake.release() } }
        // Build 85: soltar a trava NÃO cancela o vigia. Ele é independente do ciclo de vida do
        // serviço/trava; só acaba em disconnect explícito ou link desligado/sem pareamento
        // (decisão no disparo, LinkWatchdogPlan.onFire -> END).
        val started = since ?: return
        since = null
        val heldMs = SystemClock.elapsedRealtime() - started
        note(LinkWatchdogPlan.releaseLine(heldMs))
        GadgetBackgroundLog.record(app, "cpu_awake_off", "min=${heldMs / 60_000}")
    }

    /** O serviço acabou: solta a trava e não segura mais; o vigia continua armado (build 85). */
    @Synchronized fun close() {
        closed = true
        release()
    }

    companion object {
        const val TAG = "MuseManus:link"
        /** Bem acima do intervalo do vigia: várias renovações perdidas antes de a trava soltar sozinha. */
        const val MAX_HOLD_MS = 10 * 60_000L
    }
}

/** O alarme do vigia: exato e permitido no Doze, um só por vez (armar de novo empurra o mesmo alarme). */
internal object LinkWatchdog {
    private const val REQUEST = 0x6d77
    // Sufixo por pacote: prod x Dev não cruzam o alarme um do outro.
    private fun action(context: Context) = context.packageName + ".gadget.LINK_WATCHDOG"
    @Volatile private var lastMode: String? = null

    private fun pending(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, REQUEST, Intent(context, LinkWatchdogReceiver::class.java).setAction(action(context)),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun arm(context: Context, reason: String = "arm", delayMs: Long = LinkWatchdogPlan.INTERVAL_MS) {
        runCatching {
            val alarms = context.getSystemService(AlarmManager::class.java)
            val at = SystemClock.elapsedRealtime() + delayMs
            val exact = LinkWatchdogPlan.exact(Build.VERSION.SDK_INT) {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && alarms.canScheduleExactAlarms()
            }
            if (exact) alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending(context))
            else alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending(context))
            val mode = if (exact) "exact" else "inexact"
            ExactAlarmLink.persistMode(context, mode)
            if (mode != lastMode) {
                lastMode = mode
                GadgetLink.log("link: watchdog armed ($mode, every ${LinkWatchdogPlan.INTERVAL_MS / 60_000} min)")
            }
        }.onFailure { GadgetBackgroundLog.record(context, "watchdog_arm_failed", "$reason:${it.javaClass.simpleName}", critical = true) }
    }

    fun cancel(context: Context, reason: String = "cancel") {
        GadgetBackgroundLog.record(context, "watchdog_cancel", reason, critical = true)
        runCatching { context.getSystemService(AlarmManager::class.java).cancel(pending(context)) }
        lastMode = null
    }
}

/** Recebe o alarme do vigia; o sistema segura o processador enquanto isto roda, e o serviço pega a trava dele. */
class LinkWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        GadgetConnectService.onWatchdog(context)
    }
}

/**
 * Build 85, plano C: JobScheduler periódico (15 min, mínimo do Android) guardado pelo sistema.
 * Sobrevive à morte do processo e a reboot mesmo se o alarme de 2 min e o sticky caírem juntos.
 * Não substitui o vigia de 2 min (principal); só acorda, confere e religa se o link devia estar de pé.
 * Force-stop continua limite duro: o sistema cancela jobs e nada aqui desfaz isso.
 */
internal object LinkRescueJob {
    private const val JOB_ID = 0x6d78
    const val PERIOD_MS = 15 * 60_000L
    /** Flex curto: janela inteira permitia buraco de ~30 min entre fires. */
    const val FLEX_MS = 5 * 60_000L

    /** Rodada 2: ensure, não replace — schedule() em job periódico válido ADIA o próximo
     * fire (tick de 2 min = nunca dispara). Só agenda se ausente/constraint antiga. */
    fun schedule(context: Context, reason: String = "schedule"): Boolean {
        val app = context.applicationContext
        return runCatching {
            val scheduler = app.getSystemService(JobScheduler::class.java)
                ?: run { GadgetBackgroundLog.record(app, "rescue_job_schedule", "$reason:no_scheduler", critical = true); return false }
            val existing = scheduler.getPendingJob(JOB_ID)
            val needs = LinkWatchdogPlan.shouldScheduleJob(
                exists = existing != null,
                periodic = existing?.isPeriodic == true,
                persisted = existing?.isPersisted == true,
                networkRequired = (existing?.networkType ?: JobInfo.NETWORK_TYPE_NONE) != JobInfo.NETWORK_TYPE_NONE,
                periodMs = existing?.intervalMillis ?: 0L,
                componentOk = existing?.service?.className == LinkRescueJobService::class.java.name,
                charging = existing?.isRequireCharging == true,
                idle = existing?.isRequireDeviceIdle == true,
                flexMs = existing?.flexMillis ?: 0L,
            )
            if (!needs) return true // já armado certo: não adia, não loga
            val info = JobInfo.Builder(JOB_ID, ComponentName(app, LinkRescueJobService::class.java))
                .setPeriodic(PERIOD_MS, FLEX_MS)
                .setPersisted(true)
                .build()
            val result = scheduler.schedule(info)
            if (result != JobScheduler.RESULT_SUCCESS || existing == null)
                GadgetBackgroundLog.record(app, "rescue_job_schedule", "$reason:result=$result", critical = result != JobScheduler.RESULT_SUCCESS)
            result == JobScheduler.RESULT_SUCCESS
        }.getOrElse {
            GadgetBackgroundLog.record(app, "rescue_job_schedule_failed", "$reason:${it.javaClass.simpleName}", critical = true)
            false
        }
    }

    fun cancel(context: Context, reason: String = "cancel") {
        GadgetBackgroundLog.record(context, "rescue_job_cancel", reason, critical = true)
        runCatching { context.applicationContext.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID) }
    }
}

class LinkRescueJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        val app = applicationContext
        // Build 86: assíncrono (return true + jobFinished) e decisão com serviceAlive REAL
        // (antes onFire(false,...) hardcoded -> RESUME caía em started=true zumbi).
        Thread {
            try {
                GadgetBackgroundLog.record(app, "rescue_job_fire", "alive=${GadgetConnectService.isLive()}")
                GadgetBackgroundLog.heartbeat(app, "rescue_job_fire")
                val actions = LinkWatchdogPlan.onJobFire(
                    GadgetConnectService.isLive(), GadgetLink.linkEnabled(app), GadgetLink.pairingPresence(app),
                )
                if (LinkWatchdogPlan.LayerAction.CANCEL_ALL in actions) {
                    LinkWatchdog.cancel(app, "job_end"); LinkRescueJob.cancel(app, "job_end")
                } else {
                    // Ensure (no-op se válido): periódico volta sozinho, sem adiamento.
                    LinkRescueJob.schedule(app, "after_fire")
                    LinkWatchdog.arm(app, "job_fire")
                    // jobFinished só depois do efeito na main (onWatchdog pode postar).
                    GadgetConnectService.onWatchdog(app, fromJob = true) {
                        runCatching { jobFinished(params, false) }
                    }
                    return@Thread
                }
            } catch (e: Exception) {
                GadgetBackgroundLog.record(app, "rescue_job_fire_failed", e.javaClass.simpleName, critical = true)
            }
            runCatching { jobFinished(params, false) }
        }.start()
        return true
    }

    /** Build 86: parar pede reagendamento (true), não desiste da camada. */
    override fun onStopJob(params: JobParameters?): Boolean {
        val reason = if (Build.VERSION.SDK_INT >= 31) "stop_reason=${params?.stopReason}" else "stop"
        GadgetBackgroundLog.record(applicationContext, "rescue_job_stop", reason, critical = true)
        return true
    }
}

/** Build 88 (2+3): garante as duas camadas (watchdog+job) se o link deve viver; END cancela. */
internal object LinkLayers {
    fun ensure(context: Context, reason: String) {
        val app = context.applicationContext
        when (LinkWatchdogPlan.finallyAction(false, false, GadgetLink.linkEnabled(app), GadgetLink.pairingPresence(app))) {
            LinkWatchdogPlan.FinallyAction.CANCEL -> {
                LinkWatchdog.cancel(app, "ensure_end:$reason"); LinkRescueJob.cancel(app, "ensure_end:$reason")
            }
            else -> { LinkWatchdog.arm(app, reason); LinkRescueJob.schedule(app, reason) }
        }
    }
}

/** Build 88 (2): exact alarm no fluxo do link — modo persistido, pedido sem spam,
 * e ao conceder (broadcast do sistema) rearma watchdog+job na hora. */
internal object ExactAlarmLink {
    private const val PREFS = "gadget_link"
    fun granted(context: Context): Boolean = LinkWatchdogPlan.exact(Build.VERSION.SDK_INT) {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    }
    fun persistMode(context: Context, mode: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString("watchdog_alarm_mode", null) != mode)
            prefs.edit().putString("watchdog_alarm_mode", mode).apply()
    }
    fun mode(context: Context): String? =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("watchdog_alarm_mode", null)
    /** Connect do dono sem exact: notificação p/ a tela de concessão (1x/24h), nunca tela pulando sozinha. */
    fun requestIfNeeded(context: Context, userConnect: Boolean) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        persistMode(app, if (granted(app)) "exact" else "inexact")
        if (!LinkWatchdogPlan.shouldRequestExact(granted(app), prefs.getLong("exact_prompt_ms", 0), now, userConnect)) return
        val notifications = app.getSystemService(NotificationManager::class.java) ?: return
        if (!notifications.areNotificationsEnabled()) return
        // Canal do serviço do link já existe quando ele sobe; sem canal a notificação some — cria o mesmo id.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            notifications.createNotificationChannel(android.app.NotificationChannel(
                GadgetConnectService.CHANNEL, "Muse link", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(app, 0x6d79,
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${app.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val ok = runCatching { notifications.notify(0x6d79, Notification.Builder(app, GadgetConnectService.CHANNEL)
            .setSmallIcon(com.wangzan101.mika.R.drawable.ic_notification)
            .setContentTitle("Alarme exato do link")
            .setContentText("Sem ele o vigia do link pode atrasar no Doze. Toque para permitir.")
            .setContentIntent(open).setAutoCancel(true).build()) }.isSuccess
        if (ok) {
            prefs.edit().putLong("exact_prompt_ms", now).apply()
            GadgetBackgroundLog.record(app, "exact_alarm_prompted", "connect", critical = true)
        }
    }
    /** Concedeu (ou revogou): persiste o modo e rearma as camadas já — sem esperar o próximo fire. */
    fun onPermissionChanged(context: Context) {
        val app = context.applicationContext
        val nowGranted = granted(app)
        persistMode(app, if (nowGranted) "exact" else "inexact")
        GadgetBackgroundLog.record(app, "exact_alarm_changed", "granted=$nowGranted", critical = true)
        LinkLayers.ensure(app, if (nowGranted) "exact_granted" else "exact_revoked") // revogar cancela alarmes exatos: rearma inexato
    }
}
