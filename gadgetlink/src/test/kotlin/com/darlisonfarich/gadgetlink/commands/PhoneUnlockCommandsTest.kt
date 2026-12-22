package com.darlisonfarich.gadgetlink.commands

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneUnlockCommandsTest {
    private class Fake(var wakeOutcome: UnlockOutcome, var unlockOutcome: UnlockOutcome) : UnlockEngine {
        var wakes = 0; var unlocks = 0
        override fun wake() = wakeOutcome.also { wakes++ }
        override fun unlock() = unlockOutcome.also { unlocks++ }
    }

    private fun specs(engine: UnlockEngine, log: MutableList<String>) =
        PhoneUnlockCommands.specs(engine) { log += it }.associateBy { it.name }

    @Test fun specsTakeNoParametersSoNoCredentialCanCrossTheWire() {
        val log = mutableListOf<String>()
        val s = specs(Fake(UnlockOutcome("awake"), UnlockOutcome("unlocked")), log)
        for (name in PhoneUnlockCommands.NAMES) {
            val spec = s.getValue(name)
            assertTrue(spec.implemented); assertTrue(spec.writes)
            assertTrue(spec.required.isEmpty() && spec.optional.isEmpty())
            val wire = spec.wire().toString()
            assertFalse(wire.contains("pin", ignoreCase = true))
            assertFalse(wire.contains("password", ignoreCase = true))
            assertFalse(wire.contains("credential\"", ignoreCase = true))
        }
    }

    @Test fun credentialShapedParamsAreRefusedAndNeverLoggedOrEchoed() {
        val secret = "sentinel-secret-value"
        val log = mutableListOf<String>()
        val fake = Fake(UnlockOutcome("awake"), UnlockOutcome("unlocked"))
        val s = specs(fake, log)
        val params = buildJsonObject { put("pin", secret) }
        val r = s.getValue("phone.unlock").handler.run(params) as CommandResult.Err
        assertEquals(ErrorCode.LOCAL_GATE_DENIED, r.code)
        assertEquals("unexpected_parameters", r.detail)
        assertEquals(0, fake.unlocks)
        assertFalse(log.joinToString().contains(secret))
        assertFalse(r.detail!!.contains(secret))
    }

    @Test fun failedAttemptIsNamedAndLatchBlocksRetryUntilReconfigured() {
        // Espelha o motor antigo: 1ª falha trava (attempt_blocked persistente no
        // aparelho); a 2ª chamada nem tenta credencial de novo.
        val log = mutableListOf<String>()
        var attempts = 0
        val engine = object : UnlockEngine {
            override fun wake() = UnlockOutcome("awake", awake = true, locked = true)
            override fun unlock(): UnlockOutcome {
                attempts++
                return if (attempts == 1)
                    UnlockOutcome("unlock_failed", awake = true, locked = true,
                        credentialConfigured = true, attemptBlocked = true)
                else UnlockOutcome("attempt_blocked", awake = true, locked = true,
                    credentialConfigured = true, attemptBlocked = true)
            }
        }
        val s = specs(engine, log)
        val first = s.getValue("phone.unlock").handler.run(JsonObject(emptyMap())) as CommandResult.Err
        assertEquals("unlock_failed", first.detail)
        val second = s.getValue("phone.unlock").handler.run(JsonObject(emptyMap())) as CommandResult.Err
        assertEquals(ErrorCode.LOCAL_GATE_DENIED, second.code)
        assertEquals("attempt_blocked", second.detail)
        assertTrue(log.any { it.contains("attempt_blocked") })
    }

    @Test fun wakeOnlyWakesAndReportsStillLocked() {
        val log = mutableListOf<String>()
        val fake = Fake(UnlockOutcome("awake", awake = true, locked = true), UnlockOutcome("unlocked"))
        val s = specs(fake, log)
        val r = s.getValue("phone.wake").handler.run(JsonObject(emptyMap())) as CommandResult.Ok
        assertEquals(1, fake.wakes); assertEquals(0, fake.unlocks)
        assertTrue(r.payload.toString().contains("\"locked\":true"))
    }

    @Test fun gateAndUnknownStatusesAreNamedWithoutEchoingEngineText() {
        val log = mutableListOf<String>()
        for ((status, code) in listOf(
            "disabled" to ErrorCode.LOCAL_GATE_DENIED,
            "credential_required" to ErrorCode.LOCAL_GATE_DENIED,
            "first_unlock_required" to ErrorCode.LOCAL_GATE_DENIED,
            "helper_unavailable" to ErrorCode.UNAVAILABLE,
            "key_inject_denied" to ErrorCode.EXECUTOR_ERROR,
        )) {
            val s = specs(Fake(UnlockOutcome(status), UnlockOutcome(status)), log)
            val r = s.getValue("phone.unlock").handler.run(JsonObject(emptyMap())) as CommandResult.Err
            assertEquals(status, r.detail); assertEquals(code, r.code)
        }
        val leaky = "weird status with sentinel-secret-value"
        val s = specs(Fake(UnlockOutcome(leaky), UnlockOutcome(leaky)), log)
        val r = s.getValue("phone.unlock").handler.run(JsonObject(emptyMap())) as CommandResult.Err
        assertEquals("unlock_failed", r.detail)
        assertFalse(log.joinToString().contains("sentinel-secret-value"))
    }

    @Test fun engineExceptionBecomesNamedErrorWithoutMessage() {
        val log = mutableListOf<String>()
        val engine = object : UnlockEngine {
            override fun wake(): UnlockOutcome = throw RuntimeException("sentinel-secret-value")
            override fun unlock(): UnlockOutcome = throw RuntimeException("sentinel-secret-value")
        }
        val s = specs(engine, log)
        val r = s.getValue("phone.wake").handler.run(JsonObject(emptyMap())) as CommandResult.Err
        assertEquals("unlock_engine_failed", r.detail)
        assertFalse(log.joinToString().contains("sentinel-secret-value"))
        assertEquals(JsonPrimitive("x").content, "x") // sanity: json dep present
    }
}
