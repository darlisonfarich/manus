package com.wangzan101.mika.mcp

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.view.Display
import com.wangzan101.mika.core.shell.PhoneAudio
import com.wangzan101.mika.core.shell.PhoneMedia
import com.wangzan101.mika.shell.IMikaShell
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * O retrato do aparelho numa chamada só (build 64, `phone.status`): o Muse sabe tudo ao mesmo tempo antes de abrir qualquer
 * tela. Tela acesa/bloqueada, o app na frente do dono, o que cada player toca (ou o erro dele, como um app deslogado),
 * volumes, bateria, rede, o ajudante e as janelas do agente. Sem conteúdo de tela e sem notificações: só estado do aparelho
 * e o que os players publicam. O que depende do ajudante (apps dos outros, sessões de mídia) diz `needs_helper` sem ele.
 */
internal class AndroidDevicePortrait(context: Context) {
    private val context = context.applicationContext
    private val audio by lazy { this.context.getSystemService(AudioManager::class.java) }

    fun read(helper: IMikaShell?, agentApps: List<Pair<String, Int?>>): JsonObject = buildJsonObject {
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        put("screen", if (power?.isInteractive == true) "on" else "off")
        put("locked", keyguard?.isKeyguardLocked == true)
        put("helper", if (helper != null) "running" else "stopped")
        if (helper != null) {
            val front = frontPackage(helper)
            if (front != null) put("inFrontOfUser", app(front)) else put("inFrontOfUser", "unknown")
        } else put("inFrontOfUser", "needs_helper")
        // Build 68 (owner, 06/12): which version of each app the agent's windows hold (user 0 normal, another user the copy).
        put("agentWindows", buildJsonArray {
            val own = android.os.Process.myUid() / 100_000
            agentApps.forEach { (pkg, user) ->
                add(buildJsonObject {
                    app(pkg).forEach { (k, v) -> put(k, v) }
                    if (user != null) {
                        put("user", user)
                        put("profile", if (user == own) "normal" else "copy")
                    }
                })
            }
        })
        val sessions = sessions(helper)
        if (sessions != null) put("media", PhoneMedia.json(sessions, ::label)) else put("media", "needs_helper")
        runCatching { put("musicActive", audio.isMusicActive) }
        runCatching { put("volume", volume()) }
        runCatching { put("battery", battery()) }
        runCatching { put("network", network()) }
    }

    /** As sessões de mídia que o ajudante lê do sistema, já em palavras fixas; null sem ajudante ou sem leitura. */
    fun sessions(helper: IMikaShell?): List<PhoneMedia.Session>? {
        val b = helper?.let { runCatching { it.mediaSessions() }.getOrNull() } ?: return null
        val packages = b.getStringArray("packages") ?: return null
        val states = b.getIntArray("states") ?: IntArray(packages.size)
        val actions = b.getLongArray("actions") ?: LongArray(packages.size)
        val titles = b.getStringArray("titles")
        val artists = b.getStringArray("artists")
        val errors = b.getStringArray("errors")
        return packages.mapIndexed { i, pkg ->
            val state = PhoneMedia.stateWord(states.getOrElse(i) { 0 })
            PhoneMedia.Session(
                packageName = pkg,
                state = state,
                title = PhoneMedia.clean(titles?.getOrNull(i)),
                artist = PhoneMedia.clean(artists?.getOrNull(i)),
                error = if (state == "error") PhoneMedia.clean(errors?.getOrNull(i), 160) else null,
                canSearch = actions.getOrElse(i) { 0L } and PhoneMedia.ACTION_PLAY_FROM_SEARCH != 0L,
            )
        }
    }

    fun label(packageName: String): String? = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    }.getOrNull()?.let { PhoneMedia.clean(it, 60) }

    private fun app(packageName: String) = buildJsonObject {
        put("package", packageName)
        label(packageName)?.let { put("app", it) }
    }

    private fun frontPackage(helper: IMikaShell): String? = runCatching {
        val task = helper.topTaskId(Display.DEFAULT_DISPLAY)
        if (task >= 0) helper.packageOfTask(task) else null
    }.getOrNull()

    private fun percent(stream: Int): Int {
        val min = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) audio.getStreamMinVolume(stream) else 0
        return PhoneAudio.percent(audio.getStreamVolume(stream), min, audio.getStreamMaxVolume(stream))
    }

    private fun volume() = buildJsonObject {
        put("media", percent(AudioManager.STREAM_MUSIC))
        put("mediaMuted", audio.isStreamMute(AudioManager.STREAM_MUSIC))
        put("ring", percent(AudioManager.STREAM_RING))
        put("notification", percent(AudioManager.STREAM_NOTIFICATION))
        put("alarm", percent(AudioManager.STREAM_ALARM))
        put("ringer", when (audio.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "silent"
            AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
            else -> "normal"
        })
        val filter = context.getSystemService(NotificationManager::class.java)?.currentInterruptionFilter
        put("doNotDisturb", filter != null && filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
            filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN)
    }

    private fun battery() = buildJsonObject {
        val manager = context.getSystemService(BatteryManager::class.java)
        put("level", manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
        put("charging", manager.isCharging)
    }

    private fun network() = buildJsonObject {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val caps = manager.getNetworkCapabilities(manager.activeNetwork)
        put("type", when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        })
        put("internet", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
    }
}
