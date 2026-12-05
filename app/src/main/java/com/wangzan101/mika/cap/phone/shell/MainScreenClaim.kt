package com.wangzan101.mika.cap.phone.shell

/**
 * Build 68: what to do with this app's tasks on the owner's screen (display 0) before opening it on the agent's window.
 *
 * "In use" is decided only here, from the task list the system gives the helper (IActivityTaskManager.getTasks,
 * most recent first). A task counts as this app's when its base activity is this copy of the app ([Row.base]), or when
 * only its top activity is ([Row.top]: another app's task showing this app's screen, a share sheet in the Gallery).
 * In use, and the agent never touches the owner's screen (the launch answers app_in_use_by_user), when:
 *  - one of these tasks is visible on the owner's screen (TaskInfo.isVisible), or, on systems whose TaskInfo has no
 *    isVisible, is the task at the top of the owner's screen ([IN_USE_VISIBLE]);
 *  - the owner used one of them a moment ago ([RECENT_MS], TaskInfo.lastActiveTime; review B, item 3: the owner who left
 *    a login for ten seconds to copy a code) ([IN_USE_RECENT]);
 *  - the app is playing media on the owner's side and has a task there ([IN_USE_PLAYING]; review B, item 4: music or
 *    navigation in the background stops when its task is closed).
 *
 * Not in use → its tasks on the owner's screen are only in the background (in recents, behind what the owner sees).
 * The owner agreed that these may be closed, the same as swiping them away in recents, so the app opens fresh on the
 * agent's window instead of the system pulling the owner's old task over. Only tasks whose base activity is this app
 * are closed: a task that only shows this app on top belongs to another app and is left alone (review B, item 2).
 */
sealed class MainScreenClaim {
    data class InUse(val why: String) : MainScreenClaim()
    data class Free(val closeTaskIds: List<Int>) : MainScreenClaim()

    /**
     * One task on the owner's screen, in the system's order (index 0 = most recent / top). [idleMs]: time since the owner
     * last had it in front (null when unknown, or for a task the agent itself left there).
     */
    data class Row(val taskId: Int, val base: Boolean, val top: Boolean, val visible: Boolean?, val idleMs: Long? = null)

    companion object {
        const val IN_USE_VISIBLE = "visible"
        const val IN_USE_RECENT = "recent"
        const val IN_USE_PLAYING = "playing"
        /** How long after the owner last had the app in front it still counts as theirs. */
        const val RECENT_MS = 120_000L

        /** [playing]: this copy of the app has a media session playing on the owner's side. */
        fun decide(rows: List<Row>, playing: Boolean = false): MainScreenClaim {
            val mine = rows.withIndex().filter { it.value.base || it.value.top }
            if (mine.any { (index, row) -> row.visible ?: (index == 0) }) return InUse(IN_USE_VISIBLE)
            if (mine.any { (_, row) -> row.idleMs != null && row.idleMs in 0 until RECENT_MS }) return InUse(IN_USE_RECENT)
            if (playing && mine.isNotEmpty()) return InUse(IN_USE_PLAYING)
            return Free(mine.filter { it.value.base }.map { it.value.taskId })
        }
    }
}
