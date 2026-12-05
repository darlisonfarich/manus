package com.wangzan101.mika.mcp

/**
 * Build 68 (pre-mortem of 05/12, item 1): which copy of an app an opening in the agent's window uses. Decided here, in
 * code, and never left to the Muse remembering a parameter: with the owner's switch "o agente usa só a cópia" on, an app
 * that has another copy (dual apps, work profile) is opened in that copy, and the owner's own copy is never opened in the
 * agent's window (it opens only on the owner's screen, with target main). That keeps the build 68 rule "close the app's
 * background task before opening" away from the owner's own app.
 *
 * [copies] are the users of this package's listed copies, or null when they cannot be read now (no helper: the app alone
 * cannot see other users). [known] are the packages seen with a copy before (kept across restarts), so a lost helper
 * reads as [NEEDS_HELPER] and not as "this app has no copy".
 */
internal object DirectPhoneCopyRouting {
    sealed class Route {
        /** Open with [user] (null = the app's own copy). */
        data class Open(val user: Int?) : Route()
        data class Refuse(val code: String) : Route()
    }

    const val NEEDS_HELPER = "copy_needs_helper"
    const val NOT_FOUND = "copy_not_found"
    const val UNAVAILABLE = "copy_unavailable"
    const val CHOICE_REQUIRED = "copy_choice_required"
    const val MAIN_RESERVED = "main_copy_reserved"

    fun route(copyOnly: Boolean, pkg: String, user: Int?, ownUser: Int, copies: List<Int>?, known: Set<String>): Route {
        if (copyOnly && user == ownUser) return Route.Refuse(MAIN_RESERVED)
        if (copies == null) return when {
            user != null -> Route.Refuse(NEEDS_HELPER)
            copyOnly && pkg in known -> Route.Refuse(NEEDS_HELPER)
            else -> Route.Open(null)
        }
        if (user != null) return if (user in copies) Route.Open(user) else Route.Refuse(NOT_FOUND)
        if (!copyOnly) return Route.Open(null)
        return when {
            copies.size == 1 -> Route.Open(copies.single())
            copies.size > 1 -> Route.Refuse(CHOICE_REQUIRED)
            pkg in known -> Route.Refuse(UNAVAILABLE)
            else -> Route.Open(null)
        }
    }
}
