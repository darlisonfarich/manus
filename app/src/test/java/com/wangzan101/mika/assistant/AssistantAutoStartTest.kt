package com.wangzan101.mika.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 82: matriz de auto-escuta do gesto, LaunchGate e guard do onboarding. */
class AssistantAutoStartTest {

    @Test fun wakeActiveDoesNothing() {
        for (ready in listOf(true, false)) for (perm in listOf(true, false)) {
            val d = AssistantBridge.autoStart(wakeActive = true, channelReady = ready, recordAudioGranted = perm)
            assertEquals(AssistantBridge.AutoStartAction.NONE_WAKE_ACTIVE, d.action)
            assertTrue("motivo visível", d.reason.isNotBlank())
        }
    }

    @Test fun channelNotReadyWaitsArmedEvenWithoutPermission() {
        for (perm in listOf(true, false)) {
            val d = AssistantBridge.autoStart(wakeActive = false, channelReady = false, recordAudioGranted = perm)
            assertEquals(AssistantBridge.AutoStartAction.WAIT_CHANNEL, d.action)
            assertTrue(d.reason.contains("armada"))
        }
    }

    @Test fun readyWithoutPermissionRequestsPermission() {
        val d = AssistantBridge.autoStart(wakeActive = false, channelReady = true, recordAudioGranted = false)
        assertEquals(AssistantBridge.AutoStartAction.REQUEST_PERMISSION, d.action)
    }

    @Test fun readyWithPermissionRecordsWithSilenceStop() {
        val d = AssistantBridge.autoStart(wakeActive = false, channelReady = true, recordAudioGranted = true)
        assertEquals(AssistantBridge.AutoStartAction.RECORD, d.action)
        assertEquals(1_300L, AssistantBridge.AUTO_SILENCE_STOP_MS)
    }

    @Test fun launchGateConsumesOnlyAfterRecordedSuccess() {
        val gate = AssistantBridge.LaunchGate(1_500)
        // Consulta não consome: falha dupla (sem recordLaunch) não bloqueia retry.
        assertTrue(gate.canLaunch(10_000))
        assertTrue("falha não consome", gate.canLaunch(10_100))
        gate.recordLaunch(10_200)
        assertFalse(gate.canLaunch(10_700))
        assertFalse(gate.canLaunch(11_699))
        assertTrue(gate.canLaunch(11_700))
    }

    @Test fun armExpiresAfter90sAndNeverRecords() {
        val armedAt = 100_000L
        assertTrue(AssistantBridge.isArmValid(armedAt, armedAt))
        assertTrue(AssistantBridge.isArmValid(armedAt, armedAt + 89_999))
        assertFalse(AssistantBridge.isArmValid(armedAt, armedAt + 90_000))
        assertFalse(AssistantBridge.isArmValid(null, armedAt))
        assertFalse("timestamp futuro inválido", AssistantBridge.isArmValid(armedAt, armedAt - 1))
        // Mesmo com canal pronto+permissão, expirado não grava e motivo é visível.
        val d = AssistantBridge.autoStartArmed(armedAt, armedAt + 90_000, busy = false,
            wakeActive = false, channelReady = true, recordAudioGranted = true)
        assertEquals(AssistantBridge.AutoStartAction.EXPIRED, d.action)
        assertTrue(d.reason.contains("expirou"))
    }

    @Test fun busyAtGestureDisarmsInsteadOfFiringLater() {
        val d = AssistantBridge.autoStartArmed(0L, 1_000L, busy = true,
            wakeActive = false, channelReady = true, recordAudioGranted = true)
        assertEquals(AssistantBridge.AutoStartAction.BUSY, d.action)
        assertTrue(d.reason.isNotBlank())
        // Dentro da validade e livre, matriz normal segue valendo.
        val ok = AssistantBridge.autoStartArmed(0L, 1_000L, busy = false,
            wakeActive = false, channelReady = true, recordAudioGranted = true)
        assertEquals(AssistantBridge.AutoStartAction.RECORD, ok.action)
    }

    @Test fun launchGateReserveIsAtomicAndReleaseOnFailure() {
        val gate = AssistantBridge.LaunchGate(1_500)
        assertTrue(gate.tryReserve(10_000))
        assertFalse("segunda reserva na janela perde", gate.tryReserve(10_100))
        gate.release(10_100) // reserva alheia: não libera
        assertFalse(gate.tryReserve(10_200))
        gate.release(10_000) // falha da própria abertura: não consome
        assertTrue("retry após falha", gate.tryReserve(10_300))
        assertFalse(gate.tryReserve(11_799))
        assertTrue(gate.tryReserve(11_800))
    }

    @Test fun onboardingNeverTramplesGesture() {
        assertTrue(AssistantBridge.onboardingMayStart(openAssistant = false, autoStartPending = false))
        assertFalse(AssistantBridge.onboardingMayStart(openAssistant = true, autoStartPending = false))
        assertFalse(AssistantBridge.onboardingMayStart(openAssistant = false, autoStartPending = true))
        assertFalse(AssistantBridge.onboardingMayStart(openAssistant = true, autoStartPending = true))
    }
}
