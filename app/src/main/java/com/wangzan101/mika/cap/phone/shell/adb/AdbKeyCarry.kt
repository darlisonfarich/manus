package com.wangzan101.mika.cap.phone.shell.adb

import android.content.Context
import android.util.Log
import com.wangzan101.mika.cap.phone.setup.BuiltinShellManager
import com.wangzan101.mika.core.adb.AdbKeyCopy
import com.wangzan101.mika.shell.IMikaShell

/**
 * Build 66: carries the app's adb key across an uninstall + reinstall through the helper (see [AdbKeyCopy]). Measured on
 * the POCO X8 Pro (HyperOS, Android 16): adbd's keystore keeps the keys it authorized ("mika@<model>") and the trusted
 * Wi-Fi networks, but a reinstall generated a new key, so Android asked "Allow USB debugging?" before a helper could
 * start. With the old key back, adbd accepts the reinstall as it accepted the old install.
 *
 * Security: the key grants an adb shell; the helper keeps it in a shell-only file, so whoever can read it already has
 * that shell.
 */
object AdbKeyCarry {
    private const val TAG = "MikaAdbKey"

    /**
     * After every accepted handoff (cheap, idempotent): the helper's copy mirrors this install's key and paired flag
     * (never creates a key). See [mirror].
     */
    fun save(context: Context, helper: IMikaShell): Boolean {
        val ids = AndroidAdb.identities(context)
        return mirror(ids.storedKey(), ids::keyAbsent, { BuiltinShellManager.pairedFlag(context) }, helper::saveAdbKeyCopy, helper::clearAdbKeyCopy)
    }

    /**
     * [key] present: saved with the paired flag. No key stored at all: the copy is cleared. Before, no key meant "nothing
     * to send", so the copy of a key the owner forgot survived (forget clears it only when a helper is connected at that
     * moment) and a later reinstall adopted by the helper imported it again. A key stored but unreadable right now is not
     * "no key": the copy is kept, it is the key adbd trusts.
     */
    internal fun mirror(
        key: ByteArray?,
        absent: () -> Boolean,
        paired: () -> Boolean,
        save: (ByteArray) -> Boolean,
        clear: () -> Boolean,
    ): Boolean = when {
        key != null -> save(AdbKeyCopy(key, paired()).encode())
        absent() -> clear()
        else -> false
    }

    /**
     * Only for a fresh install the helper was just adopted by (see HelperHub.offer), before anything uses adb: imports
     * the saved key into this install's key file and restores the paired flag when it was saved as paired.
     */
    fun restore(context: Context, helper: IMikaShell): Boolean {
        val copy = AdbKeyCopy.decode(helper.loadAdbKeyCopy()) ?: return false
        AndroidAdb.identities(context).adopt(copy.pkcs8)
        if (copy.paired) BuiltinShellManager.markPaired(context)
        Log.i(TAG, "adb key of the previous install restored (paired=${copy.paired})")
        return true
    }
}
