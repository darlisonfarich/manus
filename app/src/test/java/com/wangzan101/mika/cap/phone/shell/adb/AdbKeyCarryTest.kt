package com.wangzan101.mika.cap.phone.shell.adb

import com.wangzan101.mika.core.adb.AdbKeyCopy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 66: the helper's adb key copy always mirrors this install (a forgotten key never comes back on a reinstall). */
class AdbKeyCarryTest {
    private val calls = mutableListOf<String>()
    private var saved: ByteArray? = null

    private fun mirror(key: ByteArray?, absent: Boolean, paired: Boolean = true) = AdbKeyCarry.mirror(
        key, { absent }, { paired },
        save = { saved = it; calls += "save"; true },
        clear = { calls += "clear"; true },
    )

    @Test fun aStoredKeyIsSavedWithThePairedFlag() {
        assertTrue(mirror(byteArrayOf(1, 2, 3), absent = false, paired = false))
        assertEquals(listOf("save"), calls)
        val copy = AdbKeyCopy.decode(saved)!!
        assertArrayEquals(byteArrayOf(1, 2, 3), copy.pkcs8)
        assertFalse(copy.paired)
    }

    @Test fun noKeyStoredClearsTheCopy() {
        // Forgotten while no helper was connected: the next accepted handoff drops the stale copy.
        assertTrue(mirror(null, absent = true))
        assertEquals(listOf("clear"), calls)
    }

    @Test fun aStoredButUnreadableKeyKeepsTheCopy() {
        assertFalse(mirror(null, absent = false))
        assertEquals(emptyList<String>(), calls)
    }
}
