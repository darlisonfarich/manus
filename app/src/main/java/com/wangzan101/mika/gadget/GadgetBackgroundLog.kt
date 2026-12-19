package com.wangzan101.mika.gadget

import android.content.Context
import com.wangzan101.mika.core.shell.BackgroundSurvival
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lifecycle of the link service that must survive the process: boot resume, sticky restarts, the task being swiped
 * away, a foreground start the system refused. The in-memory [GadgetLink] log dies with the process, which is exactly
 * when these facts matter, so they are kept in preferences (newest 200 lines, fixed vocabulary, see
 * [BackgroundSurvival.eventLine]). Shown in the copyable link log.
 */
object GadgetBackgroundLog {
    private const val PREFS = "gadget_link_lifecycle"
    private const val KEY = "events"
    private val SEPARATOR = "\n"
    private var lastHeartbeatMs = 0L
    private var lastHeartbeatState: String? = null
    private var lastRecordKey: String? = null
    private var lastRecordMs = 0L

    @Synchronized
    fun record(context: Context, event: String, detail: String? = null, critical: Boolean = false) {
        // Dedup: mesmo evento+detalhe não-crítico em <60 s não enche/expulsa o anel.
        val now = System.currentTimeMillis()
        val key = "$event/$detail"
        if (!critical && key == lastRecordKey && now - lastRecordMs < 60_000L) return
        lastRecordKey = key; lastRecordMs = now
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            val old = prefs.getString(KEY, "").orEmpty().split(SEPARATOR).filter { it.isNotEmpty() }
            val line = BackgroundSurvival.eventLine(stamp, event, detail) +
                if (critical) BackgroundSurvival.CRITICAL_MARK else ""
            val next = BackgroundSurvival.appendEvent(old, line, max = 200)
            val edit = prefs.edit().putString(KEY, next.joinToString(SEPARATOR))
            if (critical) edit.commit() else edit.apply()
        }
    }

    /** Heartbeat throttled (mudança de estado ou 5 min), apply() — nunca commit a cada onState. */
    @Synchronized
    fun heartbeat(context: Context, state: String) {
        val now = System.currentTimeMillis()
        if (state == lastHeartbeatState && now - lastHeartbeatMs < 5 * 60_000L) return
        lastHeartbeatState = state; lastHeartbeatMs = now
        runCatching {
            val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString("heartbeat", "$stamp $state").apply()
        }
    }

    @Synchronized
    fun lines(context: Context): List<String> = runCatching {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, "").orEmpty().split(SEPARATOR).filter { it.isNotEmpty() }
    }.getOrDefault(emptyList())
}
