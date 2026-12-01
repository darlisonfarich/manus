package com.wangzan101.mika.cap.phone.shell

import com.wangzan101.mika.shell.IMikaShell

/**
 * What [RoutedShell] needs from the app's own shell: the shell surface itself ([IMikaShell]) plus the facts only the
 * screen's owner can give — it holds the screen, the system still lists it, why the last creation was refused.
 * [InAppShell] is the real one. The seam exists so the routing decisions (re-attachment, the named fallback, the
 * rebuild budget) can be exercised on the JVM with a fake, since the real one's facts come from Android services.
 */
interface AppShell : IMikaShell {
    /** The app made [displayId] and still holds it. */
    fun holds(displayId: Int): Boolean

    /** Whether the display manager still lists [displayId] (`null` = could not ask); time-based, budget-capped. */
    fun listed(displayId: Int): Boolean?

    /** The rebuild budget is spent: unlisted screens are being kept instead of rebuilt (build 57, review M3). */
    fun rebuildCapped(): Boolean

    /** BACK can reach the agent display through the app alone right now. */
    fun canGoBack(displayId: Int): Boolean

    /** Why the last display creation was refused, as one fixed word; null when it was not refused. */
    val lastCreateRefusal: String?

    /** The app-owned creation's diagnostic fields (`kind`, `rung`, `set`), fixed vocabulary only. */
    fun createDiagnostics(): Map<String, String>
}
