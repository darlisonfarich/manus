package com.wangzan101.mika.cap.phone.shell

import android.accessibilityservice.AccessibilityService
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.Surface
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.core.shell.DisplayLadder
import com.wangzan101.mika.core.shell.DisplayListingWatch
import com.wangzan101.mika.core.shell.HelperlessRouting
import com.wangzan101.mika.core.shell.HelperlessRouting.KeyPath
import com.wangzan101.mika.core.shell.RefusalWord
import com.wangzan101.mika.shell.IMikaShell

/**
 * The shell surface answered with the app's own public APIs, for when the shell-uid helper is not running
 * (no Wi-Fi debugging, rebooted, never started). No root, no debugging.
 *
 * What it really does: owns a virtual display (an ordinary app-owned one, not the helper's trusted one), opens an
 * app on it or on the main screen, tells who is on which screen from the accessibility windows, drives volume and
 * media through AudioManager and sends BACK through the accessibility global action when that is provably aimed at
 * the agent display. Everything the app cannot do honestly (arbitrary key injection, pasting, other users, task
 * moves) answers a conservative default; the caller turns those into an immediate `unavailable` naming the helper.
 *
 * Never throws for "not possible": defaults only, so no caller is left waiting.
 */
class InAppShell(private val context: Context) : IMikaShell.Stub(), AppShell {
    private val myUser = Process.myUid() / 100_000
    private val displays = HashMap<Int, VirtualDisplay>()

    private fun a11y(): ScreenAccessibility? = ScreenAccessibility.instance.value

    private fun own(displayId: Int): Boolean = synchronized(displays) { displayId in displays }

    /**
     * A screen this shell may work: one it made, or the phone's own screen when a session asks for it by id (build 58:
     * the Muse's hands on the phone's own screen, through the accessibility service). Calls naming the phone's screen
     * come only from such a session; everything else keeps working only on the screens this shell made.
     */
    private fun works(displayId: Int): Boolean = displayId == Display.DEFAULT_DISPLAY || own(displayId)

    // ---- virtual display ----

    /** Why the last [createDisplay] returned -1, as one fixed word; the host names it in the `unavailable` answer. */
    @Volatile override var lastCreateRefusal: String? = null
        private set

    /**
     * What the last [createDisplay] walk did, in fixed vocabulary, for the link's diagnostic line:
     * how many attempts the ladder made, which one was tried last (1-based), which rung it belonged
     * to and the refusal kind of the last attempt.
     */
    class CreateReport(val attempts: Int, val lastAttempt: Int, val rung: String?, val kind: String?)

    @Volatile var lastCreateReport: CreateReport? = null
        private set

    /** The create facts as diagnostic fields (`kind`, `rung`, `set`), fixed vocabulary only. */
    override fun createDiagnostics(): Map<String, String> = buildMap {
        val report = lastCreateReport ?: return@buildMap
        report.kind?.let { put("kind", it) }
        report.rung?.let { put("rung", it) }
        if (report.lastAttempt > 0) put("set", report.lastAttempt.toString())
    }

    /** The app made [displayId] and still holds it. */
    override fun holds(displayId: Int): Boolean = own(displayId)

    /**
     * Whether the display manager still lists a display this shell holds (`null` = could not ask). A screen the system
     * dropped (the user's own display reset, a vendor policy) is still in [displays] until released, so the session asks.
     * One "not listed" answer is not enough to call it gone: the list can lag right after creation or a configuration
     * change. The verdict comes from [DisplayListingWatch] (build 57, review M3): gone only after the screen has been
     * missing continuously for its grace, and only while the rebuild budget lasts — past the budget the screen is kept
     * and [rebuildCapped] says so, instead of the session destroying and rebuilding it in a loop.
     */
    override fun listed(displayId: Int): Boolean? {
        val manager = context.getSystemService(DisplayManager::class.java) ?: return null
        val present = runCatching { manager.displays.any { it.displayId == displayId } }.getOrNull() ?: return null
        return listingWatch.listed(displayId, present, SystemClock.uptimeMillis())
    }

    /** The rebuild budget is spent: unlisted screens are being kept, not rebuilt (see [DisplayListingWatch]). */
    override fun rebuildCapped(): Boolean = listingWatch.capped

    private val listingWatch = DisplayListingWatch()

    override fun createDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int {
        lastCreateRefusal = null
        lastCreateReport = null
        val manager = context.getSystemService(DisplayManager::class.java)
        if (manager == null) {
            lastCreateRefusal = "display_manager_missing"
            return -1
        }
        // The build-55 ladder, in the owner's order: the current flag sets at full resolution, a
        // smaller set still at full resolution, and half resolution only as the last resort. Each
        // refusal is recorded (kind + rung + set) and the ladder moves on by itself.
        val plan = DisplayLadder.plan(Build.VERSION.SDK_INT, width, height, dpi)
        var tried = 0
        val win = DisplayLadder.walk(plan) { attempt ->
            tried++
            var made: VirtualDisplay? = null
            try {
                val vd = manager.createVirtualDisplay(
                    "mika-agent-app", attempt.width, attempt.height, attempt.dpi, surface, attempt.flags,
                )
                if (vd == null) {
                    lastCreateRefusal = "display_create_refused"
                    lastCreateReport = CreateReport(plan.size, tried, attempt.tier, "display_refused_null")
                    -1
                } else {
                    made = vd
                    val id = vd.display.displayId
                    synchronized(displays) { displays[id] = vd }
                    Log.i(TAG, "app-owned display $id created, flags=0x${attempt.flags.toString(16)} rung=${attempt.tier}")
                    id
                }
            } catch (t: Throwable) {
                runCatching { made?.release() }
                lastCreateRefusal = "display_create_refused"
                lastCreateReport = CreateReport(
                    plan.size, tried, attempt.tier,
                    RefusalWord.of("display_refused", t.javaClass.simpleName),
                )
                Log.w(TAG, "createVirtualDisplay flags=0x${attempt.flags.toString(16)} rung=${attempt.tier} refused: ${t.javaClass.simpleName}")
                -1
            }
        }
        return win?.displayId ?: -1
    }

    /**
     * Build 60: gives [displayId] the [surface] to render into, or none (null: the system stops composing it; the apps on
     * it stay open). Only for a screen this shell made; false otherwise.
     */
    fun setDisplaySurface(displayId: Int, surface: Surface?): Boolean {
        val vd = synchronized(displays) { displays[displayId] } ?: return false
        return runCatching { vd.setSurface(surface); true }.getOrDefault(false)
    }

    /** The app keeps its own screens; only the helper takes screens over. */
    override fun adoptDisplay(displayId: Int): Boolean = false

    override fun releaseDisplay(displayId: Int) {
        listingWatch.forget(displayId)
        val vd = synchronized(displays) { displays.remove(displayId) } ?: return
        runCatching { vd.release() }
    }

    override fun releaseAll() {
        val all = synchronized(displays) { displays.values.toList().also { displays.clear() } }
        all.forEach { runCatching { it.release() } }
    }

    override fun destroy() = releaseAll()

    // Keeping apps behind the main screen needs task moves (helper). The app only releases its display; the system
    // closes the tasks with it (DESTROY_CONTENT_ON_REMOVAL) and the note says so.
    override fun finishDisplay(displayId: Int, keep: Array<String>?, close: Array<String>?): Bundle? {
        if (!own(displayId)) return null
        releaseDisplay(displayId)
        return Bundle().apply {
            putStringArray(AppsAfterTask.KEY_KEPT, emptyArray())
            putStringArray(AppsAfterTask.KEY_CLOSED, emptyArray())
            putString(AppsAfterTask.KEY_NOTE, AppsAfterTask.NOTE_MOVE_UNSUPPORTED)
        }
    }

    // ---- opening apps ----

    override fun startApp(displayId: Int, packageName: String): Int = launch(displayId, packageName, cold = false)

    // A cold start needs to kill the process, which only the helper may do: open normally and say the cold part was ignored.
    override fun restartApp(displayId: Int, packageName: String): Int =
        launch(displayId, packageName, cold = true).let { if (it == ShellService.START_OK) ShellService.START_OK_COLD_IGNORED else it }

    override fun startAppInUser(displayId: Int, packageName: String, userId: Int, cold: Boolean): Int = when {
        // Build 68 (diagnosis of 06/12): the app alone never opens another user; that is a missing helper screen, not a
        // missing copy (it used to read as copy_not_found while the copy was listed as usable).
        userId != myUser -> ShellService.START_COPY_NEEDS_HELPER
        cold -> restartApp(displayId, packageName)
        else -> startApp(displayId, packageName)
    }

    /**
     * Opening an app on the app's own virtual screen is not possible without the helper: the screen is not a trusted
     * display, so Android only lets an activity of another app start on it when that app declared it can be embedded
     * (or the caller holds ACTIVITY_EMBEDDING, which an ordinary app cannot). Build 56 tried PendingIntent and direct
     * starts anyway and never arrived; build 57 stops trying. The host answers an opening without the helper at once
     * (`helper_absent`) before it ever gets here; this is only the safety net.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun launch(displayId: Int, packageName: String, cold: Boolean): Int =
        // The phone's own screen is the one place an app may open other apps by itself (build 58).
        if (displayId == Display.DEFAULT_DISPLAY) startOnPhone(packageName) else ShellService.START_ERROR

    /**
     * Opens [packageName] on the phone's own screen from this app. Allowed while the accessibility service is bound (a
     * background-start exemption Android grants to it). Unlike [startAppOnMain] an app open on the agent's screen is no
     * obstacle here: a session on the phone's own screen holds no agent screen.
     */

    /** Build 94: ACTION_SETTINGS only when no LAUNCHER and this package is its resolved owner. */
    private fun mainLaunchIntent(packageName: String): Intent? =
        context.packageManager.getLaunchIntentForPackage(packageName) ?: run {
            val probe = Intent(android.provider.Settings.ACTION_SETTINGS)
            val owner = runCatching { context.packageManager.resolveActivity(probe, 0)?.activityInfo }.getOrNull()
            if (owner?.packageName == packageName)
                Intent(android.provider.Settings.ACTION_SETTINGS)
                    .setComponent(android.content.ComponentName(owner.packageName, owner.name)) else null
        }

    private fun startOnPhone(packageName: String): Int {
        // Build 95: in-app main route traced stage by stage (app uid, not helper 2000);
        // action/component only, never extras/data.
        Log.i(TAG, "build95 start stage=main_inapp_begin uid=${android.os.Process.myUid()} display=0 pkg=$packageName")
        val intent = mainLaunchIntent(packageName) ?: run {
            Log.w(TAG, "build95 start stage=main_inapp_not_found uid=${android.os.Process.myUid()} display=0 pkg=$packageName")
            return ShellService.START_NOT_FOUND
        }
        Log.i(TAG, "build95 start stage=main_inapp_resolved uid=${android.os.Process.myUid()} display=0 pkg=$packageName " +
            "action=${intent.action} component=${intent.component?.flattenToShortString()} flags=0x${intent.flags.toString(16)}")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        BackgroundLaunchTrace.note(context)
        return try {
            context.startActivity(intent)
            Log.i(TAG, "build95 start stage=main_inapp_ok uid=${android.os.Process.myUid()} display=0 pkg=$packageName")
            ShellService.START_OK
        } catch (t: Throwable) {
            Log.e(TAG, "build95 start stage=main_inapp_threw uid=${android.os.Process.myUid()} display=0 pkg=$packageName", t)
            ShellService.START_ERROR
        }
    }

    /** Starts [intent] on the phone's own screen; nothing able to open it is [ShellService.START_UNRESOLVED]. */
    private fun startIntentOnPhone(intent: Intent): Int {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        BackgroundLaunchTrace.note(context)
        return try {
            context.startActivity(intent)
            ShellService.START_OK
        } catch (_: android.content.ActivityNotFoundException) {
            ShellService.START_UNRESOLVED
        } catch (t: Throwable) {
            Log.w(TAG, "startActivity(${intent.action}) on the phone's screen failed: ${t.javaClass.simpleName}")
            ShellService.START_ERROR
        }
    }

    override fun startAppOnMainInUser(packageName: String, userId: Int): Int =
        // The app alone never opens another user (same rule as startAppInUser): that is the helper's job.
        if (userId != myUser) ShellService.START_COPY_NEEDS_HELPER else startAppOnMain(packageName)

    override fun startAppOnMain(packageName: String): Int {
        if (displayOfPackage(packageName) >= 0) return START_OPEN_ON_AGENT_DISPLAY
        val intent = mainLaunchIntent(packageName) ?: return ShellService.START_NOT_FOUND
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        BackgroundLaunchTrace.note(context)
        return try {
            context.startActivity(intent)
            ShellService.START_OK
        } catch (t: Throwable) {
            Log.w(TAG, "startActivity on main failed: ${t.javaClass.simpleName}")
            ShellService.START_ERROR
        }
    }

    // ---- who is where, from the accessibility windows ----

    /** The application windows on one display: who owns the readable ones, and how many have an unreadable root. */
    private class AppWindows(val packages: Set<String>, val unreadable: Int)

    private fun appWindowsOn(displayId: Int): AppWindows {
        val windows = runCatching { a11y()?.windowsOn(displayId) }.getOrNull().orEmpty()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val owners = windows.map { runCatching { it.root?.packageName?.toString() }.getOrNull() }
        return AppWindows(owners.filterNotNull().toSet(), owners.count { it == null })
    }

    /** Packages with a readable application window on [displayId]. */
    private fun appPackagesOn(displayId: Int): Set<String> = appWindowsOn(displayId).packages

    /** The user is using [packageName] on the main screen. Other users' copies are not visible to the app: false. */
    override fun visibleOnMainScreen(packageName: String, userId: Int): Boolean {
        if (userId != myUser) return false
        // Without the accessibility service nothing can be seen: say "in use", the cautious answer.
        if (a11y() == null) return true
        val main = appWindowsOn(Display.DEFAULT_DISPLAY)
        return HelperlessRouting.inUseOnMain(packageName, main.packages, main.unreadable)
    }

    override fun displayOfPackage(packageName: String): Int {
        val ids = synchronized(displays) { displays.keys.toList() }
        return ids.firstOrNull { packageName in appPackagesOn(it) } ?: -1
    }

    override fun displayOfPackageInUser(packageName: String, userId: Int): Int =
        if (userId == myUser) displayOfPackage(packageName) else -1

    // Task bookkeeping belongs to the activity manager: the caller falls back to the accessibility windows.
    override fun topTaskId(displayId: Int): Int = -1
    override fun packageOfTask(taskId: Int): String? = null
    override fun displayOfTask(taskId: Int): Int = -1
    override fun userOfTask(taskId: Int): Int = -1
    override fun topActivity(displayId: Int): String? = null
    override fun moveTask(taskId: Int, displayId: Int): Boolean = false
    override fun watchMainScreen(windowMs: Int): Int = -1
    override fun mainArrivals(sinceUptimeMs: Long): Bundle? = null

    /**
     * The window manager's secure-window verdict is not available to an app, so it is derived from what the app sees
     * (see [HelperlessRouting.appWindowVerdict]): windows on the display = clear, none = empty, no accessibility
     * service = unknown (fail-closed). Reporting "unknown" always made every read and action fail once the display
     * existed. Not claimed for displays this shell did not create.
     */
    override fun virtualWindowProtection(displayId: Int): Int {
        if (!works(displayId)) return HelperlessRouting.VERDICT_UNKNOWN
        val service = a11y()
        val count = runCatching { service?.windowsOn(displayId)?.size }.getOrNull()
        return HelperlessRouting.appWindowVerdict(accessibilityUp = service != null && count != null, windowCount = count ?: 0)
    }

    // ---- keys ----

    override fun injectKey(displayId: Int, keyCode: Int): Boolean {
        if (!works(displayId) && keyCode != 10_001) return false
        return when (HelperlessRouting.keyPath(keyCode, helperUp = false, sdk = Build.VERSION.SDK_INT)) {
            KeyPath.AppAudio -> audioKey(keyCode)
            KeyPath.AppGlobalBack -> globalBack(displayId)
            KeyPath.AppGlobalDpad -> globalDpad(displayId, keyCode)
            KeyPath.AppGlobalAction -> globalKeyAction(displayId, keyCode)
            KeyPath.AppImeEnter -> imeEnter(displayId)
            KeyPath.AppImeKey -> imeKey(displayId, keyCode)
            else -> {
                Log.w(TAG, "key $keyCode needs the helper")
                false
            }
        }
    }

    private fun audioKey(keyCode: Int): Boolean {
        val audio = context.getSystemService(AudioManager::class.java) ?: return false
        return runCatching {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
                KeyEvent.KEYCODE_VOLUME_DOWN -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
                KeyEvent.KEYCODE_VOLUME_MUTE -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, 0)
                else -> {
                    val now = System.currentTimeMillis()
                    audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
                    audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
                }
            }
            true
        }.getOrElse {
            Log.w(TAG, "audio key $keyCode failed: ${it.javaClass.simpleName}")
            false
        }
    }

    /** Whether a global BACK would provably land on the agent display now (see [HelperlessRouting.backIsSafe]). */
    override fun canGoBack(displayId: Int): Boolean {
        val service = a11y() ?: return false
        fun active(id: Int) = runCatching { service.windowsOn(id).any { it.isActive || it.isFocused } }.getOrDefault(false)
        // On the phone's own screen BACK always lands where the hands are working.
        if (displayId == Display.DEFAULT_DISPLAY) return true
        return own(displayId) && HelperlessRouting.backIsSafe(active(displayId), active(Display.DEFAULT_DISPLAY))
    }

    private fun globalBack(displayId: Int): Boolean {
        val service = a11y() ?: return false
        if (!canGoBack(displayId)) return false
        return runCatching { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }.getOrDefault(false)
    }

    /** D-pad through the accessibility global action (Android 13+), only under the same focus proof as BACK. */
    private fun globalDpad(displayId: Int, keyCode: Int): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        val service = a11y() ?: return false
        if (!canGoBack(displayId)) return false
        val action = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> AccessibilityService.GLOBAL_ACTION_DPAD_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> AccessibilityService.GLOBAL_ACTION_DPAD_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> AccessibilityService.GLOBAL_ACTION_DPAD_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT
            KeyEvent.KEYCODE_DPAD_CENTER -> AccessibilityService.GLOBAL_ACTION_DPAD_CENTER
            else -> return false
        }
        return runCatching { service.performGlobalAction(action) }.getOrDefault(false)
    }

    /**
     * ENTER without the helper (build 58): the keyboard's action (search, send, go) on the field that holds input focus
     * on [displayId], through ACTION_IME_ENTER. Only an editable focused field takes it; nothing else is pressed.
     */
    private fun imeEnter(displayId: Int): Boolean {
        val service = a11y() ?: return false
        val field = runCatching {
            service.windowsOn(displayId).firstNotNullOfOrNull { it.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }
        }.getOrNull() ?: return false
        if (!field.isEditable) return false
        return runCatching { field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) }.getOrDefault(false)
    }

    /**
     * An editing key without the helper (build 58, Android 13+): sent through the accessibility service's own input
     * method, only while an editable, non-password field holds input focus on [displayId] (the connection goes to
     * whatever field is focused, so the check keeps the key on this screen).
     */
    private fun imeKey(displayId: Int, keyCode: Int): Boolean {
        val service = a11y() ?: return false
        val field = runCatching {
            service.windowsOn(displayId).firstNotNullOfOrNull { it.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }
        }.getOrNull() ?: return false
        if (!field.isEditable || field.isPassword) return false
        val connection = service.inputConnection() ?: return false
        val now = SystemClock.uptimeMillis()
        return runCatching {
            connection.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            connection.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
            true
        }.getOrDefault(false)
    }

    /** Android global navigation actions are allowed only when this agent display alone owns focus. */
    private fun globalKeyAction(displayId: Int, keyCode: Int): Boolean {
        val action = when (keyCode) {
            KeyEvent.KEYCODE_HOME -> HelperlessRouting.GlobalAction.HOME
            KeyEvent.KEYCODE_APP_SWITCH -> HelperlessRouting.GlobalAction.RECENTS
            KeyEvent.KEYCODE_NOTIFICATION -> HelperlessRouting.GlobalAction.NOTIFICATIONS
            KeyEvent.KEYCODE_SLEEP -> HelperlessRouting.GlobalAction.LOCK_SCREEN
            KeyEvent.KEYCODE_SYSRQ -> HelperlessRouting.GlobalAction.TAKE_SCREENSHOT
            10_001 -> HelperlessRouting.GlobalAction.QUICK_SETTINGS
            else -> return false
        }
        return performGlobalAction(displayId, action)
    }

    /** Shared route for the accessibility actions (including QUICK_SETTINGS for future direct callers). */
    private fun performGlobalAction(displayId: Int, action: HelperlessRouting.GlobalAction): Boolean {
        val service = a11y() ?: return false
        fun active(id: Int) = runCatching { service.windowsOn(id).any { it.isActive || it.isFocused } }.getOrDefault(false)
        // On the phone's own screen every global action is aimed at the screen the hands work (build 58).
        if (displayId != Display.DEFAULT_DISPLAY &&
            !HelperlessRouting.globalActionIsSafe(action, active(displayId), active(Display.DEFAULT_DISPLAY))) return false
        val platformAction = when (action) {
            HelperlessRouting.GlobalAction.HOME -> AccessibilityService.GLOBAL_ACTION_HOME
            HelperlessRouting.GlobalAction.RECENTS -> AccessibilityService.GLOBAL_ACTION_RECENTS
            HelperlessRouting.GlobalAction.NOTIFICATIONS -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            HelperlessRouting.GlobalAction.QUICK_SETTINGS -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            HelperlessRouting.GlobalAction.LOCK_SCREEN -> if (Build.VERSION.SDK_INT >= 28) AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN else return false
            HelperlessRouting.GlobalAction.TAKE_SCREENSHOT -> if (Build.VERSION.SDK_INT >= 28) AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT else return false
        }
        return runCatching { service.performGlobalAction(platformAction) }.getOrDefault(false)
    }

    override fun musicVolumeState(): Bundle? = runCatching {
        val audio = context.getSystemService(AudioManager::class.java)
        Bundle().apply {
            putInt("current", audio.getStreamVolume(AudioManager.STREAM_MUSIC))
            putInt("max", audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
            putBoolean("muted", audio.isStreamMute(AudioManager.STREAM_MUSIC))
        }
    }.getOrNull()

    /** Build 64: other apps' media sessions are only listed by the helper (shell); the app alone sees none. */
    override fun mediaSessions(): Bundle? = null
    override fun mediaPlayFromSearch(packageName: String, query: String): Int = 2

    /** Build 65: the copy that outlives uninstalling lives with the helper (shell); the app alone keeps none. */
    override fun saveLinkRescue(data: ByteArray?): Boolean = false
    override fun loadLinkRescue(): ByteArray? = null
    override fun clearLinkRescue(): Boolean = false
    // Build 66: only the shell helper keeps the adb key copy (outside the app's data); the app alone has nowhere to keep it.
    override fun saveAdbKeyCopy(data: ByteArray?): Boolean = false
    override fun loadAdbKeyCopy(): ByteArray? = null
    override fun clearAdbKeyCopy(): Boolean = false
    override fun lastStartNote(): String? = null
    override fun displayTrusted(displayId: Int): Int = 0
    // Build 74: removing another app's task, reading who plays and stopping an app are the helper's (shell) rights. Without it
    // phone.close_app releases the app's window, which destroys the app's screen with it (DESTROY_CONTENT_ON_REMOVAL).
    override fun closeAppOnDisplay(displayId: Int, packageName: String, userId: Int): Bundle? = null
    override fun appPlaying(packageName: String, userId: Int): Int = -1
    override fun forceStopApp(packageName: String, userId: Int): Int = ShellService.FORCE_STOP_ERROR

    // The accessibility gestures were already tried by the caller; raw injection is the helper's.
    override fun injectTap(displayId: Int, x: Int, y: Int): Boolean = false
    override fun injectStroke(displayId: Int, xs: IntArray, ys: IntArray, times: LongArray): Boolean = false
    override fun injectCtrlKey(displayId: Int, keyCode: Int): Int = AsciiTextKeys.NOT_SENT
    override fun injectAsciiText(displayId: Int, taskId: Int, packageName: String, text: String): Int = AsciiTextKeys.NOT_SENT

    // ---- clipboard (pasting needs injected Ctrl+V, so there is nothing to set) ----

    override fun setClipText(text: String): Int = ShellService.CLIP_FAILED
    override fun restoreClip(): Boolean = true
    override fun savedClipText(): String? = null
    override fun restoreClipText(original: String, ours: String): Boolean = true

    // ---- audio app-ops, users, setup commands, device credentials: shell privileges ----

    override fun setAudioMuted(packageName: String, muted: Boolean): Boolean = false
    override fun getAudioMode(packageName: String): String? = null
    override fun setAudioMode(packageName: String, mode: String): Boolean = false
    override fun getAudioModeInUser(packageName: String, userId: Int): String? = null
    override fun setAudioMutedInUser(packageName: String, userId: Int, muted: Boolean): Boolean = false
    override fun setAudioModeInUser(packageName: String, userId: Int, mode: String): Boolean = false

    override fun isSystemPackage(packageName: String): Boolean = runCatching {
        context.packageManager.getApplicationInfo(packageName, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0
    }.getOrDefault(false)

    override fun listUsers(): String? = null
    override fun listPackages(userId: Int): String? = null
    override fun appCopyUsers(): Bundle? = null

    // Links, shares and system pages open only on the phone's own screen (build 58), under the helper's same rules.
    override fun startView(displayId: Int, action: String?, uri: String?, packageName: String?): Int {
        if (displayId != Display.DEFAULT_DISPLAY) return ShellService.START_ERROR
        ShellLinks.refuse(action, uri, packageName)?.let { return it }
        val intent = Intent(action ?: Intent.ACTION_VIEW)
        uri?.let { intent.data = android.net.Uri.parse(it) }
        packageName?.let { intent.setPackage(it) }
        // A web-style link goes only to pages declared openable from links, never to an app's inner pages.
        if (action == null) intent.addCategory(Intent.CATEGORY_BROWSABLE)
        return startIntentOnPhone(intent)
    }

    override fun startShare(displayId: Int, packageName: String, text: String): Int {
        if (displayId != Display.DEFAULT_DISPLAY) return ShellService.START_ERROR
        return startIntentOnPhone(ShareIntent.of(packageName, text))
    }

    override fun startSystemAction(displayId: Int, intent: Intent, asMika: PendingIntent?): Int {
        if (displayId != Display.DEFAULT_DISPLAY) return ShellService.START_ERROR
        val own = intent.component?.className == SystemIntents.OWN_PAGE_CLASS && intent.component?.packageName == context.packageName
        if (!own && !SystemIntents.allowed(intent.action, intent.dataString)) return ShellService.START_INVALID_LINK
        return startIntentOnPhone(Intent(intent))
    }

    override fun runSystemCommand(displayId: Int, command: String): Bundle = needsHelperBundle()
    override fun runCommand(command: String): Bundle = needsHelperBundle()
    override fun openDevtoolsSocket(name: String): ParcelFileDescriptor? = null

    override fun identity(): IntArray = intArrayOf(Process.myUid(), Process.myPid())
    override fun setRestoreWish(flags: Int) = Unit
    override fun wakeDevice(): Boolean = com.wangzan101.mika.device.ScreenWakeup.wake(context)
    override fun dismissDeviceKeyguard(): Boolean = false
    override fun enterDeviceCredential(kind: Int, credential: ByteArray): Boolean = false
    override fun revealDeviceCredential(): Boolean = false

    private fun needsHelperBundle() = Bundle().apply {
        putInt("exitCode", -1)
        putString("output", "helper_required")
    }

    private companion object {
        const val TAG = "InAppShell"

        /** startAppOnMain: the app already has a task on an agent display (same code as the helper's). */
        const val START_OPEN_ON_AGENT_DISPLAY = 7
    }
}
