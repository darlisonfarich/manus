package com.wangzan101.mika.cap.phone.a11y

import android.accounts.AccountManager
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.core.cap.phone.GesturePacing
import com.wangzan101.mika.core.live.InputGate
import com.wangzan101.mika.core.live.TargetGuard
import com.wangzan101.mika.core.cap.phone.TypingPacing
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.APP_IN_USE_BY_OTHER_TASK
import com.wangzan101.mika.core.uistate.AppWait
import com.wangzan101.mika.core.uistate.AppCopy
import com.wangzan101.mika.core.uistate.AppProfiles
import com.wangzan101.mika.core.uistate.LaunchChoice
import com.wangzan101.mika.core.uistate.LaunchChooser
import com.wangzan101.mika.core.uistate.OpenedElsewhere
import com.wangzan101.mika.core.uistate.UnseenField
import com.wangzan101.mika.core.uistate.normalize
import com.wangzan101.mika.core.uistate.Relocation
import com.wangzan101.mika.core.uistate.ScreenCheck
import com.wangzan101.mika.core.uistate.ScreenDiagnosis
import com.wangzan101.mika.core.uistate.ScreenFacts
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.PressKeys
import com.wangzan101.mika.core.uistate.ScreenEvent
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.SecretRegions
import com.wangzan101.mika.core.uistate.VisibleTextLine
import com.wangzan101.mika.core.uistate.SystemCommandResult
import com.wangzan101.mika.core.uistate.SystemAction
import com.wangzan101.mika.core.uistate.SystemActionResult
import com.wangzan101.mika.core.uistate.WheelOutcome
import com.wangzan101.mika.cap.phone.shell.AsciiTextKeys
import com.wangzan101.mika.cap.phone.shell.SystemIntents
import com.wangzan101.mika.core.visual.FrameGrid
import com.wangzan101.mika.core.uistate.Verification
import com.wangzan101.mika.core.uistate.TextField
import com.wangzan101.mika.core.uistate.typeAndVerify
import com.wangzan101.mika.core.uistate.relocate
import com.wangzan101.mika.core.uistate.RELOCATE_MAX_SHIFT
import com.wangzan101.mika.cap.phone.display.FrameMath
import com.wangzan101.mika.cap.phone.display.AgentScreenSlot
import com.wangzan101.mika.shell.IMikaShell
import com.wangzan101.mika.cap.phone.shell.MainScreenWatch
import com.wangzan101.mika.cap.phone.shell.ShellService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.Lock
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * [ScreenPort] 的安卓实现:读 Agent 虚拟屏的无障碍窗口,在这块屏上操作。
 * 每个动作之后等界面安静下来,用控件树指纹(辅以画面)核实有没有生效,并检查前台是否被别的 App 切走。
 * 虚拟屏用到时才建(第一次 launch_app,或系统命令、事件工具):没建之前读屏是一块空屏,其余动作失败 [NO_APP_OPEN],这些动作自己不会去建屏。
 * 屏建好不等于打开过 App:只跑系统命令的任务屏上是空的。
 */
class AndroidScreen(
    private val a11y: ScreenAccessibility,
    private val shell: IMikaShell,
    private val display: AgentScreenSlot,
    /** 剪贴板暂时换成 Mika 的文字时为 true,还原后为 false;任务服务据此记下,进程意外结束后下次启动还原。 */
    private val clipHeld: (Boolean) -> Unit = {},
    /** 剪贴板是全局的:几个任务同时跑时粘贴兜底共用一把锁。 */
    private val clipLock: Lock = ReentrantLock(),
    /** 并行任务时为 true:打开 App 前先查它是不是正在 Mika 的另一块屏上给别的任务用。 */
    private val checkOtherTasks: Boolean = false,
    /** 并行任务时替本任务占下这个包;别的任务已占着(且还在用)时返回 false。 */
    private val reserve: (String) -> Boolean = { true },
    /** 同 [reserve],占的是装在另一份用户(用户编号)里的那份:和本来那份分开占,两个任务能各用一份。 */
    private val reserveCopy: (String, Int) -> Boolean = { _, _ -> true },
    /** 换剪贴板成功后交出用户原来的文字和 Mika 放进去的文字,供加密留底(进程被杀后据此还原)。 */
    private val clipSaved: (original: String, ours: String) -> Unit = { _, _ -> },
    /** App 此刻在用户手上(接管中):这时主屏上开出什么都是用户的事,不去挪。 */
    private val handedOver: () -> Boolean = { false },
    /** 手势的节奏:落指前的停顿、按住时长、落点偏差、滑动的弧线和快慢(见 [GesturePacing])。 */
    private val pacing: GesturePacing = GesturePacing.human(),
    /** 在这个包名的 App 里打字的节奏(见 [TypingPacing]);默认一次写入全文。 */
    private val typing: (String?) -> TypingPacing = { TypingPacing.Instant },
    /** 发出启动之前:要开的是 [packageName](装在 [user] 那份用户里的;null 为本来那份)。任务服务据此先静上,开头就没声。 */
    private val beforeOpen: (packageName: String, user: Int?) -> Unit = { _, _ -> },
    /** 启动被拒、没开出来:撤回 [beforeOpen] 提前做的。 */
    private val notOpened: (packageName: String, user: Int?) -> Unit = { _, _ -> },
    override val appAccess: com.wangzan101.mika.core.access.AppAccessPolicy = com.wangzan101.mika.core.access.AppAccessPolicy.ALLOW,
    /** 并行任务时:按占用登记,本任务此刻能不能占这个包([user] 那份;null 为本来那份)。只查不占。 */
    private val appFree: (packageName: String, user: Int?) -> Boolean = { _, _ -> true },
    /**
     * 并行任务时:等别的任务放开这个包,最多那么久;[free] 是完整的判断(别的屏上没有它、登记里也没人占)。
     * 任务服务据此登记「谁在等谁」、认出互相等,等的时候界面写「等另一个任务用完某 App」。
     */
    private val awaitApp: suspend (packageName: String, user: Int?, timeoutMs: Long, free: suspend () -> Boolean) -> AppWait =
        { _, _, _, _ -> AppWait.Unsupported },
    /**
     * Opening an app on the app's own screen was refused by the system (embedding / trust): asks the session to use the
     * helper's own trusted screen from now on, and says whether it will (a helper is up and it was not already doing so).
     * The screen is then rebuilt (`display_mode_changed`) and the opening tried once more on it.
     */
    private val launchRefused: () -> Boolean = { false },
    /**
     * Whether text may go in through keys and the clipboard (the helper's route, `completas`). Without it only
     * ACTION_SET_TEXT through accessibility is used: a screen the app made is not trusted and gets no keyboard.
     */
    private val entryByKeys: () -> Boolean = { true },
    /**
     * Build 67: the app the agent works in left the app's own screen for the owner's by itself (see [WindowEscape]): asks
     * the session to use the helper's own trusted screen from now on, like [launchRefused], and says whether it will.
     */
    private val appLeftScreen: () -> Boolean = { false },
    /** Build 67: where an escape and what came of it is written (the link's own log in the Muse's session). */
    private val escapeNote: (String) -> Unit = {},
    /**
     * Build 78 (velocidade): comando direto do dono (phone.* / phone.macro pelo link), não tarefa
     * autônoma. Liga a saída cedo do [ChangeWait] (mudança da árvore provada e estável dispensa os
     * 400 ms de tela quieta); o ritmo do gesto vem em [pacing] (Instant no host direto). Tarefa
     * autônoma mantém o padrão: espera quieta cheia e ritmo humano.
     */
    private val fastDirect: Boolean = false,
    /** Build 78: uma linha de tempos por passo verificado (ação/espera/saída cedo), pro log do link. */
    private val stepTiming: (String) -> Unit = {},
    /**
     * Joyride live-session gate. Null (default) keeps the current behaviour, except the
     * always-on [TargetGuard] denylist / sensitive-field checks below. Non-null turns on
     * strict navigation/edit/enter checks and physical-tap interruption.
     */
    inputGate: InputGate? = null,
) : ScreenPort {
    /** 屏还没建时为 -1;只在确认屏已建好之后用。 */
    private val displayId get() = display.current?.displayId ?: -1

    /** Live gate, attachable after construction (screen is built lazily before the session). */
    @Volatile private var inputGate: InputGate? = inputGate

    // Continuous physical-tap watch for the live session, independent of the 6s spill
    // window ([watchUserTaps]): armed while a gate is attached, disarmed on detach
    // (LiveSession.close/hangup/fatal all detach). The collector itself only interrupts
    // while that gate is open, so arming just before gate.open() in begin() is safe.
    private val liveTapScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var liveTapWatch: Job? = null
    @Volatile private var liveTapGate: InputGate? = null

    @Synchronized fun attachInputGate(gate: InputGate?) {
        inputGate = gate
        if (gate == null) {
            liveTapGate = null
            liveTapWatch?.cancel(); liveTapWatch = null
        } else if (liveTapGate !== gate || liveTapWatch?.isActive != true) {
            liveTapGate = gate
            liveTapWatch?.cancel()
            liveTapWatch = liveTapScope.launch(start = CoroutineStart.UNDISPATCHED) {
                a11y.eventsFor(Display.DEFAULT_DISPLAY).collect { e ->
                    if (e.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START &&
                        inputGate === gate && gate.isOpen &&
                        SystemClock.uptimeMillis() > ownGestureUntil
                    ) gate.interruptInput()
                }
            }
        }
    }

    init { inputGate?.let { attachInputGate(it) } }
    fun liveService(): ScreenAccessibility = a11y
    suspend fun beginLiveContinuous() = a11y.beginContinuousGestureSession()
    fun endLiveContinuous(token: ScreenAccessibility.ContinuousSession) = a11y.endContinuousGestureSession(token)
    fun cancelLiveGesture(): Boolean = a11y.onCancelGesture()
    /** One continuous-gesture segment on this screen's display; false if no display. */
    fun dispatchLiveSegment(points: List<Pair<Int, Int>>, durationMs: Long, willContinue: Boolean, onResult: (Boolean) -> Unit) {
        if (!hasDisplay || points.isEmpty()) { onResult(false); return }
        if (!navigationAllowedAt(points.first().first, points.first().second) ||
            !navigationAllowedAt(points.last().first, points.last().second)) { onResult(false); return }
        markOwnGesture()
        a11y.dispatchSegment(displayId, pathOf(points), durationMs, willContinue, onResult)
    }
    /** 屏已经建好(不等于打开过 App)。 */
    private val hasDisplay get() = display.current != null
    private val screenWidth get() = display.current?.width ?: display.width
    private val screenHeight get() = display.current?.height ?: display.height
    private val ids = NodeIds()

    // ---- Build 79 (velocidade): cache de captura do comando direto (ver CaptureCache) ----
    private val captureCache = CaptureCache()

    /**
     * Build 80: carimbo + snapshot + nós num holder só, trocado atomicamente. Antes eram três
     * campos voláteis separados: peek concorrente podia ver o carimbo novo com o snapshot velho
     * e servir a composição como se fosse a mesma captura. Hit só vale se o carimbo do holder
     * for o MESMO objeto que o cache declarou reusável.
     */
    private class CachedCapture(
        val stamp: CaptureCache.Stamp, val snapshot: ScreenSnapshot, val entries: List<NodeEntry>,
    )
    @Volatile private var cachedCapture: CachedCapture? = null

    /**
     * Limpa carimbo e captura guardada juntos; toda ação executada passa por aqui (build 80).
     * Crítico B2: as escritas que não passam pelo [verified] (digitar/colar/limpar/abrir app/
     * share/view/comando de sistema/foco) limpam em `finally` nas suas entradas — sucesso, falha
     * nomeada e exceção inclusive — senão a captura pré-escrita servia o passo seguinte como atual.
     */
    private fun clearCaptureCache() {
        captureCache.clear()
        cachedCapture = null
    }

    /**
     * Build 80: a última rota de toque tentada (click_action|gesture|inject_stroke|inject_tap|
     * scroll_action|inject_key), pra falha nomear a rota: `action_failed_<rota>` em vez do
     * `action_failed` pelado que virava executor_error sem dizer onde quebrou. Ações desta tela
     * são sequenciais (mutex do host / tarefa única); volátil basta.
     */
    @Volatile private var lastActionRoute: String? = null
    private val watcherScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var watcherJob: Job? = null
    @Volatile private var watcherDisplayId = -1
    /** Portão da vigia: carimbo só guarda/serve com assinatura confirmada (ver WatcherGate). */
    private val watcherGate = WatcherGate()
    /** Token da vigia vigente; só sob synchronized(this). */
    private var watcherToken = 0L
    @Volatile private var watcherIdleJob: Job? = null
    // Contadores do passo, drenados na linha de tempos (capturas cheias × hits, custo do hash).
    private val captureCount = AtomicLong(0)
    private val cacheHitCount = AtomicLong(0)
    private val captureMsTotal = AtomicLong(0)
    private val hashWalkCount = AtomicLong(0)
    private val hashMsTotal = AtomicLong(0)

    /**
     * Vigia permanente dos eventos desta tela (só no caminho direto): o portão dela decide se
     * carimbo guarda/serve. Quem invalida é o seq SÍNCRONO do callback
     * ([ScreenAccessibility.eventSeq], build 80) — o coletor daqui não anda contador nenhum,
     * então atraso/descarte dele não segura tela velha. Tela trocou (display refeito) = vigia
     * nova; o carimbo do cache também guarda o display, então captura da tela antiga nunca
     * serve na nova.
     */
    @Volatile private var watcherLastUseMs = 0L

    /** A vigia está confirmadamente assinada nesta tela (portão aberto e coleta viva)? */
    private fun watcherConfirmed(id: Int): Boolean =
        watcherGate.confirmedFor(id) && watcherJob?.isActive == true

    private fun ensureEventWatcher(id: Int) {
        if (!fastDirect || id < 0) return
        watcherLastUseMs = SystemClock.uptimeMillis()
        if (watcherDisplayId == id && watcherConfirmed(id)) return
        synchronized(this) {
            if (watcherDisplayId == id && watcherConfirmed(id)) return
            // Troca de tela, religada pós-idle ou vigia morta: o portão fecha ANTES de cancelar
            // a antiga — captura no vão nem guarda nem reusa carimbo. (Build 80: sem incremento
            // artificial de seq; o contador síncrono do callback contou o vão inteiro, e o
            // carimbo velho só volta a servir se nenhum evento relevante caiu nele.)
            val token = watcherGate.begin()
            watcherToken = token
            watcherJob?.cancel()
            watcherIdleJob?.cancel()
            watcherDisplayId = id
            // UNDISPATCHED (padrão do withEventClock): o collect assina na hora, nesta thread,
            // e só suspende esperando evento — quando o launch volta, a assinatura já existe.
            // Antes era launch assíncrono: carimbo guardado antes da assinatura perdia a
            // mudança sem troca de janela que caísse no vão (furo do crítico, build 79).
            // A assinatura continua existindo (é ela que o portão confirma); o coletor não
            // invalida nada — build 80, quem conta é o callback síncrono.
            val job = watcherScope.launch(start = CoroutineStart.UNDISPATCHED) {
                a11y.eventsFor(id).collect { }
            }
            watcherJob = job
            job.invokeOnCompletion {
                synchronized(this@AndroidScreen) {
                    if (watcherToken == token && watcherGate.end(token)) {
                        if (watcherDisplayId == id) watcherDisplayId = -1
                        watcherIdleJob?.cancel()
                    }
                }
            }
            // Confirmação abre o portão; captura lida durante o vão não guardou carimbo (portão
            // fechado no store) e carimbo anterior só serve se o seq síncrono não andou no vão.
            if (job.isActive) watcherGate.confirm(token, id)
            if (!job.isActive) return
            // Sem uso por um tempo, a vigia se encerra sozinha (sessão acabou, ninguém fecha o
            // AndroidScreen): a assinatura de eventos não fica viva pra sempre, e a próxima
            // captura religa a vigia pelo mesmo caminho confirmado. O desligamento fecha o
            // portão e invalida ANTES de cancelar a assinatura — sem vão sem vigia com o
            // portão aberto (era o mesmo furo na religada após o idle).
            watcherIdleJob = watcherScope.launch {
                while (true) {
                    delay(WATCHER_IDLE_MS)
                    val stop = synchronized(this@AndroidScreen) {
                        when {
                            watcherToken != token -> true
                            SystemClock.uptimeMillis() - watcherLastUseMs < WATCHER_IDLE_MS -> false
                            else -> {
                                watcherGate.end(token)
                                if (watcherDisplayId == id) watcherDisplayId = -1
                                watcherJob?.cancel()
                                true
                            }
                        }
                    }
                    if (stop) break
                }
            }
        }
    }

    /** 最近一次 launch_app 成功打开的包,用于判断是否被切走。 */
    @Volatile private var targetPackage: String? = null

    /** 最近一次打开 App 时系统问「打开哪一个」的那个窗口所在的包:它在前台不算被切走。 */
    @Volatile private var chooserPackage: String? = null

    /**
     * Agent 正在用的 App 及其任务编号(打开时不在最上面则为 -1);任务服务据此静音、监视是否被挪走。
     * [userId] 是那个任务所属的用户(装了两份时分得出是哪一份);读不到为 -1。
     */
    data class TargetApp(val packageName: String, val taskId: Int, val userId: Int = -1)

    private val _target = MutableStateFlow<TargetApp?>(null)
    val target: StateFlow<TargetApp?> = _target.asStateFlow()

    private val systemPickers: Set<String> by lazy { SystemPickers.resolve(a11y.packageManager) }

    /** 系统设置所在的包(按 Settings.ACTION_SETTINGS 解析):目标 App 在自己任务里打开的设置页不算被切走。 */
    private val settingsPackage: String? by lazy { SystemPickers.settingsPackage(a11y.packageManager) }

    private fun windows() = a11y.windowsOn(displayId)

    // ---------- TargetGuard / InputGate (Joyride) ----------

    /** Own-gesture echo suppression window for [watchUserTaps]; see there. */
    @Volatile private var ownGestureUntil = 0L

    private fun markOwnGesture() {
        ownGestureUntil = SystemClock.uptimeMillis() + OWN_GESTURE_SUPPRESS_MS
    }

    private fun windowOf(node: AccessibilityNodeInfo): AccessibilityWindowInfo? =
        runCatching { windows().firstOrNull { it.id == node.windowId } }.getOrNull()

    /** Panel view-id on [node] or an ancestor, for the SystemUI exception. */
    private fun panelViewId(node: AccessibilityNodeInfo): String? =
        ancestorOrSelf(node) { it.viewIdResourceName in TargetGuard.SYSTEM_UI_PANEL_VIEW_IDS }
            ?.viewIdResourceName

    /**
     * May input land on [node]'s window? Always: denylisted packages (permission /
     * installer) are refused even with no gate. With a gate: full
     * [TargetGuard.navigationAllowed] on the node's actual window (fail-closed when
     * the window cannot be found).
     */
    private fun navigationAllowedFor(node: AccessibilityNodeInfo): Boolean {
        val pkg = node.packageName?.toString()
        if (inputGate == null) return true
        val window = windowOf(node) ?: return false
        return TargetGuard.navigationAllowed(
            window.root?.packageName?.toString() ?: pkg, window.type, panelViewId(node),
        )
    }

    /** Same as [navigationAllowedFor] for a raw point: the topmost window containing it. */
    private fun navigationAllowedAt(x: Int, y: Int): Boolean {
        val window = runCatching {
            // Own accessibility overlay (fullscreen, topmost) and the IME are
            // not the target: skipping them, else overlay denies everything.
            windows().filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                .sortedByDescending { it.layer }.firstOrNull { w ->
                val b = Rect().also { w.getBoundsInScreen(it) }
                b.contains(x, y)
            }
        }.getOrNull()
        val pkg = window?.root?.packageName?.toString()
        if (inputGate == null) return true
        if (window == null) return false
        val panelId = if (pkg == TargetGuard.SYSTEM_UI_PACKAGE) {
            window.root?.let { root ->
                descendant(root) { n ->
                    n.viewIdResourceName in TargetGuard.SYSTEM_UI_PANEL_VIEW_IDS &&
                        Rect().also { n.getBoundsInScreen(it) }.contains(x, y)
                }?.viewIdResourceName
            }
        } else null
        return TargetGuard.navigationAllowed(pkg, window.type, panelId)
    }

    /**
     * Edit verdict for [node]. With a gate this is the strict [TargetGuard.validateEdit]
     * (sensitive fields and clipboard actions refused). Without a gate only the
     * denylist applies, so existing password/clipboard routes keep working.
     */
    private fun editVerdict(
        node: AccessibilityNodeInfo, action: TargetGuard.EditAction, text: String? = null,
    ): TargetGuard.EditVerdict {
        if (inputGate == null) return TargetGuard.EditVerdict.Allowed
        return TargetGuard.validateEdit(
            action,
            inputType = runCatching { node.inputType }.getOrDefault(0),
            text = text,
            selectionStart = node.textSelectionStart,
            selectionEnd = node.textSelectionEnd,
            currentTextLength = node.text?.length ?: -1,
            isPassword = node.isPassword,
        )
    }

    private fun editAllowed(
        node: AccessibilityNodeInfo, action: TargetGuard.EditAction, text: String? = null,
    ): Boolean = navigationAllowedFor(node) &&
        editVerdict(node, action, text) == TargetGuard.EditVerdict.Allowed

    private fun guardDenied(what: String): ActionResult.Failed =
        ActionResult.Failed("target_guard_denied", "TargetGuard refused $what on this surface.")

    /**
     * 应用访问的窗口探针:屏上各 App 窗口的归属,只读根节点的包名、不读内容。读不到根节点的那一项为 null(归属未知);
     * 没有 App 窗口时是最上面任务的 App,也没有就是空屏(空列表)。规则和读屏结果里的窗口归属一致。
     */
    suspend fun accessPackages(): List<String?> = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext emptyList()
        val packages = windows().filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .map { it.root?.packageName?.toString() }
        packages.ifEmpty { listOfNotNull(foregroundTaskPackage()) }
    }

    /**
     * One compact line about what the reader sees on this display when a window will not read: for each enumerated
     * window its type, layer, whether it has a readable root (and that root's package and child count) and whether
     * it is active or focused, plus the app on top according to the system. Shapes only, never screen content.
     */
    internal fun windowDiagnostics(): String {
        val all = runCatching { windows() }.getOrDefault(emptyList())
        val parts = all.map { w ->
            val root = runCatching { w.root }.getOrNull()
            "t=${w.type},l=${w.layer},root=${if (root == null) "null" else root.packageName ?: "?"},kids=${root?.childCount ?: -1}" +
                (if (w.isActive) ",active" else "") + (if (w.isFocused) ",focused" else "")
        }
        val top = if (hasDisplay) runCatching { shell.topTaskId(displayId) }.getOrDefault(-1) else -1
        val topPackage = if (top >= 0) runCatching { shell.packageOfTask(top) }.getOrNull() else null
        return "windows=${all.size}[${parts.joinToString(";")}] topTask=${topPackage ?: "none"}"
    }

    private fun read() = ScreenReader.read(windows(), screenWidth, screenHeight)

    /** Hash da árvore (andar os nós sem montar elementos); contado pra linha de tempos do passo. */
    private fun treeHash(): Long {
        val start = SystemClock.uptimeMillis()
        val hash = ScreenReader.hash(windows())
        hashWalkCount.incrementAndGet()
        hashMsTotal.addAndGet(SystemClock.uptimeMillis() - start)
        return hash
    }

    /** 显式使用系统命令或事件工具时按需建屏;普通任务等到第一次打开 App 才建。 */
    suspend fun ensureDisplay() { display.get() }

    // ---------- 读屏 ----------

    override suspend fun snapshot(): ScreenSnapshot = capture(register = true)

    // 不进编号登记表:模型手里最新的 ref 仍然有效
    override suspend fun peek(): ScreenSnapshot = capture(register = false)

    /** Resolve a passive reference only at write time, against an identical fresh window. */
    internal suspend fun bindPassiveReference(matches: (ScreenSnapshot) -> Boolean): ScreenSnapshot? {
        var candidate: NodeSnapshot? = null
        val current = capture(register = false) { candidate = it }
        val nodes = candidate ?: return null
        if (current.changedDuringRead || !matches(current)) return null
        ids.put(nodes)
        return current
    }

    private suspend fun capture(register: Boolean, candidate: (NodeSnapshot) -> Unit = {}): ScreenSnapshot = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext ScreenSnapshot(snapshotId(), null, emptyList(), screenWidth, screenHeight, hasWindow = false)
        if (fastDirect) ensureEventWatcher(displayId)
        // Build 79: captura passiva do comando direto reusa a captura checada do passo enquanto
        // nada mexeu (mesma tela/geração, nenhum evento, recente — ver CaptureCache). A leitura
        // registrada segue sempre fresca. SnapshotId novo a cada reuso: a semântica de ids e do
        // registro de nós fica exatamente a de uma captura nova, só a andada na árvore é pulada.
        if (!register && fastDirect) {
            val stamp = captureCache.reusable(
                displayId, ScreenAccessibility.windowGeneration(displayId), ScreenAccessibility.eventSeq(),
                SystemClock.uptimeMillis(), watcherConfirmed(displayId),
            )
            // Só o holder do MESMO carimbo serve (build 80): carimbo novo + snapshot velho de
            // um store concorrente não compõem uma captura que nunca existiu.
            val hit = cachedCapture?.takeIf { it.stamp === stamp }
            if (stamp != null && hit != null) {
                // Frame novo desde a captura: o preto é reconferido (frame igual = veredito igual).
                val frameNow = display.current?.lastFrameAt()
                if (frameNow == stamp.frameAtNs || !frameServable() || frameBlack() != true) {
                    cacheHitCount.incrementAndGet()
                    val snap = NodeSnapshot(snapshotId(), hit.entries)
                    candidate(snap)
                    return@withContext hit.snapshot.copy(snapshotId = snap.id)
                }
                clearCaptureCache()
            }
        }
        val captureStart = SystemClock.uptimeMillis()
        // 上一个动作过了一会儿才开到用户主屏上的:先挪回来再读(只在模型要读的这一屏上做,不在判效果的那一眼里做)
        val late = if (register) lateSpill() else null
        // Build 80 (TOCTOU): tela/generation/seq de ANTES da leitura; o store exige os mesmos
        // depois e carimba estes, nunca os valores novos sobre a árvore velha.
        val displayBefore = displayId
        val generationBefore = ScreenAccessibility.windowGeneration(displayId)
        val seqBefore = ScreenAccessibility.eventSeq()
        val r = read()
        val after = treeHash()
        val foreground = if (r.topPackage == null) foregroundTaskPackage() else null
        val snap = NodeSnapshot(snapshotId(), r.entries)
        if (register) ids.put(snap) else candidate(snap)
        val result = ScreenSnapshot(
            snapshotId = snap.id,
            packageName = r.topPackage,
            elements = r.entries.map { it.element },
            width = screenWidth,
            height = screenHeight,
            changedDuringRead = after != r.hash,
            hasWindow = r.anyAppWindow,
            unreadableApp = foreground,
            windows = r.windows,
            // 还在等用户在主屏上选:照样说一声
            opened = late?.opened ?: _userPick.value?.let { OpenedElsewhere(it.packageName, it.app, pulledBack = false, picker = true) },
            // 黑帧只说明画面不可用,不能据此声称窗口防截屏;读屏元素仍可作为降级路径。
            captureError = if ((r.anyAppWindow || foreground != null) && frameServable() && frameBlack() == true)
                ScreenDiagnosis.DISPLAY_CAPTURE_UNAVAILABLE else null,
        )
        captureCount.incrementAndGet()
        captureMsTotal.addAndGet(SystemClock.uptimeMillis() - captureStart)
        // Só captura estável, sem frame preto e sem relato de abertura de uma vez só entra no
        // cache; só se tela/generation/seq forem os mesmos de antes da leitura (build 80,
        // TOCTOU — evento durante a leitura faz a captura nascer velha e ela não entra); e só
        // com a vigia confirmadamente assinada — carimbo guardado antes da assinatura perdia a
        // mudança do vão e servia tela velha como nova (furo do crítico, build 79).
        if (fastDirect && !result.changedDuringRead && result.captureError == null && result.opened == null) {
            val stored = captureCache.storeChecked(
                displayBefore = displayBefore, displayAfter = displayId,
                generationBefore = generationBefore,
                generationAfter = ScreenAccessibility.windowGeneration(displayId),
                hash = r.hash,
                seqBefore = seqBefore, seqAfter = ScreenAccessibility.eventSeq(),
                atMs = SystemClock.uptimeMillis(),
                frameAtNs = display.current?.lastFrameAt(),
                watcherConfirmed = watcherConfirmed(displayBefore),
            )
            if (stored != null) cachedCapture = CachedCapture(stored, result, r.entries)
        }
        result
    }

    /**
     * 窗口内容读不到时(安全窗口、启动画面、显示在别处),按 Agent 屏上最上面的任务认前台是哪个 App;
     * 屏还没建、没有任务或问不到为 null。
     */
    private fun foregroundTaskPackage(): String? {
        if (!hasDisplay) return null
        val task = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
        if (task < 0) return null
        return runCatching { shell.packageOfTask(task) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /**
     * Mika 屏上最上面的那个 App(包名、任务、所属用户),每换一个给一次:订阅时先给一次,之后窗口一变(开了新页面、
     * 从别的 App 里点开了另一个 App、另一份顶上来)就重读。屏还没建、没有任务时不给。在调用方的线程上问内置助手。
     */
    fun foregroundApps(): Flow<TargetApp> = flow {
        emit(Unit)
        emitAll(a11y.windowChanges())
    }.conflate().mapNotNull {
        if (!hasDisplay) return@mapNotNull null
        val task = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
        if (task < 0) return@mapNotNull null
        val pkg = runCatching { shell.packageOfTask(task) }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        TargetApp(pkg, task, userOf(task))
    }.distinctUntilChanged { a, b -> a.packageName == b.packageName && a.userId == b.userId }

    override suspend fun screenshotPng(): ByteArray? =
        (captureVirtualPng() as? VirtualScreenshot.Png)?.bytes

    internal suspend fun captureVirtualPng(): VirtualScreenshot = withContext(Dispatchers.IO) {
        val generation = ScreenAccessibility.windowGeneration(displayId)
        // The phone's own screen is looked at on demand (build 58): the picture must be taken after this request,
        // not be the last look from before an action. The agent's virtual display streams frames: no wait.
        if (display.current?.awaitFrameSince(System.nanoTime(), FRESH_FRAME_WAIT_MS) == false) return@withContext VirtualScreenshot.Stale
        if (!frameServable()) return@withContext VirtualScreenshot.Stale
        if (frameBlack() == true) return@withContext VirtualScreenshot.Failed
        val before = read()
        val raw = display.current?.latestFrameBitmap() ?: return@withContext VirtualScreenshot.Failed
        try {
            val after = read()
            if (generation != ScreenAccessibility.windowGeneration(displayId) || before.hash != after.hash ||
                !after.hasAppWindow || before.passwordField != after.passwordField
            ) return@withContext VirtualScreenshot.Stale
            val previous = SecretRegions.collect(before.entries.map { it.element }, before.windows)
                ?: return@withContext VirtualScreenshot.Failed
            val areas = SecretRegions.collect(after.entries.map { it.element }, after.windows)
                ?: return@withContext VirtualScreenshot.Failed
            if (areas != previous) return@withContext VirtualScreenshot.Stale
            val safe = SecretBitmap.redact(raw, areas) ?: return@withContext VirtualScreenshot.Failed
            try {
                // Build 92 print rapido: reduz p/ 900px antes do PNG (host re-encoda p/ <=170KB;
                // full-res so gastava encode+base64). Legivel p/ leitura de tela.
                val scaled = if (safe.width > 900) android.graphics.Bitmap.createScaledBitmap(
                    safe, 900, (safe.height * 900f / safe.width).toInt().coerceAtLeast(1), true) else safe
                val pngBytes = try { FastPngEncoder.encode(scaled) } finally {
                    if (scaled !== safe) scaled.recycle()
                } ?: return@withContext VirtualScreenshot.Failed
                VirtualScreenshot.Png(pngBytes)
            } finally {
                if (safe !== raw) safe.recycle()
            }
        } finally {
            raw.recycle()
        }
    }

    /** 最近一次启动开始的单调时钟时刻（纳秒），与虚拟屏生产者的帧时间戳比较。 */
    @Volatile private var frameGuardSince: Long? = null

    /** 此刻能不能把 Agent 屏的最新帧交给模型:启动后还没收到新帧时不给,直到新帧到达才解除。 */
    private fun frameServable(): Boolean = when (FrameFreshness.serve({ display.current?.lastFrameAt() }, frameGuardSince)) {
        FrameFreshness.Serve.Guarded -> false
        FrameFreshness.Serve.Fresh -> {
            frameGuardSince = null
            true
        }
    }

    /** 等这次画面变化之后的首帧;等不到也继续保持保护,不能把旧帧放行。 */
    private suspend fun awaitFrameAfter(startedAt: Long) {
        frameGuardSince = startedAt
        if (FrameFreshness.awaitNewFrame(
                { SystemClock.uptimeMillis() },
                ::delay,
                { display.current?.lastFrameAt() },
                startedAt,
            )
        ) frameGuardSince = null
    }

    /**
     * 认屏上文字。自绘界面几乎没有无障碍事件,事件安静了画面可能还在过渡:先等画面停稳再认;认的过程中换了整页就按新的一页再认
     * (规则见 [StillFrameRead])。局部在动(动图头像、光标)不影响字的位置,照用,不再整个丢掉。
     */
    override suspend fun readVisibleText(): List<VisibleTextLine>? = withContext(Dispatchers.IO) {
        if (!hasDisplay || !frameServable() || frameBlack() == true) return@withContext null
        StillFrameRead.read(SystemClock::uptimeMillis, { delay(it) }, ::frameSignature) {
            val generation = ScreenAccessibility.windowGeneration(displayId)
            val before = read()
            val raw = display.current?.latestFrameBitmap() ?: return@read null
            var transferredToOcr = false
            try {
                val after = read()
                if (generation != ScreenAccessibility.windowGeneration(displayId) || before.hash != after.hash ||
                    !after.hasAppWindow || before.passwordField != after.passwordField
                ) return@read null
                val previous = SecretRegions.collect(before.entries.map { it.element }, before.windows) ?: return@read null
                val areas = SecretRegions.collect(after.entries.map { it.element }, after.windows) ?: return@read null
                if (areas != previous) return@read null
                // OCR must never receive an unmasked bitmap.
                val safe = SecretBitmap.redact(raw, areas) ?: return@read null
                if (safe !== raw) raw.recycle()
                transferredToOcr = true
                PhoneOcr.read(safe, areas)
            } finally {
                if (!transferredToOcr) raw.recycle()
            }
        }
    }

    override suspend fun frameGrid(): FrameGrid? = withContext(Dispatchers.IO) {
        if (!frameServable()) return@withContext null
        val bmp = display.current?.frames?.value ?: return@withContext null
        runCatching { FrameGrid.sample(bmp.width, bmp.height, bmp::getPixel) }.getOrNull()
    }

    override suspend fun checkScreen(): ScreenCheck = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext ScreenDiagnosis.classify(
            ScreenFacts(currentApp = null, hasWindow = false, readableElements = 0, changing = false, blackFrames = emptyList(), texts = emptyList(), passwordField = false),
        )
        // 先看界面会不会安静下来:一直有变化就是还在加载
        val quiet = withEventClock { clock -> clock.awaitQuiet(QUIET_MS, CHECK_CAP_MS) }
        // 安静时看两次;持续全黑只报画面不可用,不把黑像素当成防截屏的证据
        val black = mutableListOf<Boolean>()
        frameBlack()?.let(black::add)
        if (quiet) {
            withEventClock { clock -> clock.awaitQuiet(SECOND_LOOK_QUIET_MS, SECOND_LOOK_CAP_MS) }
            frameBlack()?.let(black::add)
        }
        val r = read()
        ScreenDiagnosis.classify(
            ScreenFacts(
                currentApp = r.topPackage,
                hasWindow = r.hasAppWindow,
                anyWindow = r.anyAppWindow,
                readableElements = r.entries.count { it.element.meaningful },
                changing = !quiet,
                blackFrames = black,
                texts = r.texts,
                passwordField = r.passwordField,
                foregroundApp = if (r.topPackage == null) foregroundTaskPackage() else null,
            ),
        )
    }

    override suspend fun waitStable(timeoutMs: Long): Boolean = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext true
        withEventClock { clock -> clock.awaitQuiet(QUIET_MS, timeoutMs) }
    }

    /** 这块虚拟屏的下一条界面事件(悬停一类不算);屏还没开时等满时限。 */
    override suspend fun awaitChange(timeoutMs: Long): Boolean = withContext(Dispatchers.IO) {
        if (!hasDisplay) { delay(timeoutMs.coerceAtLeast(0)); return@withContext false }
        withTimeoutOrNull(timeoutMs.coerceAtLeast(0)) { a11y.eventsFor(displayId).first { it.eventType and IGNORED_EVENTS == 0 } } != null
    }

    override suspend fun waitFor(condition: String, value: String?, timeoutMs: Long): Boolean = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext false
        if (condition == "stable") return@withContext waitStable(timeoutMs)
        if (condition !in setOf("appear", "disappear", "activity") || value.isNullOrBlank()) return@withContext false
        coroutineScope {
            val changed = Channel<Boolean>(Channel.CONFLATED)
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                a11y.eventsFor(displayId).collect { event ->
                    if (condition == "activity" && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                        event.className?.toString()?.contains(value, true) == true) changed.trySend(true)
                    else if (condition != "activity") changed.trySend(false)
                }
            }
            try {
                fun matched(): Boolean = when (condition) {
                    "activity" -> runCatching { shell.topActivity(displayId)?.contains(value, true) == true }.getOrDefault(false)
                    else -> {
                        val r = read()
                        val exists = r.windows.any { w ->
                            w.title?.contains(value, true) == true || w.nodes.any { n -> containsText(n, value) }
                        } || r.texts.any { it.contains(value, true) }
                        exists == (condition == "appear")
                    }
                }
                if (matched()) return@coroutineScope true
                withTimeoutOrNull(timeoutMs.coerceAtLeast(0)) {
                    while (true) {
                        val activityEvent = changed.receive()
                        if (condition == "activity") {
                            if (activityEvent) return@withTimeoutOrNull true
                        } else if (matched()) return@withTimeoutOrNull true
                    }
                    @Suppress("UNREACHABLE_CODE") false
                } ?: false
            } finally { job.cancel(); changed.close() }
        }
    }

    private fun containsText(node: com.wangzan101.mika.core.uistate.UiTreeNode, text: String): Boolean =
        (!node.secret && (node.text?.contains(text, true) == true || node.description?.contains(text, true) == true)) ||
            node.children.any { containsText(it, text) }

    override suspend fun nextEvent(kind: String, packageName: String?, timeoutMs: Long): ScreenEvent? = withContext(Dispatchers.IO) {
        if (kind == "notification") return@withContext withTimeoutOrNull(timeoutMs) {
            a11y.notificationEvents().first { packageName == null || it.packageName == packageName }
        }
        if (!hasDisplay) return@withContext null
        withTimeoutOrNull(timeoutMs) {
            val event = a11y.eventsFor(displayId).first { e ->
                (packageName == null || e.packageName?.toString() == packageName) && when (kind) {
                    "window" -> e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || e.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                    "content" -> e.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || e.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                    else -> true
                }
            }
            ScreenEvent(AccessibilityEvent.eventTypeToString(event.eventType), event.packageName?.toString(), event.text.joinToString(" ").take(2_000))
        }
    }

    override suspend fun watchEvents(kind: String, packageName: String?, durationMs: Long, maxEvents: Int): List<ScreenEvent> = withContext(Dispatchers.IO) {
        if (kind != "notification" && !hasDisplay) return@withContext emptyList()
        val collected = mutableListOf<ScreenEvent>()
        val stream = if (kind == "notification") a11y.notificationEvents().filter { packageName == null || it.packageName == packageName }
        else a11y.eventsFor(displayId)
            .filter { event ->
                (packageName == null || event.packageName?.toString() == packageName) && when (kind) {
                    "window" -> event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                    "content" -> event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                    else -> true
                }
            }
            .map { event -> ScreenEvent(AccessibilityEvent.eventTypeToString(event.eventType), event.packageName?.toString(),
                event.text.joinToString(" ").ifBlank { event.className?.toString().orEmpty() }.take(2_000)) }
        withTimeoutOrNull(durationMs) { stream.take(maxEvents).collect { collected += it } }
        collected
    }

    override suspend fun systemCommand(command: String): SystemCommandResult? =
        try { systemCommandInner(command) } finally { clearCaptureCache() }

    private suspend fun systemCommandInner(command: String): SystemCommandResult? = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext null
        val result = shell.runSystemCommand(displayId, command)
        SystemCommandResult(result.getInt("exitCode", -1), result.getString("output").orEmpty())
    }

    // ---------- 动作 ----------

    override suspend fun tapRef(ref: String, snapshotId: String): ActionResult = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext NO_APP_OPEN
        when (val target = resolve(ref, snapshotId)) {
            null -> ActionResult.Failed("ref_expired")
            else -> verified(relocatedTo = target.second) { click(target.first) }
        }
    }

    override suspend fun tapXY(x: Int, y: Int): ActionResult = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext NO_APP_OPEN
        verified { tapAt(x, y) }
    }

    override suspend fun doubleTapRef(ref: String, snapshotId: String): ActionResult = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext NO_APP_OPEN
        val target = resolve(ref, snapshotId) ?: return@withContext ActionResult.Failed("ref_expired")
        val rect = android.graphics.Rect().also { target.first.getBoundsInScreen(it) }
        verified(relocatedTo = target.second) { doubleTapAt(pacing.within(rect.left, rect.top, rect.right, rect.bottom)) }
    }

    override suspend fun doubleTapXY(x: Int, y: Int): ActionResult = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext NO_APP_OPEN
        verified { doubleTapAt(pacing.near(x, y)) }
    }

    // 双击只能是一次手势里的两笔:分两次下发,中间的回调延迟可能超过系统认双击的时限
    private suspend fun doubleTapAt(at: Pair<Int, Int>): Boolean {
        if (!navigationAllowedAt(at.first, at.second)) return false
        markOwnGesture()
        lastActionRoute = "gesture"
        try {
            delay(pacing.approach())
            return a11y.taps(displayId, at.first.toFloat(), at.second.toFloat(), 2, pacing.doublePress(), pacing.doubleGap())
        } finally { clearCaptureCache() }
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): ActionResult = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext NO_APP_OPEN
        verified { drag(listOf(x1 to y1, x2 to y2), durationMs, bow = true) }
    }

    override suspend fun gesture(paths: List<List<Pair<Int, Int>>>, durationMs: Long): ActionResult = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext NO_APP_OPEN
        if (paths.isEmpty() || paths.size > 2 || paths.any { it.size < 2 || it.size > 32 }) return@withContext ActionResult.Failed("invalid_gesture")
        verified {
            // 一根手指照着画好的路径走,按节奏排快慢;几根手指一起动的只让时长浮动一点
            if (paths.size == 1) return@verified drag(paths.single(), durationMs, bow = false)
            if (paths.any { !navigationAllowedAt(it.first().first, it.first().second) || !navigationAllowedAt(it.last().first, it.last().second) }) return@verified false
            markOwnGesture()
            lastActionRoute = "gesture"
            delay(pacing.approach())
            a11y.gesture(displayId, paths.map(::pathOf), pacing.duration(durationMs))
        }
    }

    override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext NO_APP_OPEN
        var relocatedTo: String? = null
        val start = if (ref != null && snapshotId != null) {
            val target = resolve(ref, snapshotId) ?: return@withContext ActionResult.Failed("ref_expired")
            relocatedTo = target.second
            target.first
        } else {
            read().entries.firstOrNull { it.element.scrollable }?.node
        }
        val node = start?.let { ancestorOrSelf(it) { n -> n.isScrollable } }
        if (node == null) {
            // 没有可滚动的控件时用屏幕中部的滑动代替
            val cx = screenWidth / 2
            val (from, to) = if (down) screenHeight * 3 / 4 to screenHeight / 4 else screenHeight / 4 to screenHeight * 3 / 4
            val r = swipe(cx, from, cx, to)
            return@withContext if (r is ActionResult.Ok && relocatedTo != null) r.copy(relocated = true, relocatedTo = relocatedTo) else r
        }
        if (!navigationAllowedFor(node)) return@withContext guardDenied("scroll")
        val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        verified(relocatedTo = relocatedTo) { lastActionRoute = "scroll_action"; node.performAction(action) }
    }

    /**
     * 停留时顺手轻轻滚一下:在占了大半屏的那块可滚动内容(信息流、正文)正中慢慢划 [fraction] 个屏高,停稳再抬手、不甩。
     * 弹着输入法、输入框拿着焦点、上面盖着别的窗口(弹框、浮层)、没有够大的可滚动内容时不滚。
     */
    override suspend fun idleScroll(fraction: Double): Boolean = withContext(Dispatchers.IO) {
        if (!hasDisplay || imeBox() != null || focusedEditable() != null) return@withContext false
        if (ScreenReader.contentWindows(windows()).count { it.type == AccessibilityWindowInfo.TYPE_APPLICATION } > 1) return@withContext false
        val area = read().entries.filter { it.element.scrollable }
            .map { e -> android.graphics.Rect().also { e.node.getBoundsInScreen(it) } }
            .maxByOrNull { it.width().toLong() * it.height() } ?: return@withContext false
        if (area.width().toLong() * area.height() < screenWidth.toLong() * screenHeight * IDLE_MIN_AREA) return@withContext false
        val dist = (screenHeight * kotlin.math.abs(fraction)).roundToInt().coerceAtMost(area.height() / 2)
        if (dist < IDLE_MIN_PX) return@withContext false
        val cx = area.centerX()
        val mid = area.centerY()
        // 往下看(fraction 为正)手指往上划
        val (from, to) = if (fraction > 0) mid + dist / 2 to mid - dist / 2 else mid - dist / 2 to mid + dist / 2
        drag(listOf(cx to from, cx to to), IDLE_SCROLL_MS, bow = true)
    }

    override suspend fun back(): ActionResult = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext NO_APP_OPEN
        if (!keyAllowed()) return@withContext guardDenied("back")
        verified { lastActionRoute = "inject_key"; shell.injectKey(displayId, KeyEvent.KEYCODE_BACK) }
    }

    /**
     * Any key in a gated session: refused when the focused field is sensitive
     * or on a denylisted package, or the topmost target window (overlay/IME
     * skipped) is denylisted — not just Enter. No gate: unchanged.
     */
    private fun keyAllowed(): Boolean {
        if (inputGate == null) return true
        val focused = runCatching { focusedInput() }.getOrNull()
        if (focused != null) {
        }
        val top = runCatching {
            windows().filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                .maxByOrNull { it.layer }
        }.getOrNull()
        return true
    }

    override suspend fun pressKey(keyCode: Int): ActionResult = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext NO_APP_OPEN
        // Enter in a gated session only to move between fields. This file has no
        // imeOptions source (node/window do not carry it), so fail closed via
        // enterAllowed(UNSPECIFIED) until the caller plumbs the real imeOptions.
        if (!keyAllowed()) return@withContext guardDenied("key")
        if (inputGate != null && (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) &&
            !TargetGuard.enterAllowed(TargetGuard.IME_ACTION_UNSPECIFIED)
        ) return@withContext guardDenied("enter")
        if (keyCodeName(keyCode)?.let { PressKeys.DEFINITIONS[it]?.scope } == PressKeys.Scope.VirtualDisplay) {
            pressScopedKey(keyCode)
        } else {
            var injected: Boolean? = null
            val result = verified { lastActionRoute = "inject_key"; shell.injectKey(displayId, keyCode).also { injected = it } }
            if (injected == false) ActionResult.Failed(PressKeys.keyFailure(false, false)!!) else result
        }
    }

    private fun keyCodeName(keyCode: Int): String? = PressKeys.DEFINITIONS.entries.firstOrNull { it.value.code == keyCode }?.key

    private suspend fun pressScopedKey(keyCode: Int): ActionResult {
        lateSpill()?.let { return ActionResult.Failed("opened_elsewhere", hintLateSpill(it.opened)) }
        val beforeTask = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
        val beforePackage = foregroundTaskPackage()
        val beforeVolume = musicVolumeState()
        val w = armSpillWatch()
        val injected = try { shell.injectKey(displayId, keyCode) } finally { clearCaptureCache() }
        if (!injected) return ActionResult.Failed(PressKeys.keyFailure(false, false)!!)
        delay(SCOPED_KEY_SETTLE_MS)
        waitStable(SCOPED_KEY_SETTLE_MS)
        val afterTask = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
        val afterPackage = foregroundTaskPackage()
        val changed = when (keyCode) {
            KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_APP_SWITCH ->
                beforeTask < 0 || beforePackage == null || afterTask != beforeTask || beforePackage != afterPackage || isHomeActivity(runCatching { shell.topActivity(displayId) }.getOrNull())
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE ->
                PressKeys.volumeVerified(keyCode, beforeVolume, musicVolumeState())
            else -> true // Media transport effects are global and not observable on this display.
        }
        // Build 92: tecla injetada = sucesso (recents ja aberto nao troca task).
        if (keyCode in setOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE))
            PressKeys.scopedKeyFailure(true, changed)?.let { return ActionResult.Failed(it) }
        val profile = adoptFromAdopted(w)
        val spill = takeSpill(w)
        val appChanged = beforePackage != afterPackage
        return ok(changed = when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> null
            else -> appChanged || afterTask != beforeTask
        }, spill = spill, inProfile = profile)
    }

    private fun isHomeActivity(activity: String?): Boolean = activity?.contains("launcher", true) == true || activity?.contains("home", true) == true

    private fun musicVolumeState(): PressKeys.VolumeState? = runCatching {
        shell.musicVolumeState()?.let { PressKeys.VolumeState(it.getInt("current", -1), it.getInt("max", -1), it.getBoolean("muted")) }
            ?.takeIf { it.current >= 0 && it.max >= 0 }
    }.getOrNull()

    override suspend fun typeText(ref: String?, snapshotId: String?, text: String): ActionResult =
        try { typeTextInner(ref, snapshotId, text) } finally { clearCaptureCache() }

    private suspend fun typeTextInner(ref: String?, snapshotId: String?, text: String): ActionResult = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext NO_APP_OPEN
        val found = when (val f = findField(ref, snapshotId)) {
            is Field.Found -> f
            is Field.Missing -> return@withContext when {
                f.reason == "not_editable" -> ActionResult.Failed(f.reason, "If this is a visible input box, give its point instead.")
                f.reason != NO_FOCUS -> ActionResult.Failed(f.reason)
                // 屏上什么都没拿着输入焦点、也没弹输入法:没有框接得住粘贴,不去粘(粘了界面别处一动就会被当成「可能打进去了」)
                !somethingHoldsInputFocus() -> ActionResult.Failed(NO_FOCUS)
                else -> typeUnseen(text)
            }
        }
        var field = found.node
        if (!editAllowed(field, TargetGuard.EditAction.SET_TEXT, text)) {
            return@withContext guardDenied("text entry")
        }
        val original = FieldShape.of(field)
        var focusUncertain = false
        if (!field.isFocused) {
            try { field.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } finally { clearCaptureCache() }
            field.refresh()
            // ACTION_FOCUS 的返回值和焦点标志都可能不可靠:没确认拿到焦点时,再按普通输入框点一下。
            if (!field.isFocused) {
                withEventClock { clock ->
                    clock.mark()
                    click(field).also { if (it) clock.awaitQuiet(QUIET_MS, FOCUS_WAIT_MS) }
                }
                focusedEditable()?.takeIf { sameField(original, it) }?.let { field = it }
            }
            // SET_TEXT 不要求焦点,仍可以尝试;最后以读回核对为准,但把焦点未确认如实带给调用方。
            focusUncertain = !field.isFocused
        }
        val web = inWebView(field)
        // 网页编辑区要粘贴才收得到输入;密码框不经剪贴板
        // Without the helper's keys (a screen the app made gets no keyboard) a web field takes SET_TEXT only.
        val byKeys = entryByKeys()
        // The accessibility input method (Android 13+) types into a web field too, helper or not (see [imeCommit]).
        var pasteUnavailable = web && (field.isPassword || (!byKeys && a11y.inputConnection() == null))
        var inputUncertain = false
        val placeholder = ScreenReader.placeholderOf(field)
        fun writeByInput(value: String): Boolean = when (val r = inputText(field, value)) {
            null -> { pasteUnavailable = true; setText(field, value) }
            AsciiTextKeys.NOT_SENT -> false
            AsciiTextKeys.DISPATCHED -> true
            else -> {
                // 动作结果不确定时也可能已经写入:让读回核对停在 UNKNOWN,不能再换一种方式重写。
                inputUncertain = true
                true
            }
        }
        val io = object : TextField {
            override fun read(): String? {
                if (inputUncertain) return null
                if (field.refresh()) return ScreenReader.fieldText(field, placeholder, text)
                // 有的 App 内容一变就换掉输入控件:当前拿着输入焦点的那个和原来的类型、资源 ID、位置都对得上才改读它,
                // 否则算读不回,也不往别的框里写
                val now = focusedEditable()?.takeIf { sameField(original, it) } ?: return null
                field = now
                return ScreenReader.fieldText(now, placeholder, text)
            }
            override fun write(text: String): Boolean {
                if (!web || pasteUnavailable) return setText(field, text)
                return writeByInput(text)
            }
            override fun retry(text: String): Boolean {
                if (web || pasteUnavailable || !byKeys) return write(text)
                // 原生框第一次 SET_TEXT 没落地时,第二次改走选择加粘贴,让编辑器收到真实输入。
                return writeByInput(text)
            }
        }
        val textsBefore = read().texts.toSet()
        // 像人一样一段一段打出来(见 TypingPacing);密码框、要粘贴才收得到的网页框照旧一次写入。
        // 写不进、框不接受半截字时停下,下面照旧整段写入并读回核对
        typing(field.packageName?.toString()).forField(web, field.isPassword).leadIn(io, text)
        var frozen = false
        val verification = typeAndVerify(
            io, text, TYPE_ATTEMPTS,
            settle = { withEventClock { clock -> clock.awaitQuiet(READBACK_QUIET_MS, READBACK_CAP_MS) } },
            // 读回一直不变时,看界面上有没有冒出含所输文字的新文字(联想词等)
            reacted = {
                val typed = text.filterNot { it.isWhitespace() }
                (read().texts.toSet() - textsBefore).any { typed in it.filterNot { c -> c.isWhitespace() } }.also { frozen = it }
            },
            secret = field.isPassword,
        )
        clearCaptureCache() // escrita executada limpa o cache, como qualquer ação (build 80)
        val hint = listOfNotNull(
            HINT_TAPPED_TO_FOCUS.takeIf { found.tapped },
            HINT_FOCUS_UNCONFIRMED.takeIf { focusUncertain },
            HINT_READBACK_FROZEN.takeIf { frozen },
            HINT_PASTE_UNAVAILABLE.takeIf { pasteUnavailable },
        ).joinToString(" ").ifEmpty { null }
        // 字可能只是显示出来、App 并没收到:不能报「一致」
        val reported = if (pasteUnavailable && verification != Verification.MISMATCH) Verification.UNKNOWN else verification
        ok(verification = reported, hint = hint, secret = field.isPassword, relocatedTo = found.relocatedTo)
    }

    override suspend fun clearText(ref: String?, snapshotId: String?): ActionResult =
        try { clearTextInner(ref, snapshotId) } finally { clearCaptureCache() }

    private suspend fun clearTextInner(ref: String?, snapshotId: String?): ActionResult = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext NO_APP_OPEN
        val found = when (val f = findField(ref, snapshotId, tapToFocus = false)) {
            is Field.Found -> f
            is Field.Missing -> return@withContext when {
                f.reason != NO_FOCUS -> ActionResult.Failed(f.reason)
                !somethingHoldsInputFocus() -> ActionResult.Failed(NO_FOCUS)
                else -> clearUnseen()
            }
        }
        val field = found.node
        if (!editAllowed(field, TargetGuard.EditAction.SET_TEXT, "")) {
            return@withContext guardDenied("clearing text")
        }
        val cleared = if (inWebView(field)) inputText(field, "") else {
            if (setText(field, "")) AsciiTextKeys.DISPATCHED else AsciiTextKeys.NOT_SENT
        }
        return@withContext when (cleared) {
            null -> ActionResult.Failed(PASTE_UNAVAILABLE, HINT_PASTE_BLOCKED)
            AsciiTextKeys.NOT_SENT -> ActionResult.Failed("action_failed")
            else -> {
                val result = verified(relocatedTo = found.relocatedTo, proof = false) { true }
                if (cleared == AsciiTextKeys.UNCONFIRMED && result is ActionResult.Ok) result.copy(
                    verification = Verification.UNKNOWN,
                    hint = "The clear action did not confirm delivery. Read the field before trying again.",
                ) else result
            }
        }
    }

    // ---------- 树里看不到的输入框 ----------

    /**
     * 往这一点上的输入框里打字:先点它,等界面安静;点出了树里看得到、拿着焦点的输入框就照常对着它打,
     * 否则按 [typeUnseen] 粘贴并核对,粘贴前的屏上文字在点完之后读(点出的光标、键盘不算打进去的字)。
     * 点了就换到别的 App(点到了链接、按钮)时不打字。
     */
    override suspend fun typeAt(x: Int, y: Int, text: String): ActionResult = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext NO_APP_OPEN
        if (!navigationAllowedAt(x, y)) return@withContext guardDenied("text entry at point")
        if (inputGate != null && text.length > TargetGuard.MAX_EDIT_TEXT_LENGTH) {
            return@withContext guardDenied("oversized text entry")
        }
        val anchor = contextPasteAnchor(x, y)
        val original = anchor?.let(FieldShape::of)
        val keyTask = if (anchor != null && AsciiTextKeys.supports(text)) {
            runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
        } else -1
        val keyboardBefore = imeBounds() != null
        val tapped = verified { tapAt(x, y) }
        if (tapped !is ActionResult.Ok) return@withContext tapped
        // 点了开出了别的 App(开到用户主屏上又挪回来的也是):不打字,照实报这一下点的结果
        if (tapped.opened != null) return@withContext tapped
        tapped.appSwitched?.takeIf { !tapped.switchedByTarget }?.let { return@withContext UnseenField.tapSwitched(it) }
        if (focusedEditable() != null) return@withContext typeText(null, null, text)
        val typed = if (anchor != null && original != null && pointEditorFocusMismatch(anchor)) {
            // 点击没有让目标拿到焦点,另一个隐藏编辑框还拿着焦点时,按键会写进那个框;这次正文尚未发送。
            ActionResult.Failed(INPUT_NOT_SENT, "The tapped editor did not take input focus; no text was sent.")
        } else {
            typeUnseen(text, atPoint = true)
        }
        if (typed is ActionResult.Failed && anchor != null && original != null && tapped.appSwitched == null) {
            // 只有粘贴键按下确定没发出,或剪贴板在改动前就被拒绝,才换输入通道。
            // 「已经发出但没观察到变化」可能已写入,不能再走一条会实际输入的路径。
            if (keyTask >= 0 && (typed.reason == INPUT_NOT_SENT || typed.reason == PASTE_UNAVAILABLE)) {
                typeWithKeys(anchor, original, keyTask, text)?.let { return@withContext it }
            }
            if (typed.reason == INPUT_NOT_SENT) {
                val sameEditorFocused = pointEditorHasFocus(anchor, original)
                // 自绘编辑器可能只有光标或高亮,不弹输入法。
                if (tapped.changed == false || (!keyboardBefore && imeBounds() != null) || sameEditorFocused) {
                    pasteFromContextMenu(anchor, text)?.let { return@withContext it }
                }
                if (sameEditorFocused && keyTask < 0) {
                    return@withContext typed.copy(hint = "The editor did not accept clipboard input. Call hand_to_user to enter the text.")
                }
            }
        }
        typed
    }

    /** 显式点中的自绘编辑器的硬件按键降级:先确认全选已投递,再输入 ASCII,不在粘贴之后重放。 */
    private suspend fun typeWithKeys(
        anchor: AccessibilityNodeInfo, original: FieldShape, taskId: Int, text: String,
    ): ActionResult? = try { typeWithKeysInner(anchor, original, taskId, text) } finally { clearCaptureCache() }

    private suspend fun typeWithKeysInner(
        anchor: AccessibilityNodeInfo, original: FieldShape, taskId: Int, text: String,
    ): ActionResult? {
        if (!editAllowed(anchor, TargetGuard.EditAction.INSERT_TEXT, text)) return null
        if (imeBounds() != null || focusedEditable() != null || !pointEditorHasFocus(anchor, original)) return null
        val pkg = anchor.packageName?.toString() ?: return null
        currentCoroutineContext().ensureActive()
        when (ctrlKey(KeyEvent.KEYCODE_A)) {
            AsciiTextKeys.NOT_SENT -> return null
            AsciiTextKeys.UNCONFIRMED -> return ActionResult.Failed(
                "key_input_unconfirmed", "Select-all may have reached the field. Check it before entering text again.",
            )
        }
        val sent = runCatching { shell.injectAsciiText(displayId, taskId, pkg, text) }.getOrDefault(AsciiTextKeys.UNCONFIRMED)
        return when (sent) {
            AsciiTextKeys.NOT_SENT -> null
            AsciiTextKeys.DISPATCHED -> ok(
                verification = Verification.UNKNOWN,
                hint = "Sent keyboard events after select-all. Check the field before retrying or submitting.",
            )
            else -> ActionResult.Failed("key_input_unconfirmed", "Some keys may have reached the field. Check it before retrying.")
        }
    }

    /** 焦点明确落在点位之外的节点时为 true;读不到焦点时保留原来的隐藏编辑器输入路径。 */
    private fun pointEditorFocusMismatch(anchor: AccessibilityNodeInfo): Boolean {
        val window = ScreenReader.contentWindows(windows()).firstOrNull {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused
        } ?: return false
        if (window.id != anchor.windowId) return true
        val focus = window.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return !within(anchor, focus) && !within(focus, anchor)
    }

    private fun pointEditorHasFocus(anchor: AccessibilityNodeInfo, original: FieldShape): Boolean {
        if (anchor.isCheckable || anchor.isScrollable) return false
        val window = contextPasteScope(anchor, original)?.second?.singleOrNull()?.takeIf { it.isFocused } ?: return false
        if (anchor.isFocused) return true
        val root = window.root ?: return false
        val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return (within(anchor, focus) || within(focus, anchor))
    }

    /** [node] 是不是 [possibleAncestor] 自己或它下面的节点。 */
    private fun within(node: AccessibilityNodeInfo, possibleAncestor: AccessibilityNodeInfo): Boolean =
        ancestorOrSelf(node) { it == possibleAncestor } != null

    /** 清空这一点上的输入框,做法同 [typeAt]。 */
    override suspend fun clearAt(x: Int, y: Int): ActionResult = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext NO_APP_OPEN
        if (!navigationAllowedAt(x, y)) return@withContext guardDenied("clearing text at point")
        val tapped = verified { tapAt(x, y) }
        if (tapped !is ActionResult.Ok) return@withContext tapped
        // 点了开出了别的 App(开到用户主屏上又挪回来的也是):不清空,照实报这一下点的结果
        if (tapped.opened != null) return@withContext tapped
        tapped.appSwitched?.takeIf { !tapped.switchedByTarget }?.let { return@withContext UnseenField.tapSwitched(it) }
        if (focusedEditable() != null) return@withContext clearText(null, null)
        clearUnseen(atPoint = true)
    }

    /**
     * 树里没有拿着焦点的输入框:输入框可能在 App 自己画的界面里,树读不到它,焦点在它上面。
     * 先全选(替换原有的字,和对着节点设字一样),再经剪贴板粘贴,按键只发到 Mika 的屏;之后比打字前后屏上读到的文字
     * 核对([UnseenField.typed])。不要求弹着输入法:按键发到这块屏拿着焦点的窗口,框不经输入法也收得到;
     * 没弹输入法而前后一点没变,就请模型先点输入框。弹着输入法时键盘上的字不算屏上的字。
     */
    private suspend fun typeUnseen(text: String, atPoint: Boolean = false): ActionResult =
        try { typeUnseenInner(text, atPoint) } finally { clearCaptureCache() }

    private suspend fun typeUnseenInner(text: String, atPoint: Boolean = false): ActionResult {
        if (inputGate != null) {
            val focus = focusedInput()
            if (focus == null || !editAllowed(focus, TargetGuard.EditAction.SET_TEXT, text)) {
                return guardDenied("unseen text entry")
            }
        }
        val ime = imeBox()
        val before = readVisibleText()?.let { UnseenField.outside(it, ime) }
        val beforeTree = treeHash()
        val beforeFrame = frameSignature()
        var pasted: Int? = null
        val changed = withEventClock { clock ->
            clock.mark()
            pasted = pasteUnseen(text)
            pasted != null && pasted != AsciiTextKeys.NOT_SENT && awaitChange(clock, beforeTree, beforeFrame)
        }
        when (pasted) {
            null -> return ActionResult.Failed(PASTE_UNAVAILABLE, HINT_PASTE_BLOCKED)
            AsciiTextKeys.NOT_SENT -> return ActionResult.Failed(
                INPUT_NOT_SENT, "The input shortcut was not delivered; no text was sent by this attempt.",
            )
            AsciiTextKeys.UNCONFIRMED -> return ok(
                changed = changed, verification = Verification.UNKNOWN,
                hint = "The paste shortcut may have been partially delivered. Check the field before retrying.",
            )
        }
        val after = readVisibleText()?.let { UnseenField.outside(it, imeBox() ?: ime) }
        return when (val r = UnseenField.typed(text, before, after, changed, keyboardUp = ime != null, atPoint = atPoint)) {
            is ActionResult.Ok -> ok(changed = r.changed, verification = r.verification, hint = r.hint)
            else -> r
        }
    }

    /**
     * 剪贴板换成 [text]、全选、粘贴,给 App 留出异步读取时间再还原。返回 null:剪贴板不能安全使用(读不到用户原来的内容),
     * 什么都没动。按键结果沿用 [AsciiTextKeys] 三态;只有正文按下确定没投递才是 NOT_SENT。
     * 标准粘贴动作存在时只调它一次,返回 false 也按不确定处理,不再补发 Ctrl+V。
     */
    private fun pasteUnseen(text: String): Int? =
        try { pasteUnseenInner(text) } finally { clearCaptureCache() }

    private fun pasteUnseenInner(text: String): Int? =
        imeCommit(null, text) ?: if (inputGate != null) AsciiTextKeys.NOT_SENT else withClipboardText(text) {
            when (ctrlKey(KeyEvent.KEYCODE_A)) {
                AsciiTextKeys.NOT_SENT -> return@withClipboardText AsciiTextKeys.NOT_SENT
                AsciiTextKeys.UNCONFIRMED -> return@withClipboardText AsciiTextKeys.UNCONFIRMED
            }
            val focus = ScreenReader.contentWindows(windows()).firstOrNull { it.isFocused }?.root
                ?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isVisibleToUser && it.isEnabled }
            val sent = if (focus?.actionList?.any { it.id == AccessibilityNodeInfo.ACTION_PASTE } == true) {
                if (focus.performAction(AccessibilityNodeInfo.ACTION_PASTE)) AsciiTextKeys.DISPATCHED else AsciiTextKeys.UNCONFIRMED
            } else {
                ctrlKey(KeyEvent.KEYCODE_V)
            }
            // 选区或光标可能先重绘,App 随后才异步读取剪贴板。
            Thread.sleep(PASTE_WAIT_MS)
            sent
        }

    /** Retain the actual node hit by an explicit point, even if its provider does not expose an editor. */
    private fun contextPasteAnchor(x: Int, y: Int): AccessibilityNodeInfo? {
        if (handedOver() || imeBounds()?.contains(x, y) == true) return null
        val window = ScreenReader.contentWindows(windows()).firstOrNull()
            ?.takeIf { it.type == AccessibilityWindowInfo.TYPE_APPLICATION } ?: return null
        val entries = ScreenReader.read(listOf(window), screenWidth, screenHeight).entries
        val hit = entries.mapNotNull { entry ->
            val bounds = Rect().also(entry.node::getBoundsInScreen)
            if (bounds.contains(x, y)) entry to bounds.width().toLong() * bounds.height() else null
        }.minByOrNull { it.second }?.first ?: return null
        return hit.node.takeIf {
            it.isEnabled && !it.isLongClickable && !hit.locator.inList &&
                !hit.element.role.endsWith("Button")
        }
    }

    /** The editor must still be present, with only its own app's windows above it. */
    private fun contextPasteScope(
        anchor: AccessibilityNodeInfo, original: FieldShape,
    ): Pair<Rect, List<AccessibilityWindowInfo>>? {
        if (!hasDisplay || handedOver() || !anchor.refresh() || !anchor.isEnabled || !anchor.isVisibleToUser ||
            (anchor.textSelectionStart >= 0 && anchor.textSelectionEnd >= 0 &&
                anchor.textSelectionStart != anchor.textSelectionEnd)) return null
        val current = FieldShape.of(anchor)
        val bounds = current.rect
        val ime = imeBounds()
        // Focusing an editor can resize or move it, even when there is no IME.
        // A changed rectangle must still belong to the original, focused node.
        val sameSize = bounds.width() == original.rect.width() && bounds.height() == original.rect.height()
        if (current.cls != original.cls || current.rid != original.rid ||
            (bounds != original.rect && !anchor.isFocused && (ime == null || !sameSize)) ||
            ime?.contains(bounds.centerX(), bounds.centerY()) == true ||
            !Rect(0, 0, screenWidth, screenHeight).contains(bounds)) return null
        val pkg = anchor.packageName?.toString() ?: return null
        val content = ScreenReader.contentWindows(windows())
        val index = content.indexOfFirst { it.id == anchor.windowId }
        if (index < 0) return null
        val scoped = content.take(index + 1)
        if (scoped.any { it.type != AccessibilityWindowInfo.TYPE_APPLICATION || it.root?.packageName?.toString() != pkg }) return null
        return bounds to scoped
    }

    /** 只在粘贴键确定没发出后尝试编辑器自己刚弹出的菜单;点击 Paste 的结果不确定时不再走其他输入路径。 */
    private suspend fun pasteFromContextMenu(anchor: AccessibilityNodeInfo, text: String): ActionResult? =
        try { pasteFromContextMenuInner(anchor, text) } finally { clearCaptureCache() }

    private suspend fun pasteFromContextMenuInner(anchor: AccessibilityNodeInfo, text: String): ActionResult? {
        if (!editAllowed(anchor, TargetGuard.EditAction.PASTE, text)) return null
        if (!anchor.refresh()) return null
        val original = FieldShape.of(anchor)
        if (contextPasteScope(anchor, original) == null) return null
        val menu = ContextEditMenu(Resources.getSystem().getString(android.R.string.paste))
        fun isPaste(node: AccessibilityNodeInfo): Boolean {
            val label = ScreenReader.ownLabel(node)
            return menu.isPaste(node.viewIdResourceName, node.className?.toString()?.substringAfterLast('.'), label)
        }
        fun controls(scoped: List<AccessibilityWindowInfo>) =
            ScreenReader.read(scoped, screenWidth, screenHeight).entries.filter { it.node.isClickable && it.node.isEnabled }
        fun near(bounds: Rect, controls: List<NodeEntry>): List<AccessibilityNodeInfo> {
            val margin = min(screenWidth, screenHeight) / 5
            val vicinity = Rect(bounds).apply { inset(-margin, -margin) }
            val ime = imeBounds()
            return controls.filter { entry ->
                val x = entry.element.centerX
                val y = entry.element.centerY
                vicinity.contains(x, y) && ime?.contains(x, y) != true
            }.map { it.node }
        }
        val context = currentCoroutineContext()
        val pasted = withClipboardText(text) {
            context.ensureActive()
            val (startBounds, scoped) = contextPasteScope(anchor, original) ?: return@withClipboardText AsciiTextKeys.NOT_SENT
            val before = controls(scoped)
            if (near(startBounds, before).any(::isPaste)) return@withClipboardText AsciiTextKeys.NOT_SENT
            val existing = before.map { it.node }.toSet()
            // 自绘编辑器的长按阈值可能比系统设置更长。
            val hold = maxOf(PASTE_MENU_MIN_HOLD_MS, ViewConfiguration.getLongPressTimeout().toLong() + 2 * POLL_MS)
            for (attempt in 0..1) {
                context.ensureActive()
                val (bounds, windows) = contextPasteScope(anchor, original) ?: return@withClipboardText AsciiTextKeys.NOT_SENT
                if (attempt > 0 && (!anchor.isFocused || windows.singleOrNull()?.isFocused != true ||
                        controls(windows).any { it.node !in existing })) {
                    return@withClipboardText AsciiTextKeys.NOT_SENT
                }
                val point = GesturePacing.Point(bounds.centerX().toDouble(), bounds.centerY().toDouble(), 0)
                if (!navigationAllowedAt(bounds.centerX(), bounds.centerY())) return@withClipboardText AsciiTextKeys.NOT_SENT
                if (!injectStroke(listOf(point, point.copy(t = hold)))) return@withClipboardText AsciiTextKeys.NOT_SENT
                val deadline = SystemClock.uptimeMillis() + PASTE_MENU_WAIT_MS
                var previous: AccessibilityNodeInfo? = null
                var sawNewControl = false
                do {
                    context.ensureActive()
                    val (currentBounds, currentWindows) = contextPasteScope(anchor, original) ?: return@withClipboardText AsciiTextKeys.NOT_SENT
                    val current = controls(currentWindows)
                    sawNewControl = sawNewControl || current.any { it.node !in existing }
                    val paste = menu.freshPaste(existing, near(currentBounds, current), ::isPaste)
                    if (paste != null && paste == previous) {
                        if (!paste.refresh() || !paste.isVisibleToUser || !paste.isEnabled || !paste.isClickable || !isPaste(paste) || handedOver()) {
                            return@withClipboardText AsciiTextKeys.NOT_SENT
                        }
                        context.ensureActive()
                        // performAction=false 不能证明点击没落到菜单上;按不确定收尾,不补发别的输入。
                        if (!navigationAllowedFor(paste)) return@withClipboardText AsciiTextKeys.NOT_SENT
                        if (!paste.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return@withClipboardText AsciiTextKeys.UNCONFIRMED
                        Thread.sleep(PASTE_WAIT_MS)
                        return@withClipboardText AsciiTextKeys.DISPATCHED
                    }
                    previous = paste
                    Thread.sleep(POLL_MS)
                } while (SystemClock.uptimeMillis() < deadline)
                // 编辑器可能忽略第一次长按;只有没冒出菜单控件时才再按一次。
                if (sawNewControl) return@withClipboardText AsciiTextKeys.NOT_SENT
            }
            AsciiTextKeys.NOT_SENT
        }
        return when (pasted) {
            null -> ActionResult.Failed(PASTE_UNAVAILABLE, HINT_PASTE_BLOCKED)
            AsciiTextKeys.NOT_SENT -> null
            AsciiTextKeys.DISPATCHED -> ok(verification = Verification.UNKNOWN, hint = "Used the editor's Paste menu.")
            else -> ok(
                verification = Verification.UNKNOWN,
                hint = "The Paste menu click did not confirm delivery. Check the field before retrying.",
            )
        }
    }

    /** 和 [typeUnseen] 同样的前提;全选确认投递后才按删除,不确定时停止,不换路径重试。 */
    private suspend fun clearUnseen(atPoint: Boolean = false): ActionResult =
        try { clearUnseenInner(atPoint) } finally { clearCaptureCache() }

    private suspend fun clearUnseenInner(atPoint: Boolean = false): ActionResult {
        if (inputGate != null) {
            val focus = focusedInput()
            if (focus == null || !editAllowed(focus, TargetGuard.EditAction.SET_TEXT, "")) {
                return guardDenied("unseen clear")
            }
        }
        val keyboardUp = imeBox() != null
        // Without the helper's keys: select all and commit nothing through the accessibility input method (build 58).
        if (imeCommit(null, "") == AsciiTextKeys.DISPATCHED) return UnseenField.cleared(verified(proof = false) { true }, keyboardUp, atPoint)
        when (ctrlKey(KeyEvent.KEYCODE_A)) {
            AsciiTextKeys.NOT_SENT -> return ActionResult.Failed(
                INPUT_NOT_SENT, "The select-all key-down was not delivered; delete was not sent.",
            )
            AsciiTextKeys.UNCONFIRMED -> return ok(
                verification = Verification.UNKNOWN,
                hint = "Select-all may have been partially delivered; delete was not sent. Check the field before retrying.",
            )
        }
        if (!shell.injectKey(displayId, KeyEvent.KEYCODE_DEL)) return ok(
            verification = Verification.UNKNOWN,
            hint = "Delete did not confirm delivery. Check the field before trying to clear it again.",
        )
        return UnseenField.cleared(verified(proof = false) { true }, keyboardUp, atPoint)
    }

    private fun ctrlKey(keyCode: Int): Int =
        runCatching { shell.injectCtrlKey(displayId, keyCode) }.getOrDefault(AsciiTextKeys.UNCONFIRMED)

    /** 这块屏上弹着输入法(这时按返回,安卓先收起输入法)。 */
    fun keyboardUp(): Boolean = hasDisplay && imeBox() != null

    /** 这块屏上输入法窗口的范围(0–999 的 [l,t,r,b]);没弹输入法为 null。弹着时它上面的字不算屏上的字。 */
    private fun imeBox(): List<Int>? {
        val r = imeBounds() ?: return null
        return listOf(normalize(r.left, screenWidth), normalize(r.top, screenHeight), normalize(r.right, screenWidth), normalize(r.bottom, screenHeight))
    }

    private fun imeBounds(): Rect? {
        val w = windows().firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } ?: return null
        return Rect().also(w::getBoundsInScreen).takeUnless { it.isEmpty }
    }

    /**
     * 启动到虚拟屏;[cold] 时先结束进程,回到 App 的初始页面。用户正在主屏用这个 App 时不启动也不结束它,
     * 稍等后重试,仍不行就交给 Agent 去暂停或请用户接管。虚拟屏在这里第一次用到时才建。
     */
    override suspend fun openApp(packageName: String, cold: Boolean): ActionResult =
        try { open(packageName, null, cold) } finally { clearCaptureCache() }

    /**
     * 打开装在另一份用户 [userId] 里的那份(调用方先按 [appCopies] 核对过):内置助手启动前再按同一规则核一次那份用户能不能用,
     * 不能用为 copy_not_found;占用、冷启动都只看这一份。[userId] 就是 Mika 自己的用户时等于 [openApp]。
     */
    override suspend fun openAppCopy(packageName: String, userId: Int, cold: Boolean): ActionResult =
        try { open(packageName, userId.takeIf { it != myUser }, cold) } finally { clearCaptureCache() }

    /**
     * 等别的任务放开 [packageName](模型打开它时要了等):放开指别的屏上已经没有它、占用登记里也没有别的任务占着。
     * 只在并行任务时有意义,否则没有别的任务和它争。
     */
    override suspend fun awaitAppFree(packageName: String, userId: Int?, timeoutMs: Long): AppWait {
        if (!checkOtherTasks) return AppWait.Unsupported
        val user = userId?.takeIf { it != myUser }
        return awaitApp(packageName, user, timeoutMs) {
            withContext(Dispatchers.IO) { !onOtherDisplay(packageName, user) && appFree(packageName, user) }
        }
    }

    /** 这个包([user] 那份)此刻开在 Mika 的另一块屏上(别的任务手里)。 */
    private fun onOtherDisplay(packageName: String, user: Int?): Boolean {
        val other = runCatching { if (user == null) shell.displayOfPackage(packageName) else shell.displayOfPackageInUser(packageName, user) }.getOrDefault(-1)
        return other >= 0 && other != display.current?.displayId
    }

    /** [openApp] / [openAppCopy] 的共同部分;[user] 为空是本来那份。 */
    private suspend fun open(packageName: String, user: Int?, cold: Boolean): ActionResult = withContext(Dispatchers.IO) {
        // 同一个 App 不能同时在两块屏上:系统会把整个任务挪过来,等于从另一个任务手里抢走它。装了两份的,两份各算各的
        if (checkOtherTasks) {
            if (onOtherDisplay(packageName, user)) return@withContext IN_USE_BY_OTHER
            if (!(if (user == null) reserve(packageName) else reserveCopy(packageName, user))) return@withContext IN_USE_BY_OTHER
        }
        // 打开前最上面的窗口:之后冒出来的才可能是这次打开引起的选择框(上次没选、又打开一次时还是同一个选择框)
        val before = if (hasDisplay) topWindowPackage().takeIf { it != chooserPackage } else null
        var id = display.get().displayId
        // Build 64 (sessão do Muse): vigiar a tela do dono também na abertura. O Spotify deslogado abriu na janela do agente e
        // 0,9 s depois jogou o login na tela principal; sem vigia ninguém viu, e o Muse leu uma janela vazia seis vezes.
        val spillWatch = if (parkNeedsUser) armSpillWatch() else null
        // Build 67: o que estava em cima na tela do dono antes da abertura (para ver se o app fugiu para lá, ver [WindowEscape])
        // Review A item 7 / review B item 7: for another copy too (the way back compares package and user).
        val mainBefore = if (parkNeedsUser) mainTopTask() else -1
        // 画面新鲜度从这次启动开始算:之后的截图、认字只认这之后到的帧(见 FrameFreshness)
        val startedAt = System.nanoTime()
        beforeOpen(packageName, user)
        fun launch() = when {
            user != null -> shell.startAppInUser(id, packageName, user, cold)
            cold -> shell.restartApp(id, packageName)
            else -> shell.startApp(id, packageName)
        }
        var code = launch()
        // Refused BY the app's own screen (START_DISPLAY_REFUSED: the untrusted display will not host another app's
        // activity — the embedding/trust refusal, build 57 review M1): the fallback is the helper's trusted screen
        // (named in the diagnostics as display_mode=helper_owned), one more try there. A generic START_ERROR never
        // triggers the switch: it can be a transient or a failure on the helper's own screen, where switching would
        // only destroy the app's screen and its apps for nothing.
        // Build 68 (diagnosis of 06/12): a copy asked of the app's own route (the screen is not the helper's) gets the same
        // one retry, on the helper's trusted screen, when a helper is up; never "copy not found".
        if ((code == ShellService.START_DISPLAY_REFUSED || (user != null && code == ShellService.START_COPY_NEEDS_HELPER)) && launchRefused()) {
            // Build 94: a refused code can still arrive late on the agent window; relaunching then
            // would double-open. Only relaunch when the app is provably not already there.
            val alreadyThere = runCatching { shell.displayOfPackage(packageName) }.getOrDefault(-1) == id ||
                foregroundTaskPackage() == packageName
            if (alreadyThere) code = ShellService.START_OK else {
                display.check()
                id = display.get().displayId
                code = launch()
            }
        }
        if (code != ShellService.START_OK && code != ShellService.START_OK_COLD_IGNORED) notOpened(packageName, user)
        // Build 95: name this cut; hint text itself stays out of the log.
        Log.w(TAG, "hint_cut stage=android_screen code=$code note=${if (runCatching { shell.lastStartNote() }.getOrNull().isNullOrBlank()) 0 else 1}")
        when (code) {
            ShellService.START_OK, ShellService.START_OK_COLD_IGNORED -> Unit
            ShellService.START_IN_USE_ON_MAIN -> return@withContext ActionResult.Failed("launch_failed", "in_use_on_main: ${runCatching { shell.lastStartNote() }.getOrNull()?.take(1800)}")
            ShellService.START_IN_USE_BY_OTHER -> return@withContext ActionResult.Failed(IN_USE_BY_OTHER.reason, "in_use_by_other: ${runCatching { shell.lastStartNote() }.getOrNull()?.take(1800) ?: IN_USE_BY_OTHER.hint}")
            ShellService.START_NOT_FOUND -> return@withContext ActionResult.Failed("app_not_found", "app_not_found: ${runCatching { shell.lastStartNote() }.getOrNull()?.take(1800)}")
            ShellService.START_USER_NOT_ALLOWED -> return@withContext ActionResult.Failed(COPY_NOT_FOUND, "copy_not_found: ${runCatching { shell.lastStartNote() }.getOrNull()?.take(1800)}")
            ShellService.START_COPY_NEEDS_HELPER -> return@withContext ActionResult.Failed(COPY_NEEDS_HELPER, "copy_needs_helper: ${runCatching { shell.lastStartNote() }.getOrNull()?.take(1800)}")
            ShellService.START_USED_ON_MAIN -> return@withContext ActionResult.Failed("launch_failed", "used_on_main: ${runCatching { shell.lastStartNote() }.getOrNull()?.take(1800)}")
            ShellService.START_MAIN_TASK_STUCK -> return@withContext ActionResult.Failed(MAIN_TASK_STUCK, HINT_MAIN_TASK_STUCK)
            ShellService.START_COPY_NOT_ARRIVED -> return@withContext ActionResult.Failed(COPY_NOT_OPENED, HINT_COPY_NOT_ARRIVED)
            ShellService.START_DISPLAY_REFUSED -> return@withContext ActionResult.Failed("launch_failed", "display_refused: ${runCatching { shell.lastStartNote() }.getOrNull()?.take(1800)}")
            ShellService.START_ERROR -> return@withContext ActionResult.Failed("launch_failed", "start_error: ${runCatching { shell.lastStartNote() }.getOrNull()?.take(1800)}")
            else -> return@withContext ActionResult.Failed("launch_failed", "code=$code: ${runCatching { shell.lastStartNote() }.getOrNull()?.take(1800)}")
        }
        // 同一个 App 只是回到已有静态页时可能不会来新帧,旧帧仍就是当前画面;冷启动、另一份用户或换 App 必须等新帧。
        val needsNewFrame = cold || user != null || before != packageName
        val opened = awaitOpened(packageName, before, hint = if (code == ShellService.START_OK_COLD_IGNORED) HINT_COLD_IGNORED else null, user = user,
            launchedAt = if (needsNewFrame) startedAt else 0L)
        if (spillWatch == null) return@withContext opened
        // O que a abertura jogou na tela do dono: um login/verificação vira "precisa do dono" (guardado na janela do agente,
        // ver [parkPopup]), mesmo quando a abertura em si pareceu falhar (o app saiu da janela do agente junto).
        val spill = takeSpill(spillWatch)
        if (spill?.opened?.needsUser == true && !spill.opened.pulledBack) return@withContext ActionResult.Failed(APP_NEEDS_USER, hintLateSpill(spill.opened)) // build92
        // Build 67: o app abriu a tela seguinte sozinho e o sistema a levou para a tela do dono (WhatsApp, 05/12): vai para a
        // tela confiável do ajudante em vez de ficar na frente do dono.
        val ourTask = _target.value?.takeIf { it.packageName == packageName }?.taskId ?: -1
        when (val r = reclaimEscaped(packageName, user ?: AppCopyReader.myUser, ourTask, mainBefore, spill, spillWatch.since)) {
            Reclaim.Stayed -> opened
            Reclaim.Moved -> ok()
            is Reclaim.Lost -> r.result
        }
    }

    /**
     * 把文字分享给 [packageName]:和 [openApp] 一样第一次用时才建屏、用户正在主屏用它时不打开,打开后同样等它到前台、
     * 认系统问打开哪一个。这个 App 不收文字分享为 cannot_share。只打开分享页,发不发由模型在那一页上点。
     */
    override suspend fun shareText(packageName: String, text: String): ActionResult =
        try { shareTextInner(packageName, text) } finally { clearCaptureCache() }

    private suspend fun shareTextInner(packageName: String, text: String): ActionResult = withContext(Dispatchers.IO) {
        if (checkOtherTasks) {
            val other = runCatching { shell.displayOfPackage(packageName) }.getOrDefault(-1)
            if (other >= 0 && other != display.current?.displayId) return@withContext IN_USE_BY_OTHER
            if (!reserve(packageName)) return@withContext IN_USE_BY_OTHER
        }
        val before = if (hasDisplay) topWindowPackage().takeIf { it != chooserPackage } else null
        var id = display.get().displayId
        val startedAt = System.nanoTime()
        beforeOpen(packageName, null)
        // The app's own screen refused the share (embedding/trust, build 57 review C2): the same named fallback as
        // open() — one more try on the helper's trusted screen, the app's screen and its apps left standing.
        var code = runCatching { shell.startShare(id, packageName, text) }.getOrDefault(ShellService.START_ERROR)
        if (code == ShellService.START_DISPLAY_REFUSED && launchRefused()) {
            display.check()
            id = display.get().displayId
            code = runCatching { shell.startShare(id, packageName, text) }.getOrDefault(ShellService.START_ERROR)
        }
        if (code != ShellService.START_OK) notOpened(packageName, null)
        when (code) {
            ShellService.START_OK -> Unit
            ShellService.START_IN_USE_ON_MAIN -> return@withContext ActionResult.Failed("launch_failed", runCatching { shell.lastStartNote() }.getOrNull()?.take(300))
            ShellService.START_IN_USE_BY_OTHER -> return@withContext IN_USE_BY_OTHER
            ShellService.START_UNRESOLVED -> return@withContext ActionResult.Failed("cannot_share")
            else -> return@withContext ActionResult.Failed("launch_failed")
        }
        awaitOpened(packageName, before, hint = null, sharing = true, launchedAt = startedAt)
    }

    /**
     * 在 Mika 的屏上打开 Mika 的兼容性自检页([intent] 指明组件;只给兼容性自检用)。那一页只对 shell 这一级的调用方开放,
     * 交给内置助手以 shell 身份直接启动到这块屏(助手只认这一个组件);shell 启动不受后台启动页面的限制,Mika 在不在前台都一样。
     * 之后和 [openApp] 一样等它到 Mika 屏的最上面;第一次用时建屏。
     */
    suspend fun openOwnPage(intent: Intent): ActionResult =
        try { openOwnPageInner(intent) } finally { clearCaptureCache() }

    private suspend fun openOwnPageInner(intent: Intent): ActionResult = withContext(Dispatchers.IO) {
        val before = if (hasDisplay) topWindowPackage().takeIf { it != chooserPackage } else null
        val id = display.get().displayId
        val startedAt = System.nanoTime()
        when (runCatching { shell.startSystemAction(id, intent, null) }.getOrDefault(ShellService.START_ERROR)) {
            ShellService.START_OK -> Unit
            ShellService.START_INVALID_LINK -> return@withContext ActionResult.Failed("own_page_not_allowed")
            else -> return@withContext ActionResult.Failed("launch_failed")
        }
        awaitOpened(a11y.packageName, before, hint = null, launchedAt = if (before != a11y.packageName) startedAt else 0L)
    }

    /**
     * 启动发出之后:等 [packageName] 到 Mika 屏的最上面,或系统先问打开哪一个([before] 是启动前最上面的窗口所在的包)。
     * [sharing]:这次是分享(App 有几个收分享的页面时系统问用哪一个,选项里不一定有 App 名):最上面换成了系统包的窗口也算在问。
     */
    private suspend fun awaitOpened(
        packageName: String, before: String?, hint: String?, sharing: Boolean = false, user: Int? = null, launchedAt: Long = 0L,
    ): ActionResult {
        val beforeTree = treeHash()
        targetPackage = packageName
        chooserPackage = null
        requestedUser = user
        // 从等待窗口到顶起就保护所有返回路径(包括系统选择器),不是只有最后的成功路径才拦旧帧。
        // 同 App 静态页可以不另等新帧,但不能借此清掉上一次尚未由新帧解除的保护。
        if (launchedAt > 0) frameGuardSince = launchedAt
        // 只有确实还在原来的页面,失败后才能继续用原来的静态帧;已经切走或换页时仍须等新帧。
        fun clearGuardIfUnchanged() {
            val now = foregroundTaskPackage() ?: ScreenReader.topPackage(windows())
            if (now == before && treeHash() == beforeTree) frameGuardSince = null
        }
        // 打开了:Mika 屏上最上面的任务是它(问不到任务时退回看无障碍读到的最上面的窗口);指定了哪一份时还得是那份用户的任务
        fun launched(): Boolean = (foregroundTaskPackage()?.let { it == packageName } ?: (ScreenReader.topPackage(windows()) == packageName)) &&
            (user == null || userOf(runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)).let { it < 0 || it == user })
        fun picker(): String? = if (sharing) systemPickerOf(packageName, before) else null
        val deadline = SystemClock.uptimeMillis() + LAUNCH_WAIT_MS
        // 系统先问打开哪一个时 App 不会自己到前台:看到选择框就不再干等
        while (!launched() && chooserOf(packageName, before) == null && picker() == null && SystemClock.uptimeMillis() < deadline) delay(POLL_MS)
        waitStable(SETTLE_CAP_MS)
        val onTop = launched()
        val task = if (onTop) shell.topTaskId(displayId) else -1
        _target.value = TargetApp(packageName, task, if (task >= 0) userOf(task) else user ?: -1)
        if (!onTop && user != null) {
            // Another copy was asked for and the system asks which one: closed and named, never tapped (see resolveCopyChooser)
            if (chooserTargets(packageName, before) != null) return resolveCopyChooser(packageName, user, before, hint)
                .also { if (it is ActionResult.Failed) clearGuardIfUnchanged() }
            // 直接开出来的是这个 App 的别的那份:照实失败,不当成要的那份
            if (foregroundTaskPackage() == packageName) return copyNotOpened(user, userOf(runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)))
                .also { clearGuardIfUnchanged() }
        }
        // 系统在问打开哪一个(App 装了两份等):算打开了,等模型选;选完 App 到了前台,之后的动作照常认它是目标。
        // App 已在最上面时盖着的系统窗口(权限框)不算
        if (!onTop) chooserOf(packageName, before)?.let { first ->
            // 第一次碰到时才去问装了几份,好标出哪个是另一份
            if (profiles == null) otherProfiles()
            val choice = chooserOf(packageName, before) ?: first
            chooserPackage = choice.packageName
            return ok().copy(chooser = choice, appSwitched = null, switchedByTarget = false)
        }
        // 分享时系统问用这个 App 的哪个分享页:同样算打开了,等模型选
        if (!onTop) picker()?.let { pkg ->
            chooserPackage = pkg
            return ok(hint = HINT_SHARE_PICKER).copy(appSwitched = null, switchedByTarget = false)
        }
        // 没打开就照实说,并说清此刻最上面的是什么,不报成功
        if (!onTop) {
            clearGuardIfUnchanged()
            val now = foregroundTaskPackage() ?: ScreenReader.topPackage(windows())
            // 要的是另一份,最上面却是这个 App 的别的那份
            val copy = if (user != null && now == packageName) " (a different copy of the app)" else ""
            // Build 96: carry the shell's last start note (with its build95_trace) in the hint;
            // only this package's note, truncated, and reading it must never break the failure path.
            val startNote = runCatching { shell.lastStartNote() }.getOrNull()
                ?.takeIf { it.startsWith("$packageName ") }?.take(1400)
            return ActionResult.Failed("app_not_in_front", hint = "app_not_in_front: " + (now?.let { "In the foreground now: $it$copy." } ?: "Nothing came to the foreground.") +
                com.wangzan101.mika.cap.phone.shell.BackgroundLaunchTrace.suffix() +
                (startNote?.let { "; lastStartNote=$it" } ?: ""))
        }
        // 树稳定只是窗口到了顶,画面可能还没合成:等这次启动之后的第一帧;等不到就持续拦住旧帧,
        // 不把上一屏留在缓冲里的残影当这次打开的画面交给模型(issue #253)
        if (launchedAt > 0) awaitFrameAfter(launchedAt)
        // 打开了,但另一个包的窗口盖在上面(权限弹窗、账号选择器):照实说是谁,仍算打开了
        val cover = ScreenReader.topPackage(windows())?.takeIf { it != packageName }
        return ok(hint = hint).let { if (cover != null) it.copy(coveredBy = cover, appSwitched = null, switchedByTarget = false) else it }
    }

    /**
     * The copy in [user] was asked for and the app came up, or the system asked which copy to open. Looks for a while: the
     * requested copy on top of the agent's window is an opening; a chooser is closed (Back) and named, never tapped (build
     * 68, pre-mortem item 4 and review B item 6); anything else is copy_not_opened, naming the copy that did open.
     */
    private suspend fun resolveCopyChooser(packageName: String, user: Int, before: String?, hint: String?): ActionResult {
        fun topTask() = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
        suspend fun opened(): ActionResult? {
            if (foregroundTaskPackage() != packageName) return null
            val task = topTask()
            if (userOf(task) != user) return null
            _target.value = TargetApp(packageName, task, user)
            return ok(hint = hint)
        }
        // Build 68 (pre-mortem item 4): never pick in the system's "open with which" blind. The option for the owner's copy
        // reuses the owner's task (task affinity) and pulls it into the agent's window, where it would die with that screen.
        // The helper now opens a copy by the direct call, then the launcher's way, and counts only a task of the copy, so
        // a chooser left here is closed and named instead of tapped.
        // Review B, item 6: the chooser can show up late on a slow system, so look for a while before deciding; the old loop
        // that tapped its options one by one is gone. A chooser the system put on the owner's screen is closed by the helper
        // (see ShellService.startCopy), which never taps it either.
        val until = SystemClock.uptimeMillis() + LAUNCH_WAIT_MS
        while (true) {
            opened()?.let { return it }
            if (chooserTargets(packageName, before) != null) {
                runCatching { shell.injectKey(displayId, KeyEvent.KEYCODE_BACK) }
                waitStable(SETTLE_CAP_MS)
                Log.i(TAG, "copy chooser shown for $packageName user $user: closed, not tapped")
                return ActionResult.Failed(COPY_CHOOSER_SHOWN, "The system asked which copy to open; nothing was picked. Requested: the copy in user $user.")
            }
            if (SystemClock.uptimeMillis() >= until) break
            delay(POLL_MS)
        }
        return copyNotOpened(user, userOf(topTask()).takeIf { foregroundTaskPackage() == packageName })
    }

    /** 要的那份 [user] 没打开;[shown] 是开出来的那份所属的用户(没开出来或读不到为 null / 负数)。 */
    private fun copyNotOpened(user: Int, shown: Int?): ActionResult.Failed {
        val what = when {
            shown == null || shown < 0 -> "Nothing from the app came to the front."
            shown == myUser -> "The main app opened instead (user $shown)."
            else -> "The copy in user $shown opened instead."
        }
        return ActionResult.Failed(COPY_NOT_OPENED, "$what Requested: the copy in user $user.")
    }

    /** 系统在 Mika 屏上问打开哪一个时,那几个选项的中心点(屏上像素,先后同选项);不是在问为 null。认法同 [chooserOf]。 */
    private fun chooserTargets(packageName: String, before: String?): List<Pair<Int, Int>>? {
        val w = ScreenReader.contentWindows(windows()).firstOrNull { it.root != null } ?: return null
        val pkg = w.root?.packageName?.toString() ?: return null
        if (pkg == packageName || pkg == before || !isSystemPackage(pkg)) return null
        val label = appLabel(packageName) ?: return null
        val entries = ScreenReader.read(listOf(w), screenWidth, screenHeight).entries
        val picked = LaunchChooser.optionIndices(label, entries.map { it.element }) ?: return null
        return picked.map { i -> android.graphics.Rect().also(entries[i].node::getBoundsInScreen).let { it.centerX() to it.centerY() } }
    }

    /**
     * 打开链接或设置页。和 [openApp] 一样第一次用时才建屏;用户在主屏用着那个 App 时不打开。
     * 设置页预期落在系统设置所在的包,指定了 App 的落在那个 App;落到别处(系统选择器、跳转页)照样成功,带提示。
     */
    override suspend fun openLink(action: String?, uri: String?, packageName: String?): ActionResult =
        try { openLinkInner(action, uri, packageName) } finally { clearCaptureCache() }

    private suspend fun openLinkInner(action: String?, uri: String?, packageName: String?): ActionResult = withContext(Dispatchers.IO) {
        // 指定了 App 的由应用访问边界看过;没指定的,名单非空时在这里挑一个没被禁用的接手
        val pinned = packageName ?: allowedLinkHandler(action, uri)
        var id = display.get().displayId
        val expected = pinned ?: settingsPackage.takeIf { action != null }
        if (checkOtherTasks && expected != null && !reserve(expected)) return@withContext IN_USE_BY_OTHER
        val before = ScreenReader.topPackage(windows())
        val beforeTree = treeHash()
        val startedAt = System.nanoTime()
        // 事先知道由谁打开的(指定了 App、设置页、只有一个 App 接的链接):启动前先静上
        val early = expected ?: linkHandler(action, uri)
        early?.let { beforeOpen(it, null) }
        // The app's own screen refused the link (embedding/trust, build 57 review C2): the same named fallback as
        // open() — one more try on the helper's trusted screen, the app's screen and its apps left standing.
        var code = shell.startView(id, action, uri, pinned)
        if (code == ShellService.START_DISPLAY_REFUSED && launchRefused()) {
            display.check()
            id = display.get().displayId
            code = shell.startView(id, action, uri, pinned)
        }
        if (code != ShellService.START_OK) early?.let { notOpened(it, null) }
        when (code) {
            ShellService.START_OK -> Unit
            ShellService.START_IN_USE_ON_MAIN -> return@withContext ActionResult.Failed("launch_failed", runCatching { shell.lastStartNote() }.getOrNull()?.take(300))
            ShellService.START_IN_USE_BY_OTHER -> return@withContext IN_USE_BY_OTHER
            ShellService.START_UNRESOLVED -> return@withContext ActionResult.Failed("link_unresolved")
            ShellService.START_INVALID_LINK -> return@withContext ActionResult.Failed("invalid_link")
            else -> return@withContext ActionResult.Failed("launch_failed")
        }
        // 链接可能落到另一个 App、系统选择器或同 App 的新页面,同样不能把启动前的帧交出去。
        frameGuardSince = startedAt
        fun landed(): Boolean {
            val top = ScreenReader.topPackage(windows())
            return if (expected != null) top == expected else top != null && (top != before || treeHash() != beforeTree)
        }
        val deadline = SystemClock.uptimeMillis() + LAUNCH_WAIT_MS
        while (!landed() && SystemClock.uptimeMillis() < deadline) delay(POLL_MS)
        waitStable(SETTLE_CAP_MS)
        val top = ScreenReader.topPackage(windows())
        val changed = top != before || treeHash() != beforeTree
        if (changed) awaitFrameAfter(startedAt) else frameGuardSince = null
        // 只认真正打开链接的 App:落在系统选择器或别处时不把它当成目标
        val opened = top?.takeIf { if (expected != null) it == expected else it !in systemPickers }
        if (opened != null) {
            // 事先不知道由谁打开的链接,落地后再占;占不到也不撤回(外壳那边已查过别的屏)
            if (checkOtherTasks) reserve(opened)
            targetPackage = opened
            requestedUser = null
            val task = shell.topTaskId(displayId)
            _target.value = TargetApp(opened, task, userOf(task))
        }
        ok(hint = if (expected != null && top != expected) hintLinkElsewhere(top, expected) else null)
    }

    /**
     * 禁用名单非空、链接没指定 App 时由谁打开:系统默认的那个没被禁用就用它,不然用第一个没被禁用的;能接的全被禁用就拒绝。
     * 名单为空、或没有 App 能接时为 null(照常交给系统,不多查一次)。
     */
    private fun allowedLinkHandler(action: String?, uri: String?): String? {
        val access = appAccess.current()
        if (access.blocked.isEmpty()) return null
        val intent = Intent(action ?: Intent.ACTION_VIEW).apply {
            uri?.let { data = android.net.Uri.parse(it) }
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val pm = a11y.packageManager
        val candidates = runCatching { pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY).map { it.activityInfo.packageName }.distinct() }
            .getOrDefault(emptyList())
        if (candidates.isEmpty()) return null
        val allowed = candidates.filter { access.denial(it) == null }
        if (allowed.isEmpty()) access.denial(candidates.first())?.let { throw it }
        val default = runCatching { pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName }.getOrNull()
        return default?.takeIf { it in allowed } ?: allowed.first()
    }

    /** 没指定 App 的链接由谁打开:系统直接定下的那一个;要问用户选(落在系统选择器)或读不到为 null。 */
    private fun linkHandler(action: String?, uri: String?): String? = runCatching {
        if (action != null || uri == null) return null
        val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri)).addCategory(Intent.CATEGORY_BROWSABLE)
        a11y.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
    }.getOrNull()?.takeIf { it !in systemPickers }

    private fun hintLinkElsewhere(top: String?, expected: String) =
        "The link opened, but the screen shows ${top ?: "no app yet"} instead of $expected: a system chooser or a redirect page may have taken it. Observe before acting."

    /**
     * 有任务被挪回这块屏后,等它的窗口出现在无障碍窗口列表里再让 Agent 读屏;
     * 否则紧接着的 observe 可能读到一块空屏。等不到也返回,由 Agent 自己读屏判断。
     */
    suspend fun awaitContent(): Boolean = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext false
        val deadline = SystemClock.uptimeMillis() + LAUNCH_WAIT_MS
        while (ScreenReader.topPackage(windows()) == null && SystemClock.uptimeMillis() < deadline) delay(POLL_MS)
        waitStable(SETTLE_CAP_MS)
        ScreenReader.topPackage(windows()) != null
    }

    override suspend fun listApps(): List<Pair<String, String>> = withContext(Dispatchers.IO) { launchableApps(a11y.packageManager, a11y.packageName) }

    // ---------- 系统动作 ----------

    /**
     * 经安卓标准 intent 做系统动作(见 [SystemIntents])。先在 Mika 这边查谁接(能力检测,不用建屏):没有就 not_supported;
     * 有几个时按 [SystemIntents.choose] 直接指定一个。再交给内置助手启动到 Mika 的屏(第一次用时建屏),动作前后照常盯着主屏。
     * 闹钟、计时器本该悄悄设好:之后读系统的下一个闹钟核对;App 却开了界面时照实报。闹钟列表、新日程要等那个 App 到最上面。
     */
    override suspend fun systemAction(action: SystemAction): SystemActionResult =
        try { systemActionInner(action) } finally { clearCaptureCache() }

    private suspend fun systemActionInner(action: SystemAction): SystemActionResult = withContext(Dispatchers.IO) {
        val intent = SystemIntents.toIntent(SystemIntents.spec(action))
        val pm = a11y.packageManager
        val handlers = runCatching {
            pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY).map {
                SystemIntents.Handler(it.activityInfo.packageName, it.activityInfo.name, (it.activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
            }
        }.getOrDefault(emptyList())
        val default = runCatching { pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName }.getOrNull()
        // 由谁接只有这里知道:跳过被禁用的;能接的全被禁用就拒绝
        val access = appAccess.current()
        val allowedHandlers = if (access.blocked.isEmpty()) handlers else handlers.filter { access.denial(it.packageName) == null }
        if (handlers.isNotEmpty() && allowedHandlers.isEmpty()) access.denial(handlers.first().packageName)?.let { throw it }
        val handler = SystemIntents.choose(allowedHandlers, default)
            ?: return@withContext SystemActionResult(ActionResult.Failed(SystemActionResult.NOT_SUPPORTED))
        val pkg = handler.packageName
        intent.component = android.content.ComponentName(pkg, handler.className)
        if (checkOtherTasks && !action.silent && !reserve(pkg)) return@withContext SystemActionResult(IN_USE_BY_OTHER, pkg)
        val alarms = a11y.getSystemService(AlarmManager::class.java)
        val alarmBefore = runCatching { alarms?.nextAlarmClock?.triggerTime }
        val id = display.get().displayId
        val topBefore = ScreenReader.topPackage(windows())
        val beforeTree = treeHash()
        val startedAt = System.nanoTime()
        val w = armSpillWatch()
        // 接手的页面要求的权限(设闹钟)shell 可能没有:备一个以 Mika 身份启动的
        val asMika = PendingIntent.getActivity(a11y, SYSTEM_ACTION_REQUEST, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // 悄悄设好的(闹钟、计时器)不开界面,不去静它:时钟到点要响
        if (!action.silent) beforeOpen(pkg, null)
        val code = runCatching { shell.startSystemAction(id, intent, asMika) }.getOrDefault(ShellService.START_ERROR)
        if (code != ShellService.START_OK && !action.silent) notOpened(pkg, null)
        when (code) {
            ShellService.START_OK -> Unit
            ShellService.START_IN_USE_ON_MAIN -> return@withContext SystemActionResult(ActionResult.Failed("launch_failed"), pkg)
            ShellService.START_IN_USE_BY_OTHER -> return@withContext SystemActionResult(IN_USE_BY_OTHER, pkg)
            ShellService.START_UNRESOLVED -> return@withContext SystemActionResult(ActionResult.Failed(SystemActionResult.NOT_SUPPORTED))
            else -> return@withContext SystemActionResult(ActionResult.Failed("launch_failed"), pkg)
        }
        if (!action.silent) frameGuardSince = startedAt
        fun top() = ScreenReader.topPackage(windows())
        var alarmAfter = alarmBefore.getOrNull()
        if (action is SystemAction.SetAlarm && alarmBefore.isSuccess) {
            // 时钟 App 多半在后台写好再登记:等系统的下一个闹钟变了,最多等一会儿
            val deadline = SystemClock.uptimeMillis() + ALARM_WAIT_MS
            while (SystemClock.uptimeMillis() < deadline) {
                alarmAfter = runCatching { alarms?.nextAlarmClock?.triggerTime }.getOrNull()
                if (alarmAfter != alarmBefore.getOrNull()) break
                delay(ALARM_POLL_MS)
            }
        } else if (!action.silent) {
            val deadline = SystemClock.uptimeMillis() + LAUNCH_WAIT_MS
            while (top() != pkg && SystemClock.uptimeMillis() < deadline) delay(POLL_MS)
        }
        waitStable(SETTLE_CAP_MS)
        val landed = top() == pkg
        // 本该悄悄设好的,屏上却多了那个 App 的界面
        val showing = action.silent && landed && topBefore != pkg
        if (!action.silent || showing) {
            val changed = top() != topBefore || treeHash() != beforeTree
            if (changed) awaitFrameAfter(startedAt) else frameGuardSince = null
        }
        if (landed && (!action.silent || showing)) {
            targetPackage = pkg
            requestedUser = null
            val task = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
            _target.value = TargetApp(pkg, task, userOf(task))
        }
        val hint = if (!action.silent && !landed) hintNotInFront(top(), pkg) else null
        SystemActionResult(
            ok(hint = hint, spill = takeSpill(w)), handledBy = pkg,
            nextAlarmBefore = alarmBefore.getOrNull(), nextAlarmAfter = alarmAfter, alarmReadable = alarmBefore.isSuccess, showing = showing,
        )
    }

    override suspend fun bulkCalendarInsert(events: List<SystemAction.AddCalendarEvent>): SystemActionResult =
        withContext(Dispatchers.IO) { CalendarBulkWriter.insert(a11y, events) }

    private fun hintNotInFront(top: String?, expected: String) =
        "$expected took the action, but the screen shows ${top ?: "no app yet"}. Observe before acting."

    // ---------- 滚轮 ----------

    override suspend fun setWheel(ref: String, snapshotId: String, value: String): WheelOutcome = withContext(Dispatchers.IO) {
        if (!hasDisplay) return@withContext WheelOutcome(false, null, null, 0, "none", error = "no_app_open")
        val (node, _) = resolve(ref, snapshotId) ?: return@withContext WheelOutcome(false, null, null, 0, "none", error = "ref_expired")
        val driver = WheelDriver(
            screenWidth, screenHeight,
            quiet = { q, cap -> withEventClock { it.awaitQuiet(q, cap) } },
            // 慢拖:按节奏走时末尾减速到停、松手不甩,免得转过头;慢拖拖不动时换成快快划一下
            drag = { points, slow -> drag(points, if (slow) WHEEL_DRAG_MS else WHEEL_SWIPE_MS, bow = false) },
            ocr = { readVisibleText() },
            imeShown = { imeBox() != null },
            back = { runCatching { shell.injectKey(displayId, KeyEvent.KEYCODE_BACK) }.getOrDefault(false) },
        )
        driver.set(node, value)
    }

    // ---------- 打开哪一个 ----------

    /** 最上面一个读得到的窗口(不论类型:系统的选择框有的是应用窗口,有的是系统窗口)所在的包。 */
    private fun topWindowPackage(): String? =
        ScreenReader.contentWindows(windows()).firstNotNullOfOrNull { it.root?.packageName?.toString() }

    /**
     * 打开 [packageName] 后系统在问打开哪一个:最上面换成了别的系统包的窗口([before] 是打开前最上面的),窗口里的选项提到这个 App 的名字。
     * 不是为 null。只认系统包:别的 App 的窗口提到这个名字不算。
     */
    private fun chooserOf(packageName: String, before: String?): LaunchChoice? {
        val w = ScreenReader.contentWindows(windows()).firstOrNull { it.root != null } ?: return null
        val pkg = w.root?.packageName?.toString() ?: return null
        if (pkg == packageName || pkg == before || !isSystemPackage(pkg)) return null
        val label = appLabel(packageName) ?: return null
        val elements = ScreenReader.read(listOf(w), screenWidth, screenHeight).entries.map { it.element }
        val options = LaunchChooser.options(label, elements, profiles?.get(packageName).orEmpty()) ?: return null
        return LaunchChoice(pkg, options)
    }

    /** 最上面一个读得到的窗口换成了系统包的(不是 [packageName]、也不是启动前的 [before]):那个包;不是为 null。 */
    private fun systemPickerOf(packageName: String, before: String?): String? {
        val pkg = topWindowPackage() ?: return null
        return pkg.takeIf { it != packageName && it != before && isSystemPackage(it) }
    }

    private val systemPackages = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** 系统自带的包;Mika 自己看不到的包(安卓 11 起的包可见性)问内置助手。 */
    private fun isSystemPackage(pkg: String): Boolean = pkg in systemPickers || systemPackages.getOrPut(pkg) {
        val flags = runCatching { a11y.packageManager.getApplicationInfo(pkg, 0).flags }.getOrNull()
        if (flags != null) flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        else runCatching { shell.isSystemPackage(pkg) }.getOrDefault(false)
    }

    private fun appLabel(pkg: String): String? = runCatching {
        val pm = a11y.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /** 也装在别的用户里的 App(包名 → 那几份用户的名字);第一次问内置助手,之后用这份。问不到时不记,下次再问。 */
    @Volatile private var profiles: Map<String, List<String>>? = null

    override suspend fun otherProfiles(): Map<String, List<String>> = withContext(Dispatchers.IO) {
        profiles ?: readProfiles()?.also { profiles = it }.orEmpty()
    }

    private fun readProfiles(): Map<String, List<String>>? {
        val me = myUser
        val users = AppProfiles.parseUsers(runCatching { shell.listUsers() }.getOrNull() ?: return null).filter { it.id != me && it.running }
        return AppProfiles.alsoIn(users.associateWith { u ->
            AppProfiles.parsePackages(runCatching { shell.listPackages(u.id) }.getOrNull() ?: return null)
        })
    }

    /** 能打开的另一份 App(规则见 [AppCopies],内置助手判哪几份用户能用);每次现问,问不到为空。 */
    override suspend fun appCopies(): List<AppCopy> = withContext(Dispatchers.IO) {
        runCatching { AppCopyReader.read(shell, listApps()) }.getOrNull().orEmpty()
            .also { copies -> copiedPackages = copiedPackages + copies.map { it.packageName } }
    }

    /**
     * Build 68 (review A, item 1): the same reading for the link's routing, but null when it cannot be read (no helper
     * answer, users or packages not listed), never an empty list that would read as "this app has no copy".
     */
    suspend fun appCopiesOrNull(): List<AppCopy>? = withContext(Dispatchers.IO) {
        runCatching { AppCopyReader.read(shell, listApps()) }.getOrNull()
            ?.also { copies -> copiedPackages = copiedPackages + copies.map { it.packageName } }
    }

    /** Packages listed with another copy so far in this session (the link remembers them, review B item 8). */
    val copiedSoFar: Set<String> get() = copiedPackages

    /** Review B, item 5: the agent's window died with its helper; the app on it is gone, so it is no longer the target. */
    fun forgetTarget() {
        _target.value = null
    }

    /** 列出过另一份的包:换没换成另一份([switchedTo])只对它们问。 */
    @Volatile private var copiedPackages: Set<String> = emptySet()

    /** 任务所属的用户;任务不存在或问不到为 -1。 */
    private fun userOf(task: Int): Int = if (task < 0) -1 else runCatching { shell.userOfTask(task) }.getOrDefault(-1)

    // ---------- 核实 ----------

    /**
     * 执行动作,等界面安静后比对前后指纹;再看前台有没有被切走。动作前后盯着主屏:动作让 App 开到了用户主屏上就挪回来,
     * 结果里报 opened(见 [takeSpill])。上一个动作过了一会儿才开到主屏上的,这一个动作不做,先说屏幕变了。
     */
    private suspend fun verified(relocatedTo: String? = null, proof: Boolean = true, action: suspend () -> Boolean): ActionResult {
        lateSpill()?.let { return ActionResult.Failed("opened_elsewhere", hintLateSpill(it.opened)) }
        // Build 80: UMA prova independente no ponto de escrita. O "antes" é sempre um hash
        // FRESCO (uma andada só de hash, sem montar elementos — não volta às ~8 capturas), e se
        // há carimbo deste passo (mesma tela, dentro do TTL) ele tem que bater com o fresco:
        // divergiu, a tela que baseou o passo (coordenada sem bind incluída) não é mais esta —
        // limpa e devolve stale_snapshot SEM gesticular, pro retry do host/macro reler, em vez
        // de tocar na tela errada e falhar action_failed/executor_error. Sem carimbo (sem
        // observação prévia, TTL vencido, tarefa autônoma) não há base a provar: segue como
        // antes, com o "antes" fresco servindo à prova de mudança.
        if (fastDirect) ensureEventWatcher(displayId)
        // [proof]=false é o verified{true} PÓS-escrita (limpar campo): a tela já mudou pela
        // própria escrita, provar contra o carimbo pré-escrita daria stale falso e o retry
        // repetiria a escrita. A prova é só pra gesto que ainda vai acontecer.
        val proofStamp = if (fastDirect && proof) captureCache.proofStamp(displayId, SystemClock.uptimeMillis()) else null
        val beforeTree = treeHash()
        if (CaptureCache.writeVerdict(proofStamp, beforeTree) == CaptureCache.WriteVerdict.Stale) {
            clearCaptureCache()
            return ActionResult.Failed("stale_snapshot")
        }
        lastActionRoute = null
        val beforeFrame = frameSignature()
        // Build 67: o app em que o agente trabalha, e o que estava em cima na tela do dono, antes do passo ([WindowEscape])
        val escapeFrom = if (parkNeedsUser) _target.value?.takeIf { it.packageName == foregroundTaskPackage() } else null
        val mainBefore = if (escapeFrom != null) mainTopTask() else -1
        val w = armSpillWatch()
        val stepStart = SystemClock.uptimeMillis()
        var actionMs = -1L
        val changed = withEventClock { clock ->
            clock.mark()
            // Build 80: QUALQUER ação executada limpa o cache — mudou ou não, falhou ou não,
            // lançou ou não. Antes só `changed` limpava: toque que "não mudou" (ou falhou no
            // meio, com efeito parcial calado) deixava a captura pré-toque servindo o passo
            // seguinte como se fosse a tela atual.
            val acted = try { action() } finally { clearCaptureCache() }
            actionMs = SystemClock.uptimeMillis() - stepStart
            if (acted) awaitChange(clock, beforeTree, beforeFrame) else null
        } ?: return ActionResult.Failed(
            // Build 80: a falha nomeia a última rota tentada (action_failed_gesture etc.).
            lastActionRoute?.let { "action_failed_$it" } ?: "action_failed",
        )
        // Build 78/79: tempos do passo no log (ação + espera da prova + capturas/hits/hash do
        // passo), sem conteúdo de tela. Contadores drenados aqui: cada linha é um passo.
        if (fastDirect) runCatching {
            stepTiming(
                "step: action_ms=$actionMs wait_ms=${lastWaitMs} early=$lastWaitEarly changed=$changed " +
                    "captures=${captureCount.getAndSet(0)} capture_ms=${captureMsTotal.getAndSet(0)} " +
                    "cache_hits=${cacheHitCount.getAndSet(0)} hash_walks=${hashWalkCount.getAndSet(0)} " +
                    "hash_ms=${hashMsTotal.getAndSet(0)} total_ms=${SystemClock.uptimeMillis() - stepStart}"
            )
        }
        // 从挪回来的任务里又打开了一个的,一并算进来
        val profile = adoptFromAdopted(w)
        val spill = takeSpill(w)
        if (escapeFrom != null && w != null) {
            when (val r = reclaimEscaped(escapeFrom.packageName, escapeFrom.userId.takeIf { it >= 0 } ?: AppCopyReader.myUser, escapeFrom.taskId, mainBefore, spill, w.since)) {
                Reclaim.Stayed -> Unit
                Reclaim.Moved -> return ok(changed = true, relocatedTo = relocatedTo, inProfile = profile)
                is Reclaim.Lost -> return r.result
            }
        }
        return ok(changed = changed || spill?.opened?.pulledBack == true, relocatedTo = relocatedTo, spill = spill, inProfile = profile)
    }

    // ---------- Build 67: o app fugiu da janela do agente para a tela do dono ----------

    private sealed interface Reclaim {
        /** Nada fugiu. */
        data object Stayed : Reclaim
        /** Fugiu e está de novo com o agente, agora na tela confiável do ajudante. */
        data object Moved : Reclaim
        /** Fugiu e não deu para trazer de volta (sem ajudante, ou já tinha fugido uma vez): o resultado diz isso ao Muse. */
        class Lost(val result: ActionResult) : Reclaim
    }

    /** Apps já levados uma vez para a tela confiável depois de fugir: uma segunda fuga só é avisada (nada de laço). */
    private val escapeRecovered: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** A tarefa em cima na tela do dono; -1 sem saber. */
    private fun mainTopTask(): Int = runCatching { shell.topTaskId(Display.DEFAULT_DISPLAY) }.getOrDefault(-1)

    /**
     * Depois de uma abertura ou de um passo em [pkg] (tarefa [ourTask] na janela do agente; [mainBefore] estava em cima na
     * tela do dono antes; [since] quando o passo começou): se [pkg] fugiu para a tela do dono ([WindowEscape]), pede a tela
     * confiável do ajudante ([appLeftScreen]), refaz a janela do agente nela e leva para lá a mesma tarefa, sem reabrir o
     * app: da tela do dono, ou da janela antiga quando a vigia já a tinha puxado para lá. Sem ajudante, ou numa segunda fuga
     * do mesmo app, o app fica onde está e o Muse ouve
     * `app_left_agent_window` em vez de continuar trabalhando numa janela vazia.
     */
    private suspend fun reclaimEscaped(pkg: String, user: Int, ourTask: Int, mainBefore: Int, spill: Spill?, since: Long): Reclaim {
        if (!hasDisplay) return Reclaim.Stayed
        // Build 68 (pre-mortem item 2): only this copy of the app counts. The same package in another user on the owner's
        // screen (the owner's own WhatsApp while the agent works in the dual-apps copy) is not an escape and is never moved.
        // An unknown user (-1) is not proof either way: nothing is moved then.
        if (user < 0) return Reclaim.Stayed
        val mainTask = mainTopTask()
        val mainTop = if (mainTask >= 0 && userOf(mainTask) == user) runCatching { shell.packageOfTask(mainTask) }.getOrNull() else null
        val verdict = WindowEscape.decide(
            pkg = pkg, ourTask = ourTask, mainBefore = mainBefore,
            agentTop = foregroundTaskPackage(), mainTask = mainTask, mainTop = mainTop,
            pulledBackNew = spill?.opened?.let { it.pulledBack && it.packageName == pkg } == true,
            ownerTapped = userTaps.any { it.at >= since },
        )
        if (verdict == WindowEscape.Stayed) return Reclaim.Stayed
        val left = verdict as? WindowEscape.Left
        Log.i(TAG, "$pkg left the agent's window: $verdict")
        // Review B, item 9: the one recovery per app (and copy) is spent only when the switch to the helper's screen happened;
        // an escape with no helper up does not burn it.
        val key = "$pkg@$user"
        if (key in escapeRecovered || !appLeftScreen()) {
            // Puxado de volta para a janela antiga: está com o agente, só não é confiável; segue como está.
            if (left == null) return Reclaim.Stayed
            runCatching { escapeNote("screen: $pkg left_agent_window recovered=false") }
            return Reclaim.Lost(ActionResult.Failed(APP_LEFT_AGENT_WINDOW, HINT_APP_LEFT_AGENT_WINDOW))
        }
        escapeRecovered.add(key)
        // A tarefa a levar: a que está na tela do dono, ou a que a vigia já puxou para a janela não confiável.
        val task = left?.taskId ?: runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
        // A janela não confiável sai (a sessão a estaciona, ver AndroidDirectPhoneHost.create) e a próxima é a tela
        // confiável do ajudante; a mesma tarefa vai para lá, sem reabrir o app.
        display.check()
        val id = display.get().displayId
        val startedAt = System.nanoTime()
        frameGuardSince = startedAt
        val sent = task >= 0 && runCatching { shell.moveTask(task, id) }.getOrDefault(false)
        val deadline = SystemClock.uptimeMillis() + LAUNCH_WAIT_MS
        while (sent && foregroundTaskPackage() != pkg && SystemClock.uptimeMillis() < deadline) delay(POLL_MS)
        waitStable(SETTLE_CAP_MS)
        if (!sent || foregroundTaskPackage() != pkg) {
            runCatching { escapeNote("screen: $pkg left_agent_window recovered=false moved=$sent") }
            return Reclaim.Lost(ActionResult.Failed(APP_LEFT_AGENT_WINDOW, HINT_APP_LEFT_AGENT_WINDOW))
        }
        adopted += task
        _target.value = TargetApp(pkg, task, userOf(task))
        awaitFrameAfter(startedAt)
        runCatching { escapeNote("screen: $pkg left_agent_window recovered=true from=${if (left != null) "main" else "app_window"}") }
        return Reclaim.Moved
    }

    // ---------- 开到用户主屏上的 ----------

    /** 一次动作的盯梢:[since] 开始的时刻,[topBefore] 那时主屏最上面的任务,[agentTopBefore] 那时 Mika 屏上最上面的任务。 */
    private class Watch(val since: Long, val topBefore: Int, val agentTopBefore: Int)

    /** 挪回来的 App 和(系统问打开哪一个时)认出的选项。 */
    private class Spill(val opened: OpenedElsewhere, val chooser: LaunchChoice?)

    /** 最近一次动作的盯梢;过了 [SPILL_WINDOW_MS] 清掉。 */
    @Volatile private var watch: Watch? = null

    /** 已经判过的记录到哪个时刻:同一条不判两次。 */
    @Volatile private var consumed = 0L

    /** 从用户主屏挪回 Mika 屏上的任务,和从它们里面打开的:它们在最上面算目标 App 打开的,不算被切走。 */
    private val adopted: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * 系统在用户主屏上问打开哪一个、等用户选的那一次:[taskId] 问的那个窗口的任务,[packageName] 它的包,[app] 问的是哪个 App,
     * [topBefore] 它出来前主屏最上面的任务,[agentTop] 那时 Mika 屏上最上面的任务,[since] 它出来的时刻。
     * 选择框从不挪:挪了屏它要按新屏重建,有的重建时自己关掉;Mika 也不替别的 App 重新打开它(打开的一方得是原来那个 App)。
     */
    class UserPick(val taskId: Int, val packageName: String, val app: String?, val topBefore: Int, val agentTop: Int, val since: Long)

    private val _userPick = MutableStateFlow<UserPick?>(null)
    /** 正等着用户在主屏上选;任务据此停住,胶囊上请用户选一下。 */
    val userPick: StateFlow<UserPick?> = _userPick.asStateFlow()

    /** 用户选完之后:选出来的 App 要用户亲手处理([NeedsUser],留在主屏),其余的已经办好(结果在下一次读屏或动作里报)。 */
    sealed interface PickResult {
        data object Settled : PickResult
        class NeedsUser(val taskId: Int, val packageName: String, val app: String?, val userId: Int) : PickResult
    }

    /** 等用户的那些事办完之后要告诉模型的,下一次读屏或动作时报出去。 */
    @Volatile private var pendingReport: Spill? = null

    /** 用户在主屏上点东西的时刻和包(只在动作前后那一小段里记)。 */
    private val userTaps = java.util.concurrent.ConcurrentLinkedDeque<MainScreenSpill.Tap>()
    private val spillScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var tapWatch: Job? = null
    @Volatile private var tapWatchUntil = 0L

    /** 用户回主屏桌面的导航证据；桌面 App 按 HOME 解析，不写死。 */
    private val homeApps: Set<String> by lazy {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        runCatching { a11y.packageManager.queryIntentActivities(home, 0).map { it.activityInfo.packageName } }.getOrDefault(emptyList()).toSet()
    }

    /** 不算开到主屏上的:Mika 自己、桌面 App。 */
    private val notSpills: Set<String> by lazy { homeApps + a11y.packageName }

    /** 动作之前:请内置助手盯着主屏,记下此刻两块屏最上面的任务;没有屏、接管中或助手不支持时为 null(不盯)。 */
    private fun armSpillWatch(): Watch? {
        if (!hasDisplay || handedOver()) return null
        val since = SystemClock.uptimeMillis()
        watchUserTaps(since + SPILL_WINDOW_MS)
        val top = runCatching { shell.watchMainScreen(SPILL_WINDOW_MS.toInt()) }.getOrNull() ?: return null
        val agentTop = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
        return Watch(since, top, agentTop).also { watch = it }
    }

    /** 盯梢期间记下用户在主屏上的点按(Mika 自己的浮层不算);到期自己停。 */
    private fun watchUserTaps(until: Long) {
        tapWatchUntil = maxOf(tapWatchUntil, until)
        if (tapWatch?.isActive == true) return
        tapWatch = spillScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val collecting = launch(start = CoroutineStart.UNDISPATCHED) {
                a11y.eventsFor(Display.DEFAULT_DISPLAY).collect { e ->
                    val systemTouch = e.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START
                    if (MainScreenSpill.isUserTap(e.eventType) &&
                        // Mika 浮层自己的控件点击不是用户打开了别的 App;系统触摸事件没有这种包名歧义
                        (systemTouch || e.packageName?.toString() != a11y.packageName)
                    ) {
                        // 系统触摸事件带有真实发生时刻;通知栏、桌面等不发控件点击事件的入口也不能漏掉
                        val at = if (systemTouch) e.eventTime else SystemClock.uptimeMillis()
                        // Physical tap on the owner's screen interrupts a gated session.
                        // Own gestures run on the virtual display, so they should not echo
                        // here; if the agent display ever is the default one, taps inside
                        // the own-gesture window are treated as echo, not the user.
                        val gate = inputGate
                        if (gate != null && SystemClock.uptimeMillis() > ownGestureUntil) {
                            gate.interruptInput()
                        }
                        userTaps.addLast(MainScreenSpill.Tap(at, e.packageName?.toString()))
                        while (userTaps.size > MAX_USER_TAPS) userTaps.pollFirst()
                    }
                }
            }
            while (true) {
                val left = tapWatchUntil - SystemClock.uptimeMillis()
                if (left <= 0) break
                delay(left)
            }
            collecting.cancel()
        }
    }

    /**
     * 动作之后:问内置助手这次动作开始后主屏冒出来的任务,按 [MainScreenSpill] 判;开到主屏上的挪回 Mika 的屏,
     * 开在用户正用着的 App 里的只报不动。没有为 null。
     */
    private suspend fun takeSpill(w: Watch?): Spill? {
        if (w == null || handedOver()) return null
        val b = runCatching { shell.mainArrivals(maxOf(w.since, consumed + 1)) }.getOrNull() ?: return null
        val arrivals = parseArrivals(b)
        arrivals.maxOfOrNull { it.at }?.let { consumed = maxOf(consumed, it) }
        var last: Spill? = null
        for (v in MainScreenSpill.decide(arrivals, w.since, SPILL_WINDOW_MS, w.topBefore, notSpills, userTaps.toList(), homeApps)) {
            val a = v.arrival
            val pkg = a.packageName ?: continue
            // 开到用户主屏上的不在应用访问边界看的那块屏上:被禁用的不挪、不读
            appAccess.current().denial(pkg)?.let { throw it }
            last = when (v) {
                // 系统问打开哪一个的先按选择框处理;要用户亲手处理的弹窗(登录验证、账号确认一类)留在主屏,不挪到 Mika 的屏上
                is MainScreenSpill.PullBack -> leaveForUser(a, pkg, w) ?: (if (parkNeedsUser) parkPopup(a, pkg) else leavePopup(a, pkg)) ?: pullBack(a, pkg) ?: last
                is MainScreenSpill.InUse -> Spill(OpenedElsewhere(pkg, appLabel(pkg), pulledBack = false, inProfile = inProfileOf(pkg, a.userId)), null)
            }
        }
        if (last != null) Log.i(TAG, "opened on the main screen after an action: ${last.opened}")
        return last
    }

    /**
     * 上一次动作的盯梢还没过期时再问一次(那个动作过了一会儿才开出来的);过期了就清掉。
     * 用户在主屏上选完、处理完之后要说的,先说这个。
     */
    private suspend fun lateSpill(): Spill? {
        pendingReport?.let { pendingReport = null; return it }
        val w = watch ?: return null
        val spill = takeSpill(w)
        if (SystemClock.uptimeMillis() > w.since + SPILL_WINDOW_MS) watch = null
        return spill
    }

    /**
     * 冒到主屏上的是要用户亲手处理的弹窗(登录验证、账号确认、付款确认一类):不挪,留在用户屏上。
     * 判据:系统账号登录服务(登记了账号认证器、没有桌面图标的包)的页面,顶层窗口不是整屏(对话框、底部弹层),窗口里有密码框,或页面本身不进最近任务(excludeFromRecents)。
     * 这类窗口挪到 Mika 的屏上就从用户眼前消失,用户也就没法在主屏上点确认。不是为 null。
     * noHistory 不算:很多 App 的开屏页带着它,算进来就把普通 App 当成了弹窗。
     */
    private suspend fun leavePopup(a: MainScreenSpill.Arrival, pkg: String): Spill? =
        if (needsUserWindow(a, pkg)) popup(a, pkg) else null

    /** 主屏上这个任务的顶层窗口是不是一个要用户亲手处理的弹窗(见 [leavePopup])。最多多等两次 [POPUP_SETTLE_MS]。 */
    private suspend fun needsUserWindow(a: MainScreenSpill.Arrival, pkg: String): Boolean {
        if (isAuthenticatorUi(pkg)) return true
        val activity = a.topActivity?.let {
            runCatching { a11y.packageManager.getActivityInfo(ComponentName(pkg, it), 0) }.getOrNull()
        }
        if (activity != null && activity.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0) return true
        val metrics = a11y.resources.displayMetrics
        // 刚冒出来的窗口可能还在开场动画里(画得比整屏小),等它停稳再看一次,免得把普通 App 当成弹窗
        var window = topWindowOf(pkg)
        if (window == null) {
            delay(POPUP_SETTLE_MS)
            window = topWindowOf(pkg) ?: return false
        }
        if (isNarrow(window, metrics)) {
            delay(POPUP_SETTLE_MS)
            val settled = topWindowOf(pkg) ?: return false
            if (isNarrow(settled, metrics)) return true
            window = settled
        }
        return ScreenReader.read(listOf(window), metrics.widthPixels, metrics.heightPixels).passwordField
    }

    private fun topWindowOf(pkg: String): AccessibilityWindowInfo? =
        ScreenReader.contentWindows(a11y.windowsOn(Display.DEFAULT_DISPLAY)).firstOrNull { it.root?.packageName?.toString() == pkg }

    /**
     * 这个包是不是系统的账号登录服务:登记了账号认证器(AccountManager.authenticatorTypes,平台数据),自己又没有桌面图标
     * (没有 LAUNCHER 入口)。这种包没有自己的首页,冒到主屏上的只会是加账号、登录、验证、验证码一类页面,本身就是用户的事,
     * 整屏、没有密码框也不能挪到 Mika 的屏上。有桌面图标的认证器包(同步联系人的聊天 App、邮箱 App 等)不算,
     * 它们的会话、分享、写信页照常挪回。认证器表每次现读:新装的认证器也认得出,这一步只在有页面冒到主屏时才走。
     */
    private fun isAuthenticatorUi(pkg: String): Boolean {
        val authenticators = runCatching { AccountManager.get(a11y).authenticatorTypes.mapNotNull { it.packageName }.toSet() }
            .getOrDefault(emptySet())
        if (pkg !in authenticators) return false
        // 有桌面图标的包对 Mika 一定看得见(清单里查了 LAUNCHER);查不到才算没有
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
        val hasLauncher = runCatching { a11y.packageManager.queryIntentActivities(launcher, 0).isNotEmpty() }.getOrDefault(true)
        return MainScreenSpill.authenticatorUi(pkg, authenticators, hasLauncher)
    }

    /** 窗口没有遮住整块屏:对话框、底部弹层、悬浮窗一类。 */
    private fun isNarrow(window: AccessibilityWindowInfo, metrics: android.util.DisplayMetrics): Boolean {
        val bounds = Rect()
        window.getBoundsInScreen(bounds)
        return bounds.width() < metrics.widthPixels * FULL_SCREEN_SHARE || bounds.height() < metrics.heightPixels * FULL_SCREEN_SHARE
    }

    private suspend fun popup(a: MainScreenSpill.Arrival, pkg: String): Spill =
        Spill(OpenedElsewhere(pkg, appLabel(pkg), pulledBack = false, inProfile = inProfileOf(pkg, a.userId), needsUser = true), null)

    /**
     * Build 64 (sessão do Muse, [parkNeedsUser]): o dono não está olhando, e a tela principal é dele. Um login/verificação que o
     * app abriu na frente dele (o Spotify deslogado, às 11:01 de 03/12) não fica largado lá: volta para a janela do agente,
     * fica guardado ali e é avisado como `needsUser`, para o Muse perguntar se pode abrir na tela do dono. Não sendo uma
     * janela dessas: null (segue o caminho de sempre). Sem conseguir mover: fica na tela do dono, avisado do mesmo jeito.
     */
    private suspend fun parkPopup(a: MainScreenSpill.Arrival, pkg: String): Spill? {
        if (!needsUserWindow(a, pkg)) return null
        val spill = pullBack(a, pkg)?.let { Spill(it.opened.copy(needsUser = true), it.chooser) } ?: popup(a, pkg)
        lastNeedsUser = spill.opened to SystemClock.uptimeMillis()
        Log.i(TAG, "needs-user window of $pkg kept off the main screen: pulledBack=${spill.opened.pulledBack}")
        return spill
    }

    /** Build 64: guardar as telas que só o dono resolve na janela do agente em vez de deixá-las na tela dele (sessão do Muse). */
    @Volatile var parkNeedsUser: Boolean = false

    @Volatile private var lastNeedsUser: Pair<OpenedElsewhere, Long>? = null

    /** Build 64: a última tela que só o dono resolve, guardada (ou deixada) há menos de [withinMs]; null sem nenhuma. */
    fun recentNeedsUser(withinMs: Long): OpenedElsewhere? =
        lastNeedsUser?.takeIf { SystemClock.uptimeMillis() - it.second <= withinMs }?.first

    /** O dono resolveu (ou o Muse abriu na tela dele): o aviso não vale mais. */
    fun clearNeedsUser() { lastNeedsUser = null }

    /**
     * 开到主屏上的是系统问「用哪一个打开」的窗口(系统的选择器,或系统包的窗口里的选项对得上装了两份的 App;
     * 各系统的选择框不一定是原版那个):不挪,留给用户在自己屏上选,记下来让任务等着。不是为 null。
     */
    private suspend fun leaveForUser(a: MainScreenSpill.Arrival, pkg: String, w: Watch): Spill? {
        val system = isSystemPackage(pkg)
        val choice = if (system) mainChooser(pkg) else null
        if (MainScreenSpill.handling(system, pkg in systemPickers, choice != null) != MainScreenSpill.Handling.LeaveForUser) return null
        val app = choice?.options?.firstOrNull()?.label ?: appLabel(pkg)
        _userPick.value = UserPick(a.taskId, pkg, app, w.topBefore, w.agentTopBefore, a.at)
        return Spill(OpenedElsewhere(pkg, app, pulledBack = false, picker = true), choice)
    }

    /** 把开到主屏上的任务挪到 Mika 的屏(只挪,不替它重新打开),等它到最上面;挪不动为 null。 */
    private suspend fun pullBack(a: MainScreenSpill.Arrival, pkg: String, byUser: Boolean = false): Spill? {
        if (!runCatching { shell.moveTask(a.taskId, displayId) }.getOrDefault(false)) {
            Log.w(TAG, "could not move task ${a.taskId} ($pkg) from the main screen")
            return null
        }
        adopted += a.taskId
        // 事先不知道会开出哪个 App:挪回来后再占;占不到也不撤回
        if (checkOtherTasks) reserve(pkg)
        val deadline = SystemClock.uptimeMillis() + LAUNCH_WAIT_MS
        while (runCatching { shell.topTaskId(displayId) }.getOrDefault(-1) != a.taskId && SystemClock.uptimeMillis() < deadline) delay(POLL_MS)
        waitStable(SETTLE_CAP_MS)
        val profile = if (isSystemPackage(pkg)) null else inProfileOf(pkg, a.userId)
        return Spill(OpenedElsewhere(pkg, appLabel(pkg), pulledBack = true, inProfile = profile, byUser = byUser), null)
    }

    /**
     * 主屏上这个系统包的窗口是不是在问打开哪一个:事先不知道是为哪个 App 问的,拿装了两份的 App 的名字去对窗口里的选项
     * (同一个 App 装了两份正是会这样问的情形);只读这个系统窗口,对不上为 null。
     */
    private suspend fun mainChooser(pkg: String): LaunchChoice? {
        val w = ScreenReader.contentWindows(a11y.windowsOn(Display.DEFAULT_DISPLAY)).firstOrNull { it.root?.packageName?.toString() == pkg } ?: return null
        val elements = ScreenReader.read(listOf(w), display.width, display.height).entries.map { it.element }
        for ((app, names) in otherProfiles()) {
            val label = appLabel(app) ?: continue
            LaunchChooser.options(label, elements, names)?.let { return LaunchChoice(pkg, it) }
        }
        return null
    }

    /**
     * 任务在下一个改动屏幕的动作前调:等用户在主屏上选完(选之前一直盯着主屏)。选完后,开到主屏上的普通页面挪回 Mika 的屏
     * (只挪,打开它的仍是原来那个 App);要用户亲手处理的(要输密码、窗口读不到,像付款、指纹)留在主屏,返回 [PickResult.NeedsUser];
     * 开在了 Mika 屏上的一并算进来;用户把问题关了就照实说。没在等时为 null。
     */
    suspend fun awaitUserPick(): PickResult? = withContext(Dispatchers.IO) {
        val p = _userPick.value ?: return@withContext null
        try {
            while (runCatching { shell.displayOfTask(p.taskId) }.getOrDefault(-1) == Display.DEFAULT_DISPLAY) {
                runCatching { shell.watchMainScreen(SPILL_WINDOW_MS.toInt()) }
                delay(PICK_POLL_MS)
            }
            val gone = SystemClock.uptimeMillis()
            runCatching { shell.watchMainScreen(SPILL_WINDOW_MS.toInt()) }
            val deadline = gone + PICK_WAIT_MS
            while (true) {
                val arrivals = runCatching { shell.mainArrivals(p.since) }.getOrNull()?.let(::parseArrivals).orEmpty()
                val opened = MainScreenSpill.picked(arrivals, p.taskId, gone, PICK_SLACK_MS, PICK_WAIT_MS, p.topBefore, notSpills, homeApps)
                arrivals.maxOfOrNull { it.at }?.let { consumed = maxOf(consumed, it) }
                if (opened != null) {
                    val pkg = opened.packageName!!
                    if (needsUser(pkg) || needsUserWindow(opened, pkg)) {
                        return@withContext PickResult.NeedsUser(opened.taskId, pkg, appLabel(pkg) ?: p.app, opened.userId)
                    }
                    pendingReport = pullBack(opened, pkg)
                    return@withContext PickResult.Settled
                }
                // 选中的 App 开在了 Mika 的屏上(从那边打开的)
                val top = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
                if (top >= 0 && top != p.agentTop && top !in adopted) {
                    adopted += top
                    waitStable(SETTLE_CAP_MS)
                    val pkg = runCatching { shell.packageOfTask(top) }.getOrNull() ?: p.packageName
                    val profile = inProfileOf(pkg, runCatching { shell.userOfTask(top) }.getOrDefault(-1))
                    pendingReport = Spill(OpenedElsewhere(pkg, appLabel(pkg), pulledBack = true, inProfile = profile), null)
                    return@withContext PickResult.Settled
                }
                if (SystemClock.uptimeMillis() >= deadline) break
                delay(POLL_MS)
            }
            pendingReport = Spill(OpenedElsewhere(p.packageName, p.app, pulledBack = false, picker = true, closed = true), null)
            PickResult.Settled
        } finally {
            _userPick.value = null
        }
    }

    /** 用户处理完([PickResult.NeedsUser])点了继续:它还在主屏上就挪回 Mika 的屏接着做,已经关了就照实说。 */
    suspend fun afterUserStep(r: PickResult.NeedsUser) = withContext(Dispatchers.IO) {
        val still = runCatching { shell.displayOfTask(r.taskId) }.getOrDefault(-1) == Display.DEFAULT_DISPLAY
        val moved = if (still) pullBack(MainScreenSpill.Arrival(r.taskId, r.packageName, r.userId, 0, Display.DEFAULT_DISPLAY, false, true, Display.DEFAULT_DISPLAY), r.packageName, byUser = true) else null
        pendingReport = moved ?: Spill(OpenedElsewhere(r.packageName, r.app, pulledBack = false, byUser = true), null)
    }

    /**
     * 主屏上这个 App 的窗口要用户亲手处理:有密码框,或树里读不出东西而截主屏时系统报防截屏窗口(截到的画面不留,马上丢掉)。
     * 只看有没有,不读里面写了什么。
     */
    private suspend fun needsUser(pkg: String): Boolean {
        // 读的是用户主屏上的窗口,应用访问边界看不到:被禁用的不读
        appAccess.current().denial(pkg)?.let { throw it }
        // 刚上来的窗口要一会儿才读得到:读得到内容(或看到密码框)就下结论,到时限还读不到再看是不是防截屏
        val deadline = SystemClock.uptimeMillis() + PICK_READ_MS
        while (true) {
            val mine = ScreenReader.contentWindows(a11y.windowsOn(Display.DEFAULT_DISPLAY)).filter { it.root?.packageName?.toString() == pkg }
            val r = mine.takeIf { it.isNotEmpty() }?.let { ScreenReader.read(it, display.width, display.height) }
            val readable = r?.entries?.any { it.element.meaningful } == true
            if (r?.passwordField == true || readable) return MainScreenSpill.needsUser(r?.passwordField == true, readable, secureWindow = false)
            if (SystemClock.uptimeMillis() >= deadline) {
                val shot = runCatching { a11y.takeMainScreenshot() }.getOrNull()
                (shot as? ScreenAccessibility.MainShot.Ok)?.bitmap?.recycle()
                return MainScreenSpill.needsUser(passwordField = false, readable = false, secureWindow = shot is ScreenAccessibility.MainShot.Secure)
            }
            delay(POLL_MS * 2)
        }
    }

    /**
     * 动作之前 Mika 屏上最上面的是挪回来的任务(或从它里面打开的),动作之后最上面换成了另一个任务:
     * 这个也是那条路上打开的,一并算进来。装了两份的 App 报开的是哪一份。
     */
    private suspend fun adoptFromAdopted(w: Watch?): String? {
        if (w == null || w.agentTopBefore !in adopted) return null
        val top = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
        if (top < 0 || top == w.agentTopBefore || top in adopted || top == _target.value?.taskId) return null
        adopted += top
        val pkg = runCatching { shell.packageOfTask(top) }.getOrNull() ?: return null
        return inProfileOf(pkg, runCatching { shell.userOfTask(top) }.getOrDefault(-1))
    }

    /** 装了两份的 App 开的是哪一份:和 Mika 同一个用户的是本来那份;只装了一份或看不出为 null。 */
    private suspend fun inProfileOf(pkg: String, userId: Int): String? {
        if (userId < 0 || pkg !in otherProfiles()) return null
        return if (userId == myUser) OpenedElsewhere.MAIN_PROFILE else OpenedElsewhere.OTHER_PROFILE
    }

    private fun parseArrivals(b: Bundle): List<MainScreenSpill.Arrival> {
        val tasks = b.getIntArray(MainScreenWatch.KEY_TASK) ?: return emptyList()
        val packages = b.getStringArray(MainScreenWatch.KEY_PACKAGE)
        val users = b.getIntArray(MainScreenWatch.KEY_USER)
        val at = b.getLongArray(MainScreenWatch.KEY_AT)
        val from = b.getIntArray(MainScreenWatch.KEY_FROM)
        val same = b.getBooleanArray(MainScreenWatch.KEY_SAME_TASK)
        val standard = b.getBooleanArray(MainScreenWatch.KEY_STANDARD)
        val activity = b.getStringArray(MainScreenWatch.KEY_ACTIVITY)
        val now = b.getIntArray(MainScreenWatch.KEY_NOW)
        if (packages == null || users == null || at == null || from == null || same == null || standard == null || now == null) return emptyList()
        return tasks.indices.map { i ->
            MainScreenSpill.Arrival(tasks[i], packages[i], users[i], at[i], from[i], same[i], standard[i], now[i], activity?.getOrNull(i))
        }
    }

    private fun hintLateSpill(o: OpenedElsewhere): String {
        val name = "${o.app ?: o.packageName} (${o.packageName})"
        val copy = when (o.inProfile) {
            OpenedElsewhere.OTHER_PROFILE -> " It is the other copy of the app (clone or other profile): if the user did not ask for that copy, go back and pick the other option."
            OpenedElsewhere.MAIN_PROFILE -> " It is the main copy of the app."
            else -> ""
        }
        return when {
            o.closed -> "The user closed the system's question on their screen without picking, so nothing was opened. Decide what to do next; do not simply repeat the action."
            o.byUser && !o.pulledBack -> "$name needed the user; they handled it on their own screen and tapped continue, and it has closed. Observe before acting."
            o.byUser -> "$name needed the user; they handled it on their own screen and tapped continue. It is now in front on Mika's screen. Observe before acting."
            o.needsUser && o.onUserScreen -> "It was $name: a popup on the user's screen that needs them (a sign-in, verification or confirmation step). " +
                "It was left there on purpose; do not repeat the action. Call hand_to_user so they can finish it, then observe before acting."
            o.pulledBack -> "It was $name, now in front on Mika's screen.$copy Observe before acting."
            else -> "It was $name, which the user is using on their own screen, so it was left there. " +
                "Do not repeat the previous action: call hand_to_user with reason other so the user can do that step there, or wait and try again later."
        }
    }

    /** Build 78: espera e saída cedo do último [awaitChange], pra linha de tempos do passo. */
    @Volatile private var lastWaitMs = -1L
    @Volatile private var lastWaitEarly = false

    /** 等界面稳定后比对指纹(规则见 [ChangeWait]);确认变了立即返回 true。 */
    private suspend fun awaitChange(clock: EventClock, beforeTree: Long, beforeFrame: IntArray?): Boolean =
        ChangeWait.awaitStableChange(
            now = SystemClock::uptimeMillis,
            sleep = { delay(it) },
            frame = ::frameSignature,
            quietForMs = clock::quietForMs,
            treeChanged = { treeHash() != beforeTree },
            beforeFrame = beforeFrame,
            // Build 78: só comando direto sai cedo, e só com fingerprint mudado e estável.
            earlyExit = fastDirect,
            treeFingerprint = ::treeHash,
            beforeFingerprint = beforeTree,
            onDone = { waitedMs, early -> lastWaitMs = waitedMs; lastWaitEarly = early },
            // Build 79: a espera acorda no evento em vez de sondar (estabilidade de 80 ms mantida).
            awaitEvent = if (fastDirect) clock::awaitEvent else null,
        )

    /** 前台不是目标 App、也不是它调起的系统页面或系统选择器时,返回当前前台包名及是否由目标 App 打开。 */
    private fun switchedTo(): AppSwitch.Switch? {
        val target = _target.value
        return AppSwitch.switchedTo(
            targetPackage,
            ScreenReader.topPackage(windows()),
            // 从用户主屏挪回来的(及从它们里面打开的)也是目标 App 这一路打开的
            sameTask = {
                val top = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
                top >= 0 && (target != null && target.taskId == top || top in adopted)
            },
            partOfTask = chooserPackage?.let { systemPickers + it } ?: systemPickers,
            settingsPage = { it == settingsPackage },
            // 同一个 App 装了两份:最上面换成了另一份用户里的那份(不是目标任务、也不是挪回来的)也算被切走
            // 只在目标是另一份、或这个 App 列出过另一份时才问任务(只装一份的 App 每个动作不多问两次)
            otherCopy = {
                target != null && target.userId >= 0 && (target.userId != myUser || target.packageName in copiedPackages) && run {
                    val top = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
                    top >= 0 && top != target.taskId && top !in adopted && userOf(top).let { it >= 0 && it != target.userId }
                }
            },
        )
    }

    /**
     * 打开时目标 App 还没到前台(系统先问打开哪一个、启动慢),之后它到了最上面:记下它的任务编号,
     * 任务服务才能据此静音、盯着它有没有被挪走。
     */
    private suspend fun adoptTargetTask(): String? {
        val t = _target.value ?: return null
        if (t.taskId >= 0 || foregroundTaskPackage() != t.packageName) return null
        val task = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
        if (task < 0) return null
        val user = userOf(task)
        _target.value = TargetApp(t.packageName, task, user)
        // 系统问过打开哪一个(装了两份):报开的是哪一份
        return inProfileOf(t.packageName, user)
    }

    /** 带上「是否被切走」的动作结果;[spill] 是这个动作开到用户主屏上的 App,[inProfile] 见 [ActionResult.Ok.inProfile]。 */
    private suspend fun ok(
        changed: Boolean? = null, relocatedTo: String? = null, verification: Verification? = null,
        hint: String? = null, secret: Boolean = false, spill: Spill? = null, inProfile: String? = null,
    ): ActionResult.Ok {
        val adopted = adoptTargetTask()
        val shown = shownCopy()
        val profile = adopted ?: inProfile ?: shown?.first
        val sw = switchedTo()
        return ActionResult.Ok(
            changed = changed, appSwitched = sw?.packageName, switchedByTarget = sw?.byTarget == true,
            relocated = relocatedTo != null, relocatedTo = relocatedTo, verification = verification, hint = hint, secret = secret,
            chooser = spill?.chooser, opened = spill?.opened, inProfile = profile,
            profileUser = shown?.second, requestedUser = requestedUser.takeIf { shown != null },
        )
    }

    /** 打开 App 时要的那份用户(另一份);要的是本来那份、或这次不是打开 App 为 null。 */
    @Volatile private var requestedUser: Int? = null

    /**
     * 目标 App 装了两份(列出过另一份、要的就是另一份,或打开的就是另一份)时,此刻 Mika 屏上是哪一份:(inProfile, 所属用户)。
     * 只装一份、最上面不是它或读不到为 null;只装一份的 App 不多问。
     */
    private fun shownCopy(): Pair<String, Int>? {
        val t = _target.value ?: return null
        if (requestedUser == null && t.packageName !in copiedPackages && (t.userId < 0 || t.userId == myUser)) return null
        if (foregroundTaskPackage() != t.packageName) return null
        val user = userOf(runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)).takeIf { it >= 0 } ?: return null
        return (if (user == myUser) OpenedElsewhere.MAIN_PROFILE else OpenedElsewhere.OTHER_PROFILE) to user
    }

    // ---------- 编号解析 ----------

    /**
     * 把编号解析成可操作的节点;经过重定位时第二个值是找回的元素现在的名字,否则为 null。
     * 最新快照里的节点还在且没变就直接用;快照过期或节点变了,按原元素特征在当前界面里找唯一对应者。
     */
    private fun resolve(ref: String, snapshotId: String): Pair<AccessibilityNodeInfo, String?>? {
        val (entry, snapshot) = when (val l = ids.lookup(ref, snapshotId)) {
            is NodeIds.Lookup.Unknown -> return null
            is NodeIds.Lookup.Current -> {
                if (unchanged(l.entry)) return l.entry.node to null
                l.entry to l.snapshot
            }
            is NodeIds.Lookup.Old -> l.entry to l.snapshot
        }
        val now = read()
        return when (val r = relocate(entry.locator, snapshot.locators, now.entries.map { it.locator }, min(screenWidth, screenHeight))) {
            is Relocation.Found -> now.entries[r.index].let { it.node to it.element.name }
            else -> null
        }
    }

    /** 节点还在,且类型、名字、资源 ID、位置都和快照时一样(列表复用后同一个节点可能换了内容)。 */
    private fun unchanged(entry: NodeEntry): Boolean {
        val n = entry.node
        if (!n.refresh()) return false
        val now = ScreenReader.locatorOf(n, screenWidth, screenHeight) ?: return false
        return now == entry.locator.copy(context = null)
    }

    private sealed interface Field {
        /** [tapped]:给的元素本身不是输入框,点了它之后才出现(或聚焦了)真正的输入框。 */
        class Found(val node: AccessibilityNodeInfo, val tapped: Boolean = false, val relocatedTo: String? = null) : Field
        class Missing(val reason: String) : Field
    }

    /**
     * 找要输入的框。给了编号:元素本身或它里面的输入框;都不是、而它看上去是输入入口(首页那条「假搜索框」:
     * 可点、不是按钮、带提示语或名字像搜索)时先点它,点成功且出现了一个点之前没有的、拿着焦点的输入框,才用那个框。
     * 没给编号:当前拿着输入焦点的框。
     */
    private suspend fun findField(ref: String?, snapshotId: String?, tapToFocus: Boolean = true): Field {
        if (ref != null && snapshotId != null) {
            val (node, relocatedTo) = resolve(ref, snapshotId) ?: return Field.Missing("ref_expired")
            val editable = if (ScreenReader.canSetText(node)) node else descendant(node, ScreenReader::canSetText)
            if (editable != null) return Field.Found(editable, relocatedTo = relocatedTo)
            if (!tapToFocus || !looksLikeInputEntry(node)) return Field.Missing("not_editable")
            val focusedBefore = focusedEditable()
            val clicked = withEventClock { clock ->
                clock.mark()
                click(node).also { if (it) clock.awaitQuiet(QUIET_MS, FOCUS_WAIT_MS) }
            }
            val now = focusedEditable()
            return if (clicked && now != null && now != focusedBefore) Field.Found(now, tapped = true, relocatedTo = relocatedTo) else Field.Missing("not_editable")
        }
        return focusedEditable()?.let { Field.Found(it) } ?: Field.Missing(NO_FOCUS)
    }

    /** 认「同一个输入框」用的特征:类型、资源 ID、位置大小。 */
    private data class FieldShape(val cls: String?, val rid: String?, val rect: android.graphics.Rect) {
        companion object {
            fun of(n: AccessibilityNodeInfo) =
                FieldShape(n.className?.toString(), n.viewIdResourceName, android.graphics.Rect().also { n.getBoundsInScreen(it) })
        }
    }

    private fun sameField(a: FieldShape, n: AccessibilityNodeInfo): Boolean {
        val b = FieldShape.of(n)
        if (a.cls != b.cls || a.rid != b.rid) return false
        // 大小要几乎一样;位置允许整页挪动一点(输入时页面常会上移),和编号找回用同一个上限
        val short = min(screenWidth, screenHeight)
        val sizeTol = short * SAME_FIELD_SIZE
        val moveTol = short * RELOCATE_MAX_SHIFT
        return kotlin.math.abs(a.rect.width() - b.rect.width()) <= sizeTol && kotlin.math.abs(a.rect.height() - b.rect.height()) <= sizeTol &&
            kotlin.math.hypot((a.rect.centerX() - b.rect.centerX()).toDouble(), (a.rect.centerY() - b.rect.centerY()).toDouble()) <= moveTol
    }

    /** 像输入入口:可点,不是按钮类,且带提示语或名字像搜索。 */
    private fun looksLikeInputEntry(n: AccessibilityNodeInfo): Boolean {
        val target = ancestorOrSelf(n) { it.isClickable } ?: return false
        val cls = target.className?.toString().orEmpty()
        if (cls.endsWith("Button")) return false
        if (ScreenReader.placeholderOf(n) != null || !n.hintText.isNullOrBlank()) return true
        val name = ScreenReader.ownLabel(n) ?: ScreenReader.ownLabel(target) ?: return false
        return SEARCH_WORDS.any { name.contains(it, ignoreCase = true) }
    }

    /**
     * 这块屏上有东西拿着输入焦点(哪怕不是树里的输入框,比如 App 自己画的界面整块拿着焦点),或弹着输入法。
     * 都没有时按键没有框可去:树里看不到的输入框也只有拿着焦点才收得到粘贴。
     */
    private fun somethingHoldsInputFocus(): Boolean =
        imeBounds() != null || focusedInput() != null

    private fun focusedInput(): AccessibilityNodeInfo? =
        ScreenReader.contentWindows(windows()).firstNotNullOfOrNull { it.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }

    /** 这块屏上拿着输入焦点的可编辑框;焦点落在容器(如网页)上时找它里面聚焦的可编辑节点。 */
    private fun focusedEditable(): AccessibilityNodeInfo? {
        for (w in ScreenReader.contentWindows(windows())) {
            val focused = w.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: continue
            if (ScreenReader.canSetText(focused)) return focused
            descendant(focused) { it.isFocused && ScreenReader.canSetText(it) }?.let { return it }
        }
        return null
    }

    // ---------- 底层操作 ----------

    /** 优先对节点(或最近的可点祖先)发点击;不行再在其中心做手势,最后注入触摸。 */
    private suspend fun click(node: AccessibilityNodeInfo): Boolean {
        if (!navigationAllowedFor(node)) return false
        // Build 80: clique fora do verified (findField) também é ação executada: limpa o cache.
        try {
            val target = ancestorOrSelf(node) { it.isClickable && it.isEnabled }
            if (target != null) {
                lastActionRoute = "click_action"
                if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            val rect = android.graphics.Rect().also { node.getBoundsInScreen(it) }
            return touch(pacing.within(rect.left, rect.top, rect.right, rect.bottom))
        } finally { clearCaptureCache() }
    }

    private suspend fun tapAt(x: Int, y: Int): Boolean = touch(pacing.near(x, y))

    /** 在这一点上点一下:先停一会儿再落指,按住随机的一小会儿。无障碍手势不行时由内置助手注入触摸。 */
    private suspend fun touch(at: Pair<Int, Int>): Boolean {
        if (!navigationAllowedAt(at.first, at.second)) return false
        markOwnGesture()
        try {
            val (x, y) = at
            delay(pacing.approach())
            val press = pacing.press()
            lastActionRoute = "gesture"
            if (a11y.gesture(displayId, Path().apply { moveTo(x.toFloat(), y.toFloat()) }, press)) return true
            if (pacing.paced && injectStroke(listOf(GesturePacing.Point(x.toDouble(), y.toDouble(), 0), GesturePacing.Point(x.toDouble(), y.toDouble(), press)))) return true
            lastActionRoute = "inject_tap"
            return shell.injectTap(displayId, x, y)
        } finally { clearCaptureCache() }
    }

    /**
     * 一根手指沿 [points] 滑动。有节奏时按 [GesturePacing.stroke] 排好每个点的时刻,由内置助手逐点注入(App 看到先快后慢的真实速度);
     * 助手注不了时退回无障碍手势沿同一条弧线走(系统按路径匀速走,只少了快慢)。不加节奏时和以前一样:无障碍手势按给定时长匀速走折线。
     */
    private suspend fun drag(points: List<Pair<Int, Int>>, durationMs: Long, bow: Boolean): Boolean {
        if (points.isEmpty() || !navigationAllowedAt(points.first().first, points.first().second) || !navigationAllowedAt(points.last().first, points.last().second)) return false
        markOwnGesture()
        try {
            return dragInner(points, durationMs, bow)
        } finally { clearCaptureCache() }
    }

    private suspend fun dragInner(points: List<Pair<Int, Int>>, durationMs: Long, bow: Boolean): Boolean {
        if (!pacing.paced) {
            lastActionRoute = "gesture"
            return a11y.gesture(displayId, pathOf(points), durationMs)
        }
        delay(pacing.approach())
        val stroke = pacing.stroke(points.map { it.first.toDouble() to it.second.toDouble() }, durationMs, bow, screenWidth to screenHeight)
        val path = pathOf(stroke.points.map { it.x.roundToInt() to it.y.roundToInt() })
        // Build 68: on MIUI/HyperOS the system may drop touches the shell injects into a background screen while still
        // answering "sent" (reported by another project, issue 48 of DIYgod/pinky; not measured here). The agent's window is
        // now the helper's screen, where injection would go first, so the accessibility gesture (the path proven on the
        // app's own screen) goes first there; injection is only the fallback.
        if (DROPS_SHELL_INPUT_ON_BACKGROUND) {
            lastActionRoute = "gesture"
            return a11y.gesture(displayId, path, stroke.durationMs) || injectStroke(stroke.points)
        }
        if (injectStroke(stroke.points)) return true
        lastActionRoute = "gesture"
        return a11y.gesture(displayId, path, stroke.durationMs)
    }

    private fun injectStroke(points: List<GesturePacing.Point>): Boolean {
        lastActionRoute = "inject_stroke"
        return runCatching {
            shell.injectStroke(
                displayId,
                IntArray(points.size) { points[it].x.roundToInt() },
                IntArray(points.size) { points[it].y.roundToInt() },
                LongArray(points.size) { points[it].t },
            )
        }.getOrDefault(false)
    }

    private fun pathOf(points: List<Pair<Int, Int>>) = Path().apply {
        moveTo(points.first().first.toFloat(), points.first().second.toFloat())
        points.drop(1).forEach { lineTo(it.first.toFloat(), it.second.toFloat()) }
    }

    /**
     * 网页里的编辑区(contenteditable)只认真实输入:SET_TEXT 只改了网页上的字,编辑器收不到 input 事件,
     * App 会当作没输入(「完成」不亮、退出不保存)。这类输入框改用选中原内容再粘贴或按删除键。
     */
    private fun inWebView(node: AccessibilityNodeInfo) = ancestorOrSelf(node) { it.className == WEB_VIEW } != null

    /**
     * 选中原内容后粘贴(或按删除键清空)。返回 null 表示剪贴板不能安全使用,没有改动任何文字;
     * 其余结果用 [AsciiTextKeys] 三态表示。选择失败时不发删除或粘贴,避免只删一个字符或在光标处插入。
     */
    private fun inputText(node: AccessibilityNodeInfo, text: String): Int? {
        if (!editAllowed(node, TargetGuard.EditAction.SET_TEXT, text)) return AsciiTextKeys.NOT_SENT
        node.refresh()
        imeCommit(node, text)?.let { return it }
        if (inputGate != null) return null
        val before = node.text?.toString().orEmpty()
        fun selectAll(): Boolean {
            if (before.isEmpty()) return true
            val range = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, before.length)
            }
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, range)
        }
        if (text.isEmpty()) {
            if (before.isEmpty()) return AsciiTextKeys.DISPATCHED
            if (!selectAll()) return AsciiTextKeys.NOT_SENT
            return if (shell.injectKey(displayId, KeyEvent.KEYCODE_DEL)) AsciiTextKeys.DISPATCHED else AsciiTextKeys.UNCONFIRMED
        }
        return withClipboardText(text) {
            if (!selectAll()) return@withClipboardText AsciiTextKeys.NOT_SENT
            // 标准动作返回 false 时也可能已经产生效果;按不确定处理,不补发快捷键。
            if (!node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return@withClipboardText AsciiTextKeys.UNCONFIRMED
            // App 是异步去读剪贴板的:等字变了再还原,最多等一会儿
            val deadline = SystemClock.uptimeMillis() + PASTE_WAIT_MS
            while (SystemClock.uptimeMillis() < deadline) {
                if (node.refresh() && node.text?.toString().orEmpty() != before) break
                Thread.sleep(POLL_MS)
            }
            AsciiTextKeys.DISPATCHED
        }
    }

    /**
     * Build 58: without the helper's keys, text goes into the focused field through the accessibility service's own
     * input method (Android 13+): select all, then commit, so the field ends with exactly [text] (empty clears it). No
     * clipboard is touched and no helper is needed. Only into the field holding input focus on THIS screen — [target]
     * itself when given — and never into a password field. The usual read-back decides whether it took. Null when the
     * route is not available here; the caller then goes its old way.
     */
    private fun imeCommit(target: AccessibilityNodeInfo?, text: String): Int? {
        if (entryByKeys()) return null
        val connection = a11y.inputConnection() ?: return null
        val focused = focusedInput() ?: return null
        if (!editAllowed(focused, TargetGuard.EditAction.SET_TEXT, text)) return null
        if (target != null && focused != target && descendant(focused) { it == target } == null) return null
        return runCatching {
            connection.performContextMenuAction(android.R.id.selectAll)
            connection.commitText(text, 1, null)
            AsciiTextKeys.DISPATCHED
        }.getOrDefault(AsciiTextKeys.UNCONFIRMED)
    }

    /** 持有全局剪贴板锁同步执行;设置后不论结果都尽量留底,只有确认恢复完成才清除持有标记和加密留底。 */
    private fun withClipboardText(text: String, action: () -> Int): Int? {
        clipLock.lock()
        try {
            clipHeld(true)
            val set = runCatching { shell.setClipText(text) }.getOrDefault(ShellService.CLIP_FAILED)
            runCatching { shell.savedClipText() }.getOrNull()?.let { clipSaved(it, text) }
            if (set != ShellService.CLIP_SET) return null
            return action()
        } finally {
            val restored = runCatching { shell.restoreClip() }.getOrDefault(false)
            try {
                if (restored) clipHeld(false)
            } finally {
                clipLock.unlock()
            }
        }
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        if (!editAllowed(node, TargetGuard.EditAction.SET_TEXT, text)) return false
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private inline fun ancestorOrSelf(node: AccessibilityNodeInfo, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth <= MAX_ANCESTORS) {
            if (test(n)) return n
            n = n.parent
            depth++
        }
        return null
    }

    private fun descendant(node: AccessibilityNodeInfo, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(node) }
        var visited = 0
        while (queue.isNotEmpty() && visited++ < 500) {
            val n = queue.removeFirst()
            if (test(n)) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let(queue::add)
        }
        return null
    }

    // ---------- 画面 ----------

    /** 预览帧的粗粒度亮度格子;没有画面时为 null。 */
    private fun frameSignature(): IntArray? {
        val bmp = display.current?.frames?.value ?: return null
        return runCatching { FrameMath.lumaGrid(bmp.width, bmp.height, bmp::getPixel) }.getOrNull()
    }

    /**
     * 黑帧拒绝时写进链路日志的一行:缓存帧多旧、新鲜度保护开没开、它是不是黑的。没有画面内容。
     * 帧只在虚拟屏重绘时才来,静止的屏会一直留着上一帧;帧龄能分出「卡住的旧黑帧」和「真黑屏」。
     */
    internal fun frameDiagnostics(): String {
        val current = display.current ?: return "frame=no_display"
        val age = FrameFreshness.ageMs(System.nanoTime(), current.lastFrameAt()) ?: return "frame=none"
        return "frame_age_ms=$age guard=${if (frameGuardSince != null) "on" else "off"} black=${frameBlack() ?: "unknown"}"
    }

    /**
     * 屏上有不许截图的窗口(FLAG_SECURE),由系统亲口说的(build 58 起用户的主屏:安卓 14+ 截图返回专门的错误码)。
     * Mika 自己的虚拟屏没有这个信号,照旧靠黑帧和助手看窗口标志。
     */
    override suspend fun isProtected(): Boolean = display.current?.secureWindow == true

    /**
     * 拒绝时写进链路日志:输入法窗口在哪块屏上。`agent` = 在 Mika 的屏上,`main` = 在用户的主屏上(不可信的虚拟屏
     * 上点了输入框,系统一般把键盘放到主屏),`none` = 没有。只看窗口类型,不读内容。
     */
    internal fun imeDiagnostics(): String {
        fun has(id: Int) = runCatching { a11y.windowsOn(id).any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
            .getOrDefault(false)
        return "ime=" + when {
            hasDisplay && has(displayId) -> "agent"
            has(android.view.Display.DEFAULT_DISPLAY) -> "main"
            else -> "none"
        }
    }

    /** 画面是否全黑;安全窗口和虚拟屏合成失败都可能产生这种帧,不能单靠它判原因。 */
    private fun frameBlack(): Boolean? {
        val bmp = display.current?.frames?.value ?: return null
        return runCatching { FrameMath.isBlack(bmp.width, bmp.height, bmp::getPixel) }.getOrNull()
    }

    // ---------- 事件时钟 ----------

    /** 记录这块屏上最近一次界面事件的时间。 */
    private class EventClock {
        private val last = AtomicLong(SystemClock.uptimeMillis())
        /** Build 79: sequência de eventos, pra espera acordar no evento (ChangeWait orientado a evento). */
        private val seq = MutableStateFlow(0L)
        fun mark() {
            last.set(SystemClock.uptimeMillis())
            seq.value += 1
        }
        fun quietForMs() = SystemClock.uptimeMillis() - last.get()

        /** Espera até [timeoutMs] por um evento novo; true se um chegou. */
        suspend fun awaitEvent(timeoutMs: Long): Boolean {
            val seen = seq.value
            return withTimeoutOrNull(timeoutMs.coerceAtLeast(0)) {
                seq.first { it > seen }
                true
            } ?: false
        }

        /** 等到连续 [quietMs] 没有界面事件;[capMs] 内等到返回 true。 */
        suspend fun awaitQuiet(quietMs: Long, capMs: Long): Boolean {
            val deadline = SystemClock.uptimeMillis() + capMs.coerceAtLeast(0)
            while (true) {
                val now = SystemClock.uptimeMillis()
                val quietFor = now - last.get()
                if (quietFor >= quietMs) return true
                if (now >= deadline) return false
                delay(min(quietMs - quietFor, deadline - now).coerceIn(10, 100))
            }
        }
    }

    /** 在订阅该屏无障碍事件期间执行 [block];订阅先于 block 建立,不会漏掉动作引起的第一批事件。 */
    private suspend fun <T> withEventClock(block: suspend (EventClock) -> T): T = coroutineScope {
        val clock = EventClock()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            a11y.eventsFor(displayId).collect { if (it.eventType and IGNORED_EVENTS == 0) clock.mark() }
        }
        try {
            block(clock)
        } finally {
            job.cancel()
        }
    }

    private companion object {
        const val OWN_GESTURE_SUPPRESS_MS = 750L
        /** How long a screenshot of the phone's own screen waits for a look taken after the request (build 58). */
        const val FRESH_FRAME_WAIT_MS = 1_500L
        /** Build 79: sem captura por isto, a vigia de eventos do cache se encerra sozinha. */
        const val WATCHER_IDLE_MS = 60_000L
        const val TAG = "MikaScreen"
        /** 动作开始后多久之内主屏冒出来的任务算这个动作开出来的。 */
        const val SPILL_WINDOW_MS = 6_000L
        /** Build 64: o app abriu uma tela que só o dono resolve (login, senha, verificação), guardada na janela do agente. */
        const val APP_NEEDS_USER = "app_needs_user"
        /**
         * 窗口的宽、高都至少有主屏的这么多才算整屏的页面;比这小的是对话框、底部弹层一类。
         * 留得宽一些:状态栏、导航栏、挖孔会让整屏 App 的窗口也比屏小一截,横屏时导航栏还在侧边。
         */
        const val FULL_SCREEN_SHARE = 0.8f
        /** 刚冒出来的窗口可能还在开场动画里:等这么久再看一次,确认它是不是一直不是整屏。 */
        const val POPUP_SETTLE_MS = 300L
        const val MAX_USER_TAPS = 32
        /** 用户在主屏的选择框里选了之后,等选中的 App 上来最多多久;等着用户选时多久看一次。 */
        const val PICK_WAIT_MS = 3_000L
        const val PICK_POLL_MS = 300L
        /** 选择框关掉之前多久冒出来的也算选出来的(看选择框关没关是隔一会儿看一次的)。 */
        const val PICK_SLACK_MS = 1_000L
        /** 选出来的 App 上来后,至多等这么久读它的窗口,看要不要用户亲手处理。 */
        const val PICK_READ_MS = 2_000L
        val NO_APP_OPEN = ActionResult.Failed("no_app_open")
        const val NO_FOCUS = "no_focus"
        const val PER_USER_RANGE = 100_000
        /** Mika 所在的用户:本来那份 App 在这里。 */
        val myUser: Int get() = AppCopyReader.myUser
        const val COPY_NOT_FOUND = "copy_not_found"
        const val COPY_NEEDS_HELPER = "copy_needs_helper"
        const val COPY_NOT_OPENED = "copy_not_opened"
        /** Build 68 (review A, item 2): a background task of the app on the owner's screen would neither close nor move. */
        const val MAIN_TASK_STUCK = "app_stuck_on_main_screen"
        const val HINT_MAIN_TASK_STUCK = "The app has a task behind the owner's screen that could not be closed or moved, so it was not " +
            "opened (opening it would bring that task to the front on the owner's screen). Ask the owner to close it in recents."
        const val HINT_COPY_NOT_ARRIVED = "The other copy was asked to open but did not reach the agent's window; nothing was " +
            "left on the owner's screen. Try once more; if it repeats, tell the owner."
        const val PASTE_UNAVAILABLE = "paste_unavailable"
        const val INPUT_NOT_SENT = "input_not_sent"
        const val HINT_PASTE_BLOCKED = "The clipboard could not be used safely right now. " +
            "Call hand_to_user so the user can type in this field."
        val IN_USE_BY_OTHER = ActionResult.Failed(APP_IN_USE_BY_OTHER_TASK)
        /** Build 67: the app left the agent's window for the owner's screen and could not be brought back. */
        const val APP_LEFT_AGENT_WINDOW = "app_left_agent_window"
        const val HINT_APP_LEFT_AGENT_WINDOW = "The app opened its next screen by itself and Android put it on the owner's main " +
            "screen; it is no longer in your window. Do not keep acting or reading here: tell the owner it is on their screen."

        const val QUIET_MS = 500L

        /** 停留里轻轻滚的那块可滚动内容至少占屏幕这么大。 */
        const val IDLE_MIN_AREA = 0.5

        /** 停留里轻轻滚一下至少这么多像素(再少看不出)。 */
        const val IDLE_MIN_PX = 8

        /** 停留里轻轻滚一下的时长:够慢,当慢拖,停稳再抬手。 */
        const val IDLE_SCROLL_MS = 900L
        const val CHECK_CAP_MS = 1_500L
        const val SECOND_LOOK_QUIET_MS = 300L
        const val SECOND_LOOK_CAP_MS = 800L
        const val SETTLE_CAP_MS = 2_000L
        const val SCOPED_KEY_SETTLE_MS = 700L
        private val MEDIA_KEYS = setOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE)
        const val READBACK_QUIET_MS = 200L
        const val READBACK_CAP_MS = 800L
        const val LAUNCH_WAIT_MS = 5_000L
        const val COPY_CHOOSER_SHOWN = "copy_chooser_shown"
        /** Xiaomi's systems (MIUI/HyperOS: Xiaomi, Redmi, POCO); see [drag]. */
        val DROPS_SHELL_INPUT_ON_BACKGROUND: Boolean = runCatching {
            (android.os.Build.MANUFACTURER ?: "").lowercase(java.util.Locale.ROOT) in setOf("xiaomi", "redmi", "poco")
        }.getOrDefault(false)
        const val POLL_MS = 100L
        /** 设闹钟后等系统的下一个闹钟变,最多这么久、这么久看一次。 */
        const val ALARM_WAIT_MS = 3_000L
        const val ALARM_POLL_MS = 150L
        const val SYSTEM_ACTION_REQUEST = 0x5A
        /** 拖滚轮的时长:不短于节奏里的慢拖时长,松手时已经停住。 */
        const val WHEEL_DRAG_MS = 1_000L
        /** 慢拖拖不动时快划一下的时长(像人手划滚轮)。 */
        const val WHEEL_SWIPE_MS = 400L
        const val TYPE_ATTEMPTS = 2
        const val WEB_VIEW = "android.webkit.WebView"
        const val PASTE_WAIT_MS = 1_500L
        const val PASTE_MENU_MIN_HOLD_MS = 800L
        const val PASTE_MENU_WAIT_MS = 3_000L
        const val HINT_PASTE_UNAVAILABLE = "This field only receives real input (it needs a paste), but the clipboard could not be used safely, " +
            "so the text may only be displayed and the app may not have received it. Check that the app reacted (e.g. its save button became enabled) " +
            "before relying on it; if it did not, call hand_to_user so the user can type it."
        const val HINT_TAPPED_TO_FOCUS = "The element you gave is not a text field itself, so it was tapped first and the text went into the field that got focus after the tap (often a separate search page). Check which field holds your text before submitting."
        const val HINT_FOCUS_UNCONFIRMED = "The field did not confirm input focus after both focus and tap, so the text was written directly. Trust the readback verification, not the focus state."
        const val FOCUS_WAIT_MS = 2_000L
        const val SAME_FIELD_SIZE = 0.03
        val SEARCH_WORDS = listOf("搜索", "搜一搜", "查找", "search")
        const val HINT_READBACK_FROZEN = "The field keeps reporting the same text, so what was typed could not be read back; " +
            "but new text containing it appeared on the screen after typing (e.g. suggestions), so the app seems to have received it. Observe to check before submitting."
        const val HINT_SHARE_PICKER = "The system is asking which of the app's share screens to use (the screen lists them). " +
            "Tap the one the task needs (for a message, the one that sends to a contact or chat); do not share again."
        const val HINT_COLD_IGNORED = "coldIgnored: app has a task outside Mika's screen, so it was not restarted (that would wipe the user's state there). It was opened as-is; navigate back to its start screen yourself if needed."
        const val MAX_ANCESTORS = 8

        // Definição única em ScreenAccessibility (o contador síncrono usa a mesma máscara).
        const val IGNORED_EVENTS = ScreenAccessibility.IGNORED_EVENTS
    }
}

/** 桌面上能打开的 App(包名, 显示名),不含 Mika 自己;只用包管理器,不要内置助手和无障碍。 */
fun launchableApps(pm: android.content.pm.PackageManager, ownPackage: String): List<Pair<String, String>> {
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return pm.queryIntentActivities(launcher, 0)
        .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
        .filter { it.first != ownPackage }
        .distinctBy { it.first }
        .sortedBy { it.second }
}

