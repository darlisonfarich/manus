package com.wangzan101.mika.core.shell

import java.util.concurrent.ConcurrentHashMap

/** Who answers a shell call: the shell-uid helper (needs debugging) or the app itself (public APIs only). */
enum class ShellOwner { Helper, InApp }

/**
 * Routing rules of the gadget session when the helper may be absent. Pure on purpose: the Android glue
 * (`RoutedShell`, `InAppShell`) only asks these functions, so the rules are testable on the JVM.
 *
 * Rule of thumb: the helper is an optional accelerator. When it is alive we keep using it (trusted virtual
 * display, real key injection), so nothing regresses; when it is not, the app answers with its own APIs; when
 * neither can do the job the caller gets an immediate, named refusal instead of a timeout.
 */
object HelperlessRouting {
    /** AccessibilityService global actions considered by the helperless phone route. */
    enum class GlobalAction { HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, LOCK_SCREEN, TAKE_SCREENSHOT }
    /** Calls that name no display (inspection, clipboard, users...). */
    fun globalOwner(helperUp: Boolean): ShellOwner = if (helperUp) ShellOwner.Helper else ShellOwner.InApp

    /**
     * Calls on a display. The app owns every virtual display (build 57); the helper only launches apps on it and injects
     * input, and only once it has taken the screen over ([DisplayLedger.adoptedBy] with the helper in hand). Until then
     * (no helper, or one that has just come back and is being re-attached) the app answers with its own routes: tap,
     * read and capture go through accessibility on the display id; opening a new app is refused by name.
     */
    fun displayOwner(ledger: DisplayLedger, displayId: Int, currentHelper: Any?): ShellOwner =
        if (ledger.adoptedBy(displayId, currentHelper)) ShellOwner.Helper else ShellOwner.InApp

    /** How a key can be delivered right now. */
    enum class KeyPath {
        /** The helper injects it on the display (the only way for most keys on a virtual display). */
        Helper,

        /** Volume and media: global effects, done with AudioManager. */
        AppAudio,

        /** Back: only when the accessibility service can prove the agent display holds input focus. */
        AppGlobalBack,

        /** D-pad keys (Android 13+): the accessibility global D-pad action, under the same focus proof as BACK. */
        AppGlobalDpad,

        /** System navigation/global actions, only when the agent display is the sole focused display. */
        AppGlobalAction,

        /**
         * ENTER (build 58): the keyboard's action on the focused field (search, send, go), through the accessibility
         * action ACTION_IME_ENTER (Android 11+), aimed at that field and nothing else.
         */
        AppImeEnter,

        /**
         * Editing keys (build 58, Android 13+): delete, tab, space, escape, line start/end, page up/down, sent to the
         * focused field through the accessibility service's own input method.
         */
        AppImeKey,

        /** No app-only route and no helper: refuse at once, saying a helper is needed. */
        NeedsHelper,
    }

    // volume up/down/mute, headset hook, play/pause, stop, next, previous, rewind, fast-forward, play, pause
    private val AUDIO_KEYS = setOf(24, 25, 164, 79, 85, 86, 87, 88, 89, 90, 126, 127)
    private const val KEYCODE_BACK = 4

    /** DPAD_UP, DPAD_DOWN, DPAD_LEFT, DPAD_RIGHT, DPAD_CENTER, in the order of the accessibility D-pad actions. */
    private val DPAD_KEYS = setOf(19, 20, 21, 22, 23)
    // HOME, NOTIFICATION, APP_SWITCH, SYSRQ (screenshot), SLEEP (lock screen).
    private val GLOBAL_ACTION_KEYS = setOf(3, 83, 187, 120, 223, KEYCODE_QUICK_SETTINGS)
    private const val KEYCODE_QUICK_SETTINGS = 10_001
    private const val TIRAMISU = 33
    private const val R = 30
    /** ENTER and NUMPAD_ENTER. */
    private val ENTER_KEYS = setOf(66, 160)
    /** DEL, FORWARD_DEL, TAB, SPACE, ESCAPE, MOVE_HOME, MOVE_END, PAGE_UP, PAGE_DOWN. */
    private val EDIT_KEYS = setOf(67, 112, 61, 62, 111, 122, 123, 92, 93)

    fun keyPath(keyCode: Int, helperUp: Boolean, sdk: Int = 0): KeyPath = when {
        keyCode == KEYCODE_QUICK_SETTINGS -> KeyPath.AppGlobalAction
        helperUp -> KeyPath.Helper
        keyCode in AUDIO_KEYS -> KeyPath.AppAudio
        keyCode == KEYCODE_BACK -> KeyPath.AppGlobalBack
        keyCode in DPAD_KEYS && sdk >= TIRAMISU -> KeyPath.AppGlobalDpad
        keyCode in GLOBAL_ACTION_KEYS -> KeyPath.AppGlobalAction
        keyCode in ENTER_KEYS && sdk >= R -> KeyPath.AppImeEnter
        keyCode in EDIT_KEYS && sdk >= TIRAMISU -> KeyPath.AppImeKey
        else -> KeyPath.NeedsHelper
    }

    /**
     * The key is refused at once with `helper_required`: whoever answers on this display has no route for it. Decided by
     * who answers THIS display now (the helper only once it took the screen over), not by whether a helper process exists.
     */
    fun keyNeedsMissingHelper(owner: ShellOwner?, keyCode: Int, sdk: Int = 0): Boolean = when (owner) {
        ShellOwner.Helper -> false
        // No display yet: the session would build it with the app when no helper is up; ask for the app's routes.
        ShellOwner.InApp, null -> keyPath(keyCode, helperUp = false, sdk = sdk) == KeyPath.NeedsHelper
    }

    /**
     * BACK through the accessibility global action goes to whichever display holds input focus, so it is only
     * safe when the agent display's window is the active one and nothing on the user's main screen is.
     */
    fun backIsSafe(agentDisplayActive: Boolean, mainDisplayActive: Boolean): Boolean = agentDisplayActive && !mainDisplayActive

    /** Global actions target Android's current focus; refuse unless the agent alone owns focus. */
    fun globalActionIsSafe(agentDisplayActive: Boolean, mainDisplayActive: Boolean): Boolean =
        agentDisplayActive && !mainDisplayActive

    /** Every action in this set affects the current device UI, so require the same focus proof as BACK. */
    fun globalActionIsSafe(action: GlobalAction, agentDisplayActive: Boolean, mainDisplayActive: Boolean): Boolean =
        when (action) {
            GlobalAction.HOME, GlobalAction.RECENTS, GlobalAction.NOTIFICATIONS,
            GlobalAction.QUICK_SETTINGS, GlobalAction.LOCK_SCREEN, GlobalAction.TAKE_SCREENSHOT ->
                globalActionIsSafe(agentDisplayActive, mainDisplayActive)
        }

    /** True when the key can be delivered without the helper (used to answer `helper_required` before acting). */
    fun keyWorksWithoutHelper(keyCode: Int, sdk: Int = 0): Boolean = keyPath(keyCode, helperUp = false, sdk = sdk) != KeyPath.NeedsHelper

    /**
     * The window-manager verdict the helper normally gives (see `VirtualWindowProtection` codes 0 unknown, 1 empty,
     * 2 clear), derived from what the app itself sees when no helper answers. The app cannot tell FLAG_SECURE apart,
     * but its own ImageReader receives a black frame from such a window, so no pixel leaks, and a password/secret
     * window is still caught by the snapshot (`protected`, `isProtected()`). No accessibility service = unknown
     * (fail-closed). Windows on the display = clear; none = empty.
     */
    fun appWindowVerdict(accessibilityUp: Boolean, windowCount: Int): Int = when {
        !accessibilityUp -> VERDICT_UNKNOWN
        windowCount > 0 -> VERDICT_CLEAR
        else -> VERDICT_EMPTY
    }

    /**
     * The user is using [packageName] on the main screen, as far as the app can tell. An application window whose
     * root cannot be read has an unknown owner: it may well be this package, and opening the package elsewhere would
     * make the system pull the user's task onto the virtual display. So any unreadable application window counts as
     * "in use" (fail-closed).
     */
    fun inUseOnMain(packageName: String, readablePackages: Set<String>, unreadableAppWindows: Int): Boolean =
        packageName in readablePackages || unreadableAppWindows > 0

    const val VERDICT_UNKNOWN = 0
    const val VERDICT_EMPTY = 1
    const val VERDICT_CLEAR = 2
}

/**
 * Who made, and so who keeps alive, a virtual display. The word is what the diagnostics show as `display_mode`, so the
 * result of a try on a device reads without ambiguity.
 *
 *  - [AppOwned] (`app_owned`): the app made the screen, the helper only launches apps on it and injects input. The screen
 *    outlives the helper, so with the helper gone taps, reads and capture still work on the apps already open.
 *  - [HelperOwned] (`helper_owned`): the fallback. The helper made a trusted screen of its own because opening an app on
 *    the app's screen was refused. That screen, and the apps on it, die with the helper.
 */
enum class DisplayMode(val word: String) {
    AppOwned("app_owned"),
    HelperOwned("helper_owned"),
}

/**
 * The virtual displays of the session, each with its [DisplayMode], and which helper, if any, holds each one. For an app
 * owned screen the helper that took it over is stored by [adopt] (its identity at that moment, so a helper that died or
 * was replaced stops counting at once and the new one is told to take the screen over, see [pending], without the screen
 * being rebuilt). A helper owned screen is held by the helper that made it ([recordHelperOwned]) and by nobody after it.
 */
class DisplayLedger {
    private class Entry(val mode: DisplayMode, @Volatile var helperToken: Any?)

    private val entries = ConcurrentHashMap<Int, Entry>()

    /** The app made [displayId]. */
    fun record(displayId: Int) {
        entries[displayId] = Entry(DisplayMode.AppOwned, null)
    }

    /** [helper] made [displayId] as its own trusted screen (the fallback). */
    fun recordHelperOwned(displayId: Int, helper: Any) {
        entries[displayId] = Entry(DisplayMode.HelperOwned, helper)
    }

    fun forget(displayId: Int) {
        entries.remove(displayId)
    }

    fun clear() = entries.clear()

    fun known(displayId: Int): Boolean = entries.containsKey(displayId)

    fun ids(): Set<Int> = entries.keys.toSet()

    /** How [displayId] was made; null when this session did not record it. */
    fun modeOf(displayId: Int): DisplayMode? = entries[displayId]?.mode

    /** [helper] has taken the app owned [displayId] over. */
    fun adopt(displayId: Int, helper: Any) {
        entries[displayId]?.takeIf { it.mode == DisplayMode.AppOwned }?.helperToken = helper
    }

    /** The helper in hand is the one that holds [displayId] (took it over, or made it); false with no helper. */
    fun adoptedBy(displayId: Int, currentHelper: Any?): Boolean =
        currentHelper != null && entries[displayId]?.helperToken === currentHelper

    /** App owned displays the helper in hand has not taken over: new helper, or the first one after a display was made. */
    fun pending(currentHelper: Any?): List<Int> =
        if (currentHelper == null) emptyList()
        else entries.filterValues { it.mode == DisplayMode.AppOwned && it.helperToken !== currentHelper }.keys.sorted()
}

/**
 * Which kind of screen the session wants made next. The app owned screen is the default. When a helper is up and opening
 * an app on that screen was refused, the helper owned screen is the fallback ([fallBack]); it lasts while that helper
 * does, and the first loss of a helper owned screen puts the wish back to app owned ([lost]).
 *
 * Build 68 ([preferTrusted], the owner's choice on 05/12, "sempre confiável"): the helper owned screen is wanted whenever a
 * helper is up, from the first screen on, as in the old bridge. An app owned screen is untrusted, and an app's own next
 * screen is refused there and lands on the owner's screen (WhatsApp, build 67). The app owned screen stays for the time
 * without a helper; when a helper comes back the wish is the trusted screen again. If a helper cannot make one ([refused]),
 * the wish is the app's own until another helper comes ([newHelper]) or an opening is refused again ([fallBack]), so a
 * helper that always refuses never loops the rebuild.
 */
class ScreenWish(private val preferTrusted: Boolean = false) {
    /** An opening (or an app leaving the screen) asked for the helper's screen. */
    @Volatile private var fellBack = false
    /** The helper in hand could not make its own screen. */
    @Volatile private var helperRefused = false

    val mode: DisplayMode
        get() = when {
            helperRefused -> DisplayMode.AppOwned
            fellBack || preferTrusted -> DisplayMode.HelperOwned
            else -> DisplayMode.AppOwned
        }

    /** The opening was refused on the app owned screen: true when the wish changed (a helper is up and it was not yet). */
    fun fallBack(helperUp: Boolean): Boolean {
        if (!helperUp || mode == DisplayMode.HelperOwned) return false
        fellBack = true
        helperRefused = false
        return true
    }

    /**
     * The helper owned screen was lost with its helper: the fallback ends. Without [preferTrusted] that is the app's own
     * screen again; with it, the trusted screen is wanted again once a helper is up.
     */
    fun lost() {
        fellBack = false
    }

    /** The helper could not make its own screen: the app's own, until [newHelper] or [fallBack]. */
    fun refused() {
        fellBack = false
        helperRefused = true
    }

    /** Another helper is in hand (the last one died or was replaced): it may make the trusted screen. */
    fun newHelper() {
        helperRefused = false
    }
}

/**
 * Why the gadget session cannot exist right now, as one stable word, in the order the person can fix it.
 * Null means nothing blocks it. These words reach the caller as the detail of an `unavailable` answer.
 *
 * A locked device or a dark screen is NOT here on purpose: reads on the app's virtual display work with the physical
 * screen off, so they do not block the session. They block only the actions that touch the physical phone, which
 * answer `needs_user` naming [PhoneState.cause].
 */
object SessionReadiness {
    const val REMOTE_ACCESS_DISABLED = "remote_access_disabled"
    const val LINK_DOWN = "gadget_link_down"
    const val ACCESSIBILITY_OFF = "accessibility_off"

    fun blocker(
        remoteAccessEnabled: Boolean,
        linkConnected: Boolean,
        accessibilityUp: Boolean,
    ): String? = when {
        !remoteAccessEnabled -> REMOTE_ACCESS_DISABLED
        !linkConnected -> LINK_DOWN
        !accessibilityUp -> ACCESSIBILITY_OFF
        else -> null
    }
}

/** Why a physical-phone action must wait for the person: the one word named in `needs_user`. */
object PhoneState {
    const val DEVICE_LOCKED = "device_locked"
    const val SCREEN_OFF = "screen_off"
    const val ACCESSIBILITY_OFF = "accessibility_off"

    /** Null = the phone is ready for an action. Locked wins over dark, so the person fixes the real thing first. */
    fun cause(accessibilityUp: Boolean, deviceLocked: Boolean, screenInteractive: Boolean): String? = when {
        !accessibilityUp -> ACCESSIBILITY_OFF
        deviceLocked -> DEVICE_LOCKED
        !screenInteractive -> SCREEN_OFF
        else -> null
    }
}

/**
 * Flag sets for a virtual display the app creates itself, richest first. The app is not allowed the trusted-only
 * flags (TRUSTED, OWN_DISPLAY_GROUP, ALWAYS_UNLOCKED, OWN_FOCUS, STEAL_TOP_FOCUS_DISABLED) that the helper uses, and
 * some systems also refuse the hidden touch/rotation flags to ordinary apps, so each set is tried until one is accepted.
 * Every set keeps DESTROY_CONTENT_ON_REMOVAL: releasing the display closes its tasks instead of moving them onto the
 * user's main screen, which is what the shell's `finishDisplay` note promises.
 */
object InAppDisplayFlags {
    private const val PUBLIC = 1 shl 0
    private const val OWN_CONTENT_ONLY = 1 shl 3
    private const val SUPPORTS_TOUCH = 1 shl 6
    private const val ROTATES_WITH_CONTENT = 1 shl 7
    private const val DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
    private const val TOUCH_FEEDBACK_DISABLED = 1 shl 13
    private const val TIRAMISU = 33

    fun candidates(sdk: Int): List<Int> {
        val base = PUBLIC or OWN_CONTENT_ONLY or SUPPORTS_TOUCH or ROTATES_WITH_CONTENT or DESTROY_CONTENT_ON_REMOVAL
        val sets = buildList {
            if (sdk >= TIRAMISU) add(base or TOUCH_FEEDBACK_DISABLED)
            add(base)
            add(PUBLIC or OWN_CONTENT_ONLY or DESTROY_CONTENT_ON_REMOVAL)
        }
        return sets.distinct()
    }

    /**
     * The reserve rung of the display ladder, still at full resolution: a public display that
     * keeps OWN_CONTENT_ONLY and touch, but drops rotation.
     *
     * OWN_CONTENT_ONLY is not optional here. A PUBLIC virtual display without it is an
     * auto-mirror display (it shows a mirror of the default display) and creating one needs
     * the capture permission (CAPTURE_VIDEO_OUTPUT / MediaProjection), which an ordinary app
     * does not have — the system answers SecurityException, so a reserve without this flag
     * could never be accepted and the ladder would always fall through to half resolution.
     *
     * The set must also stay a *distinct* rung: [DisplayLadder.plan] dedupes by
     * (flags, width, height), so a reserve equal to any [candidates] set would be silently
     * erased. Dropping ROTATES_WITH_CONTENT (one of the flags some systems refuse to
     * ordinary apps) while keeping SUPPORTS_TOUCH makes it different from every candidate
     * set — full size, touch on, no rotation — a real fallback, not a copy of a tried set.
     * DESTROY_CONTENT_ON_REMOVAL stays, like in every set.
     */
    fun reserve(): Int = PUBLIC or OWN_CONTENT_ONLY or SUPPORTS_TOUCH or DESTROY_CONTENT_ON_REMOVAL

    /** The richest set of [candidates]: what the half-resolution rung asks for. */
    fun best(sdk: Int): Int = candidates(sdk).first()
}

/** One rung of the display ladder: a flag set at a size, tagged with the rung it belongs to. */
data class DisplayAttempt(val flags: Int, val width: Int, val height: Int, val dpi: Int, val tier: String)

/** The winning [DisplayAttempt], its 0-based position in the plan and the display id it produced. */
class DisplayWin(val attempt: DisplayAttempt, val index: Int, val displayId: Int)

/**
 * The order in which the app tries to create its own virtual display (build 55, the owner's order):
 * full resolution with the current flag sets first, a full-resolution reserve with a smaller set
 * (touch, no rotation) second, and half resolution only as the last resort. Pure on purpose: the Android glue walks the
 * plan and reports each refusal, so the order itself is testable on the JVM.
 */
object DisplayLadder {
    const val TIER_FULL = "full"
    const val TIER_RESERVE = "reserve"
    const val TIER_HALF = "half"

    fun plan(sdk: Int, width: Int, height: Int, dpi: Int): List<DisplayAttempt> = buildList {
        for (flags in InAppDisplayFlags.candidates(sdk)) add(DisplayAttempt(flags, width, height, dpi, TIER_FULL))
        add(DisplayAttempt(InAppDisplayFlags.reserve(), width, height, dpi, TIER_RESERVE))
        add(DisplayAttempt(InAppDisplayFlags.best(sdk), half(width), half(height), half(dpi), TIER_HALF))
    }.distinctBy { Triple(it.flags, it.width, it.height) }

    /** Half of a size, never below 1: the last-resort rung halves every dimension (a quarter of the pixels). */
    fun half(size: Int): Int = (size / 2).coerceAtLeast(1)

    /** Tries the plan in order; the first attempt the [create] accepts (id >= 0) wins, the rest never run. */
    fun walk(plan: List<DisplayAttempt>, create: (DisplayAttempt) -> Int): DisplayWin? {
        for ((index, attempt) in plan.withIndex()) {
            val id = create(attempt)
            if (id >= 0) return DisplayWin(attempt, index, id)
        }
        return null
    }
}

/**
 * The size the screen layer must use, in the display's natural orientation (build 56).
 *
 * The ladder may create the display smaller than requested (the half rung), while the frame
 * surface keeps the requested size and the system scales the output into it — so the size the
 * app *asked for* is not the size of the display that *exists*. The screen layer (accessibility
 * bounds, gestures) is in display pixels: using the requested size on a half display would aim
 * every tap and swipe 2x off. The frame layer keeps the requested (buffer) size; only the
 * screen geometry follows the real display.
 *
 * The real size comes from the platform (`Display.getRealSize`), which reports it in the
 * *current* orientation, so a sideways rotation (90° / 270°) is swapped back to natural
 * orientation here. When the platform will not say (null, zero, negative), the requested size
 * is used — the pre-ladder behaviour, and the right answer whenever the display was created
 * at the requested size.
 */
object DisplayGeometry {
    /** Display rotations that turn the screen sideways (the ROTATION_90 / ROTATION_270 values). */
    const val ROTATION_90 = 1
    const val ROTATION_270 = 3

    fun resolve(
        requestedWidth: Int,
        requestedHeight: Int,
        realWidth: Int?,
        realHeight: Int?,
        rotation: Int,
    ): Pair<Int, Int> {
        if (realWidth == null || realHeight == null || realWidth <= 0 || realHeight <= 0) {
            return requestedWidth to requestedHeight
        }
        return if (rotation == ROTATION_90 || rotation == ROTATION_270) realHeight to realWidth
        else realWidth to realHeight
    }
}

/**
 * Maps a refused Android call to a fixed diagnostic word: `<prefix>_<class>`. The gadget link's failure
 * line only carries words matching `[a-z_]{1,40}` (free exception messages never leave the device), so
 * the exception's class is folded into this small vocabulary instead. A null display return is not an
 * exception; callers pass the literal word for it (`display_refused_null`).
 */
object RefusalWord {
    fun of(prefix: String, exceptionClass: String?): String = prefix + when (exceptionClass) {
        "SecurityException" -> "_security"
        "IllegalStateException" -> "_state"
        "IllegalArgumentException" -> "_argument"
        "NullPointerException" -> "_null"
        "CanceledException" -> "_canceled"
        else -> "_other"
    }
}
