package com.wangzan101.mika.cap.phone.shell

/**
 * Build 68: what to do with this app's tasks on the owner's screen (display 0) before opening it on the agent's window.
 *
 * "In use" is decided only here, from the task list the system gives the helper (IActivityTaskManager.getTasks,
 * most recent first): a task of this copy of the app that is visible on the owner's screen (TaskInfo.isVisible), or,
 * on systems whose TaskInfo has no isVisible, the task at the top of the owner's screen. In use → the agent never
 * touches the owner's screen and the launch answers app_in_use_by_user.
 *
 * Not in use → its tasks on the owner's screen are only in the background (in recents, behind what the owner sees).
 * The owner agreed that these may be closed, the same as swiping them away in recents, so the app opens fresh on the
 * agent's window instead of the system pulling the owner's old task over (or leaving it behind on the owner's screen).
 */
sealed class MainScreenClaim {
    object InUse : MainScreenClaim()
    data class Free(val closeTaskIds: List<Int>) : MainScreenClaim()

    /** One task on the owner's screen, in the system's order (index 0 = most recent / top). */
    data class Row(val taskId: Int, val sameCopy: Boolean, val visible: Boolean?)

    companion object {
        fun decide(rows: List<Row>): MainScreenClaim {
            val mine = rows.withIndex().filter { it.value.sameCopy }
            if (mine.any { (index, row) -> row.visible ?: (index == 0) }) return InUse
            return Free(mine.map { it.value.taskId })
        }
    }
}
