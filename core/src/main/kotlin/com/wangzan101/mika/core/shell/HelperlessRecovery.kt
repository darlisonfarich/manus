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
