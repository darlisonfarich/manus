package com.wangzan101.mika.cap.phone.setup

import android.content.pm.PackageManager
import com.wangzan101.mika.core.shell.ShellWindowPermission

/**
 * Reads whether the shell package holds `INTERNAL_SYSTEM_WINDOW` (see [ShellWindowPermission]). Pure read: the package
 * info with its permissions, no grant, no side effect. The package has to be visible (`<queries>` in the manifest);
 * when it is not, or anything throws, the answer is `unknown`, never an error.
 *
 * The package's own permission list is always cross-checked with the system's per-uid answer (`checkPermission`,
 * which resolves the shared shell uid) and the two are combined by [ShellWindowPermission.resolve] (build 57,
 * review B1): the list alone can read `missing` for a permission the shared uid holds through another package —
 * `dumpsys package com.android.shell` on the real device (2026-12-01) shows it granted — so `missing` is only
 * declared when both readings agree.
 */
object ShellPermissionProbe {
    fun read(pm: PackageManager): String = runCatching {
        @Suppress("DEPRECATION")
        val info = pm.getPackageInfo(ShellWindowPermission.PACKAGE, PackageManager.GET_PERMISSIONS)
        val byList = ShellWindowPermission.grantedIn(info.requestedPermissions, info.requestedPermissionsFlags)
        val byUid = runCatching {
            pm.checkPermission(ShellWindowPermission.PERMISSION, ShellWindowPermission.PACKAGE) == PackageManager.PERMISSION_GRANTED
        }.getOrNull()
        ShellWindowPermission.resolve(byList, byUid)
    }.getOrDefault(ShellWindowPermission.UNKNOWN)
}
