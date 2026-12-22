package com.wangzan101.mika.cap.phone.shell

/** Build 94: which single route may open a package. ACTION_SETTINGS only with no LAUNCHER
 *  and only for its resolved owner; never a retry after a launcher failure (double opening),
 *  never a Display 0 fallback. Cold restart uses the same decision as warm start. */
enum class LaunchRoute {
    LAUNCHER, ACTION_SETTINGS, NOT_FOUND;

    companion object {
        fun decide(hasLauncher: Boolean, isSettingsOwner: Boolean): LaunchRoute = when {
            hasLauncher -> LAUNCHER
            isSettingsOwner -> ACTION_SETTINGS
            else -> NOT_FOUND
        }
    }
}
