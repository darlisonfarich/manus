package com.wangzan101.mika.cap.phone.display

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 用到时才建的虚拟屏:任务第一次打开 App、或第一次用系统命令、事件工具时由 [get] 建好,之后一直是同一块;纯对话的任务从头到尾不建。
 * [width]、[height] 是将要建的屏的尺寸,屏还没建时读屏用它们报尺寸。
 * 泛型只为让单元测试能换成假对象,产品里是 [LazyAgentDisplay]。
 *
 * Build 57: a display that died under the session (its helper is gone, the system dropped it, the shell no longer
 * holds it) must not stay "the" display: [unhealthy] says why (a fixed word, null while fine), [check] drops such a
 * display and [get] builds a new one. Without [unhealthy] the display is never replaced, as before.
 */
class LazyDisplay<T : Any>(
    override val width: Int,
    override val height: Int,
    private val unhealthy: (T) -> String? = { null },
    private val dispose: (T) -> Unit = {},
    private val create: suspend () -> T,
) : ScreenSlot<T> {
    private val lock = Mutex()
    @Volatile private var made: T? = null

    /** 已经建好的屏;还没建时为 null。不会去建。 */
    override val current: T? get() = made

    /** How many times a dead display was dropped, and the last cause word; for the link's log. */
    @Volatile var replaced: Int = 0
        private set
    @Volatile var lastCause: String? = null
        private set

    /**
     * Drops the display when it is dead: returns the cause word, or null when there is none or it is fine. Cheap
     * and non-suspending, so the link's maintenance loop can call it every pass. The next [get] builds a new one.
     */
    override fun check(): String? {
        val display = made ?: return null
        val cause = unhealthy(display) ?: return null
        synchronized(this) {
            if (made !== display) return null
            made = null
            replaced++
            lastCause = cause
        }
        runCatching { dispose(display) }
        return cause
    }

    /** 取屏,第一次调用时建(或上一块已死时重建);建失败抛出,下次再调会重试。 */
    override suspend fun get(): T {
        check()
        return made ?: lock.withLock { made ?: create().also { made = it } }
    }

    override fun all(): List<T> = listOfNotNull(made)
}

typealias LazyAgentDisplay = LazyDisplay<AgentSurface>

/**
 * Where a session's screen lives, as the reader sees it: the screen in use now ([current], built by [get]), and
 * every screen it holds ([all], released when the session ends). One lazily made screen ([LazyDisplay]) or the
 * agent's set of windows ([AgentWindows], build 60).
 */
interface ScreenSlot<T : Any> {
    val width: Int
    val height: Int
    /** The screen in use now; null before it is made. Never makes one. */
    val current: T?
    /** Drops the screen in use when it is dead and says why (null when fine); the next [get] makes a new one. */
    fun check(): String?
    /** The screen in use, made on first use. */
    suspend fun get(): T
    /** Every screen held now (the session releases them when it ends). */
    fun all(): List<T>
}

typealias AgentScreenSlot = ScreenSlot<AgentSurface>
