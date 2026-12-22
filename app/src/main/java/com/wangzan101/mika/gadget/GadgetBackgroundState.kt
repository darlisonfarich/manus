package com.wangzan101.mika.gadget

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager

/**
 * The user-side switches that decide whether the system lets the link outlive Mika's screen, and the shortcuts that
 * open them. Nothing here changes a setting: the user does that once, on the phone.
 */
object GadgetBackgroundState {
    /**
     * Stock Android's battery-optimization list. HyperOS has its own "no restrictions" switch on top of it that an app
     * cannot read, so "yes" here is necessary, not proof that HyperOS lets the app run.
     */
    fun batteryUnrestricted(context: Context): String = runCatching {
        if (context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)) "yes" else "no"
    }.getOrDefault("unknown")

    fun notificationsAllowed(context: Context): String = runCatching {
        if (context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) "yes" else "no"
    }.getOrDefault("unknown")

    /**
     * Opens the best settings screen the phone has for [setting] (HyperOS screen first, stock Android after, the app
     * details page last). Returns the candidate that opened, or null when nothing could be opened. Each attempt is a
     * real `startActivity`: another package's screens are invisible to `resolveActivity` without extra manifest
     * queries, and a screen that is not exported answers with an exception, which simply moves on to the next one.
     */
    fun open(context: Context, setting: BackgroundSurvival.SurvivalSetting): BackgroundSurvival.SettingsCandidate? {
        val label = runCatching { context.applicationInfo.loadLabel(context.packageManager).toString() }.getOrDefault("Manus")
        return BackgroundSurvival.firstResolvable(BackgroundSurvival.settingsCandidates(setting, context.packageName, label)) { c ->
            runCatching { context.startActivity(intentFor(context, c)) }.isSuccess
        }
    }

    private fun intentFor(context: Context, c: BackgroundSurvival.SettingsCandidate): Intent {
        val intent = Intent()
        c.action?.let { intent.action = it }
        if (c.packageName != null && c.className != null) intent.component = ComponentName(c.packageName!!, c.className!!)
        else if (c.packageName != null) intent.setPackage(c.packageName)
        if (c.withPackageUri) intent.data = Uri.fromParts("package", context.packageName, null)
        c.extras.forEach { (k, v) -> intent.putExtra(k, v) }
        return intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

/**
 * Substituto local mínimo de `core.shell.BackgroundSurvival` (inexistente no candidato): regras puras copiadas
 * do antigo, sem a parte de background-launch (sem uso nestes arquivos). Fica no pacote gadget até o core
 * ganhar o objeto de verdade; quem chama não muda.
 */
internal object BackgroundSurvival {
    enum class StartDecision { Run, Stop }

    /** stop explícito sempre para; start explícito roda; restart do sistema só com link ligado + pareamento. */
    fun onStart(stopRequested: Boolean, explicitStart: Boolean, linkEnabled: Boolean, hasPairing: Boolean): StartDecision = when {
        stopRequested -> StartDecision.Stop
        explicitStart -> StartDecision.Run
        linkEnabled && hasPairing -> StartDecision.Run
        else -> StartDecision.Stop
    }

    enum class FgsAction { Start, Resume, Restart, Stop, System, Other }

    /** Start via startForegroundService deve startForeground() mesmo parando, senão o sistema derruba. */
    fun mustEnterForegroundOnStop(action: FgsAction): Boolean =
        action == FgsAction.Start || action == FgsAction.Resume || action == FgsAction.Restart

    /** Mantém os [max] mais novos; ruído nunca expulsa linha crítica ([CRITICAL_MARK]). */
    const val CRITICAL_MARK = " !"
    fun appendEvent(lines: List<String>, line: String, max: Int = 30): List<String> {
        val all = lines + line
        if (all.size <= max) return all
        val critIdx = all.indices.filter { all[it].endsWith(CRITICAL_MARK) }.takeLast(max)
        val noiseIdx = all.indices.filterNot { all[it].endsWith(CRITICAL_MARK) }
            .takeLast((max - critIdx.size).coerceAtLeast(0))
        return (critIdx + noiseIdx).sorted().map { all[it] }
    }

    /** Vocabulário fixo: evento `[a-z_]{1,40}`, detalhe token curto; resto cai fora (sem token/endereço/tela). */
    fun eventLine(wallClock: String, event: String, detail: String? = null): String {
        val safeEvent = event.takeIf { SAFE.matches(it) } ?: "unknown_event"
        val safeDetail = detail?.takeIf { SAFE_DETAIL.matches(it) }
        return if (safeDetail == null) "$wallClock $safeEvent" else "$wallClock $safeEvent $safeDetail"
    }
    private val SAFE = Regex("[a-z_]{1,40}")
    private val SAFE_DETAIL = Regex("[A-Za-z0-9_.:=-]{1,60}")

    enum class SurvivalSetting { Autostart, BatteryUnrestricted, AppDetails }

    data class SettingsCandidate(
        val action: String? = null,
        val packageName: String? = null,
        val className: String? = null,
        val extras: Map<String, String> = emptyMap(),
        val withPackageUri: Boolean = false,
    )

    /** HyperOS/MIUI primeiro (onde o interruptor mora), stock depois, detalhes do app por último. */
    fun settingsCandidates(setting: SurvivalSetting, appPackage: String, appLabel: String): List<SettingsCandidate> = when (setting) {
        SurvivalSetting.Autostart -> listOf(
            SettingsCandidate(packageName = "com.miui.securitycenter", className = "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            SettingsCandidate(action = "miui.intent.action.OP_AUTO_START", packageName = "com.miui.securitycenter"),
            SettingsCandidate(action = APP_DETAILS, withPackageUri = true),
        )
        SurvivalSetting.BatteryUnrestricted -> listOf(
            SettingsCandidate(
                packageName = "com.miui.powerkeeper", className = "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
                extras = mapOf("package_name" to appPackage, "package_label" to appLabel),
            ),
            SettingsCandidate(action = IGNORE_BATTERY_REQUEST, withPackageUri = true),
            SettingsCandidate(action = IGNORE_BATTERY_LIST),
            SettingsCandidate(action = APP_DETAILS, withPackageUri = true),
        )
        SurvivalSetting.AppDetails -> listOf(SettingsCandidate(action = APP_DETAILS, withPackageUri = true))
    }

    fun firstResolvable(candidates: List<SettingsCandidate>, resolves: (SettingsCandidate) -> Boolean): SettingsCandidate? =
        candidates.firstOrNull { resolves(it) }

    const val APP_DETAILS = "android.settings.APPLICATION_DETAILS_SETTINGS"
    const val IGNORE_BATTERY_REQUEST = "android.settings.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"
    const val IGNORE_BATTERY_LIST = "android.settings.IGNORE_BATTERY_OPTIMIZATION_SETTINGS"
}
