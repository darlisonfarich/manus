package com.wangzan101.mika.cap.phone.shell.adb

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.DiscoveryRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import com.wangzan101.mika.core.adb.AdbEndpoint
import com.wangzan101.mika.core.adb.AdbHosts
import com.wangzan101.mika.core.adb.AdbServiceFinder
import com.wangzan101.mika.core.adb.AdbServiceTypes
import com.wangzan101.mika.core.adb.NioPortScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Finds this device's own adbd ports through system mDNS (NsdManager).
 *
 * Why this is a persistent watcher and not the old one-shot 3 s query:
 * on the POCO (HyperOS, Android 16) a single short discovery returned zero
 * candidates while wireless debugging was on and paired. The old code also
 * discarded resolved services whose host was not byte-equal to an enumerated
 * interface address, which throws away our own adbd whenever NSD resolves it
 * to an IPv6 address with a different scope id.
 *
 * Design:
 * - One watcher per service type, started on demand and kept alive while setup
 *   is waiting (plus a short idle tail), running discovery in cycles: each
 *   cycle stops and restarts discovery so a fresh mDNS query goes out instead
 *   of waiting on a stuck registration.
 * - A Wi-Fi [WifiManager.MulticastLock] is held for the watcher's lifetime
 *   (needs CHANGE_WIFI_MULTICAST_STATE); without it multicast replies can be
 *   filtered by the Wi-Fi driver, especially in background.
 * - Discovery is pinned to the Wi-Fi network when one exists
 *   ([DiscoveryRequest] on API 35+, the Network overload on API 33-34).
 * - Resolved services are tracked with [NsdManager.ServiceInfoCallback] and
 *   `hostAddresses` on API 34+ (all advertised addresses, updates included);
 *   older systems fall back to resolveService.
 * - A connect candidate is accepted only after the CNXN -> STLS probe answers
 *   on loopback or on one of its advertised addresses. The probe refuses
 *   non-own addresses before opening a socket, so another phone advertising
 *   the same service type on the LAN is never contacted and never accepted.
 *   The pairing service is not probed that way (its port expects a TLS
 *   ClientHello, not CNXN); there an advertised own address is required.
 * - Every NSD error code is logged; nothing fails silently any more.
 */
class NsdAdbServiceFinder(
    context: Context,
    /** Bank mode: discovery must not run at all while it is on. */
    private val bankMode: () -> Boolean = { false },
) : AdbServiceFinder {
    private val app = context.applicationContext
    private val nsd = app.getSystemService(NsdManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scanner = NioPortScanner()
    private val watchers = ConcurrentHashMap<String, Watcher>()
    private val multicastLock = MulticastLockRef()

    override suspend fun findPorts(serviceType: String, timeoutMs: Long): List<Int> =
        findEndpoints(serviceType, timeoutMs).map { it.port }.distinct()

    override suspend fun findEndpoints(serviceType: String, timeoutMs: Long): List<AdbEndpoint> {
        if (bankMode()) {
            Log.i(TAG, "bank mode on; not discovering $serviceType")
            return emptyList()
        }
        val watcher = watchers.computeIfAbsent(serviceType) { Watcher(it) }
        watcher.waiters.incrementAndGet()
        watcher.lastRequestAt = System.currentTimeMillis()
        watcher.ensureRunning()
        try {
            val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0)
            while (true) {
                if (bankMode()) return emptyList()
                val endpoints = watcher.validated.snapshotEndpoints(System.currentTimeMillis())
                val remaining = deadline - System.currentTimeMillis()
                if (endpoints.isNotEmpty()) {
                    // Give simultaneous records (stale + fresh) a moment to land,
                    // then hand over everything validated, newest first.
                    if (remaining > 0) delay(minOf(SETTLE_MS, remaining))
                    return watcher.validated.snapshotEndpoints(System.currentTimeMillis()).ifEmpty { endpoints }
                }
                if (remaining <= 0) {
                    Log.w(TAG, "no validated $serviceType candidate within ${timeoutMs}ms")
                    return emptyList()
                }
                delay(minOf(POLL_MS, remaining))
            }
        } finally {
            watcher.waiters.decrementAndGet()
            watcher.lastRequestAt = System.currentTimeMillis()
        }
    }

    private inner class Watcher(val serviceType: String) {
        val validated = ValidatedPorts(FRESH_MS)
        val waiters = AtomicInteger(0)
        @Volatile var lastRequestAt = 0L
        @Volatile private var job: Job? = null

        /** ServiceInfoCallbacks by service key (API 34+ only; stored as Any for old runtimes). */
        private val callbacks = ConcurrentHashMap<String, Any>()
        /** Candidate signatures currently being probed, and negative-cache expiry per signature. */
        private val probing = ConcurrentHashMap.newKeySet<String>()
        private val probeFailedUntil = ConcurrentHashMap<String, Long>()
        private val resolveAttemptAt = ConcurrentHashMap<String, Long>()
        /** Last resolved (port, addresses) per service, re-probed on later cycles. */
        private val lastCandidate = ConcurrentHashMap<String, Pair<Int, List<InetAddress>>>()

        @Synchronized
        fun ensureRunning() {
            if (job?.isActive == true) return
            job = scope.launch { run() }
        }

        private suspend fun run() {
            val startedAt = System.currentTimeMillis()
            multicastLock.acquire()
            Log.i(TAG, "watcher started for $serviceType (multicastLock=${multicastLock.held})")
            try {
                // Hard lifetime cap + bank-mode gate: a watcher must never
                // become a permanent background resident holding multicast.
                while (scope.isActive && !bankMode() &&
                    System.currentTimeMillis() - startedAt < MAX_LIFE_MS &&
                    (waiters.get() > 0 || System.currentTimeMillis() - lastRequestAt < IDLE_TAIL_MS)
                ) {
                    runCycle(startedAt)
                    delay(BETWEEN_CYCLES_MS)
                }
            } finally {
                unregisterCallbacks()
                multicastLock.release()
                Log.i(TAG, "watcher stopped for $serviceType")
                // A caller may have arrived while this job was finishing and
                // seen it as active; do not leave that caller with no watcher.
                synchronized(this) {
                    if (waiters.get() > 0 && !bankMode()) job = scope.launch { run() }
                }
            }
        }

        private suspend fun runCycle(startedAt: Long) {
            val listener = object : NsdManager.DiscoveryListener {
                override fun onServiceFound(info: NsdServiceInfo) {
                    Log.i(TAG, "found $serviceType service")
                    track(info)
                }
                override fun onServiceLost(info: NsdServiceInfo) {
                    Log.i(TAG, "lost $serviceType service")
                    validated.remove(keyOf(info))
                    unregisterCallback(keyOf(info))
                }
                override fun onDiscoveryStarted(type: String) {
                    Log.i(TAG, "discovery started for $type")
                }
                override fun onDiscoveryStopped(type: String) {
                    Log.i(TAG, "discovery stopped for $type")
                }
                override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
                    Log.w(TAG, "start discovery failed for $type error=$errorCode")
                }
                override fun onStopDiscoveryFailed(type: String, errorCode: Int) {
                    Log.w(TAG, "stop discovery failed for $type error=$errorCode")
                }
            }
            if (!startDiscovery(listener)) {
                delay(FAILED_CYCLE_BACKOFF_MS)
                return
            }
            try {
                // Sleep in slices so bank mode / lifetime cap stop discovery
                // promptly instead of at the end of a 12 s cycle.
                var left = NsdCandidatePolicy.cycleMs(CYCLE_MS)
                while (left > 0 && !bankMode() && System.currentTimeMillis() - startedAt < MAX_LIFE_MS) {
                    val slice = minOf(left, 500L)
                    delay(slice)
                    left -= slice
                }
            } finally {
                runCatching { nsd.stopServiceDiscovery(listener) }
                    .onFailure { Log.w(TAG, "stopServiceDiscovery threw for $serviceType", it) }
            }
        }

        @SuppressLint("NewApi")
        private fun startDiscovery(listener: NsdManager.DiscoveryListener): Boolean {
            val wifi = wifiNetwork()
            return runCatching {
                when {
                    Build.VERSION.SDK_INT >= 35 -> {
                        val request = DiscoveryRequest.Builder(serviceType).setNetwork(wifi).build()
                        nsd.discoverServices(request, app.mainExecutor, listener)
                    }
                    Build.VERSION.SDK_INT >= 33 ->
                        nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, wifi, app.mainExecutor, listener)
                    else ->
                        nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
                }
                Log.i(TAG, "discovery query sent for $serviceType wifiPinned=${wifi != null} sdk=${Build.VERSION.SDK_INT}")
                true
            }.getOrElse {
                Log.w(TAG, "discoverServices threw for $serviceType", it)
                false
            }
        }

        /** Track one discovered service until the watcher stops. */
        @SuppressLint("NewApi")
        private fun track(info: NsdServiceInfo) {
            val key = keyOf(info)
            if (Build.VERSION.SDK_INT < 34) {
                resolveLegacy(key, info)
                return
            }
            if (callbacks.containsKey(key)) {
                // Already tracked: re-probe the last resolved candidate so a
                // candidate rejected earlier (adbd not listening yet) or one
                // whose validation expired gets another chance this cycle.
                lastCandidate[key]?.let { (port, addresses) -> validateAsync(key, port, addresses) }
                return
            }
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                    validateAsync(key, serviceInfo)
                }
                override fun onServiceLost() {
                    Log.i(TAG, "tracked $serviceType service lost")
                    validated.remove(key)
                    unregisterCallback(key)
                }
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    Log.w(TAG, "serviceInfoCallback registration failed for $serviceType error=$errorCode; falling back to resolve")
                    callbacks.remove(key)
                    resolveLegacy(key, info)
                }
                override fun onServiceInfoCallbackUnregistered() {
                    Log.i(TAG, "serviceInfoCallback unregistered for $serviceType")
                }
            }
            if (callbacks.putIfAbsent(key, callback) != null) return
            runCatching { nsd.registerServiceInfoCallback(info, app.mainExecutor, callback) }
                .onFailure {
                    Log.w(TAG, "registerServiceInfoCallback threw for $serviceType; falling back to resolve", it)
                    callbacks.remove(key)
                    resolveLegacy(key, info)
                }
        }

        /** Remove and unregister one tracked callback; a lost service must not leak its registration. */
        @SuppressLint("NewApi")
        private fun unregisterCallback(key: String) {
            if (Build.VERSION.SDK_INT < 34) return
            val callback = callbacks.remove(key) ?: return
            runCatching {
                nsd.unregisterServiceInfoCallback(callback as NsdManager.ServiceInfoCallback)
            }.onFailure { Log.w(TAG, "unregisterServiceInfoCallback threw for $serviceType", it) }
            lastCandidate.remove(key)
        }

        @SuppressLint("NewApi")
        private fun unregisterCallbacks() {
            if (Build.VERSION.SDK_INT < 34) return
            for ((_, callback) in callbacks) {
                runCatching {
                    nsd.unregisterServiceInfoCallback(callback as NsdManager.ServiceInfoCallback)
                }.onFailure { Log.w(TAG, "unregisterServiceInfoCallback threw for $serviceType", it) }
            }
            callbacks.clear()
        }

        /** Pre-API-34 resolution, throttled per service so cycles do not spam resolve. */
        @SuppressLint("NewApi", "DEPRECATION")
        private fun resolveLegacy(key: String, info: NsdServiceInfo) {
            val now = System.currentTimeMillis()
            val last = resolveAttemptAt[key] ?: 0L
            if (now - last < RESOLVE_THROTTLE_MS) return
            resolveAttemptAt[key] = now
            val listener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "resolve failed for $serviceType error=$errorCode")
                }
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    validateAsync(key, serviceInfo)
                }
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    nsd.resolveService(info, app.mainExecutor, listener)
                } else {
                    nsd.resolveService(info, listener)
                }
            }.onFailure { Log.w(TAG, "resolveService threw for $serviceType", it) }
        }

        private fun validateAsync(key: String, info: NsdServiceInfo) {
            val port = info.port
            if (port !in 1..65535) {
                Log.w(TAG, "resolved $serviceType with invalid port $port")
                return
            }
            val addresses = addressesOf(info)
            lastCandidate[key] = port to addresses
            validateAsync(key, port, addresses)
        }

        private fun validateAsync(key: String, port: Int, addresses: List<InetAddress>) {
            val signature = "$key|$port|" + addresses.mapNotNull { it.hostAddress }.sorted().joinToString(",")
            val now = System.currentTimeMillis()
            if ((probeFailedUntil[signature] ?: 0L) > now) return
            if (!probing.add(signature)) return
            scope.launch {
                try {
                    val endpoint = validate(port, addresses)
                    if (endpoint != null) {
                        validated.put(key, endpoint, System.currentTimeMillis())
                        Log.i(TAG, "validated $serviceType candidate port=$port addresses=${addresses.size}")
                    } else {
                        probeFailedUntil[signature] = System.currentTimeMillis() + NEGATIVE_CACHE_MS
                        Log.w(TAG, "candidate rejected for $serviceType port=$port addresses=${addresses.size}")
                    }
                } finally {
                    probing.remove(signature)
                }
            }
        }

        /** The endpoint that proved itself, or null. The proven host travels to the connection. */
        private suspend fun validate(port: Int, addresses: List<InetAddress>): AdbEndpoint? {
            if (serviceType == AdbServiceTypes.PAIRING) {
                // Pairing port speaks TLS first; a CNXN probe would corrupt the
                // pairing window. Require an advertised address that is ours.
                val own = addresses.firstOrNull { it.hostAddress?.let(AdbHosts::ownAddress) != null }
                return own?.hostAddress?.let { AdbEndpoint(it, port) }
            }
            // Connect service: proof is CNXN -> STLS, not address equality.
            // speaksAdbTls refuses non-own addresses before connecting.
            val hosts = NsdCandidatePolicy.probeHosts(NsdCandidatePolicy.preferIpv4(addresses))
            val proven = coroutineScope {
                hosts.map { host ->
                    async(Dispatchers.IO) { host to scanner.speaksAdbTls(host, port, PROBE_TIMEOUT_MS) }
                }.awaitAll()
            }
            // Prefer a non-loopback proven host: loopback is tried anyway, the
            // Wi-Fi address is the one discovery actually proved.
            val host = proven.firstOrNull { it.second && it.first != NsdCandidatePolicy.LOOPBACK }?.first
                ?: proven.firstOrNull { it.second }?.first
            return host?.let { AdbEndpoint(it, port) }
        }

        @SuppressLint("NewApi", "DEPRECATION")
        private fun addressesOf(info: NsdServiceInfo): List<InetAddress> =
            if (Build.VERSION.SDK_INT >= 34) {
                info.hostAddresses.orEmpty()
            } else {
                listOfNotNull(info.host)
            }

        private fun keyOf(info: NsdServiceInfo): String =
            "${info.serviceName}|${info.serviceType}"
    }

    private fun wifiNetwork(): Network? = runCatching {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }.onFailure { Log.w(TAG, "wifiNetwork lookup failed", it) }.getOrNull()

    /**
     * One MulticastLock shared by the pairing and connect watchers, reference
     * counted here so one watcher stopping cannot drop multicast reception
     * while the other still needs it.
     */
    private inner class MulticastLockRef {
        private var lock: WifiManager.MulticastLock? = null
        private var refs = 0
        val held: Boolean get() = synchronized(this) { lock?.isHeld == true }

        @Synchronized
        fun acquire() {
            refs++
            if (lock != null) return
            lock = runCatching {
                val wifi = app.getSystemService(WifiManager::class.java)
                wifi.createMulticastLock(MULTICAST_TAG).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.onFailure { Log.w(TAG, "multicast lock acquire failed", it) }.getOrNull()
        }

        @Synchronized
        fun release() {
            if (--refs > 0) return
            refs = 0
            val held = lock
            lock = null
            if (held != null) {
                runCatching { if (held.isHeld) held.release() }
                    .onFailure { Log.w(TAG, "multicast lock release failed", it) }
            }
        }
    }

    private companion object {
        const val TAG = "MikaNsdAdb"
        const val MULTICAST_TAG = "mika-adb-mdns"
        /** How long a validated port may be handed out without re-probing. */
        const val FRESH_MS = 20_000L
        /** Watcher tail after the last request, so engine retries hit a warm cache. */
        const val IDLE_TAIL_MS = 30_000L
        /** Hard cap on one watcher run, however busy setup is. */
        const val MAX_LIFE_MS = 5 * 60_000L
        const val CYCLE_MS = 12_000L
        const val BETWEEN_CYCLES_MS = 600L
        const val FAILED_CYCLE_BACKOFF_MS = 1_500L
        const val SETTLE_MS = 400L
        const val POLL_MS = 100L
        const val PROBE_TIMEOUT_MS = 450
        const val NEGATIVE_CACHE_MS = 8_000L
        const val RESOLVE_THROTTLE_MS = 5_000L
    }
}
