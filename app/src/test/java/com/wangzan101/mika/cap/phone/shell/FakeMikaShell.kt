package com.wangzan101.mika.cap.phone.shell

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.view.Surface
import com.wangzan101.mika.core.shell.DisplayListingWatch
import com.wangzan101.mika.shell.IMikaShell
import java.io.FileDescriptor

/**
 * A scripted shell for the [RoutedShell] JVM tests (build 57). One class plays both roles: as the app's own shell it
 * makes and holds screens and answers the listing through a REAL [DisplayListingWatch] fed by [systemLists] and the
 * test's clock; as the helper it answers [adoptDisplay] from [adoptAnswer] and makes screens of its own. Everything
 * the routing decisions never call throws, so a test that drifts onto an unscripted surface fails loudly.
 *
 * It implements [IMikaShell] directly instead of extending `IMikaShell.Stub`: the Stub constructor calls
 * `Binder.attachInterface`, which throws "not mocked" in plain unit tests (the SDK stubs). The binder it hands out is
 * a dead hand-written [IBinder] — nothing in the routing ever transacts on it.
 */
class FakeMikaShell(private val nowMs: () -> Long) : IMikaShell, AppShell {

    override fun asBinder(): IBinder = FakeBinder

    private object FakeBinder : IBinder {
        override fun getInterfaceDescriptor(): String = IMikaShell::class.java.name
        override fun pingBinder(): Boolean = true
        override fun isBinderAlive(): Boolean = true
        override fun queryLocalInterface(descriptor: String): android.os.IInterface? = null
        override fun dump(fd: FileDescriptor, args: Array<String>?) {}
        override fun dumpAsync(fd: FileDescriptor, args: Array<String>?) {}
        override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = false
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {}
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = false
    }
    /** Screens this shell made and still holds. */
    val held = sortedSetOf<Int>()

    /** The next id [createDisplay] hands out. */
    var nextDisplayId = 100

    /** When set, [createDisplay] refuses with this word (read back through [lastCreateRefusal]). */
    var createRefusal: String? = null

    /** The helper role: whether taking a screen over succeeds. */
    var adoptAnswer: (Int) -> Boolean = { true }

    /** Every adoption attempt, in order. */
    val adoptCalls = mutableListOf<Int>()

    /** The app role: whether the display manager lists this shell's screens right now. */
    var systemLists = true

    private val watch = DisplayListingWatch()

    override fun createDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int {
        createRefusal?.let { return -1 }
        val id = nextDisplayId++
        held += id
        return id
    }

    override fun releaseDisplay(displayId: Int) {
        held -= displayId
        watch.forget(displayId)
    }

    override fun releaseAll() {
        held.clear()
    }

    override fun destroy() = releaseAll()

    override fun adoptDisplay(displayId: Int): Boolean {
        adoptCalls += displayId
        return adoptAnswer(displayId)
    }

    // ---- AppShell facts ----

    override fun holds(displayId: Int): Boolean = displayId in held

    override fun listed(displayId: Int): Boolean? = watch.listed(displayId, systemLists, nowMs())

    override fun rebuildCapped(): Boolean = watch.capped

    override fun canGoBack(displayId: Int): Boolean = false

    override var lastCreateRefusal: String?
        get() = createRefusal
        set(value) { createRefusal = value }

    override fun createDiagnostics(): Map<String, String> = emptyMap()

    // ---- the rest of the surface: not scripted ----

    private fun unused(): Nothing = throw UnsupportedOperationException("fake shell: not scripted")

    override fun startApp(displayId: Int, packageName: String): Int = unused()
    override fun restartApp(displayId: Int, packageName: String): Int = unused()
    override fun startAppInUser(displayId: Int, packageName: String, userId: Int, cold: Boolean): Int = unused()
    override fun startView(displayId: Int, action: String?, uri: String?, packageName: String?): Int = unused()
    override fun startShare(displayId: Int, packageName: String, text: String): Int = unused()
    override fun startSystemAction(displayId: Int, intent: Intent, asMika: PendingIntent?): Int = unused()
    /** The top task per display, as a test sets it; -1 elsewhere. */
    val topTasks = mutableMapOf<Int, Int>()
    override fun topTaskId(displayId: Int): Int = topTasks[displayId] ?: -1
    override fun topActivity(displayId: Int): String? = unused()
    override fun moveTask(taskId: Int, displayId: Int): Boolean = unused()
    override fun injectKey(displayId: Int, keyCode: Int): Boolean = unused()
    override fun injectTap(displayId: Int, x: Int, y: Int): Boolean = unused()
    override fun injectStroke(displayId: Int, xs: IntArray, ys: IntArray, times: LongArray): Boolean = unused()
    override fun injectCtrlKey(displayId: Int, keyCode: Int): Int = unused()
    override fun injectAsciiText(displayId: Int, taskId: Int, packageName: String, text: String): Int = unused()
    override fun runSystemCommand(displayId: Int, command: String): Bundle = unused()
    override fun virtualWindowProtection(displayId: Int): Int = unused()
    override fun displayOfPackage(packageName: String): Int = -1
    override fun displayOfPackageInUser(packageName: String, userId: Int): Int = -1
    override fun startAppOnMain(packageName: String): Int = unused()
    override fun startAppOnMainInUser(packageName: String, userId: Int): Int = unused()
    override fun visibleOnMainScreen(packageName: String, userId: Int): Boolean = unused()
    override fun watchMainScreen(windowMs: Int): Int = unused()
    override fun mainArrivals(sinceUptimeMs: Long): Bundle? = unused()
    override fun finishDisplay(displayId: Int, keep: Array<String>?, close: Array<String>?): Bundle? = unused()
    override fun displayOfTask(taskId: Int): Int = unused()
    override fun packageOfTask(taskId: Int): String? = unused()
    override fun userOfTask(taskId: Int): Int = unused()
    override fun setAudioMuted(packageName: String, muted: Boolean): Boolean = unused()
    override fun getAudioMode(packageName: String): String? = unused()
    override fun setAudioMode(packageName: String, mode: String): Boolean = unused()
    override fun getAudioModeInUser(packageName: String, userId: Int): String? = unused()
    override fun setAudioMutedInUser(packageName: String, userId: Int, muted: Boolean): Boolean = unused()
    override fun setAudioModeInUser(packageName: String, userId: Int, mode: String): Boolean = unused()
    override fun musicVolumeState(): Bundle? = unused()
    override fun mediaSessions(): Bundle? = unused()
    override fun mediaPlayFromSearch(packageName: String, query: String): Int = unused()
    override fun saveLinkRescue(data: ByteArray?): Boolean = unused()
    override fun loadLinkRescue(): ByteArray? = unused()
    override fun clearLinkRescue(): Boolean = unused()
    override fun saveAdbKeyCopy(data: ByteArray?): Boolean = unused()
    override fun loadAdbKeyCopy(): ByteArray? = unused()
    override fun lastStartNote(): String? = null
    override fun displayTrusted(displayId: Int): Int = -1
    override fun closeAppOnDisplay(displayId: Int, packageName: String, userId: Int): android.os.Bundle? = null
    override fun appPlaying(packageName: String, userId: Int): Int = -1
    override fun forceStopApp(packageName: String, userId: Int): Int = 3
    override fun clearAdbKeyCopy(): Boolean = unused()
    override fun setClipText(text: String): Int = unused()
    override fun restoreClip(): Boolean = unused()
    override fun savedClipText(): String? = unused()
    override fun restoreClipText(original: String, ours: String): Boolean = unused()
    override fun identity(): IntArray = unused()
    override fun openDevtoolsSocket(name: String): ParcelFileDescriptor? = unused()
    override fun listUsers(): String? = unused()
    override fun listPackages(userId: Int): String? = unused()
    override fun isSystemPackage(packageName: String): Boolean = unused()
    override fun runCommand(command: String): Bundle = unused()
    override fun setRestoreWish(flags: Int) = unused()
    override fun appCopyUsers(): Bundle? = unused()
    override fun wakeDevice(): Boolean = unused()
    override fun dismissDeviceKeyguard(): Boolean = unused()
    override fun enterDeviceCredential(kind: Int, credential: ByteArray): Boolean = unused()
    override fun revealDeviceCredential(): Boolean = unused()
}
