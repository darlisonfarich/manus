package com.wangzan101.mika.cap.phone.shell

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.AttributionSource
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.wangzan101.mika.core.shell.HandoffNonces
import com.wangzan101.mika.core.shell.HelperHandoff
import com.wangzan101.mika.core.shell.HelperOrphanWait
import com.wangzan101.mika.core.shell.HelperRestorePolicy
import com.wangzan101.mika.core.shell.HelperRevivalPlan
import com.wangzan101.mika.core.shell.InstallState
import com.wangzan101.mika.core.shell.PermissionCommands
import com.wangzan101.mika.core.shell.RestoreCommands
import com.wangzan101.mika.core.shell.RestoreWish
import java.io.File
import java.lang.reflect.Proxy
import kotlin.system.exitProcess

/**
 * 内置助手进程的入口。Mika 经本机无线调试(adbd 的 exec: 服务)以 shell 身份启动它:
 * `CLASSPATH=<base.apk> app_process /system/bin --nice-name=<包名>:helper com.wangzan101.mika.shell.HelperMain <包名> <Mika 的 uid> <签名指纹>`,
 * 一次性口令从标准输入读一行(见 [HelperHandoff.command])。电脑经 USB 调试跑「用电脑启动」脚本时起的也是它,命令和参数相同
 * (见 [HelperHandoff.usbScript]);已 root 的手机上经 `su 2000 -c` 以 shell 身份起的也是它(见 [HelperHandoff.rootCommand])。
 *
 * 特权逻辑全在 [ShellService];这里只负责把它的 Binder 交给 Mika,并且在 Mika 进程结束后不退出:
 * 撤掉 Mika 留下的改动,等 Mika 再起来时重新交接。Mika 死后一会儿还没回来、而它交来的心愿([RestoreWish])要拉起来时,
 * 把它的无障碍服务写回系统列表,再经交接用的 provider 把它的进程拉起来(见 [HelperRestorePolicy])。
 */
object HelperProcess {
    private const val TAG = "MikaHelper"

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 3) {
            Log.e(TAG, "usage: HelperMain <package> <uid> <cert-sha256> (key on stdin)")
            exitProcess(2)
        }
        val packageName = args[0]
        val appUid = args[1].toIntOrNull() ?: exitProcess(2)
        val certPin = args[2]
        // Build 66: started by an orphaned helper for a reinstall of the package (see HelperOrphanWait)
        val adopting = args.getOrNull(3) == HelperHandoff.ADOPT_ARG
        // 读完就关:标准输入只用来递口令
        val launchKey = runCatching { System.`in`.bufferedReader().readLine()?.trim() }.getOrNull()
        runCatching { System.`in`.close() }
        if (launchKey.isNullOrEmpty()) {
            Log.e(TAG, "no key on stdin")
            exitProcess(2)
        }
        // ShellContext 自建 ActivityThread 时要有主线程 Looper
        Looper.prepareMainLooper()
        // The package names the helper's shell-only copies (release and '.dev' run side by side, each with its own helper)
        val service = ShellService(allowedUid = appUid, servedPackage = packageName)
        // 上次在静音中被杀、没来得及恢复的 App,先把声音还回去
        service.recoverMuted()
        val helper = Helper(service, packageName, appUid, certPin, adopting)
        helper.start(launchKey)
        Looper.loop()
    }

    private class Helper(
        private val service: ShellService,
        private val packageName: String,
        private val appUid: Int,
        private val certPin: String,
        /** Build 66: asks to be adopted ([HelperHandoff.KEY_ADOPT]) until the first accepted handoff. */
        private var adopting: Boolean,
    ) {
        private val context: Context = ShellContext.create()
        private val authority = HelperHandoff.authority(packageName)
        private val userId = appUid / PER_USER_RANGE
        /** 交接、Mika 死亡处理都排在这一条线程上,彼此不交错,也不堵主线程。 */
        private val worker = Handler(HandlerThread("helper-handoff").apply { start() }.looper)
        /**
         * The key this helper was started with (it came on stdin): it proves every handoff and never changes while this process
         * lives, so a lost answer or a restarted Mika never leaves the two disagreeing. It is never sent, only the proof is.
         */
        private var key: String? = null
        /** The session epoch last agreed with Mika; each (re)connection proposes the next one. */
        private var epoch = 0L
        /** Mika 进程交给我们的令牌;为 null 表示 Mika 现在不在。 */
        private var appToken: IBinder? = null
        private var retrying = false
        private var failedInvisibleCycles = 0
        /** A successor from the updated APK has been started; this process only waits to be stopped. */
        private var upgrading = false
        /** Mika 最后交来的心愿;助手刚起来时什么都不做。 */
        // Build 86: wish/attempts persistidos em arquivo do shell — helper morto não esquece.
        private val restoreFile = File("/data/local/tmp/mika-helper-restore-$packageName.txt")
        private var wish = RestoreWish.NONE
        private val restorePolicy = HelperRestorePolicy()

        private var backoffRecheckPending = false
        private var wishSavedAtMs = 0L
        private var restoreLoadDeferred = false
        /** Rodada6-3: wish explícito recebido com load adiado; reaplicado após load tardio
         * (attempts do arquivo preservados). NONE explícito também guarda: não ressuscita. */
        private var pendingExplicitWish: RestoreWish? = null
        /** savedAt só anda quando o wish MUDA (TTL não deslizante por persist de attempts). */
        private fun persistRestore(explicitReaffirm: Boolean = false) {
            if (!HelperRestorePolicy.persistAllowed(restoreLoadDeferred)) {
                Log.i(TAG, "persist blocked: deferred load unresolved (no clobber)"); return
            }
            runCatching {
                wishSavedAtMs = HelperRestorePolicy.nextSavedAtMs(
                    wishSavedAtMs, System.currentTimeMillis(), explicitReaffirm)
                val s = restorePolicy.snapshot()
                val inst = currentInstall() as? InstallState.Installed
                val tmp = File(restoreFile.path + ".tmp")
                tmp.writeText("${wish.flags}\n${s.attempts.joinToString(",")}\n${s.lastRestoredAt}\n${s.gaveUpAt}\n" +
                    "$wishSavedAtMs\n${inst?.uid ?: appUid}\n${inst?.firstInstallTime ?: baseline.firstInstallTime}\n")
                if (!tmp.renameTo(restoreFile)) { restoreFile.writeText(tmp.readText()); tmp.delete() }
            }.onFailure { Log.w(TAG, "cannot persist restore state", it) }
        }

        /** Aplica wish explícito pendente após load resolvido (arquivo descartado/ausente). */
        private fun applyPendingExplicitWish() {
            val pending = pendingExplicitWish ?: return
            pendingExplicitWish = null
            wish = pending
            persistRestore(explicitReaffirm = true)
        }

        private fun loadRestore() {
            runCatching {
                if (!restoreFile.exists()) { restoreLoadDeferred = false; applyPendingExplicitWish(); return }
                val lines = restoreFile.readLines()
                val inst = currentInstall() as? InstallState.Installed
                // Baseline atual ilegível (app fora/0): adia, não apaga nem aceita no chute.
                if (inst == null || inst.firstInstallTime == 0L) { restoreLoadDeferred = true; return }
                restoreLoadDeferred = false
                fun adopt(savedAt: Long) {
                    wish = HelperRestorePolicy.resolveWishAfterLoad(pendingExplicitWish,
                        RestoreWish.fromFlags(lines.getOrNull(0)?.toIntOrNull() ?: 0))
                    val explicit = pendingExplicitWish; pendingExplicitWish = null
                    wishSavedAtMs = if (explicit != null) System.currentTimeMillis() else savedAt
                    restorePolicy.adoptMerged(HelperRestorePolicy.Snapshot(
                        lines.getOrNull(1)?.split(",")?.mapNotNull { it.toLongOrNull() } ?: emptyList(),
                        lines.getOrNull(2)?.toLongOrNull() ?: 0L,
                        lines.getOrNull(3)?.toLongOrNull() ?: 0L,
                    ))
                    Log.i(TAG, "restore state loaded: wish=$wish attempts=${restorePolicy.snapshot().attempts.size}")
                }
                if (lines.size == 4) {
                    // Upgrade: só formato antigo EXATO e parseável migra 1x.
                    if (!HelperRestorePolicy.legacyWishParseable(lines)) {
                        Log.i(TAG, "legacy restore wish corrupt/truncated: not migrating")
                        restoreFile.delete(); wishSavedAtMs = 0L; applyPendingExplicitWish(); return
                    }
                    adopt(System.currentTimeMillis()); persistRestore(); return
                }
                if (!HelperRestorePolicy.currentWishParseable(lines)) {
                    Log.i(TAG, "restore wish corrupt: discarded, not migrated")
                    restoreFile.delete(); wishSavedAtMs = 0L; applyPendingExplicitWish(); return
                }
                val savedAt = lines.getOrNull(4)?.toLongOrNull() ?: 0L
                val savedUid = lines.getOrNull(5)?.toIntOrNull() ?: 0
                val savedFirst = lines.getOrNull(6)?.toLongOrNull() ?: 0L
                val valid = HelperRestorePolicy.persistedWishValid(savedAt, System.currentTimeMillis(),
                    savedUid, savedFirst, inst.uid, inst.firstInstallTime)
                if (!valid) {
                    Log.i(TAG, "persisted restore wish discarded (expired or other install)")
                    restoreFile.delete(); wishSavedAtMs = 0L; applyPendingExplicitWish()
                    return
                }
                adopt(savedAt)
                // Load tardio resolveu: wish explícito já reaplicado em adopt; persiste com attempts.
                persistRestore()
            }.onFailure {
                // Rodada5-4: exceção não finge load ok — deferred + log, persist bloqueado.
                restoreLoadDeferred = HelperRestorePolicy.deferredAfterLoad(
                    restoreFile.exists(), loadThrew = true, baselineUnreadable = false)
                Log.w(TAG, "restore load failed: deferred=$restoreLoadDeferred", it)
            }
        }
        /** 每次 Mika 死去加一:等的这一会儿里 Mika 回来又死了,前一次的等待作废。 */
        private var deaths = 0
        /** The install this helper was started for (read at start); a reinstall changes its uid or first-install time. */
        private var baseline = InstallState.Installed(appUid, 0L)
        /** Build 66: [SystemClock.elapsedRealtime] when the orphan wait began; 0 when not waiting. */
        private var orphanSince = 0L
        /** Counts orphan waits: a poll chain left from a wait that already ended never runs beside the next one. */
        private var orphanWaits = 0

        init {
            loadRestore()
            service.onRestoreWish = { flags ->
                worker.post {
                    val next = RestoreWish.fromFlags(flags)
                    // Rodada5-4: load ANTES de atribuir — adopt (wish velho+attempts) não
                    // sobrescreve a reafirmação; attempts do arquivo são preservados.
                    if (HelperRestorePolicy.wishApplyOrder(restoreLoadDeferred) ==
                        HelperRestorePolicy.WishApplyOrder.LOAD_THEN_APPLY) loadRestore()
                    if (next != wish) Log.i(TAG, "restore wish: $next")
                    wish = next
                    // Load ainda adiado: guarda explícito p/ reaplicar no load tardio
                    // (persist bloqueado agora; NONE incluso — arquivo velho não ressuscita).
                    pendingExplicitWish = if (restoreLoadDeferred) next else null
                    // Reafirmação explícita do app (sender só manda em mudança/binder novo) renova savedAt.
                    persistRestore(explicitReaffirm = true)
                }
            }
        }

        fun start(launchKey: String) = worker.post {
            key = launchKey
            (currentInstall() as? InstallState.Installed)?.let { if (it.uid == appUid) baseline = it }
            if (restoreLoadDeferred) loadRestore()
            when (deliver()) {
                Outcome.Accepted -> {
                    // Mika 收下了这一个:之前起的(或残留的)助手实例都该走了
                    killOtherInstances()
                    watchUid()
                    worker.postDelayed(::idleCheck, HelperOrphanWait.IDLE_CHECK_MS)
                }
                Outcome.Stale -> upgrade(launchKey)
                Outcome.Orphaned -> {
                    // The uid listener too: the reinstall's process start is the fastest sign it is back.
                    watchUid()
                    worker.postDelayed(::idleCheck, HelperOrphanWait.IDLE_CHECK_MS)
                    waitForReinstall()
                }
                Outcome.Rejected -> exitProcess(0)
                Outcome.Failed -> exitProcess(1)
            }
        }

        /**
         * [Stale]: Mika was updated and refused this helper only because it runs the previous APK.
         * [Orphaned]: the package is gone or was reinstalled (Build 66, see [waitForReinstall]).
         */
        private enum class Outcome { Accepted, Stale, Orphaned, Rejected, Failed }

        /**
         * Build 66: the package was uninstalled (or already reinstalled). Before, the helper exited and the reinstall had to
         * start a new one over adbd with a new adb key, which made Android ask "Allow USB debugging?". The helper lives in
         * the shell uid, not in the app, so it stays and polls the PackageManager for the same package (see
         * [HelperOrphanWait.delayMs]: every second at first, with no limit: the owner's rule is that only a reboot ends it).
         * What Mika left changed (screens, mute, clipboard) is released at once, as before.
         */
        private fun waitForReinstall() {
            if (upgrading || orphanSince != 0L) return
            orphanSince = SystemClock.elapsedRealtime()
            val wait = ++orphanWaits
            appToken = null
            retrying = false
            runCatching { service.releaseAll() }.onFailure { Log.w(TAG, "cleanup failed", it) }
            Log.i(TAG, "$packageName is gone; waiting for it to be installed again")
            // First look right away: the idle check or a uid event may have found the reinstall already there, and its
            // own adbd launch (new key, "Allow USB debugging?") comes about 3 s after its process starts.
            worker.post { pollReinstall(wait) }
        }

        private fun pollReinstall(wait: Int) {
            if (upgrading || orphanSince == 0L || wait != orphanWaits) return
            if (endWait(currentInstall())) return
            worker.postDelayed({ pollReinstall(wait) }, HelperOrphanWait.delayMs(SystemClock.elapsedRealtime() - orphanSince))
        }

        /** During the orphan wait: true when [now] ends it (the reinstall is being adopted, or the same install is back). */
        private fun endWait(now: InstallState): Boolean {
            if (HelperOrphanWait.reinstalled(baseline, now)) {
                val uid = (now as InstallState.Installed).uid
                // Same certificate pin, checked against the NEW uid (a reinstall can get another one). Otherwise this
                // helper never goes to that app: release and exit, as before.
                if (!signedAsPinned(uid)) {
                    Log.e(TAG, "$packageName came back with another signing certificate; exiting")
                    runCatching { service.releaseAll() }
                    exitProcess(0)
                }
                adoptReinstall(uid)
                return true
            }
            if (now is InstallState.Installed) {
                // The very install this helper was started for (a misread made it look gone): back to the normal wait.
                orphanSince = 0L
                maybeRestore()
                return true
            }
            return false
        }

        /**
         * Build 66 fix: one look at the install while no app is connected, from [idleCheck] or a uid event. Before, only a
         * death notice or a handoff looked, so an uninstall of an app that was already dead (force-stopped, swiped away with
         * nothing to restore, backed off) or one the PackageManager finished after the death notice went unseen, and the
         * reinstall (new uid) was never adopted. During the wait it adopts at once instead of at the next poll.
         */
        private fun checkInstall() {
            if (upgrading || appToken != null) return
            val now = currentInstall()
            if (orphanSince != 0L) endWait(now)
            else if (HelperOrphanWait.orphaned(baseline, now)) waitForReinstall()
        }

        /** Every [HelperOrphanWait.IDLE_CHECK_MS] for the life of the helper; it only reads the install when idle. */
        private fun idleCheck() {
            if (upgrading) return
            if (orphanSince == 0L) checkInstall()
            // Build 85: app ausente com desejo de ressurreição (inclui link ligado) — tenta
            // restaurar também no idle, não só no aviso de morte. A política limita tentativas.
            if (orphanSince == 0L && appToken == null &&
                (wish.revive || HelperRestorePolicy.retryDeferredLoad(restoreLoadDeferred))) maybeRestore()
            worker.postDelayed(::idleCheck, HelperOrphanWait.IDLE_CHECK_MS)
        }

        /**
         * Build 66: like [upgrade], a successor from the APK the PackageManager reports, with the key on stdin, but with the
         * NEW app uid and [HelperHandoff.ADOPT_ARG]: the reinstall never knew the key, so it may adopt the successor only
         * if it never held one (see [com.wangzan101.mika.core.shell.HelperAdoption]). The successor stops this process once
         * accepted; it exits on its own otherwise.
         */
        private fun adoptReinstall(newUid: Int) {
            if (upgrading) return
            upgrading = true
            val n = key
            val current = currentApk()
            if (n == null || current == null || !File(current).isFile) {
                Log.w(TAG, "cannot start a helper for the reinstalled $packageName; exiting")
                exitProcess(0)
            }
            try {
                val p = ProcessBuilder("/system/bin/sh", "-c", HelperHandoff.command(current, packageName, newUid, certPin, adopt = true))
                    .redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
                // The key goes through stdin, never the command line (see HelperHandoff.command).
                p.outputStream.use { it.write(HelperHandoff.stdinLine(n)) }
                p.waitFor()
                Log.i(TAG, "started a helper for the reinstalled $packageName (uid $newUid)")
            } catch (t: Throwable) {
                Log.w(TAG, "starting a helper for the reinstall failed", t)
                exitProcess(1)
            }
            worker.postDelayed({ exitProcess(0) }, UPGRADE_WAIT_MS)
        }

        /** What the PackageManager says about [packageName] now; NameNotFound is [InstallState.Gone], other failures unknown. */
        private fun currentInstall(): InstallState = try {
            val info = packageInfo(0)
            info.applicationInfo?.uid?.let { InstallState.Installed(it, info.firstInstallTime) } ?: InstallState.Unknown
        } catch (t: Throwable) {
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            if (cause is PackageManager.NameNotFoundException) InstallState.Gone else InstallState.Unknown
        }

        /**
         * Self-upgrade after an app update. This process already holds the shell UID, so it starts its
         * successor from the APK the PackageManager reports now, with the same arguments and the handoff
         * key (a StaleApk rejection happens before the proof is looked at, so a start key is still unused).
         * No adbd, root or debugging setting is involved. The successor passes the same checks as any
         * helper (shell UID, current APK, proof of the key, certificate pin) and stops this process once accepted.
         */
        private fun upgrade(n: String?) {
            // One successor per update: later uid-importance callbacks must not start another one.
            if (upgrading) return
            upgrading = true
            val running = System.getProperty("java.class.path")
            val current = currentApk()
            if (n == null || current == null || current == running || !File(current).isFile || !signedAsPinned()) {
                Log.w(TAG, "stale helper cannot upgrade itself; exiting")
                exitProcess(0)
            }
            try {
                val p = ProcessBuilder("/system/bin/sh", "-c", HelperHandoff.command(current, packageName, appUid, certPin))
                    .redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
                // The key goes through stdin, never the command line (see HelperHandoff.command).
                p.outputStream.use { it.write(HelperHandoff.stdinLine(n)) }
                p.waitFor()
                Log.i(TAG, "started a helper from the updated APK")
            } catch (t: Throwable) {
                Log.w(TAG, "self-upgrade failed", t)
                exitProcess(1)
            }
            // The successor normally stops us right after its handoff; never linger as a stale copy.
            worker.postDelayed({ exitProcess(0) }, UPGRADE_WAIT_MS)
        }

        /** The installed APK path of [packageName] for this user; null when it cannot be read. */
        @SuppressLint("DiscouragedPrivateApi")
        private fun currentApk(): String? = runCatching { packageInfo(0).applicationInfo?.sourceDir }.getOrElse { t ->
            Log.w(TAG, "cannot read the installed APK of $packageName", t)
            null
        }

        @SuppressLint("DiscouragedPrivateApi")
        private fun packageInfo(flags: Int): PackageInfo {
            val pm = context.packageManager
            return if (userId == 0) pm.getPackageInfo(packageName, flags)
            else pm.javaClass.getMethod("getPackageInfoAsUser", String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(pm, packageName, flags, userId) as PackageInfo
        }

        /** 经 ActivityManager 拿 Mika 的 provider(同 `content call` 的做法),把 Binder 和自报的 uid/pid 交过去。 */
        @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
        private fun deliver(): Outcome {
            val k = key ?: return Outcome.Rejected
            // Build 66: uninstalled, or reinstalled as a new install: wait for it / start a successor for it (see waitForReinstall)
            if (HelperOrphanWait.orphaned(baseline, currentInstall())) return Outcome.Orphaned
            // 包名和 uid 可能被重装的别的 App 占用:签名对不上就不交 Binder,撤掉改动退出
            if (!signedAsPinned()) {
                Log.e(TAG, "$packageName is missing or not signed with the pinned certificate; exiting")
                runCatching { service.releaseAll() }
                exitProcess(0)
            }
            val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!!
            val token = Binder()
            val holder = try {
                am.javaClass.getMethod(
                    "getContentProviderExternal", String::class.java, Int::class.javaPrimitiveType,
                    IBinder::class.java, String::class.java,
                ).invoke(am, authority, userId, token, TAG)
            } catch (t: Throwable) {
                Log.w(TAG, "getContentProviderExternal failed", t)
                return Outcome.Failed
            } ?: return Outcome.Failed
            try {
                // 同名 authority 只可能属于一个包;还是核对一下,不把 Binder 交给 Mika 以外的 App
                val info = holder.javaClass.getField("info").get(holder) as? ProviderInfo
                if (info == null || info.packageName != packageName || info.applicationInfo?.uid != appUid) {
                    Log.e(TAG, "provider $authority does not belong to $packageName/$appUid")
                    return Outcome.Rejected
                }
                val provider = holder.javaClass.getField("provider").get(holder)!!
                val call = provider.javaClass.methods.first {
                    it.name == "call" && it.parameterTypes.size == 5 && it.parameterTypes[0] == AttributionSource::class.java
                }
                val caller = AttributionSource.Builder(Process.myUid()).setPackageName(ShellContext.SHELL_PACKAGE).build()
                // Each (re)connection proposes the next epoch; Mika agrees, or names the minimum (renegotiate, once).
                var proposed = epoch + 1
                var renegotiated = false
                val result: Bundle? = run {
                    var answer: Bundle? = null
                    while (true) {
                        val extras = Bundle().apply {
                            putString(HelperHandoff.KEY_PROOF, HandoffNonces.proof(k, proposed, Process.myUid(), Process.myPid()))
                            putLong(HelperHandoff.KEY_EPOCH, proposed)
                            putBinder(HelperHandoff.KEY_BINDER, service)
                            putInt(HelperHandoff.KEY_UID, Process.myUid())
                            putInt(HelperHandoff.KEY_PID, Process.myPid())
                            putString(HelperHandoff.KEY_APK, System.getProperty("java.class.path"))
                            if (adopting) putBoolean(HelperHandoff.KEY_ADOPT, true)
                            restorePolicy.report(System.currentTimeMillis()).takeUnless { it.empty }?.let { r ->
                                putLong(HelperHandoff.KEY_RESTORED_AT, r.lastRestoredAtMs)
                                putInt(HelperHandoff.KEY_RESTORES, r.recent)
                                putLong(HelperHandoff.KEY_GAVE_UP_AT, r.gaveUpAtMs)
                            }
                        }
                        answer = call.invoke(provider, caller, authority, HelperHandoff.METHOD_ATTACH, null, extras) as Bundle?
                        val behind = answer
                        if (behind?.getBoolean(HelperHandoff.KEY_RENEGOTIATE) == true && !renegotiated) {
                            renegotiated = true
                            proposed = maxOf(proposed, behind.getLong(HelperHandoff.KEY_AGREED_EPOCH))
                            continue
                        }
                        break
                    }
                    answer
                }
                if (result?.getBoolean(HelperHandoff.KEY_ACCEPTED) != true) {
                    val reason = result?.getString(HelperHandoff.KEY_REASON)
                    Log.w(TAG, "handoff rejected: $reason")
                    return if (reason == HelperHandoff.Reject.StaleApk.name) Outcome.Stale else Outcome.Rejected
                }
                val appBinder = result.getBinder(HelperHandoff.KEY_TOKEN) ?: return Outcome.Rejected
                epoch = result.getLong(HelperHandoff.KEY_AGREED_EPOCH, proposed)
                if (adopting) {
                    // Adopted (Build 66): the reinstall minted the session key this helper proves with from now on.
                    result.getString(HelperHandoff.KEY_SESSION_KEY)?.takeIf { it.isNotEmpty() }?.let { key = it }
                    adopting = false
                }
                appToken = appBinder
                try {
                    appBinder.linkToDeath({ worker.post { onAppDied(appBinder) } }, 0)
                } catch (t: Throwable) {
                    worker.post { onAppDied(appBinder) }
                }
                Log.i(TAG, "handed off to $packageName")
                return Outcome.Accepted
            } catch (t: Throwable) {
                Log.w(TAG, "handoff failed", t)
                return Outcome.Failed
            } finally {
                runCatching {
                    am.javaClass.getMethod(
                        "removeContentProviderExternalAsUser", String::class.java, IBinder::class.java, Int::class.javaPrimitiveType,
                    ).invoke(am, authority, token, userId)
                }
            }
        }

        /** Mika 进程没了:它建的屏、静音、剪贴板改动跟着撤掉(和服务结束时一样),助手本身留着。 */
        private fun onAppDied(token: IBinder) {
            if (appToken !== token) return
            appToken = null
            runCatching { service.releaseAll() }.onFailure { Log.w(TAG, "cleanup failed", it) }
            // Build 66: uninstalled (or already reinstalled) no longer ends the helper: it waits for the reinstall.
            if (HelperOrphanWait.orphaned(baseline, currentInstall())) {
                waitForReinstall()
                return
            }
            Log.i(TAG, "$packageName died; waiting for it to come back")
            val death = ++deaths
            worker.postDelayed({ if (death == deaths) maybeRestore() }, HelperRestorePolicy.GRACE_MS)
        }

        /**
         * Mika 死了一会儿还没回来:按它最后交来的心愿决定拉不拉。拉的话先写回无障碍服务(被强行停止时系统会把它拿掉),
         * 再重新交接:拿 Mika 的 provider 时系统会把它的进程起来(provider 不受后台启动限制,也不显示界面),
         * Application 照常创建,胶囊和别的服务跟着起来。shell 能拿任意 App 的 provider(`content` 命令用的同一条路)。
         */
        private fun maybeRestore() {
            if (upgrading || orphanSince != 0L) return
            // Poll de morte/idle retenta load adiado antes de decidir.
            if (HelperRestorePolicy.retryDeferredLoad(restoreLoadDeferred)) loadRestore()
            if (!HelperRestorePolicy.mayDecideRestore(restoreLoadDeferred, pendingExplicitWish)) {
                Log.i(TAG, "restore deferred: attempts not adopted yet (pending=${pendingExplicitWish != null}), retrying on next poll"); return
            }
            val now = System.currentTimeMillis()
            val decision = restorePolicy.decide(wish, appBack = appToken != null || retrying, now, forceStopped = forceStopped())
            // BackedOff não repersiste (não renova TTL nem regrava à toa).
            if (decision != HelperRestorePolicy.Decision.BackedOff) persistRestore()
            when (decision) {
                HelperRestorePolicy.Decision.Restore -> Unit
                HelperRestorePolicy.Decision.AppBack -> return
                HelperRestorePolicy.Decision.BackedOff -> {
                    if (!backoffRecheckPending) {
                        backoffRecheckPending = true
                        val delay = restorePolicy.nextRecheckMs(now) ?: HelperRestorePolicy.WINDOW_MS
                        Log.i(TAG, "restore backed off; rechecking in ${delay / 1000} s")
                        worker.postDelayed({ backoffRecheckPending = false; maybeRestore() }, delay)
                    }
                    return
                }
                else -> {
                    Log.i(TAG, "not restoring $packageName: $decision")
                    return
                }
            }
            Log.i(TAG, "restoring $packageName (${restorePolicy.report(now).recent} in the last window)")
            if (wish.accessibility) restoreAccessibility()
            // Build 88 opção C: invisível primeiro; flash só último recurso.
            when (HelperRevivalPlan.route(failedInvisibleCycles)) {
                HelperRevivalPlan.Route.INVISIBLE_BROADCAST -> reviveInvisible()
                HelperRevivalPlan.Route.FLASH_LAST_RESORT -> reviveFlash()
            }
            retrying = true
            redeliver(0)
        }

        /** Broadcast explícito protegido (receiver exige INTERACT_ACROSS_USERS_FULL, shell tem)
         * + FLAG_INCLUDE_STOPPED_PACKAGES: acorda sem flash. Falha só loga; provider segue. */
        private fun reviveInvisible() {
            runCatching {
                context.sendBroadcast(Intent(HelperRevivalPlan.ACTION).setPackage(packageName)
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES))
                Log.i(TAG, "revival broadcast sent (invisible, cycle=$failedInvisibleCycles)")
            }.onFailure { Log.w(TAG, "revival broadcast failed", it) }
        }
        /** Último recurso: activity principal (flash visível) — só após ciclos invisíveis falharem. */
        private fun reviveFlash() {
            Log.w(TAG, "revival flash last resort after $failedInvisibleCycles invisible cycles")
            runCatching {
                val r = service.runCommand("am start --include-stopped-packages -n $packageName/com.wangzan101.mika.ui.MainActivity")
                Log.i(TAG, "revival flash exit=${r.getInt("exitCode", -1)}")
            }.onFailure { Log.w(TAG, "revival flash failed", it) }
            failedInvisibleCycles = 0 // próximo episódio recomeça invisível
        }

        /** 强行停止会由系统记下 stopped 标记;读取失败时不猜,维持原有的异常恢复路径。 */
        private fun forceStopped(): Boolean = runCatching {
            val info = context.packageManager.getApplicationInfo(packageName, 0)
            info.flags and android.content.pm.ApplicationInfo.FLAG_STOPPED != 0
        }.getOrElse { t ->
            Log.w(TAG, "cannot read stopped state of $packageName", t)
            false
        }

        /** 把 Mika 的无障碍服务追加回系统列表、打开总开关;别的服务不动。失败只记日志,照样去拉 Mika(它起来后自己还会修)。 */
        private fun restoreAccessibility() {
            val me = PermissionCommands.accessibilityService(packageName)
            val current = service.runCommand(PermissionCommands.READ_ACCESSIBILITY).getString("output")
            for (cmd in RestoreCommands.accessibility(current, me)) {
                val r = service.runCommand(cmd)
                if (r.getInt("exitCode", -1) != 0) {
                    Log.w(TAG, "restore accessibility: '$cmd' failed: ${r.getString("output")?.trim()}")
                    return
                }
            }
            Log.i(TAG, "accessibility service of $packageName written back")
        }

        /**
         * 盯着 Mika 的 uid:进程重新起来时(从不存在变成任一状态)系统会报一次,这时把 Binder 再交过去。
         * 用的是 ActivityManager 的 uid 重要性监听(要 PACKAGE_USAGE_STATS,shell 有),回调在 binder 线程。
         * 注册不上时由 Mika 那边兜底:等不到交接就经 adbd 另起一个助手,新的收下后会结束这个。
         */
        @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
        private fun watchUid() {
            runCatching {
                // 用 shell 包名的上下文建 ActivityManager:注册时系统按调用方包名核对权限
                val manager = ActivityManager::class.java.getDeclaredConstructor(Context::class.java, Handler::class.java)
                    .apply { isAccessible = true }.newInstance(context, worker)
                val listenerClass = Class.forName("android.app.ActivityManager\$OnUidImportanceListener")
                val listener = Proxy.newProxyInstance(HelperProcess::class.java.classLoader, arrayOf(listenerClass)) { proxy, method, a ->
                    when (method.name) {
                        "onUidImportance" -> { onUidImportance(a[0] as Int, a[1] as Int); null }
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === a?.getOrNull(0)
                        "toString" -> "MikaHelperUidListener"
                        else -> null
                    }
                }
                ActivityManager::class.java.getMethod("addOnUidImportanceListener", listenerClass, Int::class.javaPrimitiveType)
                    .invoke(manager, listener, ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED)
            }.onFailure { Log.w(TAG, "cannot watch $packageName; relying on the app to restart the helper", it) }
        }

        private fun onUidImportance(uid: Int, importance: Int) {
            if (importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE) return
            when {
                uid == appUid -> worker.post {
                    // In the orphan wait this is a reinstall that kept the uid: adopt now, not at the next poll.
                    if (orphanSince != 0L) checkInstall()
                    else if (appToken == null && !retrying && !upgrading) redeliver(0)
                }
                // Build 66 fix: the reinstall usually gets a NEW uid, which this listener used to ignore; when no app is
                // connected, its process start is worth one PackageManager read (it may have been uninstalled while dead).
                HelperOrphanWait.mayBeReinstall(uid, appUid) -> worker.post { checkInstall() }
            }
        }

        /** 重新交接;provider 暂时不可用时隔一会儿再试几次,还不行就等下一次 Mika 起来。 */
        private fun redeliver(attempt: Int) {
            if (appToken != null) return
            when (deliver()) {
                Outcome.Accepted -> { retrying = false; failedInvisibleCycles = 0 }
                // Mika 更新过:从新的 APK 起一个接班的助手
                Outcome.Stale -> upgrade(key)
                Outcome.Orphaned -> waitForReinstall()
                // Mika 不认这个助手了(重装过、解除了配对、或者已经换了新的):退出
                Outcome.Rejected -> exitProcess(0)
                Outcome.Failed -> {
                    retrying = attempt + 1 < RETRY_DELAYS_MS.size
                    if (retrying) worker.postDelayed({ redeliver(attempt + 1) }, RETRY_DELAYS_MS[attempt + 1])
                    else failedInvisibleCycles++ // ciclo invisível+provider falhou inteiro
                }
            }
        }

        /**
         * 现在装着的 [packageName] 仍是这个 uid、签名证书指纹与启动时 Mika 给的一致。看不清一律当不一致。
         * [uid]: the uid expected; a reinstall (Build 66) checks the new one.
         */
        @SuppressLint("DiscouragedPrivateApi")
        private fun signedAsPinned(uid: Int = appUid): Boolean = runCatching {
            val info = packageInfo(PackageManager.GET_SIGNING_CERTIFICATES)
            val signers = info.signingInfo?.apkContentsSigners?.map { it.toByteArray() }
            info.applicationInfo?.uid == uid && HelperHandoff.certPin(signers) == certPin
        }.getOrElse { t ->
            Log.w(TAG, "cannot read signing info of $packageName", t)
            false
        }

        /** 只认进程名完全相同的同 uid 进程:别的 app_process 不能误伤。 */
        private fun killOtherInstances() {
            val me = Process.myPid()
            val name = HelperHandoff.processName(packageName)
            File("/proc").listFiles()?.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                if (pid == me) return@forEach
                val cmdline = runCatching { File(dir, "cmdline").readBytes() }.getOrNull() ?: return@forEach
                val argv0 = String(cmdline.takeWhile { it != 0.toByte() }.toByteArray())
                if (argv0 == name) {
                    Log.i(TAG, "stopping older helper $pid")
                    Process.killProcess(pid)
                }
            }
        }

        companion object {
            private const val PER_USER_RANGE = 100_000
            private val RETRY_DELAYS_MS = longArrayOf(0, 1_000, 3_000, 10_000)
            /** How long a stale helper waits for its successor's handoff before exiting on its own. */
            private const val UPGRADE_WAIT_MS = 30_000L
        }
    }
}
