package com.wangzan101.mika.gadget

import org.junit.Assert.assertEquals
import org.junit.Test

class HelperGrantsTest {
    private val wanted = listOf("android.permission.BLUETOOTH_ADVERTISE", "android.permission.BLUETOOTH_CONNECT",
        "android.permission.POST_NOTIFICATIONS")

    @Test fun aFreshInstallGetsEveryMissingPermission() {
        assertEquals(wanted, HelperGrants.toGrant(wanted, { false }, doneForInstall = null, install = 1_000L))
        assertEquals(listOf("android.permission.POST_NOTIFICATIONS"),
            HelperGrants.toGrant(wanted, { it.contains("BLUETOOTH") }, doneForInstall = null, install = 1_000L))
    }

    @Test fun theOwnersLaterRevocationStandsUntilTheNextInstall() {
        assertEquals(emptyList<String>(), HelperGrants.toGrant(wanted, { false }, doneForInstall = 1_000L, install = 1_000L))
        // Reinstalou: outra instalação, concede de novo.
        assertEquals(wanted, HelperGrants.toGrant(wanted, { false }, doneForInstall = 1_000L, install = 2_000L))
    }
}
