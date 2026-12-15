package com.wangzan101.mika.cap.phone.shell.adb

import java.net.Inet4Address
import java.net.InetAddress
import com.wangzan101.mika.core.adb.AdbEndpoint

/**
 * Pure policy for NSD candidates, kept Android-free so it is unit-testable on the JVM.
 *
 * A resolved mDNS record is only a hint. For the connect service the proof is the
 * CNXN -> STLS probe (see NioPortScanner.speaksAdbTls, which itself refuses any
 * address that is not this device's own). Address equality against the interface
 * list is NOT used as the gate any more: NSD commonly resolves our own adbd to an
 * IPv6 address whose scope id differs from the enumerated interface address, and
 * the old strict `it == host` check silently discarded exactly those results.
 */
internal object NsdCandidatePolicy {
    const val LOOPBACK = "127.0.0.1"

    /**
     * Hosts worth probing for [port], best first: loopback (where the caller will
     * connect), then IPv4, then IPv6. Duplicates removed; order stable.
     * Foreign addresses stay in the list on purpose: the probe's own-address
     * check rejects them before any socket is opened, so nothing is ever sent
     * to another device on the LAN.
     */
    fun probeHosts(addresses: List<InetAddress>): List<String> {
        val literals = addresses.mapNotNull { it.hostAddress?.takeIf(String::isNotBlank) }
        val ordered = literals.sortedWith(
            compareBy(
                { host: String -> if (host == LOOPBACK || host == "::1") 0 else 1 },
                { host: String -> if (':' in host) 1 else 0 },
            ),
        )
        return (listOf(LOOPBACK) + ordered).distinct()
    }

    /** IPv4 before IPv6 when both are advertised for the same service. */
    fun preferIpv4(addresses: List<InetAddress>): List<InetAddress> =
        addresses.sortedBy { if (it is Inet4Address) 0 else 1 }

    fun isFresh(validatedAtMs: Long, nowMs: Long, freshMs: Long): Boolean =
        validatedAtMs > 0 && nowMs - validatedAtMs in 0 until freshMs

    /**
     * Discovery cycle length inside one watcher: long enough for NSD to answer,
     * short enough that a stuck/empty cycle is retried with a fresh query while
     * setup is still waiting. Never longer than the caller's remaining budget
     * when that budget is the smaller one.
     */
    fun cycleMs(remainingMs: Long, cycleCapMs: Long = DEFAULT_CYCLE_MS): Long =
        remainingMs.coerceIn(MIN_CYCLE_MS, cycleCapMs)

    const val DEFAULT_CYCLE_MS = 12_000L
    const val MIN_CYCLE_MS = 1_500L
}

/**
 * Validated endpoints for one service type, newest validation first.
 * The host that actually answered the probe travels with the port: handing
 * out only the port throws away the one address proven to work.
 * Thread-safe; entries expire so a stale endpoint from a previous
 * wireless-debugging session is not handed out forever.
 */
internal class ValidatedPorts(private val freshMs: Long) {
    private val byKey = HashMap<String, Pair<AdbEndpoint, Long>>()

    @Synchronized
    fun put(key: String, endpoint: AdbEndpoint, nowMs: Long) {
        if (endpoint.port in 1..65535 && endpoint.host.isNotBlank()) byKey[key] = endpoint to nowMs
    }

    @Synchronized
    fun put(key: String, port: Int, nowMs: Long) = put(key, AdbEndpoint(LOOPBACK_HOST, port), nowMs)

    @Synchronized
    fun remove(key: String) {
        byKey.remove(key)
    }

    /** Fresh endpoints, most recently validated first, duplicates removed. */
    @Synchronized
    fun snapshotEndpoints(nowMs: Long): List<AdbEndpoint> {
        byKey.entries.removeAll { !NsdCandidatePolicy.isFresh(it.value.second, nowMs, freshMs) }
        return byKey.values.sortedByDescending { it.second }.map { it.first }.distinct()
    }

    /** Fresh ports, most recently validated first, duplicates removed. */
    fun snapshot(nowMs: Long): List<Int> = snapshotEndpoints(nowMs).map { it.port }.distinct()

    @Synchronized
    fun clear() = byKey.clear()

    private companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
    }
}
