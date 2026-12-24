package com.darlisonfarich.gadgetlink

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GadgetStateSnapshotTest {
    @get:Rule val tmp = TemporaryFolder()

    private val token = "mgst_" + "A".repeat(42) + "A"
    private val mac = "02:a4:35:c4:a4:35"

    private fun pairingJson(extra: Int = 0) = buildJsonObject {
        put("access_token", "access-1")
        put("refresh_token", "hatch_refresh:refresh-1")
        put("access_token_saved_at", 1_764_000_000L)
        put("api_url_v2", "https://api.muse.ai")
        put("noise_host", "noise.muse.ai")
        put("username", "owner")
        put("sdk_token_hint", token.take(12))
        put("networks", "x".repeat(extra))
    }

    private fun paired(dir: File = tmp.newFolder()): GadgetState = GadgetState(dir).apply {
        saveJson(GadgetState.IDENTITY_FILE, buildJsonObject { put("mac", mac) })
        saveSdkToken(token)
        saveJson(GadgetState.PAIRING_FILE, pairingJson())
    }

    @Test fun aFreshInstallGetsTheSameGadgetBack() {
        val bytes = GadgetStateSnapshot.capture(paired())
        assertNotNull(bytes)

        val fresh = GadgetState(tmp.newFolder())
        assertTrue(GadgetStateSnapshot.isFresh(fresh))
        assertEquals(GadgetStateSnapshot.Restore.Restored, GadgetStateSnapshot.restore(fresh, bytes!!))
        // Same node id (homelink-a435c4), same token, the exact current device tokens.
        assertEquals(mac, fresh.loadOrCreateIdentity().mac)
        assertEquals(token, fresh.sdkToken())
        assertEquals(pairingJson(), fresh.pairing())
    }

    @Test fun localStateIsNeverOverwritten() {
        val bytes = GadgetStateSnapshot.capture(paired())!!
        // Someone already pasted a token (or a new identity was made): the copy must not replace it.
        val local = GadgetState(tmp.newFolder()).apply { saveSdkToken("mgst_" + "B".repeat(42) + "A") }
        assertEquals(GadgetStateSnapshot.Restore.LocalStateExists, GadgetStateSnapshot.restore(local, bytes))
        assertEquals("mgst_" + "B".repeat(42) + "A", local.sdkToken())
        assertNull(local.pairing())
    }

    @Test fun nothingToKeepIsNull() {
        assertNull(GadgetStateSnapshot.capture(GadgetState(tmp.newFolder())))
    }

    @Test fun bytesHavePairingOnlyWhenTheCopyCarriesPairing() {
        val pairedBytes = GadgetStateSnapshot.capture(paired())!!
        assertTrue(GadgetStateSnapshot.bytesHavePairing(pairedBytes))
        val unpaired = GadgetState(tmp.newFolder()).apply {
            saveJson(GadgetState.IDENTITY_FILE, buildJsonObject { put("mac", mac) })
        }
        val unpairedBytes = GadgetStateSnapshot.capture(unpaired)!!
        assertTrue(!GadgetStateSnapshot.bytesHavePairing(unpairedBytes))
        assertTrue(!GadgetStateSnapshot.bytesHavePairing("not-json".toByteArray()))
    }

    @Test fun anUnpairedGadgetKeepsItsIdentityAndTokenOnly() {
        val state = paired().apply { delete(GadgetState.PAIRING_FILE) }
        val fresh = GadgetState(tmp.newFolder())
        assertEquals(GadgetStateSnapshot.Restore.Restored, GadgetStateSnapshot.restore(fresh, GadgetStateSnapshot.capture(state)!!))
        assertEquals(mac, fresh.loadOrCreateIdentity().mac)
        assertNull(fresh.pairing()) // the owner unpaired: a reinstall must not bring the pairing back
    }

    @Test fun aBrokenOrForeignCopyIsRefusedAndWritesNothing() {
        fun refused(json: String) {
            val fresh = GadgetState(tmp.newFolder())
            val result = GadgetStateSnapshot.restore(fresh, json.toByteArray())
            assertTrue(json, result is GadgetStateSnapshot.Restore.Invalid)
            assertTrue(GadgetStateSnapshot.isFresh(fresh))
        }
        refused("not json")
        refused("""{"v":2,"identity":{"mac":"$mac"}}""")
        refused("""{"v":1,"identity":{"mac":"not-a-mac"}}""")
        refused("""{"v":1,"identity":{"mac":"$mac"},"sdk_token":"mgst_short"}""")
        refused("""{"v":1,"identity":{"mac":"$mac"},"pairing":{"access_token":"a"}}""")
        refused("""{"v":1}""")
    }

    @Test fun anOversizedPairingFallsBackToTheFieldsTheLinkUses() {
        val state = paired().apply { saveJson(GadgetState.PAIRING_FILE, pairingJson(extra = 6000)) }
        val bytes = GadgetStateSnapshot.capture(state, maxBytes = 2048)!!
        assertTrue(bytes.size <= 2048)
        val restored = GadgetState(tmp.newFolder())
        assertEquals(GadgetStateSnapshot.Restore.Restored, GadgetStateSnapshot.restore(restored, bytes))
        val p = restored.pairing()!!
        assertEquals(JsonPrimitive("hatch_refresh:refresh-1"), p["refresh_token"])
        assertEquals(JsonPrimitive("owner"), p["username"])
        assertNull(p["networks"])
    }

    @Test fun tooBigEvenWhenTrimmedIsNull() {
        val state = paired().apply {
            saveJson(GadgetState.PAIRING_FILE, JsonObject(pairingJson() + ("access_token" to JsonPrimitive("a".repeat(5000)))))
        }
        assertNull(GadgetStateSnapshot.capture(state, maxBytes = 2048))
    }

    @Test fun everyWriteAndDeleteTellsTheMirror() {
        var changes = 0
        val state = GadgetState(tmp.newFolder()) { changes++ }
        state.loadOrCreateIdentity()
        state.saveSdkToken(token)
        state.saveJson(GadgetState.PAIRING_FILE, pairingJson())
        state.delete(GadgetState.PAIRING_FILE)
        assertEquals(4, changes)
        // A mirror that throws never breaks a save.
        val failing = GadgetState(tmp.newFolder()) { error("mirror down") }
        failing.saveSdkToken(token)
        assertEquals(token, failing.sdkToken())
    }

    @Test fun theCopyIsCompactJsonWithAVersion() {
        val bytes = GadgetStateSnapshot.capture(paired())!!
        val json = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
        assertEquals(JsonPrimitive(1), json["v"])
        assertArrayEquals(bytes, GadgetStateSnapshot.capture(paired())!!)
    }
    // Build 65: a cópia do ajudante volta por cima da identidade nova que o link sorteou antes de o ajudante subir.
    @Test fun theHelperCopyReplacesAnUnpairedIdentityAndBringsThePairingBack() {
        val bytes = GadgetStateSnapshot.capture(paired())!!
        val fresh = GadgetState(tmp.newFolder())
        val sorted = fresh.loadOrCreateIdentity()
        assertTrue(sorted.mac != mac)
        assertEquals(GadgetStateSnapshot.Restore.Restored, GadgetStateSnapshot.restoreOverUnpaired(fresh, bytes))
        assertEquals(mac, (fresh.loadJson(GadgetState.IDENTITY_FILE)!!["mac"] as JsonPrimitive).content)
        assertEquals(pairingJson(), fresh.pairing())
        assertEquals(token, fresh.sdkToken())
        assertTrue(GadgetStateSnapshot.isPaired(fresh))
    }

    @Test fun aPairedLinkIsNeverReplacedByTheHelperCopy() {
        val other = GadgetState(tmp.newFolder()).apply {
            saveJson(GadgetState.IDENTITY_FILE, buildJsonObject { put("mac", "02:00:00:00:00:01") })
            saveJson(GadgetState.PAIRING_FILE, pairingJson())
        }
        val bytes = GadgetStateSnapshot.capture(paired())!!
        assertEquals(GadgetStateSnapshot.Restore.LocalStateExists, GadgetStateSnapshot.restoreOverUnpaired(other, bytes))
        assertEquals("02:00:00:00:00:01", (other.loadJson(GadgetState.IDENTITY_FILE)!!["mac"] as JsonPrimitive).content)
    }

    @Test fun aCopyWithoutPairingDoesNotSwapOneIdentityForAnother() {
        val unpairedCopy = GadgetStateSnapshot.capture(GadgetState(tmp.newFolder()).apply {
            saveJson(GadgetState.IDENTITY_FILE, buildJsonObject { put("mac", mac) })
        })!!
        val fresh = GadgetState(tmp.newFolder())
        val sorted = fresh.loadOrCreateIdentity()
        assertTrue(GadgetStateSnapshot.restoreOverUnpaired(fresh, unpairedCopy) is GadgetStateSnapshot.Restore.Invalid)
        assertEquals(sorted.mac, (fresh.loadJson(GadgetState.IDENTITY_FILE)!!["mac"] as JsonPrimitive).content)
        assertTrue(GadgetStateSnapshot.restoreOverUnpaired(fresh, "{}".toByteArray()) is GadgetStateSnapshot.Restore.Invalid)
        assertNull(fresh.pairing())
    }
}