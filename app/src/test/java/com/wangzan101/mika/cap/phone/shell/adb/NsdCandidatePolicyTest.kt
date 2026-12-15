package com.wangzan101.mika.cap.phone.shell.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class NsdCandidatePolicyTest {
    private fun addr(text: String): InetAddress =
        InetAddress.getByAddress(text.split('.').map { it.toInt().toByte() }.toByteArray())

    private fun addr6(bytes: ByteArray): InetAddress = InetAddress.getByAddress(bytes)

    @Test
    fun probeHostsPutsLoopbackFirstThenIpv4ThenIpv6() {
        val v6 = addr6(ByteArray(16).also { it[0] = 0xfe.toByte(); it[1] = 0x80.toByte(); it[15] = 1 })
        val hosts = NsdCandidatePolicy.probeHosts(listOf(v6, addr("192.168.1.20")))
        assertEquals("127.0.0.1", hosts.first())
        assertEquals("192.168.1.20", hosts[1])
        assertTrue(hosts[2].contains(':'))
    }

    @Test
    fun probeHostsDeduplicatesAndAlwaysIncludesLoopback() {
        assertEquals(listOf("127.0.0.1"), NsdCandidatePolicy.probeHosts(emptyList()))
        assertEquals(
            listOf("127.0.0.1", "10.0.0.5"),
            NsdCandidatePolicy.probeHosts(listOf(addr("127.0.0.1"), addr("10.0.0.5"), addr("10.0.0.5"))),
        )
    }

    @Test
    fun preferIpv4OrdersIpv4First() {
        val v6 = addr6(ByteArray(16).also { it[15] = 1 })
        val ordered = NsdCandidatePolicy.preferIpv4(listOf(v6, addr("192.168.0.2")))
        assertEquals("192.168.0.2", ordered.first().hostAddress)
    }

    @Test
    fun freshnessWindow() {
        assertTrue(NsdCandidatePolicy.isFresh(1_000, 5_000, 20_000))
        assertFalse(NsdCandidatePolicy.isFresh(1_000, 21_000, 20_000))
        assertFalse(NsdCandidatePolicy.isFresh(0, 5_000, 20_000))
        assertFalse(NsdCandidatePolicy.isFresh(9_000, 5_000, 20_000))
    }

    @Test
    fun cycleLengthIsClamped() {
        assertEquals(1_500L, NsdCandidatePolicy.cycleMs(100))
        assertEquals(3_000L, NsdCandidatePolicy.cycleMs(3_000))
        assertEquals(12_000L, NsdCandidatePolicy.cycleMs(600_000))
    }

    @Test
    fun validatedPortsExpireAndNewestFirst() {
        val ports = ValidatedPorts(freshMs = 20_000)
        ports.put("a", 40001, nowMs = 1_000)
        ports.put("b", 40002, nowMs = 5_000)
        ports.put("c", 40002, nowMs = 6_000)
        assertEquals(listOf(40002, 40001), ports.snapshot(nowMs = 10_000))
        // a expired, b/c still fresh
        assertEquals(listOf(40002), ports.snapshot(nowMs = 25_000))
        // everything expired
        assertEquals(emptyList<Int>(), ports.snapshot(nowMs = 30_000))
    }

    @Test
    fun validatedPortsRemoveAndRejectInvalid() {
        val ports = ValidatedPorts(freshMs = 20_000)
        ports.put("a", 0, nowMs = 1_000)
        ports.put("b", 70_000, nowMs = 1_000)
        ports.put("c", 40003, nowMs = 1_000)
        assertEquals(listOf(40003), ports.snapshot(nowMs = 2_000))
        ports.remove("c")
        assertEquals(emptyList<Int>(), ports.snapshot(nowMs = 2_000))
    }
}
