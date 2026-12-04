package com.wangzan101.mika.core.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 66: uninstall + reinstall comes back with zero touches (orphan wait, adoption). */
class HelperAdoptionTest {
    private class MemStore : NonceStore {
        var slots = NonceSlots()
        override fun load() = slots
        override fun save(slots: NonceSlots) { this.slots = slots }
    }

    private fun allowed(
        marker: Boolean = true, verdict: Attach = Attach.Refused, epoch: Long = 1, slots: NonceSlots = NonceSlots(), everHeldKey: Boolean = false,
    ) = HelperAdoption.allowed(marker, verdict, epoch, slots, everHeldKey)

    @Test fun aFreshInstallAdoptsAHelperThatAsks() = assertTrue(allowed())

    @Test fun theUsbStartKeyMintedAtEveryStartDoesNotCount() = assertTrue(allowed(slots = NonceSlots(usb = "u", usbAt = 5)))

    @Test fun noMarkerNoAdoption() = assertFalse(allowed(marker = false))

    @Test fun anInstallThatEverHeldAKeyNeverAdopts() {
        assertFalse(allowed(everHeldKey = true))
        assertFalse(allowed(slots = NonceSlots(session = "s")))
        assertFalse(allowed(slots = NonceSlots(launch = "l", launchAt = 1)))
        assertFalse(allowed(slots = NonceSlots(epoch = 3)))
        assertFalse(allowed(slots = NonceSlots(sessionPid = 42)))
    }

    @Test fun onlyAMissingProofGoesThisWay() {
        assertFalse(allowed(verdict = Attach.Verified("k", 1, 9, fromStartKey = true)))
        assertFalse(allowed(verdict = Attach.Renegotiate(4)))
        assertFalse(allowed(epoch = 0))
    }

    @Test fun adoptMintsASessionKeyTheNextReconnectionProvesWith() {
        val store = MemStore()
        val nonces = HandoffNonces(store, clock = { 1_000L }) { "minted" }
        val key = nonces.adopt(pid = 77, epoch = 1)
        assertEquals("minted", key)
        assertEquals(NonceSlots(session = "minted", sessionPid = 77, epoch = 1), store.slots)
        val next = nonces.verify(HandoffNonces.proof(key!!, 2, 2000, 77), 2, 2000, 77)
        assertTrue(next is Attach.Verified && !next.fromStartKey)
    }

    @Test fun adoptRechecksUnderTheLock() {
        val store = MemStore()
        val nonces = HandoffNonces(store, clock = { 1_000L }) { "x" }
        store.slots = NonceSlots(launch = "l", launchAt = 1_000L)
        assertNull(nonces.adopt(pid = 77, epoch = 1))
        store.slots = NonceSlots(session = "s", sessionPid = 5, epoch = 2)
        assertNull(nonces.adopt(pid = 77, epoch = 3))
        store.slots = NonceSlots()
        assertNull(nonces.adopt(pid = 77, epoch = 0))
        assertNotNull(nonces.adopt(pid = 77, epoch = 1))
    }

    @Test fun theAdoptArgumentIsOnlyInTheOrphanCommand() {
        val plain = HelperHandoff.command("/data/app/x/base.apk", "p", 10234, "pin")
        val adopt = HelperHandoff.command("/data/app/x/base.apk", "p", 10234, "pin", adopt = true)
        assertFalse(plain.contains(HelperHandoff.ADOPT_ARG))
        assertTrue(adopt.contains("'pin' ${HelperHandoff.ADOPT_ARG} >/dev/null"))
        assertEquals(plain, adopt.replace(" ${HelperHandoff.ADOPT_ARG}", ""))
    }

    @Test fun orphanPollsEverySecondFor2MinutesThenEvery5sUntil10ThenEvery30s() {
        // The reinstalled app tries its own adbd launch ~3 s after its process starts: the first polls must beat it.
        assertEquals(1_000L, HelperOrphanWait.delayMs(0))
        assertEquals(1_000L, HelperOrphanWait.delayMs(2 * 60_000L - 1))
        assertEquals(5_000L, HelperOrphanWait.delayMs(2 * 60_000L))
        assertEquals(5_000L, HelperOrphanWait.delayMs(10 * 60_000L - 1))
        assertEquals(30_000L, HelperOrphanWait.delayMs(10 * 60_000L))
        assertEquals(30_000L, HelperOrphanWait.delayMs(7 * 24 * 3_600_000L)) // no limit
    }

    @Test fun anIdleHelperStillLooksAtTheInstallEvery30s() = assertEquals(30_000L, HelperOrphanWait.IDLE_CHECK_MS)

    @Test fun anotherAppUidOfTheSameUserMayBeTheReinstall() {
        assertTrue(HelperOrphanWait.mayBeReinstall(10250, 10234)) // reinstall with a new uid
        assertFalse(HelperOrphanWait.mayBeReinstall(10234, 10234)) // the app itself: the redeliver path
        assertFalse(HelperOrphanWait.mayBeReinstall(1000, 10234)) // system uid
        assertFalse(HelperOrphanWait.mayBeReinstall(99_123, 10234)) // isolated process uid
        assertFalse(HelperOrphanWait.mayBeReinstall(1_010_250, 10234)) // another Android user
        assertTrue(HelperOrphanWait.mayBeReinstall(1_010_250, 1_010_234)) // same secondary user
    }

    @Test fun orphanedMeansGoneOrANewInstall() {
        val base = InstallState.Installed(10234, 111L)
        assertTrue(HelperOrphanWait.orphaned(base, InstallState.Gone))
        assertFalse(HelperOrphanWait.orphaned(base, InstallState.Unknown))
        assertFalse(HelperOrphanWait.orphaned(base, InstallState.Installed(10234, 111L))) // same install (or an update)
        assertTrue(HelperOrphanWait.orphaned(base, InstallState.Installed(10250, 111L))) // another uid
        assertTrue(HelperOrphanWait.orphaned(base, InstallState.Installed(10234, 222L))) // reinstalled, same uid
        // First-install time unknown at start: only the uid tells
        assertFalse(HelperOrphanWait.orphaned(InstallState.Installed(10234, 0L), InstallState.Installed(10234, 222L)))
    }

    @Test fun reinstalledOnlyWhenInstalledAgain() {
        val base = InstallState.Installed(10234, 111L)
        assertFalse(HelperOrphanWait.reinstalled(base, InstallState.Gone))
        assertFalse(HelperOrphanWait.reinstalled(base, InstallState.Unknown))
        assertFalse(HelperOrphanWait.reinstalled(base, base))
        assertTrue(HelperOrphanWait.reinstalled(base, InstallState.Installed(10250, 333L)))
    }
}
