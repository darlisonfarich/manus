package com.wangzan101.mika.gadget

import com.darlisonfarich.gadgetlink.GadgetState
import com.darlisonfarich.gadgetlink.GadgetStateSnapshot
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PairingRescueTest {
    @get:Rule val tmp = TemporaryFolder()

    private class FakeVault(var stored: ByteArray? = null, override val maxBytes: Int = 4096, var failing: Boolean = false) : RescueVault {
        var reads = 0
        var writes = 0
        override fun read(timeoutMs: Long): ByteArray? { reads++; if (failing) error("no play services"); return stored }
        override fun write(bytes: ByteArray) { if (failing) error("no play services"); writes++; stored = bytes }
        override fun clear() { if (failing) error("no play services"); writes++; stored = null }
    }

    private val token = "mgst_" + "A".repeat(42) + "A"

    private fun paired() = GadgetState(tmp.newFolder()).apply {
        saveJson(GadgetState.IDENTITY_FILE, buildJsonObject { put("mac", "02:a4:35:c4:a4:35") })
        saveSdkToken(token)
        saveJson(GadgetState.PAIRING_FILE, buildJsonObject {
            put("access_token", "access-1"); put("refresh_token", "hatch_refresh:r1"); put("access_token_saved_at", 1L)
        })
    }

    @Test fun reinstallBringsTheSameGadgetBack() {
        val vault = FakeVault()
        assertEquals("stored", PairingRescue.mirrorOnce(paired(), vault))
        val fresh = GadgetState(tmp.newFolder())
        assertEquals(PairingRescue.Outcome.RESTORED, PairingRescue.restore(fresh, vault))
        assertEquals("02:a4:35:c4:a4:35", fresh.loadOrCreateIdentity().mac)
        assertEquals(token, fresh.sdkToken())
    }

    @Test fun localStateIsNotEvenAskedAbout() {
        val vault = FakeVault(stored = "anything".toByteArray())
        assertEquals(PairingRescue.Outcome.LOCAL_STATE, PairingRescue.restore(paired(), vault))
        assertEquals(0, vault.reads)
    }

    @Test fun noCopyAndBrokenCopyAndNoVaultAreNamedApart() {
        assertEquals(PairingRescue.Outcome.NO_COPY, PairingRescue.restore(GadgetState(tmp.newFolder()), FakeVault()))
        assertEquals(PairingRescue.Outcome.INVALID,
            PairingRescue.restore(GadgetState(tmp.newFolder()), FakeVault(stored = "{\"v\":9}".toByteArray())))
        val fresh = GadgetState(tmp.newFolder())
        assertEquals(PairingRescue.Outcome.UNAVAILABLE, PairingRescue.restore(fresh, FakeVault(failing = true)))
        assertTrue(GadgetStateSnapshot.isFresh(fresh))
    }

    @Test fun theCopyFollowsTheLocalStateIncludingItsRemoval() {
        val vault = FakeVault()
        val state = paired()
        PairingRescue.mirrorOnce(state, vault)
        // Token rotated: the copy must carry the new refresh token, not the old one.
        state.saveJson(GadgetState.PAIRING_FILE, buildJsonObject {
            put("access_token", "access-2"); put("refresh_token", "hatch_refresh:r2"); put("access_token_saved_at", 2L)
        })
        PairingRescue.mirrorOnce(state, vault)
        assertArrayEquals(GadgetStateSnapshot.capture(state), vault.stored)
        // Everything removed on purpose: a reinstall must not bring it back.
        listOf(GadgetState.IDENTITY_FILE, GadgetState.PAIRING_FILE, GadgetState.SDK_TOKEN_FILE).forEach(state::delete)
        assertEquals("cleared", PairingRescue.mirrorOnce(state, vault))
        assertNull(vault.stored)
    }

    @Test fun aCopyThatDoesNotFitKeepsTheOldOneAndAFailingVaultChangesNothing() {
        val old = "old".toByteArray()
        val tiny = FakeVault(stored = old, maxBytes = 16)
        assertEquals("too_big", PairingRescue.mirrorOnce(paired(), tiny))
        assertArrayEquals(old, tiny.stored)
        assertEquals("unavailable", PairingRescue.mirrorOnce(paired(), FakeVault(failing = true)))
    }

    @Test fun anExistingPairingIsCopiedAtStartWithoutWaitingForAChange() {
        // The 0.1.57 update kept the pairing but wrote no copy: nothing changed, so the mirror never ran.
        PairingRescue.resetForTest()
        val state = paired()
        val vault = FakeVault()
        PairingRescue.seed(state.dir) { vault }
        PairingRescue.awaitIdle()
        assertArrayEquals(GadgetStateSnapshot.capture(state, vault.maxBytes), vault.stored)
    }

    @Test fun beforeTheCopyHadItsChanceTheMirrorWritesNothing() {
        // A fresh install that made a new identity before the restore must not overwrite the good copy.
        PairingRescue.resetForTest()
        val good = "good copy".toByteArray()
        val vault = FakeVault(stored = good)
        PairingRescue.mirrorDir(paired().dir) { vault }
        PairingRescue.awaitIdle()
        assertArrayEquals(good, vault.stored)
        assertEquals(0, vault.writes)
    }

    @Test fun aVaultThatDoesNotAnswerNeverHoldsTheLinkTwice() {
        // Without Google Play services the vault fails at once: begin -> restoreThen -> begin must not loop.
        PairingRescue.resetForTest()
        val original = PairingRescue.post
        PairingRescue.post = { it() }
        try {
            val dir = tmp.newFolder()
            assertTrue(PairingRescue.pending(dir))
            val outcomes = mutableListOf<PairingRescue.Outcome?>()
            PairingRescue.restoreThen(dir, { FakeVault(failing = true) }) { outcomes += it }
            PairingRescue.awaitIdle()
            assertEquals(listOf(PairingRescue.Outcome.UNAVAILABLE), outcomes)
            assertFalse(PairingRescue.pending(dir)) // the link goes ahead now
            // A later call does not try again in this run, and answers at once.
            val vault = FakeVault(stored = GadgetStateSnapshot.capture(paired()))
            PairingRescue.restoreThen(dir, { vault }) { outcomes += it }
            PairingRescue.awaitIdle()
            assertEquals(listOf(PairingRescue.Outcome.UNAVAILABLE, null), outcomes)
            assertEquals(0, vault.reads)
            // And the unreadable copy is never overwritten in this run.
            PairingRescue.mirrorDir(paired().dir) { vault }
            PairingRescue.awaitIdle()
            assertEquals(0, vault.writes)
        } finally {
            PairingRescue.post = original
        }
    }

    @Test fun aRestoredCopyIsFollowedFromThenOn() {
        PairingRescue.resetForTest()
        val original = PairingRescue.post
        PairingRescue.post = { it() }
        try {
            val vault = FakeVault(stored = GadgetStateSnapshot.capture(paired()))
            val dir = tmp.newFolder()
            var outcome: PairingRescue.Outcome? = null
            PairingRescue.restoreThen(dir, { vault }) { outcome = it }
            PairingRescue.awaitIdle()
            assertEquals(PairingRescue.Outcome.RESTORED, outcome)
            assertFalse(PairingRescue.pending(dir))
            PairingRescue.awaitIdle()
            assertTrue(vault.writes >= 1) // the mirror took over right after the restore
        } finally {
            PairingRescue.post = original
        }
    }
    // -- Build 65: a segunda cópia, com o ajudante ----------------------------------------------------------------------

    /** A marca "esta instalação teve pareamento", como as preferências do app: some só com a desinstalação. */
    private class FakeMark(var value: Boolean? = null) : PairingRescue.PairedMark {
        override fun get() = value
        override fun set(paired: Boolean) { value = paired }
    }

    @Test fun theHelperCopyFollowsOnlyAPairedLink() {
        val helper = FakeVault()
        val mark = FakeMark()
        assertEquals("stored", PairingRescue.mirrorHelperOnce(paired(), helper, mark))
        assertEquals(true, mark.value)
        val stored = helper.stored!!
        // A reinstalação apaga a marca com os dados, sobe sem pareamento e sorteia outra identidade: a cópia boa fica.
        val reinstalled = GadgetState(tmp.newFolder()).apply { loadOrCreateIdentity() }
        assertNull(PairingRescue.mirrorHelperOnce(reinstalled, helper, FakeMark()))
        assertArrayEquals(stored, helper.stored)
    }

    @Test fun aLinkUndoneTakesTheHelperCopyWithItEvenAfterTheAppDied() {
        // Revisão do PR 53: o dono desfaz, o app morre antes da limpeza; no processo novo a marca gravada ainda diz que
        // esta instalação teve pareamento, então o link sem pareamento é um link desfeito, nunca uma reinstalação.
        val helper = FakeVault()
        val mark = FakeMark()
        val state = paired()
        PairingRescue.mirrorHelperOnce(state, helper, mark)
        state.delete(GadgetState.PAIRING_FILE)
        assertEquals(PairingRescue.Outcome.CLEARED, PairingRescue.helperOnUnpaired(state, helper, mark))
        assertNull(helper.stored)
        assertEquals(false, mark.value)
        assertFalse(GadgetStateSnapshot.isPaired(state))
    }

    @Test fun aClearThatCouldNotReachTheHelperStaysPending() {
        val helper = FakeVault()
        val mark = FakeMark()
        val state = paired()
        PairingRescue.mirrorHelperOnce(state, helper, mark)
        state.delete(GadgetState.PAIRING_FILE)
        helper.failing = true
        assertEquals("unavailable", PairingRescue.mirrorHelperOnce(state, helper, mark))
        assertEquals(true, mark.value)
        helper.failing = false
        assertEquals("cleared", PairingRescue.mirrorHelperOnce(state, helper, mark))
        assertNull(helper.stored)
        assertEquals(false, mark.value)
    }

    @Test fun aReinstallThatCameUpUnpairedGetsTheSameGadgetBackFromTheHelper() {
        val helper = FakeVault()
        PairingRescue.mirrorHelperOnce(paired(), helper, FakeMark())
        val reinstalled = GadgetState(tmp.newFolder()).apply { loadOrCreateIdentity() }
        val mark = FakeMark()
        assertEquals(PairingRescue.Outcome.RESTORED, PairingRescue.helperOnUnpaired(reinstalled, helper, mark))
        assertEquals("02:a4:35:c4:a4:35", reinstalled.loadOrCreateIdentity().mac)
        assertTrue(GadgetStateSnapshot.isPaired(reinstalled))
        assertEquals(true, mark.value)
    }

    @Test fun theHelperCopyNeverTouchesAPairedLinkAndSaysWhenItIsAway() {
        val helper = FakeVault()
        PairingRescue.mirrorHelperOnce(paired(), helper, FakeMark())
        assertEquals(PairingRescue.Outcome.LOCAL_STATE, PairingRescue.helperOnUnpaired(paired(), helper, FakeMark()))
        val unpaired = GadgetState(tmp.newFolder()).apply { loadOrCreateIdentity() }
        assertEquals(PairingRescue.Outcome.NO_COPY, PairingRescue.restoreFromHelperOnce(unpaired, FakeVault()))
        assertEquals(PairingRescue.Outcome.NO_COPY, PairingRescue.restoreFromHelperOnce(unpaired, FakeVault(stored = ByteArray(0))))
        assertEquals(PairingRescue.Outcome.UNAVAILABLE, PairingRescue.restoreFromHelperOnce(unpaired, FakeVault(failing = true)))
        assertEquals("unavailable", PairingRescue.mirrorHelperOnce(paired(), FakeVault(failing = true), FakeMark()))
        assertFalse(GadgetStateSnapshot.isPaired(unpaired))
    }
}