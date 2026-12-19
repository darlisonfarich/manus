package com.wangzan101.mika.gadget

import com.wangzan101.mika.gadget.LinkWatchdogPlan.Fire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkWatchdogPlanTest {
    @Test fun withTheServiceUpTheWatchdogNudgesTheLink() {
        assertEquals(Fire.NUDGE, LinkWatchdogPlan.onFire(serviceAlive = true, linkEnabled = true, hasPairing = true))
    }

    @Test fun aProcessKilledWithoutTheServiceStoppingBringsTheLinkBack() {
        assertEquals(Fire.RESUME, LinkWatchdogPlan.onFire(serviceAlive = false, linkEnabled = true, hasPairing = true))
    }

    @Test fun theOwnersChoiceEndsTheWatchdog() {
        // Turned off by the owner, or no pairing: the watchdog never resurrects a link nobody wants.
        for (alive in listOf(true, false)) {
            assertEquals(Fire.END, LinkWatchdogPlan.onFire(alive, linkEnabled = false, hasPairing = true))
            assertEquals(Fire.END, LinkWatchdogPlan.onFire(alive, linkEnabled = true, hasPairing = false))
        }
    }

    // Build 86 (1): job reagenda após fire quando o link devia estar de pé.
    @Test fun jobReschedulesAfterFire() {
        val a = LinkWatchdogPlan.onJobFire(false, true, LinkWatchdogPlan.PairingPresence.Paired)
        assertTrue(LinkWatchdogPlan.LayerAction.RESCHEDULE_JOB in a)
        assertTrue(LinkWatchdogPlan.LayerAction.RESUME_OR_NUDGE in a)
    }

    // Build 86 (2): serviço zumbi (não vivo de verdade) -> RESUME, não NUDGE.
    @Test fun resumeKillsZombieService() {
        assertEquals(Fire.RESUME, LinkWatchdogPlan.onFire(false, true, LinkWatchdogPlan.PairingPresence.Paired))
        assertEquals(Fire.NUDGE, LinkWatchdogPlan.onFire(true, true, LinkWatchdogPlan.PairingPresence.Paired))
    }

    // Build 86 (3): morte limpa/terminal/ilegível não cancela o resgate.
    @Test fun cleanDeathAndUnknownDoNotCancelRescue() {
        assertTrue(LinkWatchdogPlan.LayerAction.CANCEL_ALL !in
            LinkWatchdogPlan.onServiceDeath(true, LinkWatchdogPlan.PairingPresence.Paired))
        assertTrue(LinkWatchdogPlan.LayerAction.CANCEL_ALL !in LinkWatchdogPlan.onTerminalState())
        assertEquals(Fire.RESUME, LinkWatchdogPlan.onFire(false, true, LinkWatchdogPlan.PairingPresence.Unknown))
        assertEquals(Fire.END, LinkWatchdogPlan.onFire(false, true, LinkWatchdogPlan.PairingPresence.Absent))
    }

    @Test fun theAlarmIsExactWheneverTheSystemAllowsIt() {
        assertTrue("Android 11 has no exact-alarm permission", LinkWatchdogPlan.exact(30) { false })
        assertTrue(LinkWatchdogPlan.exact(34) { true })
        assertFalse(LinkWatchdogPlan.exact(34) { false })
    }

    @Test fun theWatchdogComesBackWellInsideTheHoldTimeout() {
        assertTrue("four missed passes before the hold lapses", LinkWatchdogPlan.INTERVAL_MS * 4 <= LinkCpuHold.MAX_HOLD_MS)
        assertEquals(2 * 60_000L, LinkWatchdogPlan.INTERVAL_MS)
    }

    @Test fun theReleaseLineSaysHowLongTheCpuWasHeld() {
        assertEquals("link: cpu awake off after 0 min", LinkWatchdogPlan.releaseLine(59_999))
        assertEquals("link: cpu awake off after 492 min", LinkWatchdogPlan.releaseLine(492 * 60_000L + 1))
    }
}
