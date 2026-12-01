package com.wangzan101.mika.mcp

/**
 * The order in which an action is refused before anything runs or is journaled, shared by a single action and each
 * batch step: the physical phone first ([notReady]: locked, dark, accessibility off), then an opening on the agent
 * screen that cannot happen without the helper ([openRefusal], asked only for an [opening]), then the screen itself
 * ([screenRefusal]: protected surface, password field, black frame).
 *
 * The helper comes before the screen on purpose: without the helper the screen check can refuse too (a black frame
 * is the only secure-window signal left), and `needs_user` then hid the actionable `helper_absent`. Each check is
 * asked only when the earlier ones passed.
 */
internal object DirectPhonePreflight {
    suspend fun <T : Any> first(
        opening: Boolean,
        notReady: () -> T?,
        openRefusal: () -> T?,
        screenRefusal: suspend () -> T?,
    ): T? = notReady() ?: (if (opening) openRefusal() else null) ?: screenRefusal()
}
