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
    /** First [FAST_WINDOW_MS] of the wait: the usual uninstall + reinstall takes seconds to a few minutes. */
    const val FAST_MS = 5_000L
    const val FAST_WINDOW_MS = 10 * 60_000L
    /** Afterwards: a PackageManager query every 30 s costs nothing worth saving and keeps the wait unbounded. */
    const val SLOW_MS = 30_000L

    /** Delay before the next poll, [waitedMs] after the wait began. */
    fun delayMs(waitedMs: Long): Long = if (waitedMs < FAST_WINDOW_MS) FAST_MS else SLOW_MS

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
