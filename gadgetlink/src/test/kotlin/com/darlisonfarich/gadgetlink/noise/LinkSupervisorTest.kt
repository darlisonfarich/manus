package com.darlisonfarich.gadgetlink.noise

import com.darlisonfarich.gadgetlink.RefreshResult
import com.darlisonfarich.gadgetlink.TokenPair
import com.darlisonfarich.gadgetlink.Vm
import com.darlisonfarich.gadgetlink.VmList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeWorld {
    var now = 0L
    var wall = 1_000_000L
    private var seq = 0
    private class Task(val at: Long, val seq: Int, val run: () -> Unit)
    private val queue = ArrayList<Task>()
    val delays = ArrayList<Long>()

    val scheduler = object : LinkScheduler {
        override fun schedule(delayMs: Long, task: () -> Unit) {
            delays += delayMs
            queue += Task(now + delayMs, seq++, task)
        }
    }
    val clock = object : LinkClock {
        override fun nowMs() = now
        override fun wallSeconds() = wall + now / 1000
    }

    fun pending() = queue.size

    /** Roda o que vence até [ms] à frente, na ordem, inclusive o que for agendado no caminho. */
    fun advance(ms: Long) {
        val target = now + ms
        while (true) {
            val next = queue.filter { it.at <= target }.minWithOrNull(compareBy({ it.at }, { it.seq })) ?: break
            queue.remove(next)
            now = maxOf(now, next.at)
            next.run()
        }
        now = target
    }

    fun runDue() = advance(0)

    /**
     * The phone asleep for [ms] with nothing holding the CPU: the link's clock (elapsedRealtime) moves on, but the
     * scheduler's timers count only the time the CPU was awake, so every pending deadline moves out by the same [ms].
     */
    fun sleep(ms: Long) {
        now += ms
        val moved = queue.map { Task(it.at + ms, it.seq, it.run) }
        queue.clear()
        queue += moved
    }
}

private class FakeStore(var state: PairingLoad) : PairingStore {
    var deletes = 0
    val saved = ArrayList<PairingRecord>()
    override fun load() = state
    override fun save(record: PairingRecord) { saved += record; state = PairingLoad.Paired(record) }
    override fun delete() { deletes++; state = PairingLoad.NotPaired }
}

private class FakeApi : MuseApiPort {
    val fetches = ArrayList<Pair<String, String>>()
    val refreshes = ArrayList<List<String?>>()
    val fetchResults = ArrayDeque<VmList>()
    val refreshResults = ArrayDeque<RefreshResult>()
    var defaultFetch = VmList(emptyList(), 200)
    var defaultRefresh = RefreshResult(TokenPair("new-access", "new-refresh"), 200)

    override fun fetchVmList(accessToken: String, apiRoot: String): VmList {
        fetches += accessToken to apiRoot
        return fetchResults.removeFirstOrNull() ?: defaultFetch
    }

    override fun refreshDeviceToken(refreshToken: String, deviceId: String, apiRoot: String, sdkToken: String?): RefreshResult {
        refreshes += listOf(refreshToken, deviceId, apiRoot, sdkToken)
        return refreshResults.removeFirstOrNull() ?: defaultRefresh
    }
}

private class FakeLauncher : SessionLauncher {
    class Launch(val vm: Vm, val pairing: PairingRecord, val events: SessionLauncher.Events) : SessionLauncher.Handle {
        var stopped = false
        var pongs: Long? = null
        override fun stop() { stopped = true }
        override fun pongCount(): Long? = pongs
    }

    val launches = ArrayList<Launch>()
    var onLaunch: () -> Unit = {}
    override fun launch(vm: Vm, pairing: PairingRecord, events: SessionLauncher.Events): SessionLauncher.Handle {
        val l = Launch(vm, pairing, events)
        launches += l
        onLaunch()
        return l
    }
}

private class Spy : SupervisorListener {
    val states = ArrayList<Pair<SupervisorState, String>>()
    val logs = ArrayList<String>()
    override fun onState(state: SupervisorState, detail: String) { states += state to detail }
    override fun log(line: String) { logs += line }
    fun last() = states.last().first
    fun count(state: SupervisorState) = states.count { it.first == state }
}

class LinkSupervisorTest {
    private val vmA = Vm("wss://a", "tok-a", "Alpha", "id-a", false)
    private val vmB = Vm("wss://b", "tok-b", "Beta", "id-b", true)

    private class Rig(paired: PairingLoad, sdkHint: String? = null) {
        val world = FakeWorld()
        val store = FakeStore(paired)
        val api = FakeApi()
        val launcher = FakeLauncher()
        val spy = Spy()
        val supervisor = LinkSupervisor("homelink-abc123", "mgst_sdk", sdkHint, store, api, launcher, world.scheduler, world.clock, spy)
        fun start() { supervisor.start(); world.runDue() }
        fun last() = launcher.launches.last()
    }

    private fun record(savedAt: Long = 1_000_000L - 100, sdkHint: String? = null, apiUrl: String = "") =
        PairingRecord("old-access", "old-refresh", apiUrl, "noise.example.org", savedAt, sdkHint)

    private fun rig(r: PairingRecord = record(), sdkHint: String? = null) = Rig(PairingLoad.Paired(r), sdkHint).also {
        it.api.defaultFetch = VmList(listOf(vmA, vmB), 200)
    }

    // ---- sem pareamento ----------------------------------------------------------------------------
    @Test
    fun withoutAPairingItPollsEveryThirtySecondsUntilOneAppears() {
        val r = Rig(PairingLoad.NotPaired)
        r.api.defaultFetch = VmList(listOf(vmB), 200)
        r.start()
        assertEquals(SupervisorState.NOT_PAIRED, r.spy.last())
        assertTrue(r.launcher.launches.isEmpty())
        r.world.advance(29_999)
        assertEquals(1, r.spy.count(SupervisorState.NOT_PAIRED))
        r.world.advance(1)
        assertEquals(2, r.spy.count(SupervisorState.NOT_PAIRED))
        r.store.state = PairingLoad.Paired(record(savedAt = r.world.clock.wallSeconds()))
        r.world.advance(60_000) // rodada 2: poll terminal espaça (30s -> 60s -> ... -> 15min)
        assertEquals(1, r.launcher.launches.size)
    }

    @Test
    fun anUnusablePairingIsReportedWithItsProblemAndPolled() {
        val r = Rig(PairingLoad.Invalid("Saved pairing lacks device tokens."))
        r.start()
        assertEquals(SupervisorState.INVALID_PAIRING to "Saved pairing lacks device tokens.", r.spy.states.last())
        assertTrue(r.launcher.launches.isEmpty())
        assertEquals(30_000L, r.world.delays.last())
    }

    // ---- caminho feliz -----------------------------------------------------------------------------
    @Test
    fun itLaunchesTheDefaultVmWithTheCurrentPairingAndAnnouncesTheRegistration() {
        val r = rig(record(apiUrl = "https://api.example.org/"))
        r.start()
        assertEquals("tok-b", r.last().vm.vmAuthToken)
        assertEquals("noise.example.org", r.last().pairing.noiseHost)
        assertEquals("old-access" to "https://api.example.org", r.api.fetches.single())
        assertEquals(SupervisorState.CONNECTING to "Beta", r.spy.states.last())
        r.last().events.onRegistered()
        r.world.runDue()
        assertEquals(SupervisorState.REGISTERED, r.spy.last())
    }

    @Test
    fun withoutADefaultTheFirstVmIsUsedAndTheApiRootFallsBackToMuse() {
        val r = rig()
        r.api.defaultFetch = VmList(listOf(vmA.copy(isDefault = false), vmB.copy(isDefault = false)), 200)
        r.start()
        assertEquals("tok-a", r.last().vm.vmAuthToken)
        assertEquals("https://api.muse.ai", r.api.fetches.single().second)
    }

    // ---- reconexão ---------------------------------------------------------------------------------
    @Test
    fun aHealthySessionReconnectsInOneSecondAndResetsTheBackoff() {
        val r = rig()
        r.start()
        // duas sessões que caem logo: 2 s, depois 4 s
        r.last().events.onEnded(LinkOutcome.CLOSED, 0); r.world.runDue()
        assertEquals(2_000L, r.world.delays.last())
        r.world.advance(2_000)
        r.last().events.onEnded(LinkOutcome.CLOSED, 29_999); r.world.runDue()
        assertEquals(4_000L, r.world.delays.last())
        r.world.advance(4_000)
        // uma sessão saudável (>= 30 s desde o registro): reconecta em 1 s e zera a espera
        r.last().events.onEnded(LinkOutcome.CLOSED, 30_000); r.world.runDue()
        assertEquals(1_000L, r.world.delays.last())
        r.world.advance(1_000)
        r.last().events.onEnded(LinkOutcome.CLOSED, 0); r.world.runDue()
        assertEquals("zerou: volta a 2 s", 2_000L, r.world.delays.last())
        assertEquals(4, r.launcher.launches.size)
    }

    @Test
    fun theBackoffDoublesAndSaturatesAtSixtySeconds() {
        val r = rig()
        r.api.defaultFetch = VmList(emptyList(), 200)
        r.start()
        val seen = ArrayList<Long>()
        repeat(9) {
            seen += r.world.delays.last()
            r.world.advance(r.world.delays.last())
        }
        assertEquals(listOf(2_000L, 4_000, 8_000, 16_000, 32_000, 60_000, 60_000, 60_000, 60_000), seen)
        assertEquals(SupervisorState.NO_VM, r.spy.last())
    }

    @Test
    fun noAnswerFromTheApiIsLoggedAsNoNetworkNotAsAnEmptyAccount() {
        // Build 61 acceptance: with the Wi-Fi off the log said "the account has no usable VM", which reads like an account
        // problem. No HTTP answer at all is the network.
        val r = rig()
        r.api.defaultFetch = VmList(emptyList(), null)
        r.start()
        assertTrue(r.spy.logs.toString(), r.spy.logs.any { it == "the Muse API did not answer (no network?)" })
        assertTrue(r.spy.logs.none { it.contains("no usable VM") })
        assertEquals(SupervisorState.NO_VM, r.spy.last())
        assertEquals(2_000L, r.world.delays.last())
        // An answer with no VM is still the account.
        val empty = rig()
        empty.api.defaultFetch = VmList(emptyList(), 200)
        empty.start()
        assertTrue(empty.spy.logs.any { it.contains("no usable VM") })
    }

    @Test
    fun authRefusalsRaiseTheBackoffFloorToFifteenSeconds() {
        for (outcome in listOf(LinkOutcome.AUTH_REJECTED, LinkOutcome.FORBIDDEN)) {
            val r = rig()
            r.start()
            val delays = ArrayList<Long>()
            repeat(5) {
                r.last().events.onEnded(outcome, 0); r.world.runDue()
                delays += r.world.delays.last()
                r.world.advance(r.world.delays.last())
            }
            assertEquals(outcome.name, listOf(15_000L, 15_000, 15_000, 16_000, 32_000), delays)
            // uma sessão saudável solta o piso
            r.last().events.onEnded(LinkOutcome.CLOSED, 40_000); r.world.runDue()
            r.world.advance(1_000)
            r.last().events.onEnded(LinkOutcome.CLOSED, 0); r.world.runDue()
            assertEquals(outcome.name, 2_000L, r.world.delays.last())
        }
    }

    @Test
    fun aHealthySessionThatWasRefusedStillWaitsTheFloor() {
        val r = rig()
        r.start()
        r.last().events.onEnded(LinkOutcome.AUTH_REJECTED, 60_000); r.world.runDue()
        assertEquals("só CLOSED saudável reconecta em 1 s", 15_000L, r.world.delays.last())
    }

    @Test
    fun theMuseRemovingTheDeviceDeletesThePairingAndBacksToPolling() {
        val r = rig()
        r.start()
        r.last().events.onEnded(LinkOutcome.UNPAIRED, 5_000); r.world.runDue()
        assertEquals(1, r.store.deletes)
        assertEquals(SupervisorState.NOT_PAIRED, r.spy.last())
        assertEquals(30_000L, r.world.delays.last())
        assertEquals(1, r.launcher.launches.size)
    }

    // ---- parada ------------------------------------------------------------------------------------
    @Test
    fun aStoppedOutcomeEndsTheLoopForGood() {
        val r = rig()
        r.start()
        r.last().events.onEnded(LinkOutcome.STOPPED, 1_000); r.world.runDue()
        assertEquals(SupervisorState.STOPPED, r.spy.last())
        assertEquals(0, r.world.pending())
        r.world.advance(600_000)
        assertEquals(1, r.launcher.launches.size)
    }

    @Test
    fun stoppingWhileASessionRunsStopsTheSessionAndNeverReconnects() {
        val r = rig()
        r.start()
        r.supervisor.stop()
        assertTrue(r.last().stopped)
        r.last().events.onEnded(LinkOutcome.STOPPED, 0); r.world.runDue()
        assertEquals(SupervisorState.STOPPED, r.spy.last())
        r.world.advance(600_000)
        assertEquals(1, r.launcher.launches.size)
    }

    @Test
    fun aSessionThatEndsByItselfAfterAStopRequestDoesNotReconnect() {
        val r = rig()
        r.start()
        r.supervisor.stop()
        r.last().events.onEnded(LinkOutcome.CLOSED, 100_000); r.world.runDue()
        assertEquals(SupervisorState.STOPPED, r.spy.last())
        assertEquals(0, r.world.pending())
    }

    @Test
    fun stoppingWhileWaitingAnnouncesStoppedOnceAndLaunchesNothingMore() {
        val r = rig()
        r.start()
        r.last().events.onEnded(LinkOutcome.CLOSED, 0); r.world.runDue()
        r.supervisor.stop()
        r.world.advance(600_000)
        assertEquals(1, r.launcher.launches.size)
        assertEquals(1, r.spy.count(SupervisorState.STOPPED))
    }

    @Test
    fun stoppingBeforeTheLoopStartedLaunchesNothing() {
        val r = rig()
        r.supervisor.start()
        r.supervisor.stop()
        r.world.advance(60_000)
        assertTrue(r.launcher.launches.isEmpty())
        assertEquals(1, r.spy.count(SupervisorState.STOPPED))
    }

    @Test
    fun aStopThatRacesTheLaunchStopsTheSessionItJustCreated() {
        val r = rig()
        r.launcher.onLaunch = { r.supervisor.stop() } // o stop chega com o launch ainda em andamento
        r.start()
        assertTrue("o handle novo também é parado", r.last().stopped)
    }

    @Test
    fun stopNeverBlocksEvenWhileTheNetworkCallIsStillRunning() {
        val r = rig()
        val finished = java.util.concurrent.CountDownLatch(1)
        val inFetch = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val blocking = object : MuseApiPort {
            override fun fetchVmList(accessToken: String, apiRoot: String): VmList {
                inFetch.countDown()
                release.await()
                return VmList(listOf(vmB), 200)
            }

            override fun refreshDeviceToken(refreshToken: String, deviceId: String, apiRoot: String, sdkToken: String?) =
                RefreshResult(null, 500)
        }
        val s = LinkSupervisor("d", null, null, r.store, blocking, r.launcher, r.world.scheduler, r.world.clock, r.spy)
        s.start()
        val worker = Thread { r.world.runDue(); finished.countDown() }.also { it.start() }
        assertTrue(inFetch.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val stopper = Thread { s.stop() }.also { it.start() }
        stopper.join(2_000)
        assertFalse("stop() não pode esperar a chamada de rede", stopper.isAlive)
        release.countDown()
        worker.join(5_000)
        assertTrue(finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue("a sessão criada depois do stop é parada", r.launcher.launches.single().stopped)
    }

    // ---- renovação do token ------------------------------------------------------------------------
    @Test
    fun aTokenOlderThanThreeHoursIsRotatedBeforeTheVmsAreFetched() {
        val r = rig(record(savedAt = 1_000_000L - 3 * 3600))
        r.start()
        assertEquals(listOf<String?>("old-refresh", "homelink-abc123", "https://api.muse.ai", "mgst_sdk"), r.api.refreshes.single())
        assertEquals("new-access", r.api.fetches.single().first)
        val saved = r.store.saved.single()
        assertEquals(PairingRecord("new-access", "new-refresh", "", "noise.example.org", 1_000_000L, null), saved)
        assertEquals("new-access", r.last().pairing.accessToken)
    }

    @Test
    fun aTokenJustInsideTheThreeHourWindowIsNotRotated() {
        val r = rig(record(savedAt = 1_000_000L - 3 * 3600 + 1))
        r.start()
        assertTrue(r.api.refreshes.isEmpty())
        assertEquals("old-access", r.api.fetches.single().first)
    }

    @Test
    fun aPassingRefreshFailureKeepsTheOldTokenAndWaitsFiveMinutesBeforeTryingAgain() {
        val r = rig(record(savedAt = 1_000_000L - 4 * 3600))
        r.api.defaultRefresh = RefreshResult(null, 500)
        r.api.defaultFetch = VmList(emptyList(), 200) // sem VM: o laço volta a rodar com espera crescente
        r.start()
        assertEquals(1, r.api.refreshes.size)
        assertEquals("segue com o token velho", "old-access", r.api.fetches.single().first)
        r.world.advance(299_000)
        assertEquals("dentro dos 5 min não tenta de novo", 1, r.api.refreshes.size)
        // os passos caem em 2, 6, 14, 30, 62, 122, 242 e 302 s: o de 302 s já passa dos 5 min
        r.world.advance(4_000)
        assertEquals(2, r.api.refreshes.size)
    }

    @Test
    fun aRevokedPairingOnRefreshDeletesItOnlyAfterThreeConfirmations() {
        // Build 85: um 401 isolado não apaga o pareamento; só a 3ª confirmação espaçada apaga.
        val r = rig(record(savedAt = 1_000_000L - 4 * 3600))
        r.api.defaultRefresh = RefreshResult(null, 401)
        r.start()
        assertEquals(0, r.store.deletes)
        assertTrue(r.launcher.launches.isEmpty())
        assertEquals(300_000L, r.world.delays.last())
        r.world.advance(300_000)
        assertEquals(0, r.store.deletes)
        r.world.advance(300_000)
        assertEquals(1, r.store.deletes)
        r.world.advance(300_000)
        assertEquals(SupervisorState.NOT_PAIRED, r.spy.last())
    }

    // ---- build 85: deadline de sessão travada -------------------------------------------------------
    @Test
    fun aConnectingSessionStuckPastNinetySecondsIsKilledByTheWatchdog() {
        val r = rig()
        r.start()
        assertEquals(SupervisorState.CONNECTING, r.spy.last())
        r.world.sleep(89_000)
        r.supervisor.nudge(); r.world.runDue()
        assertFalse(r.last().stopped)
        r.world.sleep(2_000)
        r.supervisor.nudge(); r.world.runDue()
        assertTrue("sessão zumbi morta pelo vigia", r.last().stopped)
        assertEquals(SupervisorState.WAITING_TO_RECONNECT, r.spy.last())
        r.world.advance(2_000)
        assertEquals(2, r.launcher.launches.size)
    }

    @Test
    fun aRegisteredSessionWithoutNewPongsPastNinetySecondsIsKilled() {
        val r = rig()
        r.start()
        r.last().pongs = 5
        r.last().events.onRegistered(); r.world.runDue()
        r.world.sleep(60_000)
        r.last().pongs = 8
        r.supervisor.nudge(); r.world.runDue()
        assertFalse(r.last().stopped)
        assertEquals(60_000L, r.supervisor.lastPongAtMs)
        r.world.sleep(91_000)
        r.supervisor.nudge(); r.world.runDue()
        assertTrue(r.last().stopped)
    }

    @Test
    fun aRegisteredSessionWithFreshPongsIsLeftAlone() {
        val r = rig()
        r.start()
        r.last().pongs = 1
        r.last().events.onRegistered(); r.world.runDue()
        repeat(5) {
            r.world.sleep(60_000)
            r.last().pongs = (r.last().pongs ?: 0) + 3
            r.supervisor.nudge(); r.world.runDue()
            assertFalse(r.last().stopped)
        }
        assertEquals(SupervisorState.REGISTERED, r.spy.last())
    }

    // ---- 401 na lista de VMs -----------------------------------------------------------------------
    @Test
    fun aRejectedTokenIsRefreshedAndRetriedAtOnceWithTheNewOne() {
        val r = rig()
        r.api.fetchResults += VmList(emptyList(), 401)
        r.start()
        assertEquals(1, r.api.refreshes.size)
        assertEquals(listOf("old-access", "new-access"), r.api.fetches.map { it.first })
        assertEquals("tok-b", r.last().vm.vmAuthToken)
        assertEquals("a nova tentativa não esperou", 0L, r.world.now)
        assertEquals(1, r.launcher.launches.size)
    }

    @Test
    fun aSecondRejectionRightAfterARefreshWaitsAtLeastFifteenSeconds() {
        val r = rig()
        r.api.fetchResults += VmList(emptyList(), 401)
        r.api.fetchResults += VmList(emptyList(), 401)
        r.start()
        assertEquals(2, r.api.refreshes.size)
        assertEquals(15_000L, r.world.delays.last())
        assertTrue(r.launcher.launches.isEmpty())
        r.world.advance(14_999)
        assertEquals(2, r.api.fetches.size)
        r.world.advance(1)
        assertEquals(1, r.launcher.launches.size)
    }

    @Test
    fun theRejectionCounterResetsAfterASuccessfulFetch() {
        val r = rig()
        r.api.fetchResults += VmList(emptyList(), 401)
        r.start()
        r.last().events.onEnded(LinkOutcome.CLOSED, 40_000); r.world.runDue()
        r.api.fetchResults += VmList(emptyList(), 401)
        r.world.advance(1_000)
        assertEquals("o 401 novo é tratado como o primeiro: volta na hora", 2, r.launcher.launches.size)
    }

    @Test
    fun aRejectedTokenWhoseRefreshAlsoFailsWaitsFiveMinutes() {
        val r = rig()
        r.api.fetchResults += VmList(emptyList(), 401)
        r.api.refreshResults += RefreshResult(null, 500)
        r.start()
        assertTrue(r.launcher.launches.isEmpty())
        assertEquals(300_000L, r.world.delays.last())
    }

    @Test
    fun aNetworkFailureOnTheVmListIsTreatedAsNoVmAndRetriedWithBackoff() {
        val r = rig()
        r.api.defaultFetch = VmList(emptyList(), null)
        r.start()
        assertEquals(SupervisorState.NO_VM, r.spy.last())
        assertEquals(2_000L, r.world.delays.last())
        assertTrue(r.api.refreshes.isEmpty())
    }

    // ---- diversos ----------------------------------------------------------------------------------
    @Test
    fun aPairingMadeWithAnotherSdkTokenWarnsOnlyOnce() {
        val r = rig(record(sdkHint = "mgst_old…"), sdkHint = "mgst_new…")
        r.start()
        r.last().events.onEnded(LinkOutcome.CLOSED, 0); r.world.runDue()
        r.world.advance(2_000)
        assertEquals(1, r.spy.logs.count { it.contains("paired with SDK token") })
        assertTrue(r.spy.logs.none { it.contains("mgst_sdk") })

        val same = rig(record(sdkHint = "mgst_new…"), sdkHint = "mgst_new…")
        same.start()
        assertTrue(same.spy.logs.none { it.contains("SDK token") })
        val none = rig(record(sdkHint = null), sdkHint = "mgst_new…")
        none.start()
        assertTrue(none.spy.logs.none { it.contains("SDK token") })
    }

    @Test
    fun registeringAfterAStopIsNotAnnounced() {
        val r = rig()
        r.start()
        r.supervisor.stop()
        r.last().events.onRegistered(); r.world.runDue()
        assertNull(r.spy.states.firstOrNull { it.first == SupervisorState.REGISTERED })
    }

    @Test
    fun startingTwiceStartsOneLoop() {
        val r = rig()
        r.supervisor.start()
        r.supervisor.start()
        r.world.runDue()
        assertEquals(1, r.launcher.launches.size)
    }

    // ---- o vigia (build 61): uma espera parada pelo sono profundo roda quando ele chega ----------------
    @Test
    fun aReconnectWaitStalledBySleepRunsWhenTheWatchdogComes() {
        val r = rig()
        r.start()
        r.last().events.onRegistered(); r.world.runDue()
        // 02:21: the session dropped and the 1 s reconnect was scheduled, then the phone slept with the timer stopped.
        r.last().events.onEnded(LinkOutcome.CLOSED, 3_600_000); r.world.runDue()
        assertEquals(1_000L, r.world.delays.last())
        r.world.sleep(13 * 60_000L)
        assertEquals(1, r.launcher.launches.size)
        val late = ArrayList<Long>()
        r.supervisor.nudge { late += it }
        r.world.runDue()
        assertEquals("reconnected at the watchdog, not when the owner touched the phone", 2, r.launcher.launches.size)
        assertEquals(listOf(13 * 60_000L - 1_000L), late)
        assertTrue(r.spy.logs.any { it.startsWith("watchdog: wait 779 s late") })
        // The stalled timer firing later is a no-op: one reconnect, not two.
        r.world.advance(5_000)
        assertEquals(2, r.launcher.launches.size)
    }

    @Test
    fun aWaitThatIsNotLateIsLeftToItsTimer() {
        val r = rig()
        r.start()
        r.last().events.onEnded(LinkOutcome.CLOSED, 0); r.world.runDue()
        assertEquals(2_000L, r.world.delays.last())
        r.world.sleep(2_000 + LinkSupervisor.NUDGE_GRACE_MS - 1)
        var nudged = false
        r.supervisor.nudge { nudged = true }
        r.world.runDue()
        assertFalse(nudged)
        assertEquals(1, r.launcher.launches.size)
        r.world.advance(2_000)
        assertEquals(2, r.launcher.launches.size)
    }

    @Test
    fun aRegisteredSessionThatNeverPingsDiesByAge() {
        // Rodada 2 (6): null desde sempre NÃO mata (sem evidência); já viu contagem e
        // ela sumiu -> morre após ~10 min de null.
        val never = rig(); never.start()
        never.last().events.onRegistered(); never.world.runDue()
        never.world.sleep(30 * 60_000L); never.supervisor.nudge(); never.world.runDue()
        assertFalse("pongCount null desde sempre não entra no ciclo kill", never.last().stopped)

        val r = rig(); r.start()
        r.last().pongs = 5
        r.last().events.onRegistered(); r.world.runDue()
        r.supervisor.nudge(); r.world.runDue() // viu contagem
        r.last().pongs = null
        r.world.sleep(9 * 60_000L); r.supervisor.nudge(); r.world.runDue()
        assertFalse(r.last().stopped)
        r.world.sleep(2 * 60_000L); r.supervisor.nudge(); r.world.runDue()
        assertTrue("contagem sumiu por 10+ min: morto", r.last().stopped)
    }

    @Test
    fun anExpiredTokenRefreshesAfterProcessDeath() {
        // Build 86 (4): processo novo, token velho (idade pela parede) -> gira antes de conectar.
        val r = rig(record(savedAt = 1_000_000L - 4 * 3600))
        r.start()
        assertEquals(1, r.api.refreshes.size)
        assertEquals("new-access", r.last().pairing.accessToken)
    }

    @Test
    fun auth401IsSpacedEvenUnderNudge() {
        // Build 86 (5): 401 contado uma vez; nudge/force dentro do espaçamento não chama a API.
        val backing = object : AuthRejectionStore {
            var v: AuthRejectionStore.Entry? = null
            override fun load() = v
            override fun save(count: Int, lastWallMs: Long, pairingKey: String): Boolean {
                v = AuthRejectionStore.Entry(count, lastWallMs, pairingKey); return true
            }
            override fun clear(): Boolean { v = null; return true }
        }
        val world = FakeWorld(); val store = FakeStore(PairingLoad.Paired(record(savedAt = 1_000_000L - 4 * 3600)))
        val api = FakeApi(); api.defaultRefresh = RefreshResult(null, 401); api.defaultFetch = VmList(listOf(vmA), 200)
        val launcher = FakeLauncher(); val spy = Spy()
        val sup = LinkSupervisor("dev", null, null, store, api, launcher, world.scheduler, world.clock, spy, backing)
        sup.start(); world.runDue()
        assertEquals(1, api.refreshes.size)
        assertEquals(1, backing.v!!.count)
        repeat(5) { sup.nudge(); world.runDue(); world.sleep(30_000) }
        assertEquals("nudge não fura o espaçamento do 401 (force idem)", 1, api.refreshes.size)
        assertEquals(0, store.deletes)
        // Segundo supervisor (morte do processo) herda o espaçamento persistido.
        val api2 = FakeApi(); api2.defaultRefresh = RefreshResult(null, 401); api2.defaultFetch = VmList(listOf(vmA), 200)
        val sup2 = LinkSupervisor("dev", null, null, store, api2, FakeLauncher(), world.scheduler, world.clock, Spy(), backing)
        sup2.start(); world.runDue()
        assertEquals("persistido espaça o processo novo", 0, api2.refreshes.size)
        // Relógio para trás: espaçamento vencido, sem lockout.
        world.wall -= 10_000_000L
        store.state = PairingLoad.Paired(record(savedAt = world.wall - 4 * 3600))
        val api3 = FakeApi(); api3.defaultRefresh = RefreshResult(null, 401); api3.defaultFetch = VmList(listOf(vmA), 200)
        val sup3 = LinkSupervisor("dev", null, null, store, api3, FakeLauncher(), world.scheduler, world.clock, Spy(), backing)
        sup3.start(); world.runDue()
        assertEquals("relógio p/ trás libera a tentativa", 1, api3.refreshes.size)
        // Re-pair (refreshToken novo) não herda o contador do pareamento velho.
        world.wall += 10_000_000L
        val store2 = FakeStore(PairingLoad.Paired(record(savedAt = 1_000_000L - 4 * 3600).copy(refreshToken = "brand-new")))
        val api4 = FakeApi(); api4.defaultRefresh = RefreshResult(null, 401); api4.defaultFetch = VmList(listOf(vmA), 200)
        val sup4 = LinkSupervisor("dev", null, null, store2, api4, FakeLauncher(), world.scheduler, world.clock, Spy(), backing)
        sup4.start(); world.runDue()
        assertEquals("re-pair começa do zero", 1, api4.refreshes.size)
        assertEquals(1, backing.v!!.count)
    }

    @Test
    fun registeredNullPongUsesOwnRegistrationNotPreviousSession() {
        // A vê contagem, morre; B registra null 11 min depois: nudge NÃO mata B na hora
        // (timestamp de A), só 10 min após o registro de B.
        val r = rig(); r.start()
        r.last().pongs = 5; r.last().events.onRegistered(); r.world.runDue()
        r.supervisor.nudge(); r.world.runDue()
        r.last().events.onEnded(LinkOutcome.CLOSED, 3_600_000); r.world.runDue(); r.world.advance(1_000)
        assertEquals(2, r.launcher.launches.size)
        r.world.sleep(11 * 60_000L)
        r.last().pongs = null; r.last().events.onRegistered(); r.world.runDue()
        r.supervisor.nudge(); r.world.runDue()
        assertFalse("B null recém-registrada não herda morte de A", r.last().stopped)
        r.world.sleep(30 * 60_000L); r.supervisor.nudge(); r.world.runDue()
        assertFalse("B null legítimo (evidência é por sessão): nunca ciclo kill após A", r.last().stopped)
    }

    @Test
    fun forceRefreshAfterFetch401IsSpacedWithZeroApiCalls() {
        // Token fresco: 1ª passagem não renova, fetch dá 401 -> maybeRefresh(force=true)
        // de verdade; espaçamento persistido barra com ZERO chamadas de refresh.
        val backing = object : AuthRejectionStore {
            var v: AuthRejectionStore.Entry? = null
            override fun load() = v
            override fun save(c: Int, w: Long, k: String): Boolean { v = AuthRejectionStore.Entry(c, w, k); return true }
            override fun clear(): Boolean { v = null; return true }
        }
        val world = FakeWorld()
        val store = FakeStore(PairingLoad.Paired(record(savedAt = 1_000_000L - 4 * 3600)))
        val api = FakeApi(); api.defaultRefresh = RefreshResult(null, 401); api.defaultFetch = VmList(listOf(vmA), 200)
        val sup = LinkSupervisor("dev", null, null, store, api, FakeLauncher(), world.scheduler, world.clock, Spy(), backing)
        sup.start(); world.runDue()
        assertEquals(1, api.refreshes.size); assertEquals(1, backing.v!!.count)
        // Novo processo, token fresco (salvo agora), fetch 401 força refresh espaçado.
        store.state = PairingLoad.Paired(record(savedAt = world.clock.wallSeconds()))
        val api2 = FakeApi(); api2.defaultFetch = VmList(emptyList(), 401)
        val sup2 = LinkSupervisor("dev", null, null, store, api2, FakeLauncher(), world.scheduler, world.clock, Spy(), backing)
        sup2.start(); world.runDue()
        assertEquals("fetch aconteceu", 1, api2.fetches.size)
        assertEquals("force=true espaçado: zero API de refresh", 0, api2.refreshes.size)
    }

    @Test
    fun authLoadFailureDegradesAndFreshTokenNeverLoads() {
        var loads = 0
        val backing = object : AuthRejectionStore {
            var v: AuthRejectionStore.Entry? = null
            override fun load(): AuthRejectionStore.Entry? { loads++; if (loads == 1) throw RuntimeException("io"); return v }
            override fun save(c: Int, w: Long, k: String): Boolean { v = AuthRejectionStore.Entry(c, w, k); return true }
            override fun clear(): Boolean { v = null; return true }
        }
        val world = FakeWorld()
        val store = FakeStore(PairingLoad.Paired(record(savedAt = 1_000_000L - 4 * 3600)))
        val api = FakeApi(); api.defaultRefresh = RefreshResult(null, 401); api.defaultFetch = VmList(listOf(vmA), 200)
        val sup = LinkSupervisor("dev", null, null, store, api, FakeLauncher(), world.scheduler, world.clock, Spy(), backing)
        sup.start(); world.runDue()
        assertEquals("load falhou: degrada log+segue, não veta refresh devido", 1, api.refreshes.size)
        assertEquals(1, loads)
        // Token fresco: load nem acontece.
        var loads2 = 0
        val backing2 = object : AuthRejectionStore {
            override fun load(): AuthRejectionStore.Entry? { loads2++; throw RuntimeException("io") }
            override fun save(c: Int, w: Long, k: String) = true
            override fun clear() = true
        }
        val store2 = FakeStore(PairingLoad.Paired(record(savedAt = world.clock.wallSeconds())))
        val api2 = FakeApi(); api2.defaultFetch = VmList(listOf(vmA), 200)
        val sup2 = LinkSupervisor("dev", null, null, store2, api2, FakeLauncher(), world.scheduler, world.clock, Spy(), backing2)
        sup2.start(); world.runDue()
        assertEquals("token fresco: zero load", 0, loads2)
        assertEquals(0, api2.refreshes.size); assertEquals(1, api2.fetches.size)
        // Commit false é logado.
        val backing3 = object : AuthRejectionStore {
            override fun load(): AuthRejectionStore.Entry? = null
            override fun save(c: Int, w: Long, k: String) = false
            override fun clear() = false
        }
        val store3 = FakeStore(PairingLoad.Paired(record(savedAt = 1_000_000L - 4 * 3600)))
        val api3 = FakeApi(); api3.defaultRefresh = RefreshResult(null, 401); api3.defaultFetch = VmList(listOf(vmA), 200)
        val spy3 = Spy()
        LinkSupervisor("dev", null, null, store3, api3, FakeLauncher(), world.scheduler, world.clock, spy3, backing3)
            .start(); world.runDue()
        assertTrue("commit false logado", spy3.logs.any { it.contains("commit failed") })
    }

    @Test
    fun rePairWithAuthLoadFailureDoesNotInheritCounterOrDelete() {
        // Rodada5-5: contador 2 do pareamento velho em memória; re-pair + load falho
        // -> 401 não vira 3º, não apaga, não salva por cima.
        var failLoad = false
        val backing = object : AuthRejectionStore {
            var v: AuthRejectionStore.Entry? = null
            override fun load(): AuthRejectionStore.Entry? { if (failLoad) throw RuntimeException("io"); return v }
            override fun save(c: Int, w: Long, k: String): Boolean { v = AuthRejectionStore.Entry(c, w, k); return true }
            override fun clear(): Boolean { v = null; return true }
        }
        val world = FakeWorld()
        val store = FakeStore(PairingLoad.Paired(record(savedAt = 1_000_000L - 4 * 3600)))
        val api = FakeApi(); api.defaultRefresh = RefreshResult(null, 401); api.defaultFetch = VmList(listOf(vmA), 200)
        val sup = LinkSupervisor("dev", null, null, store, api, FakeLauncher(), world.scheduler, world.clock, Spy(), backing)
        sup.start(); world.runDue(); assertEquals(1, backing.v!!.count)
        world.advance(300_000); assertEquals(2, backing.v!!.count); assertEquals(0, store.deletes)
        // Re-pair (refreshToken novo) com load falhando.
        store.state = PairingLoad.Paired(record(savedAt = 1_000_000L - 4 * 3600).copy(refreshToken = "brand-new"))
        failLoad = true
        world.advance(300_000)
        assertEquals("load falho veta deleção herdada", 0, store.deletes)
        assertEquals("não salva por cima sem load ok", 2, backing.v!!.count)
        world.advance(300_000); assertEquals(0, store.deletes)
        // Load volta: chave velha não casa -> zera, 401 novo conta 1 do pareamento novo.
        failLoad = false
        world.advance(300_000)
        assertEquals(0, store.deletes); assertEquals(1, backing.v!!.count)
    }

    @Test
    fun terminalPollProgressionCapsAt15MinAndResets() {
        val r = Rig(PairingLoad.NotPaired)
        r.api.defaultFetch = VmList(listOf(vmB), 200)
        r.start()
        var count = 1
        for (delay in listOf(30_000L, 60_000L, 120_000L, 240_000L, 480_000L, 900_000L, 900_000L)) {
            r.world.advance(delay - 1)
            assertEquals("antes do prazo $delay nada", count, r.spy.count(SupervisorState.NOT_PAIRED))
            r.world.advance(1); count++
            assertEquals("no prazo $delay dispara", count, r.spy.count(SupervisorState.NOT_PAIRED))
        }
        // Pareamento aparece: reset — volta a terminal depois, poll é 30s de novo.
        r.store.state = PairingLoad.Paired(record(savedAt = r.world.clock.wallSeconds()))
        r.world.advance(900_000L)
        assertEquals(1, r.launcher.launches.size)
        r.last().events.onEnded(LinkOutcome.UNPAIRED, 0); r.world.runDue()
        val before = r.spy.count(SupervisorState.NOT_PAIRED)
        r.world.advance(29_999); assertEquals(before, r.spy.count(SupervisorState.NOT_PAIRED))
        r.world.advance(1); assertEquals(before + 1, r.spy.count(SupervisorState.NOT_PAIRED))
    }

    @Test
    fun theWatchdogDoesNothingAfterAStop() {
        val r = rig()
        r.start()
        r.last().events.onEnded(LinkOutcome.CLOSED, 0); r.world.runDue()
        r.supervisor.stop(); r.world.runDue()
        r.world.sleep(10 * 60_000L)
        r.supervisor.nudge(); r.world.runDue()
        r.world.advance(120_000)
        assertEquals(1, r.launcher.launches.size)
        assertEquals(SupervisorState.STOPPED, r.spy.last())
    }

    @Test
    fun aLongWaitStalledBySleepIsAlsoRunLate() {
        // The token retry (5 min) and the backoff waits go through the same path as the reconnect.
        val r = rig()
        r.api.defaultFetch = VmList(emptyList(), 200)
        r.start()
        assertEquals(SupervisorState.NO_VM, r.spy.last())
        r.world.sleep(30 * 60_000L)
        r.supervisor.nudge(); r.world.runDue()
        assertEquals(2, r.api.fetches.size)
        assertEquals(4_000L, r.world.delays.last())
    }
}
