package com.wangzan101.mika.cap.phone.shell

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.AppOpsManager
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.PersistableBundle
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.os.UserManager
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.wangzan101.mika.core.shell.DevtoolsSocket
import com.wangzan101.mika.core.shell.HelperStateFiles
import com.wangzan101.mika.core.shell.MediaSessionDump
import com.wangzan101.mika.core.uistate.AppCopies
import com.wangzan101.mika.core.uistate.PressKeys
import java.io.File
import java.io.ByteArrayOutputStream
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess
import com.wangzan101.mika.shell.IMikaShell

/**
 * 以 shell 身份(uid 2000)常驻,持有 Agent 的虚拟屏,跑在内置助手进程([HelperMain])里。
 * 进程结束时虚拟屏及其上的 App 一并销毁,所以必须常驻而不是一次性命令。
 *
 * 隐藏接口一律反射调用,反射失败时退回到同等效果的 shell 命令。
 */
class ShellService(
    /** 只接受这个 uid(Mika)的调用。 */
    private val allowedUid: Int,
    /** 静音记录放的目录;shell 身份能写的位置。 */
    stateDir: File = File("/data/local/tmp"),
    /**
     * Build 66: the package this helper serves; it names the shell-only copies (see [HelperStateFiles]). Null or not a
     * valid package name: those copies are refused rather than shared under one name with another package.
     */
    servedPackage: String? = null,
) : IMikaShell.Stub() {
    private val context: Context = ShellContext.create()
    private val displays = HashMap<Int, VirtualDisplay>()
    /**
     * Virtual displays the APP made and owns (build 57: the app owns its screen; this process only launches apps on it and
     * injects input). A screen is listed here only after [adoptDisplay] checked who made it. Guarded by [displays].
     */
    private val adopted = HashSet<Int>()
    private var orientationWatch: DisplayOrientationWatch? = null
    private val requestedOrientations = ConcurrentHashMap<Int, Int>()
    /** 被静音的包 → 静音前的 PLAY_AUDIO 模式("default" 表示原先未设置),落在 [stateDir] 里,进程被杀后下次启动接着恢复。 */
    private val muted = AudioMuteLedger(File(stateDir, "mika_audio_mute_$allowedUid"))
    /** Mika 所在的用户:本来那份 App 装在这里;别的用户里的是另一份(分身、工作资料)。 */
    private val myUser = allowedUid / PER_USER_RANGE

    // 不能用 getSystemService:那样拿到的 DisplayManager 绑的是系统上下文,包名与 shell uid 对不上
    @SuppressLint("PrivateApi")
    private val displayManager: DisplayManager =
        DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(context)

    // 剪贴板要以 shell 包名访问(系统只对来自 shell 的剪贴板认「不弹已复制浮层」的标记);读取绕开 ClipboardManager 里 shell 进程走不通的 Settings 查询
    private val clipboard = ShellClipboard(context)
    private val clipLock = Any()
    /** 查占用和启动之间不能插进另一个任务的启动:两个任务同时开同一个 App 时只有一个能成。 */
    private val launchLock = Any()
    /** setClipText 之前用户的剪贴板(null 表示原先确实是空的,读不到的不会换出);[clipSaved] 为 false 表示没有待还原的。 */
    private var savedClip: ClipData? = null
    private var clipSaved = false
    /** Mika 最后放进去的文字;还原前据此判断剪贴板还是不是 Mika 的(用户中途复制了别的就不动)。 */
    private var ourText: String? = null

    private val taskManager: Any by lazy {
        Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
    }

    override fun createDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int = try {
        createVirtualDisplay(surface, width, height, dpi, trusted = true)
    } catch (t: Throwable) {
        if (!retryWithoutTrust(t)) {
            Log.e(TAG, "createDisplay failed", t)
            -1
        } else {
            // shell 没有 ADD_TRUSTED_DISPLAY 时(有的系统不给):去掉只对可信屏可用的几项再建一次。
            // 退回后这块屏没有自己的焦点,自检页读它的标志会报「own focus no」并给出主屏焦点可能受影响的提示(Advice.FocusShared)。
            Log.w(TAG, "createDisplay without trusted display flags, retrying", t)
            try {
                createVirtualDisplay(surface, width, height, dpi, trusted = false)
            } catch (t: Throwable) {
                Log.e(TAG, "createDisplay failed", t)
                -1
            }
        }
    }

    private fun createVirtualDisplay(surface: Surface, width: Int, height: Int, dpi: Int, trusted: Boolean): Int {
        val flags = displayFlags(Build.VERSION.SDK_INT, trusted)
        Log.i(TAG, "build95 createVirtualDisplay uid=${Process.myUid()} sdk=${Build.VERSION.SDK_INT} trustedAttempt=$trusted flags=0x${flags.toString(16)}")
        val vd = displayManager.createVirtualDisplay("mika-agent", width, height, dpi, surface, flags)
        Log.i(TAG, "build95 createVirtualDisplay ok display=${vd.display.displayId} displayFlags=0x${vd.display.flags.toString(16)} trusted=${vd.display.flags and DISPLAY_FLAG_TRUSTED != 0}")
        val id = vd.display.displayId
        synchronized(displays) { displays[id] = vd }
        setFullscreenWindowingMode(id)
        ensureOrientationWatch()
        setImePolicy(id)
        if (DisplayAwake.needed(flags, FLAG_OWN_DISPLAY_GROUP, displayGroup(id))) awake.start(id)
        return id
    }

    /** 自成一组的虚拟屏一直不睡,见 [DisplayAwake]。 */
    private val awake by lazy {
        val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "mika-display-awake").apply { isDaemon = true } }
        DisplayAwake(::pokeDisplay) { r ->
            val f = timer.scheduleWithFixedDelay(r, 0, DisplayAwake.PERIOD_MS, TimeUnit.MILLISECONDS)
            return@DisplayAwake { f.cancel(false) }
        }
    }

    /** IPowerManager 和它按屏报用户操作的方法;拿不到为 null(只记一次,屏照常用,只是没人替它续亮)。 */
    @get:SuppressLint("PrivateApi")
    private val userActivity: Pair<Any, Method>? by lazy {
        runCatching {
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "power")
            val power = Class.forName("android.os.IPowerManager\$Stub").getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)!!
            power to (DisplayAwake.userActivityMethod(power.javaClass) ?: error("no per-display userActivity"))
        }.onFailure { Log.w(TAG, "display keep-awake unavailable: ${it.message}") }.getOrNull()
    }

    private fun pokeDisplay(displayId: Int): Boolean {
        val (power, method) = userActivity ?: return false
        return try {
            method.invoke(power, displayId, SystemClock.uptimeMillis(), DisplayAwake.EVENT_TOUCH, 0)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "userActivity failed, display keep-awake off", t)
            false
        }
    }

    /** 这块屏所在的显示组(DisplayInfo.displayGroupId,隐藏字段);读不到为 null。 */
    @SuppressLint("PrivateApi")
    private fun displayGroup(displayId: Int): Int? = runCatching {
        val global = Class.forName("android.hardware.display.DisplayManagerGlobal").getMethod("getInstance").invoke(null)!!
        val info = global.javaClass.getMethod("getDisplayInfo", Int::class.java).invoke(global, displayId)!!
        info.javaClass.getField("displayGroupId").getInt(info)
    }.getOrNull()

    /** 只往这个服务自己建的虚拟屏上启动,调用方传错屏号(比如主屏)也不会打扰用户。 */
    private fun ownDisplay(displayId: Int): Boolean = synchronized(displays) { displayId in displays || displayId in adopted }

    /** Every screen this process acts on: the ones it made and the ones it was handed by the app. */
    private fun actedDisplays(): Set<Int> = synchronized(displays) { displays.keys + adopted }

    /**
     * The app made this virtual display and hands it over: this process may now launch apps on it and inject input into it.
     * Only a virtual display (never the main one) whose creator is the app's own uid is taken; anything else is refused,
     * so the app cannot make this process act on the user's screen or on another app's display.
     */
    override fun adoptDisplay(displayId: Int): Boolean {
        if (displayId <= Display.DEFAULT_DISPLAY) return false
        val info = displayInfo(displayId) ?: return false
        val type = runCatching { info.javaClass.getField("type").getInt(info) }.getOrNull()
        val owner = runCatching { info.javaClass.getField("ownerUid").getInt(info) }.getOrNull()
        if (type != TYPE_VIRTUAL || owner != allowedUid) {
            Log.w(TAG, "adoptDisplay refused: not a virtual display of the app")
            return false
        }
        synchronized(displays) { adopted += displayId }
        val group = displayGroup(displayId)
        // A screen of its own display group is kept awake by whoever can poke the power manager: this process.
        if (DisplayAwake.needed(FLAG_OWN_DISPLAY_GROUP, FLAG_OWN_DISPLAY_GROUP, group)) awake.start(displayId)
        ensureOrientationWatch()
        return true
    }

    @SuppressLint("PrivateApi")
    private fun displayInfo(displayId: Int): Any? = runCatching {
        val global = Class.forName("android.hardware.display.DisplayManagerGlobal").getMethod("getInstance").invoke(null)!!
        global.javaClass.getMethod("getDisplayInfo", Int::class.java).invoke(global, displayId)
    }.getOrNull()

    override fun releaseDisplay(displayId: Int) {
        awake.stop(displayId)
        // 锁里只摘下来,关监听(binder)和放屏在锁外做。交来的屏(adopted)只是不再代它动手:屏是 App 的,由 App 放
        val (vd, watch) = synchronized(displays) {
            adopted.remove(displayId)
            displays.remove(displayId) to (if (displays.isEmpty() && adopted.isEmpty()) orientationWatch.also { orientationWatch = null } else null)
        }
        watch?.close()
        if (watch != null) requestedOrientations.clear()
        vd?.release()
    }

    /**
     * STEAL_TOP_FOCUS_DISABLED 保住主屏焦点,但有的系统因此不再采纳后台 Activity 的转屏请求。
     * 有 Mika 的屏时开一个方向监听,只纠正自己这块屏的方向,保留原来的焦点隔离。
     * 监听在锁外建(注册要走 binder);两次建屏同时进来时只留一个,多出来的关掉。
     */
    private fun ensureOrientationWatch() {
        if (Build.VERSION.SDK_INT < 34 || synchronized(displays) { orientationWatch != null }) return
        val watch = runCatching {
            DisplayOrientationWatch(
                taskManager,
                active = { synchronized(displays) { displays.isNotEmpty() || adopted.isNotEmpty() } },
                onRequestedOrientation = { taskId, orientation -> requestedOrientations[taskId] = orientation },
                onTaskRemoved = { taskId -> requestedOrientations.remove(taskId) },
                sync = ::syncDisplayOrientations,
            )
        }.onFailure { Log.w(TAG, "display orientation watcher unavailable", it) }.getOrNull() ?: return
        val spare = synchronized(displays) {
            if (orientationWatch == null && (displays.isNotEmpty() || adopted.isNotEmpty())) { orientationWatch = watch; null } else watch
        }
        spare?.close()
    }

    /**
     * 按各屏最上面任务的应用窗口比例纠正屏方向。锁里只拍一份屏的快照;
     * 查任务、读字段、freezeDisplayRotation 和退回的 `wm` 命令都在锁外,不挡建屏、放屏和启动。
     */
    @SuppressLint("PrivateApi")
    private fun syncDisplayOrientations() {
        val ours = synchronized(displays) { displays.toMap() }
        if (ours.isEmpty()) return
        val top = allTasks().groupBy { TASK_INFO.getField("displayId").getInt(it) }
        for ((id, vd) in ours) runCatching {
            val task = top[id]?.firstOrNull() ?: return@runCatching
            val taskId = TASK_INFO.getField("taskId").getInt(task)
            val compat = runCatching { TASK_INFO.getField("appCompatTaskInfo").get(task) }.getOrNull() ?: task
            val cls = compat.javaClass
            // 安卓 15 起另有明确的 letterbox 标志;14 的宽高只在部分 letterbox 模式下填充。
            if (runCatching { cls.getField("topActivityBoundsLetterboxed").getBoolean(compat) }.getOrDefault(true).not()) return@runCatching
            val width = runCatching { cls.getField("topActivityLetterboxWidth").getInt(compat) }.getOrDefault(0)
            val height = runCatching { cls.getField("topActivityLetterboxHeight").getInt(compat) }.getOrDefault(0)
            val display = vd.display
            val mode = display.mode
            val rotation = DisplayOrientation.rotation(
                mode.physicalWidth, mode.physicalHeight, display.rotation, width, height,
                requestedOrientations[taskId] ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
            ) ?: return@runCatching
            // 快照之后这块屏可能已经放掉了
            if (!ownDisplay(id)) return@runCatching
            val ok = runCatching {
                val wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null)!!
                val method = wm.javaClass.methods.first { it.name == "freezeDisplayRotation" }
                if (method.parameterTypes.size == 3) method.invoke(wm, id, rotation, "mika") else method.invoke(wm, id, rotation)
            }.isSuccess
            if (!ok) exec("wm", "user-rotation", "-d", "$id", "lock", "$rotation")
        }.onFailure { Log.w(TAG, "orientation sync failed on display $id", it) }
    }

    /**
     * Build 89:用户在主屏用着这个 App 也不拒绝——可见/刚用过/在播的任务整个挪到 Mika 的屏(状态保留),
     * 主屏上只在后台的任务先关掉(和最近任务里划掉一样),见 [MainScreenClaim]。
     * 再解析启动入口(包里有些 Activity 是跳板,直接启动会立刻跳走、只在虚拟屏留下空任务),
     * 以 shell 包名调用 IActivityTaskManager.startActivityAsUser,带 ActivityOptions.setLaunchDisplayId。
     * 占用只看本来那份(Mika 所在用户里的):用户在主屏用着装在别的用户里的那份时,不挡这一份。
     */
    override fun startApp(displayId: Int, packageName: String): Int = start(displayId, packageName, myUser)

    /**
     * 在 [userId] 那份用户里启动 [packageName](见 [startApp]);占用只看这一份(包名 + 用户)。
     * [userId] 是 Mika 自己的用户时按原来的方式启动(USER_CURRENT、包管理器给的入口);别的用户先在那份用户里查启动入口,
     * 再以那份用户启动,接口不可用时退回 `am start --user`。
     */
    // Build 95 instrumentation only: one trace line per stage, no behaviour change.
    // Never log intent extras/data/URIs (may carry secrets); action/component/flags only.
    // Bounded ring so the agent can recover the trace via lastStartNote() (hint/link log)
    // without logcat access; lines carry no extras/data/URIs/secrets (see intentDesc).
    private val startTrace = ArrayDeque<String>()
    // Build 96: diagnostics must NEVER kill a launch. Every instrumentation helper below is
    // runCatching-wrapped end to end, and traceStart takes its extra as a lambda so even
    // evaluating the interpolated snapshot (agentWindowsDesc/tasksSeen/displayTrusted/...)
    // happens inside the guard, not at the call site before it.
    private fun traceStart(stage: String, displayId: Int, packageName: String, userId: Int, extra: () -> String = { "" }) {
        runCatching {
            val line = "build95 start stage=$stage uid=${Process.myUid()} pid=${Process.myPid()} " +
                "display=$displayId pkg=$packageName user=$userId" + runCatching { extra() }.getOrDefault(" extra_unreadable")
            runCatching { Log.i(TAG, line) }
            synchronized(startTrace) { startTrace.addLast(line); while (startTrace.size > 120) startTrace.removeFirst() }
        }
    }
    private fun traceMark(): Int = runCatching { synchronized(startTrace) { startTrace.size } }.getOrDefault(0)
    private fun appendTraceToNote(packageName: String, userId: Int, displayId: Int, mark: Int) {
        runCatching {
            val lines = synchronized(startTrace) { startTrace.drop(mark.coerceAtMost(startTrace.size)) }
            if (lines.isEmpty()) return@runCatching
            val base = startNote?.takeIf { it.startsWith("$packageName ") }
                ?: "$packageName user $userId display $displayId"
            startNote = base.take(200) + "; build95_trace=" + lines.joinToString(" | ").takeLast(1500) + "; note=" + base.drop(200).take(400)
        }
    }
    private fun intentDesc(intent: Intent?): String = runCatching {
        if (intent == null) "intent=null" else
            "intent{action=${intent.action} component=${intent.component?.flattenToShortString()} " +
            "pkg=${intent.`package`} categories=${intent.categories} flags=0x${intent.flags.toString(16)}}"
    }.getOrDefault("intent=unreadable")
    private fun agentWindowsDesc(): String = runCatching {
        actedDisplays().sorted().joinToString(",", "[", "]") { "display$it:${tasksSeen(it)}" }
    }.getOrDefault("[unreadable]")

    private fun start(displayId: Int, packageName: String, userId: Int, preResolved: Intent? = null, preRoute: LaunchRoute? = null): Int {
        // Real call stack + ATM task snapshot at the open_app instant (logcat: helper uid,
        // ShellService.start, ActivityTaskManager tasks). Stack is class/method only.
        val mark = traceMark()
        val stack = runCatching { Throwable().stackTrace.take(12).joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" } }.getOrDefault("")
        traceStart("begin", displayId, packageName, userId) {
            " preResolved=${preResolved != null} preRoute=$preRoute agentWindowsBefore=${agentWindowsDesc()} " +
            "mainTasks=[${tasksSeen(Display.DEFAULT_DISPLAY)}] displayTrusted=${displayTrusted(displayId)} stack=$stack" }
        val code = try {
            synchronized(launchLock) { startInner(displayId, packageName, userId, preResolved, preRoute) }
        } catch (t: Throwable) {
            Log.e(TAG, "build95 start stage=threw uid=${Process.myUid()} display=$displayId pkg=$packageName user=$userId " +
                "agentWindowsAfter=${agentWindowsDesc()}", t)
            traceStart("threw", displayId, packageName, userId) { " ex=${brief(t)}" }
            appendTraceToNote(packageName, userId, displayId, mark)
            throw t
        }
        traceStart("end", displayId, packageName, userId) {
            " code=$code agentWindowsAfter=${agentWindowsDesc()}" }
        appendTraceToNote(packageName, userId, displayId, mark)
        return code
    }

    private fun startInner(displayId: Int, packageName: String, userId: Int, preResolved: Intent? = null, preRoute: LaunchRoute? = null): Int = synchronized(launchLock) {
        startNote = null
        if (!ownDisplay(displayId)) {
            traceStart("refused_not_own_display", displayId, packageName, userId) { " actedDisplays=${actedDisplays()}" }
            return START_ERROR
        }
        traceStart("own_display_ok", displayId, packageName, userId)
        // Build 90: never claim/move/close (or launch over) the home/launcher task.
        if (isHomePackage(packageName)) {
            startNote = "$packageName user $userId display $displayId; refused: home/launcher is protected"
            Log.w(TAG, "refused to open home/launcher $packageName on display $displayId")
            return START_IN_USE_ON_MAIN
        }
        // Build 94: resolve the single launch intent ONCE, before claim/move/close (TOCTOU: the
        // route checked is the route launched). NOT_FOUND is still only enforced at launch time,
        // so a kept/moved task can resume without a launcher entry.
        val resolveNote = StringBuilder()
        val resolvedIntent = preResolved ?: launchIntent(packageName, userId, resolveNote)
            ?: settingsIntent(packageName, userId, resolveNote)
        val resolvedRoute = preRoute ?: LaunchRoute.decide(
            hasLauncher = resolvedIntent != null && resolvedIntent.action != android.provider.Settings.ACTION_SETTINGS,
            isSettingsOwner = resolvedIntent?.action == android.provider.Settings.ACTION_SETTINGS)
        traceStart("resolved", displayId, packageName, userId) {
            " route=$resolvedRoute ${intentDesc(resolvedIntent)} resolveNote=$resolveNote" }
        // Build 89: in use on the main screen never refuses. The claim says which of its tasks there are moved to
        // this window (visible / just used / playing, state intact) and which background ones are closed.
        // Unreadable main-screen state no longer fails closed either: try the opening anyway.
        val claim = try {
            if (onOtherOwnDisplay(listOf(packageName), displayId, userId)) { startNote = "$packageName user $userId display $displayId; start refused: in_use_by_other"; Log.w(TAG, "hint_cut stage=restart code=$START_IN_USE_BY_OTHER token=in_use_by_other note=1"); return START_IN_USE_BY_OTHER }
            mainScreenClaim(packageName, userId)
        } catch (t: Throwable) {
            Log.e(TAG, "cannot inspect main-screen tasks; opening anyway", t)
            MainScreenClaim(emptyList(), emptyList(), inUse = false)
        }
        traceStart("claim", displayId, packageName, userId) {
            " move=${claim.moveTaskIds} close=${claim.closeTaskIds} inUse=${claim.inUse}" }
        // 上次任务留下的那个任务还在主屏后面:整个挪回来,接着那一页做,不另开一个从头来
        traceStart("resume_kept_check", displayId, packageName, userId)
        if (resumeKept(displayId, packageName, userId)) {
            startNote = "$packageName user $userId display $displayId; resumed the task kept from the last run"
            return START_OK
        }
        val note = StringBuilder("$packageName user $userId display $displayId")
        try {
            // Move the in-use tasks over, close the background ones (a background task that will not close is
            // moved instead). An in-use task that will not move is NEVER closed as a fallback — that would kill
            // what the owner is looking at / just used / is playing: answer START_MAIN_TASK_STUCK and do not open
            // (opening would pull it to the front where it is; setLaunchDisplayId only places a new task).
            for (id in claim.moveTaskIds) {
                var moved = runCatching { moveTask(id, displayId) }.getOrDefault(false)
                if (moved) {
                    // moveRootTaskToDisplay reports no result: verify the task really left display 0.
                    var leftMain = false
                    repeat(10) {
                        if (leftMain) return@repeat
                        if (runCatching { displayOfTask(id) }.getOrDefault(Display.DEFAULT_DISPLAY) != Display.DEFAULT_DISPLAY) {
                            leftMain = true; return@repeat
                        }
                        Thread.sleep(100)
                    }
                    moved = leftMain
                }
                if (moved) synchronized(kept) { kept.remove(id) }
                note.append("; main screen: moved in-use task $id ok=$moved")
                if (!moved) {
                    Log.w(TAG, "main screen: in-use task $id of $packageName would not move; not closing it, not opening")
                    return START_MAIN_TASK_STUCK
                }
            }
            for (id in closeBackground(claim, packageName, displayId, note)) {
                val moved = runCatching { moveTask(id, displayId) }.getOrDefault(false)
                note.append("; moved stuck task $id ok=$moved")
                if (!moved) {
                    Log.w(TAG, "main screen: task $id of $packageName neither closed nor moved; not opening")
                    return START_MAIN_TASK_STUCK
                }
            }
            traceStart("pre_launch", displayId, packageName, userId) {
                " route=$resolvedRoute ${intentDesc(resolvedIntent)} agentWindows=${agentWindowsDesc()}" }
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
            note.append(resolveNote)
            val intent = resolvedIntent ?: run {
                traceStart("not_found", displayId, packageName, userId) { " route=$resolvedRoute" }
                return START_NOT_FOUND
            }
            if (resolvedRoute == LaunchRoute.ACTION_SETTINGS) {
                note.append("; route=action_settings(no_launcher)")
                return if (startDirect(displayId, packageName, userId, intent, options, note)) START_OK else startFailure(displayId)
            }
            intent.addFlags(AGENT_TASK_FLAGS)
            val component = intent.component
            if (userId != myUser && component != null) return startCopy(displayId, packageName, userId, intent, component, options, note)
            // Build 93 addendum: ACTION_SETTINGS only when LAUNCHER resolution is absent (above).
            // A generic launch failure must NOT retry via ACTION_SETTINGS: risk of double opening.
            if (startDirect(displayId, packageName, userId, intent, options, note)) {
                note.append("; route=launcher"); START_OK
            } else startFailure(displayId)
        } catch (t: Throwable) {
            // Build 68 (diagnosis of 06/12): an exception here used to cross the binder as a bare type, or none at all.
            note.append("; threw ${brief(t)}")
            Log.e(TAG, "start of $packageName in user $userId failed", t)
            return startFailure(displayId)
        } finally {
            startNote = note.toString()
        }
    }

    /** Build 68 (review A, item 5): what the last opening did on the owner's screen and which way a copy opened, for the link's log. */
    @Volatile private var startNote: String? = null

    override fun lastStartNote(): String? = startNote

    override fun displayTrusted(displayId: Int): Int = runCatching {
        val vd = synchronized(displays) { displays[displayId] } ?: return@runCatching -1
        if (runCatching { vd.display.flags and DISPLAY_FLAG_TRUSTED != 0 }.getOrDefault(false)) 1 else 0
    }.getOrDefault(-1)

    /**
     * Build 74 (phone.close_app): the agent closes ONE app of its windows, like swiping it away in recents, and only on its
     * own screen [displayId]: a task of the same copy anywhere else (the owner's main screen above all) is counted, never
     * touched. Under [launchLock], so no opening lands on the screen halfway.
     */
    override fun closeAppOnDisplay(displayId: Int, packageName: String, userId: Int): Bundle? = synchronized(launchLock) {
        if (!ownDisplay(displayId)) return null
        if (isHomePackage(packageName)) { // Build 90
            Log.w(TAG, "closeAppOnDisplay refused for home/launcher $packageName")
            return Bundle().apply { putInt("closed", 0); putInt("failed", 1); putInt("elsewhere", 0); putInt("mainTasks", 0); putInt("protected", 1) }
        }
        val user = if (userId < 0) myUser else userId
        var closed = 0
        var failed = 0
        var elsewhere = 0
        var onMain = 0
        try {
            val displayField = TASK_INFO.getField("displayId")
            val idField = TASK_INFO.getField("taskId")
            for (t in allTasks().filter { isCopy(it, packageName, user) }) {
                val on = displayField.getInt(t)
                if (on != displayId) {
                    elsewhere++
                    if (on == Display.DEFAULT_DISPLAY) onMain++
                    continue
                }
                val id = idField.getInt(t)
                if (runCatching { removeTask(id) }.getOrDefault(false)) {
                    closed++
                    synchronized(kept) { kept.remove(id) }
                    requestedOrientations.remove(id)
                } else failed++
            }
        } catch (t: Throwable) {
            Log.e(TAG, "closeAppOnDisplay: cannot inspect tasks", t)
            return Bundle().apply { putString("error", t.javaClass.simpleName) }
        }
        Log.i(TAG, "closeAppOnDisplay $packageName@u$user display=$displayId closed=$closed failed=$failed elsewhere=$elsewhere main=$onMain")
        Bundle().apply {
            putInt("closed", closed); putInt("failed", failed); putInt("elsewhere", elsewhere); putInt("mainTasks", onMain)
        }
    }

    /** Build 74: [packageName] in [userId] plays audio now (any started player of its uid): 1, 0, or -1 when unreadable. */
    override fun appPlaying(packageName: String, userId: Int): Int = try {
        val user = if (userId < 0) myUser else userId
        val playing = playingUids()
        when {
            playing == null -> -1
            playing.any { (uid, owners) -> uid / PER_USER_RANGE == user && packageName in owners } -> 1
            else -> 0
        }
    } catch (t: Throwable) {
        Log.e(TAG, "appPlaying failed", t)
        -1
    }

    /**
     * Build 74: the last resort of phone.close_app when the closed app still plays (its media service outlives its task, and
     * this shell cannot reach another app's media session): that copy's process is stopped. Never the app itself or this
     * helper, never a persistent or home app, never `android`/the shell, and never while that copy has a task on the main
     * screen (the owner's state lives there).
     */
    override fun forceStopApp(packageName: String, userId: Int): Int = try {
        val user = if (userId < 0) myUser else userId
        when {
            !stoppable(packageName) -> FORCE_STOP_NOT_ALLOWED
            allTasks().any { isCopy(it, packageName, user) && TASK_INFO.getField("displayId").getInt(it) == Display.DEFAULT_DISPLAY } ->
                FORCE_STOP_ON_MAIN
            exec("am", "force-stop", "--user", if (user == myUser) "current" else "$user", packageName) == 0 -> FORCE_STOP_DONE
            else -> FORCE_STOP_ERROR
        }
    } catch (t: Throwable) {
        Log.e(TAG, "forceStopApp failed", t)
        FORCE_STOP_ERROR
    }

    private fun stoppable(packageName: String): Boolean {
        if (packageName.isBlank() || packageName in ownPackages || packageName in NEVER_STOPPED || isHomePackage(packageName)) return false
        val info = runCatching { context.packageManager.getApplicationInfo(packageName, 0) }.getOrNull() ?: return false
        if (info.flags and android.content.pm.ApplicationInfo.FLAG_PERSISTENT != 0) return false
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(packageName)
        return runCatching { context.packageManager.queryIntentActivities(home, 0).isEmpty() }.getOrDefault(false)
    }

    /**
     * Build 68 (pre-mortem of 05/12, item 3; review A, item 3): another copy (dual apps, work profile) opens first by the
     * direct call, which keeps [AGENT_TASK_FLAGS] (out of the owner's recents) and the agent's screen. Each try counts only
     * once a task of this copy is on [displayId]. Before any second try, a task of this copy the first one left on the
     * owner's screen is moved to the agent's window (opening again would bring it to the front where it is), and new tasks
     * of other apps on the agent's window (an "open with which" chooser) are closed. The launcher's way, which rebuilds the
     * intent with its own flags and answers nothing when the system refuses, is the last try. When nothing arrives, the
     * leftovers are cleared the same way and the answer is [START_COPY_NOT_ARRIVED].
     */
    private fun startCopy(
        displayId: Int, packageName: String, userId: Int, intent: Intent, component: ComponentName, options: Bundle, note: StringBuilder,
    ): Int {
        val before = taskIdsOn(displayId)
        val mainBefore = taskIdsOn(Display.DEFAULT_DISPLAY)
        fun arrivedOrRecovered(path: String): Boolean {
            if (copyArrived(displayId, packageName, userId)) { note.append("; copy_start path=$path"); return true }
            val strayMoved = moveStrayCopy(displayId, packageName, userId, note)
            clearNewOthers(displayId, before, packageName, userId, note)
            clearNewChoosersOnMain(mainBefore, note)
            if (strayMoved && copyArrived(displayId, packageName, userId)) { note.append("; copy_start path=$path+moved"); return true }
            return false
        }
        val direct = startDirect(displayId, packageName, userId, intent, options, note)
        if (direct && arrivedOrRecovered("direct")) return logCopy(START_OK, note)
        if (!direct) {
            moveStrayCopy(displayId, packageName, userId, note)
            clearNewOthers(displayId, before, packageName, userId, note)
            clearNewChoosersOnMain(mainBefore, note)
        }
        if (startAsLauncher(component, userId, options, note) && arrivedOrRecovered("launcher")) return logCopy(START_OK, note)
        note.append("; copy_start path=none; agent window tasks=[${tasksSeen(displayId)}]")
        return logCopy(START_COPY_NOT_ARRIVED, note)
    }

    private fun logCopy(code: Int, note: StringBuilder): Int {
        if (code == START_OK) Log.i(TAG, "copy_start $note") else Log.w(TAG, "copy_start $note")
        return code
    }

    private fun taskIdsOn(displayId: Int): Set<Int> = runCatching {
        val idField = TASK_INFO.getField("taskId")
        tasksOn(displayId).map { idField.getInt(it) }.toSet()
    }.getOrDefault(emptySet())

    /** A task of this copy on the owner's screen (the opening landed there) goes to [displayId]. True when one was moved. */
    private fun moveStrayCopy(displayId: Int, packageName: String, userId: Int, note: StringBuilder): Boolean {
        val idField = TASK_INFO.getField("taskId")
        val stray = runCatching { tasksOn(Display.DEFAULT_DISPLAY).filter { isCopy(it, packageName, userId) }.map { idField.getInt(it) } }
            .getOrDefault(emptyList())
        var moved = false
        for (id in stray) {
            val ok = runCatching { moveTask(id, displayId) }.getOrDefault(false)
            note.append("; moved copy task $id from main ok=$ok")
            moved = moved || ok
        }
        return moved
    }

    /**
     * Review B, item 6: an "open with which" chooser this opening put on the owner's screen (a new task there whose base is
     * one of the system's choosers) is closed, never tapped. Other new tasks on the owner's screen are the owner's and stay.
     */
    private fun clearNewChoosersOnMain(before: Set<Int>, note: StringBuilder) {
        val idField = TASK_INFO.getField("taskId")
        val choosers = runCatching {
            tasksOn(Display.DEFAULT_DISPLAY).filter { t ->
                idField.getInt(t) !in before && (TASK_INFO.getField("baseActivity").get(t) as? ComponentName)?.packageName in CHOOSER_PACKAGES
            }.map { idField.getInt(it) }
        }.getOrDefault(emptyList())
        for (id in choosers) note.append("; closed chooser task $id on main ok=${runCatching { removeTask(id) }.getOrDefault(false)}")
    }

    /** New tasks on [displayId] since [before] that are not this copy (a chooser, a stray screen) are closed. */
    private fun clearNewOthers(displayId: Int, before: Set<Int>, packageName: String, userId: Int, note: StringBuilder) {
        val idField = TASK_INFO.getField("taskId")
        val extra = runCatching {
            tasksOn(displayId).filter { idField.getInt(it) !in before && !isCopy(it, packageName, userId) }.map { idField.getInt(it) }
        }.getOrDefault(emptyList())
        for (id in extra) note.append("; closed other task $id on agent window ok=${runCatching { removeTask(id) }.getOrDefault(false)}")
    }

    /** A task of [packageName] in [userId] showed up on [displayId] within [COPY_ARRIVE_MS]. */
    private fun copyArrived(displayId: Int, packageName: String, userId: Int): Boolean {
        val until = SystemClock.uptimeMillis() + COPY_ARRIVE_MS
        while (true) {
            if (runCatching { tasksOn(displayId).any { isCopy(it, packageName, userId) } }.getOrDefault(false)) return true
            if (SystemClock.uptimeMillis() >= until) return false
            Thread.sleep(COPY_POLL_MS)
        }
    }

    /** IActivityTaskManager.startActivityAsUser as shell, with [options] (the agent's screen); `am start` when it is missing. */
    private fun startDirect(
        displayId: Int, packageName: String, userId: Int, intent: Intent, options: Bundle, note: StringBuilder? = null,
    ): Boolean {
        val start = runCatching {
            taskManager.javaClass.methods.first { it.name == "startActivityAsUser" && it.parameterTypes.size == 12 }
        }.getOrNull()
        traceStart("start_direct", displayId, packageName, userId) {
            " directMethod=${start != null} ${intentDesc(intent)}" }
        val isSettings = intent.action == android.provider.Settings.ACTION_SETTINGS
        if (start == null) {
            if (isSettings) return amStartSettings(displayId, packageName, userId, intent, note, "no_direct_method")
            return amStartGeneric(displayId, packageName, userId, intent, note, "no_direct_method")
        }
        // Snapshot before invoke: a throw/refusal that still launched must not double-open,
        // but one that provably launched nothing falls back to `am start` (build92 behaviour
        // for generic apps like Calculator; build94 removed it and regressed virtual open).
        val tasksBefore = runCatching { taskIdsOn(displayId) + taskIdsOn(Display.DEFAULT_DISPLAY) }.getOrNull()
        fun launchedDespite(): Boolean = tasksBefore != null && runCatching {
            (tasksOn(displayId) + tasksOn(Display.DEFAULT_DISPLAY)).any { t ->
                TASK_INFO.getField("taskId").getInt(t) !in tasksBefore && packageName in packagesOf(t)
            }
        }.getOrDefault(true)
        return try {
            // (caller, callingPackage, callingFeatureId, intent, resolvedType, resultTo, resultWho,
            //  requestCode, flags, profilerInfo, options, userId)
            val result = start.invoke(
                taskManager, null, ShellContext.SHELL_PACKAGE, null, intent, null, null, null,
                0, 0, null, options, if (userId == myUser) USER_CURRENT else userId,
            ) as Int
            if (!startedOk(result)) Log.w(TAG, "startActivityAsUser($packageName, user $userId) -> $result")
            note?.append("; direct start result=$result")
            traceStart("direct_result", displayId, packageName, userId) { " result=$result ok=${startedOk(result)}" }
            when {
                startedOk(result) -> true
                // Negative ActivityManager START_* = refused before launch: proved not launched,
                // so the shell am-start test route cannot double-open. Positive non-ok codes
                // (delivered-to-top etc.) may have launched: never retry those.
                isSettings && result < 0 -> amStartSettings(displayId, packageName, userId, intent, note, "direct_result_$result")
                result < 0 && !launchedDespite() ->
                    amStartGeneric(displayId, packageName, userId, intent, note, "direct_result_$result")
                result < 0 -> true // refused code but task appeared: launched, never re-start
                else -> false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "startActivityAsUser threw after invoke", t)
            note?.append("; direct start threw ${brief(t)}")
            when {
                isSettings -> false
                launchedDespite() -> true
                else -> amStartGeneric(displayId, packageName, userId, intent, note, "direct_threw")
            }
        }
    }

    /** Generic (non-Settings) `am start` fallback on the agent display; explicit component only. */
    private fun amStartGeneric(displayId: Int, packageName: String, userId: Int, intent: Intent, note: StringBuilder?, why: String): Boolean {
        val component = intent.component?.flattenToShortString() ?: return false
        val user = if (userId == myUser) emptyArray() else arrayOf("--user", "$userId")
        val (code, out) = sh("am", "start", *user, "--display", "$displayId", AM_EXCLUDE_FROM_RECENTS, "-n", component)
        val clean = out.lineSequence().filter { it.isNotBlank() }.joinToString(" / ").take(200)
        val errored = code != 0 || "Error:" in out || "Exception" in out
        note?.append("; am start why=$why exit=$code errored=$errored $clean")
        traceStart("am_start_result", displayId, packageName, userId) { " why=$why exit=$code errored=$errored component=$component" }
        return !errored
    }

    /**
     * Build 95 test route (Settings only), inside the shell helper, before any Gadget retry.
     * Callers invoke it ONLY when the primary route provably did not launch (no direct method,
     * or a negative START_* result). Tries the action form, then the explicit resolved
     * component, each exactly as specified; the second form runs only if the first failed
     * AND no new task of the package appeared on the agent display or the main screen
     * (otherwise it may have launched despite the error: stop, no double-open).
     * No Display-0 fallback here: failure stays an explicit launch failure.
     */
    private fun amStartSettings(displayId: Int, packageName: String, userId: Int, intent: Intent, note: StringBuilder?, why: String): Boolean {
        fun taskIds(): Set<Int> = taskIdsOn(displayId) + taskIdsOn(Display.DEFAULT_DISPLAY)
        fun newPkgTask(before: Set<Int>): Boolean = runCatching {
            (tasksOn(displayId) + tasksOn(Display.DEFAULT_DISPLAY)).any { t ->
                TASK_INFO.getField("taskId").getInt(t) !in before && packageName in packagesOf(t)
            }
        }.getOrDefault(true) // unreadable = assume launched, never double-open
        val forms = buildList {
            add("action" to arrayOf("am", "start", "-a", "android.settings.SETTINGS",
                "--display", "$displayId", "-f", "0x10000000", "--user", "$userId"))
            intent.component?.let { c ->
                add("explicit" to arrayOf("am", "start", "-n", c.flattenToShortString(),
                    "--display", "$displayId", "-f", "0x10000000", "--user", "$userId"))
            }
        }
        for ((form, cmd) in forms) {
            val before = taskIds()
            val (code, out) = sh(*cmd)
            val clean = out.lineSequence().filter { it.isNotBlank() }.joinToString(" / ").take(240)
            val errored = code != 0 || "Error:" in out || "Exception" in out
            traceStart("am_settings_$form", displayId, packageName, userId) {
                " why=$why exit=$code errored=$errored cmd=${cmd.joinToString(" ")} out=$clean" }
            note?.append("; am_settings form=$form why=$why exit=$code errored=$errored $clean")
            if (!errored) return true
            if (newPkgTask(before)) {
                note?.append("; am_settings stopped: new $packageName task appeared despite error (no double-open)")
                traceStart("am_settings_launched_despite_error", displayId, packageName, userId) { " form=$form" }
                return true // it launched; caller verification decides arrival, never re-start
            }
            // proved not launched: fall through to the next form
        }
        note?.append("; am_settings all forms failed, proved not launched; no display0 fallback")
        return false
    }

    /** Build 68 (diagnosis of 06/12): see [ExceptionLine]. */
    private fun brief(t: Throwable): String = ExceptionLine.of(t)

    /** The tasks on [displayId] as package@user, for the link's log when a copy did not arrive. */
    private fun tasksSeen(displayId: Int): String = runCatching {
        val userField = runCatching { TASK_INFO.getField("userId") }.getOrNull()
        tasksOn(displayId).joinToString(",") { t ->
            "${packagesOf(t).firstOrNull() ?: "?"}@${userField?.let { f -> runCatching { f.getInt(t) }.getOrNull() } ?: "?"}"
        }
    }.getOrElse { runCatching { "unreadable: ${it.javaClass.simpleName}" }.getOrDefault("unreadable") }

    /**
     * 一次启动失败该报哪个码:只有目标屏是被领养的(App 自己的、非可信的)屏时,失败才算「这块屏拒绝
     * 启动」([START_DISPLAY_REFUSED]);帮手自己屏上的失败永远是一般的 [START_ERROR]。
     */
    private fun startFailure(displayId: Int): Int =
        if (synchronized(displays) { displayId in adopted }) START_DISPLAY_REFUSED else START_ERROR

    /** ILauncherApps(LauncherApps 背后的系统服务);拿不到为 null。 */
    private val launcherApps: Any? by lazy {
        runCatching {
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "launcherapps")
            Class.forName("android.content.pm.ILauncherApps\$Stub").getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
        }.onFailure { Log.w(TAG, "launcherapps service unavailable", it) }.getOrNull()
    }

    /**
     * 像桌面那样打开另一份用户 [userId] 里的启动页 [component]:ILauncherApps.startActivityAsUser(LauncherApps.startMainActivity
     * 背后的接口),带同样的 [options](启动到 Mika 的屏)。系统那边按调用方查能不能碰那份用户:shell 有跨用户的权限,
     * 包名也对得上自己的 uid。接口不在、或被拒(抛错)返回 false,调用方改走 startActivityAsUser。
     */
    private fun startAsLauncher(component: ComponentName, userId: Int, options: Bundle, note: StringBuilder? = null): Boolean = try {
        val la = launcherApps ?: throw IllegalStateException("no launcherapps service")
        val user = UserHandle.getUserHandleForUid(userId * PER_USER_RANGE)
        // 安卓 11 起:(caller, callingPackage, callingFeatureId, component, sourceBounds, opts, user);更早没有 callingFeatureId
        val m = la.javaClass.methods.first { it.name == "startActivityAsUser" && it.parameterTypes.size in 6..7 && ComponentName::class.java in it.parameterTypes }
        val args: Array<Any?> = if (m.parameterTypes.size == 7) arrayOf(null, ShellContext.SHELL_PACKAGE, null, component, null, options, user)
        else arrayOf(null, ShellContext.SHELL_PACKAGE, component, null, options, user)
        m.invoke(la, *args)
        note?.append("; launcher start called")
        true
    } catch (t: Throwable) {
        Log.w(TAG, "launcher-style start of ${component.flattenToShortString()} in user $userId failed", t)
        note?.append("; launcher start threw ${brief(t)}")
        false
    }

    /**
     * 打开 [packageName] 用的 intent:Mika 自己的用户里就是包管理器给的入口;别的用户里查那份用户的启动页
     * (隐藏接口 queryIntentActivitiesAsUser,不行改问 `cmd package query-activities --user`)。查不到为 null。
     */
    @SuppressLint("PrivateApi")
    /** Build 93: explicit Settings route, resolved at runtime; null for every other package/user. */
    private fun settingsIntent(packageName: String, userId: Int, note: StringBuilder): Intent? {
        if (userId != myUser) return null
        val probe = Intent(android.provider.Settings.ACTION_SETTINGS)
        val resolved = runCatching { context.packageManager.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY) }
            .onFailure { Log.e(TAG, "build95 start stage=settings_resolve_threw uid=${Process.myUid()} pkg=$packageName user=$userId", it) }
            .getOrNull() ?: run {
                traceStart("settings_resolve_null", -1, packageName, userId); return null
            }
        traceStart("settings_resolved", -1, packageName, userId) {
            " owner=${resolved.activityInfo.packageName}/${resolved.activityInfo.name} match=${resolved.activityInfo.packageName == packageName}" }
        if (resolved.activityInfo.packageName != packageName) return null
        note.append("; settings_component=${resolved.activityInfo.packageName}/${resolved.activityInfo.name}")
        return Intent(android.provider.Settings.ACTION_SETTINGS)
            .setComponent(ComponentName(resolved.activityInfo.packageName, resolved.activityInfo.name))
            .addFlags(AGENT_TASK_FLAGS)
    }

    private fun launchIntent(packageName: String, userId: Int, note: StringBuilder? = null): Intent? {
        if (userId == myUser) return context.packageManager.getLaunchIntentForPackage(packageName)
            .also { if (it == null) note?.append("; no launch activity for the package") }
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(packageName)
        val found = try {
            val pm = context.packageManager
            val m = pm.javaClass.getMethod("queryIntentActivitiesAsUser", Intent::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            (m.invoke(pm, query, 0, userId) as List<*>).filterIsInstance<ResolveInfo>().map { it.activityInfo.packageName to it.activityInfo.name }
        } catch (t: Throwable) {
            Log.w(TAG, "queryIntentActivitiesAsUser failed, asking the package service", t)
            note?.append("; launch activity query threw ${brief(t)}")
            val args = ActivityQuery.args(Intent.ACTION_MAIN, category = Intent.CATEGORY_LAUNCHER, packageName = packageName, user = "$userId")
            val (code, out) = sh(*args.toTypedArray())
            if (code != 0) note?.append("; package service query exit=$code ${out.take(160).replace('\n', ' ')}")
            if (code == 0) out.let(ActivityQuery::parse) else null
        }
        val (pkg, cls) = found?.firstOrNull { it.first == packageName } ?: run {
            note?.append("; no launch activity in user $userId (found ${found?.size ?: 0})")
            return null
        }
        return Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(ComponentName(pkg, cls))
    }

    /** 这些包里有在 Mika 另一块屏(不是 [displayId])上的任务:那是别的任务正在用的 App。[userId] 不为空时只看那份用户里的。 */
    private fun onOtherOwnDisplay(packages: Collection<String>, displayId: Int, userId: Int? = null): Boolean {
        val others = actedDisplays() - displayId
        if (others.isEmpty()) return false
        val displayField = TASK_INFO.getField("displayId")
        return allTasks().any { t -> displayField.getInt(t) in others && packages.any { isCopy(t, it, userId) } }
    }

    /** 任务是 [packageName] 在 [userId] 那份用户里的那份(规则见 [sameCopy])。 */
    private fun isCopy(task: Any, packageName: String, userId: Int?): Boolean =
        sameCopy(packagesOf(task), runCatching { TASK_INFO.getField("userId").getInt(task) }.getOrNull(), packageName, userId)

    /**
     * 只有这个 App 的任务全在 Mika 的屏上时才结束进程再启动(回到初始页面)。
     * 它在别的屏上还有任务(用户的状态)就绝不结束,改为普通启动并返回 [START_OK_COLD_IGNORED];
     * 用户正在主屏用它时降为普通启动(任务挪过来),绝不结束进程、绝不拒绝。
     */
    override fun restartApp(displayId: Int, packageName: String): Int = restart(displayId, packageName, myUser)

    /** [restartApp] 作用在 [userId] 那份用户里的那份:只看这一份的任务、只结束这份用户里的进程,装在别的用户里的另一份不动。 */
    private fun restart(displayId: Int, packageName: String, userId: Int): Int = synchronized(launchLock) {
        startNote = null // Build 94: never report a stale note from a previous opening
        // 不是自己建的屏(含主屏)一律不动,更不能先结束进程
        if (!ownDisplay(displayId)) { startNote = "$packageName user $userId display $displayId; cold restart refused: not_own_display"; Log.w(TAG, "hint_cut stage=restart code=$START_ERROR token=not_own_display note=1"); return START_ERROR }
        if (isHomePackage(packageName)) { // Build 90: never force-stop/relaunch the launcher
            startNote = "$packageName user $userId display $displayId; refused: home/launcher is protected"
            return START_IN_USE_ON_MAIN
        }
        // Build 94: resolve ONCE before dropKept/claim/force-stop (TOCTOU) and hand that exact
        // intent to start(). No LAUNCHER + ACTION_SETTINGS owner (Settings/HyperOS) proceeds;
        // anything else no-launcher is NOT_FOUND before anything is dropped or stopped.
        val resolveNote = StringBuilder()
        val resolvedIntent = launchIntent(packageName, userId, resolveNote)
            ?: settingsIntent(packageName, userId, resolveNote)
        val resolvedRoute = LaunchRoute.decide(
            hasLauncher = resolvedIntent != null && resolvedIntent.action != android.provider.Settings.ACTION_SETTINGS,
            isSettingsOwner = resolvedIntent?.action == android.provider.Settings.ACTION_SETTINGS)
        if (resolvedRoute == LaunchRoute.NOT_FOUND) {
            startNote = "$packageName user $userId display $displayId; cold restart refused: no launcher activity and not the ACTION_SETTINGS owner"
            return START_NOT_FOUND
        }
        val decision = try {
            // 别的任务正在 Mika 另一块屏上用它:绝不结束它的进程
            if (onOtherOwnDisplay(listOf(packageName), displayId, userId)) { startNote = "$packageName user $userId display $displayId; cold restart refused: in_use_by_other"; Log.w(TAG, "hint_cut stage=restart code=$START_IN_USE_BY_OTHER note=1"); return START_IN_USE_BY_OTHER }
            // 要从头开:上次任务留在主屏后面的那份是 Mika 自己留下的,先关掉,不算用户的状态
            dropKept(packageName, userId)
            val displayField = TASK_INFO.getField("displayId")
            val taskDisplays = allTasks().filter { isCopy(it, packageName, userId) }.map { displayField.getInt(it) }
            ColdStart.decide(taskDisplays, displayId, inUseOnMainScreen(packageName, userId))
        } catch (t: Throwable) {
            // 看不清就不结束进程,改为普通启动试一次,绝不因看不清/在用而拒绝
            Log.e(TAG, "cannot inspect tasks; warm start instead of cold", t)
            ColdStart.WARM
        }
        val outcome = when (decision) {
            ColdStart.WARM -> start(displayId, packageName, userId, resolvedIntent, resolvedRoute).let { if (it == START_OK) START_OK_COLD_IGNORED else it }
            ColdStart.RESTART -> {
                val user = if (userId == myUser) "current" else "$userId"
                if (exec("am", "force-stop", "--user", user, packageName) != 0) {
                    startNote = "$packageName user $userId display $displayId; cold restart force-stop failed"
                    return START_ERROR
                }
                start(displayId, packageName, userId, resolvedIntent, resolvedRoute)
            }
        }
        // Build 95: every restart exit is named in logcat (token/presence only, no note text/secret).
        Log.w(TAG, "hint_cut stage=restart code=$outcome note=${if (startNote.isNullOrBlank()) 0 else 1}")
        return outcome
    }

    /** 在另一份用户里打开:只认 [appCopyUsers] 判为能用的那几份(私密空间、别人的用户一律不碰),规则见 [AppCopies]。 */
    override fun startAppInUser(displayId: Int, packageName: String, userId: Int, cold: Boolean): Int {
        if (userId == myUser) return if (cold) restartApp(displayId, packageName) else startApp(displayId, packageName)
        if (!ownDisplay(displayId)) return START_ERROR
        startNote = null
        var list = try {
            users()
        } catch (t: Throwable) {
            Log.e(TAG, "cannot read users", t)
            startNote = "$packageName user $userId: cannot read users: ${brief(t)}"
            return START_ERROR
        } ?: run {
            startNote = "$packageName user $userId: users list unreadable"
            return START_ERROR
        }
        // Build 68 (owner, 06/12): a dual-apps user the system stopped (Xiaomi stops 999 when idle) is started first,
        // never a private, paused or unlinked one (see [AppCopies.startable]).
        var started = ""
        if (userId !in AppCopies.usable(myUser, list) && userId in AppCopies.startable(myUser, list)) {
            started = startUser(userId)
            list = runCatching { users() }.getOrNull() ?: list
        }
        val usable = AppCopies.usable(myUser, list)
        if (userId !in usable) {
            Log.w(TAG, "refused to start $packageName in user $userId")
            startNote = "$packageName user $userId: user not usable for copies (verdict=${AppCopies.reason(myUser, list, userId)}$started, " +
                "usable=${usable.joinToString(",").ifEmpty { "none" }})"
            return START_USER_NOT_ALLOWED
        }
        val code = if (cold) restart(displayId, packageName, userId) else start(displayId, packageName, userId)
        // The opening writes its own note; the user's start goes after it, in the same line.
        if (started.isNotEmpty()) startNote = (startNote ?: "$packageName user $userId") + ";$started"
        return code
    }

    /**
     * Build 68 (owner, 06/12): starts the stopped copy user [userId] and waits up to [USER_START_MS] for it to run unlocked.
     * Returns a short note for the start note (" started_user=ok in 1200ms", " started_user=failed exit=1 ...").
     */
    private fun startUser(userId: Int): String {
        val t0 = SystemClock.uptimeMillis()
        // Without -w: the command returns at once and the poll below waits, so the opening stays inside its 18 s answer.
        val (exit, out) = sh("am", "start-user", "$userId")
        val deadline = t0 + USER_START_MS
        do {
            val u = runCatching { users() }.getOrNull()?.firstOrNull { it.id == userId }
            if (u != null && u.running && u.unlocked) return " started_user=ok in ${SystemClock.uptimeMillis() - t0}ms"
            SystemClock.sleep(USER_START_POLL_MS)
        } while (SystemClock.uptimeMillis() < deadline)
        Log.w(TAG, "user $userId did not start: exit=$exit $out")
        return " started_user=failed exit=$exit out=${ExceptionLine.clean(out.trim().take(120))}"
    }

    // Build 68 (owner, 06/12): a stopped copy user is listed too: opening an app in it starts it (see [startAppInUser]).
    override fun appCopyUsers(): Bundle? = try {
        users()?.let { users ->
            Bundle().apply {
                putIntArray(KEY_COPY_USERS, (AppCopies.usable(myUser, users) + AppCopies.startable(myUser, users)).distinct().toIntArray())
                putString(KEY_COPY_SUMMARY, AppCopies.summary(myUser, users))
            }
        }
    } catch (t: Throwable) {
        Log.e(TAG, "appCopyUsers failed", t)
        null
    }

    /**
     * 这台手机的用户,按安卓原版的 UserInfo / UserProperties 读(隐藏接口反射):标记、类型、资料组、是否在运行、安静模式、
     * 是否和当前用户共用媒体、是否对别的 App 隐藏。读不到用户列表为 null;单项读不到的留空(按不满足算,见 [AppCopies])。
     */
    @SuppressLint("PrivateApi")
    private fun users(): List<AppCopies.User>? {
        val um = runCatching { context.getSystemService(UserManager::class.java) }.getOrNull()
            ?: UserManager::class.java.getMethod("get", Context::class.java).invoke(null, context) as UserManager
        val list = (runCatching { um.javaClass.getMethod("getAliveUsers").invoke(um) }.getOrNull()
            ?: runCatching { um.javaClass.getMethod("getUsers").invoke(um) }.getOrNull()) as? List<*> ?: return null
        val info = Class.forName("android.content.pm.UserInfo")
        // 系统自己给标记起的名字(dumpsys user 用的同一个 UserInfo.flagsToString,含系统自定义的标记);反射不行时读 dumpsys user
        val flagsToString = runCatching { info.getMethod("flagsToString", Int::class.javaPrimitiveType) }.getOrNull()
        val dumped by lazy { sh("dumpsys", "user").takeIf { it.first == 0 }?.second?.let(AppCopies::parseDumpsys).orEmpty() }
        return list.filterNotNull().map { u ->
            val id = info.getField("id").getInt(u)
            val flags = info.getField("flags").getInt(u)
            val handle = UserHandle.getUserHandleForUid(id * PER_USER_RANGE)
            val props = runCatching { um.javaClass.getMethod("getUserProperties", UserHandle::class.java).invoke(um, handle) }.getOrNull()
            fun prop(name: String): Any? = props?.let { p -> runCatching { p.javaClass.getMethod(name).invoke(p) }.getOrNull() }
            val names = flagsToString?.let { m -> runCatching { (m.invoke(null, flags) as? String)?.let(::flagNames) }.getOrNull() }
                ?: dumped[id]?.flagNames
            val group = runCatching { info.getField("profileGroupId").getInt(u) }.getOrDefault(AppCopies.NO_PROFILE_GROUP)
            val running = runCatching { um.isUserRunning(handle) }.getOrDefault(false)
            AppCopies.User(
                id = id,
                flags = flags,
                type = runCatching { info.getField("userType").get(u) as? String }.getOrNull(),
                profileGroupId = group,
                running = running,
                unlocked = running && runCatching { um.isUserUnlocked(handle) }.getOrDefault(false),
                quiet = runCatching { um.isQuietModeEnabled(handle) }.getOrDefault(false),
                mediaShared = prop("isMediaSharedWithParent") as? Boolean,
                hidden = (prop("getProfileApiVisibility") as? Int)?.let { it == PROFILE_API_VISIBILITY_HIDDEN },
                flagNames = names,
                // dumpsys 里的 parentId 就是资料组(不是自己、也不是「不在组里」时才写);读到了一并带上
                parentId = group.takeIf { it != id && it != AppCopies.NO_PROFILE_GROUP } ?: if (flagsToString == null) dumped[id]?.parentId else null,
            )
        }
    }

    /** flagsToString 的结果(如 "CLONED_PROFILE|FULL|INITIALIZED",有的版本带花括号)拆成名字。 */
    private fun flagNames(s: String): List<String> = s.trim('{', '}', ' ').split('|', ' ', ',').map(String::trim).filter(String::isNotEmpty)

    /**
     * 打开链接或设置页。外壳这边再按 [ShellLinks] 查一次链接;解析不到返回 [START_UNRESOLVED]。
     * Build 89:能打开它的 App 在主屏有任务也不拒绝,照常在这块屏上打开。
     * 只有一个 App 能打开时直接指定到那个页面,免得系统另选。
     */
    override fun startView(displayId: Int, action: String?, uri: String?, packageName: String?): Int = synchronized(launchLock) {
        startNote = null
        if (!ownDisplay(displayId)) return START_ERROR
        ShellLinks.refuse(action, uri, packageName)?.let { return it }
        val intent = Intent(action ?: Intent.ACTION_VIEW).addFlags(AGENT_TASK_FLAGS)
        uri?.let { intent.data = Uri.parse(it) }
        packageName?.let { intent.setPackage(it) }
        // 网页式链接只交给声明了可从链接打开的页面,不碰 App 的内部页面
        if (action == null) intent.addCategory(Intent.CATEGORY_BROWSABLE)
        val candidates = activitiesFor(intent, null) ?: return START_ERROR
        if (candidates.isEmpty()) return START_UNRESOLVED
        // Build 89: a handler in use on the main screen no longer refuses the link; unreadable state tries anyway.
        if (runCatching { onOtherOwnDisplay(candidates.map { it.first }.distinct(), displayId) }.getOrDefault(false)) {
            return START_IN_USE_BY_OTHER
        }
        candidates.singleOrNull()?.let { (pkg, cls) -> intent.component = ComponentName(pkg, cls) }
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
        val ok = try {
            val start = taskManager.javaClass.methods.first { it.name == "startActivityAsUser" && it.parameterTypes.size == 12 }
            val result = start.invoke(
                taskManager, null, ShellContext.SHELL_PACKAGE, null, intent, null, null, null,
                0, 0, null, options, USER_CURRENT,
            ) as Int
            if (!startedOk(result)) Log.w(TAG, "startActivityAsUser(link) -> $result")
            startedOk(result)
        } catch (t: Throwable) {
            Log.w(TAG, "startActivityAsUser unavailable, falling back to am start", t)
            val target = intent.component?.let { listOf("-n", it.flattenToShortString()) }
                ?: (listOf("-a", intent.action!!) + listOfNotNull(uri?.let { "-d" }, uri) + listOfNotNull(packageName?.let { "-p" }, packageName) +
                    (if (action == null) listOf("-c", Intent.CATEGORY_BROWSABLE) else emptyList()))
            exec("am", "start", "--display", "$displayId", AM_EXCLUDE_FROM_RECENTS, *target.toTypedArray()) == 0
        }
        startNote = "view action=$action pkg=$packageName display $displayId; ok=$ok"
        if (ok) START_OK else startFailure(displayId)
    }

    /**
     * 把文字分享给 [packageName]:ACTION_SEND text/plain 带 EXTRA_TEXT,只交给这个包。它没有收文字分享的页面返回 [START_UNRESOLVED];
     * Build 89:用户在主屏用着它也不拒绝。只有一个收分享的页面时直接指定,有几个时由系统问用哪一个。
     */
    override fun startShare(displayId: Int, packageName: String, text: String): Int = synchronized(launchLock) {
        startNote = null
        if (!ownDisplay(displayId)) return START_ERROR
        val intent = ShareIntent.of(packageName, text).addFlags(AGENT_TASK_FLAGS)
        val candidates = activitiesFor(intent, ShareIntent.TYPE) ?: return START_ERROR
        if (candidates.isEmpty()) return START_UNRESOLVED
        // Build 89: in use on the main screen no longer refuses the share; unreadable state tries anyway.
        if (runCatching { onOtherOwnDisplay(listOf(packageName), displayId) }.getOrDefault(false)) return START_IN_USE_BY_OTHER
        candidates.singleOrNull()?.let { (pkg, cls) -> intent.component = ComponentName(pkg, cls) }
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
        val ok = try {
            val start = taskManager.javaClass.methods.first { it.name == "startActivityAsUser" && it.parameterTypes.size == 12 }
            val result = start.invoke(
                taskManager, null, ShellContext.SHELL_PACKAGE, null, intent, ShareIntent.TYPE, null, null,
                0, 0, null, options, USER_CURRENT,
            ) as Int
            if (!startedOk(result)) Log.w(TAG, "startActivityAsUser(share) -> $result")
            startedOk(result)
        } catch (t: Throwable) {
            Log.w(TAG, "startActivityAsUser unavailable, falling back to am start", t)
            exec(*ShareIntent.amArgs(displayId, packageName, text, intent.component?.flattenToShortString()).toTypedArray()) == 0
        }
        startNote = "share pkg=$packageName display $displayId; ok=$ok"
        if (ok) START_OK else startFailure(displayId)
    }

    /**
     * 系统动作(见 [SystemIntents]):只放行那几种 intent。没有页面接返回 [START_UNRESOLVED];和 [startView] 一样,
     * Build 89:接手的 App 在主屏有任务也不拒绝。先以 shell 身份启动;不成(接手的页面要求 shell 没有的权限,如设闹钟)时发出 Mika 做好的
     * [asMika]:以 Mika 的身份启动(权限按 Mika 查),屏和后台启动按发出的这一方(shell)查,仍落在这块屏上。
     */
    override fun startSystemAction(displayId: Int, intent: Intent, asMika: android.app.PendingIntent?): Int = synchronized(launchLock) {
        startNote = null
        if (!ownDisplay(displayId)) return START_ERROR
        // Mika 自己的兼容性自检页:以 shell 身份直接开到这块屏
        if (intent.component?.className == SystemIntents.OWN_PAGE_CLASS) return startOwnPage(displayId, intent)
        if (!SystemIntents.allowed(intent.action, intent.dataString)) return START_INVALID_LINK
        intent.addFlags(AGENT_TASK_FLAGS)
        val candidates = activitiesFor(intent, intent.type) ?: return START_ERROR
        if (candidates.isEmpty()) return START_UNRESOLVED
        // Build 89: a handler in use on the main screen no longer refuses the action; unreadable state tries anyway.
        if (runCatching { onOtherOwnDisplay(candidates.map { it.first }.distinct(), displayId) }.getOrDefault(false)) {
            return START_IN_USE_BY_OTHER
        }
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
        val asShell = try {
            val start = taskManager.javaClass.methods.first { it.name == "startActivityAsUser" && it.parameterTypes.size == 12 }
            val result = start.invoke(
                taskManager, null, ShellContext.SHELL_PACKAGE, null, intent, intent.type, null, null,
                0, 0, null, options.toBundle(), USER_CURRENT,
            ) as Int
            if (!startedOk(result)) Log.w(TAG, "startActivityAsUser(${intent.action}) -> $result")
            startedOk(result)
        } catch (t: Throwable) {
            Log.w(TAG, "startActivityAsUser(${intent.action}) refused as shell", t)
            false
        }
        startNote = "system action=${intent.action} display $displayId; asShell=$asShell"
        if (asShell) return START_OK
        if (asMika == null) return START_ERROR
        // 安卓 14 起 PendingIntent 的发出方要明说允许它从后台启动页面
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            options.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
        }
        return try {
            asMika.send(context, 0, null, null, null, null, options.toBundle())
            START_OK
        } catch (t: Throwable) {
            Log.w(TAG, "sending ${intent.action} as Mika failed", t)
            START_ERROR
        }
    }

    /**
     * 以 shell 身份把 Mika 的兼容性自检页([SystemIntents.OWN_PAGE_CLASS])开到这块屏,和 [startApp] 同一条路
     * (startActivityAsUser 带 setLaunchDisplayId,不行退回 `am start --display`)。那一页只对持有 INTERACT_ACROSS_USERS_FULL 的
     * 调用方开放(shell 有,普通 App 没有);shell 启动不受后台启动页面的限制。包名必须是 Mika 自己的,别的组件一律不开。
     */
    private fun startOwnPage(displayId: Int, intent: Intent): Int {
        val component = intent.component ?: return START_INVALID_LINK
        val mine = runCatching { context.packageManager.getPackagesForUid(allowedUid)?.toList() }.getOrNull().orEmpty()
        // 只有 Mika 调得到这个服务;包名再核一次(查不到 Mika 的包名时只认类名)
        if (component.className != SystemIntents.OWN_PAGE_CLASS || (mine.isNotEmpty() && component.packageName !in mine)) return START_INVALID_LINK
        // 每次都从头开一页:旧的那一页连同它的任务清掉,新的一定在 Mika 屏的最上面
        val page = Intent().setComponent(component).addFlags(AGENT_TASK_FLAGS or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
        val ok = try {
            val start = taskManager.javaClass.methods.first { it.name == "startActivityAsUser" && it.parameterTypes.size == 12 }
            val result = start.invoke(
                taskManager, null, ShellContext.SHELL_PACKAGE, null, page, null, null, null,
                0, 0, null, options, USER_CURRENT,
            ) as Int
            if (!startedOk(result)) Log.w(TAG, "startActivityAsUser(own page) -> $result")
            startedOk(result)
        } catch (t: Throwable) {
            Log.w(TAG, "startActivityAsUser unavailable, falling back to am start", t)
            exec("am", "start", "--display", "$displayId", "--activity-clear-task", AM_EXCLUDE_FROM_RECENTS, "-n", component.flattenToShortString()) == 0
        }
        return if (ok) START_OK else START_ERROR
    }

    /**
     * 能接 [intent] 的页面,(包名, 完整类名)。系统接口在这一侧查不了时改问系统服务(见 [ActivityQuery]);都不行时为 null。
     * [type] 是 intent 的数据类型(命令里要单独给)。
     */
    private fun activitiesFor(intent: Intent, type: String?): List<Pair<String, String>>? = try {
        context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY).map { it.activityInfo.packageName to it.activityInfo.name }
    } catch (t: Throwable) {
        Log.w(TAG, "queryIntentActivities failed, asking the package service", t)
        val args = ActivityQuery.args(intent.action!!, type, intent.dataString, intent.categories?.firstOrNull(), intent.`package`)
        sh(*args.toTypedArray()).takeIf { it.first == 0 }?.second?.let(ActivityQuery::parse)
            .also { if (it == null) Log.e(TAG, "cannot resolve ${intent.action}") }
    }

    private fun packagesOf(task: Any): List<String> = listOf("baseActivity", "topActivity").mapNotNull {
        (TASK_INFO.getField(it).get(task) as? ComponentName)?.packageName
    }

    // Build 90: home/launcher protection. Resolved HOME packages cached briefly (default can change);
    // HomeGuard.KNOWN is the fallback when PM resolution fails in the shell context.
    @Volatile private var homeCache: Pair<Long, Set<String>>? = null
    private fun homePackages(): Set<String> {
        val now = SystemClock.elapsedRealtime()
        homeCache?.let { if (now - it.first < 60_000) return it.second }
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val found = runCatching {
            context.packageManager.queryIntentActivities(home, PackageManager.MATCH_ALL)
                .mapNotNull { it.activityInfo?.packageName }.toSet()
        }.getOrDefault(emptySet()) + runCatching {
            setOfNotNull(context.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName)
        }.getOrDefault(emptySet())
        homeCache = now to found
        return found
    }
    private fun isHomePackage(packageName: String): Boolean = HomeGuard.isHomePackage(packageName, homePackages())
    private fun isProtectedTask(task: Any): Boolean = HomeGuard.isProtectedTask(
        packagesOf(task),
        runCatching { TASK_INFO.getField("topActivityType").getInt(task) }.getOrNull(),
        homePackages(),
    )
    private fun isProtectedTaskId(taskId: Int): Boolean =
        runCatching { task(taskId)?.let { isProtectedTask(it) } ?: false }.getOrDefault(false)

    /** 该包在主屏有可见任务,或者就是主屏最上面的任务。[userId] 不为空时只看那份用户里的(见 [sameCopy])。 */
    private fun inUseOnMainScreen(packageName: String, userId: Int? = null): Boolean =
        mainScreenClaim(packageName, userId).inUse

    /** Build 89: this copy's tasks on the owner's screen, judged by [MainScreenClaim] (move the in-use, close the rest). */
    private fun mainScreenClaim(packageName: String, userId: Int?): MainScreenClaim {
        val visibleField = runCatching { TASK_INFO.getField("isVisible") }.getOrNull()
        val activeField = runCatching { TASK_INFO.getField("lastActiveTime") }.getOrNull()
        val idField = TASK_INFO.getField("taskId")
        val userField = runCatching { TASK_INFO.getField("userId") }.getOrNull()
        val now = SystemClock.elapsedRealtime()
        val keptIds = synchronized(kept) { kept.keys.toSet() }
        val rows = tasksOn(Display.DEFAULT_DISPLAY).map { task ->
            val id = idField.getInt(task)
            val taskUser = userField?.let { runCatching { it.getInt(task) }.getOrNull() }
            fun matches(field: String) = sameCopy(
                listOfNotNull((TASK_INFO.getField(field).get(task) as? ComponentName)?.packageName), taskUser, packageName, userId)
            // A task the agent itself left behind the owner's screen (kept at a task's end) is not the owner's recent use.
            val idle = if (id in keptIds) null else activeField?.let { f -> runCatching { now - f.getLong(task) }.getOrNull() }
            MainScreenClaim.Row(id, matches("baseActivity"), matches("topActivity"), visibleField?.getBoolean(task), idle, protectedHome = isProtectedTask(task))
        }
        return MainScreenClaim.decide(rows, playing = playingOnOwnersSide(packageName, userId))
    }

    /**
     * Build 68 (review B, item 4): [packageName] (in [userId], when its session's user can be read) has a media session
     * playing. Unreadable counts as not playing only when the sessions cannot be listed at all.
     */
    private fun playingOnOwnersSide(packageName: String, userId: Int?): Boolean = runCatching {
        mediaControllers().any { c ->
            c.packageName == packageName && (c.playbackState?.state ?: 0) in PLAYING_STATES && (userId == null || run {
                val uid = runCatching { c.sessionToken.javaClass.getMethod("getUid").invoke(c.sessionToken) as Int }.getOrNull()
                uid == null || uid / PER_USER_RANGE == userId
            })
        }
    }.getOrDefault(false)

    /**
     * Build 68: closes the background tasks [MainScreenClaim] found on the owner's screen before the launch on
     * [displayId]. Returns the tasks that would not close (the caller moves them or does not open).
     */
    private fun closeBackground(claim: MainScreenClaim, packageName: String, displayId: Int, note: StringBuilder): List<Int> {
        val stuck = mutableListOf<Int>()
        for (id in claim.closeTaskIds) {
            val closed = runCatching { removeTask(id) }.getOrDefault(false)
            if (closed) synchronized(kept) { kept.remove(id) } else stuck += id
            note.append("; main screen: closed background task $id ok=$closed")
            Log.i(TAG, "main screen: closed background task $id of $packageName before opening on display $displayId ok=$closed")
        }
        return stuck
    }

    /**
     * IActivityTaskManager.getTasks:按最近使用排序,shell 持有 REAL_GET_TASKS,能看到所有 App 的任务。
     * API 33+ 有带 displayId 的重载,优先用它;更早的版本取全部再按 TaskInfo.displayId 过滤。
     */
    private fun tasksOn(displayId: Int): List<Any> {
        val methods = taskManager.javaClass.methods.filter { it.name == "getTasks" }
        val withDisplay = methods.firstOrNull { it.parameterTypes.size == 4 }
        val tasks = if (withDisplay != null) {
            withDisplay.invoke(taskManager, MAX_TASKS, false, false, displayId)
        } else {
            methods.first { it.parameterTypes.size == 3 }.invoke(taskManager, MAX_TASKS, false, false)
        } as List<*>
        val displayField = TASK_INFO.getField("displayId")
        return tasks.filterNotNull().filter { displayField.getInt(it) == displayId }
    }

    /** 所有屏上的任务:带屏号的重载传 INVALID_DISPLAY 即不按屏过滤。 */
    private fun allTasks(): List<Any> {
        val methods = taskManager.javaClass.methods.filter { it.name == "getTasks" }
        val withDisplay = methods.firstOrNull { it.parameterTypes.size == 4 }
        val tasks = if (withDisplay != null) {
            withDisplay.invoke(taskManager, MAX_TASKS, false, false, Display.INVALID_DISPLAY)
        } else {
            methods.first { it.parameterTypes.size == 3 }.invoke(taskManager, MAX_TASKS, false, false)
        } as List<*>
        return tasks.filterNotNull()
    }

    private fun task(taskId: Int): Any? {
        val idField = TASK_INFO.getField("taskId")
        return allTasks().firstOrNull { idField.getInt(it) == taskId }
    }

    override fun displayOfTask(taskId: Int): Int = try {
        task(taskId)?.let { TASK_INFO.getField("displayId").getInt(it) } ?: -1
    } catch (t: Throwable) {
        Log.e(TAG, "displayOfTask failed", t)
        -1
    }

    override fun displayOfPackage(packageName: String): Int = try {
        val ours = actedDisplays()
        val displayField = TASK_INFO.getField("displayId")
        allTasks().filter { packageName in packagesOf(it) }.map { displayField.getInt(it) }.firstOrNull { it in ours } ?: -1
    } catch (t: Throwable) {
        Log.e(TAG, "displayOfPackage failed", t)
        -1
    }

    override fun displayOfPackageInUser(packageName: String, userId: Int): Int = try {
        val ours = actedDisplays()
        val displayField = TASK_INFO.getField("displayId")
        allTasks().filter { isCopy(it, packageName, userId) }.map { displayField.getInt(it) }.firstOrNull { it in ours } ?: -1
    } catch (t: Throwable) {
        Log.e(TAG, "displayOfPackageInUser failed", t)
        -1
    }

    override fun packageOfTask(taskId: Int): String? = try {
        task(taskId)?.let { t ->
            listOf("topActivity", "baseActivity").firstNotNullOfOrNull { (TASK_INFO.getField(it).get(t) as? ComponentName)?.packageName }
        }
    } catch (t: Throwable) {
        Log.e(TAG, "packageOfTask failed", t)
        null
    }

    override fun topTaskId(displayId: Int): Int = try {
        tasksOn(displayId).firstOrNull()?.let { TASK_INFO.getField("taskId").getInt(it) } ?: -1
    } catch (t: Throwable) {
        Log.e(TAG, "topTaskId failed", t)
        -1
    }

    override fun topActivity(displayId: Int): String? = try {
        if (!ownDisplay(displayId)) null else tasksOn(displayId).firstOrNull()?.let {
            (TASK_INFO.getField("topActivity").get(it) as? ComponentName)?.className
        }
    } catch (t: Throwable) {
        Log.e(TAG, "topActivity failed", t)
        null
    }

    /**
     * IActivityTaskManager.moveRootTaskToDisplay(taskId, displayId),即 `am display move-stack` 背后的调用。
     * 真机(安卓 14)手动验证:任务在虚拟屏与主屏之间双向都能挪。Mika 启动的任务都是根任务。
     */
    override fun moveTask(taskId: Int, displayId: Int): Boolean {
        if (isProtectedTaskId(taskId)) { // Build 90: never steal the home/launcher task, any caller
            Log.w(TAG, "moveTask refused: task $taskId is the home/launcher task")
            return false
        }
        return try {
            taskManager.javaClass.getMethod("moveRootTaskToDisplay", Int::class.java, Int::class.java)
                .invoke(taskManager, taskId, displayId)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "moveRootTaskToDisplay unavailable, falling back to am", t)
            exec("am", "display", "move-stack", "$taskId", "$displayId") == 0
        }
    }

    /**
     * 任务结束时留在主屏后面的任务:任务编号 → 键([AppsAfterTask.keyOf])。下次 Mika 打开同一份 App 时把它挪回来([resumeKept])。
     * 只在内存里:助手重启后不认得,打开时照常走启动入口(系统多半也会把这个后台任务拉过来)。
     */
    private val kept = HashMap<Int, String>()

    /**
     * 任务结束:按 [AppsAfterTask] 定下这块屏上每个任务的去留,留下的挪到主屏最后面,再释放这块屏(屏带着
     * FLAG_DESTROY_CONTENT_ON_REMOVAL,没挪走的随屏关掉)。顺序:定去留 → 挪留下的 → 再看一眼出声的 → 等它们退到看不见([SettleBehind])
     * → 还看得见的挪回这块屏 → 释放。静音由 Mika 在这之后还原,留下的 App 不会在还原时突然出声。
     *
     * 挪到最后面的做法(都是安卓原版的接口):先用 WindowContainerTransaction.setHidden 把任务藏起来,
     * 再 moveRootTaskToDisplay 挪到主屏(系统总是把它放在最上面,藏着就不显示、不拿焦点、不让用户正在用的页面暂停),
     * 接着在同一个事务里 reorder 到最后面并取消隐藏。隐藏或移动本身失败时照旧随屏关掉。
     *
     * 挪和收尾在 [launchLock] 里做;中间等过渡(最多 [SettleBehind.TIMEOUT_MS])不占着锁,别的任务照常能打开 App。
     * 这段时间里被别的任务拿到它屏上的不再管;留下的任务也要等收尾时才记进 [kept],等的时候 [resumeKept] 不会拿它。
     */
    override fun finishDisplay(displayId: Int, keep: Array<String>?, close: Array<String>?): Bundle? {
        val sorting = synchronized(launchLock) {
            if (!ownDisplay(displayId)) return null
            sortAndMove(displayId, keep, close)
        }
        val settled = settleBehind(sorting.moved.mapTo(LinkedHashSet()) { it.task.id })
        return synchronized(launchLock) { closeOut(displayId, sorting, settled) }
    }

    /** [finishDisplay] 的第一段:留下的([moved])已挪到主屏;[hidden] 是挪过去以后取消隐藏没做成的。 */
    private class Sorting(
        val moved: MutableList<AppsAfterTask.Fate>,
        val closed: MutableList<String>,
        val notes: MutableSet<String>,
        val hidden: Set<Int>,
    )

    private fun sortAndMove(displayId: Int, keep: Array<String>?, close: Array<String>?): Sorting {
        val closed = ArrayList<String>()
        val notes = LinkedHashSet<String>()
        // 已挪到主屏后面的;中途出错也照记,下次打开接得上
        val moved = ArrayList<AppsAfterTask.Fate>()
        val hidden = HashSet<Int>()
        try {
            val playing = playingUids()
            if (playing == null) notes += AppsAfterTask.NOTE_PLAYBACK_UNKNOWN
            val rows = tasksOn(displayId)
            val idField = TASK_INFO.getField("taskId")
            val byId = rows.associateBy { idField.getInt(it) }
            val fates = AppsAfterTask.decide(rows.map { afterTaskRow(it, playing) },
                AppsAfterTask.normalize(keep, myUser), AppsAfterTask.normalize(close, myUser))
            var supported = true
            for (f in fates) {
                if (!f.keep) { closed += AppsAfterTask.closedEntry(f); continue }
                if (!supported) { closed += AppsAfterTask.closedEntry(f.copy(keep = false, why = AppsAfterTask.Why.MoveUnsupported)); continue }
                when (keepBehind(byId.getValue(f.task.id))) {
                    Behind.OK -> moved += f
                    Behind.HIDDEN -> { moved += f; hidden += f.task.id }
                    Behind.UNSUPPORTED -> {
                        supported = false
                        notes += AppsAfterTask.NOTE_MOVE_UNSUPPORTED
                        closed += AppsAfterTask.closedEntry(f.copy(keep = false, why = AppsAfterTask.Why.MoveUnsupported))
                    }
                }
            }
            // 挪过去之后又出声的(没标过 keep):挪回这块屏,随屏关掉;挪不回就直接关
            val playingNow = if (moved.isEmpty()) null else playingUids()
            val nowLoud = moved.map { f -> AppsAfterTask.recheck(f, task(f.task.id)?.let { playingIn(it, playingNow) }) }.filter { !it.keep }
            for (f in nowLoud) {
                sendBackToClose(f.task.id, displayId)
                moved.removeAll { it.task.id == f.task.id }
                closed += AppsAfterTask.closedEntry(f)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "finishDisplay: cannot inspect tasks, closing the rest with the display", t)
            notes += "error ${t.javaClass.simpleName}"
        }
        return Sorting(moved, closed, notes, hidden)
    }

    /**
     * [finishDisplay] 的最后一段,在锁里:按 [SettleBehind.closeOut] 再定一次。等到超时还看得见的挪回这块屏随屏关掉
     * (和挪过去又出声的同一条路,不留在用户眼前),记成没留下([AppsAfterTask.Why.StillInFront]);已不在主屏的不再记;
     * 记下留下的,释放屏。没能等(读不了任务列表,[settled] 为 null)时照留,结果里写明没核对上。
     */
    private fun closeOut(displayId: Int, sorting: Sorting, settled: SettleBehind.Plan.Done?): Bundle {
        val (moved, closed, notes) = Triple(sorting.moved, sorting.closed, sorting.notes)
        if (settled == null) notes += AppsAfterTask.NOTE_SETTLE_UNKNOWN
        else try {
            // 等的时候不占锁:回到锁里再看一次,别的任务这会儿把它拿走了、或已经落定的,都不动
            val ids = moved.mapTo(LinkedHashSet()) { it.task.id }
            val final = SettleBehind.closeOut(ids, settled.fallback, seenOnMain(ids))
            for (f in moved.filter { it.task.id in final.fallback }) {
                Log.w(TAG, "task ${f.task.id} is still in front on the main screen, closing it with display $displayId")
                sendBackToClose(f.task.id, displayId)
                closed += AppsAfterTask.closedEntry(f.copy(keep = false, why = AppsAfterTask.Why.StillInFront))
            }
            if (final.fallback.isNotEmpty()) notes += AppsAfterTask.NOTE_STILL_IN_FRONT
            if (final.gone.isNotEmpty()) Log.i(TAG, "tasks ${final.gone} left the main screen while settling; not keeping them")
            moved.removeAll { it.task.id !in final.kept }
        } catch (t: Throwable) {
            Log.e(TAG, "finishDisplay: cannot recheck the main screen", t)
            notes += "error ${t.javaClass.simpleName}"
        }
        // 取消隐藏没做成的:留在主屏但最近任务里看不见,下次打开同一份时 resumeKept 挪回来补上取消隐藏
        val hidden = moved.count { it.task.id in sorting.hidden }
        if (hidden > 0) notes += "$hidden ${AppsAfterTask.NOTE_LEFT_HIDDEN}"
        synchronized(kept) { moved.forEach { kept[it.task.id] = it.key } }
        releaseDisplay(displayId)
        return Bundle().apply {
            putStringArray(AppsAfterTask.KEY_KEPT, moved.map { it.key }.toTypedArray())
            putStringArray(AppsAfterTask.KEY_CLOSED, closed.toTypedArray())
            putString(AppsAfterTask.KEY_NOTE, notes.joinToString("; ").ifEmpty { null })
        }
    }

    /** 不留的任务挪回 Mika 的屏 [displayId],随屏关掉;挪不回就直接关。 */
    private fun sendBackToClose(taskId: Int, displayId: Int) {
        if (!moveRoot(taskId, displayId)) removeTask(taskId)
    }

    /** OK:挪到主屏最后面了;HIDDEN:挪过去了,但取消隐藏没做成,还藏着;UNSUPPORTED:这台系统挪不了。 */
    private enum class Behind { OK, HIDDEN, UNSUPPORTED }

    /** 任务的一行给 [AppsAfterTask.decide]:键、是不是普通 App 的页面、是不是 Mika 自己的、此刻出不出声。 */
    private fun afterTaskRow(t: Any, playing: Map<Int, Set<String>>?): AppsAfterTask.Task {
        val user = runCatching { TASK_INFO.getField("userId").getInt(t) }.getOrDefault(myUser)
        val pkgs = packagesOf(t).distinct()
        val type = runCatching { TASK_INFO.getField("topActivityType").getInt(t) }.getOrNull()
        return AppsAfterTask.Task(
            id = TASK_INFO.getField("taskId").getInt(t),
            keys = pkgs.map { AppsAfterTask.keyOf(it, user, myUser) },
            standard = type == null || type == ACTIVITY_TYPE_UNDEFINED || type == ACTIVITY_TYPE_STANDARD,
            own = pkgs.any { it in ownPackages },
            playing = playingIn(t, playing),
            muted = synchronized(muted) { pkgs.any { muted.contains(AppsAfterTask.keyOf(it, user, myUser)) } },
        )
    }

    private val ownPackages: Set<String> by lazy {
        runCatching { context.packageManager.getPackagesForUid(allowedUid)?.toSet() }.getOrNull().orEmpty()
    }

    /** 这个任务的 App(同一份用户里的)此刻在出声;读不到为 null。 */
    private fun playingIn(task: Any, playing: Map<Int, Set<String>>?): Boolean? {
        playing ?: return null
        val user = runCatching { TASK_INFO.getField("userId").getInt(task) }.getOrNull()
        val pkgs = packagesOf(task)
        return playing.any { (uid, owners) -> (user == null || uid / PER_USER_RANGE == user) && pkgs.any { it in owners } }
    }

    /**
     * 此刻正在播放的 uid → 这个 uid 的包。先问音频服务(AudioManager.getActivePlaybackConfigurations,
     * 带 MODIFY_AUDIO_ROUTING 时才给出 uid);拿到的 uid 被隐去时改读 `dumpsys audio`。只认播放器状态为 started 的
     * (被 Mika 静音的照样算在播:静音只是没声,还原就响)。都读不到为 null。
     */
    private fun playingUids(): Map<Int, Set<String>>? {
        val uids = runCatching {
            val configs = context.getSystemService(AudioManager::class.java).activePlaybackConfigurations
            val uidOf = AudioPlaybackConfiguration::class.java.getMethod("getClientUid")
            val stateOf = AudioPlaybackConfiguration::class.java.getMethod("getPlayerState")
            val rows = configs.map { (uidOf.invoke(it) as Int) to (stateOf.invoke(it) as Int) }
            if (rows.any { it.first < 0 }) null
            else rows.filter { it.second == AppsAfterTask.PLAYER_STATE_STARTED }.map { it.first }.toSet()
        }.onFailure { Log.w(TAG, "playback configurations unavailable", it) }.getOrNull()
            ?: sh("dumpsys", "audio").takeIf { it.first == 0 }?.second?.let(AppsAfterTask::playingUids)
            ?: return null
        return uids.associateWith { uid ->
            runCatching { context.packageManager.getPackagesForUid(uid)?.toSet() }.getOrNull().orEmpty()
        }
    }

    /**
     * 把 Mika 屏上的任务 [row] 挪到主屏最后面。移动成功后 reorder/取消隐藏没做成也不删任务:还看得见的交给 [settleBehind] 等过渡、
     * 再排到后面;一直藏着的返回 [Behind.HIDDEN],结果里写明,下次 [resumeKept] 挪回来时取消隐藏。
     */
    private fun keepBehind(row: Any): Behind {
        val id = TASK_INFO.getField("taskId").getInt(row)
        val token = runCatching { TASK_INFO.getField("token").get(row) }.getOrNull() ?: return Behind.UNSUPPORTED
        if (!transact { wct -> wctCall(wct, "setHidden", token, true) }) return Behind.UNSUPPORTED
        if (!moveRoot(id, Display.DEFAULT_DISPLAY)) {
            transact { wct -> wctCall(wct, "setHidden", token, false) }
            return Behind.UNSUPPORTED
        }
        // 隐藏着 reorder 再取消隐藏,否则系统不挪它;两步放在同一个事务里。
        val placed = transact { wct ->
            wctCall(wct, "reorder", token, false)
            wctCall(wct, "setHidden", token, false)
        }
        if (placed) return Behind.OK
        // 别把它留在隐藏状态;取消隐藏后在上面的,交给 settleBehind 再排到后面。
        if (transact { wct -> wctCall(wct, "setHidden", token, false) }) return Behind.OK
        Log.w(TAG, "task $id is still hidden on the main screen; resumeKept will unhide it")
        return Behind.HIDDEN
    }

    /** [ids] 里此刻还在主屏上的任务,和它们看不看得见;读不到 isVisible 时按「是不是主屏最上面的任务」看(那里的任务按最近使用排,只作退路)。 */
    private fun seenOnMain(ids: Set<Int>): List<SettleBehind.Seen> {
        if (ids.isEmpty()) return emptyList()
        val idField = TASK_INFO.getField("taskId")
        val visibleField = runCatching { TASK_INFO.getField("isVisible") }.getOrNull()
        return tasksOn(Display.DEFAULT_DISPLAY).withIndex().mapNotNull { (index, row) ->
            val id = idField.getInt(row)
            if (id !in ids) null else SettleBehind.Seen(id, onMain = true, visible = visibleField?.getBoolean(row) ?: (index == 0))
        }
    }

    /**
     * 等挪到主屏的任务 [moved] 退到用户看不见的地方,规则见 [SettleBehind]。不在 [launchLock] 里调:要等最多 [SettleBehind.TIMEOUT_MS]。
     * 读不了任务列表时返回 null(调用方照留,结果里写明没核对上)。
     */
    private fun settleBehind(moved: Set<Int>): SettleBehind.Plan.Done? = try {
        val start = SystemClock.uptimeMillis()
        var lastReorder: Long? = null
        var watching = moved
        val gone = LinkedHashSet<Int>()
        var done: SettleBehind.Plan.Done? = null
        while (done == null) {
            val now = SystemClock.uptimeMillis()
            when (val plan = SettleBehind.plan(watching, seenOnMain(watching), now - start, lastReorder?.let { now - it })) {
                is SettleBehind.Plan.Done -> done = plan.copy(gone = plan.gone + gone)
                is SettleBehind.Plan.Wait -> {
                    gone += plan.gone
                    watching = watching - plan.gone
                    if (plan.reorder.isNotEmpty()) {
                        lastReorder = now
                        sendToBack(plan.reorder)
                    }
                    Thread.sleep(SettleBehind.POLL_MS)
                }
            }
        }
        if (done.fallback.isNotEmpty()) Log.w(TAG, "moved tasks ${done.fallback} are still visible on the main screen after ${SettleBehind.TIMEOUT_MS}ms")
        done
    } catch (t: Throwable) {
        Log.e(TAG, "cannot watch moved tasks settle on the main screen", t)
        null
    }

    /** 把主屏上的这些任务再排到最后面(过渡还没完的不算失败,下一轮再看)。 */
    private fun sendToBack(ids: Set<Int>) {
        val idField = TASK_INFO.getField("taskId")
        for (row in tasksOn(Display.DEFAULT_DISPLAY)) {
            val id = idField.getInt(row)
            if (id !in ids) continue
            Log.w(TAG, "moved task $id is still visible on the main screen, sending it back")
            val token = runCatching { TASK_INFO.getField("token").get(row) }.getOrNull() ?: continue
            transact { wct -> wctCall(wct, "reorder", token, false) }
        }
    }

    /** IActivityTaskManager.moveRootTaskToDisplay;接口不在时退回 `am display move-stack`(同一个调用)。 */
    private fun moveRoot(taskId: Int, displayId: Int): Boolean = moveTask(taskId, displayId)

    /** IActivityTaskManager.removeTask(关掉任务,和最近任务里划掉一样);不行退回 `am stack remove`。 */
    private fun removeTask(taskId: Int): Boolean {
        if (isProtectedTaskId(taskId)) { // Build 90: never close the home/launcher task, any caller
            Log.w(TAG, "removeTask refused: task $taskId is the home/launcher task")
            return false
        }
        return try {
            taskManager.javaClass.getMethod("removeTask", Int::class.java).invoke(taskManager, taskId) as Boolean
        } catch (t: Throwable) {
            Log.w(TAG, "removeTask unavailable, falling back to am", t)
            exec("am", "stack", "remove", "$taskId") == 0
        }
    }

    /** 建一个 WindowContainerTransaction,经 IWindowOrganizerController.applyTransaction 交给系统;哪一步不行返回 false。 */
    @SuppressLint("PrivateApi")
    private fun transact(build: (Any) -> Unit): Boolean = try {
        val wct = WCT.getConstructor().newInstance()
        build(wct)
        val controller = taskManager.javaClass.getMethod("getWindowOrganizerController").invoke(taskManager)!!
        controller.javaClass.methods.first { it.name == "applyTransaction" && it.parameterTypes.size == 1 }.invoke(controller, wct)
        true
    } catch (t: Throwable) {
        Log.w(TAG, "window container transaction failed", t)
        false
    }

    @SuppressLint("PrivateApi")
    private fun wctCall(wct: Any, method: String, token: Any, flag: Boolean) {
        WCT.getMethod(method, Class.forName("android.window.WindowContainerToken"), Boolean::class.javaPrimitiveType).invoke(wct, token, flag)
    }

    /** 主屏上(没在用户眼前)的、上次任务留下的这份 App 的任务。 */
    private fun keptOnMain(packageName: String, userId: Int): List<Any> {
        val ids = synchronized(kept) { kept.keys.toSet() }
        if (ids.isEmpty()) return emptyList()
        val idField = TASK_INFO.getField("taskId")
        val displayField = TASK_INFO.getField("displayId")
        val visibleField = runCatching { TASK_INFO.getField("isVisible") }.getOrNull()
        val all = allTasks()
        // 已经不在的任务不再记着
        synchronized(kept) { kept.keys.retainAll(all.map { idField.getInt(it) }.toSet()) }
        return all.filter { t ->
            idField.getInt(t) in ids && displayField.getInt(t) == Display.DEFAULT_DISPLAY && isCopy(t, packageName, userId) &&
                visibleField?.getBoolean(t) != true
        }
    }

    /** 把留在主屏后面的那个任务挪回 Mika 的屏;没有、或挪不了返回 false(调用方照常启动)。 */
    private fun resumeKept(displayId: Int, packageName: String, userId: Int): Boolean {
        val row = runCatching { keptOnMain(packageName, userId).firstOrNull() }.getOrNull() ?: return false
        val id = TASK_INFO.getField("taskId").getInt(row)
        if (!moveRoot(id, displayId)) return false
        // 收尾时没来得及取消隐藏的,挪回来补一次。
        val token = runCatching { TASK_INFO.getField("token").get(row) }.getOrNull()
        if (token != null && !transact { wct -> wctCall(wct, "setHidden", token, false) }) {
            Log.w(TAG, "task $id is still hidden after moving it back to display $displayId")
        }
        synchronized(kept) { kept.remove(id) }
        return true
    }

    /** 冷启动前关掉上次任务留在主屏后面的那份(Mika 自己留下的,不是用户的状态)。 */
    private fun dropKept(packageName: String, userId: Int) {
        keptOnMain(packageName, userId).forEach { t ->
            val id = TASK_INFO.getField("taskId").getInt(t)
            if (removeTask(id)) synchronized(kept) { kept.remove(id) }
        }
    }

    /** 主屏任务的记录:Agent 动作前开始盯,见 [MainScreenWatch]。第一次用到才建(线程、任务栈监听)。 */
    private val mainWatch by lazy { MainScreenWatch({ taskManager }, ::taskRows) }

    override fun watchMainScreen(windowMs: Int): Int = try {
        mainWatch.watch(windowMs)
    } catch (t: Throwable) {
        Log.e(TAG, "watchMainScreen failed", t)
        -1
    }

    override fun mainArrivals(sinceUptimeMs: Long): Bundle? = try {
        mainWatch.arrivals(sinceUptimeMs)
    } catch (t: Throwable) {
        Log.e(TAG, "mainArrivals failed", t)
        null
    }

    override fun userOfTask(taskId: Int): Int = try {
        task(taskId)?.let { TASK_INFO.getField("userId").getInt(it) } ?: -1
    } catch (t: Throwable) {
        Log.e(TAG, "userOfTask failed", t)
        -1
    }

    /** 所有屏上的任务,换成 [MainScreenLog.Task];页面种类读不到时当作普通 App 的页面。 */
    private fun taskRows(): List<MainScreenLog.Task> {
        val id = TASK_INFO.getField("taskId")
        val display = TASK_INFO.getField("displayId")
        val user = runCatching { TASK_INFO.getField("userId") }.getOrNull()
        val type = runCatching { TASK_INFO.getField("topActivityType") }.getOrNull()
        return allTasks().map { t ->
            val top = TASK_INFO.getField("topActivity").get(t) as? ComponentName
            MainScreenLog.Task(
                taskId = id.getInt(t),
                displayId = display.getInt(t),
                packageName = top?.packageName ?: (TASK_INFO.getField("baseActivity").get(t) as? ComponentName)?.packageName,
                userId = user?.getInt(t) ?: -1,
                topActivity = top?.className,
                standard = type?.getInt(t)?.let { it == ACTIVITY_TYPE_UNDEFINED || it == ACTIVITY_TYPE_STANDARD } ?: true,
            )
        }
    }

    override fun injectKey(displayId: Int, keyCode: Int): Boolean {
        // Scoped keys additionally require a display owned by this agent shell. Build 90 exception:
        // HOME/BACK/RECENTS on display 0 (explicit screen/target=main request) — launcher protection
        // guards claim move/close, it must never block pressing Home on the owner's screen.
        if (!PressKeys.isAllowed(keyCode) ||
            (!PressKeys.isAllowed(keyCode, PressKeys.Scope.AnyDisplay) && !ownDisplay(displayId) &&
                !(displayId == Display.DEFAULT_DISPLAY && PressKeys.isNavigationKey(keyCode)))) {
            Log.w(TAG, "refused key $keyCode")
            return false
        }
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val up = KeyEvent.changeAction(down, KeyEvent.ACTION_UP)
        return injectPair(down, up, displayId) { exec("input", "-d", "$displayId", "keyevent", "$keyCode") == 0 }
    }

    override fun musicVolumeState(): Bundle? = runCatching {
        val audio = context.getSystemService(AudioManager::class.java)
        Bundle().apply {
            putInt("current", audio.getStreamVolume(AudioManager.STREAM_MUSIC))
            putInt("max", audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
            putBoolean("muted", audio.isStreamMute(AudioManager.STREAM_MUSIC))
        }
    }.getOrNull()

    /**
     * Build 64: the phone's media sessions, as shell (the app itself cannot list other apps' sessions without a
     * notification listener). Read-only; see IMikaShell.mediaSessions for the shape.
     *
     * Build 71: on this phone the shell does NOT hold MEDIA_CONTENT_CONTROL, so getActiveSessions(null) throws
     * SecurityException ("Missing permission to control media") — the Binder route never answered here, and the
     * swallowed exception read as "no helper" in phone.status / phone.now_playing with the helper up. When the
     * Binder route throws, fall back to `dumpsys media_session`, which the shell can read, parsed by
     * [MediaSessionDump] into the same Bundle. A dump without the sessions marker is a failure (null), never
     * evidence of nothing playing; a valid empty dump is an empty Bundle. Logs carry codes only — no title,
     * artist or package.
     */
    private fun mediaControllers(): List<MediaController> =
        context.getSystemService(MediaSessionManager::class.java).getActiveSessions(null)

    override fun mediaSessions(): Bundle? = try {
        val sessions = mediaControllers()
        mediaSessionsBundle(
            packages = sessions.map { it.packageName },
            states = sessions.map { it.playbackState?.state ?: 0 },
            actions = sessions.map { it.playbackState?.actions ?: 0L },
            titles = sessions.map { it.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) },
            artists = sessions.map { m ->
                m.metadata?.let { it.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: it.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) }
            },
            errors = sessions.map { it.playbackState?.errorMessage?.toString() },
            positions = sessions.map { it.playbackState?.position ?: -1L },
            durations = sessions.map { it.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: -1L },
            positionUpdatedAts = sessions.map { it.playbackState?.lastPositionUpdateTime ?: 0L },
            speeds = sessions.map { it.playbackState?.playbackSpeed ?: 0f },
        )
    } catch (t: Throwable) {
        Log.w(TAG, "mediaSessions binder failed: ${t.javaClass.simpleName}; trying dumpsys")
        mediaSessionsFromDump()
    }

    /** Build 71 fallback: the same sessions from `dumpsys media_session`; null when the dump cannot be read. */
    private fun mediaSessionsFromDump(): Bundle? {
        val (code, dump) = sh("dumpsys", "media_session")
        val entries = if (code == 0) MediaSessionDump.parse(dump) else null
        if (entries == null) {
            Log.w(TAG, "mediaSessions dump failed")
            return null
        }
        return mediaSessionsBundle(
            packages = entries.map { it.packageName },
            states = entries.map { it.state },
            actions = entries.map { it.actions },
            titles = entries.map { it.title },
            artists = entries.map { it.artist },
            errors = entries.map { it.error },
            positions = entries.map { it.positionMs },
            durations = entries.map { it.durationMs },
            positionUpdatedAts = entries.map { it.updatedAtMs },
            speeds = entries.map { it.speed },
        )
    }

    /**
     * The parallel arrays of IMikaShell.mediaSessions. Build 70 (phone.now_playing) added position/duration and
     * when the position was last true, so the app can extrapolate a playing session without another call; an
     * older helper simply does not send them and the app reads position/duration as unknown. -1/0 = unknown.
     */
    private fun mediaSessionsBundle(
        packages: List<String>,
        states: List<Int>,
        actions: List<Long>,
        titles: List<String?>,
        artists: List<String?>,
        errors: List<String?>,
        positions: List<Long>,
        durations: List<Long>,
        positionUpdatedAts: List<Long>,
        speeds: List<Float>,
    ): Bundle = Bundle().apply {
        putStringArray("packages", packages.toTypedArray())
        putIntArray("states", states.toIntArray())
        putLongArray("actions", actions.toLongArray())
        putStringArray("titles", titles.toTypedArray())
        putStringArray("artists", artists.toTypedArray())
        putStringArray("errors", errors.toTypedArray())
        putLongArray("positions", positions.toLongArray())
        putLongArray("durations", durations.toLongArray())
        putLongArray("positionUpdatedAts", positionUpdatedAts.toLongArray())
        putFloatArray("speeds", speeds.toFloatArray())
    }

    override fun mediaPlayFromSearch(packageName: String, query: String): Int = try {
        val session = mediaControllers().firstOrNull { it.packageName == packageName }
        if (session == null) 1 else {
            session.transportControls.playFromSearch(query, Bundle())
            0
        }
    } catch (t: Throwable) {
        Log.e(TAG, "mediaPlayFromSearch failed", t)
        3
    }

    /**
     * Build 65: the link's rescue copy kept as shell, where uninstalling the app does not reach (the app's own data and its
     * Block Store copy are not enough: the 03/12 reinstall came back unpaired). One file per served package (build 66,
     * see [HelperStateFiles]), directory 0700 and file 0600 owned by shell: no app can read it, only shell (that is,
     * whoever already has adb on this phone). Written atomically.
     */
    private val rescueDir = java.io.File(HelperStateFiles.DIR)

    /**
     * One shell-only copy: [file] named after the served package; [legacy] the fixed name builds 65/66 used, read once
     * (release package only) and retired as soon as [file] holds a copy or the copy is cleared.
     */
    private class ShellOnlyCopy(val file: java.io.File, val legacy: java.io.File?)

    private fun shellOnlyCopy(name: String?, legacyName: String?): ShellOnlyCopy? =
        name?.let { ShellOnlyCopy(java.io.File(rescueDir, it), legacyName?.let { l -> java.io.File(rescueDir, l) }) }

    private val rescueCopy = shellOnlyCopy(
        HelperStateFiles.linkRescue(servedPackage), HelperStateFiles.legacy(servedPackage, HelperStateFiles.LEGACY_LINK_RESCUE),
    )

    override fun saveLinkRescue(data: ByteArray?): Boolean = saveShellOnly(rescueCopy, data, RESCUE_MAX_BYTES, "saveLinkRescue")

    override fun loadLinkRescue(): ByteArray? = loadShellOnly(rescueCopy, RESCUE_MAX_BYTES, "loadLinkRescue")

    override fun clearLinkRescue(): Boolean = clearShellOnly(rescueCopy, "clearLinkRescue")

    /**
     * Build 66: the app's adb key and paired flag ([com.wangzan101.mika.core.adb.AdbKeyCopy]), kept like the rescue copy.
     * The key grants an adb shell; this file is readable by shell only, so whoever can read it already has that shell.
     */
    private val adbKeyCopy = shellOnlyCopy(
        HelperStateFiles.adbKey(servedPackage), HelperStateFiles.legacy(servedPackage, HelperStateFiles.LEGACY_ADB_KEY),
    )

    override fun saveAdbKeyCopy(data: ByteArray?): Boolean =
        saveShellOnly(adbKeyCopy, data, com.wangzan101.mika.core.adb.AdbKeyCopy.MAX_BYTES, "saveAdbKeyCopy")

    override fun loadAdbKeyCopy(): ByteArray? = loadShellOnly(adbKeyCopy, com.wangzan101.mika.core.adb.AdbKeyCopy.MAX_BYTES, "loadAdbKeyCopy")

    override fun clearAdbKeyCopy(): Boolean = clearShellOnly(adbKeyCopy, "clearAdbKeyCopy")

    /** Saves [data] as [copy]; a copy with no valid package name is refused (null). */
    private fun saveShellOnly(copy: ShellOnlyCopy?, data: ByteArray?, max: Int, what: String): Boolean = try {
        if (copy == null) {
            Log.e(TAG, "$what refused: no valid package to name the copy")
            false
        } else if (data == null || data.isEmpty() || data.size > max) false else synchronized(copy) {
            // The new name holds the copy now: the fixed-name one must never be read back instead of it.
            writeShellOnly(copy.file, data).also { saved -> if (saved) copy.legacy?.delete() }
        }
    } catch (t: Throwable) {
        Log.e(TAG, "$what failed", t)
        false
    }

    /** One shell-only file under [rescueDir]: directory 0700, file 0600, written to a temp file, synced, then renamed. */
    private fun writeShellOnly(file: java.io.File, data: ByteArray): Boolean {
        rescueDir.mkdirs()
        android.system.Os.chmod(rescueDir.path, 0b111_000_000) // 0700
        val tmp = java.io.File(rescueDir, file.name + ".tmp")
        tmp.outputStream().use { out -> out.write(data); out.fd.sync() }
        android.system.Os.chmod(tmp.path, 0b110_000_000) // 0600
        return tmp.renameTo(file)
    }

    private fun loadShellOnly(copy: ShellOnlyCopy?, max: Int, what: String): ByteArray? = try {
        if (copy == null) null else synchronized(copy) {
            fun read(f: java.io.File) = if (f.isFile) f.readBytes().takeIf { it.size in 1..max } else null
            read(copy.file) ?: copy.legacy?.let { old ->
                // A build 65/66 copy under the fixed name moves to the new name once (then only that one is read); a
                // failed move still hands it back, so the reinstall is not left without it.
                read(old)?.also { b -> if (runCatching { writeShellOnly(copy.file, b) }.getOrDefault(false)) old.delete() }
            }
        }
    } catch (t: Throwable) {
        Log.e(TAG, "$what failed", t)
        null
    }

    private fun clearShellOnly(copy: ShellOnlyCopy?, what: String): Boolean = try {
        copy != null && synchronized(copy) {
            fun gone(f: java.io.File?) = f == null || !f.exists() || f.delete()
            // Both names: a forgotten copy must not come back from the fixed-name file.
            gone(copy.file) and gone(copy.legacy)
        }
    } catch (t: Throwable) {
        Log.e(TAG, "$what failed", t)
        false
    }

    /** 自有虚拟屏上的 Ctrl+A / Ctrl+V,同时发送修饰键按下和抬起;松开修饰键失败不会把已经发出的正文判成未发送。 */
    override fun injectCtrlKey(displayId: Int, keyCode: Int): Int {
        if (!ownDisplay(displayId)) return AsciiTextKeys.NOT_SENT
        if (keyCode != KeyEvent.KEYCODE_A && keyCode != KeyEvent.KEYCODE_V) {
            Log.w(TAG, "refused ctrl key $keyCode")
            return AsciiTextKeys.NOT_SENT
        }
        val now = SystemClock.uptimeMillis()
        val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        fun event(code: Int, action: Int, modifiers: Int) = KeyEvent(
            now, SystemClock.uptimeMillis(), action, code, 0, modifiers,
            VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD,
        )
        var modifierDown = false
        try {
            if (!inject(event(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.ACTION_DOWN, 0), displayId)) return AsciiTextKeys.NOT_SENT
            modifierDown = true
            if (!inject(event(keyCode, KeyEvent.ACTION_DOWN, meta), displayId)) return AsciiTextKeys.NOT_SENT
            val up = event(keyCode, KeyEvent.ACTION_UP, meta)
            return if (inject(up, displayId) || inject(up, displayId)) AsciiTextKeys.DISPATCHED else AsciiTextKeys.UNCONFIRMED
        } finally {
            if (modifierDown) {
                val up = event(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.ACTION_UP, 0)
                if (ownDisplay(displayId) && !inject(up, displayId) && !inject(up, displayId)) {
                    Log.w(TAG, "could not release Ctrl on display $displayId")
                }
            }
        }
    }

    @SuppressLint("DiscouragedPrivateApi")
    override fun injectAsciiText(displayId: Int, taskId: Int, packageName: String, text: String): Int {
        if (displayId <= Display.DEFAULT_DISPLAY || !ownDisplay(displayId) || taskId < 0 || !AsciiTextKeys.supports(text)) {
            return AsciiTextKeys.NOT_SENT
        }
        val (events, targetUid) = runCatching {
            val task = tasksOn(displayId).firstOrNull() ?: return AsciiTextKeys.NOT_SENT
            val top = TASK_INFO.getField("topActivity").get(task) as? ComponentName
            if (TASK_INFO.getField("taskId").getInt(task) != taskId || top?.packageName != packageName) {
                return AsciiTextKeys.NOT_SENT
            }
            val uid = if (Build.VERSION.SDK_INT >= 33) {
                val user = TASK_INFO.getField("userId").getInt(task)
                val pm = context.packageManager
                (pm.javaClass.getMethod("getPackageUidAsUser", String::class.java, Int::class.java, Int::class.java)
                    .invoke(pm, packageName, 0, user) as Int).takeIf { it >= 0 } ?: return AsciiTextKeys.NOT_SENT
            } else null
            val keys = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray())
                ?.takeIf { it.isNotEmpty() } ?: return AsciiTextKeys.NOT_SENT
            keys to uid
        }.getOrElse { return AsciiTextKeys.NOT_SENT }

        for (event in events) {
            if (!ownDisplay(displayId) || (targetUid == null && topTaskId(displayId) != taskId)) {
                return AsciiTextKeys.UNCONFIRMED
            }
            event.source = InputDevice.SOURCE_KEYBOARD
            val sent = if (targetUid != null) injectTo(event, displayId, targetUid)
                else inject(event, displayId, waitForFinish = true)
            // A failed dispatch can leave a prefix. Never replay it through another input route.
            if (!sent) return AsciiTextKeys.UNCONFIRMED
        }
        return AsciiTextKeys.DISPATCHED
    }

    override fun listUsers(): String? = sh("pm", "list", "users").takeIf { it.first == 0 }?.second

    override fun listPackages(userId: Int): String? =
        sh("pm", "list", "packages", "--user", "$userId").takeIf { it.first == 0 }?.second

    override fun isSystemPackage(packageName: String): Boolean = try {
        val flags = context.packageManager.getApplicationInfo(packageName, 0).flags
        flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    override fun injectTap(displayId: Int, x: Int, y: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), 0)
        val up = MotionEvent.obtain(now, now + TAP_MS, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), 0)
        return try {
            down.source = InputDevice.SOURCE_TOUCHSCREEN
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            injectPair(down, up, displayId) { exec("input", "-d", "$displayId", "tap", "$x", "$y") == 0 }
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    /**
     * 一根手指的一笔:按下、按 [times] 逐点移动、在最后一点抬起;每个事件到了它的时刻才注入(事件时间就是那一刻),
     * App 看到的速度就是 Mika 排好的快慢。只发到 Mika 自己的屏。按下没注入成功返回 false(调用方改走别的路);
     * 按下之后中途哪个点没注入成功也照样往下走,最后一定补发抬起,不让手指一直按着。
     */
    override fun injectStroke(displayId: Int, xs: IntArray, ys: IntArray, times: LongArray): Boolean {
        if (!ownDisplay(displayId)) return false
        val n = times.size
        if (n < 2 || n > STROKE_MAX_POINTS || xs.size != n || ys.size != n || times[0] != 0L ||
            times.last() > STROKE_MAX_MS || (1 until n).any { times[it] < times[it - 1] }
        ) return false
        val down = SystemClock.uptimeMillis()
        fun event(i: Int, action: Int): MotionEvent {
            val props = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
            val coords = MotionEvent.PointerCoords().apply { x = xs[i].toFloat(); y = ys[i].toFloat(); pressure = 1f; size = 1f }
            return MotionEvent.obtain(down, down + times[i], action, 1, arrayOf(props), arrayOf(coords), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        }
        fun send(i: Int, action: Int): Boolean {
            val wait = down + times[i] - SystemClock.uptimeMillis()
            if (wait > 0) SystemClock.sleep(wait)
            val e = event(i, action)
            return try { inject(e, displayId) } finally { e.recycle() }
        }
        if (!send(0, MotionEvent.ACTION_DOWN)) return false
        for (i in 1 until n) send(i, MotionEvent.ACTION_MOVE)
        return send(n - 1, MotionEvent.ACTION_UP) || send(n - 1, MotionEvent.ACTION_UP)
    }

    private inline fun injectPair(down: InputEvent, up: InputEvent, displayId: Int, fallback: () -> Boolean): Boolean =
        sendPair({ inject(down, displayId) }, { inject(up, displayId) }, fallback)

    /**
     * `appops set <pkg> PLAY_AUDIO ignore`;首次静音时记下原模式(同时落文件),取消静音时恢复。
     * 原来没设置过的恢复成 allow,不写 default(见 [AudioMuteLedger.restoreMode])。
     * 命令失败返回 false,且不记录原模式(读不到原值就不改)。作用在 Mika 所在的用户上(本来那份)。
     */
    override fun setAudioMuted(packageName: String, muted: Boolean): Boolean = audioMuted(packageName, null, muted)

    /** 同 [setAudioMuted],作用在 [userId] 那份用户里的那份(分身、工作资料);记录按 [AppAudioKey] 分开记。 */
    override fun setAudioMutedInUser(packageName: String, userId: Int, muted: Boolean): Boolean {
        if (userId == myUser) return audioMuted(packageName, null, muted)
        return audioMuted(packageName, otherUser(userId) ?: return false, muted)
    }

    private fun audioMuted(packageName: String, user: Int?, muted: Boolean): Boolean = synchronized(this.muted) {
        val key = AppAudioKey.of(packageName, user)
        if (muted) {
            if (!this.muted.contains(key)) {
                val (code, out) = appops("get", packageName, user)
                if (code != 0) return false
                this.muted.put(key, parsePlayAudioMode(out))
            }
            appops("set", packageName, user, "ignore").first == 0
        } else {
            val ok = appops("set", packageName, user, AudioMuteLedger.restoreMode(this.muted[key])).first == 0
            if (ok) this.muted.remove(key)
            ok
        }
    }

    /** 启动时把上次没来得及恢复的包还原(只动记录里的)。 */
    fun recoverMuted() {
        synchronized(muted) { muted.restoreAll(::writeRecorded) }
    }

    /** 按记录的键写回一项;键不合格式的当作已处理,免得一直留着。 */
    private fun writeRecorded(key: String, mode: String): Boolean {
        val (pkg, user) = AppAudioKey.parse(key) ?: return true
        return appops("set", pkg, user, mode).first == 0
    }

    /** [user] 为空是 Mika 所在的用户。 */
    private fun appops(verb: String, packageName: String, user: Int?, mode: String? = null): Pair<Int, String> {
        val u = (user ?: myUser).toString()
        return if (mode == null) sh("appops", verb, "--user", u, packageName, "PLAY_AUDIO")
        else sh("appops", verb, "--user", u, packageName, "PLAY_AUDIO", mode)
    }

    /** 别的用户编号原样给出;就是 Mika 所在的用户时为 null(按本来那份处理);不合法时也为 null,调用方据此拒绝。 */
    private fun otherUser(userId: Int): Int? = userId.takeIf { it >= 0 && it != myUser }

    override fun getAudioMode(packageName: String): String? = audioMode(packageName, null)

    override fun getAudioModeInUser(packageName: String, userId: Int): String? {
        if (userId == myUser) return audioMode(packageName, null)
        return audioMode(packageName, otherUser(userId) ?: return null)
    }

    private fun audioMode(packageName: String, user: Int?): String? {
        val (code, out) = appops("get", packageName, user)
        return if (code == 0) parsePlayAudioMode(out) else null
    }

    /** "default"(没设置过)按 allow 写,理由同 [AudioMuteLedger.restoreMode]。 */
    override fun setAudioMode(packageName: String, mode: String): Boolean = audioMode(packageName, null, mode)

    override fun setAudioModeInUser(packageName: String, userId: Int, mode: String): Boolean {
        if (userId == myUser) return audioMode(packageName, null, mode)
        return audioMode(packageName, otherUser(userId) ?: return false, mode)
    }

    private fun audioMode(packageName: String, user: Int?, mode: String): Boolean {
        if (!MODE_RE.matches(mode)) return false
        val ok = appops("set", packageName, user, AudioMuteLedger.restoreMode(mode)).first == 0
        if (ok) synchronized(muted) { muted.remove(AppAudioKey.of(packageName, user)) }
        return ok
    }

    /** Window protection verdict (secure/password flags) for Mika's own virtual display only; never window content. */
    override fun virtualWindowProtection(displayId: Int): Int {
        val unknown = VirtualWindowProtection.Unknown.code
        if (displayId == Display.DEFAULT_DISPLAY || !ownDisplay(displayId)) return unknown
        val process = try {
            ProcessBuilder("/system/bin/dumpsys", "-t", "2", "window", "--proto").redirectErrorStream(true).start()
        } catch (_: Exception) {
            return unknown
        }
        val read = java.util.concurrent.FutureTask {
            process.inputStream.use { VirtualWindowProtection.inspect(it, displayId) }
        }
        Thread(read, "mika-window-protection").apply { isDaemon = true; start() }
        return try {
            if (!process.waitFor(3, TimeUnit.SECONDS) || process.exitValue() != 0 || !ownDisplay(displayId)) unknown
            else read.get(1, TimeUnit.SECONDS).code
        } catch (_: Exception) {
            unknown
        } finally {
            process.destroyForcibly()
        }
    }

    /**
     * Opens [packageName] on the phone's main screen, in front of the user, because the owner asked for it (the
     * only launch here that does not go to a Mika display; the caller has already applied the local authorization).
     * An app that has a task on one of Mika's displays is refused ([START_IN_USE_BY_OTHER]): launching it again would
     * only bring that task forward on its own display, and the owner would be told it opened when it did not.
     * Same launcher entry and same shell-side start as [startApp], with the default display as target.
     */
    override fun startAppOnMain(packageName: String): Int = startAppOnMainInUser(packageName, myUser)

    /**
     * Build 78 (owner, 15/12): [startAppOnMain] for another copy of the app (dual apps, e.g. user 999). The owner's
     * screen shows the copy the agent uses when asked — on his phone the normal Muse is Sam's and the copy is
     * Shaun's, so "voltar pro nosso chat" must open u999 in front of him, never u0. Another user is judged by the
     * same [AppCopies] rules as [startAppInUser] (usable, or startable and started first; private/paused/other
     * people's users are never touched).
     */
    override fun startAppOnMainInUser(packageName: String, userId: Int): Int {
        val mark = traceMark()
        val stack = runCatching { Throwable().stackTrace.take(12).joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" } }.getOrDefault("")
        traceStart("main_begin", Display.DEFAULT_DISPLAY, packageName, userId) {
            " agentWindowsBefore=${agentWindowsDesc()} mainTasks=[${tasksSeen(Display.DEFAULT_DISPLAY)}] stack=$stack" }
        val code = try { synchronized(launchLock) { startAppOnMainInner(packageName, userId) } } catch (t: Throwable) {
            Log.e(TAG, "build95 start stage=main_threw uid=${Process.myUid()} pkg=$packageName user=$userId", t)
            traceStart("main_threw", Display.DEFAULT_DISPLAY, packageName, userId) { " ex=${brief(t)}" }
            appendTraceToNote(packageName, userId, Display.DEFAULT_DISPLAY, mark); throw t
        }
        traceStart("main_end", Display.DEFAULT_DISPLAY, packageName, userId) {
            " code=$code agentWindowsAfter=${agentWindowsDesc()} mainTasks=[${tasksSeen(Display.DEFAULT_DISPLAY)}]" }
        appendTraceToNote(packageName, userId, Display.DEFAULT_DISPLAY, mark)
        return code
    }

    private fun startAppOnMainInner(packageName: String, userId: Int): Int = synchronized(launchLock) {
        startNote = null
        if (userId != myUser) {
            var list = try {
                users()
            } catch (t: Throwable) {
                Log.e(TAG, "cannot read users", t)
                traceStart("main_users_threw", Display.DEFAULT_DISPLAY, packageName, userId) { " ex=${brief(t)}" }
                startNote = "$packageName user $userId display 0; main cut=users_threw ${brief(t)}"
                return START_ERROR
            } ?: run {
                traceStart("main_users_null", Display.DEFAULT_DISPLAY, packageName, userId)
                startNote = "$packageName user $userId display 0; main cut=users_null"
                return START_ERROR
            }
            if (userId !in AppCopies.usable(myUser, list) && userId in AppCopies.startable(myUser, list)) {
                startUser(userId)
                list = runCatching { users() }.getOrNull() ?: list
            }
            if (userId !in AppCopies.usable(myUser, list)) {
                Log.w(TAG, "refused to start $packageName on main in user $userId")
                startNote = "$packageName user $userId: user not usable for copies (verdict=${AppCopies.reason(myUser, list, userId)})"
                return START_USER_NOT_ALLOWED
            }
        }
        if (runCatching { onOtherOwnDisplay(listOf(packageName), Display.DEFAULT_DISPLAY, userId) }.getOrDefault(false)) {
            traceStart("main_in_use_by_other", Display.DEFAULT_DISPLAY, packageName, userId) { " agentWindows=${agentWindowsDesc()}" }
            startNote = "$packageName user $userId display 0; main cut=in_use_by_other"
            return START_IN_USE_BY_OTHER
        }
        val note = StringBuilder("$packageName user $userId display 0")
        val intent = launchIntent(packageName, userId, note) ?: settingsIntent(packageName, userId, note) ?: run {
            traceStart("main_not_found", Display.DEFAULT_DISPLAY, packageName, userId) { " note=$note" }
            startNote = "$note; main cut=not_found"
            return START_NOT_FOUND
        }
        traceStart("main_resolved", Display.DEFAULT_DISPLAY, packageName, userId) {
            " route=${if (intent.action == android.provider.Settings.ACTION_SETTINGS) "ACTION_SETTINGS" else "launcher"} ${intentDesc(intent)} note=$note" }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()
        // am fallback when nothing was invoked yet (no direct method) or the invoke returned a
        // negative refusal; an invoke that threw may already be launching: explicit error.
        val start = runCatching {
            taskManager.javaClass.methods.first { it.name == "startActivityAsUser" && it.parameterTypes.size == 12 }
        }.onFailure { traceStart("main_direct_method_missing", Display.DEFAULT_DISPLAY, packageName, userId) { " ex=${brief(it)}" } }.getOrNull()
        // Build 95: one am route for main, via sh() so stdout/stderr (merged) land in the
        // note instead of being discarded by exec(). Success needs exit 0 AND no Error/Exception
        // in the output (am can exit 0 on a refused start).
        fun amMain(why: String): Boolean {
            val user = if (userId == myUser) emptyArray() else arrayOf("--user", "$userId")
            val target = intent.component?.let { arrayOf("-n", it.flattenToShortString()) }
                ?: intent.action?.let { arrayOf("-a", it) }
                ?: run { note.append("; main am why=$why cut=no_component_no_action"); return false }
            val (exit, out) = sh("am", "start", *user, "--display", "${Display.DEFAULT_DISPLAY}", *target)
            val clean = out.lineSequence().filter { it.isNotBlank() }.joinToString(" / ").take(300)
            val errored = exit != 0 || "Error:" in out || "Exception" in out
            traceStart("main_am_result", Display.DEFAULT_DISPLAY, packageName, userId) {
                " why=$why exit=$exit errored=$errored target=${target.joinToString(" ")} out=$clean" }
            note.append("; main am why=$why exit=$exit errored=$errored target=${target.joinToString(" ")} $clean")
            return !errored
        }
        val ok = if (start == null) {
            amMain("no_direct_method")
        } else try {
            val result = start.invoke(
                taskManager, null, ShellContext.SHELL_PACKAGE, null, intent, null, null, null,
                0, 0, null, options, if (userId == myUser) USER_CURRENT else userId,
            ) as Int
            traceStart("main_direct_result", Display.DEFAULT_DISPLAY, packageName, userId) { " result=$result ok=${startedOk(result)}" }
            note.append("; main direct result=$result")
            when {
                startedOk(result) -> true
                // Build 95: startedOk==false without an exception still gets the am fallback,
                // but only a negative START_* proves refusal before launch (same rule as
                // startDirect/amStartSettings). A positive non-ok code may already have
                // launched/delivered, so retrying it could double-open: no am there.
                result < 0 -> amMain("direct_result_$result")
                else -> { note.append("; main no am retry: positive non-ok result may have launched"); false }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "startActivityAsUser main threw after invoke; no am retry (double-open risk)", t)
            traceStart("main_direct_threw", Display.DEFAULT_DISPLAY, packageName, userId) { " ex=${brief(t)}" }
            note.append("; main direct threw ${brief(t)}; no am retry")
            false
        }
        startNote = note.toString()
        if (ok) START_OK else START_ERROR
    }

    /**
     * 该包([userId] 那份用户里的)在主屏上有看得见的任务:用户正在主屏用它。静音按包作用,这时静了它用户手上的也没声了,
     * Mika 据此不去静它。看不清主屏时按「在用」答,宁可不静也不把用户正在用的静了。
     */
    override fun visibleOnMainScreen(packageName: String, userId: Int): Boolean =
        try {
            inUseOnMainScreen(packageName, userId)
        } catch (t: Throwable) {
            Log.e(TAG, "cannot inspect main-screen tasks", t)
            true
        }

    /**
     * 只有读得到用户原来的剪贴板才动它:读不到就分不清「原来是空的」和「有内容但看不到」,
     * 覆盖了就还原不回去,这时返回 [CLIP_UNREADABLE],剪贴板保持原样。
     */
    override fun setClipText(text: String): Int = synchronized(clipLock) {
        try {
            // 上次还原因读不到而没完成时,先再还原一次;仍读不到就不能覆盖此刻可能属于用户的新内容。
            if (clipSaved && !restoreClip()) return CLIP_UNREADABLE
            if (!clipSaved) {
                if (!canReadClipboard()) return CLIP_UNREADABLE
                val prior = clipboard.primaryClip
                // 读到空不一定是空:系统可能悄悄拦下了读取,这时有无、描述还会说有内容
                when (ShellClip.read(prior != null, clipboard.hasPrimaryClip(), clipboard.primaryClipDescription != null)) {
                    ShellClip.Read.Unreadable -> {
                        Log.i(TAG, "setClipText: clip present but unreadable, not replacing")
                        return CLIP_UNREADABLE
                    }
                    ShellClip.Read.Empty -> Log.i(TAG, "setClipText: user clipboard was empty")
                    ShellClip.Read.Has -> Log.i(TAG, "setClipText: user clipboard saved")
                }
                savedClip = prior
                clipSaved = true
            }
            val clip = ClipData.newPlainText(CLIP_LABEL, text)
            suppressOverlay(clip)
            markSensitive(clip)
            clipboard.setPrimaryClip(clip)
            ourText = text
            // Android can silently decline the write. Never paste a clipboard we didn't set.
            if (nowState(text) == ShellClip.Now.Ours) CLIP_SET else CLIP_FAILED
        } catch (t: Throwable) {
            Log.w(TAG, "setClipText failed", t)
            CLIP_FAILED
        }
    }

    override fun restoreClip(): Boolean = synchronized(clipLock) {
        if (!clipSaved) return true
        val finished = runCatching {
            val prior = savedClip
            val now = nowState(ourText)
            val action = ShellClip.restore(prior == null, now)
            Log.i(TAG, "restoreClip: now=$now action=$action")
            when (action) {
                ShellClip.Restore.PutBack -> clipboard.setPrimaryClip(suppressOverlay(prior!!))
                ShellClip.Restore.Clear -> clipboard.clearPrimaryClip()
                ShellClip.Restore.Leave -> Unit
            }
            // 写入也可能被系统悄悄拒绝:再读一次,仍是 Mika 的或此刻读不到都保留记录,下次继续尝试。
            // 用户已经复制了别的内容时保留用户的新内容,留底可以清掉。
            val after = nowState(ourText)
            after != ShellClip.Now.Ours && after != ShellClip.Now.Unreadable
        }.onFailure { Log.w(TAG, "restoreClip failed", it) }.getOrDefault(false)
        if (finished) {
            savedClip = null
            clipSaved = false
            ourText = null
        }
        finished
    }

    override fun savedClipText(): String? = synchronized(clipLock) {
        if (!clipSaved) return null
        runCatching { savedClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString() }.getOrNull().orEmpty()
    }

    override fun restoreClipText(original: String, ours: String): Boolean = synchronized(clipLock) {
        runCatching {
            val now = nowState(ours)
            val action = ShellClip.restore(original.isEmpty(), now)
            Log.i(TAG, "restoreClipText: now=$now action=$action")
            when (action) {
                ShellClip.Restore.PutBack -> clipboard.setPrimaryClip(suppressOverlay(ClipData.newPlainText("", original)))
                ShellClip.Restore.Clear -> clipboard.clearPrimaryClip()
                ShellClip.Restore.Leave -> Unit
            }
            val after = nowState(ours)
            after != ShellClip.Now.Ours && after != ShellClip.Now.Unreadable
        }.onFailure { Log.w(TAG, "restoreClipText failed", it) }.getOrDefault(false)
    }

    /** 剪贴板此刻是不是 Mika 放进去的 [ours];读不到(有内容但取不到)时不当成空的。 */
    private fun nowState(ours: String?): ShellClip.Now {
        val now = clipboard.primaryClip
        return when (ShellClip.read(now != null, clipboard.hasPrimaryClip(), clipboard.primaryClipDescription != null)) {
            ShellClip.Read.Empty -> ShellClip.Now.Empty
            ShellClip.Read.Unreadable -> ShellClip.Now.Unreadable
            ShellClip.Read.Has -> {
                val ourClip = now!!.description.label == CLIP_LABEL && now.itemCount == 1 && ours != null &&
                    now.getItemAt(0).text?.toString() == ours
                if (ourClip) ShellClip.Now.Ours else ShellClip.Now.Other
            }
        }
    }

    /** shell 要有后台读剪贴板的权限、且读剪贴板的权限操作没被关掉,才算读得到。 */
    private fun canReadClipboard(): Boolean = runCatching {
        val granted = context.checkPermission(READ_CLIPBOARD_IN_BACKGROUND, Process.myPid(), Process.myUid()) ==
            PackageManager.PERMISSION_GRANTED
        val ops = context.getSystemService(AppOpsManager::class.java)
        granted && ops.unsafeCheckOpNoThrow(OPSTR_READ_CLIPBOARD, Process.myUid(), ShellContext.SHELL_PACKAGE) ==
            AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    private fun suppressOverlay(clip: ClipData): ClipData {
        val extras = clip.description.extras?.let { PersistableBundle(it) } ?: PersistableBundle()
        extras.putBoolean(EXTRA_SUPPRESS_CLIPBOARD_OVERLAY, true)
        clip.description.extras = extras
        return clip
    }

    /**
     * Mika 粘贴的内容(可能是地址、手机号等)标成敏感:系统和输入法的剪贴板预览、历史不显示原文。
     * 只标 Mika 自己放进去的,还原用户的剪贴板时保持原样。
     */
    private fun markSensitive(clip: ClipData): ClipData {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return clip
        val extras = clip.description.extras?.let { PersistableBundle(it) } ?: PersistableBundle()
        extras.putBoolean(EXTRA_IS_SENSITIVE, true)
        clip.description.extras = extras
        return clip
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        // 内置助手的进程不跟着 Mika 结束,Binder 也可能被别人拿到:只有 Mika 能调用接口方法
        if (code in FIRST_CALL_TRANSACTION..LAST_CALL_TRANSACTION &&
            Binder.getCallingUid() != allowedUid
        ) {
            throw SecurityException("caller ${Binder.getCallingUid()} is not allowed")
        }
        return super.onTransact(code, data, reply, flags)
    }

    override fun identity(): IntArray = intArrayOf(Process.myUid(), Process.myPid())

    override fun runSystemCommand(displayId: Int, command: String): Bundle {
        if (!ownDisplay(displayId)) return commandResult(-1, "No task display is active.")
        return exec(command, displayId)
    }

    override fun runCommand(command: String): Bundle = exec(command, null)

    /** 助手进程看 Mika 交来的心愿(见 [setRestoreWish]);Mika 死后据此决定要不要把它拉起来。 */
    @Volatile var onRestoreWish: ((Int) -> Unit)? = null

    override fun setRestoreWish(flags: Int) {
        onRestoreWish?.invoke(flags)
    }

    private val deviceUnlock by lazy { DeviceUnlockInput(context,
        inject = { inject(it, Display.DEFAULT_DISPLAY, waitForFinish = true) },
        injectTo = { event, uid -> injectTo(event, Display.DEFAULT_DISPLAY, uid) },
        command = { exec(*it.toTypedArray()) == 0 }) }

    override fun wakeDevice(): Boolean = deviceUnlock.wake()
    override fun dismissDeviceKeyguard(): Boolean = deviceUnlock.dismiss()
    override fun revealDeviceCredential(): Boolean = deviceUnlock.reveal()
    override fun enterDeviceCredential(kind: Int, credential: ByteArray): Boolean = deviceUnlock.enter(kind, credential)

    private fun commandResult(code: Int, output: String) = Bundle().apply { putInt("exitCode", code); putString("output", output) }

    /** 以 shell 身份跑 `sh -c`,合并输出,限时限长;[displayId] 不为空时放进 MIKA_DISPLAY_ID。 */
    private fun exec(command: String, displayId: Int?): Bundle {
        fun result(code: Int, output: String) = commandResult(code, output)
        if (command.isBlank() || command.length > 4_000) return result(-1, "Invalid command length.")
        val process = try {
            ProcessBuilder("/system/bin/sh", "-c", command).redirectErrorStream(true)
                .apply { if (displayId != null) environment()["MIKA_DISPLAY_ID"] = displayId.toString() }.start()
        } catch (t: Throwable) {
            return result(-1, t.message ?: "Command could not start.")
        }
        val bytes = ByteArrayOutputStream()
        val reader = Thread {
            runCatching {
                process.inputStream.use { input ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (bytes.size() < COMMAND_OUTPUT_MAX) bytes.write(buffer, 0, minOf(count, COMMAND_OUTPUT_MAX - bytes.size()))
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val finished = process.waitFor(CMD_TIMEOUT_S, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        reader.join(READER_JOIN_MS)
        val output = bytes.toString(Charsets.UTF_8.name()) + if (bytes.size() >= COMMAND_OUTPUT_MAX) "\n[output truncated]" else ""
        return result(if (finished) process.exitValue() else -1, output)
    }

    override fun openDevtoolsSocket(name: String): ParcelFileDescriptor? {
        val pid = DevtoolsSocket.pidOf(name) ?: return null
        // 只连 Mika 自己进程的调试套接字:别的 App 的网页不经这里
        val uid = runCatching { DevtoolsSocket.procUid(File("/proc/$pid/status").readText()) }.getOrNull()
        if (uid != allowedUid) {
            Log.w(TAG, "devtools socket refused: pid $pid is not Mika's (uid $uid)")
            return null
        }
        val socket = LocalSocket()
        return try {
            socket.connect(LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT))
            ParcelFileDescriptor.dup(socket.fileDescriptor)
        } catch (e: Exception) {
            Log.w(TAG, "devtools socket $name: ${e.message}")
            null
        } finally {
            // 交出去的是复制的 fd,这一份关掉
            runCatching { socket.close() }
        }
    }

    override fun releaseAll() {
        restoreClip()
        synchronized(muted) { muted.packages() }.forEach { key ->
            AppAudioKey.parse(key)?.let { (pkg, user) -> audioMuted(pkg, user, false) } ?: synchronized(muted) { muted.remove(key) }
        }
        awake.stopAll()
        val (all, watch) = synchronized(displays) {
            // 交来的屏只是忘掉:App 的屏不归这里放
            adopted.clear()
            displays.values.toList().also { displays.clear() } to orientationWatch.also { orientationWatch = null }
        }
        watch?.close()
        all.forEach { it.release() }
    }

    override fun destroy() {
        releaseAll()
        exitProcess(0)
    }

    /**
     * 只设置刚建好的 Mika 屏,不改主屏。有的系统会把新建的外接/虚拟屏默认设成 freeform,
     * App 因此缩成小窗,无障碍坐标还会受窗口缩放影响。建屏后、启动任何页面前明确使用全屏模式,
     * 后续的 App 启动、页面跳转和从主屏挪回来的任务都沿用这块屏的策略。
     */
    @SuppressLint("PrivateApi")
    private fun setFullscreenWindowingMode(displayId: Int) {
        runCatching {
            val wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null)!!
            // WindowConfiguration.WINDOWING_MODE_FULLSCREEN = 1 (隐藏常量)
            wm.javaClass.getMethod("setWindowingMode", Int::class.java, Int::class.java).invoke(wm, displayId, 1)
        }.onFailure {
            Log.w(TAG, "setWindowingMode failed, falling back to wm", it)
            if (exec("wm", "set-display-windowing-mode", "-d", "$displayId", "1") != 0) {
                Log.w(TAG, "could not set fullscreen windowing mode on display $displayId")
            }
        }
    }

    /** IWindowManager.setDisplayImePolicy:输入法不弹到用户的主屏。选哪种策略见 IME_POLICY。 */
    @SuppressLint("PrivateApi")
    private fun setImePolicy(displayId: Int) {
        runCatching {
            val wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null)!!
            wm.javaClass.getMethod("setDisplayImePolicy", Int::class.java, Int::class.java).invoke(wm, displayId, IME_POLICY)
        }.onFailure { Log.w(TAG, "setDisplayImePolicy failed", it) }
    }

    @SuppressLint("PrivateApi")
    private fun inject(event: InputEvent, displayId: Int, waitForFinish: Boolean = false): Boolean = try {
        event.javaClass.getMethod("setDisplayId", Int::class.java).invoke(event, displayId)
        val manager = inputManager()
        manager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.java)
            .invoke(manager, event, injectMode(event is KeyEvent, waitForFinish)) as Boolean
    } catch (t: Throwable) {
        Log.w(TAG, "injectInputEvent failed", t)
        false
    }

    /**
     * 只投给 [targetUid] 拥有的焦点窗口,等处理完再返回;焦点不在它那里时系统拒绝,事件不会落到别的窗口。
     * 用安卓 13 起的隐藏重载 `injectInputEvent(event, mode, targetUid)`,没有这个重载时不注入。
     * 失败只记异常类型:被拒的原因里不含按键,但这条路径输入的是锁屏凭据,不留多余信息。
     */
    @SuppressLint("PrivateApi")
    private fun injectTo(event: InputEvent, displayId: Int, targetUid: Int): Boolean = try {
        event.javaClass.getMethod("setDisplayId", Int::class.java).invoke(event, displayId)
        val manager = inputManager()
        manager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.java, Int::class.java)
            .invoke(manager, event, INJECT_MODE_WAIT_FOR_FINISH, targetUid) as Boolean
    } catch (t: Throwable) {
        Log.w(TAG, "targeted injectInputEvent failed: ${(t.cause ?: t).javaClass.simpleName}")
        false
    }

    /** API 34 起注入入口在 InputManagerGlobal,更早在 InputManager。 */
    @SuppressLint("PrivateApi")
    private fun inputManager(): Any = runCatching {
        Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)
    }.getOrNull() ?: Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null)!!

    private fun exec(vararg cmd: String): Int = sh(*cmd).first

    /**
     * 跑一条 shell 命令,返回 (退出码, 输出);超时返回 -1。
     * 输出在单独线程里读,卡住的命令不会把 binder 线程永远堵住。
     */
    private fun sh(vararg cmd: String): Pair<Int, String> {
        val p = try {
            ProcessBuilder(*cmd).redirectErrorStream(true).start()
        } catch (t: Throwable) {
            Log.w(TAG, "exec ${cmd.joinToString(" ")} failed", t)
            return -1 to ""
        }
        val output = AtomicReference("")
        val reader = Thread { output.set(runCatching { p.inputStream.bufferedReader().readText() }.getOrDefault("")) }
            .apply { isDaemon = true; start() }
        if (!p.waitFor(CMD_TIMEOUT_S, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            Log.w(TAG, "exec ${cmd.joinToString(" ")} timed out")
            return -1 to ""
        }
        reader.join(READER_JOIN_MS)
        return p.exitValue() to output.get()
    }

    companion object {
        private const val TAG = "MikaShell"
        private const val MAX_TASKS = 100
        private const val TAP_MS = 50L
        // injectStroke 一笔的上限:点数、从按下到抬起的毫秒数
        private const val STROKE_MAX_POINTS = 1_024
        private const val STROKE_MAX_MS = 10_000L
        private const val CMD_TIMEOUT_S = 10L
        private const val COMMAND_OUTPUT_MAX = 64 * 1024
        /** Build 65: the link's rescue copy is a few KiB; this bounds what the helper writes or hands back. */
        const val RESCUE_MAX_BYTES = 64 * 1024
        private const val READER_JOIN_MS = 1_000L
        private val MODE_RE = Regex("[a-z_]+")
        private const val PER_USER_RANGE = 100_000
        /** IMikaShell.forceStopApp answers (build 74). */
        const val FORCE_STOP_DONE = 0
        const val FORCE_STOP_ON_MAIN = 1
        const val FORCE_STOP_NOT_ALLOWED = 2
        const val FORCE_STOP_ERROR = 3
        private val NEVER_STOPPED = setOf("android", "com.android.shell", "com.android.systemui", "com.android.phone")
        /**
         * `Display.TYPE_VIRTUAL` is a hidden API: it is not in the SDK stubs (compileSdk 36), so the symbol does not
         * compile — this was the CI app-job failure (build 57). The value is the AOSP one, stable since API 17, and
         * the type itself is already read by reflection in [adoptDisplay], which is the only place it is used.
         */
        private const val TYPE_VIRTUAL = 5

        /**
         * Build 60: what the agent opens on its own screens never lands in the owner's recents (a task on an ordinary
         * virtual display is listed there, RecentTasks.isVisibleRecentTask on Android 15). Only for the agent's screens.
         */
        const val AGENT_TASK_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
        const val AM_EXCLUDE_FROM_RECENTS = "--activity-exclude-from-recents"
        const val START_OK = 0
        /** Protocol code kept for callers that still map it; build 89 never returns it (in-use tasks are moved). */
        const val START_IN_USE_ON_MAIN = 1
        /** Build 68: how long a started copy has to show a task on the agent's screen, and how often that is looked at. */
        const val COPY_ARRIVE_MS = 2_000L
        const val COPY_POLL_MS = 100L
        /** Build 68: how long a stopped copy user has to run unlocked once started, and how often that is looked at. */
        const val USER_START_MS = 6_000L
        const val USER_START_POLL_MS = 200L
        const val START_NOT_FOUND = 2
        const val START_ERROR = 3
        /** 冷启动被改成了普通启动:App 在 Mika 的屏以外还有任务。 */
        const val START_OK_COLD_IGNORED = 4
        /** startView:没有 App 能打开这个链接。 */
        const val START_UNRESOLVED = 5
        /** startView:链接不允许打开(见 [ShellLinks])。 */
        const val START_INVALID_LINK = 6
        /** 这个 App 正在 Mika 的另一块屏上给别的任务用。 */
        const val START_IN_USE_BY_OTHER = 7
        /** startAppInUser:那份用户不在能用之列(见 [AppCopies])。 */
        const val START_USER_NOT_ALLOWED = 8
        /**
         * 启动被目标屏拒绝(build 57, M1;分享与链接见 C2):目标屏是 App 自己的(被领养的、非可信的)屏,系统不让在上面
         * 启动另一个 App 的 Activity(embedding/信任类拒绝)。与 [START_ERROR] 的区别只在这一点:调用方
         * 只有在拿到这个码时才可以退到帮手自己的可信屏;一般的启动失败(查不到入口、主屏状态看不清、
         * 帮手自己屏上的失败)仍然是 [START_ERROR],绝不触发换屏。平台能给的最细信号就是「在这块被
         * 领养的屏上启动结果为负」,没有更细的原因码。三个启动入口([start]、[startView]、[startShare])共用这一个码。
         */
        const val START_DISPLAY_REFUSED = 9
        /** Build 89: a task of the app on the owner's screen would neither move nor close — the only stuck case left. */
        const val START_MAIN_TASK_STUCK = 10
        /** Build 68 (review A, item 3): another copy was asked to open but no task of it reached the agent's screen. */
        const val START_COPY_NOT_ARRIVED = 11
        /** Protocol code kept for callers that still map it; build 89 never returns it (recent/playing tasks are moved). */
        const val START_USED_ON_MAIN = 12
        /**
         * Build 68 (diagnosis of 06/12): another copy was asked of the app's own route (InAppShell), which can never open
         * another user. Not "the copy does not exist": the screen is not the helper's yet (or there is no helper). The
         * opening moves to the helper's screen and tries once more; otherwise it fails as copy_needs_helper.
         */
        const val START_COPY_NEEDS_HELPER = 13
        /** The system's "open with which" screens (AOSP's resolver in the framework, Android 14's IntentResolver, HyperOS's dual apps). */
        private val CHOOSER_PACKAGES = setOf("android", "com.android.intentresolver", "com.miui.securitycore")
        /** PlaybackState states that mean the session is playing or about to (playing, seeking, buffering, connecting, skipping). */
        private val PLAYING_STATES = setOf(3, 4, 5, 6, 8, 9, 10, 11)

        /**
         * Build 68 (review A, item 4): ActivityManager's start results that mean the activity is there (START_SUCCESS,
         * START_RETURN_INTENT_TO_CALLER, START_TASK_TO_FRONT, START_DELIVERED_TO_TOP). START_SWITCHES_CANCELED (100) and
         * START_ABORTED (102) are positive too, and are failures.
         */
        fun startedOk(result: Int): Boolean = result in 0..3

        // appCopyUsers 的 Bundle
        const val KEY_COPY_USERS = "users"
        const val KEY_COPY_SUMMARY = "summary"
        // UserProperties.PROFILE_API_VISIBILITY_HIDDEN
        private const val PROFILE_API_VISIBILITY_HIDDEN = 1

        // setClipText 的结果
        const val CLIP_SET = 0
        const val CLIP_UNREADABLE = 1
        const val CLIP_FAILED = 2
        private const val CLIP_LABEL = "Mika"
        // AppOpsManager 里这个名字是隐藏的
        private const val OPSTR_READ_CLIPBOARD = "android:read_clipboard"
        private const val READ_CLIPBOARD_IN_BACKGROUND = "android.permission.READ_CLIPBOARD_IN_BACKGROUND"

        private val TASK_INFO: Class<*> by lazy { Class.forName("android.app.TaskInfo") }
        private val WCT: Class<*> by lazy { Class.forName("android.window.WindowContainerTransaction") }
        private const val INJECT_MODE_ASYNC = 0 // InputManager.INJECT_INPUT_EVENT_MODE_ASYNC
        private const val INJECT_MODE_WAIT_FOR_RESULT = 1 // InputManager.INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT
        private const val INJECT_MODE_WAIT_FOR_FINISH = 2 // InputManager.INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH
        private const val VIRTUAL_KEYBOARD = -1 // KeyCharacterMap.VIRTUAL_KEYBOARD
        private const val USER_CURRENT = -2 // UserHandle.USER_CURRENT
        // WindowConfiguration.ACTIVITY_TYPE_*:桌面、最近任务、助理等是别的种类
        private const val ACTIVITY_TYPE_UNDEFINED = 0
        private const val ACTIVITY_TYPE_STANDARD = 1

        // DisplayManager.VIRTUAL_DISPLAY_FLAG_*(部分为隐藏常量)
        private const val FLAG_PUBLIC = 1 shl 0
        private const val FLAG_OWN_CONTENT_ONLY = 1 shl 3
        private const val FLAG_SUPPORTS_TOUCH = 1 shl 6
        private const val FLAG_ROTATES_WITH_CONTENT = 1 shl 7
        private const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        private const val FLAG_TRUSTED = 1 shl 10
        /** android.view.Display.FLAG_TRUSTED (hidden), as the display reports it (VIRTUAL_DISPLAY_FLAG_TRUSTED is the request). */
        private val DISPLAY_FLAG_TRUSTED: Int =
            runCatching { Display::class.java.getField("FLAG_TRUSTED").getInt(null) }.getOrDefault(1 shl 7)
        private const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11
        private const val FLAG_ALWAYS_UNLOCKED = 1 shl 12
        private const val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
        private const val FLAG_OWN_FOCUS = 1 shl 14
        private const val FLAG_STEAL_TOP_FOCUS_DISABLED = 1 shl 16
        private const val FLAG_ALLOWS_CONTENT_MODE_SWITCH = 1 shl 17 // Android 17+, requires PUBLIC+TRUSTED, excludes OWN_CONTENT_ONLY

        /**
         * 建虚拟屏用的标志。[trusted] 为 false 时去掉依赖可信屏的那几项:有的系统里 shell 没有
         * ADD_TRUSTED_DISPLAY,带上 TRUSTED 会被系统以 SecurityException 拒绝;OWN_DISPLAY_GROUP、ALWAYS_UNLOCKED
         * 和 OWN_FOCUS/STEAL_TOP_FOCUS_DISABLED 同样只对可信屏可用。其余几项与可信与否无关,照旧。
         */
        internal fun displayFlags(sdk: Int, trusted: Boolean): Int {
            var flags = FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH or
                FLAG_ROTATES_WITH_CONTENT or FLAG_DESTROY_CONTENT_ON_REMOVAL
            if (sdk >= Build.VERSION_CODES.TIRAMISU) {
                flags = flags or FLAG_TOUCH_FEEDBACK_DISABLED
                if (trusted) flags = flags or FLAG_TRUSTED or FLAG_OWN_DISPLAY_GROUP or FLAG_ALWAYS_UNLOCKED
            }
            // 只有 OWN_FOCUS 时,虚拟屏上启动 App 或 App 自己开新页面都会让它成为「最上层焦点屏」,
            // 主屏的焦点窗口随之清空;STEAL_TOP_FOCUS_DISABLED(需同时有 OWN_FOCUS、TRUSTED)让它不抢主屏的焦点
            if (sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && trusted) {
                flags = flags or FLAG_OWN_FOCUS or FLAG_STEAL_TOP_FOCUS_DISABLED
            }
            // Android 17 (API 37): ALLOWS_CONTENT_MODE_SWITCH requires PUBLIC+TRUSTED and
            // must not combine with OWN_CONTENT_ONLY, so swap it in only on the trusted
            // attempt; the untrusted retry keeps OWN_CONTENT_ONLY and never sets it.
            // (Literal 37: compileSdk 36 has no constant for it yet.)
            if (sdk >= 37 && trusted) {
                flags = (flags and FLAG_OWN_CONTENT_ONLY.inv()) or FLAG_ALLOWS_CONTENT_MODE_SWITCH
            }
            return flags
        }

        /**
         * 注入方式。按键等到系统定下投给谁(WAIT_FOR_RESULT):屏上没有能接按键的窗口时注入报失败,调用方才会退回 shell 命令
         * 或报动作失败,不再「发了就算成」;只等派发、不等 App 处理完,最多等到系统自己的注入超时。
         * 触摸照旧不等(ASYNC):一笔划要按时间逐点送,等派发会打乱快慢。[waitForFinish] 的(主屏解锁输入)等 App 处理完。
         */
        internal fun injectMode(key: Boolean, waitForFinish: Boolean): Int = when {
            waitForFinish -> INJECT_MODE_WAIT_FOR_FINISH
            key -> INJECT_MODE_WAIT_FOR_RESULT
            else -> INJECT_MODE_ASYNC
        }

        /**
         * 一对按下/抬起:只有按下就没注入成功时才走 [fallback](shell 命令);按下已送达后再退回会造成一次多余的完整点击/按键,
         * 这时只补发抬起(失败重试一次)。
         */
        internal inline fun sendPair(down: () -> Boolean, up: () -> Boolean, fallback: () -> Boolean): Boolean {
            if (!down()) return fallback()
            return up() || up()
        }

        /** 只有缺权限(SecurityException,如 shell 没有 ADD_TRUSTED_DISPLAY)才值得去掉可信标志再试;别的失败照旧报错。 */
        internal fun retryWithoutTrust(t: Throwable): Boolean = t is SecurityException

        // WindowManager.DISPLAY_IME_POLICY_LOCAL = 0, _FALLBACK_DISPLAY = 1, _HIDE = 2。
        // 真机(安卓 14)实测 LOCAL:在虚拟屏聚焦输入框后输入法窗口出现在虚拟屏上,主屏焦点不变,无需 HIDE。
        private const val IME_POLICY = 0

        // SystemUI 的约定:来自 shell 的剪贴板带上它就不显示「已复制」浮层(否则会弹在用户的主屏上)
        private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE" // ClipDescription.EXTRA_IS_SENSITIVE(API 33)
        private const val EXTRA_SUPPRESS_CLIPBOARD_OVERLAY = "com.android.systemui.SUPPRESS_CLIPBOARD_OVERLAY"

        /**
         * 一个任务(页面所在的包 [taskPackages]、所属用户 [taskUser],读不到为 null)是不是 [packageName] 在 [userId] 那份用户里的那份。
         * [userId] 为空时不分哪一份;任务的用户读不到时算是(宁可当成占用,不冒险打扰用户)。
         */
        internal fun sameCopy(taskPackages: Collection<String>, taskUser: Int?, packageName: String, userId: Int?): Boolean =
            packageName in taskPackages && (userId == null || taskUser == null || taskUser == userId)

        /** 解析 `appops get <pkg> PLAY_AUDIO`:"PLAY_AUDIO: ignore; time=..." → "ignore";未设置 → "default"。 */
        internal fun parsePlayAudioMode(output: String): String = AudioMuteLedger.parseSetMode(output) ?: "default"
    }
}
