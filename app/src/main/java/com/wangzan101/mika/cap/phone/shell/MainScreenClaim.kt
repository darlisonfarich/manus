package com.wangzan101.mika.cap.phone.shell

/**
 * Build 89: what to do with this app's tasks on the owner's screen (display 0) before opening it on the agent's window.
 * There is no refusal any more: a task the owner is using is MOVED to the agent's window with its state intact, and a
 * task only sitting in the background is closed (as a swipe in recents would) so the app opens fresh there.
 *
 * "In use" is decided only here, from the task list the system gives the helper (IActivityTaskManager.getTasks,
 * most recent first). A task counts as this app's when its base activity is this copy of the app ([Row.base]), or when
 * only its top activity is ([Row.top]: another app's task showing this app's screen, a share sheet in the Gallery).
 * A base task is moved, never closed, when:
 *  - it is visible on the owner's screen (TaskInfo.isVisible), or, on systems whose TaskInfo has no isVisible,
 *    it is the task at the top of the owner's screen;
 *  - the owner used it a moment ago ([RECENT_MS], TaskInfo.lastActiveTime).
 * Playing media alone does NOT drag an old background task over: only visible/recent tasks move, the rest close
 * (the player is reached without its screen, via the audio route).
 * Build 90: a home/launcher task ([Row.protectedHome]) is NEVER moved or closed — stealing it leaves the owner
 * without a home screen. It counts as in use, so a cold restart degrades to warm and the start guard refuses.
 * Any other base task is background and is closed. A task that only shows this app on top belongs to another app:
 * it is neither moved nor closed, but it still counts as in use ([inUse], e.g. a cold restart degrades to warm).
 */
data class MainScreenClaim(val moveTaskIds: List<Int>, val closeTaskIds: List<Int>, val inUse: Boolean) {

    /**
     * One task on the owner's screen, in the system's order (index 0 = most recent / top). [idleMs]: time since the owner
     * last had it in front (null when unknown, or for a task the agent itself left there).
     */
    data class Row(val taskId: Int, val base: Boolean, val top: Boolean, val visible: Boolean?, val idleMs: Long? = null, val protectedHome: Boolean = false)

    companion object {
        /** How long after the owner last had the app in front its task is moved instead of closed. */
        const val RECENT_MS = 120_000L

        /** [playing]: this copy of the app has a media session playing on the owner's side. */
        fun decide(rows: List<Row>, playing: Boolean = false): MainScreenClaim {
            val mine = rows.withIndex().filter { it.value.base || it.value.top }
            // [playing] is deliberately not a move reason on its own (see class doc).
            fun inUse(index: Int, row: Row) =
                (row.visible ?: (index == 0)) || (row.idleMs != null && row.idleMs in 0 until RECENT_MS)
            val move = mine.filter { (index, row) -> row.base && !row.protectedHome && inUse(index, row) }.map { it.value.taskId }
            val close = mine.filter { (index, row) -> row.base && !row.protectedHome && !inUse(index, row) }.map { it.value.taskId }
            // inUse (cold-restart guard) still counts playing: never force-stop a playing app, even if its old task closes.
            return MainScreenClaim(move, close, inUse = mine.any { (index, row) -> row.protectedHome || inUse(index, row) } || (playing && mine.isNotEmpty()))
        }
    }
}
