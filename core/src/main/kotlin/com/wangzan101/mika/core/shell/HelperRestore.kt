package com.wangzan101.mika.core.shell

/**
 * Mika 交给内置助手的心愿:自己的进程被杀后要不要把它拉起来([revive]),拉起来之前要不要把 Mika 的无障碍服务写回系统列表([accessibility])。
 * 助手读不到 Mika 的设置,只认 Mika 最后一次经 Binder 交来的这一份(见 [RestoreWishSender])。
 */
data class RestoreWish(val revive: Boolean, val accessibility: Boolean, val link: Boolean = false) {
    /** 经 AIDL 传的整数。 */
    val flags: Int get() = (if (revive) REVIVE else 0) or (if (accessibility) ACCESSIBILITY else 0) or (if (link) LINK else 0)

    companion object {
        const val REVIVE = 1
        const val ACCESSIBILITY = 2
        /** Build 85: link ligado e pareado — sozinho já justifica ressuscitar o app. */
        const val LINK = 4

        /** 助手刚起来、Mika 还没交来心愿时:什么都不做。 */
        val NONE = RestoreWish(revive = false, accessibility = false)

        fun fromFlags(flags: Int) = RestoreWish(flags and REVIVE != 0, flags and ACCESSIBILITY != 0, flags and LINK != 0)

        /**
         * 异常死亡时恢复用户还在用的能力:胶囊一直显示、任务在跑、或无障碍服务已打开。
         * 最后一种也把服务授权恢复回来,不能只在常驻胶囊或有任务时才修。
         * 用户明确退出(包括清掉最近任务)后,[userExited] 让心愿为空,直到下次手动打开 Mika。
         * 无障碍服务只在用户没在 Mika 里关掉「替我打开无障碍」([accessibilityWanted])、
         * 而且此刻系统列表里确实有 Mika([accessibilityOn])时才写回:用户趁 Mika 活着在系统设置里关掉的,不替他打开。
         */
        fun of(
            capsuleAlways: Boolean,
            taskRunning: Boolean,
            accessibilityWanted: Boolean,
            accessibilityOn: Boolean,
            userExited: Boolean = false,
            linkWanted: Boolean = false,
        ): RestoreWish {
            if (userExited) return NONE
            val revive = capsuleAlways || taskRunning || accessibilityOn || linkWanted
            return RestoreWish(revive, revive && accessibilityWanted && accessibilityOn, linkWanted)
        }
    }
}

/**
 * Mika 一侧:把心愿交给手里的助手。换了助手(新的 Binder)或心愿变了才交;交失败不记,下次再交。
 * [send] 返回是否交到了。
 */
class RestoreWishSender<T : Any>(private val send: (T, RestoreWish) -> Boolean) {
    private var shell: T? = null
    private var sent: RestoreWish? = null

    @Synchronized
    fun update(current: T?, wish: RestoreWish) {
        if (current == null) {
            shell = null
            sent = null
            return
        }
        if (current === shell && wish == sent) return
        if (send(current, wish)) {
            shell = current
            sent = wish
        } else {
            shell = null
            sent = null
        }
    }
}

/** 助手在交接时告诉 Mika 的:上次把它拉起来的时间、最近窗口内拉了几次、上次因为拉得太勤而作罢的时间(墙上时钟毫秒,0 表示没有)。 */
data class HelperRestoreReport(val lastRestoredAtMs: Long, val recent: Int, val gaveUpAtMs: Long) {
    val empty: Boolean get() = lastRestoredAtMs == 0L && gaveUpAtMs == 0L
}

/**
 * 助手一侧:Mika 的进程没了、过了 [GRACE_MS] 还没回来时,决定要不要把它拉起来。
 * 只看 Mika 最后交来的 [RestoreWish] 和系统是否把包标成强停;[windowMs] 里最多拉 [maxAttempts] 次,拉起来又马上死掉就停手,等窗口过去。
 */
class HelperRestorePolicy(
    private val maxAttempts: Int = MAX_ATTEMPTS,
    private val windowMs: Long = WINDOW_MS,
) {
    enum class Decision {
        Restore,
        /** Mika 没要(用户明确退出了,或没有还在用、需要恢复的能力)。 */
        NotWanted,
        /** 用户在系统里强行停止了 Mika;这次死亡不能像异常死亡一样自动拉回。 */
        ForceStopped,
        /** 等的这一会儿里 Mika 自己回来了(或正在交接)。 */
        AppBack,
        /** 最近拉得太勤:Mika 一拉起来就又死,不再拉。 */
        BackedOff,
    }

    private val attempts = ArrayDeque<Long>()
    private var lastRestoredAt = 0L
    private var gaveUpAt = 0L

    @Synchronized
    fun decide(wish: RestoreWish, appBack: Boolean, now: Long, forceStopped: Boolean = false): Decision {
        if (appBack) return Decision.AppBack
        if (forceStopped) return Decision.ForceStopped
        if (!wish.revive) return Decision.NotWanted
        prune(now)
        if (attempts.size >= maxAttempts) {
            gaveUpAt = now
            return Decision.BackedOff
        }
        attempts.addLast(now)
        lastRestoredAt = now
        return Decision.Restore
    }

    /** Build 86: estado persistível (tentativas/janela) — helper reiniciado não zera o BackedOff. */
    data class Snapshot(val attempts: List<Long>, val lastRestoredAt: Long, val gaveUpAt: Long)

    @Synchronized fun snapshot(): Snapshot = Snapshot(attempts.toList(), lastRestoredAt, gaveUpAt)

    @Synchronized fun restore(s: Snapshot) {
        attempts.clear(); attempts.addAll(s.attempts); lastRestoredAt = s.lastRestoredAt; gaveUpAt = s.gaveUpAt
    }

    /** Rodada7-2: load tardio FUNDE attempts (memória+arquivo, multiset por timestamp:
     * duplicata legítima conta o maior nº de ocorrências) — adotar nunca apaga tentativa
     * já contada, cap 3/10min vale somando as duas fontes. */
    @Synchronized fun adoptMerged(s: Snapshot) {
        val mem = attempts.groupingBy { it }.eachCount()
        val file = s.attempts.groupingBy { it }.eachCount()
        attempts.clear()
        (mem.keys + file.keys).sorted().forEach { ts ->
            repeat(maxOf(mem[ts] ?: 0, file[ts] ?: 0)) { attempts.addLast(ts) }
        }
        lastRestoredAt = maxOf(lastRestoredAt, s.lastRestoredAt)
        gaveUpAt = maxOf(gaveUpAt, s.gaveUpAt)
    }

    /** Build 86: quando rechecar após BackedOff (fim da janela da tentativa mais velha); null = sem espera. */
    @Synchronized fun nextRecheckMs(now: Long): Long? {
        prune(now)
        if (attempts.size < maxAttempts) return null
        return (attempts.first() + windowMs - now).coerceAtLeast(1_000L)
    }

    @Synchronized
    fun report(now: Long): HelperRestoreReport {
        prune(now)
        return HelperRestoreReport(lastRestoredAt, attempts.size, gaveUpAt)
    }

    private fun prune(now: Long) {
        // 时钟倒退时也清掉:看不清就不算
        while (attempts.isNotEmpty() && (now - attempts.first() >= windowMs || now < attempts.first())) attempts.removeFirst()
    }

    enum class WishApplyOrder { LOAD_THEN_APPLY, APPLY }

    companion object {
        /** Wish persistido expira: velho demais não ressuscita app que ninguém pediu. */
        const val WISH_TTL_MS = 7 * 24 * 3600_000L
        /** Puro: wish vale só dentro do TTL e da MESMA instalação (uid+firstInstall baseline). */
        fun persistedWishValid(savedAtMs: Long, nowMs: Long, savedUid: Int, savedFirstInstallMs: Long,
                               currentUid: Int, currentFirstInstallMs: Long): Boolean {
            if (savedAtMs <= 0) return false
            // Relógio p/ trás não apaga wish p/ sempre: baseline confere, TTL só conta p/ frente.
            if (nowMs >= savedAtMs && nowMs - savedAtMs > WISH_TTL_MS) return false
            // Baseline 0/ilegível (formato novo) é inválido, não "qualquer instalação".
            if (savedUid == 0 || savedFirstInstallMs == 0L || currentFirstInstallMs == 0L) return false
            if (savedUid != currentUid) return false
            if (savedFirstInstallMs != currentFirstInstallMs) return false
            return true
        }
        /** Rodada 4: migração só do formato antigo EXATO (4 linhas parseáveis).
         * Truncado/corrompido (flags fora de 0..7, attempts não-numéricas/negativas,
         * timestamps inválidos, linhas a mais/menos) não migra — wish não ressuscita no chute. */
        fun legacyWishParseable(lines: List<String>): Boolean {
            if (lines.size != 4) return false
            val flags = lines[0].toIntOrNull() ?: return false
            if (flags !in 0..7) return false
            if (lines[1].isNotEmpty() && lines[1].split(",").any { (it.toLongOrNull() ?: -1L) < 0L }) return false
            if ((lines[2].toLongOrNull() ?: -1L) < 0L) return false
            if ((lines[3].toLongOrNull() ?: -1L) < 0L) return false
            return true
        }
        /** Formato novo exato: 7 linhas, todas parseáveis. */
        fun currentWishParseable(lines: List<String>): Boolean =
            lines.size == 7 && legacyWishParseable(lines.take(4)) &&
                (lines[4].toLongOrNull() ?: 0L) > 0L &&
                (lines[5].toIntOrNull() ?: 0) > 0 &&
                (lines[6].toLongOrNull() ?: 0L) > 0L
        /** savedAt: reafirmação explícita do app renova; persist de attempts não (TTL não desliza). */
        fun nextSavedAtMs(current: Long, nowMs: Long, explicitReaffirm: Boolean): Long =
            if (explicitReaffirm || current <= 0L) nowMs else current
        /** Baseline ilegível adiada bloqueia persist (não clobber do arquivo não lido). */
        fun persistAllowed(loadDeferred: Boolean): Boolean = !loadDeferred
        /** Rodada5-4: reafirmação com load adiado carrega ANTES de atribuir o wish novo
         * (adopt preserva attempts; next aplicado depois não é sobrescrito pelo velho). */
        fun wishApplyOrder(loadDeferred: Boolean): WishApplyOrder =
            if (loadDeferred) WishApplyOrder.LOAD_THEN_APPLY else WishApplyOrder.APPLY
        /** Rodada6-3: wish explícito pendente (incl. NONE) vence o do arquivo no load tardio;
         * attempts do arquivo são adotados à parte. Sem pendente, vale o carregado. */
        fun resolveWishAfterLoad(pendingExplicit: RestoreWish?, loaded: RestoreWish): RestoreWish =
            pendingExplicit ?: loaded
        /** Poll de morte/idle e maybeRestore retentam o load adiado; sem wish conhecido
         * (deferred e sem explícito) não decide ressurreição no chute. */
        fun retryDeferredLoad(loadDeferred: Boolean): Boolean = loadDeferred
        /** Rodada7-2: pending explícito NÃO fura o cap — com load adiado os attempts do
         * arquivo ainda não foram adotados; decidir agora contaria só a memória (0) e
         * ressuscitaria além de 3/10min. Só decide com attempts adotados (load resolvido). */
        fun mayDecideRestore(loadDeferred: Boolean, pendingExplicit: RestoreWish?): Boolean =
            !loadDeferred
        /** Exceção de load marca deferred; arquivo ausente limpa. */
        fun deferredAfterLoad(fileExists: Boolean, loadThrew: Boolean, baselineUnreadable: Boolean): Boolean =
            fileExists && (loadThrew || baselineUnreadable)
        /** Mika 死后先等这么久:系统或用户可能马上把它重新打开,那就不用助手动手。 */
        const val GRACE_MS = 8_000L
        const val MAX_ATTEMPTS = 3
        const val WINDOW_MS = 10 * 60_000L
    }
}

/** Build 88 opção C: revival invisível primeiro (broadcast protegido + INCLUDE_STOPPED),
 * provider depois; flash de activity SÓ após ciclos invisíveis falharem. */
object HelperRevivalPlan {
    enum class Route { INVISIBLE_BROADCAST, FLASH_LAST_RESORT }
    const val FLASH_AFTER_FAILED_CYCLES = 2
    fun route(failedInvisibleCycles: Int): Route =
        if (failedInvisibleCycles >= FLASH_AFTER_FAILED_CYCLES) Route.FLASH_LAST_RESORT else Route.INVISIBLE_BROADCAST
    const val ACTION = "com.wangzan101.mika.gadget.REVIVE_LINK"
}

/** 助手把 Mika 拉起来之前,写回无障碍服务的命令(安卓原版 settings 的写法)。 */
object RestoreCommands {
    const val ENABLE_ACCESSIBILITY = "settings put secure accessibility_enabled 1"

    /** 列表里没有 Mika 就追加(别的服务一个不动),有就只把总开关打开;[current] 是 `settings get` 读到的原样输出。 */
    fun accessibility(current: String?, component: String): List<String> =
        if (AccessibilityList.contains(current, component)) listOf(ENABLE_ACCESSIBILITY)
        else PermissionCommands.writeAccessibility(AccessibilityList.with(current, component))
}

/** Mika 启动时看到的无障碍服务问题:被从系统列表里拿掉了,或在列表里却一直没绑定。 */
enum class A11yLoss { Removed, Unbound }

/** 上一次在 Mika 启动时看到的无障碍服务问题和时间(墙上时钟毫秒)。 */
data class A11yLossRecord(val loss: A11yLoss, val atMs: Long)

object A11yStartCheck {
    /** 等服务连上的时长:进程刚起来时系统通常几秒内就会绑定。 */
    const val CONNECT_WAIT_MS = 5_000L

    /**
     * [initial] 是 Mika 刚起来时的样子,[connectedSoon] 是 [CONNECT_WAIT_MS] 内连上了没有;
     * [expected] 为 false(服务从没连上过,比如还没设置)时不算问题。
     */
    fun loss(initial: A11yObservation, connectedSoon: Boolean, expected: Boolean): A11yLoss? = when {
        !expected || initial.connected -> null
        !initial.enabled -> A11yLoss.Removed
        !connectedSoon -> A11yLoss.Unbound
        else -> null
    }
}
