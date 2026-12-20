package com.wangzan101.mika.mcp

/**
 * Classifies a direct-host app launch BEFORE the durable PENDING audit marker.
 *
 * Build 89 (owner's order): an app in use on the owner's main screen never
 * blocks opening it in the agent's window — no app_in_use_by_user, no
 * presence-unknown fail-closed. What still blocks is only another executor's
 * reservation / another agent display holding the app (app_busy), so two
 * agent windows never fight over one task.
 */
internal object DirectPhoneLaunchPreflight {
    fun blockedCause(
        reservedByOther: Boolean,
        agentDisplay: Int,
        ourDisplay: Int?,
    ): String? = when {
        reservedByOther -> "app_busy"
        agentDisplay >= 0 && agentDisplay != ourDisplay -> "app_busy"
        else -> null
    }
}
