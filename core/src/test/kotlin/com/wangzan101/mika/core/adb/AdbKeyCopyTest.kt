package com.wangzan101.mika.core.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 66: the adb key copy the helper keeps across a reinstall, and its import into a fresh install. */
class AdbKeyCopyTest {
    private class MemKeyStore(var bytes: ByteArray? = null) : AdbKeyStore {
        override fun read(): ByteArray? = bytes?.copyOf()
        override fun write(pkcs8: ByteArray) { bytes = pkcs8.copyOf() }
        override fun clear() { bytes = null }
    }

    private val key = TestTls.client.keyPair.private.encoded

    @Test fun aPairedCopyRoundTrips() {
        val back = AdbKeyCopy.decode(AdbKeyCopy(key, paired = true).encode())!!
        assertArrayEquals(key, back.pkcs8)
        assertTrue(back.paired)
    }

    @Test fun anUnpairedCopyRoundTrips() {
        val back = AdbKeyCopy.decode(AdbKeyCopy(key, paired = false).encode())!!
        assertArrayEquals(key, back.pkcs8)
        assertFalse(back.paired)
    }

    @Test fun anythingElseDecodesToNull() {
        val good = AdbKeyCopy(key, paired = true).encode()
        assertNull(AdbKeyCopy.decode(null))
        assertNull(AdbKeyCopy.decode(ByteArray(0)))
        assertNull(AdbKeyCopy.decode(good.copyOf(good.size - 1))) // truncated
        assertNull(AdbKeyCopy.decode(good + 0.toByte())) // trailing byte
        assertNull(AdbKeyCopy.decode(good.copyOf().also { it[0] = 'X'.code.toByte() })) // magic
        assertNull(AdbKeyCopy.decode(good.copyOf().also { it[4] = 2 })) // version
        assertNull(AdbKeyCopy.decode(AdbKeyCopy(ByteArray(0), paired = true).encode())) // no key
        assertNull(AdbKeyCopy.decode(AdbKeyCopy(ByteArray(AdbKeyCopy.MAX_BYTES), paired = true).encode())) // over the cap
    }

    @Test fun anAdoptedKeyIsTheOneUsedToConnect() {
        val store = MemKeyStore()
        val source = AdbIdentitySource(store, { "mika@test" })
        source.adopt(key)
        assertArrayEquals(key, store.bytes)
        assertEquals(TestTls.client.publicKey, source.forConnect().publicKey)
        assertEquals(AdbKeyState.Loaded, source.state)
        assertArrayEquals(key, source.storedKey())
    }

    @Test fun anAdoptedKeyReplacesOneCreatedMeanwhile() {
        val store = MemKeyStore()
        val source = AdbIdentitySource(store, { "mika@test" })
        source.forConnect() // a new key, which adbd does not trust
        source.adopt(key)
        assertEquals(TestTls.client.publicKey, source.forConnect().publicKey)
    }

    @Test fun anUnreadableCopyLeavesTheStoreAsItWas() {
        val store = MemKeyStore(key.copyOf())
        val source = AdbIdentitySource(store, { "mika@test" })
        assertThrows(AdbKeyUnreadableException::class.java) { source.adopt(byteArrayOf(1, 2, 3)) }
        assertArrayEquals(key, store.bytes)
    }

    @Test fun storedKeyNeverCreatesOne() {
        val store = MemKeyStore()
        assertNull(AdbIdentitySource(store, { "mika@test" }).storedKey())
        assertNull(store.bytes)
    }
}
