package com.wangzan101.mika.core.shell

/** What the PackageManager says about the helper's package right now. */
sealed interface InstallState {
    /** Installed with this [uid]; [firstInstallTime] changes on a reinstall but not on an update (0 = unknown). */
    data class Installed(val uid: Int, val firstInstallTime: Long) : InstallState

    /** Not installed (NameNotFoundException): uninstalled. */
    object Gone : InstallState

    /** Could not be read (reflection, binder): never taken as gone. */
    object Unknown : InstallState
}

/**
 * Build 66: the helper outlives an uninstall. Before it, a helper that saw its package gone exited; the reinstalled
 * app then had to start a new one over adbd with a brand new adb key, and Android asked "Allow USB debugging?". Now the
 * helper (shell uid, it does not depend on the app) waits for the same package to come back, with no time limit (the
 * owner's rule: only a reboot ends it), and starts a successor from the new APK that asks to be adopted (see
 * [HelperAdoption]). A package back with another certificate never gets the helper: it is released and exits.
 */
object HelperOrphanWait {
    /**
     * First [FIRST_WINDOW_MS] of the wait: a look every second. The reinstalled app's own engine tries to start a helper
     * over adbd about 3 s after its process starts, with a brand new key ("Allow USB debugging?"); the adoption has to
     * reach the app before that, and a quick uninstall + reinstall lands in this window.
     */
    const val FIRST_MS = 1_000L
    const val FIRST_WINDOW_MS = 2 * 60_000L
    /** Then until [FAST_WINDOW_MS]: the usual uninstall + reinstall takes seconds to a few minutes. */
    const val FAST_MS = 5_000L
    const val FAST_WINDOW_MS = 10 * 60_000L
    /** Afterwards: a PackageManager query every 30 s costs nothing worth saving and keeps the wait unbounded. */
    const val SLOW_MS = 30_000L

    /**
     * While the helper is idle (no app connected, not in the wait) it still reads the install this often. The uninstall
     * can come while the app is already dead (force-stopped, or swiped away so there is nothing to restore) or land after
     * the death notice was handled, and then nothing else looks: the reinstall gets a new uid the uid listener used to
     * ignore, and the helper idled until reboot while the reinstalled app asked "Allow USB debugging?".
     */
    const val IDLE_CHECK_MS = 30_000L

    /** Delay before the next poll, [waitedMs] after the wait began. */
    fun delayMs(waitedMs: Long): Long = when {
        waitedMs < FIRST_WINDOW_MS -> FIRST_MS
        waitedMs < FAST_WINDOW_MS -> FAST_MS
        else -> SLOW_MS
    }

    /**
     * A process of [uid] started while the helper is not connected: worth one PackageManager read when it may be the
     * reinstall (usually a new uid): an app uid ([FIRST_APP_ID]..[LAST_APP_ID]) of the same Android user, not the app's own.
     */
    fun mayBeReinstall(uid: Int, appUid: Int): Boolean =
        uid != appUid && uid / PER_USER_RANGE == appUid / PER_USER_RANGE && uid % PER_USER_RANGE in FIRST_APP_ID..LAST_APP_ID

    private const val PER_USER_RANGE = 100_000
    /** android.os.Process.FIRST_APPLICATION_UID / LAST_APPLICATION_UID (stable since API 1). */
    private const val FIRST_APP_ID = 10_000
    private const val LAST_APP_ID = 19_999

    /**
     * Is [now] no longer the install the helper was started for ([baseline])? Gone, or installed again: another uid,
     * or another first-install time (a reinstall can keep the uid; an update keeps both). Unknown is never orphaned.
     */
    fun orphaned(baseline: InstallState.Installed, now: InstallState): Boolean = when (now) {
        InstallState.Gone -> true
        InstallState.Unknown -> false
        is InstallState.Installed -> now.uid != baseline.uid ||
            (baseline.firstInstallTime > 0 && now.firstInstallTime > 0 && now.firstInstallTime != baseline.firstInstallTime)
    }

    /** During the wait: the package is installed again as a new install (adopt it), as opposed to still gone. */
    fun reinstalled(baseline: InstallState.Installed, now: InstallState): Boolean =
        now is InstallState.Installed && orphaned(baseline, now)
}
