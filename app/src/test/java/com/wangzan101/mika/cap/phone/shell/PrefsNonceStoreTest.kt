package com.wangzan101.mika.cap.phone.shell

import android.content.SharedPreferences
import com.wangzan101.mika.core.shell.NonceSlots
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Build 57, v56 → v57 migration (review C1): the v56 helper's session key lived under "resume"; the store loads it
 * as the initial session key, and the first save rewrites it under "session" and drops the legacy key. The prefs
 * are a map-backed fake (the real ones need Android); the migration rule itself is the same code the app runs.
 */
class PrefsNonceStoreTest {
    private class FakePrefs : SharedPreferences {
        val values = HashMap<String, Any?>()

        private inner class Editor : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private var clear = false
            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = apply { pending[key] = values }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { pending[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { pending[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { clear = true }
            override fun commit(): Boolean {
                if (clear) values.clear()
                pending.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
                return true
            }

            override fun apply() {
                commit()
            }
        }

        override fun getAll(): MutableMap<String, *> = values
        override fun getString(key: String, defValue: String?): String? = (values[key] as? String) ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? MutableSet<String>) ?: defValues

        override fun getInt(key: String, defValue: Int): Int = (values[key] as? Int) ?: defValue
        override fun getLong(key: String, defValue: Long): Long = (values[key] as? Long) ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = (values[key] as? Float) ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = (values[key] as? Boolean) ?: defValue
        override fun contains(key: String): Boolean = key in values
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    @Test fun aV56HelperKeyUnderResumeLoadsAsTheSessionKey() {
        val prefs = FakePrefs()
        prefs.values["resume"] = "legacy-resume-key"
        prefs.values["sessionPid"] = 77
        prefs.values["epoch"] = 4L
        val store = HelperHub.PrefsNonceStore(prefs)
        val slots = store.load()
        assertEquals("legacy-resume-key", slots.session)
        assertEquals(77, slots.sessionPid)
        assertEquals(4L, slots.epoch)
    }

    @Test fun theFirstSaveRewritesTheLegacyKeyAsSessionAndDropsResume() {
        val prefs = FakePrefs()
        prefs.values["resume"] = "legacy-resume-key"
        val store = HelperHub.PrefsNonceStore(prefs)
        store.save(store.load().copy(sessionPid = 77, epoch = 5))
        assertEquals("legacy-resume-key", prefs.getString("session", null))
        assertFalse(prefs.contains("resume"))
        assertEquals("legacy-resume-key", store.load().session)
    }

    @Test fun aV57SessionKeyWinsOverTheLegacyOne() {
        val prefs = FakePrefs()
        prefs.values["session"] = "v57-key"
        prefs.values["resume"] = "legacy-resume-key"
        val store = HelperHub.PrefsNonceStore(prefs)
        assertEquals("v57-key", store.load().session)
        assertTrue(prefs.contains("resume")) // load never writes; the next save drops it
    }

    // Build 66: only an install that never held a key may adopt a helper for a reinstall (see HelperAdoption).
    @Test fun aFreshInstallNeverHeldAKeyEvenWithTheUsbStartKey() {
        val prefs = FakePrefs()
        val store = HelperHub.PrefsNonceStore(prefs)
        assertFalse(store.everHeldKey())
        store.save(NonceSlots(usb = "u", usbAt = 5)) // the "start from a computer" script, written at every start
        assertFalse(store.everHeldKey())
    }

    @Test fun unpairingDoesNotMakeAnInstallLookFresh() {
        val prefs = FakePrefs()
        val store = HelperHub.PrefsNonceStore(prefs)
        store.save(NonceSlots(session = "k", sessionPid = 7, epoch = 3))
        store.save(NonceSlots()) // HandoffNonces.clear()
        assertEquals(NonceSlots(), store.load())
        assertTrue(store.everHeldKey())
    }

    @Test fun aLaunchKeyCounts() {
        val store = HelperHub.PrefsNonceStore(FakePrefs())
        store.save(NonceSlots(launch = "l", launchAt = 1))
        store.save(NonceSlots())
        assertTrue(store.everHeldKey())
    }

    @Test fun anInstallFromBeforeTheMarkCountsThroughWhatItLeft() {
        fun held(vararg kv: Pair<String, Any>) = HelperHub.PrefsNonceStore(FakePrefs().apply { kv.forEach { (k, v) -> values[k] = v } }).everHeldKey()
        assertTrue(held("handedOffAt" to 1_700_000_000_000L)) // unpaired before build 66: slots empty, handoff time kept
        assertTrue(held("resume" to "legacy"))
        assertTrue(held("epoch" to 2L))
        assertFalse(held("epoch" to 0L, "usbAt" to 5L))
    }

    @Test fun anEmptyStoreLoadsWithNoSessionKey() {
        val store = HelperHub.PrefsNonceStore(FakePrefs())
        assertNull(store.load().session)
        assertEquals(NonceSlots(), store.load())
    }
}
