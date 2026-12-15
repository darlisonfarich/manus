package com.wangzan101.mika.core.adb

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

class LocalPortScanTest {
    @Test
    fun parsesTheSystemPortRangeOrFallsBack() {
        assertEquals(32768..60999, LocalPortScan.parseRange("32768\t60999\n"))
        assertEquals(40000..40000, LocalPortScan.parseRange(" 40000 40000 "))
        val fallback = LocalPortScan.FALLBACK_RANGE
        assertEquals(30000..65535, fallback)
        for (bad in listOf(null, "", "abc", "32768", "1 2 3", "60999 32768", "80 9000", "32768 70000")) {
            assertEquals(bad, fallback, LocalPortScan.parseRange(bad))
        }
    }

    /** 每次扫描、核对都让假时钟往前走:用完预算就停,不扫下一个地址、不核对剩下的端口。 */
    private class SlowScanner(val clock: LongArray, val sweepMs: Long, val probeMs: Long, val open: List<Int>) : LocalPortScanner {
        val swept = mutableListOf<String>()
        val probed = mutableListOf<Int>()
        var range: IntRange? = null
        var skip: Set<Int> = emptySet()
        override suspend fun openPorts(host: String, ports: IntRange, skip: Set<Int>, budgetMs: Long): List<Int> {
            swept += host
            range = ports
            this.skip = skip
            clock[0] += minOf(sweepMs, budgetMs)
            return open.filter { it !in skip }
        }
        override fun speaksAdbTls(host: String, port: Int, timeoutMs: Int): Boolean {
            probed += port
            clock[0] += probeMs
            return false
        }
    }

    /** Orçamento é por host e Wi-Fi vai primeiro: um host lento não come o orçamento do outro. */
    @Test
    fun budgetIsPerHostAndWifiScansFirst() = runTest {
        val clock = longArrayOf(0)
        val scanner = SlowScanner(clock, sweepMs = 6_000, probeMs = 1_500, open = listOf(40001, 40002, 40003, 40004, 40005))
        val scan = LocalPortScan(scanner, { listOf("127.0.0.1", "192.0.2.10") }, budgetMs = 10_000, now = { clock[0] })
        val r = scan.scan(emptySet())
        // Wi-Fi primeiro, os dois varridos (paralelo, orçamento próprio)
        assertEquals("192.0.2.10", scanner.swept.first())
        assertEquals(setOf("127.0.0.1", "192.0.2.10"), scanner.swept.toSet())
        // cada host: 6s varredura + 3 probes de 1.5s estoura os 10s dele; o resto não é probado
        assertEquals(6, scanner.probed.size)
        assertEquals(10, r.open)
        assertEquals(0, r.adb)
        assertEquals(10, r.openEndpoints.size)
    }

    @Test
    fun bothHostsScannedWithinBudgetWhenNothingAnswers() = runTest {
        val clock = longArrayOf(0)
        val scanner = SlowScanner(clock, sweepMs = 2_000, probeMs = 10, open = listOf(40001))
        val r = LocalPortScan(scanner, { listOf("127.0.0.1", "192.0.2.10", "127.0.0.1") }, now = { clock[0] }).scan(emptySet())
        assertEquals(listOf("192.0.2.10", "127.0.0.1"), scanner.swept)
        assertEquals(2, r.open)
        assertEquals(0, r.adb)
    }

    @Test
    fun usesTheGivenRangeAndSkipsTriedAndOwnPorts() = runTest {
        val clock = longArrayOf(0)
        val scanner = SlowScanner(clock, sweepMs = 1, probeMs = 1, open = listOf(40001, 40002, 40003))
        val scan = LocalPortScan(scanner, { listOf("127.0.0.1") }, range = { 32768..60999 }, ownPorts = { setOf(40002) }, now = { clock[0] })
        scan.scan(setOf(AdbEndpoint("127.0.0.1", 40001)))
        assertEquals(32768..60999, scanner.range)
        assertEquals(setOf(40001, 40002), scanner.skip)
        assertEquals(listOf(40003), scanner.probed)
    }

    @Test
    fun ownListeningPortsAreTracked() {
        OwnListeningPorts.add(45678)
        assertTrue(45678 in OwnListeningPorts.snapshot())
        OwnListeningPorts.remove(45678)
        assertFalse(45678 in OwnListeningPorts.snapshot())
    }

    /** 真 socket:在一小段端口里扫出假 adbd 和一个不说 adb 的服务,只有 adbd 回 STLS。 */
    @Test
    fun nioScannerFindsOpenPortsAndOnlyAdbdAnswersStls() = runBlocking {
        FakeAdbd(emptyList()).use { adbd ->
            ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { other ->
                val scanner = NioPortScanner()
                val lo = minOf(adbd.port, other.localPort)
                val hi = maxOf(adbd.port, other.localPort)
                // 范围太大时只扫两个端口附近
                val ports = if (hi - lo > 2_000) listOf(lo..lo, hi..hi) else listOf(lo..hi)
                val open = ports.flatMap { scanner.openPorts("127.0.0.1", it, emptySet(), 5_000) }
                assertTrue(open.toString(), adbd.port in open && other.localPort in open)
                assertTrue(scanner.speaksAdbTls("127.0.0.1", adbd.port, 1_000))
                assertFalse(scanner.speaksAdbTls("127.0.0.1", other.localPort, 300))
                assertTrue(scanner.openPorts("127.0.0.1", adbd.port..adbd.port, setOf(adbd.port), 1_000).isEmpty())
            }
        }
    }

    @Test
    fun nioScannerRejectsNonLocalHostsInsteadOfResolvingOrConnecting() = runBlocking {
        val scanner = NioPortScanner()
        for (host in listOf("127.evil.com", "127.0.0.1.example.com", "192.0.2.1")) {
            assertTrue(host, scanner.openPorts(host, 40000..40001, emptySet(), 50).isEmpty())
            assertFalse(host, scanner.speaksAdbTls(host, 40000, 50))
        }
    }

    /** Probe lê até 3 mensagens: adbd que manda CNXN/AUTH antes do STLS ainda é reconhecido. */
    @Test
    fun probeReadsUpToThreeMessagesForStls() = runBlocking {
        ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { server ->
            val worker = kotlin.concurrent.thread(isDaemon = true) {
                runCatching {
                    server.accept().use { s ->
                        val input = java.io.DataInputStream(s.getInputStream())
                        AdbMessage.read(input, maxData = 4096)
                        val out = s.getOutputStream()
                        out.write(AdbMessage(AdbMessage.CNXN, AdbMessage.VERSION, AdbMessage.MAX_PAYLOAD, "device::\u0000".toByteArray()).encode())
                        out.write(AdbMessage(AdbMessage.AUTH, 1, 0, ByteArray(20)).encode())
                        out.write(AdbMessage(AdbMessage.STLS, AdbMessage.VERSION, 0).encode())
                        out.flush()
                        Thread.sleep(200)
                    }
                }
            }
            assertTrue(NioPortScanner().speaksAdbTls("127.0.0.1", server.localPort, 2_000))
            worker.join(2_000)
        }
    }
}
