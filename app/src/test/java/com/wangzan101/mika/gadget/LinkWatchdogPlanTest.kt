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

    @Test fun zombieStartedWithDeadSupervisorOrExecutorIsNotLive() {
        assertTrue(LinkWatchdogPlan.isLiveState(false, true, true, true))
        assertFalse("started=true + supervisor null = zumbi", LinkWatchdogPlan.isLiveState(false, true, false, true))
        assertFalse("executor morto = zumbi", LinkWatchdogPlan.isLiveState(false, true, true, false))
        assertFalse(LinkWatchdogPlan.isLiveState(true, true, true, true))
        assertFalse(LinkWatchdogPlan.isLiveState(false, false, true, true))
    }

    @Test fun periodicJobIsEnsuredNotReplaced() {
        assertFalse("job válido não reagenda (adiaria o fire)",
            LinkWatchdogPlan.shouldScheduleJob(true, true, true, false))
        assertTrue(LinkWatchdogPlan.shouldScheduleJob(false, false, false, false))
        assertTrue("constraint de rede antiga substitui", LinkWatchdogPlan.shouldScheduleJob(true, true, true, true))
        assertTrue(LinkWatchdogPlan.shouldScheduleJob(true, false, true, false))
        assertTrue(LinkWatchdogPlan.shouldScheduleJob(true, true, false, false))
    }

    @Test fun unknownAndTerminalSpaceToJobCadenceButNegativesEnd() {
        assertTrue(LinkWatchdogPlan.spacedAttemptDue(0, 1_000, 0))
        assertFalse(LinkWatchdogPlan.spacedAttemptDue(1_000, 1_000 + 2 * 60_000, 3))
        assertTrue(LinkWatchdogPlan.spacedAttemptDue(1_000, 1_000 + 15 * 60_000, 3))
        // Negativos: disconnect/link-off e Absent encerram; Unknown nunca.
        assertEquals(Fire.END, LinkWatchdogPlan.onFire(false, false, LinkWatchdogPlan.PairingPresence.Unknown))
        assertEquals(Fire.END, LinkWatchdogPlan.onFire(true, true, LinkWatchdogPlan.PairingPresence.Absent))
        assertTrue(LinkWatchdogPlan.LayerAction.CANCEL_ALL in
            LinkWatchdogPlan.onServiceDeath(false, LinkWatchdogPlan.PairingPresence.Paired))
        assertTrue(LinkWatchdogPlan.LayerAction.CANCEL_ALL in
            LinkWatchdogPlan.onJobFire(false, true, LinkWatchdogPlan.PairingPresence.Absent))
    }

    @Test fun timelineRescueFiresHaveEffectAfterDeath() {
        // 13:51-15:36: fires com serviço vivo = NUDGE; morte 14:56 -> fire posterior RESUME
        // (efeito), e job após a morte também resume/nudge, nunca cancela.
        val min = 60_000L
        for (t in listOf(0L, 15 * min, 30 * min, 45 * min, 60 * min)) // até ~14:51 vivo
            assertEquals(Fire.NUDGE, LinkWatchdogPlan.onFire(true, true, LinkWatchdogPlan.PairingPresence.Paired))
        // 14:56 morreu; 15:06/15:21/15:36 fires encontram morto -> RESUME com efeito.
        for (t in listOf(75 * min, 90 * min, 105 * min)) {
            assertEquals(Fire.RESUME, LinkWatchdogPlan.onFire(false, true, LinkWatchdogPlan.PairingPresence.Paired))
            val a = LinkWatchdogPlan.onJobFire(false, true, LinkWatchdogPlan.PairingPresence.Paired)
            assertTrue(LinkWatchdogPlan.LayerAction.RESUME_OR_NUDGE in a)
            assertTrue(LinkWatchdogPlan.LayerAction.CANCEL_ALL !in a)
        }
    }

    @Test fun timelineEffectCountsResumeOnlyAfterDeath() {
        var nudges = 0; var resumes = 0; var ends = 0; var alive = true
        fun fire() = LinkWatchdogPlan.dispatchFire(
            LinkWatchdogPlan.onFire(alive, true, LinkWatchdogPlan.PairingPresence.Paired),
            { nudges++ }, { resumes++; alive = true }, { ends++ })
        repeat(5) { fire() } // vivo até ~14:51: só nudge, zero resume
        assertEquals(5, nudges); assertEquals(0, resumes)
        alive = false // 14:56 morreu
        fire() // 15:06: efeito observável = resume contável, religa
        assertEquals(1, resumes); assertEquals(5, nudges); assertEquals(0, ends)
        fire(); assertEquals(6, nudges) // religado: volta a nudge, sem resume duplicado
        assertEquals(1, resumes)
    }

    @Test fun zombieWiringSupervisorStoppedExecutorAndRescueExpiry() {
        val now = 1_000_000L
        // supervisor parado entra como hasSupervisor=false na fiação isLive()
        assertFalse(LinkWatchdogPlan.isLiveState(false, true, false, true, 0, now))
        assertFalse("executor null/morto", LinkWatchdogPlan.isLiveState(false, true, true, false, 0, now))
        assertTrue("rescue em voo conta vivo", LinkWatchdogPlan.isLiveState(false, false, false, false, now - 60_000, now))
        assertFalse("rescue vencido 3min+ não mascara zumbi",
            LinkWatchdogPlan.isLiveState(false, false, false, false, now - 3 * 60_000 - 1, now))
        assertFalse("destroyed nunca vivo", LinkWatchdogPlan.isLiveState(true, true, true, true, now, now))
    }

    @Test fun jobPeriodOrComponentWrongReplacesValidDoesNot() {
        assertFalse(LinkWatchdogPlan.shouldScheduleJob(true, true, true, false, 15 * 60_000L, true))
        assertTrue("período errado", LinkWatchdogPlan.shouldScheduleJob(true, true, true, false, 30 * 60_000L, true))
        assertTrue("componente errado", LinkWatchdogPlan.shouldScheduleJob(true, true, true, false, 15 * 60_000L, false))
    }

    @Test fun spacedGateStreakResetAndJobBypass() {
        val g = LinkWatchdogPlan.SpacedGate(); val min = 60_000L
        assertTrue(g.attempt(0, false, true)); assertTrue(g.attempt(2 * min, false, true))
        assertTrue(g.attempt(4 * min, false, true)); assertEquals(3, g.streak)
        assertFalse("4º fire 2min espaçado", g.attempt(6 * min, false, true))
        assertTrue("job fura espaçamento", g.attempt(6 * min, true, true))
        assertFalse(g.attempt(8 * min, false, true))
        assertTrue("15min após última tentativa devida", g.attempt(6 * min + 15 * min, false, true))
        assertTrue(g.attempt(30 * min, false, false)); assertEquals("reset", 0, g.streak)
        assertTrue(g.attempt(32 * min, false, true))
    }

    @Test fun beginBackoffSpacesPermanentFailure() {
        assertEquals(30_000L, LinkWatchdogPlan.beginRetryDelayMs(1))
        assertEquals(60_000L, LinkWatchdogPlan.beginRetryDelayMs(2))
        assertEquals(15 * 60_000L, LinkWatchdogPlan.beginRetryDelayMs(20))
        assertFalse(LinkWatchdogPlan.beginDue(3, 100_000, 100_000 + 119_999))
        assertTrue(LinkWatchdogPlan.beginDue(3, 100_000, 100_000 + 120_000))
        assertTrue("relógio p/ trás libera", LinkWatchdogPlan.beginDue(3, 100_000, 0))
    }

    @Test fun round4ForceRescueRestartJobAndSpacedSeams() {
        // 4: só connect do usuário força; resume automático/system respeita espaçamento.
        assertTrue(LinkWatchdogPlan.beginForce(LinkWatchdogPlan.StartKind.USER_CONNECT))
        assertFalse(LinkWatchdogPlan.beginForce(LinkWatchdogPlan.StartKind.AUTO_RESUME))
        assertFalse(LinkWatchdogPlan.beginForce(LinkWatchdogPlan.StartKind.SYSTEM))
        // Rota contagem: begin automático espaçado não tenta; force tenta 1x.
        var attempts = 0
        fun begin(force: Boolean, now: Long) {
            if (!force && !LinkWatchdogPlan.beginDue(3, 100_000, now)) return; attempts++
        }
        repeat(5) { begin(LinkWatchdogPlan.beginForce(LinkWatchdogPlan.StartKind.AUTO_RESUME), 110_000) }
        assertEquals("resume automático não fura espaçamento", 0, attempts)
        begin(LinkWatchdogPlan.beginForce(LinkWatchdogPlan.StartKind.USER_CONNECT), 110_000)
        assertEquals(1, attempts)
        // 2: callback só na geração viva, nunca após Stop/disconnect/destroyed.
        assertTrue(LinkWatchdogPlan.rescueCallbackActs(7, 7, false, true))
        assertFalse(LinkWatchdogPlan.rescueCallbackActs(7, 8, false, true))
        assertFalse(LinkWatchdogPlan.rescueCallbackActs(7, 7, true, true))
        assertFalse(LinkWatchdogPlan.rescueCallbackActs(7, 7, false, false))
        // 3: restart não derruba se begin não devido; force derruba.
        assertFalse(LinkWatchdogPlan.restartMayTeardown(false, 3, 100_000, 110_000))
        assertTrue(LinkWatchdogPlan.restartMayTeardown(true, 3, 100_000, 110_000))
        assertTrue(LinkWatchdogPlan.restartMayTeardown(false, 0, 0, 110_000))
        // 8: job com charging/idle/flex errado substitui; válido não.
        assertFalse(LinkWatchdogPlan.shouldScheduleJob(true, true, true, false, 900_000, true, false, false, 300_000))
        assertTrue(LinkWatchdogPlan.shouldScheduleJob(true, true, true, false, 900_000, true, true, false, 300_000))
        assertTrue(LinkWatchdogPlan.shouldScheduleJob(true, true, true, false, 900_000, true, false, true, 300_000))
        assertTrue(LinkWatchdogPlan.shouldScheduleJob(true, true, true, false, 900_000, true, false, false, 900_000))
        assertEquals(15 * 60_000L, LinkWatchdogPlan.SPACED_REARM_MS)
    }

    @Test fun round5GenerationBypassTtlAndZombieStart() {
        // 1: só geração atual age; antiga/futura/zero ignoradas (onState/launcher).
        assertTrue(LinkWatchdogPlan.linkEventActs(3, 3))
        assertFalse(LinkWatchdogPlan.linkEventActs(2, 3))
        assertFalse(LinkWatchdogPlan.linkEventActs(4, 3))
        assertFalse(LinkWatchdogPlan.linkEventActs(0, 0))
        var applied = 0
        for (g in listOf(1L, 2L, 3L)) if (LinkWatchdogPlan.linkEventActs(g, 3)) applied++
        assertEquals("só o evento atual contamina estado", 1, applied)
        // 2: bypass só na janela do TTL; velho/futuro descartado.
        assertTrue(LinkWatchdogPlan.rescueBypassUsable(1_000, 1_000))
        assertTrue(LinkWatchdogPlan.rescueBypassUsable(1_000, 1_000 + LinkWatchdogPlan.RESCUE_BYPASS_TTL_MS))
        assertFalse(LinkWatchdogPlan.rescueBypassUsable(1_000, 1_001 + LinkWatchdogPlan.RESCUE_BYPASS_TTL_MS))
        assertFalse(LinkWatchdogPlan.rescueBypassUsable(0, 1_000))
        assertFalse(LinkWatchdogPlan.rescueBypassUsable(2_000, 1_000))
        // 3: zumbi started reinicia (START força, RESUME espaçado); saudável mantém.
        assertEquals(LinkWatchdogPlan.StartAction.RESTART_FORCE,
            LinkWatchdogPlan.startAction(true, false, true, LinkWatchdogPlan.StartKind.USER_CONNECT))
        assertEquals(LinkWatchdogPlan.StartAction.RESTART_FORCE,
            LinkWatchdogPlan.startAction(true, true, false, LinkWatchdogPlan.StartKind.USER_CONNECT))
        assertEquals(LinkWatchdogPlan.StartAction.RESTART_SPACED,
            LinkWatchdogPlan.startAction(true, false, false, LinkWatchdogPlan.StartKind.AUTO_RESUME))
        assertEquals(LinkWatchdogPlan.StartAction.RESTART_SPACED,
            LinkWatchdogPlan.startAction(true, false, true, LinkWatchdogPlan.StartKind.SYSTEM))
        assertEquals(LinkWatchdogPlan.StartAction.KEEP,
            LinkWatchdogPlan.startAction(true, true, true, LinkWatchdogPlan.StartKind.USER_CONNECT))
        assertEquals(LinkWatchdogPlan.StartAction.BEGIN,
            LinkWatchdogPlan.startAction(false, false, false, LinkWatchdogPlan.StartKind.AUTO_RESUME))
        // RESUME zumbi respeita beginDue via restartMayTeardown sem force.
        assertFalse(LinkWatchdogPlan.restartMayTeardown(false, 3, 100_000, 110_000))
    }

    @Test fun round6GateBypassClearAndForceRetry() {
        // 1: gate+efeito mesmo lock; geração morta não age (attach/detach/onState/launcher).
        val gate = LinkWatchdogPlan.LinkEventGate(); val g1 = gate.next()
        var effects = 0
        gate.runIf(g1) { effects++ }; assertEquals(1, effects)
        gate.invalidate()
        gate.runIf(g1) { effects++ }; assertEquals("evento antigo ignorado", 1, effects)
        val g2 = gate.next(); gate.runIf(g2) { effects++ }; assertEquals(2, effects)
        // Recheck dentro do lock: efeito que invalida no meio não deixa 2º efeito da mesma gen.
        gate.runIf(g2) { gate.invalidate() }
        gate.runIf(g2) { effects++ }; assertEquals(2, effects)
        // 2: bloqueado limpa bypass velho, preserva recém-armado mesmo fluxo.
        assertTrue(LinkWatchdogPlan.clearBypassOnBlockedReturn(justArmedSameFlow = false))
        assertFalse(LinkWatchdogPlan.clearBypassOnBlockedReturn(justArmedSameFlow = true))
        // START force perdido agenda retry; dedup/teto/sem-bloqueio não.
        assertTrue(LinkWatchdogPlan.scheduleForceRetry(true, beginInFlight = true, rescuePending = false, false, 0))
        assertTrue(LinkWatchdogPlan.scheduleForceRetry(true, false, rescuePending = true, false, 0))
        assertFalse(LinkWatchdogPlan.scheduleForceRetry(true, true, false, alreadyScheduled = true, attempts = 0))
        assertFalse(LinkWatchdogPlan.scheduleForceRetry(true, true, false, false, LinkWatchdogPlan.FORCE_RETRY_MAX))
        assertFalse(LinkWatchdogPlan.scheduleForceRetry(false, true, true, false, 0))
        assertFalse(LinkWatchdogPlan.scheduleForceRetry(true, false, false, false, 0))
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

    @Test fun round7ForceRetryCeilingStopHealthy() {
        val gate = LinkWatchdogPlan.ForceRetryGate()
        // Teto: 36 retries bloqueados; último disparo reseta (não envenena).
        var token = -1L
        repeat(LinkWatchdogPlan.FORCE_RETRY_MAX) {
            token = gate.trySchedule(blocked = true)!!
            if (it < LinkWatchdogPlan.FORCE_RETRY_MAX - 1)
                assertTrue(gate.onFire(token, stillBlocked = true, healthy = false))
        }
        assertEquals(null, gate.trySchedule(blocked = true)) // dedup enquanto pendente
        assertTrue(gate.onFire(token, stillBlocked = true, healthy = false))
        assertEquals("pós-teto reseta", 0, gate.attempts)
        assertTrue(gate.trySchedule(blocked = true) != null) // force futuro volta a agendar
        // STOP cancela: token velho não age após STOP->START, teto zerado.
        val stale = gate.trySchedule(blocked = true)
        gate.cancel()
        assertEquals(0, gate.attempts)
        // (stale null por dedup; agenda novo, cancela, dispara velho)
        val t2 = gate.trySchedule(blocked = true)!!
        gate.cancel()
        assertFalse("retry não sobrevive STOP", gate.onFire(t2, stillBlocked = false, healthy = false))
        val t3 = gate.trySchedule(blocked = true)!! // START novo agenda normal
        assertTrue(gate.onFire(t3, stillBlocked = true, healthy = true))
        assertEquals("saudável observado zera", 0, gate.attempts)
        assertEquals(null, gate.trySchedule(blocked = false))
    }
}
