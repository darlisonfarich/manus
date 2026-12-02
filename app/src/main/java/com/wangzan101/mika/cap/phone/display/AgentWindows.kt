package com.wangzan101.mika.cap.phone.display

/**
 * The agent's own windows (build 60): up to [max] virtual screens, like a copy of the phone inside the agent, invisible
 * to the owner. One is the principal window, the one the agent works in now (reads, screenshots, taps and keys go to
 * it); the others are held behind, keeping the apps opened there alive.
 *
 * Opening an app ([prepareOpen]) picks the window before the opening: an app already held in a window brings that
 * window to the front instead of opening again; otherwise the principal window takes it when it has no app yet, or a
 * new window is made in front. When all [max] are taken, the oldest window behind is released (its apps close with it)
 * and a new one takes its place.
 *
 * Each window is a [LazyDisplay] made by [newSlot]: its screen is built on first use and rebuilt when it dies, like the
 * single screen before. [release] frees a window's screen when it leaves the set. Thread-safe.
 */
class AgentWindows<T : Any>(
    private val max: Int,
    override val width: Int,
    override val height: Int,
    private val newSlot: () -> LazyDisplay<T>,
    private val release: (T) -> Unit,
    private val log: (String) -> Unit = {},
) : ScreenSlot<T> {
    init {
        require(max >= 1) { "at least one window" }
    }

    /** What [prepareOpen] did, for the log and the tests. */
    sealed interface Placement {
        /** The app is in the principal window already. */
        data object InFront : Placement
        /** The app was held behind: its window is the principal one now. */
        data object BroughtToFront : Placement
        /** The principal window had no app yet and takes this one. */
        data object FirstInWindow : Placement
        /** A new window was made in front. */
        data object NewWindow : Placement
        /** All windows were taken: the oldest behind (holding [released]) was released for a new one. */
        data class Rotated(val released: String?) : Placement
    }

    private class Window<T : Any>(val slot: LazyDisplay<T>, var app: String?)

    private val lock = Any()
    /** Front first: [0] is the principal window, then the ones behind, most recently used first. */
    private val windows = ArrayList<Window<T>>()

    private fun principal(): Window<T> = synchronized(lock) {
        windows.firstOrNull() ?: Window(newSlot(), null).also { windows.add(it) }
    }

    override val current: T? get() = synchronized(lock) { windows.firstOrNull()?.slot?.current }

    override suspend fun get(): T = principal().slot.get()

    override fun all(): List<T> = synchronized(lock) { windows.mapNotNull { it.slot.current } }

    /**
     * The principal window's screen when it died (its slot rebuilds it on next use) says why. A window behind whose
     * screen died is dropped from the set: its apps are gone with it.
     */
    override fun check(): String? {
        val (front, behind) = synchronized(lock) { windows.firstOrNull() to windows.drop(1) }
        val dead = behind.filter { it.slot.check() != null }
        if (dead.isNotEmpty()) {
            synchronized(lock) { windows.removeAll(dead.toSet()) }
            note()
        }
        return front?.slot?.check()
    }

    /** The apps held, principal first (null = a window with no app yet). */
    val apps: List<String?> get() = synchronized(lock) { windows.map { it.app } }

    /** Picks the window [app] opens in, before the opening (see the class comment). */
    fun prepareOpen(app: String): Placement {
        var released: Window<T>? = null
        val placement = synchronized(lock) {
            val held = windows.indexOfFirst { it.app == app }
            when {
                held == 0 -> Placement.InFront
                held > 0 -> {
                    windows.add(0, windows.removeAt(held))
                    Placement.BroughtToFront
                }
                windows.firstOrNull()?.app == null && windows.isNotEmpty() -> {
                    windows[0].app = app
                    Placement.FirstInWindow
                }
                else -> {
                    if (windows.size >= max) released = windows.removeAt(windows.lastIndex)
                    windows.add(0, Window(newSlot(), app))
                    released?.let { Placement.Rotated(it.app) } ?: Placement.NewWindow
                }
            }
        }
        released?.slot?.current?.let { screen -> runCatching { release(screen) } }
        if (placement != Placement.InFront) note()
        return placement
    }

    private fun note() {
        val held = apps
        val front = held.firstOrNull()
        runCatching {
            log("link: windows principal=${front ?: "vazia"} fundo=${held.drop(1).joinToString(",") { it ?: "vazia" }.ifEmpty { "-" }} (${held.size}/$max)")
        }
    }
}
