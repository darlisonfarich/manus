package com.wangzan101.mika.gadget

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build

/** Build 88 (1): por que o processo morreu, persistido com dedup — sem isso cada queda é chute. */
internal object LinkExitPlan {
    data class Exit(val timestampMs: Long, val pid: Int, val reason: Int, val status: Int, val importance: Int, val description: String?)
    fun key(e: Exit) = "${e.timestampMs}:${e.pid}:${e.reason}"
    /** Só saídas novas (chave não vista), mais antigas primeiro p/ o log ficar cronológico. */
    fun fresh(exits: List<Exit>, seen: Set<String>): List<Exit> =
        exits.filter { key(it) !in seen }.sortedBy { it.timestampMs }
    /** Crítico: morte imposta (usuário/sistema/lowmem/crash) — commit() no log, nunca expulso por ruído. */
    fun critical(reason: Int): Boolean = reason in setOf(
        ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED,
        ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_CRASH,
        ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR,
        ApplicationExitInfo.REASON_SIGNALED, ApplicationExitInfo.REASON_PERMISSION_CHANGE,
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE, ApplicationExitInfo.REASON_FREEZER,
    )
    fun reasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_UNKNOWN -> "unknown"; ApplicationExitInfo.REASON_EXIT_SELF -> "exit_self"
        ApplicationExitInfo.REASON_SIGNALED -> "signaled"; ApplicationExitInfo.REASON_LOW_MEMORY -> "low_memory"
        ApplicationExitInfo.REASON_CRASH -> "crash"; ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash_native"
        ApplicationExitInfo.REASON_ANR -> "anr"; ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "init_failure"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission_change"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive_resource"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "user_requested"
        ApplicationExitInfo.REASON_USER_STOPPED -> "user_stopped"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency_died"; ApplicationExitInfo.REASON_OTHER -> "other"
        ApplicationExitInfo.REASON_FREEZER -> "freezer"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "package_state_change"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "package_updated"
        else -> "reason_$reason"
    }
    /** Descrição do sistema pode trazer texto livre: só código curto seguro entra no log. */
    fun detail(e: Exit): String {
        val desc = e.description?.takeIf { it.matches(Regex("[A-Za-z0-9_ .:/-]{1,60}")) }
        return "reason=${reasonName(e.reason)} status=${e.status} imp=${e.importance} pid=${e.pid}" +
            (desc?.let { " desc=$it" } ?: "")
    }
    /** FLAG_STOPPED só interessa na transição (force-stop/clear), não a cada leitura. */
    fun stoppedTransition(was: Boolean?, now: Boolean): Boolean = was != null && was != now
}

internal object LinkExitDiagnostics {
    private const val PREFS = "gadget_exit_diag"
    @Synchronized fun collect(context: Context, where: String) {
        val app = context.applicationContext
        runCatching {
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            // FLAG_STOPPED (force-stop): transição persistida, evento crítico.
            val stopped = runCatching {
                app.packageManager.getApplicationInfo(app.packageName, 0).flags and ApplicationInfo.FLAG_STOPPED != 0
            }.getOrNull()
            if (stopped != null) {
                val was = if (prefs.contains("stopped")) prefs.getBoolean("stopped", false) else null
                if (LinkExitPlan.stoppedTransition(was, stopped))
                    GadgetBackgroundLog.record(app, "flag_stopped", "now=$stopped at=$where", critical = true)
                prefs.edit().putBoolean("stopped", stopped).apply()
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
            val am = app.getSystemService(ActivityManager::class.java) ?: return
            val exits = am.getHistoricalProcessExitReasons(app.packageName, 0, 10).map {
                LinkExitPlan.Exit(it.timestamp, it.pid, it.reason, it.status, it.importance, it.description)
            }
            val seenList = prefs.getString("seen_list", null)?.split("\n")?.filter { it.isNotEmpty() }
                ?: prefs.getStringSet("seen", emptySet()).orEmpty().toList()
            val seen = seenList.toSet()
            val fresh = LinkExitPlan.fresh(exits, seen)
            for (e in fresh) GadgetBackgroundLog.record(app, "process_exit",
                LinkExitPlan.detail(e) + " at=$where", critical = LinkExitPlan.critical(e.reason))
            if (fresh.isNotEmpty()) {
                // Dedup persistido (teto 50 chaves): reabrir o app não repete a mesma morte.
                val next = (seenList + fresh.map(LinkExitPlan::key)).distinct().takeLast(50)
                prefs.edit().putString("seen_list", next.joinToString("\n")).remove("seen").commit()
            }
        }.onFailure { GadgetBackgroundLog.record(app, "exit_diag_failed", it.javaClass.simpleName, critical = true) }
    }
}
