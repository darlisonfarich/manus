package com.wangzan101.mika.cap.phone.display

/**
 * The agent's own windows (build 60): up to [max] virtual screens, like a copy of the phone inside the agent, invisible
 * to the owner. One is the principal window, the one the agent works in now (reads, screenshots, taps and keys go to
 * it); the others are held behind, keeping the apps opened there alive.
 *
 * Opening an app ([prepareOpen]) picks the window before the opening: an app already held in a window brings that
 * window to the front instead of opening again; otherwise the principal window takes it when it has no app yet, or a
 * new window is made in front. When all [max] are taken, the oldest window behind gives way to the new one.
 *
 * The choice is provisional until [settleOpen] says whether the app really opened (the opening can still be refused
 * after the choice: an app blocked by the owner, an approval denied, a screen the system refused). Only an opening that
 * happened releases the oldest window (its apps close with it); one that did not drops the new window and leaves every
 * window as it was. A choice left unsettled (refused before it reached the launch) counts as not opened at the next
 * [prepareOpen].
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
    /**
     * Turns a window's screen on (the principal one) or off (a window behind: no frames copied, nothing composed where
     * possible), so the windows behind hold their apps without costing the phone.
     */
    private val activate: (T, Boolean) -> Unit = { _, _ -> },
    /**
     * Build 68 (review B, item 1): a cause word for which a window behind is rebuilt in place, keeping its app (its screen
     * was only of the wrong kind, and the session moves its apps to the new one), instead of being dropped from the set.
     */
    private val rebuiltInPlace: (String) -> Boolean = { false },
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

    /** [user]: which version of [app] the window holds (build 68: the owner's normal one or a copy), null when unknown. */
    private class Window<T : Any>(val slot: LazyDisplay<T>, var app: String?, var user: Int? = null)

    /** An opening chosen but not settled yet: what to undo or to finish (see [settleOpen]). */
    private class Pending<T : Any>(val made: Window<T>?, val labeled: Window<T>?, val oldest: Window<T>?)

    private val lock = Any()
    /** Front first: [0] is the principal window, then the ones behind, most recently used first. */
    private val windows = ArrayList<Window<T>>()
    private var pending: Pending<T>? = null

    private fun principal(): Window<T> = synchronized(lock) {
        windows.firstOrNull() ?: Window(newSlot(), null).also { windows.add(it) }
    }

    override val current: T? get() = synchronized(lock) { windows.firstOrNull()?.slot?.current }

    override suspend fun get(): T = principal().slot.get().also { activeOnly() }

    /** The principal window's screen on, every other one off (see [activate]). */
    private fun activeOnly() {
        val (front, behind) = synchronized(lock) { windows.firstOrNull()?.slot?.current to windows.drop(1).mapNotNull { it.slot.current } }
        behind.forEach { screen -> runCatching { activate(screen, false) } }
        front?.let { screen -> runCatching { activate(screen, true) } }
    }

    override fun all(): List<T> = synchronized(lock) { windows.mapNotNull { it.slot.current } }

    /**
     * The principal window's screen when it died (its slot rebuilds it on next use) says why. A window behind whose
     * screen died is dropped from the set: its apps are gone with it.
     */
    override fun check(): String? {
        val (front, behind) = synchronized(lock) { windows.firstOrNull() to windows.drop(1) }
        val dead = behind.filter { w -> w.slot.check()?.let { !rebuiltInPlace(it) } == true }
        if (dead.isNotEmpty()) {
            synchronized(lock) { windows.removeAll(dead.toSet()) }
            note()
        }
        return front?.slot?.check().also { activeOnly() }
    }

    /** The apps held, principal first (null = a window with no app yet). */
    val apps: List<String?> get() = synchronized(lock) { windows.map { it.app } }

    /** Build 68: the apps held with their version's user (null = unknown), principal first; only windows with an app. */
    val held: List<Pair<String, Int?>> get() = synchronized(lock) { windows.mapNotNull { w -> w.app?.let { it to w.user } } }

    private fun label(w: Window<T>): String = w.app?.let { app -> w.user?.let { "$app@u$it" } ?: app } ?: "vazia"

    /** Picks the window [app] opens in, before the opening (see the class comment); [settleOpen] makes it final. */
    fun prepareOpen(app: String, user: Int? = null): Placement {
        settleOpen(opened = false) // a choice never settled was refused before it reached the launch
        val placement = synchronized(lock) {
            // Build 68: the owner's normal version and a copy of the same app are two tasks, so two windows.
            val held = windows.indexOfFirst { it.app == app && it.user == user }
            when {
                held == 0 -> Placement.InFront
                held > 0 -> {
                    windows.add(0, windows.removeAt(held))
                    Placement.BroughtToFront
                }
                windows.firstOrNull()?.app == null && windows.isNotEmpty() -> {
                    windows[0].app = app
                    windows[0].user = user
                    pending = Pending(made = null, labeled = windows[0], oldest = null)
                    Placement.FirstInWindow
                }
                else -> {
                    // The oldest window behind stays until the opening happened (see [settleOpen]).
                    val oldest = if (windows.size >= max) windows.last() else null
                    val made = Window(newSlot(), app, user)
                    windows.add(0, made)
                    pending = Pending(made = made, labeled = null, oldest = oldest)
                    oldest?.let { Placement.Rotated(it.app) } ?: Placement.NewWindow
                }
            }
        }
        if (placement != Placement.InFront) note()
        activeOnly()
        return placement
    }

    /**
     * The opening chosen by [prepareOpen] happened ([opened]) or not. Happened: the oldest window behind, if one gave way,
     * is released now. Did not: the new window is dropped (its screen released if it was made) and the principal window
     * that had no app gets none, so every window is as it was. Nothing pending: nothing to do.
     */
    fun settleOpen(opened: Boolean) {
        val toRelease = synchronized(lock) {
            val p = pending ?: return
            pending = null
            if (opened) {
                p.oldest?.takeIf { windows.remove(it) }
            } else {
                p.labeled?.app = null
                p.labeled?.user = null
                p.made?.takeIf { windows.remove(it) }
            }
        }
        toRelease?.slot?.current?.let { screen -> runCatching { release(screen) } }
        if (toRelease != null || !opened) note()
        activeOnly()
    }

    /**
     * Build 64: [app] left its window for the owner's screen (handed over): the window stays, empty, and a later opening of
     * [app] in the agent opens it again instead of bringing forward a window that no longer holds it.
     */
    fun forget(app: String) {
        val changed = synchronized(lock) { windows.filter { it.app == app }.onEach { it.app = null; it.user = null }.isNotEmpty() }
        if (changed) note()
    }

    /**
     * Build 89 (close_app executor_error, 99/Spotify): the window a close/holds/screenOf for [app]/[user] means.
     * Opening labels the window with the resolved user (own user when the caller omitted it), while close_app's
     * omitted user arrives as null — exact matching then said app_not_in_agent_windows for an app visibly held.
     * So null means the agent's own version: a window labeled null or user 0. Provenance fallback: when exactly
     * one window holds [app] (the agent opened that copy, e.g. agentUses copy 999), null means that window —
     * closing where the agent opened. With several copies held and none own/null, null is ambiguous: no match,
     * the caller must name the user. An explicit [user] still matches only that copy (or an unlabeled window
     * when it is the only one holding [app]).
     */
    private fun indexOfHeld(app: String, user: Int?): Int {
        val exact = windows.indexOfFirst { it.app == app && it.user == user }
        if (exact >= 0) return exact
        if (user == null) {
            val own = windows.indexOfFirst { it.app == app && it.user == 0 }
            if (own >= 0) return own
        }
        val candidates = windows.indices.filter { windows[it].app == app }
        if (candidates.size == 1 && (user == null || windows[candidates[0]].user == null)) return candidates[0]
        return -1
    }

    /** Build 89: the user of the window [indexOfHeld] resolves to (null = unlabeled or not held); the host closes/checks that copy. */
    fun resolvedUser(app: String, user: Int?): Int? = synchronized(lock) {
        indexOfHeld(app, user).takeIf { it >= 0 }?.let { windows[it].user }
    }

    /** Build 74: the screen of the window holding [app] in [user] (null = own version, see [indexOfHeld]), if any. */
    fun screenOf(app: String, user: Int?): T? = synchronized(lock) {
        indexOfHeld(app, user).takeIf { it >= 0 }?.let { windows[it].slot.current }
    }

    /** Build 74: [app] in [user] is held in one of the windows (null user: own version, see [indexOfHeld]). */
    fun holds(app: String, user: Int?): Boolean = synchronized(lock) { indexOfHeld(app, user) >= 0 }

    /**
     * Build 74 (phone.close_app): the window holding [app] in [user] leaves the set and its screen is released, which
     * destroys whatever was left on it; every other window and its app stays. When it was the principal window, the most
     * recently used one behind becomes the principal (a set left empty makes a new principal window on next use). An
     * opening still unsettled is settled as not opened first, as [prepareOpen] does. False when no window holds it.
     */
    fun close(app: String, user: Int?): Boolean {
        settleOpen(opened = false)
        val gone = synchronized(lock) {
            val i = indexOfHeld(app, user)
            if (i < 0) null else windows.removeAt(i)
        } ?: return false
        gone.slot.current?.let { screen -> runCatching { release(screen) } }
        note()
        activeOnly()
        return true
    }

    private fun note() {
        val labels = synchronized(lock) { windows.map(::label) }
        runCatching {
            log("link: windows principal=${labels.firstOrNull() ?: "vazia"} fundo=${labels.drop(1).joinToString(",").ifEmpty { "-" }} (${labels.size}/$max)")
        }
    }
}
