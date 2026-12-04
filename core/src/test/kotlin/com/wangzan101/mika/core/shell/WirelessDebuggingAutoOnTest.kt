package com.wangzan101.mika.core.shell

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessDebuggingAutoOnTest {
    /** 假的系统开关:[revert] 为 true 时写了打开过一会儿又被系统拨回关着(不允许的 Wi-Fi)。 */
    private inner class FakeSwitch {
        var on: Boolean? = false
        var revert = false
        var refuse = false
        var throws = false
        var writes = 0
        private var readsSinceWrite = 0

        fun read(): Boolean? {
            // 原版收到设置变化后才拨回:写完先读到打开,随后读到关着
            if (revert && on == true && ++readsSinceWrite > 1) on = false
            return on
        }

        fun write(): Boolean {
            writes++
            if (throws) throw SecurityException("denied")
            if (refuse) return false
            on = true
            readsSinceWrite = 0
            return true
        }
    }

    private val switch = FakeSwitch()
    private var wants = true
    private var canWrite = true
    private var clock = 0L

    private fun TestScope.autoOn() = WirelessDebuggingAutoOn(
        wants = { wants }, canWrite = { canWrite }, read = switch::read, write = switch::write,
        now = { clock + testScheduler.currentTime },
    )

    @Test
    fun decideNeedsConsentPermissionAndWifi() {
        fun d(wants: Boolean = true, canWrite: Boolean = true, wifi: Boolean = true, blocked: AutoOnBlock? = null, writes: Int = 0, since: Long = Long.MAX_VALUE) =
            WirelessDebuggingAutoOn.decide(wants, canWrite, wifi, blocked, writes, since)

        assertEquals(AutoOnGate.Act, d())
        // 用户关掉了这一项:不管别的,一律不写
        assertEquals(AutoOnGate.Skip(AutoOnSkip.Declined), d(wants = false, blocked = AutoOnBlock.NotAllowedHere, wifi = false))
        assertEquals(AutoOnGate.Skip(AutoOnSkip.NoPermission), d(canWrite = false))
        assertEquals(AutoOnGate.Skip(AutoOnSkip.NoWifi), d(wifi = false))
        AutoOnBlock.entries.forEach { assertEquals(AutoOnGate.Skip(AutoOnSkip.Blocked), d(blocked = it)) }
        assertEquals(AutoOnGate.Skip(AutoOnSkip.Blocked), d(writes = WirelessDebuggingAutoOn.MAX_WRITES))
    }

    @Test
    fun writesAreSpacedOutWithBackoff() {
        assertEquals(
            listOf(0L, 10_000L, 20_000L, 40_000L),
            (0..3).map(WirelessDebuggingAutoOn::gapAfter),
        )
        assertEquals(WirelessDebuggingAutoOn.MAX_GAP_MS, WirelessDebuggingAutoOn.gapAfter(30))
        assertEquals(AutoOnGate.Wait(6_000), WirelessDebuggingAutoOn.decide(true, true, true, null, 1, 4_000))
        assertEquals(AutoOnGate.Act, WirelessDebuggingAutoOn.decide(true, true, true, null, 1, 10_000))
        // A tolerated flip-back holds the next write longer than the gap.
        assertEquals(AutoOnGate.Wait(20_000), WirelessDebuggingAutoOn.decide(true, true, true, null, 1, 0, holdMs = 20_000))
    }

    @Test
    fun turnsOnAndStaysOnOnAnAllowedNetwork() = runTest {
        val a = autoOn()
        assertEquals(AutoOnGate.Act, a.gate(wifi = true))
        assertTrue(a.turnOn())
        assertEquals(true, switch.on)
        assertNull(a.blocked.value)
        assertFalse(a.writing)
        // 紧接着又要写:按退避等
        assertTrue(a.gate(wifi = true) is AutoOnGate.Wait)
    }

    @Test
    fun revertedBySystemIsRetriedTwiceThenStopsUntilResetOrExpiry() = runTest {
        switch.revert = true
        val a = autoOn()
        // First flip-back: may be a boot race on a trusted Wi-Fi. Not blocked; written again in 20 s.
        assertFalse(a.turnOn())
        assertNull(a.blocked.value)
        assertEquals(false, switch.on)
        assertEquals(AutoOnGate.Wait(20_000), a.gate(wifi = true))
        clock += 20_000
        assertEquals(AutoOnGate.Act, a.gate(wifi = true))
        // Second: once more in 60 s.
        assertFalse(a.turnOn())
        assertNull(a.blocked.value)
        assertEquals(AutoOnGate.Wait(60_000), a.gate(wifi = true))
        clock += 60_000
        assertEquals(AutoOnGate.Act, a.gate(wifi = true))
        // Third: this Wi-Fi is not allowed. 停下后不再写(每写一次系统就弹一次框)……
        assertFalse(a.turnOn())
        assertEquals(AutoOnBlock.NotAllowedHere, a.blocked.value)
        clock += WirelessDebuggingAutoOn.NOT_ALLOWED_TTL_MS - 1
        assertEquals(AutoOnGate.Skip(AutoOnSkip.Blocked), a.gate(wifi = true))
        assertEquals(3, switch.writes)

        // ...until the block lapses: one more write, and a flip-back now blocks at once (one prompt per lapse).
        clock += 1
        assertEquals(AutoOnGate.Act, a.gate(wifi = true))
        assertNull(a.blocked.value)
        assertFalse(a.turnOn())
        assertEquals(AutoOnBlock.NotAllowedHere, a.blocked.value)
        assertEquals(4, switch.writes)

        // 换了 Wi-Fi、用户亲手打开或点了重试:从头算
        a.reset()
        assertNull(a.blocked.value)
        assertEquals(AutoOnGate.Act, a.gate(wifi = true))
    }

    @Test
    fun aFlipBackDuringABootRaceRecoversOnTheSameWifi() = runTest {
        switch.revert = true
        val a = autoOn()
        assertFalse(a.turnOn())
        // The system settled (Wi-Fi up, network trusted): the delayed re-try sticks.
        switch.revert = false
        clock += 20_000
        assertEquals(AutoOnGate.Act, a.gate(wifi = true))
        assertTrue(a.turnOn())
        assertEquals(true, switch.on)
        assertNull(a.blocked.value)
    }

    @Test
    fun toleratedFlipBacksDoNotCountTowardGivingUp() = runTest {
        // Reboot on the trusted Wi-Fi: write #1 holds, but the launch fails (adbd not ready) and the system closes the
        // switch late. The two backoff writes then flip back (boot race). That must not end in GaveUp.
        val a = autoOn()
        assertEquals(AutoOnGate.Act, a.gate(wifi = true))
        assertTrue(a.turnOn())
        switch.on = false
        clock += WirelessDebuggingAutoOn.gapAfter(1)
        switch.revert = true
        assertEquals(AutoOnGate.Act, a.gate(wifi = true))
        assertFalse(a.turnOn())
        assertEquals(AutoOnGate.Wait(20_000), a.gate(wifi = true))
        clock += 20_000
        assertEquals(AutoOnGate.Act, a.gate(wifi = true))
        assertFalse(a.turnOn())
        assertEquals(AutoOnGate.Wait(60_000), a.gate(wifi = true))
        assertNull(a.blocked.value)
        // The system settled: the delayed write sticks.
        switch.revert = false
        clock += 60_000
        assertEquals(AutoOnGate.Act, a.gate(wifi = true))
        assertTrue(a.turnOn())
        assertNull(a.blocked.value)
        assertEquals(4, switch.writes)
    }

    @Test
    fun notAllowedLeftCountsDownToTheLapse() = runTest {
        switch.revert = true
        val a = autoOn()
        assertNull(a.notAllowedLeftMs())
        repeat(3) {
            clock += 3_600_000
            assertFalse(a.turnOn())
        }
        assertEquals(AutoOnBlock.NotAllowedHere, a.blocked.value)
        assertEquals(WirelessDebuggingAutoOn.NOT_ALLOWED_TTL_MS, a.notAllowedLeftMs())
        clock += 60_000
        assertEquals(WirelessDebuggingAutoOn.NOT_ALLOWED_TTL_MS - 60_000, a.notAllowedLeftMs())
        a.reset()
        assertNull(a.notAllowedLeftMs())
    }

    @Test
    fun refusedWriteStops() = runTest {
        switch.refuse = true
        val a = autoOn()
        assertFalse(a.turnOn())
        assertEquals(AutoOnBlock.Refused, a.blocked.value)

        a.reset()
        switch.refuse = false
        switch.throws = true
        assertFalse(a.turnOn())
        assertEquals(AutoOnBlock.Refused, a.blocked.value)
        assertFalse(a.writing)
    }

    @Test
    fun givesUpAfterTooManyWritesWithoutTheHelper() = runTest {
        val a = autoOn()
        repeat(WirelessDebuggingAutoOn.MAX_WRITES) {
            clock += 3_600_000
            assertEquals(AutoOnGate.Act, a.gate(wifi = true))
            assertTrue(a.turnOn())
            // 系统(或别的原因)又把它关了,助手没起来
            switch.on = false
        }
        clock += 3_600_000
        assertEquals(AutoOnGate.Skip(AutoOnSkip.Blocked), a.gate(wifi = true))
        assertEquals(AutoOnBlock.GaveUp, a.blocked.value)
        // 助手起来了(引擎调 reset):重新计数
        a.reset()
        assertEquals(AutoOnGate.Act, a.gate(wifi = true))
    }

    @Test
    fun consentOffNeverWrites() = runTest {
        wants = false
        val a = autoOn()
        assertEquals(AutoOnGate.Skip(AutoOnSkip.Declined), a.gate(wifi = true))
        assertEquals(0, switch.writes)
    }
}
