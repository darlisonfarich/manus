package com.wangzan101.mika.cap.phone.shell

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.wangzan101.mika.gadget.GadgetLink
import com.wangzan101.mika.core.shell.AdoptPolicy
import com.wangzan101.mika.core.shell.DisplayHealth
import com.wangzan101.mika.core.shell.DisplayLedger
import com.wangzan101.mika.core.shell.DisplayListingWatch
import com.wangzan101.mika.core.shell.DisplayMode
import com.wangzan101.mika.core.shell.Hands
import com.wangzan101.mika.core.shell.HelperlessRouting
import com.wangzan101.mika.core.shell.OpenGate
import com.wangzan101.mika.core.shell.ScreenWish
import com.wangzan101.mika.core.shell.ShellOwner
import com.wangzan101.mika.shell.IMikaShell

/**
 * The one shell a gadget session talks to. The APP makes and owns the virtual screen (build 57), and apps are opened ON
 * that screen: the helper (shell uid) is an accelerator that, once it has taken the screen over, launches apps on it and
 * injects input. If opening an app on the app's screen is refused (embedding / trust), [fallBackToHelperScreen] makes the
 * next screen the helper's own trusted one instead, and [displayMode] says which of the two is in use (`app_owned` or
 * `helper_owned`) so a try on a device reads without ambiguity. That fallback screen dies with its helper.
 *
 *  - helper up and screen taken over: every call goes through the helper (`completas`).
 *  - no helper, or one not yet re-attached: the app answers with its own routes (`parciais`): tap, read and capture on
 *    the screen's id through accessibility, the app's own capture; opening a NEW app is refused at once (see [OpenGate]).
 *  - the screen itself is gone: `ausentes`, and the session builds a new one (the light path).
 *
 * The screen survives the helper's death, so nothing is orphaned; when a helper comes back (a new connection) [reattach]
 * hands the same screen to it, with nobody doing anything and nothing being stopped.
 */
class RoutedShell(
    private val helper: () -> IMikaShell?,
    private val inApp: AppShell,
    /** Where a fallback is recorded: the link's own log, so the person sees it when they copy the log. */
    private val note: (String) -> Unit = { GadgetLink.log(it) },
    /** Monotonic clock for the adoption backoff; injected so the JVM tests can drive it. */
    private val nowMs: () -> Long = { SystemClock.uptimeMillis() },
    /**
     * Build 68: the helper's own trusted screen whenever a helper is up (see [ScreenWish]); the app's screen only without
     * one. False keeps the build 57 order (the app's screen first, the helper's as the fallback).
     */
    private val preferTrusted: Boolean = false,
) : IMikaShell.Stub() {
    private val ledger = DisplayLedger()
    private val wish = ScreenWish(preferTrusted)
    /** The helper the wish last saw: a different one may make the trusted screen even if the last one refused. */
    @Volatile private var lastHelper: IMikaShell? = null

    /** The helper in hand now, telling the wish when it is a new one. */
    private fun currentHelper(): IMikaShell? {
        val h = helper()
        if (h != null && h !== lastHelper) {
            lastHelper = h
            wish.newHelper()
        }
        return h
    }
    private val adoptPolicy = AdoptPolicy()
    private var cappedNoted = false

    /** Notes the capped rebuild state ([DisplayListingWatch.CAPPED]) once per engagement, never per pass. */
    private fun noteRebuildCapped(capped: Boolean) {
        if (capped && !cappedNoted) {
            cappedNoted = true
            note("shell: ${DisplayListingWatch.CAPPED}")
        } else if (!capped) {
            cappedNoted = false
        }
    }

    /** True while the helper answers calls (the optional accelerator is up). */
    fun helperUp(): Boolean = helper() != null

    /** BACK can reach the agent display without the helper right now (see [InAppShell.canGoBack]). */
    fun canGoBackWithoutHelper(displayId: Int): Boolean = inApp.canGoBack(displayId)

    /** Who answers calls on [displayId] right now: the helper once it took the screen over, else the app. */
    fun ownerOf(displayId: Int): ShellOwner = HelperlessRouting.displayOwner(ledger, displayId, helper())

    /**
     * How much of the hands the link has on [displayId] (`completas`, `parciais`, `ausentes`). With a helper in hand
     * that has not taken the screen over, this first tries to hand it over, so the answer is the real one.
     */
    fun hands(displayId: Int): Hands {
        reattach()
        val h = helper()
        // A screen of the wrong kind (the fallback was just chosen) is still standing: it must not flash `ausentes`
        // for the blink of the switch (build 57, review B2).
        return Hands.of(helperUp = h != null, adopted = ledger.adoptedBy(displayId, h), screenAlive = DisplayHealth.screenAlive(displayHealth(displayId)))
    }

    /** How [displayId] was made (`app_owned` / `helper_owned`), as the word the diagnostics show; null when unknown. */
    fun displayMode(displayId: Int): String? = ledger.modeOf(displayId)?.word

    /**
     * Opening an app on the app's screen was refused and a helper is up: from now on the screen is the helper's own
     * trusted one (the next screen made, see [displayHealth]'s `display_mode_changed`). True when the choice changed; the
     * change is written to the link log by name, never silently. False when there is no helper to fall back to, or the
     * helper's screen is already the one in use.
     */
    fun fallBackToHelperScreen(cause: String = "launch_refused"): Boolean {
        if (!wish.fallBack(helperUp())) return false
        note("shell: display_mode helper_owned cause=$cause")
        return true
    }

    /**
     * The kind of screen wanted now (`app_owned` / `helper_owned`), as the word the diagnostics show. Without a helper it is
     * always the app's own: the helper's screen cannot be made (build 68: the wish keeps the trusted preference for when a
     * helper comes back, so this reads the effective one).
     */
    fun wishMode(): String = (if (helperUp()) wish.mode else DisplayMode.AppOwned).word

    /** Why an opening of a new app cannot go ahead on [displayId] now (see [OpenGate]); null when it can. */
    fun openRefusal(displayId: Int): String? {
        reattach()
        val h = helper()
        return OpenGate.refusal(helperUp = h != null, adopted = ledger.adoptedBy(displayId, h))
    }

    /**
     * Reconnects the hands: the helper in hand takes over every screen of this session it does not hold yet. Called when
     * a screen is made, on every maintenance pass and before any call on a screen, so a helper that returns (a new
     * connection) is attached by itself within a pass, with no one in the loop. A screen the helper refuses stays the
     * app's — but not forever, and not retried on every pass (build 57, review M2): [AdoptPolicy] backs the retries off,
     * logs only the first refusal, and after the refusal limit the session falls back to the helper's own screen
     * (`helper_owned`, cause `adopt_refused`) instead of wedging every opening on `display_not_adopted`. Returns how
     * many screens it took over this time.
     */
    fun reattach(): Int {
        val h = helper() ?: return 0
        val now = nowMs()
        var taken = 0
        for (id in ledger.pending(h)) {
            if (!inApp.holds(id)) continue
            if (!adoptPolicy.shouldTry(h, id, now)) continue
            val ok = try { h.adoptDisplay(id) } catch (e: RemoteException) { false }
            if (ok) {
                adoptPolicy.noteAccepted(h, id)
                ledger.adopt(id, h)
                taken++
            } else {
                val fire = adoptPolicy.noteRefusal(h, id, now)
                if (adoptPolicy.refusals(h, id) == 1) note("shell: helper_adopt_refused")
                if (fire) fallBackToHelperScreen(AdoptPolicy.CAUSE)
            }
        }
        if (taken > 0) note("shell: helper took over the screen")
        return taken
    }

    /**
     * Null while [displayId] can still be used; otherwise one fixed word for why it cannot (`display_not_owned`,
     * `display_gone`, `display_unknown`). The session replaces such a display by itself.
     */
    fun displayHealth(displayId: Int): String? {
        val mode = ledger.modeOf(displayId)
        val held = when (mode) {
            DisplayMode.HelperOwned -> ledger.adoptedBy(displayId, helper())
            else -> inApp.holds(displayId)
        }
        // The helper's own screen died with its helper: the next one is the app's again.
        if (mode == DisplayMode.HelperOwned && !held) wish.lost()
        // The rebuild budget ran out (M3): the screen is being kept instead of rebuilt in a loop; say so once.
        if (mode == DisplayMode.AppOwned) noteRebuildCapped(inApp.rebuildCapped())
        val wanted = if (currentHelper() != null) wish.mode else DisplayMode.AppOwned
        return DisplayHealth.verdict(
            recorded = ledger.known(displayId), mode = mode, held = held, wanted = wanted,
            // Only the app's own screens are visible to the app's display manager.
            systemKnows = if (mode == DisplayMode.AppOwned) inApp.listed(displayId) else null,
        )
    }

    /** Why the last display creation was refused, as a fixed word, for the `unavailable` answer. */
    fun createRefusal(): String = inApp.lastCreateRefusal ?: "display_create_failed"

    /** The app-owned creation's diagnostic fields (`kind`, `rung`, `set`), for the host's failure fields. */
    fun createDiagnostics(): Map<String, String> = inApp.createDiagnostics()

    /** Releases the displays this app created (all of this session's screens). */
    fun releaseOwn() = inApp.releaseAll()

    /**
     * A call that names no display. With the helper up it goes through it; if the helper fails AT that call (its process
     * died or its binder broke) the app's own answer comes back at once, in the same call: no wait for the helper to be
     * revived in the middle of a command. The revival is the watchdog's own job, in the background.
     */
    private fun <T> viaHelper(name: String, call: (IMikaShell) -> T): T {
        val h = helper() ?: return call(inApp)
        return try {
            call(h)
        } catch (e: RemoteException) {
            Log.w(TAG, "helper failed at $name; answering with the app's own", e)
            note("shell: helper_call_failed $name, answered_in_app")
            call(inApp)
        }
    }

    private fun on(displayId: Int): IMikaShell {
        val h = helper()
        // A helper that came back and has not taken this screen yet gets it now, before the call is routed.
        if (h != null && !ledger.adoptedBy(displayId, h)) reattach()
        return when (HelperlessRouting.displayOwner(ledger, displayId, helper())) {
            ShellOwner.Helper -> helper() ?: inApp
            ShellOwner.InApp -> inApp
        }
    }

    // ---- display lifecycle ----

    /**
     * The app makes the screen (`app_owned`); the helper, if it is up, takes it over right away, and if not, when it comes.
     * After a refused opening the wish is the helper's own screen (`helper_owned`); if the helper cannot make it, the wish
     * goes back to the app's and the app's screen is made instead.
     */
    override fun createDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int {
        val h = currentHelper()
        if (h != null && wish.mode == DisplayMode.HelperOwned) {
            val id = try { h.createDisplay(surface, width, height, dpi) } catch (e: RemoteException) { -1 }
            if (id >= 0) {
                ledger.recordHelperOwned(id, h)
                // Review A item 6 / review B item 10: the helper makes its screen without the trusted flags when the shell
                // lacks ADD_TRUSTED_DISPLAY; the log says which it is (0 = no, 1 = yes, else unknown, as from an older helper).
                val trusted = when (runCatching { h.displayTrusted(id) }.getOrDefault(-1)) { 1 -> true; 0 -> false; else -> null }
                note("shell: display_mode helper_owned" + (if (preferTrusted) " cause=always_trusted" else "") +
                    " trusted=" + when (trusted) { true -> "yes"; false -> "no"; null -> "unknown" })
                return id
            }
            wish.refused()
            note("shell: display_mode app_owned cause=helper_display_refused")
        } else if (preferTrusted && h == null) {
            note("shell: display_mode app_owned cause=no_helper")
        }
        val id = inApp.createDisplay(surface, width, height, dpi)
        if (id >= 0) {
            ledger.record(id)
            reattach()
        } else note(
            "shell: app_display_refused ${inApp.lastCreateRefusal ?: "unknown"}" +
                inApp.createDiagnostics().entries.joinToString("") { " ${it.key}=${it.value}" },
        )
        return id
    }

    override fun adoptDisplay(displayId: Int): Boolean = false

    override fun releaseDisplay(displayId: Int) {
        // A screen the app made is the app's to release (the helper only forgets it); a helper owned one is the helper's.
        if (ledger.adoptedBy(displayId, helper())) runCatching { helper()?.releaseDisplay(displayId) }
        if (ledger.modeOf(displayId) != DisplayMode.HelperOwned) runCatching { inApp.releaseDisplay(displayId) }
        adoptPolicy.forget(displayId)
        ledger.forget(displayId)
    }

    override fun finishDisplay(displayId: Int, keep: Array<String>?, close: Array<String>?): Bundle? {
        val result = runCatching { on(displayId).finishDisplay(displayId, keep, close) }.getOrNull()
        if (ledger.modeOf(displayId) != DisplayMode.HelperOwned) runCatching { inApp.releaseDisplay(displayId) }
        ledger.forget(displayId)
        return result
    }

    override fun releaseAll() {
        helper()?.let { runCatching { it.releaseAll() } }
        inApp.releaseAll()
        ledger.clear()
    }

    override fun destroy() = inApp.releaseAll()

    // ---- calls on a display ----

    override fun startApp(displayId: Int, packageName: String): Int = on(displayId).startApp(displayId, packageName)
    override fun restartApp(displayId: Int, packageName: String): Int = on(displayId).restartApp(displayId, packageName)
    /**
     * Build 68 (diagnosis of 06/12): a copy that does not open says, in the link log, who answered (the helper or the
     * app's own route), on which screen (and how it was made) and with which code, instead of a bare copy_not_found.
     */
    override fun startAppInUser(displayId: Int, packageName: String, userId: Int, cold: Boolean): Int {
        val shell = on(displayId)
        val code = shell.startAppInUser(displayId, packageName, userId, cold)
        if (code != ShellService.START_OK && code != ShellService.START_OK_COLD_IGNORED) runCatching {
            note("shell: start_in_user $packageName@u$userId display=$displayId mode=${displayMode(displayId) ?: "unknown"} " +
                "shell=${if (shell === inApp) "in_app" else "helper"} helper=${if (helperUp()) "up" else "down"} code=$code")
        }
        return code
    }
    override fun startView(displayId: Int, action: String?, uri: String?, packageName: String?): Int =
        on(displayId).startView(displayId, action, uri, packageName)
    override fun startShare(displayId: Int, packageName: String, text: String): Int = on(displayId).startShare(displayId, packageName, text)
    override fun startSystemAction(displayId: Int, intent: Intent, asMika: PendingIntent?): Int =
        on(displayId).startSystemAction(displayId, intent, asMika)
    /**
     * Build 68: a screen this session did not make (the phone's own, display 0) is asked of the helper: the app sees no
     * tasks there (InAppShell answers -1). Before this, the build 67 escape check always read "nothing on the owner's
     * screen" and never brought WhatsApp back (05/12: open_app answered a bare `unavailable`).
     */
    override fun topTaskId(displayId: Int): Int =
        if (ledger.known(displayId)) on(displayId).topTaskId(displayId) else viaHelper("topTaskId") { it.topTaskId(displayId) }
    override fun topActivity(displayId: Int): String? = on(displayId).topActivity(displayId)
    override fun moveTask(taskId: Int, displayId: Int): Boolean = on(displayId).moveTask(taskId, displayId)
    override fun injectKey(displayId: Int, keyCode: Int): Boolean =
        if (keyCode == 10_001) inApp.injectKey(displayId, keyCode) else on(displayId).injectKey(displayId, keyCode)
    override fun injectTap(displayId: Int, x: Int, y: Int): Boolean = on(displayId).injectTap(displayId, x, y)
    override fun injectStroke(displayId: Int, xs: IntArray, ys: IntArray, times: LongArray): Boolean =
        on(displayId).injectStroke(displayId, xs, ys, times)
    override fun injectCtrlKey(displayId: Int, keyCode: Int): Int = on(displayId).injectCtrlKey(displayId, keyCode)
    override fun injectAsciiText(displayId: Int, taskId: Int, packageName: String, text: String): Int =
        on(displayId).injectAsciiText(displayId, taskId, packageName, text)
    override fun runSystemCommand(displayId: Int, command: String): Bundle = on(displayId).runSystemCommand(displayId, command)
    override fun virtualWindowProtection(displayId: Int): Int = on(displayId).virtualWindowProtection(displayId)

    // ---- who has an app: the helper sees its own displays, the app sees its own ----

    override fun displayOfPackage(packageName: String): Int {
        val seen = helper()?.let { runCatching { it.displayOfPackage(packageName) }.getOrDefault(-1) } ?: -1
        return if (seen >= 0) seen else inApp.displayOfPackage(packageName)
    }

    override fun displayOfPackageInUser(packageName: String, userId: Int): Int {
        val seen = helper()?.let { runCatching { it.displayOfPackageInUser(packageName, userId) }.getOrDefault(-1) } ?: -1
        return if (seen >= 0) seen else inApp.displayOfPackageInUser(packageName, userId)
    }

    // ---- calls that name no display ----

    override fun startAppOnMain(packageName: String): Int = viaHelper("startAppOnMain") { it.startAppOnMain(packageName) }
    override fun startAppOnMainInUser(packageName: String, userId: Int): Int =
        viaHelper("startAppOnMainInUser") { it.startAppOnMainInUser(packageName, userId) }
    override fun visibleOnMainScreen(packageName: String, userId: Int): Boolean = viaHelper("visibleOnMainScreen") { it.visibleOnMainScreen(packageName, userId) }
    override fun watchMainScreen(windowMs: Int): Int = viaHelper("watchMainScreen") { it.watchMainScreen(windowMs) }
    override fun mainArrivals(sinceUptimeMs: Long): Bundle? = viaHelper("mainArrivals") { it.mainArrivals(sinceUptimeMs) }
    override fun displayOfTask(taskId: Int): Int = viaHelper("displayOfTask") { it.displayOfTask(taskId) }
    override fun packageOfTask(taskId: Int): String? = viaHelper("packageOfTask") { it.packageOfTask(taskId) }
    override fun userOfTask(taskId: Int): Int = viaHelper("userOfTask") { it.userOfTask(taskId) }
    override fun setAudioMuted(packageName: String, muted: Boolean): Boolean = viaHelper("setAudioMuted") { it.setAudioMuted(packageName, muted) }
    override fun getAudioMode(packageName: String): String? = viaHelper("getAudioMode") { it.getAudioMode(packageName) }
    override fun setAudioMode(packageName: String, mode: String): Boolean = viaHelper("setAudioMode") { it.setAudioMode(packageName, mode) }
    override fun getAudioModeInUser(packageName: String, userId: Int): String? = viaHelper("getAudioModeInUser") { it.getAudioModeInUser(packageName, userId) }
    override fun setAudioMutedInUser(packageName: String, userId: Int, muted: Boolean): Boolean =
        viaHelper("setAudioMutedInUser") { it.setAudioMutedInUser(packageName, userId, muted) }
    override fun setAudioModeInUser(packageName: String, userId: Int, mode: String): Boolean =
        viaHelper("setAudioModeInUser") { it.setAudioModeInUser(packageName, userId, mode) }
    override fun musicVolumeState(): Bundle? = viaHelper("musicVolumeState") { it.musicVolumeState() }
    override fun mediaSessions(): Bundle? = viaHelper("mediaSessions") { it.mediaSessions() }
    override fun mediaPlayFromSearch(packageName: String, query: String): Int =
        viaHelper("mediaPlayFromSearch") { it.mediaPlayFromSearch(packageName, query) }
    override fun saveLinkRescue(data: ByteArray?): Boolean = viaHelper("saveLinkRescue") { it.saveLinkRescue(data) }
    override fun loadLinkRescue(): ByteArray? = viaHelper("loadLinkRescue") { it.loadLinkRescue() }
    override fun clearLinkRescue(): Boolean = viaHelper("clearLinkRescue") { it.clearLinkRescue() }
    override fun saveAdbKeyCopy(data: ByteArray?): Boolean = viaHelper("saveAdbKeyCopy") { it.saveAdbKeyCopy(data) }
    override fun loadAdbKeyCopy(): ByteArray? = viaHelper("loadAdbKeyCopy") { it.loadAdbKeyCopy() }
    override fun clearAdbKeyCopy(): Boolean = viaHelper("clearAdbKeyCopy") { it.clearAdbKeyCopy() }
    override fun lastStartNote(): String? = helper()?.let { h -> runCatching { h.lastStartNote() }.getOrNull() }
    override fun displayTrusted(displayId: Int): Int = helper()?.let { h -> runCatching { h.displayTrusted(displayId) }.getOrNull() } ?: -1
    override fun closeAppOnDisplay(displayId: Int, packageName: String, userId: Int): Bundle? =
        runCatching { on(displayId).closeAppOnDisplay(displayId, packageName, userId) }.getOrNull()
    override fun appPlaying(packageName: String, userId: Int): Int = helper()?.let { h -> runCatching { h.appPlaying(packageName, userId) }.getOrNull() } ?: -1
    override fun forceStopApp(packageName: String, userId: Int): Int =
        helper()?.let { h -> runCatching { h.forceStopApp(packageName, userId) }.getOrNull() } ?: ShellService.FORCE_STOP_ERROR
    override fun setClipText(text: String): Int = viaHelper("setClipText") { it.setClipText(text) }
    override fun restoreClip(): Boolean = viaHelper("restoreClip") { it.restoreClip() }
    override fun savedClipText(): String? = viaHelper("savedClipText") { it.savedClipText() }
    override fun restoreClipText(original: String, ours: String): Boolean = viaHelper("restoreClipText") { it.restoreClipText(original, ours) }
    override fun identity(): IntArray = viaHelper("identity") { it.identity() }
    override fun openDevtoolsSocket(name: String): ParcelFileDescriptor? = viaHelper("openDevtoolsSocket") { it.openDevtoolsSocket(name) }
    override fun listUsers(): String? = viaHelper("listUsers") { it.listUsers() }
    override fun listPackages(userId: Int): String? = viaHelper("listPackages") { it.listPackages(userId) }
    override fun isSystemPackage(packageName: String): Boolean = viaHelper("isSystemPackage") { it.isSystemPackage(packageName) }
    override fun runCommand(command: String): Bundle = viaHelper("runCommand") { it.runCommand(command) }
    override fun setRestoreWish(flags: Int) = viaHelper("setRestoreWish") { it.setRestoreWish(flags) }
    override fun appCopyUsers(): Bundle? = viaHelper("appCopyUsers") { it.appCopyUsers() }
    override fun wakeDevice(): Boolean = viaHelper("wakeDevice") { it.wakeDevice() }
    override fun dismissDeviceKeyguard(): Boolean = viaHelper("dismissDeviceKeyguard") { it.dismissDeviceKeyguard() }
    override fun enterDeviceCredential(kind: Int, credential: ByteArray): Boolean = viaHelper("enterDeviceCredential") { it.enterDeviceCredential(kind, credential) }
    override fun revealDeviceCredential(): Boolean = viaHelper("revealDeviceCredential") { it.revealDeviceCredential() }

    private companion object {
        const val TAG = "RoutedShell"
    }
}
