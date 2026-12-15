package com.wangzan101.mika.core.shell

import com.wangzan101.mika.core.adb.AdbConnectionException
import com.wangzan101.mika.core.adb.AdbKeyUnreadableException
import com.wangzan101.mika.core.adb.AdbPairingException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltinShellEngineTest {
    private val helper = MutableStateFlow<Any?>(null)

    private inner class FakePlatform : BuiltinShellPlatform {
        var pairedFlag = false
        var wireless: Boolean? = true
        var wifi = true
        var pairingPort: Int? = 37000
        var pairError: AdbPairingException.Reason? = null
        /** 每次起助手的结果:null = 成功并交接,其余抛对应异常;用完后一直成功。 */
        val launchResults = ArrayDeque<AdbConnectionException.Reason?>()
        var deliverOnLaunch = true
        var keyUnreadable = false
        val calls = mutableListOf<String>()

        override fun paired() = pairedFlag
        override fun setPaired(paired: Boolean) { pairedFlag = paired; calls += "paired=$paired" }
        override fun wirelessDebugging() = wireless
        override fun wifiConnected() = wifi
        /** 配对窗口没开([pairingPort] 为 null)时找满时限才说没找到。 */
        override suspend fun findPairingPort(timeoutMs: Long) = pairingPort ?: run { delay(timeoutMs); null }
        var pairHook: (() -> Unit)? = null
        override fun pair(port: Int, code: String) {
            calls += "pair $port $code"
            pairHook?.invoke()
            pairError?.let { throw AdbPairingException(it, "x") }
        }
        override suspend fun launchHelper() {
            calls += "launch"
            if (keyUnreadable) throw AdbKeyUnreadableException("cannot unwrap adbkey.bin")
            launchResults.removeFirstOrNull()?.let { throw AdbConnectionException(it, "x") }
            if (deliverOnLaunch) helper.value = "binder"
        }
        override fun stopHelper() { calls += "stop"; helper.value = null }
        override fun forget() { calls += "forget" }
        var usb = false
        override fun usbStarted() = usb
        override fun setUsbStarted(on: Boolean) { usb = on }

        /** 「用 root 启动」:是否请求过、有没有 su、su 记下的明确答复;[suAnswers] 是每次经 su 起助手时 su 的答复,用完后一直答应。 */
        var rootOn = false
        var suPresent = true
        var answered: SuAnswer? = null
        val suAnswers = ArrayDeque<SuAnswer>()
        fun enableRoot() {
            rootOn = true
            answered = SuAnswer.Granted
        }
        override fun rootStart() = RootStart.of(rootOn, suPresent, answered)
        override suspend fun launchHelperAsRoot(): SuAnswer? {
            calls += "su"
            if (!suPresent) return null
            val a = suAnswers.removeFirstOrNull() ?: SuAnswer.Granted
            if (a == SuAnswer.Granted && deliverOnLaunch) helper.value = "root"
            return a
        }
        override fun setRootAnswer(answer: SuAnswer?) { answered = answer }
        override fun requestRootStart(): Boolean {
            calls += "ask"
            answered = SuAnswer.Granted
            return true
        }

        /** How long the engine should wait for a stale helper's self-upgrade (read once per launch). */
        var selfUpgradeWait = 0L
        override fun selfUpgradeWaitMs() = selfUpgradeWait.also { selfUpgradeWait = 0L }

        var devOptions: Boolean? = null
        override fun developerOptions() = devOptions

        /** The adb tcp port on 127.0.0.1: allowed, listening, and what a connection to it throws. */
        var localPort = false
        var localListening = true
        var localError: AdbConnectionException.Reason? = null
        override fun localPortEnabled() = localPort
        override suspend fun launchHelperOverLocalPort(): Boolean {
            calls += "local"
            if (!localListening) return false
            localError?.let { throw AdbConnectionException(it, "x") }
            if (deliverOnLaunch) helper.value = "local"
            return true
        }
    }

    private val platform = FakePlatform()

    private var bank = false
    private fun TestScope.engine(
        backoff: Backoff = Backoff(baseMs = 1_000, maxMs = 8_000, maxAttempts = 3),
        autoOn: WirelessDebuggingAutoOn? = null,
    ) =
        BuiltinShellEngine(
            platform, helper, CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
            StandardTestDispatcher(testScheduler), backoff,
            graceMs = 3_000, handoffTimeoutMs = 10_000, autoOn = autoOn, bankMode = { bank },
        )

    /** 替用户打开无线调试:写的是假平台的开关;[revert] 为 true 时像不允许的 Wi-Fi 那样,写完马上被系统拨回。 */
    private var wants = true
    private var revert = false
    private var switchWrites = 0

    private fun TestScope.autoOn() = WirelessDebuggingAutoOn(
        wants = { wants }, canWrite = { true },
        read = { platform.wireless.also { if (revert) platform.wireless = false } },
        write = { switchWrites++; platform.wireless = true; true },
        now = { testScheduler.currentTime },
    )

    private fun launches() = platform.calls.count { it == "launch" }
    private fun suCalls() = platform.calls.count { it == "su" }

    @Test
    fun backoffDoublesAndStops() {
        val b = Backoff(baseMs = 1_000, maxMs = 5_000, maxAttempts = 4)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, null), (1..4).map { b.delayAfter(it) })
        assertEquals(5_000L, Backoff(baseMs = 1_000, maxMs = 5_000, maxAttempts = 10).delayAfter(6))
    }

    @Test
    fun failureReasonsMapToWhatTheUserShouldDo() {
        assertEquals(BuiltinShellFailure.WrongCode, BuiltinShellFailures.ofPairing(AdbPairingException.Reason.WRONG_CODE))
        assertEquals(BuiltinShellFailure.PairingWindowClosed, BuiltinShellFailures.ofPairing(AdbPairingException.Reason.CONNECT_FAILED))
        assertEquals(BuiltinShellFailure.Unknown, BuiltinShellFailures.ofPairing(AdbPairingException.Reason.TLS_FAILED))
        assertEquals(BuiltinShellFailure.NotLocal, BuiltinShellFailures.ofPairing(AdbPairingException.Reason.NOT_LOCAL))
        assertEquals(BuiltinShellFailure.AuthorizationRevoked, BuiltinShellFailures.ofConnection(AdbConnectionException.Reason.UNAUTHORIZED))
        assertEquals(BuiltinShellFailure.ConnectFailed, BuiltinShellFailures.ofConnection(AdbConnectionException.Reason.CONNECT_FAILED))
        assertEquals(BuiltinShellFailure.ConnectFailed, BuiltinShellFailures.ofConnection(AdbConnectionException.Reason.TLS_FAILED))
        assertEquals(BuiltinShellFailure.NotLocal, BuiltinShellFailures.ofConnection(AdbConnectionException.Reason.NOT_LOCAL))
        assertEquals(false, BuiltinShellFailures.retryable(BuiltinShellFailure.NotLocal))
    }

    /**
     * The case this port exists for: adbd restarted (USB reconfigured with wireless debugging off) and killed the
     * helper. No Wi-Fi, no pairing, wireless debugging off: the watchdog brings it back over 127.0.0.1.
     */
    @Test
    fun localPortRelaunchesWithoutWifiOrPairing() = runTest {
        platform.localPort = true
        platform.wifi = false
        platform.wireless = false
        helper.value = "usb"
        val e = engine()
        e.start()
        advanceUntilIdle()
        helper.value = null
        advanceUntilIdle()
        assertEquals(listOf("local"), platform.calls)
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    /** Nothing listens on the port (rebooted since): a paired Mika goes on over wireless debugging as before. */
    @Test
    fun closedLocalPortFallsBackToWirelessDebugging() = runTest {
        platform.localPort = true
        platform.localListening = false
        platform.pairedFlag = true
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(listOf("local", "launch"), platform.calls)
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    /**
     * Closed port and no other way in (after a reboot, until `adb tcpip 5555` is run again): say the cable command is
     * needed, and keep looking at the port. When it opens, the helper comes back with no one opening the app. Seen on
     * the phone: after the 21:12 boot the port stayed closed; `adb tcpip 5555` at ~21:22 brought the helper back alone.
     */
    @Test
    fun closedLocalPortWithoutPairingKeepsLookingUntilItOpens() = runTest {
        platform.localPort = true
        platform.localListening = false
        platform.usb = true
        helper.value = "usb"
        val e = engine()
        e.start()
        runCurrent()
        helper.value = null
        advanceTimeBy(2_000)
        assertEquals(listOf("local"), platform.calls)
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.UsbHelperStopped), e.status.value)
        // Right after the loss it looks every 5 s: adbd takes a few seconds to come back.
        advanceTimeBy(5_000)
        assertEquals(2, platform.calls.size)
        platform.localListening = true
        advanceTimeBy(5_000)
        assertEquals(3, platform.calls.size)
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        // Up: the watching stops.
        advanceUntilIdle()
        assertEquals(3, platform.calls.size)
    }

    /** After the first minute of fast looks the port is watched every 30 s: cheap, and not a busy loop all night. */
    @Test
    fun localPortWatchSlowsDownAfterTheFirstMinute() = runTest {
        platform.localPort = true
        platform.localListening = false
        platform.usb = true
        helper.value = "usb"
        val e = engine()
        e.start()
        runCurrent()
        helper.value = null
        // First try 1 s after the loss, then 12 fast looks 5 s apart: 13 tries by +61 s.
        advanceTimeBy(62_000)
        assertEquals(13, platform.calls.size)
        // Then every 30 s.
        advanceTimeBy(28_000)
        assertEquals(13, platform.calls.size)
        advanceTimeBy(2_000)
        assertEquals(14, platform.calls.size)
        // It opens: up, and the watching stops.
        platform.localListening = true
        advanceTimeBy(30_000)
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        advanceUntilIdle()
        assertEquals(15, platform.calls.size)
    }

    /**
     * The port refused us and there is no pairing to fall back on (the key is not approved on the phone yet): say so,
     * but keep looking. Approving the dialog is picked up by the next poll, with no second dialog.
     */
    @Test
    fun refusedLocalPortWithoutPairingKeepsLookingUntilApproved() = runTest {
        platform.localPort = true
        platform.usb = true
        platform.localError = AdbConnectionException.Reason.UNAUTHORIZED
        val e = engine()
        e.start()
        // Not advanceUntilIdle: the port is watched for as long as it refuses, so the scheduler is never idle.
        advanceTimeBy(4_000)
        assertEquals(listOf("local"), platform.calls)
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.AuthorizationRevoked), e.status.value)
        advanceTimeBy(5_000)
        assertEquals(listOf("local", "local"), platform.calls)
        platform.localError = null
        advanceTimeBy(5_000)
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        advanceUntilIdle()
        assertEquals(3, platform.calls.size)
    }

    /**
     * A phone that never set phone control up is not put on a standing loop: the port is tried when something asks
     * (the port may be open from `adb tcpip`), and a closed one is simply "not set up" until the next ask.
     */
    @Test
    fun neverSetUpPhoneTriesTheLocalPortButDoesNotPoll() = runTest {
        platform.localPort = true
        platform.localListening = false
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(listOf("local"), platform.calls)
        assertEquals(BuiltinShellStatus.NotPaired, e.status.value)
        // An open port is taken the next time something asks for the helper.
        platform.localListening = true
        e.need()
        advanceUntilIdle()
        assertEquals(listOf("local", "local"), platform.calls)
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    /**
     * The owner's rule for the proactive wake-up: a paired Mika never insists without Wi-Fi (it would reach the wireless
     * path and its debugging switch), local port or not. Only where the local port is the way back does it ask.
     */
    @Test
    fun localPortNeverMakesAPairedWakeUpInsist() = runTest {
        platform.localPort = true
        platform.pairedFlag = true
        platform.wifi = false
        val e = engine()
        assertEquals(HelperWarmup.Decision.Dormant("wifi_off"), e.warm(null))
        platform.wifi = true
        platform.wireless = false
        assertEquals(HelperWarmup.Decision.Dormant("debugging_off"), e.warm(null))
        // Not paired, set up by cable: the local port is the way back, so it asks.
        platform.pairedFlag = false
        platform.usb = true
        assertEquals(HelperWarmup.Decision.Ask, e.warm(null))
    }

    /** A paired Mika does not poll the port: the wireless path has its own watchdog and backoff. */
    @Test
    fun closedLocalPortDoesNotPollWhenPaired() = runTest {
        platform.localPort = true
        platform.localListening = false
        platform.pairedFlag = true
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(listOf("local", "launch"), platform.calls)
    }

    /** The port refused us (key not approved yet): a paired Mika still has wireless debugging. */
    @Test
    fun refusedLocalPortFallsBackWhenPaired() = runTest {
        platform.localPort = true
        platform.localError = AdbConnectionException.Reason.UNAUTHORIZED
        platform.pairedFlag = true
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(listOf("local", "launch"), platform.calls)
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    /** Off (the default for any platform that does not offer it): the port is never tried. */
    @Test
    fun localPortOffIsNeverTried() = runTest {
        platform.pairedFlag = true
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(listOf("launch"), platform.calls)
    }

    @Test
    fun notPairedNeverLaunches() = runTest {
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.NotPaired, e.status.value)
        e.need()
        advanceUntilIdle()
        assertEquals(0, launches())
    }

    @Test
    fun pairingThenLaunchEndsRunning() = runTest {
        val e = engine()
        e.startPairing("123456", null)
        assertEquals(listOf("pair 37000 123456", "paired=true", "launch"), platform.calls)
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun pairingFailuresAreReported() = runTest {
        val e = engine()
        platform.pairError = AdbPairingException.Reason.WRONG_CODE
        e.startPairing("123456", 40000)
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.WrongCode), e.status.value)
        assertEquals(false, platform.pairedFlag)
        platform.pairingPort = null
        e.startPairing("123456", null)
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.PairingWindowClosed), e.status.value)
    }

    /** 诊断信息用的最近一次出错:异常类别、原因和说明;连上后清空。 */
    @Test
    fun lastErrorRecordedAndClearedOnSuccess() = runTest {
        val e = engine()
        platform.pairError = AdbPairingException.Reason.WRONG_CODE
        e.startPairing("123456", 40000)
        assertEquals("AdbPairingException(WRONG_CODE): x", e.lastError)
        platform.pairError = null
        platform.launchResults += AdbConnectionException.Reason.UNAUTHORIZED
        e.startPairing("123456", 40000)
        assertEquals("AdbConnectionException(UNAUTHORIZED): x", e.lastError)
        e.retry()
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        assertEquals(null, e.lastError)
    }

    @Test
    fun startupWaitsForRedeliveryBeforeLaunching() = runTest {
        platform.pairedFlag = true
        val e = engine()
        e.start()
        runCurrent()
        assertEquals(BuiltinShellStatus.Connecting, e.status.value)
        advanceTimeBy(2_000)
        // 还活着的助手在宽限期内交接了:不用再经 adbd 起
        helper.value = "old"
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        assertEquals(0, launches())
    }

    @Test
    fun startupLaunchesAfterGraceWhenNobodyDelivers() = runTest {
        platform.pairedFlag = true
        val e = engine()
        e.start()
        advanceTimeBy(2_999)
        assertEquals(0, launches())
        advanceUntilIdle()
        assertEquals(1, launches())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun deathIsFollowedByRestartWithBackoff() = runTest {
        platform.pairedFlag = true
        helper.value = "first"
        val e = engine()
        e.start()
        runCurrent()
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        platform.launchResults += listOf(AdbConnectionException.Reason.CONNECT_FAILED, AdbConnectionException.Reason.CONNECT_FAILED)
        helper.value = null
        runCurrent()
        assertEquals(BuiltinShellStatus.Connecting, e.status.value)
        advanceTimeBy(1_001)
        assertEquals(1, launches())
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.ConnectFailed), e.status.value)
        // 第 1 次失败后等 1 s,第 2 次失败后等 2 s
        advanceTimeBy(1_001)
        assertEquals(2, launches())
        advanceTimeBy(1_000)
        assertEquals(2, launches())
        advanceUntilIdle()
        assertEquals(3, launches())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun afterTheBackoffAutomaticRetriesStop() = runTest {
        platform.pairedFlag = true
        platform.launchResults += List(10) { AdbConnectionException.Reason.CONNECT_FAILED }
        val e = engine()
        e.start()
        // grace 3 s, then 1 s and 2 s of backoff: three tries by t = 6 s
        advanceTimeBy(6_001)
        assertEquals(3, launches())
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.ConnectFailed), e.status.value)
        // Backoff used up: automatic attempts stop in Failed (manual port remains usable).
        advanceTimeBy(10 * 60_000L)
        assertEquals(3, launches())
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.ConnectFailed), e.status.value)
    }

    @Test
    fun theUserCanRetryAfterAutomaticRetriesStop() = runTest {
        platform.pairedFlag = true
        platform.launchResults += List(3) { AdbConnectionException.Reason.CONNECT_FAILED }
        val e = engine()
        e.start()
        advanceTimeBy(6_001)
        assertEquals(3, launches())
        e.retry()
        assertEquals(4, launches())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun cancelAutoConnectStopsRetriesUntilExplicitRetry() = runTest {
        platform.pairedFlag = true
        platform.launchResults += List(3) { AdbConnectionException.Reason.CONNECT_FAILED }
        val e = engine()
        e.start()
        advanceTimeBy(3_001)
        assertEquals(1, launches())
        e.cancelAutoConnect()
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.ConnectFailed), e.status.value)
        advanceTimeBy(10 * 60_000L)
        e.need()
        e.wifiAvailable()
        runCurrent()
        assertEquals(1, launches())
        e.retry()
        assertEquals(2, launches())
    }

    @Test
    fun bankModeStopsHelperAndBlocksRetryUntilExit() = runTest {
        platform.pairedFlag = true
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        bank = true
        helper.value = null
        e.pauseForBank()
        assertTrue("stop" in platform.calls)
        e.retry()
        e.need()
        advanceTimeBy(10 * 60_000L)
        assertEquals(1, launches())
        bank = false
        e.retry()
        assertEquals(2, launches())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun needDoesNotRestartAfterAutomaticRetriesStop() = runTest {
        platform.pairedFlag = true
        platform.launchResults += List(4) { AdbConnectionException.Reason.CONNECT_FAILED }
        val e = engine()
        e.start()
        advanceTimeBy(6_001)
        assertEquals(3, launches())
        // Warm/need must not resurrect the loop; only explicit retry does.
        e.need()
        runCurrent()
        advanceTimeBy(10 * 60_000L)
        assertEquals(3, launches())
        e.retry()
        assertEquals(4, launches())
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.ConnectFailed), e.status.value)
    }

    @Test
    fun wifiComingBackRestartsAfterARetryableFailure() = runTest {
        platform.pairedFlag = true
        platform.launchResults += List(4) { AdbConnectionException.Reason.CONNECT_FAILED }
        val e = engine()
        e.start()
        advanceTimeBy(6_001)
        assertEquals(3, launches())
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.ConnectFailed), e.status.value)
        // A Wi-Fi connects: one extra attempt, but the backoff does NOT reset (judge J6):
        // it waits out the current step (maxMs in this harness) instead of firing at once.
        e.wifiAvailable()
        runCurrent()
        assertEquals(3, launches())
        advanceTimeBy(8_001)
        assertEquals(4, launches())
        // That attempt failed too and the episode budget is spent: it stops instead of looping.
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.ConnectFailed), e.status.value)
        e.retry()
        assertEquals(5, launches())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun environmentCallbacksCannotLoopForever() = runTest {
        platform.pairedFlag = true
        platform.launchResults += List(30) { AdbConnectionException.Reason.CONNECT_FAILED }
        val e = engine()
        e.start()
        advanceTimeBy(6_001)
        assertEquals(3, launches())
        // Flapping Wi-Fi grants at most 3 extra attempts per episode, then only the user re-arms.
        repeat(10) {
            e.wifiAvailable()
            advanceTimeBy(120_001)
        }
        assertEquals(6, launches())
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.ConnectFailed), e.status.value)
        e.retry()
        assertEquals(7, launches())
    }

    @Test
    fun unreadableKeyAsksToPairAgainAndIsNotRetried() = runTest {
        platform.pairedFlag = true
        platform.keyUnreadable = true
        val e = engine()
        e.retry()
        advanceUntilIdle()
        assertEquals(1, launches())
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.KeyUnreadable, BuiltinShellFix.RePair), e.status.value)
        assertTrue(e.lastError!!.startsWith("AdbKeyUnreadableException"))
    }

    @Test
    fun notLocalIsNotRetriedAsANetworkFailure() = runTest {
        platform.pairedFlag = true
        platform.wifi = false // 也不能被二次归成 NoWifi
        platform.launchResults += AdbConnectionException.Reason.NOT_LOCAL
        val e = engine()
        e.retry()
        advanceUntilIdle()
        assertEquals(1, launches())
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.NotLocal), e.status.value)
    }

    @Test
    fun revokedKeyAndMissingWifiAreNotRetriedAutomatically() = runTest {
        platform.pairedFlag = true
        platform.launchResults += AdbConnectionException.Reason.UNAUTHORIZED
        val e = engine()
        e.retry()
        advanceUntilIdle()
        assertEquals(1, launches())
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.AuthorizationRevoked, BuiltinShellFix.RePair), e.status.value)

        platform.wifi = false
        platform.launchResults += AdbConnectionException.Reason.CONNECT_FAILED
        e.retry()
        advanceUntilIdle()
        assertEquals(2, launches())
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.NoWifi), e.status.value)
    }

    @Test
    fun wifiComingBackRetriesAfterNoWifi() = runTest {
        platform.pairedFlag = true
        platform.wifi = false
        platform.launchResults += AdbConnectionException.Reason.CONNECT_FAILED
        val e = engine()
        e.retry()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.NoWifi), e.status.value)

        platform.wifi = true
        e.wifiAvailable()
        advanceUntilIdle()
        assertEquals(2, launches())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun wifiComingBackIgnoredUnlessWaitingForWifi() = runTest {
        platform.pairedFlag = true
        platform.launchResults += AdbConnectionException.Reason.UNAUTHORIZED
        val e = engine()
        e.retry()
        advanceUntilIdle()
        e.wifiAvailable()
        advanceUntilIdle()
        assertEquals(1, launches())
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.AuthorizationRevoked, BuiltinShellFix.RePair), e.status.value)
    }

    @Test
    fun wirelessDebuggingOffWaitsForTheSwitch() = runTest {
        platform.pairedFlag = true
        platform.wireless = false
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.WirelessDebuggingOff, e.status.value)
        assertEquals(0, launches())
        platform.wireless = true
        e.wirelessDebuggingChanged()
        advanceUntilIdle()
        assertEquals(1, launches())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun wirelessDebuggingOffIsTurnedOnWhenTheHelperIsNeeded() = runTest {
        platform.pairedFlag = true
        platform.wireless = false
        val e = engine(autoOn = autoOn())
        e.start()
        advanceUntilIdle()
        assertEquals(1, switchWrites)
        assertEquals(1, launches())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun revertedOnThisWifiStopsAndSaysSoUntilWifiChanges() = runTest {
        platform.pairedFlag = true
        platform.wireless = false
        revert = true
        val e = engine(autoOn = autoOn())
        e.start()
        // Bounded steps, not advanceUntilIdle: the block's one retry at its lapse (10 min) is tested on its own below
        advanceTimeBy(2 * 60_000)
        // Two delayed re-tries (boot races), then the network is taken as not allowed
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.WifiNotAllowed), e.status.value)
        assertEquals(3, switchWrites)
        assertEquals(0, launches())

        // 要用助手、开关又变了:不再写(每写一次系统就弹一次框)
        e.need()
        e.wirelessDebuggingChanged()
        advanceTimeBy(60_000)
        assertEquals(3, switchWrites)
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.WifiNotAllowed), e.status.value)

        // 换到了允许过的 Wi-Fi:再写一次,这次开着
        revert = false
        e.wifiAvailable()
        advanceUntilIdle()
        assertEquals(4, switchWrites)
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun aNotAllowedBlockIsRetriedOnceWhenItLapses() = runTest {
        // Boot race on the trusted Wi-Fi that outlasted both tolerated flip-backs: blocked as not allowed.
        platform.pairedFlag = true
        platform.wireless = false
        revert = true
        val e = engine(autoOn = autoOn())
        e.start()
        advanceTimeBy(2 * 60_000)
        assertEquals(3, switchWrites)
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.WifiNotAllowed), e.status.value)
        // The system settled, but the block holds for its 10 minutes: no write (no prompt) before that.
        revert = false
        advanceTimeBy(WirelessDebuggingAutoOn.NOT_ALLOWED_TTL_MS - 3 * 60_000)
        assertEquals(3, switchWrites)
        // At the lapse the engine comes back by itself (same Wi-Fi, nobody asked) and the write sticks.
        advanceUntilIdle()
        assertEquals(4, switchWrites)
        assertEquals(1, launches())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun onANetworkThatIsReallyNotAllowedTheLapseCostsOnePromptPerWifi() = runTest {
        platform.pairedFlag = true
        platform.wireless = false
        revert = true
        val e = engine(autoOn = autoOn())
        e.start()
        advanceTimeBy(WirelessDebuggingAutoOn.NOT_ALLOWED_TTL_MS + 3 * 60_000)
        // Three writes, then the one retry at the lapse flips back too and blocks again.
        assertEquals(4, switchWrites)
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.WifiNotAllowed), e.status.value)
        // No further retry by itself on this Wi-Fi, however long it stays.
        advanceTimeBy(5 * WirelessDebuggingAutoOn.NOT_ALLOWED_TTL_MS)
        advanceUntilIdle()
        assertEquals(4, switchWrites)
        assertEquals(0, launches())
        // A Wi-Fi change starts over (and arms the lapse retry again).
        revert = false
        e.wifiAvailable()
        advanceUntilIdle()
        assertEquals(5, switchWrites)
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun aFlipBackRightAfterBootIsRetriedOnTheSameWifi() = runTest {
        platform.pairedFlag = true
        platform.wireless = false
        revert = true
        val e = engine(autoOn = autoOn())
        e.start()
        // grace 3 s, write, flipped back by the system a moment later
        advanceTimeBy(4_000)
        assertEquals(1, switchWrites)
        assertEquals(BuiltinShellStatus.WirelessDebuggingOff, e.status.value)
        // The system settles (trusted network): the engine writes again by itself 20 s later, no Wi-Fi change needed
        revert = false
        advanceTimeBy(20_000)
        assertEquals(2, switchWrites)
        advanceUntilIdle()
        assertEquals(1, launches())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun userRetryWritesAgainAfterARevert() = runTest {
        platform.pairedFlag = true
        platform.wireless = false
        revert = true
        val e = engine(autoOn = autoOn())
        e.retry()
        assertEquals(1, switchWrites)
        // 用户在系统弹框里允许了、再点重试
        revert = false
        e.retry()
        assertEquals(2, switchWrites)
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun switchOffInMikaNeverWrites() = runTest {
        platform.pairedFlag = true
        platform.wireless = false
        wants = false
        val e = engine(autoOn = autoOn())
        e.start()
        advanceUntilIdle()
        e.wifiAvailable()
        e.need()
        advanceUntilIdle()
        assertEquals(0, switchWrites)
        assertEquals(BuiltinShellStatus.WirelessDebuggingOff, e.status.value)
    }

    @Test
    fun withoutWifiWaitsAndTurnsOnWhenWifiComesBack() = runTest {
        platform.pairedFlag = true
        platform.wireless = false
        platform.wifi = false
        val e = engine(autoOn = autoOn())
        e.start()
        advanceUntilIdle()
        assertEquals(0, switchWrites)
        assertEquals(BuiltinShellStatus.WirelessDebuggingOff, e.status.value)

        platform.wifi = true
        e.wifiAvailable()
        advanceUntilIdle()
        assertEquals(1, switchWrites)
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun launchedButNeverHandedOffIsHelperStartFailed() = runTest {
        platform.pairedFlag = true
        platform.deliverOnLaunch = false
        val e = engine(Backoff(maxAttempts = 1))
        e.retry()
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.HelperStartFailed), e.status.value)
        // Paired on Wi-Fi the slow retry keeps going: let it succeed so runTest's final drain ends
        platform.deliverOnLaunch = true
    }

    @Test
    fun needLaunchesOnceEvenIfCalledRepeatedly() = runTest {
        platform.pairedFlag = true
        val e = engine()
        e.need()
        e.need()
        advanceUntilIdle()
        assertEquals(1, launches())
    }

    @Test
    fun unpairStopsHelperAndForgets() = runTest {
        platform.pairedFlag = true
        helper.value = "h"
        val e = engine()
        e.start()
        runCurrent()
        e.unpair()
        advanceUntilIdle()
        assertTrue(platform.calls.containsAll(listOf("stop", "forget", "paired=false")))
        assertEquals(BuiltinShellStatus.NotPaired, e.status.value)
        assertEquals(0, launches())
    }

    /** 电脑经 USB 起的助手没配对也收下:状态是运行中,并记下「是电脑起的」;手机操作和配对过的一样可用。 */
    @Test
    fun usbStartedHelperRunsWithoutPairing() = runTest {
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.NotPaired, e.status.value)
        helper.value = "usb"
        runCurrent()
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        assertTrue(platform.usb)
        assertEquals(false, e.paired)
        assertEquals(0, launches())
    }

    /** 没配对时电脑起的助手停了:不当作从没设置过,说它停了;Mika 自己不去起(起不来)。 */
    @Test
    fun usbHelperStoppingSaysSoAndDoesNotLaunch() = runTest {
        val e = engine()
        e.start()
        helper.value = "usb"
        runCurrent()
        helper.value = null
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.UsbHelperStopped), e.status.value)
        e.need()
        e.retry()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.UsbHelperStopped), e.status.value)
        assertEquals(0, launches())
        // 再运行一次命令,不是去配对无线调试
        assertEquals(BuiltinShellFix.RunUsbCommand, (e.status.value as BuiltinShellStatus.Failed).fix)
        assertEquals(HelperRestart.UsbCommand, e.restart)
    }

    /** 用着用着断了(比如助手正在换一个新的来交接):先显示正在连接,等一会儿还没回来才说停了。 */
    @Test
    fun usbHelperDropMidRunGetsAGraceBeforeStopped() = runTest {
        val e = engine()
        e.start()
        helper.value = "usb"
        runCurrent()
        helper.value = null
        runCurrent()
        assertEquals(BuiltinShellStatus.Connecting, e.status.value)
        advanceTimeBy(2_000)
        assertEquals(BuiltinShellStatus.Connecting, e.status.value)
        // 换手完成:新的助手来交接,一直没有闪成「已停止」
        helper.value = "usb2"
        runCurrent()
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        assertEquals(0, launches())
    }

    /** 助手停了以后靠什么再起来:没设置、只用 USB 命令起过、配对过无线调试(配对过优先,哪怕上次是用命令起的)。 */
    @Test
    fun restartRouteFollowsHowTheHelperCameUp() = runTest {
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(HelperRestart.None, e.restart)
        helper.value = "usb"
        runCurrent()
        assertEquals(HelperRestart.UsbCommand, e.restart)
        platform.pairedFlag = true
        assertEquals(HelperRestart.Wireless, e.restart)
    }

    /** 重启后(新进程)助手没来交接:先等一会儿(还活着的会自己来),等不到才说它停了。 */
    @Test
    fun afterRestartUsbHelperGetsAGraceThenStopped() = runTest {
        platform.usb = true
        val e = engine()
        assertEquals(BuiltinShellStatus.Connecting, e.status.value)
        e.start()
        advanceTimeBy(2_000)
        assertEquals(BuiltinShellStatus.Connecting, e.status.value)
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.UsbHelperStopped), e.status.value)
        assertEquals(0, launches())
    }

    @Test
    fun usbHelperComingBackWithinGraceIsRunning() = runTest {
        platform.usb = true
        val e = engine()
        e.start()
        advanceTimeBy(1_000)
        helper.value = "usb"
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    /** 配对过就照旧由看门狗经无线调试重起,不提示跑命令。 */
    @Test
    fun pairedUsbHelperIsRestartedWireless() = runTest {
        platform.usb = true
        platform.pairedFlag = true
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        assertEquals(1, launches())
    }

    /** 解除配对把「电脑起过」也忘掉:之后是没设置,不是「停了」。 */
    @Test
    fun unpairForgetsUsbStart() = runTest {
        val e = engine()
        e.start()
        helper.value = "usb"
        runCurrent()
        e.unpair()
        advanceUntilIdle()
        assertEquals(false, platform.usb)
        assertEquals(BuiltinShellStatus.NotPaired, e.status.value)
    }

    @Test
    fun discoveryReportsFoundPort() = runTest {
        val e = engine()
        e.startDiscovery()
        assertEquals(PairingDiscovery.Searching, e.pairingDiscovery.value)
        advanceUntilIdle()
        assertEquals(PairingDiscovery.Found(37000), e.pairingDiscovery.value)
        e.stopDiscovery()
        assertEquals(PairingDiscovery.Idle, e.pairingDiscovery.value)
    }

    /** 还在找时再开始一次(用户又回到配对这件事上),找的时限从这时重新算,不按第一次开始的时候收工。 */
    @Test
    fun startingDiscoveryAgainRestartsTheSearchTime() = runTest {
        val e = engine()
        platform.pairingPort = null
        e.startDiscovery()
        advanceTimeBy(9 * 60_000L)
        e.startDiscovery()
        advanceTimeBy(9 * 60_000L)
        assertEquals(PairingDiscovery.Searching, e.pairingDiscovery.value)
        advanceTimeBy(2 * 60_000L)
        assertEquals(PairingDiscovery.Idle, e.pairingDiscovery.value)
    }

    /** 打开了「用 root 启动」:没配对也由看门狗经 su 起助手,不碰无线调试;不记成「电脑起的」。 */
    @Test
    fun rootStartLaunchesWithoutPairing() = runTest {
        platform.enableRoot()
        platform.wireless = false
        val e = engine()
        assertEquals(BuiltinShellStatus.Connecting, e.status.value)
        assertTrue(e.rootStart)
        e.start()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        assertEquals(1, suCalls())
        assertEquals(0, launches())
        assertEquals(false, platform.usb)
    }

    /** 助手死了(或重启后)由看门狗经 su 自己再起,不用配对、不用电脑。 */
    @Test
    fun rootRestartsTheHelperAfterItDies() = runTest {
        platform.enableRoot()
        val e = engine()
        e.start()
        advanceUntilIdle()
        helper.value = null
        runCurrent()
        assertEquals(BuiltinShellStatus.Connecting, e.status.value)
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        assertEquals(2, suCalls())
    }

    /** 几条路都有时先走 root;root 起不来(这里是交接超时)且配过对,接着走无线调试。 */
    @Test
    fun rootIsPreferredAndWirelessIsTheFallback() = runTest {
        platform.enableRoot()
        platform.pairedFlag = true
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(listOf("su"), platform.calls)
        helper.value = null
        platform.deliverOnLaunch = false
        advanceTimeBy(1_000)
        runCurrent()
        platform.deliverOnLaunch = true
        advanceUntilIdle()
        // 第二次:su 答应了却没等到交接,换无线调试起来
        assertEquals(listOf("su", "su", "launch"), platform.calls)
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    /** su 拒绝了:记下来,报「root 被拒绝」,之后不再自己去问 su(助手需要时也不问),直到用户点重试。 */
    @Test
    fun rootDenialIsRecordedAndNotRetriedUntilTheUserAsks() = runTest {
        platform.enableRoot()
        platform.suAnswers += SuAnswer.Denied
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.RootDenied), e.status.value)
        assertEquals(SuAnswer.Denied, platform.answered)
        assertEquals(false, e.rootStart)
        e.need()
        advanceTimeBy(120_000)
        advanceUntilIdle()
        assertEquals(1, suCalls())
        assertEquals(BuiltinShellFix.Retry, (e.status.value as BuiltinShellStatus.Failed).fix)
        // 用户点了重试:平台异步再请求授权,此时尚未直接起助手
        e.retry()
        assertEquals(BuiltinShellStatus.Connecting, e.status.value)
        assertEquals(1, suCalls())
        assertEquals("ask", platform.calls.last())
        // 授权完成后平台通知引擎,才按新答复启动
        e.rootChanged()
        advanceUntilIdle()
        assertEquals(2, suCalls())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    /** su 不回话、切不到 shell 身份也一样不反复去问,各自报自己的原因。 */
    @Test
    fun rootNoAnswerAndWrongUidStopAndSaySo() = runTest {
        platform.enableRoot()
        platform.suAnswers += SuAnswer.NoAnswer
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.RootNoAnswer), e.status.value)
        platform.suAnswers += SuAnswer.WrongUid
        e.retry()
        e.rootChanged()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.RootNoShellUid), e.status.value)
        e.need()
        advanceUntilIdle()
        assertEquals(2, suCalls())
    }

    /** 配过对时 su 拒绝了就走无线调试,状态是运行中(root 的问题在设置里那一项说)。 */
    @Test
    fun rootDeniedButPairedRunsOverWireless() = runTest {
        platform.enableRoot()
        platform.pairedFlag = true
        platform.suAnswers += SuAnswer.Denied
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        assertEquals(listOf("su", "launch"), platform.calls)
        helper.value = null
        advanceUntilIdle()
        // 拒绝之后不再问 su
        assertEquals(listOf("su", "launch", "launch"), platform.calls)
    }

    /** 打开了「用 root 启动」,su 却没了:没配对时说 root 用不了了。 */
    @Test
    fun rootGoneSaysSo() = runTest {
        platform.enableRoot()
        platform.suPresent = false
        val e = engine()
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.RootUnavailable), e.status.value)
        e.start()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.RootUnavailable), e.status.value)
        assertEquals(0, suCalls())
    }

    /** 只记录过用户想用时仍不能自动问 su;必须已有明确的授权答复。 */
    @Test
    fun rootStartNeverAsksWithoutStoredAuthorization() = runTest {
        platform.rootOn = true
        platform.answered = null
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.NotPaired, e.status.value)
        assertEquals(0, suCalls())
    }

    /** 用户在设置里授权或停止自动启动:助手不在时按新的情况马上处理。 */
    @Test
    fun rootSwitchChangesTakeEffectRightAway() = runTest {
        val e = engine()
        e.start()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.NotPaired, e.status.value)
        platform.enableRoot()
        e.rootChanged()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        assertEquals(1, suCalls())
        platform.rootOn = false
        helper.value = null
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.NotPaired, e.status.value)
        assertEquals(1, suCalls())
    }

    @Test
    fun aStaleHelperUpgradingItselfNeedsNoLaunch() = runTest {
        platform.pairedFlag = true
        platform.selfUpgradeWait = 20_000
        val e = engine()
        e.start()
        advanceTimeBy(3_000 + 5_000)
        runCurrent()
        assertEquals(BuiltinShellStatus.Connecting, e.status.value)
        // The successor started from the updated APK hands off by itself.
        helper.value = "successor"
        advanceUntilIdle()
        assertEquals(0, launches())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun withoutASuccessorTheWatchdogLaunchesAfterTheUpgradeWindow() = runTest {
        platform.pairedFlag = true
        platform.selfUpgradeWait = 20_000
        val e = engine()
        e.start()
        advanceTimeBy(3_000 + 19_000)
        runCurrent()
        assertEquals(0, launches())
        advanceUntilIdle()
        assertEquals(1, launches())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun aGadgetLaunchPutsWirelessDebuggingBackOff() = runTest {
        platform.pairedFlag = true
        platform.wireless = false
        var offWrites = 0
        val auto = WirelessDebuggingAutoOn(
            wants = { true }, canWrite = { true }, read = { platform.wireless },
            write = { switchWrites++; platform.wireless = true; true },
            now = { testScheduler.currentTime },
            restoreAfterLaunch = { true },
            writeOff = { offWrites++; platform.wireless = false; true },
        )
        val e = engine(autoOn = auto)
        e.start()
        advanceUntilIdle()
        assertEquals(1, switchWrites)
        assertEquals(1, launches())
        assertEquals(AutoOffOutcome.Restored, auto.lastOff.value)
        assertEquals(1, offWrites)
        assertEquals(false, platform.wireless)
        assertEquals(AutoOffOutcome.Restored, auto.lastOff.value)
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        // The switch change caused by Mika itself does not disturb the running helper.
        e.wirelessDebuggingChanged()
        advanceUntilIdle()
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        assertEquals(1, launches())
    }

    private var offWrites = 0
    private fun TestScope.gadgetAutoOn() = WirelessDebuggingAutoOn(
        wants = { true }, canWrite = { true }, read = { platform.wireless },
        write = { switchWrites++; platform.wireless = true; true },
        now = { testScheduler.currentTime },
        restoreAfterLaunch = { true },
        writeOff = { offWrites++; platform.wireless = false; true },
    )

    @Test
    fun developerOptionsOffStopsTheAdbLoopAndClosesTheSwitch() = runTest {
        platform.pairedFlag = true
        platform.wireless = false
        platform.devOptions = false
        val e = engine(autoOn = gadgetAutoOn())
        e.start()
        advanceUntilIdle()
        assertEquals(0, launches())
        assertEquals(0, switchWrites)
        assertEquals(BuiltinShellStatus.WirelessDebuggingOff, e.status.value)
        // Asked again (a gadget call, a switch change): still no connection attempts.
        e.need()
        e.wirelessDebuggingChanged()
        advanceUntilIdle()
        assertEquals(0, launches())
        // Turned back on by the user: the paired connection works again.
        platform.devOptions = true
        e.developerOptionsChanged()
        advanceUntilIdle()
        assertEquals(1, launches())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun aSwitchOpenedForAFailedLaunchStaysOnWhenTheWatchdogGivesUp() = runTest {
        platform.pairedFlag = true
        platform.wireless = false
        platform.launchResults += AdbConnectionException.Reason.UNAUTHORIZED
        // Even where closing after a launch is asked for: closing makes HyperOS restart adbd on every USB change.
        val auto = gadgetAutoOn()
        val e = engine(autoOn = auto)
        e.start()
        advanceUntilIdle()
        assertEquals(1, launches())
        assertEquals(1, switchWrites)
        assertEquals(0, offWrites)
        assertEquals(true, platform.wireless)
        assertEquals(AutoOffOutcome.KeptOn, auto.lastOff.value)
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.AuthorizationRevoked, BuiltinShellFix.RePair), e.status.value)
    }

    @Test
    fun aSwitchMikaOpenedStaysOnSoTheNextLossNeedsNoWrite() = runTest {
        // Production wiring: no restoreAfterLaunch, gadget or not.
        platform.pairedFlag = true
        platform.wireless = false
        val auto = autoOn()
        val e = engine(autoOn = auto)
        e.start()
        advanceUntilIdle()
        assertEquals(1, switchWrites)
        assertEquals(BuiltinShellStatus.Running, e.status.value)
        assertEquals(true, platform.wireless)
        assertEquals(AutoOffOutcome.KeptOn, auto.lastOff.value)

        // A USB change takes the helper: the switch is still on, the relaunch writes nothing
        helper.value = null
        advanceUntilIdle()
        assertEquals(2, launches())
        assertEquals(1, switchWrites)
        assertEquals(BuiltinShellStatus.Running, e.status.value)

        // The owner turns it off by hand: nothing writes it back while the helper runs...
        platform.wireless = false
        e.wirelessDebuggingChanged()
        advanceUntilIdle()
        assertEquals(1, switchWrites)
        assertEquals(false, platform.wireless)
        // ...only the gated auto-on, once the helper is needed again
        helper.value = null
        advanceUntilIdle()
        assertEquals(2, switchWrites)
        assertEquals(3, launches())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun theSwitchStaysOnWhenAutomaticRetriesStop() = runTest {
        platform.pairedFlag = true
        platform.wireless = false
        platform.launchResults += List(4) { AdbConnectionException.Reason.CONNECT_FAILED }
        val auto = gadgetAutoOn()
        val e = engine(autoOn = auto)
        e.start()
        // grace, settle 3 s, three backoff tries: the backoff is used up, the switch was not closed
        advanceTimeBy(10_000)
        assertEquals(3, launches())
        assertEquals(0, offWrites)
        assertEquals(true, platform.wireless)
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.ConnectFailed), e.status.value)
        advanceTimeBy(60_000)
        assertEquals(3, launches())
        assertEquals(1, switchWrites)
    }

    @Test
    fun terminalNonRetryableFailureIsNotRelaunchedByNeedOrWarm() = runTest {
        platform.pairedFlag = true
        platform.launchResults += AdbConnectionException.Reason.UNAUTHORIZED
        val e = engine()
        e.retry()
        advanceUntilIdle()
        assertEquals(1, launches())
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.AuthorizationRevoked, BuiltinShellFix.RePair), e.status.value)
        // GadgetConnectService warm cadence (>=30 s) + need() for 10 minutes: no relaunch.
        repeat(20) {
            advanceTimeBy(30_000)
            e.need()
            e.warm(null)
            runCurrent()
        }
        assertEquals(1, launches())
        // Explicit retry still works.
        e.retry()
        assertEquals(2, launches())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun terminalKeyUnreadableAndNotLocalAreNotRelaunchedByNeedOrWarm() = runTest {
        platform.pairedFlag = true
        platform.keyUnreadable = true
        val e = engine()
        e.retry()
        advanceUntilIdle()
        assertEquals(1, launches())
        repeat(20) {
            advanceTimeBy(30_000)
            e.need()
            e.warm(null)
            runCurrent()
        }
        assertEquals(1, launches())
        // Re-pairing still works (key readable again after pairing).
        platform.keyUnreadable = false
        e.startPairing("123456", 37000)
        assertEquals(true, platform.pairedFlag)
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun retryOnceTerminalFailureDoesNotRearmAutomaticLoop() = runTest {
        platform.pairedFlag = true
        platform.launchResults += AdbConnectionException.Reason.NOT_LOCAL
        val e = engine()
        e.retryOnce()
        advanceUntilIdle()
        assertEquals(1, launches())
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.NotLocal), e.status.value)
        repeat(20) {
            advanceTimeBy(30_000)
            e.need()
            e.warm(null)
            runCurrent()
        }
        assertEquals(1, launches())
        e.retry()
        assertEquals(2, launches())
        assertEquals(BuiltinShellStatus.Running, e.status.value)
    }

    @Test
    fun autoRetryPendingDuringBackoffAndCancelKeepsFailure() = runTest {
        platform.pairedFlag = true
        platform.launchResults += List(3) { AdbConnectionException.Reason.CONNECT_FAILED }
        val e = engine()
        e.start()
        advanceTimeBy(3_001)
        assertEquals(1, launches())
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.ConnectFailed), e.status.value)
        // Backoff wait: a retry is pending and cancellable from the Failed phase.
        assertEquals(true, e.autoRetryPending.value)
        e.cancelAutoConnect()
        assertEquals(false, e.autoRetryPending.value)
        assertEquals(BuiltinShellStatus.Failed(BuiltinShellFailure.ConnectFailed), e.status.value)
        advanceTimeBy(10 * 60_000L)
        assertEquals(1, launches())
    }

    @Test
    fun launchInFlightWhileWaitingForHandoff() = runTest {
        platform.pairedFlag = true
        platform.deliverOnLaunch = false
        val e = engine()
        val job = async { e.retry() }
        runCurrent()
        assertEquals(1, launches())
        assertEquals(true, e.launchInFlight)
        advanceTimeBy(10_001)
        job.await()
        assertEquals(false, e.launchInFlight)
    }

    @Test
    fun pairingCompletingDuringBankDoesNotRecordPairing() = runTest {
        val e = engine()
        platform.pairHook = { bank = true }
        e.startPairing("123456", 37000)
        advanceUntilIdle()
        assertEquals(false, platform.pairedFlag)
        assertEquals(0, launches())
    }

    @Test
    fun pauseForBankCancelsPairingInFlight() = runTest {
        val e = engine()
        platform.pairHook = {
            bank = true
            e.pauseForBank()
        }
        var cancelled = false
        val job = async { e.startPairing("123456", 37000) }
        try {
            job.await()
        } catch (ex: CancellationException) {
            cancelled = true
        }
        advanceUntilIdle()
        assertEquals(true, cancelled)
        assertEquals(false, platform.pairedFlag)
        assertEquals(0, launches())
    }
}
