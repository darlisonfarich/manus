package com.wangzan101.mika.cap.phone.shell

/** Build 90: pure decision for protecting the owner's home/launcher task from claim move/close. */
object HomeGuard {
    /** WindowConfiguration.ACTIVITY_TYPE_HOME. */
    const val ACTIVITY_TYPE_HOME = 2
    /** Fallback when PackageManager cannot resolve HOME (shell context quirks): well-known launchers. */
    val KNOWN = setOf(
        "com.miui.home", "com.google.android.apps.nexuslauncher", "com.android.launcher3",
        "com.sec.android.app.launcher", "com.oneplus.launcher", "com.oppo.launcher",
        "com.bbk.launcher2", "com.huawei.android.launcher", "com.motorola.launcher3",
        "com.sonyericsson.home", "com.lge.launcher3", "com.asus.launcher", "com.nothing.launcher",
    )
    fun isHomePackage(pkg: String?, resolvedHome: Set<String>): Boolean =
        pkg != null && (pkg in resolvedHome || pkg in KNOWN)
    fun isProtectedTask(packages: Collection<String>, activityType: Int?, resolvedHome: Set<String>): Boolean =
        activityType == ACTIVITY_TYPE_HOME || packages.any { isHomePackage(it, resolvedHome) }
}
