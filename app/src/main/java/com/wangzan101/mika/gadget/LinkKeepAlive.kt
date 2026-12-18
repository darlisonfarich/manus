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

    const val INTERVAL_MS = 2 * 60_000L

    fun onFire(serviceAlive: Boolean, linkEnabled: Boolean, hasPairing: Boolean): Fire = when {
        !linkEnabled || !hasPairing -> Fire.END
        serviceAlive -> Fire.NUDGE
        else -> Fire.RESUME
    }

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
    private const val ACTION = "com.wangzan101.mika.gadget.LINK_WATCHDOG"
    @Volatile private var lastMode: String? = null

    private fun pending(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, REQUEST, Intent(context, LinkWatchdogReceiver::class.java).setAction(ACTION),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun arm(context: Context) {
        runCatching {
            val alarms = context.getSystemService(AlarmManager::class.java)
            val at = SystemClock.elapsedRealtime() + LinkWatchdogPlan.INTERVAL_MS
            val exact = LinkWatchdogPlan.exact(Build.VERSION.SDK_INT) {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && alarms.canScheduleExactAlarms()
            }
            if (exact) alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending(context))
            else alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending(context))
            val mode = if (exact) "exact" else "inexact"
            if (mode != lastMode) {
                lastMode = mode
                GadgetLink.log("link: watchdog armed ($mode, every ${LinkWatchdogPlan.INTERVAL_MS / 60_000} min)")
            }
        }.onFailure { GadgetBackgroundLog.record(context, "watchdog_arm_failed", it.javaClass.simpleName) }
    }

    fun cancel(context: Context) {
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

    fun schedule(context: Context) {
        runCatching {
            val app = context.applicationContext
            val scheduler = app.getSystemService(JobScheduler::class.java) ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(app, LinkRescueJobService::class.java))
                .setPeriodic(PERIOD_MS)
                .setPersisted(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .build()
            scheduler.schedule(info)
        }.onFailure { GadgetBackgroundLog.record(context, "rescue_job_schedule_failed", it.javaClass.simpleName) }
    }

    fun cancel(context: Context) {
        runCatching { context.applicationContext.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID) }
    }
}

class LinkRescueJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        val app = applicationContext
        GadgetBackgroundLog.record(app, "rescue_job_fire")
        // Mesma decisão do vigia: link desligado/sem pareamento encerra as camadas; senão religa
        // (se já estiver de pé, resume é inofensivo) e rearma o vigia de 2 min.
        when (LinkWatchdogPlan.onFire(false, GadgetLink.linkEnabled(app), GadgetLink.hasPairing(app))) {
            LinkWatchdogPlan.Fire.END -> { LinkWatchdog.cancel(app); LinkRescueJob.cancel(app) }
            else -> { LinkWatchdog.arm(app); GadgetLink.resumeLinkAfterBoot(app, "rescue_job") }
        }
        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
