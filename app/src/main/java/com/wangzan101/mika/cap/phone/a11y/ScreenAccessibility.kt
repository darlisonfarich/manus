package com.wangzan101.mika.cap.phone.a11y

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.util.Log
import android.graphics.Path
import android.app.Notification
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.core.uistate.ScreenEvent
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Mika 的无障碍服务:操作和事件转给当前已连接实例,任务持有旧实例时也能在重连后恢复。 */
open class ScreenAccessibility : AccessibilityService() {

    private class DisplayEvent(val displayId: Int, val event: AccessibilityEvent)


    override fun onServiceConnected() {
        super.onServiceConnected()
        // 不少 App 把显示结果的文字控件标成「对无障碍不重要」,不读它们就看不到结果;配置文件里已声明,
        // 这里再按运行时补一次,防止系统沿用旧的服务配置
        serviceInfo?.let { info ->
            if (info.flags and AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS == 0) {
                info.flags = info.flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                serviceInfo = info
            }
        }
        _instance.value = this
        // 配对时读码、引导页打勾都看它;连上和断开各记一句,排查「明明开着却当没开」
        Log.i(TAG, "accessibility service connected")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Log.i(TAG, "accessibility service unbound")
        clearInstance()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearInstance()
        super.onDestroy()
    }

    private fun clearInstance() {
        inFlight?.finish?.invoke(false)
        inFlight = null
        synchronized(sessionGates) { while (sessionGates.isNotEmpty()) sessionGates.removeFirst().complete(Unit) }
        sessionHolds.set(0)
        _instance.compareAndSet(this, null)
        overlayHost?.closeAll()
        overlayHost = null
    }

    private var overlayHost: OverlayHost? = null

    /** 在用户屏幕上画浮层用的宿主(只在主线程用);服务断开时它加的窗口一起拆掉。 */
    fun overlays(): OverlayHost = overlayHost ?: OverlayHost(this).also { overlayHost = it }

    /** Open overlay windows right now, without creating a host just to measure. */
    fun overlayOpenCount(): Int = overlayHost?.openCount ?: 0

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (instance.value !== this) return
        // Build 80: o seq que invalida o cache de captura anda AQUI, síncrono, antes do retorno
        // de app negado e de qualquer tryEmit — coletor atrasado/descartado (DROP_OLDEST) não
        // segura mais a tela pré-mudança dentro do TTL (ver SyncEventCounter).
        syncEventSeq.onEvent(event.eventType)
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) windowChanges.tryEmit(Unit)
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED || event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            windowGeneration.incrementAndGet()
            // Build 89 (5 windows): bump only the event's display, so activity in one agent
            // window no longer invalidates every other window's verdict/capture cache.
            // Unknown display bumps the shared term every per-display generation includes.
            val d = displayOf(event)
            if (d == Display.INVALID_DISPLAY) unknownDisplayGeneration.incrementAndGet()
            else displayGenerations.computeIfAbsent(d) { java.util.concurrent.atomic.AtomicLong() }.incrementAndGet()
        }
        val app = application as? com.wangzan101.mika.MikaApp
        val access = app?.appAccess?.current()
        if (access != null && access.denial(event.packageName?.toString()) != null) return
        if (app != null && app.teachReady && app.teach.wantsEvents()) {
            val displayId = displayOf(event)
            if (displayId != Display.INVALID_DISPLAY) {
                com.wangzan101.mika.teach.TeachEvents.capture(event, displayId)?.let(app.teach::offer)
            }
        }
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED && notifications.subscriptionCount.value > 0) {
            val notification = event.parcelableData as? Notification
            val title = notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            val body = notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            val text = listOfNotNull(title, body).joinToString(" ").ifBlank { event.text.joinToString(" ") }
            notifications.tryEmit(ScreenEvent("notification", event.packageName?.toString(), text.take(2_000)))
        }
        // 没人订阅就不复制、不查屏号,事件很密
        if (events.subscriptionCount.value == 0) return
        val displayId = displayOf(event)
        if (displayId == Display.INVALID_DISPLAY) return
        // API 33 以下系统会在回调返回后回收事件对象,订阅方异步读取前先复制一份
        events.tryEmit(DisplayEvent(displayId, AccessibilityEvent(event)))
    }

    override fun onInterrupt() = Unit

    /** 指定屏上的窗口;该屏没有窗口(或不存在)时为空列表。 */
    fun windowsOn(displayId: Int): List<AccessibilityWindowInfo> =
        instance.value?.windowsOnAllDisplays?.get(displayId).orEmpty()

    /** 在指定屏上沿 [path] 做一次单指手势;完成返回 true,被取消或无法下发返回 false。 */
    suspend fun gesture(displayId: Int, path: Path, durationMs: Long): Boolean {
        return gesture(displayId, listOf(path), durationMs)
    }

    suspend fun gesture(displayId: Int, paths: List<Path>, durationMs: Long): Boolean =
        dispatch(displayId, paths.map { GestureDescription.StrokeDescription(it, 0, durationMs.coerceAtLeast(1)) })

    /** 在同一点上连点 [count] 下(一次手势里先后几笔):每下按住 [holdMs],两下之间隔 [gapMs]。 */
    suspend fun taps(displayId: Int, x: Float, y: Float, count: Int, holdMs: Long, gapMs: Long): Boolean {
        val at = Path().apply { moveTo(x, y) }
        return dispatch(displayId, (0 until count).map { i -> GestureDescription.StrokeDescription(at, i * (holdMs + gapMs), holdMs.coerceAtLeast(1)) })
    }

    private suspend fun dispatch(displayId: Int, strokes: List<GestureDescription.StrokeDescription>): Boolean {
        val service = instance.value ?: return false
        val gesture = GestureDescription.Builder()
            .setDisplayId(displayId)
            .apply { strokes.forEach(::addStroke) }
            .build()
        suspend fun send(): Boolean = suspendCancellableCoroutine { cont ->
            val done = AtomicBoolean(false)
            lateinit var finish: (Boolean) -> Unit
            finish = { ok ->
                if (done.compareAndSet(false, true)) {
                    service.clearInFlight(finish)
                    // Callback/resume exception must not escape after settle.
                    runCatching { if (cont.isActive) cont.resume(ok) }
                }
            }
            cont.invokeOnCancellation { service.cancelInFlightIf(finish) }
            val callback = object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription) = finish(true)
                override fun onCancelled(gestureDescription: GestureDescription) = finish(false)
            }
            if (!service.registerInFlight(InFlight(displayId, strokes.lastOrNull(), finish))) {
                finish(false); return@suspendCancellableCoroutine
            }
            val dispatched = try {
                service.dispatchGesture(gesture, callback, null)
            } catch (t: Throwable) {
                // Already settled (callback fired): never rethrow past settle.
                finish(false); false
            }
            if (!dispatched) finish(false)
        }
        // 注入是在用户屏幕上操作别的 App,不是操作 Mika 自己的浮层;所有单点、双击和拖动统一隔离
        return service.overlayHost?.passInjectedGesturesThrough { send() } ?: send()
    }

    // ---- Continuous (segmented) gesture session ----

    private class InFlight(
        val displayId: Int,
        val stroke: GestureDescription.StrokeDescription?,
        val finish: (Boolean) -> Unit,
    )

    @Volatile private var inFlight: InFlight? = null
    private val inFlightLock = Any()
    /** False if a gesture is already in flight: never overwrite it. */
    private fun registerInFlight(f: InFlight): Boolean = synchronized(inFlightLock) {
        if (inFlight != null) false else { inFlight = f; true }
    }
    /** Cancel-path only: the release stroke replaces the gesture it cancels. */
    private fun replaceInFlight(f: InFlight) = synchronized(inFlightLock) { inFlight = f }
    private fun clearInFlight(owner: Any) {
        // Only the finishing dispatch may clear its own slot; a newer segment
        // (e.g. the release dispatched by onCancelGesture) must not be erased
        // by the cancelled segment's late callback.
        synchronized(inFlightLock) {
            val cur = inFlight
            if (cur != null && cur.finish === owner) inFlight = null
        }
    }
    /** invokeOnCancellation: cancel only if [owner] is still the in-flight gesture. */
    private fun cancelInFlightIf(owner: Any) {
        val cur = synchronized(inFlightLock) { inFlight }
        if (cur != null && cur.finish === owner) onCancelGesture()
    }

    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val sessionHolds = AtomicInteger(0)
    private val sessionGates = ArrayDeque<CompletableDeferred<Unit>>()

    /** Number of continuous-gesture sessions currently holding overlay pass-through. */
    val continuousGestureSessionCount: Int get() = sessionHolds.get()

    /**
     * Begin a continuous session: holds [OverlayHost.passInjectedGesturesThrough]
     * (overlay windows non-touchable) across all segments until the matching
     * [endContinuousGestureSession], instead of toggling it per segment.
     * Suspends until isolation is actually applied. Pair every begin with one end.
     */
    /** Token owning one continuous session; [endContinuousGestureSession] frees only it. */
    class ContinuousSession internal constructor(
        internal val service: ScreenAccessibility,
        internal val gate: CompletableDeferred<Unit>,
    )

    suspend fun beginContinuousGestureSession(): ContinuousSession {
        val service = instance.value ?: this
        // overlays() (not overlayHost): creates the host so windows opened
        // mid-session are born isolated too.
        val host = service.overlays()
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        synchronized(service.sessionGates) { service.sessionGates.addLast(gate) }
        service.sessionHolds.incrementAndGet()
        service.sessionScope.launch {
            try {
                host.passInjectedGesturesThrough {
                    entered.complete(Unit)
                    gate.await()
                }
            } catch (t: Throwable) {
                entered.completeExceptionally(t)
            }
        }
        try {
            entered.await()
        } catch (t: Throwable) {
            // Cancelled/failed begin must not leak the hold or the gate.
            service.releaseSessionGate(gate)
            throw t
        }
        return ContinuousSession(service, gate)
    }

    private fun releaseSessionGate(gate: CompletableDeferred<Unit>) {
        val removed = synchronized(sessionGates) { sessionGates.remove(gate) }
        if (removed) sessionHolds.updateAndGet { (it - 1).coerceAtLeast(0) }
        gate.complete(Unit)
    }

    /** End exactly the session [token] owns; no-op if already ended/cleared. */
    fun endContinuousGestureSession(token: ContinuousSession) {
        token.service.releaseSessionGate(token.gate)
    }

    /**
     * Dispatch one segment of a continuous gesture, callback-style.
     * [onResult] runs exactly once: true on completion, false on cancellation
     * or when [dispatchGesture] itself refuses (returns false / no service).
     * With [willContinue]=true the finger stays down for the next segment,
     * which must start where this one ended. Overlay isolation is the
     * session's job (see [beginContinuousGestureSession]).
     */
    fun dispatchSegment(
        displayId: Int,
        path: Path,
        durationMs: Long,
        willContinue: Boolean,
        onResult: (Boolean) -> Unit,
    ) {
        val service = instance.value
        if (service == null) { onResult(false); return }
        val stroke = GestureDescription.StrokeDescription(
            path, 0, durationMs.coerceAtLeast(1), willContinue,
        )
        val gesture = GestureDescription.Builder()
            .setDisplayId(displayId)
            .addStroke(stroke)
            .build()
        val done = AtomicBoolean(false)
        lateinit var finish: (Boolean) -> Unit
        finish = { ok ->
            if (done.compareAndSet(false, true)) {
                service.clearInFlight(finish)
                runCatching { onResult(ok) }
            }
        }
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) = finish(true)
            override fun onCancelled(gestureDescription: GestureDescription) = finish(false)
        }
        if (!service.registerInFlight(InFlight(displayId, stroke, finish))) {
            finish(false); return
        }
        val dispatched = try {
            service.dispatchGesture(gesture, callback, null)
        } catch (t: Throwable) {
            finish(false); false
        }
        if (!dispatched) finish(false)
    }

    /**
     * Really cancel the gesture currently in flight (segment or plain dispatch):
     * dispatching a final non-continuing continuation of its stroke lifts the
     * finger and makes the system cancel the in-flight gesture, whose callback
     * then fires exactly once with false. If even that dispatch is refused,
     * the pending callback is fired with false directly. Returns false when
     * nothing is in flight.
     */
    fun onCancelGesture(): Boolean {
        val service = instance.value ?: return false
        val current = service.inFlight ?: return false
        val stroke = current.stroke
        if (stroke == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            current.finish(false)
            return true
        }
        val release = try {
            stroke.continueStroke(stroke.path, 0, 1, false)
        } catch (t: Throwable) {
            current.finish(false); return true
        }
        val gesture = GestureDescription.Builder()
            .setDisplayId(current.displayId)
            .addStroke(release)
            .build()
        val done = AtomicBoolean(false)
        lateinit var finishRelease: (Boolean) -> Unit
        finishRelease = { _ ->
            if (done.compareAndSet(false, true)) service.clearInFlight(finishRelease)
        }
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) = finishRelease(true)
            override fun onCancelled(gestureDescription: GestureDescription) = finishRelease(false)
        }
        service.replaceInFlight(InFlight(current.displayId, release, finishRelease))
        val dispatched = try {
            service.dispatchGesture(gesture, callback, null)
        } catch (t: Throwable) {
            false
        }
        if (!dispatched) {
            // System refused the release too: still settle the original
            // callback exactly once instead of leaving the caller hanging.
            finishRelease(false)
            current.finish(false)
        }
        return true
    }

    /**
     * Build 58: the service's own input method (Android 13+, flagInputMethodEditor). Text and editing keys go straight
     * into the field that holds input focus, with no clipboard and no helper. The caller checks that the focused field
     * is on its screen and is the one it means: the connection goes to whatever field holds focus. Null below
     * Android 13 or while no field is being edited.
     */
    fun inputConnection(): android.accessibilityservice.InputMethod.AccessibilityInputConnection? =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) null
        else runCatching { inputMethod?.takeIf { it.currentInputStarted }?.currentInputConnection }.getOrNull()

    /** 截一张用户屏幕(主屏)的结果:画面,或屏上有防截屏窗口,或截不到(错误码)。 */
    sealed interface MainShot {
        class Ok(val bitmap: Bitmap) : MainShot
        data object Secure : MainShot
        data class Failed(val code: Int) : MainShot
    }

    /**
     * 截一张主屏(用户看着的那块屏,包括 Mika 自己的浮层:要不要藏起来由调用方定)。系统限制两次截图至少隔一会儿,
     * 太快时等一秒再截一次。画面是软件位图(可以读像素、编码)。
     */
    suspend fun takeMainScreenshot(): MainShot {
        val first = screenshotOnce()
        if (first !is MainShot.Failed || first.code != ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) return first
        kotlinx.coroutines.delay(SCREENSHOT_INTERVAL_MS)
        return screenshotOnce()
    }

    private suspend fun screenshotOnce(): MainShot = suspendCancellableCoroutine { cont ->
        val service = instance.value
        if (service == null) {
            cont.resume(MainShot.Failed(ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS))
            return@suspendCancellableCoroutine
        }
        service.takeScreenshot(Display.DEFAULT_DISPLAY, service.mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val shot = runCatching {
                    result.hardwareBuffer.use { buffer ->
                        val hw = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return@runCatching null
                        hw.copy(Bitmap.Config.ARGB_8888, false).also { hw.recycle() }
                    }
                }.getOrNull()
                if (cont.isActive) cont.resume(shot?.let(MainShot::Ok) ?: MainShot.Failed(ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
            }

            override fun onFailure(errorCode: Int) {
                // 屏上有防截屏窗口:安卓 14 起有专门的错误码;更早的系统截出来是黑的,由调用方看画面判断
                val secure = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
                if (cont.isActive) cont.resume(if (secure) MainShot.Secure else MainShot.Failed(errorCode))
            }
        })
    }

    /**
     * 发生在指定屏上的无障碍事件。通道跨实例保留,只有当前连接的服务发布事件。
     */
    fun eventsFor(displayId: Int): Flow<AccessibilityEvent> =
        events.filter { it.displayId == displayId }.map { it.event }

    fun notificationEvents(): Flow<ScreenEvent> = notifications

    /** 窗口变了的信号(见 [windowChanges]);通道跨服务实例保留。 */
    fun windowChanges(): Flow<Unit> = windowChanges

    /**
     * 事件所在的屏。API 33 起事件自带屏号;更早的系统按事件的窗口号去各屏窗口里找,
     * 找不到(如没有窗口号的通知类事件)就丢弃。
     */
    private fun displayOf(event: AccessibilityEvent): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return event.displayId
        val windowId = event.windowId
        if (windowId == -1) return Display.INVALID_DISPLAY
        val all = windowsOnAllDisplays
        for (i in 0 until all.size()) {
            if (all.valueAt(i).any { it.id == windowId }) return all.keyAt(i)
        }
        return Display.INVALID_DISPLAY
    }

    companion object {
        private const val EVENT_BUFFER = 64
        /** 两次截图之间系统要求的间隔(安卓原版是一秒)。 */
        private const val SCREENSHOT_INTERVAL_MS = 1_000L

        // 保持热流:调用方用 UNDISPATCHED 先订阅再操作,不要因服务切换引入异步订阅窗口。
        // 事件只作观察用,订阅方处理不过来时丢最旧的,不阻塞系统回调
        private val events = MutableSharedFlow<DisplayEvent>(
            extraBufferCapacity = EVENT_BUFFER,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        /** 窗口变了(加上、拿掉、挪动,包括输入法弹出收起):只是个信号,订阅方自己去读窗口。 */
        private val windowChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        private val windowGeneration = java.util.concurrent.atomic.AtomicLong()

        /** 窗口每加上、拿掉、换页一次就加一(任何屏上的都算);只用来判断「窗口自上次以来变没变」,值本身没有含义。 */
        fun windowGeneration(): Long = windowGeneration.get()

        private val displayGenerations = java.util.concurrent.ConcurrentHashMap<Int, java.util.concurrent.atomic.AtomicLong>()
        private val unknownDisplayGeneration = java.util.concurrent.atomic.AtomicLong()

        /** Build 89: generation of ONE display (its own bumps + unknown-display bumps; both
         *  monotonic, so the sum strictly changes on any relevant event and never repeats).
         *  -1/unknown display = the global generation (conservative, old behaviour). */
        fun windowGeneration(displayId: Int): Long =
            if (displayId < 0) windowGeneration.get()
            else unknownDisplayGeneration.get() + (displayGenerations[displayId]?.get() ?: 0L)

        // 悬停、触摸探索、手势识别、无障碍焦点这些不是界面内容的变化
        const val IGNORED_EVENTS = AccessibilityEvent.TYPE_VIEW_HOVER_ENTER or AccessibilityEvent.TYPE_VIEW_HOVER_EXIT or
            AccessibilityEvent.TYPE_TOUCH_EXPLORATION_GESTURE_START or AccessibilityEvent.TYPE_TOUCH_EXPLORATION_GESTURE_END or
            AccessibilityEvent.TYPE_GESTURE_DETECTION_START or AccessibilityEvent.TYPE_GESTURE_DETECTION_END or
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START or AccessibilityEvent.TYPE_TOUCH_INTERACTION_END or
            AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED or AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED

        /**
         * Build 80: eventos relevantes desde o processo subir, contados síncronos no callback
         * (ver [SyncEventCounter]). É este contador que o cache de captura lê; o coletor
         * assíncrono da vigia não invalida mais nada.
         */
        private val syncEventSeq = SyncEventCounter(
            IGNORED_EVENTS, AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED,
        )

        fun eventSeq(): Long = syncEventSeq.get()
        private val notifications = MutableSharedFlow<ScreenEvent>(
            extraBufferCapacity = EVENT_BUFFER,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

        private const val TAG = "MikaA11y"
        private val _instance = MutableStateFlow<ScreenAccessibility?>(null)
        /** 已连接的服务实例;服务未开启或已断开时为 null。 */
        val instance: StateFlow<ScreenAccessibility?> = _instance.asStateFlow()
    }
}
