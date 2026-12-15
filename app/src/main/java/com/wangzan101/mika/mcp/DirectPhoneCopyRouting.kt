package com.wangzan101.mika.mcp

/**
 * Build 68 (pre-mortem of 05/12, item 1; per-app choice of 06/12): which copy of an app an opening in the agent's window
 * uses. Decided here, in code, and never left to the Muse remembering a parameter: the owner chooses per app
 * ([AgentAppVersion]). An app set to [AgentAppVersion.Copy] that has another copy (dual apps, work profile) is opened in
 * that copy, and the owner's own copy is never opened in the agent's window (it opens only on the owner's screen, with
 * target main). That keeps the build 68 rule "close the app's background task before opening" away from the owner's own
 * app. An app set to [AgentAppVersion.Normal] (the default for every app but WhatsApp) opens the owner's own version:
 * asking for its copy is refused with [NORMAL_CHOSEN], so the Muse is told which version to use.
 *
 * [copies] are the users of this package's listed copies, or null when they cannot be read now (no helper: the app alone
 * cannot see other users; or the helper could not list users or packages). For an app on its copy, null fails closed
 * (review A item 1, review B item 8) when the helper answers or the package was seen with a copy before: unknown is never
 * "no copy", since opening the owner's copy would also close its background task. Without the helper, an app never seen
 * with a copy opens as before. [known] are the packages seen with a copy before (kept across restarts), so a copy that is
 * listed no more (its user stopped) reads as [UNAVAILABLE] and not as "this app has no copy".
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
    const val UNREADABLE = "copy_list_unreadable"
    const val NORMAL_CHOSEN = "normal_version_chosen"

    fun route(
        version: AgentAppVersion, pkg: String, user: Int?, ownUser: Int, copies: List<Int>?, known: Set<String>, helperUp: Boolean = false,
    ): Route = if (version == AgentAppVersion.Normal) normal(user, ownUser, copies, helperUp) else copy(pkg, user, ownUser, copies, known, helperUp)

    /** The owner's own version: the app's own copy opens; another copy is refused, saying which one to use. */
    private fun normal(user: Int?, ownUser: Int, copies: List<Int>?, helperUp: Boolean): Route = when {
        user == null || user == ownUser -> Route.Open(null)
        copies == null -> Route.Refuse(if (helperUp) UNREADABLE else NEEDS_HELPER)
        user in copies -> Route.Refuse(NORMAL_CHOSEN)
        else -> Route.Refuse(NOT_FOUND)
    }

    private fun copy(pkg: String, user: Int?, ownUser: Int, copies: List<Int>?, known: Set<String>, helperUp: Boolean): Route {
        if (copies == null) return when {
            user != null -> Route.Refuse(if (helperUp) UNREADABLE else NEEDS_HELPER)
            // The helper answers but the list failed: unknown, refused. No helper: only a package seen with a copy before is
            // refused; another app opens as it would with no copy, on the app's own screen.
            helperUp -> Route.Refuse(UNREADABLE)
            pkg in known -> Route.Refuse(NEEDS_HELPER)
            else -> Route.Open(null)
        }
        // Review A, item 9: the owner's own copy is reserved only for an app that has another copy (the calculator is not).
        if (user == ownUser) return if (copies.isNotEmpty()) Route.Refuse(MAIN_RESERVED) else Route.Open(null)
        if (user != null) return if (user in copies) Route.Open(user) else Route.Refuse(NOT_FOUND)
        return when {
            copies.size == 1 -> Route.Open(copies.single())
            copies.size > 1 -> Route.Refuse(CHOICE_REQUIRED)
            pkg in known -> Route.Refuse(UNAVAILABLE)
            else -> Route.Open(null)
        }
    }

    /**
     * Build 78 (owner, 15/12): an opening on the owner's own screen. Both versions work there: an explicit [user]
     * is respected as asked (the owner may want either Muse in front of him), and with no [user] the version the
     * agent uses opens — for an app set to its copy that is the copy, never the owner's normal one by accident
     * ("voltar pro nosso chat" opened Sam's Muse because main always meant user 0). Unknown copies fail closed
     * only when the copy is what would open; the normal version needs no helper to be itself. A copy that was
     * seen before ([known]) but is listed no more is [UNAVAILABLE], never a silent fall back to user 0 — on the
     * owner's screen that fallback is exactly the other Muse (critic, build 78, hole A), same as [route].
     */
    fun routeMain(
        version: AgentAppVersion, pkg: String, user: Int?, ownUser: Int, copies: List<Int>?,
        known: Set<String> = emptySet(), helperUp: Boolean = false,
    ): Route = when {
        user != null && user != ownUser -> when {
            copies == null -> Route.Refuse(if (helperUp) UNREADABLE else NEEDS_HELPER)
            user in copies -> Route.Open(user)
            else -> Route.Refuse(NOT_FOUND)
        }
        user == ownUser -> Route.Open(null)
        version == AgentAppVersion.Normal -> Route.Open(null)
        copies == null -> Route.Refuse(if (helperUp) UNREADABLE else NEEDS_HELPER)
        copies.size == 1 -> Route.Open(copies.single())
        copies.size > 1 -> Route.Refuse(CHOICE_REQUIRED)
        pkg in known -> Route.Refuse(UNAVAILABLE)
        else -> Route.Open(null)
    }

    /**
     * Build 78 (critic, hole B): whether an opening is copy-routed at all. The virtual session routes every
     * opening; the main-screen session (screen=main) routes an opening whose destination is the owner's
     * screen (target main) too — before, it returned unrouted and a launch with no user opened user 0 there.
     * Two named modes on the wire: target main = the owner's screen, target virtual = the agent's window.
     */
    fun routes(sessionMain: Boolean, targetMain: Boolean): Boolean = !sessionMain || targetMain

    /** The user to name in a refusal, so the Muse is told which version to open: the copy for [MAIN_RESERVED], none otherwise. */
    fun hintUser(code: String, copies: List<Int>?): Int? = if (code == MAIN_RESERVED) copies?.singleOrNull() else null
}
