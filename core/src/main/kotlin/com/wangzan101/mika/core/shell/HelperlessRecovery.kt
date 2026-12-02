package com.wangzan101.mika.core.shell

/**
 * Build 57 — "mãos sem ajudante": the pure decisions behind how much the link can do with its hands when the optional
 * helper (the shell-uid process) is not there. Nothing in here touches Android; the app-side shell only supplies the
 * facts (is the helper up, did it take over the screen, is the screen alive) and acts on the verdicts.
 *
 * Every word these objects produce follows the diagnostics vocabulary (`[a-z_]{1,40}` words, numbers up to three
 * digits), so none of it can carry screen content, addresses or error text.
 *
 * What was tried and dropped (build 56 and the first half of 57): opening an app on the app's own virtual screen without
 * the helper, through three launch routes. The screen is public but not trusted, and Android then only starts another
 * app's activity on it when that app allows embedding (or the caller holds ACTIVITY_EMBEDDING). No route gets around
 * that, so there is none here: without the helper opening a new app is refused at once, by name.
 */

/**
 * How much of the hands the link has right now, the three words the diagnostics show.
 *
 *  - [Complete] (`completas`): the helper is up and has taken over the app's screen: open, tap, read, capture.
 *  - [Partial] (`parciais`): no helper, or one that has not taken the screen over yet. Tap, read and capture work on the
 *    apps already open on the app's screen (accessibility with the display id; the app's own capture). Opening a NEW app
 *    is the one operation missing.
 *  - [Absent] (`ausentes`): not even the app's own screen is standing.
 */
enum class Hands(val word: String) {
    Complete("completas"),
    Partial("parciais"),
    Absent("ausentes"),
    ;

    companion object {
        /** [adopted]: the helper in hand has taken over [screenAlive]'s display. */
        fun of(helperUp: Boolean, adopted: Boolean, screenAlive: Boolean): Hands = when {
            !screenAlive -> Absent
            helperUp && adopted -> Complete
            else -> Partial
        }
    }
}

/** Why opening a new app is refused right now, as one fixed word, or null when it can go ahead. */
object OpenGate {
    /** No helper is running: nothing can start another app's activity on the app's untrusted screen. */
    const val HELPER_ABSENT = "helper_absent"

    /** A helper is up but has not taken the screen over (yet): the link is re-attaching it by itself. */
    const val NOT_ADOPTED = "display_not_adopted"

    /** What opening an app needs that the app alone cannot give. */
    const val NEED = "trusted_display"

    fun refusal(helperUp: Boolean, adopted: Boolean): String? = when {
        !helperUp -> HELPER_ABSENT
        !adopted -> NOT_ADOPTED
        else -> null
    }

    /** The fields an opening refusal carries into the link's diagnostic line. */
    fun fields(hands: Hands, refusal: String, displayMode: String? = null): Map<String, String> =
        mapOf("stage" to "helper", "hands" to hands.word, "cause" to refusal, "need" to NEED) +
            (displayMode?.let { mapOf("display_mode" to it) } ?: emptyMap())
}

/**
 * Whether a virtual display the session holds is still usable. An app owned screen outlives the helper; it can only be
 * lost by the app releasing it or by the system dropping it. A helper owned screen (the fallback) is lost with its helper.
 * Reading a dead display used to end in `needs_user` (the window verdict of a screen nobody holds is "unknown"); the
 * verdict is a cause word, or null when the display is fine, and the session builds a new screen (the light path).
 */
object DisplayHealth {
    const val UNKNOWN = "display_unknown"
    const val NOT_OWNED = "display_not_owned"
    const val GONE = "display_gone"

    /** The screen is fine but of another kind than the one wanted now (the fallback was just chosen): rebuild it. */
    const val MODE_CHANGED = "display_mode_changed"

    /**
     * @param recorded this session recorded the display when it was made
     * @param mode how it was made
     * @param held someone still holds it: the app's own shell for an app owned screen, the helper that made it for a
     *   helper owned one
     * @param wanted the kind of screen wanted now ([ScreenWish.mode])
     * @param systemKnows the display manager still lists it (`null` = could not ask, always so for a helper owned one)
     */
    fun verdict(recorded: Boolean, mode: DisplayMode?, held: Boolean, wanted: DisplayMode, systemKnows: Boolean?): String? = when {
        !recorded || mode == null -> UNKNOWN
        !held -> NOT_OWNED
        mode != wanted -> MODE_CHANGED
        systemKnows == false -> GONE
        else -> null
    }

    /**
     * Whether a screen with this [verdict] still counts as standing for the hands verdict (build 57, review B2).
     * [MODE_CHANGED] means the screen is there and held, only of the wrong kind for the wish — it is about to be
     * replaced, not gone. Counting it as dead flashed `ausentes` on every mode switch even with a live helper,
     * so only a real loss (gone, unowned, unknown) reads as no screen.
     */
    fun screenAlive(verdict: String?): Boolean = verdict == null || verdict == MODE_CHANGED
}

/**
 * The warning the diagnostics show when the helper cannot (re)start because debugging is off. Phone updates (HyperOS
 * among them) sometimes reset the developer options, so this is read from the settings, not learnt from a failure: the
 * word is there BEFORE the helper needs to rise. It is only a warning; the person turns the switch on, the app never does.
 */
object DebuggingWarning {
    const val OK = "usb_debugging_on"
    const val USB_OFF = "usb_debugging_off"
    const val DEVELOPER_OFF = "developer_options_off"
    const val UNKNOWN = "usb_debugging_unknown"

    /** `null` for a switch that could not be read. Developer options off wins: it explains USB debugging being off. */
    fun state(usbDebugging: Boolean?, developerOptions: Boolean?): String = when {
        developerOptions == false -> DEVELOPER_OFF
        usbDebugging == null -> UNKNOWN
        !usbDebugging -> USB_OFF
        else -> OK
    }

    /** True for the states that stop the helper from rising (a warning is due). */
    fun warns(state: String): Boolean = state == USB_OFF || state == DEVELOPER_OFF

    /** The one diagnostics line: `usb_debugging_on`, or `warning usb_debugging_off` / `warning developer_options_off`. */
    fun line(state: String): String = if (warns(state)) "warning $state" else state
}

/**
 * Self-check of the one permission that decides whether the helper can start an app on a screen that is not trusted:
 * `INTERNAL_SYSTEM_WINDOW` granted to the shell package. Hypothesis (not confirmed on a device): the shell uid holds it,
 * and then the helper opens apps on the app's own virtual screen. The app only READS it (package permissions of
 * `com.android.shell`); it never tries to grant anything. The answer shows in the diagnostics as
 * `shell_internal_system_window=granted|missing|unknown`, so the proof on the device needs neither cable nor computer.
 * `unknown` is every failure to read it (package not visible, lookup refused): never an error.
 */
object ShellWindowPermission {
    const val PACKAGE = "com.android.shell"
    const val PERMISSION = "android.permission.INTERNAL_SYSTEM_WINDOW"

    /** `PackageInfo.REQUESTED_PERMISSION_GRANTED`. */
    const val FLAG_GRANTED = 2

    const val GRANTED = "granted"
    const val MISSING = "missing"
    const val UNKNOWN = "unknown"

    /** `null` = could not be read. */
    fun state(granted: Boolean?): String = when (granted) {
        true -> GRANTED
        false -> MISSING
        null -> UNKNOWN
    }

    /**
     * Whether the package's permission list says [PERMISSION] is granted. [requested] / [flags] are
     * `PackageInfo.requestedPermissions` / `requestedPermissionsFlags` of a lookup that succeeded: a package that requests
     * nothing (null) or does not list the permission does not have it; a list without its flags cannot say (null).
     */
    fun grantedIn(requested: Array<String>?, flags: IntArray?): Boolean? {
        val at = requested?.indexOf(PERMISSION) ?: return false
        if (at < 0) return false
        val f = flags ?: return null
        if (at >= f.size) return null
        return f[at] and FLAG_GRANTED != 0
    }

    /**
     * The named state from the two independent readings (build 57, review B1): the package's own permission list
     * ([byList], see [grantedIn]) and the system's per-uid answer ([byUid], `PackageManager.checkPermission`, which
     * resolves the shared shell uid). `null` = that reading could not be made. The list alone can read `missing` for
     * a permission the shared uid holds through another package — on the real device (POCO, 2026-12-01) `dumpsys
     * package com.android.shell` shows `INTERNAL_SYSTEM_WINDOW: granted=true`, which is the reference truth — so
     * `missing` is only declared when the uid answer confirms it, and a disagreement the other way (the list claims
     * granted, the uid answer denies) is `unknown`, never a guess.
     */
    fun resolve(byList: Boolean?, byUid: Boolean?): String = when {
        byList == true && byUid == false -> UNKNOWN
        byList == true || byUid == true -> GRANTED
        byUid == false -> MISSING
        else -> UNKNOWN
    }

    /** The one diagnostics line. */
    fun line(state: String): String = "shell_internal_system_window=$state"
}

/**
 * The handoff rejection the link keeps showing, with its age, so a rejection that was already answered (a newer helper got
 * in; the one rejected was a leftover) stops reading like a current fault.
 */
class HandoffRejectionState(
    val reason: String?,
    /** Monotonic time (elapsedRealtime) of that rejection; 0 when none. */
    val at: Long,
    /** Counts every rejection since this process started. */
    val sequence: Int,
    /** Monotonic time of the last accepted handoff in this process; 0 when none. */
    val acceptedAt: Long,
)

object HandoffStatus {
    /** A rejection younger than this is a current fault; older ones are history. */
    const val FRESH_MS = 60_000L

    /** `none`, or `<reason> <fresh|old|answered> age_s=<n>`: the one line the diagnostics show for the last rejection. */
    fun describe(state: HandoffRejectionState, now: Long, helperUp: Boolean): String {
        val reason = state.reason ?: return "none"
        val word = snake(reason)
        val age = now - state.at
        val status = when {
            // A helper got in after the rejection: the rejected one was a leftover, the link is fine.
            helperUp && state.acceptedAt >= state.at -> "answered"
            age in 0..FRESH_MS -> "fresh"
            else -> "old"
        }
        val seconds = (age / 1000).coerceIn(0, 999)
        return "$word $status age_s=$seconds"
    }

    /** `BadProof` -> `bad_proof`; anything outside the diagnostics vocabulary collapses to `unknown`. */
    fun snake(reason: String): String =
        reason.replace(Regex("([a-z])([A-Z])"), "$1_$2").lowercase().take(40).takeIf { Regex("[a-z_]{1,40}").matches(it) } ?: "unknown"
}

/**
 * How the session retries handing its screen to a helper that refuses to take it (build 57, review M2). A refusal is
 * not retried on every pass: each one pushes the next try further out (growing backoff, capped), and after
 * [MAX_REFUSALS] in a row for the same helper and screen the answer stops being "try again later" — the caller falls
 * back to the helper's own screen (`helper_owned`, cause [CAUSE]: degraded hands beat wedged hands) and this policy
 * goes quiet for that screen. A helper that takes the screen, or a different helper, resets the count. Pure: the
 * caller supplies the time and acts on the answers. Called from several threads (session passes, link upkeep, reattach):
 * every public method is [Synchronized].
 */
class AdoptPolicy(
    private val maxRefusals: Int = MAX_REFUSALS,
    private val backoffMs: Long = BACKOFF_MS,
    private val maxBackoffMs: Long = MAX_BACKOFF_MS,
) {
    private class State(var refusals: Int = 0, var nextTryAt: Long = 0, var fallbackFired: Boolean = false)

    private var helper: Any? = null
    private val states = HashMap<Int, State>()

    private fun state(helper: Any, displayId: Int): State {
        if (this.helper !== helper) {
            this.helper = helper
            states.clear()
        }
        return states.getOrPut(displayId) { State() }
    }

    /** The adoption of [displayId] may be tried now (not in backoff, fallback not already fired for it). */
    @Synchronized
    fun shouldTry(helper: Any, displayId: Int, nowMs: Long): Boolean {
        val s = state(helper, displayId)
        return !s.fallbackFired && nowMs >= s.nextTryAt
    }

    /**
     * A refusal happened. Returns true exactly once per screen and helper: when the refusals reach the limit and the
     * caller should fire the named fallback. The refusal count stays readable via [refusals] so the caller can log
     * the first refusal only (the log brake).
     */
    @Synchronized
    fun noteRefusal(helper: Any, displayId: Int, nowMs: Long): Boolean {
        val s = state(helper, displayId)
        s.refusals++
        s.nextTryAt = nowMs + minOf(backoffMs * s.refusals, maxBackoffMs)
        if (s.refusals >= maxRefusals && !s.fallbackFired) {
            s.fallbackFired = true
            return true
        }
        return false
    }

    /** The helper took the screen: the refusal history for it is over. */
    @Synchronized
    fun noteAccepted(helper: Any, displayId: Int) {
        val s = state(helper, displayId)
        s.refusals = 0
        s.nextTryAt = 0
        s.fallbackFired = false
    }

    /** Consecutive refusals so far for this helper and screen. */
    @Synchronized
    fun refusals(helper: Any, displayId: Int): Int = state(helper, displayId).refusals

    /** The screen is gone: drop its state. */
    @Synchronized
    fun forget(displayId: Int) {
        states.remove(displayId)
    }

    companion object {
        const val MAX_REFUSALS = 3
        const val BACKOFF_MS = 2_000L
        const val MAX_BACKOFF_MS = 30_000L

        /** The fallback cause word when adoption was refused for good. */
        const val CAUSE = "adopt_refused"
    }
}

/**
 * Decides when a screen the app holds but the display manager no longer lists is really gone, and stops the session
 * rebuilding it forever (build 57, review M3). Two guards:
 *  - time, not calls: "not listed" only reads gone after it has been missing continuously for [GONE_AFTER_MS] (the
 *    list can lag right after creation or a configuration change; two calls in the same millisecond prove nothing).
 *  - a rebuild budget: every "gone" spends one rebuild; after [MAX_REBUILDS] inside [WINDOW_MS] the watch stops
 *    declaring screens gone — the current one is kept, however unlisted — and [capped] says so ([CAPPED]), until the
 *    window slides past. On a system that never lists the app's own screens this turns a display-destroying loop
 *    into a kept screen plus one named state.
 * Pure: the caller supplies monotonic times and the listing fact. Called from several threads: every public method is
 * [Synchronized].
 */
class DisplayListingWatch(
    private val goneAfterMs: Long = GONE_AFTER_MS,
    private val maxRebuilds: Int = MAX_REBUILDS,
    private val windowMs: Long = WINDOW_MS,
) {
    private val missingSince = HashMap<Int, Long>()
    private val rebuilds = ArrayDeque<Long>()

    /** True while the rebuild budget is spent and unlisted screens are being kept instead of rebuilt. */
    @Volatile
    var capped: Boolean = false
        private set

    /**
     * The listing verdict for [displayId]: true = listed or not proven gone (keep), false = gone (the caller drops
     * and rebuilds it), null = could not ask. [present] is the raw listing fact (null = could not ask).
     */
    @Synchronized
    fun listed(displayId: Int, present: Boolean?, nowMs: Long): Boolean? {
        if (present == null) return null
        if (present) {
            missingSince.remove(displayId)
            return true
        }
        prune(nowMs)
        if (rebuilds.size >= maxRebuilds) {
            capped = true
            return true
        }
        capped = false
        val since = missingSince.getOrPut(displayId) { nowMs }
        if (nowMs - since < goneAfterMs) return true
        missingSince.remove(displayId)
        rebuilds.addLast(nowMs)
        return false
    }

    /** The screen was released: forget its miss state. */
    @Synchronized
    fun forget(displayId: Int) {
        missingSince.remove(displayId)
    }

    private fun prune(nowMs: Long) {
        while (true) {
            val first = rebuilds.firstOrNull() ?: return
            if (nowMs - first < windowMs) return
            rebuilds.removeFirst()
        }
    }

    companion object {
        const val GONE_AFTER_MS = 2_000L
        const val MAX_REBUILDS = 3
        const val WINDOW_MS = 60_000L

        /** The named state while the budget is spent: the screen is kept instead of rebuilt in a loop. */
        const val CAPPED = "display_rebuild_capped"
    }
}
