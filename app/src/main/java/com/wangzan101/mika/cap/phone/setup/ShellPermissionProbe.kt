package com.wangzan101.mika.cap.phone.setup

import android.content.pm.PackageManager
import com.wangzan101.mika.core.shell.ShellWindowPermission

/**
 * Reads whether the shell package holds `INTERNAL_SYSTEM_WINDOW` (see [ShellWindowPermission]). Pure read: the package
 * info with its permissions, no grant, no side effect. The package has to be visible (`<queries>` in the manifest);
 * when it is not, or anything throws, the answer is `unknown`, never an error.
 */
object ShellPermissionProbe {
    fun read(pm: PackageManager): String = runCatching {
        @Suppress("DEPRECATION")
        val info = pm.getPackageInfo(ShellWindowPermission.PACKAGE, PackageManager.GET_PERMISSIONS)
        val byList = ShellWindowPermission.grantedIn(info.requestedPermissions, info.requestedPermissionsFlags)
        // No flags in the answer: ask the system directly, now that the package is known to be visible.
        val granted = byList
            ?: (pm.checkPermission(ShellWindowPermission.PERMISSION, ShellWindowPermission.PACKAGE) == PackageManager.PERMISSION_GRANTED)
        ShellWindowPermission.state(granted)
    }.getOrDefault(ShellWindowPermission.UNKNOWN)
}
