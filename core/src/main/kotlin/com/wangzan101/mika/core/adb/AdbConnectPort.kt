package com.wangzan101.mika.core.adb

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.IOException

/** 上次连上的无线调试端口(App 私有存储)。 */
interface PortCache {
    fun load(): Int?
    fun save(port: Int)
}

/**
 * 用户手填端口的保质期:填的端口只在当下那次无线调试会话里有效,开关一次就换。
 * 存超过 [MAX_AGE_MS]、或 Wi-Fi 地址换了(换了网络),就当没填——拿旧端口去试
 * 只会连错地方,还会挡住扫描兜底。
 */
object ManualPortPolicy {
    const val MAX_AGE_MS = 30 * 60_000L

    fun isValid(savedAtMs: Long, nowMs: Long, savedNetwork: String?, currentNetwork: String?): Boolean {
        if (savedAtMs <= 0) return false
        if (nowMs - savedAtMs !in 0..MAX_AGE_MS) return false
        val saved = savedNetwork?.trim().orEmpty()
        val current = currentNetwork?.trim().orEmpty()
        // 两边都读得到且不一样 = 换了网络,旧端口作废;读不到就不拿这个拦人。
        return saved.isEmpty() || current.isEmpty() || saved == current
    }
}

/**
 * 一次找连接端口各来源给出了几个候选(诊断信息用)。
 * [scanned] 为真时扫过本机:[scanOpen] 个端口开着,其中 [scanAdb] 个像 adbd;[manual] 是这次带着用户填的端口。
 * [tried] 是这次实际试过的每个 host:port(按顺序,去重),[scanOpenEndpoints] 是扫描时开着的每个 host:port,
 * [manualPort] 是用户填的端口本身——诊断要能说清试过哪里,不能只说 manual: no。
 */
data class ConnectCandidates(
    val property: Int,
    val mdns: Int,
    val cache: Int,
    val connected: Boolean,
    val scanned: Boolean = false,
    val scanOpen: Int = 0,
    val scanAdb: Int = 0,
    val manual: Boolean = false,
    val manualPort: Int? = null,
    val screen: Int = 0,
    val tried: List<AdbEndpoint> = emptyList(),
    val scanOpenEndpoints: List<AdbEndpoint> = emptyList(),
)

/**
 * 找本机无线调试的连接端口并连上。按顺序试,哪个连上就停:用户填的端口、屏上读到的端点、
 * 上次连上的端口、系统属性(读得到才用)、mDNS 查到的每一个端点、扫本机端口([scan],前面都不行时才扫)。
 *
 * 每个候选端口都在本机地址上试,但地址有上限:一个 Wi-Fi IPv4、一个 Wi-Fi IPv6、回环——
 * 地址越多,试错的时间越长,界面越像卡死。adbd 可能只绑其中一个,只试 127.0.0.1 时
 * 端口对了也连不上(手动填端口就是这样死的),所以非回环排前面、回环最后。
 * mDNS 给的是验证过的**端点**(host+端口),先试那个精确地址,再试该端口×各本机地址;
 * 只剩端口时,验证过的地址就丢了。
 * 没验证过的候选(手填、屏上、缓存、属性)连之前先用 [probe] 发 CNXN 看回不回 STLS:
 * 不像 adbd 就跳过,不把钥匙递给别的服务。mDNS 和扫描的候选已经探过,不重复探。
 * 一个候选连不上(包括 NOT_LOCAL:地址不是本机的)只跳过这一个,绝不中止整轮——
 * 一个坏地址不该杀掉后面所有好候选。
 * TLS 上被拒(UNAUTHORIZED、TLS_FAILED)不一定是钥匙不对:有的系统让另一个服务先接住同一端口的第一次 TLS 握手,
 * 对谁的证书都拒,紧接着再连才落到 adbd。所以同一 host:port 隔 [tlsRetryDelayMs] 再试一次,还不行就接着试其余候选;
 * 只有试遍都连不上、且有端口这样拒了我们,才报 UNAUTHORIZED(要重新配对)。
 * 手填/缓存的端口被拒不算「找到 adbd 了」:那多半是旧端口被别的服务占了,照样扫本机兜底。
 * 只有验证过的来源(mDNS、屏上、属性)被拒才跳过扫描。整轮有 [totalBudgetMs] 上限,
 * 到点就停并报最后一个错,不让界面无限转圈。
 */
class AdbConnectPort(
    private val property: () -> Int?,
    private val finder: AdbServiceFinder,
    private val cache: PortCache,
    private val mdnsTimeoutMs: Long = 3_000,
    /** 每次连接结束(连上或失败)报一次各来源的候选个数和实际试过的 host:port。 */
    private val report: (ConnectCandidates) -> Unit = {},
    private val scan: LocalPortScan? = null,
    /** 用户填的端口;没填为 null。每次连接都问,不消费:重试时还在,连上后由调用方清掉。 */
    private val manual: () -> Int? = { null },
    /** 开始、结束扫本机端口时各报一次(界面显示「正在本机查找…」)。 */
    private val scanning: (Boolean) -> Unit = {},
    private val localHost: String = LOCALHOST,
    private val tlsRetryDelayMs: Long = 300,
    /** 本机地址:Wi-Fi IPv4、Wi-Fi IPv6、回环。超出上限的地址不试。 */
    private val hosts: () -> List<String> = { listOf(localHost) },
    /** 无障碍从系统「无线调试」主页读到的 IP:端口(连接端点,带配对码的窗口不算);没读到为 null。 */
    private val screen: () -> AdbEndpoint? = { null },
    /** 没验证过的候选连之前先探:发 CNXN,回 STLS 才算 adbd。默认全放行(测试/旧调用方)。 */
    private val probe: (host: String, port: Int) -> Boolean = { _, _ -> true },
    /** 整轮连接的时间上限;到点停下报最后一个错。 */
    private val totalBudgetMs: Long = 30_000,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /**
     * 本机地址上限:一个 Wi-Fi IPv4、一个 Wi-Fi IPv6、回环,顺序即试的顺序。
     * 一个都没有时退回 [localHost]。
     */
    private fun orderedHosts(): List<String> {
        val all = runCatching { hosts() }.getOrDefault(emptyList())
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (all.isEmpty()) return listOf(localHost)
        val v4 = all.firstOrNull { !isLoopback(it) && ':' !in it }
        val v6 = all.firstOrNull { !isLoopback(it) && ':' in it }
        val loop = all.firstOrNull { isLoopback(it) } ?: localHost
        return listOfNotNull(v4, v6, loop).distinct()
    }

    private fun isLoopback(host: String): Boolean {
        val h = host.removePrefix("[").removeSuffix("]").substringBefore('%').lowercase()
        return h == "localhost" || h == "::1" || h.startsWith("127.")
    }

    /** 一个来源的候选:[confirmed] 为真表示已经探过是 adbd(mDNS/扫描),不用再探。 */
    private class Source(val confirmed: Boolean, val suppressScanOnReject: Boolean, val load: suspend () -> List<AdbEndpoint>)

    /** 用 [open] 依次试候选,返回第一个连上的结果;一个都连不上时抛有端口拒了我们的 UNAUTHORIZED,否则抛最后一个错。 */
    suspend fun <T> connect(open: (host: String, port: Int) -> T): T {
        val start = now()
        fun remainingMs(): Long = totalBudgetMs - (now() - start)
        val hostList = orderedHosts()
        val tried = LinkedHashSet<AdbEndpoint>()
        var last: AdbConnectionException? = null
        var rejected: AdbConnectionException? = null
        var rejectedSuppressesScan = false
        val manualPort = manual()?.takeIf { it in 1..65535 }
        var scanResult: ScanResult? = null
        fun expand(vararg ports: Int?): List<AdbEndpoint> =
            ports.filterNotNull().filter { it in 1..65535 }.distinct()
                .flatMap { port -> hostList.map { AdbEndpoint(it, port) } }
        // Manual port first: the user just read it on the Wireless debugging page; do not spend
        // seconds on mDNS/scan before trying the one endpoint they explicitly gave us.
        // It is tried on every local host, and failing it does not skip the scan.
        val screenEndpoint = runCatching { screen() }.getOrNull()?.takeIf { it.port in 1..65535 }
        val sources = listOf(
            Source(confirmed = false, suppressScanOnReject = false) { expand(manualPort) },
            Source(confirmed = false, suppressScanOnReject = true) {
                listOfNotNull(screenEndpoint) + expand(screenEndpoint?.port)
            },
            Source(confirmed = false, suppressScanOnReject = false) { expand(cache.load()) },
            Source(confirmed = false, suppressScanOnReject = true) { expand(property()) },
            Source(confirmed = true, suppressScanOnReject = true) {
                // mDNS 给验证过的端点:精确地址先试,再试该端口×各本机地址。
                // host 为空表示来源只知道端口(旧实现),只展开。
                finder.findEndpoints(AdbServiceTypes.CONNECT, minOf(mdnsTimeoutMs, remainingMs().coerceAtLeast(0)))
                    .flatMap { ep ->
                        if (ep.host.isBlank()) expand(ep.port)
                        else listOf(ep) + expand(ep.port)
                    }
            },
            Source(confirmed = true, suppressScanOnReject = true) {
                if (scan == null || (rejected != null && rejectedSuppressesScan) || remainingMs() <= 0) emptyList() else {
                    scanning(true)
                    try {
                        scan.scan(tried, remainingMs()).also { scanResult = it }.endpoints
                    } finally {
                        scanning(false)
                    }
                }
            },
        )
        val counts = IntArray(sources.size)
        var connected = false
        try {
            for ((i, source) in sources.withIndex()) {
                if (remainingMs() <= 0) break
                // 读不到的来源(属性被拦、mDNS 起不来)当作没有,不算失败
                val endpoints = try {
                    source.load()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
                // 诊断记的是来源给出的端口数,不是 host×port 展开后的个数
                counts[i] = endpoints.map { it.port }.distinct().size
                for (ep in endpoints) {
                    if (remainingMs() <= 0) break
                    if (ep.port !in 1..65535 || ep.host.isBlank() || ep in tried) continue
                    tried += ep
                    // 没验证过的候选先探:不像 adbd 就跳过,不把钥匙递给别的服务。
                    if (!source.confirmed && !runCatching { probe(ep.host, ep.port) }.getOrDefault(false)) continue
                    var retried = false
                    while (true) {
                        try {
                            return open(ep.host, ep.port).also { cache.save(ep.port); connected = true }
                        } catch (e: AdbConnectionException) {
                            // NOT_LOCAL 只跳过这一个候选:一个坏地址不杀整轮。
                            if (e.reason == AdbConnectionException.Reason.NOT_LOCAL) {
                                last = e
                                break
                            }
                            val tls = e.reason == AdbConnectionException.Reason.UNAUTHORIZED ||
                                e.reason == AdbConnectionException.Reason.TLS_FAILED
                            if (tls && !retried && remainingMs() > tlsRetryDelayMs) {
                                retried = true
                                delay(tlsRetryDelayMs)
                                continue
                            }
                            if (e.reason == AdbConnectionException.Reason.UNAUTHORIZED) {
                                rejected = e
                                if (source.suppressScanOnReject) rejectedSuppressesScan = true
                            }
                            last = e
                            break
                        } catch (e: IOException) {
                            // 握手里漏出的原始 IOException 也只跳过这一个候选。
                            last = AdbConnectionException(
                                AdbConnectionException.Reason.CONNECT_FAILED,
                                "cannot connect to ${ep.host}:${ep.port}", e,
                            )
                            break
                        }
                    }
                }
            }
            throw rejected ?: last ?: AdbConnectionException(AdbConnectionException.Reason.CONNECT_FAILED, "no wireless debugging port found")
        } finally {
            val s = scanResult
            report(
                ConnectCandidates(
                    property = counts[3], mdns = counts[4], cache = counts[2], screen = counts[1], connected = connected,
                    scanned = s != null, scanOpen = s?.open ?: 0, scanAdb = s?.adb ?: 0,
                    manual = manualPort != null, manualPort = manualPort,
                    tried = tried.toList(), scanOpenEndpoints = s?.openEndpoints ?: emptyList(),
                ),
            )
        }
    }

    companion object {
        const val LOCALHOST = "127.0.0.1"
    }
}
