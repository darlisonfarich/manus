package com.wangzan101.mika.core.shell

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 替用户打开无线调试停下来的原因;停下后要等换了 Wi-Fi、用户亲手打开过、点了重试或助手起来了才再写。 */
enum class AutoOnBlock {
    /** 写了打开,系统马上又拨回关着:这个 Wi-Fi 还没被允许无线调试(系统同时会问用户要不要允许)。 */
    NotAllowedHere,
    /** 系统不让写(写入抛异常或返回失败)。 */
    Refused,
    /** 连着替用户打开了 [WirelessDebuggingAutoOn.MAX_WRITES] 次,助手还是没起来。 */
    GaveUp,
}

/** What happened to a wireless-debugging switch this class opened, once the helper launch is over. */
enum class AutoOffOutcome {
    /** Not opened by Mika (already on, or launched another way): left untouched. */
    NotOurs,
    /** Policy keeps the switch on (the original "only open, never close" behaviour). */
    KeptOn,
    /** Earlier on this phone, closing the switch stopped the helper: left on. */
    KeptOnStopsHelper,
    /** USB debugging is off too: closing the switch would stop adbd and, with it, the helper adbd started. Left on. */
    KeptOnAdbWouldStop,
    /** Written back to off and the helper survived the watch window. */
    Restored,
    /** The system refused the write. */
    Refused,
    /** The helper stopped right after closing: learned, the next launch keeps the switch on. */
    HelperStopped,
}

/** 此刻要不要替用户打开无线调试。 */
sealed interface AutoOnGate {
    data object Act : AutoOnGate
    /** 离上一次写太近:等 [ms] 再来。 */
    data class Wait(val ms: Long) : AutoOnGate
    data class Skip(val reason: AutoOnSkip) : AutoOnGate
}

enum class AutoOnSkip {
    /** 用户在 Mika 里关掉了「自动打开无线调试」。 */
    Declined,
    /** Mika 没有修改系统设置的授权。 */
    NoPermission,
    /** 没连 Wi-Fi:系统不会在没有 Wi-Fi 时打开无线调试(写了也会被拨回)。 */
    NoWifi,
    /** 已经停下了,见 [AutoOnBlock]。 */
    Blocked,
}

/**
 * 内置助手要启动、无线调试却关着时,替用户把它打开(只开不关)。助手一旦起来就不再需要无线调试,
 * 但重新启动它(重启手机后、Mika 更新后、助手没了)要靠无线调试;而安卓原版在 Wi-Fi 断开时、重启后都会把它关掉。
 *
 * 只在用户没关掉「自动打开无线调试」、Mika 自己拿着修改系统设置的授权、连着 Wi-Fi 时写。
 * 要助手启动时助手当然不在,经已配对连接跑命令又要先有无线调试,所以只有 App 直接写这一条路;做不到就不动,界面照旧给手动打开的办法。
 *
 * 依赖的安卓原版行为(AdbDebuggingManager 对 `adb_wifi_enabled` 的处理):
 * - 设置被写成 1 后,系统检查当前 Wi-Fi:没连 Wi-Fi 就马上写回 0;
 *   这个网络(按 BSSID)不在「始终允许」名单里,也马上写回 0,同时弹框问用户「允许在此网络上使用无线调试吗」(可勾「始终允许」)。
 *   用户点了允许,系统自己再写回 1 并打开;拒绝就一直关着。
 * - 网络在名单里:保持 1,随后起无线调试服务(端口由连接那一步照常去找)。
 * 所以写完后看 [settleMs]:这段时间里读到关着就当这个 Wi-Fi 还没被允许,停下([AutoOnBlock.NotAllowedHere]),
 * 不再反复写(每写一次系统就弹一次框),直到换了 Wi-Fi、用户亲手打开、点了重试或助手起来了([reset])。
 * Exceptions: right after boot a trusted network can flip back too (race), so the first two flip-backs get a
 * delayed re-try ([FLIP_BACK_RETRY_MS]) before blocking, and the block lapses after [NOT_ALLOWED_TTL_MS].
 * 有的系统对这一项另有处理(写入被拒、写了不生效),一样停下,不钻各家的实现。
 * 写之间按 [gapAfter] 拉开间隔;连着写了 [MAX_WRITES] 次助手都没起来也停下。
 * (The tolerated flip-backs above are not counted in [MAX_WRITES]; see [flippedBack].)
 */
class WirelessDebuggingAutoOn(
    /** 用户要不要这一项(没在 Mika 里关掉「自动打开无线调试」)。 */
    private val wants: () -> Boolean,
    /** Mika 自己拿着修改系统设置的授权。 */
    private val canWrite: () -> Boolean,
    /** 系统的无线调试开关;读不到为 null。 */
    private val read: () -> Boolean?,
    /** 把无线调试开关写成打开;系统不让写时返回 false 或抛异常。 */
    private val write: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val settleMs: Long = SETTLE_MS,
    private val pollMs: Long = POLL_MS,
    /**
     * Put the switch back to off after a launch that this class opened it for (the user's debugging
     * setting is preserved; the helper keeps running without adbd). Off by default: plain installs keep
     * the original behaviour. Mika leaves it off, gadget or not: on HyperOS closing the switch makes adbd (and the
     * helper with it) restart on every USB function change.
     */
    private val restoreAfterLaunch: () -> Boolean = { false },
    /** Writes the switch to off; false or an exception when the system refuses. */
    private val writeOff: () -> Boolean = { false },
    /** Persisted: closing the switch stopped the helper on this phone before. */
    private val offStopsHelper: () -> Boolean = { false },
    private val learnOffStopsHelper: () -> Unit = {},
    private val offWatchMs: Long = OFF_WATCH_MS,
    /**
     * Closing the switch now would leave no debugging transport at all (USB debugging off), so adbd stops
     * and init kills every process it started, the helper included, setsid or not.
     */
    private val closingStopsAdb: () -> Boolean = { false },
) {
    private val _blocked = MutableStateFlow<AutoOnBlock?>(null)
    /** 停下来的原因;没停下为 null。给设置页和状态说一句。 */
    val blocked: StateFlow<AutoOnBlock?> = _blocked.asStateFlow()

    /** 正在写、等系统处理:这段时间里开关的变化由这里判断,别人不要跟着动。 */
    @Volatile var writing = false
        private set

    private var writes = 0
    private var lastWriteAt = 0L
    /** Flip-backs seen since the last [reset]; only the first [FLIP_BACK_RETRY_MS].size get a delayed re-try. */
    private var flipBacks = 0
    /** After a tolerated flip-back: no write before this time. */
    private var retryAt = 0L
    /** When [AutoOnBlock.NotAllowedHere] was set; the block lapses after [NOT_ALLOWED_TTL_MS]. */
    private var blockedAt = 0L
    /** The switch is on because [turnOn] opened it and nothing closed it since. */
    @Volatile private var openedByUs = false
    /** When [restoreAfterLaunch] last wrote off; a helper loss soon after is attributed to it. */
    @Volatile private var closedAt = 0L

    private val _lastOff = MutableStateFlow<AutoOffOutcome?>(null)
    /** Last outcome of [closeAfterLaunch], for diagnostics. */
    val lastOff: StateFlow<AutoOffOutcome?> = _lastOff.asStateFlow()

    @Synchronized
    fun gate(wifi: Boolean): AutoOnGate {
        val t = now()
        // A trusted network that flipped back in a boot race must not stay blocked for the whole Wi-Fi session.
        // The flip-back count is kept: on a network that is really not allowed, a lapsed block costs one write
        // (one system prompt) per [NOT_ALLOWED_TTL_MS], and only when something needs the helper.
        if (_blocked.value == AutoOnBlock.NotAllowedHere && t - blockedAt >= NOT_ALLOWED_TTL_MS) {
            writes = 0
            lastWriteAt = 0L
            retryAt = 0L
            _blocked.value = null
        }
        if (_blocked.value == null && writes >= MAX_WRITES) _blocked.value = AutoOnBlock.GaveUp
        return decide(wants(), canWrite(), wifi, _blocked.value, writes, t - lastWriteAt, retryAt - t)
    }

    /** 写打开并等系统处理完。开关保持打开返回 true;被拒或被拨回返回 false,并记下原因停下。 */
    suspend fun turnOn(): Boolean {
        synchronized(this) {
            writing = true
            writes++
            lastWriteAt = now()
        }
        try {
            val accepted = runCatching(write).getOrDefault(false)
            if (!accepted) return false.also { block(AutoOnBlock.Refused) }
            if (read() == false) return false.also { flippedBack() }
            var waited = 0L
            while (waited < settleMs) {
                delay(pollMs)
                waited += pollMs
                if (read() == false) return false.also { flippedBack() }
            }
            openedByUs = true
            return true
        } finally {
            writing = false
        }
    }

    /**
     * Called after a successful launch. If [turnOn] opened the switch and [restoreAfterLaunch] asks for it,
     * writes it back to off and watches [helperAlive] for [offWatchMs]: a helper that stops in that window
     * is remembered ([learnOffStopsHelper]) so later launches leave the switch on instead of looping.
     */
    suspend fun closeAfterLaunch(helperAlive: () -> Boolean): AutoOffOutcome {
        if (!openedByUs) return AutoOffOutcome.NotOurs
        openedByUs = false
        val outcome = when {
            !restoreAfterLaunch() -> AutoOffOutcome.KeptOn
            closingStopsAdb() -> AutoOffOutcome.KeptOnAdbWouldStop
            offStopsHelper() -> AutoOffOutcome.KeptOnStopsHelper
            else -> {
                writing = true
                try {
                    if (!runCatching(writeOff).getOrDefault(false)) AutoOffOutcome.Refused
                    else {
                        closedAt = now()
                        var waited = 0L
                        var alive = true
                        while (waited < offWatchMs && alive) {
                            delay(pollMs)
                            waited += pollMs
                            alive = helperAlive()
                        }
                        if (alive) AutoOffOutcome.Restored else AutoOffOutcome.HelperStopped.also { learnOffStopsHelper() }
                    }
                } finally {
                    writing = false
                }
            }
        }
        _lastOff.value = outcome
        return outcome
    }

    /**
     * The launch this class opened the switch for will not happen now (the watchdog stopped, or developer
     * options are off). The switch is left on: on HyperOS (POCO X8 Pro, measured) adbd is restarted on every
     * USB function change while wireless debugging is off, taking the helper with it, so closing it here would
     * only make the next launch on this Wi-Fi harder. The owner can still turn it off by hand.
     */
    fun abandonOpened(): AutoOffOutcome {
        if (!openedByUs) return AutoOffOutcome.NotOurs
        openedByUs = false
        return AutoOffOutcome.KeptOn.also { _lastOff.value = it }
    }

    /** Another path (the boot restore) opened the switch for a launch: close it like one of ours afterwards. */
    fun adoptOpened() {
        openedByUs = true
    }

    /** The helper went away. Right after closing the switch, blame the close (see [closeAfterLaunch]). */
    fun helperStopped() {
        val at = closedAt
        if (at == 0L || now() - at > OFF_BLAME_MS) return
        closedAt = 0L
        if (!offStopsHelper()) learnOffStopsHelper()
        _lastOff.value = AutoOffOutcome.HelperStopped
    }

    /** Time left before [AutoOnBlock.NotAllowedHere] lapses (see [gate]); null when that is not the block. */
    @Synchronized
    fun notAllowedLeftMs(): Long? =
        if (_blocked.value == AutoOnBlock.NotAllowedHere) (blockedAt + NOT_ALLOWED_TTL_MS - now()).coerceAtLeast(0L) else null

    /** 换了 Wi-Fi、用户亲手打开了无线调试或点了重试、助手起来了:从头算。 */
    @Synchronized
    fun reset() {
        writes = 0
        lastWriteAt = 0L
        flipBacks = 0
        retryAt = 0L
        blockedAt = 0L
        _blocked.value = null
    }

    private fun block(reason: AutoOnBlock) {
        _blocked.value = reason
    }

    /**
     * The system put the switch back to off right after the write. Right after boot that can be a race (Wi-Fi
     * or adbd not settled yet) on a network that is trusted: the first flips get a delayed re-try
     * ([FLIP_BACK_RETRY_MS]) before the network is taken as not allowed.
     */
    @Synchronized
    private fun flippedBack() {
        val retryIn = FLIP_BACK_RETRY_MS.getOrNull(flipBacks++)
        if (retryIn != null) {
            retryAt = now() + retryIn
            // A tolerated flip-back does not count toward [MAX_WRITES]: it is already bounded by [FLIP_BACK_RETRY_MS],
            // and counting it turned a boot race into a GaveUp that never lapses. Seen after a reboot on the trusted
            // Wi-Fi: write #1 held, the launch failed (adbd not ready), the system closed the switch late, writes #2
            // and #3 flipped back, and the third write hit MAX_WRITES, so the helper stayed down until the owner acted.
            writes--
        } else {
            blockedAt = now()
            block(AutoOnBlock.NotAllowedHere)
        }
    }

    companion object {
        /** 写完后看多久有没有被系统拨回去;原版是收到设置变化后马上处理,几百毫秒内就会拨回。 */
        const val SETTLE_MS = 3_000L
        const val POLL_MS = 250L
        const val MAX_WRITES = 3
        const val BASE_GAP_MS = 10_000L
        const val MAX_GAP_MS = 5 * 60_000L
        /** How long the helper is watched after the switch is closed again. */
        const val OFF_WATCH_MS = 5_000L
        /** A helper loss this soon after closing the switch is attributed to the close (kept short: later losses have other causes). */
        const val OFF_BLAME_MS = 15_000L
        /** Delays before the re-tries after the first and second flip-back; the next one blocks. */
        val FLIP_BACK_RETRY_MS = listOf(20_000L, 60_000L)
        /** How long [AutoOnBlock.NotAllowedHere] lasts before one more write is allowed on the same Wi-Fi. */
        const val NOT_ALLOWED_TTL_MS = 10 * 60_000L

        /** 写过 [writes] 次之后,下一次至少隔多久:第一次不等,之后 10 秒、20 秒……封顶 5 分钟。 */
        fun gapAfter(writes: Int): Long =
            if (writes <= 0) 0L else (BASE_GAP_MS shl (writes - 1).coerceAtMost(20)).coerceAtMost(MAX_GAP_MS)

        /** [holdMs]: time left before the re-try after a tolerated flip-back (0 or less when none). */
        fun decide(wants: Boolean, canWrite: Boolean, wifi: Boolean, blocked: AutoOnBlock?, writes: Int, sinceLastMs: Long, holdMs: Long = 0L): AutoOnGate {
            if (!wants) return AutoOnGate.Skip(AutoOnSkip.Declined)
            if (!canWrite) return AutoOnGate.Skip(AutoOnSkip.NoPermission)
            if (blocked != null || writes >= MAX_WRITES) return AutoOnGate.Skip(AutoOnSkip.Blocked)
            if (!wifi) return AutoOnGate.Skip(AutoOnSkip.NoWifi)
            val wait = maxOf(gapAfter(writes) - sinceLastMs, holdMs)
            return if (wait > 0) AutoOnGate.Wait(wait) else AutoOnGate.Act
        }
    }
}
