package com.wangzan101.mika.core.shell

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.security.SecureRandom

/**
 * 助手进程把 Binder 交给 Mika 时双方共用的约定:provider 的方法名和 Bundle 键、助手的进程名、启动命令,
 * 以及 Mika 一侧收下之前要过的检查。
 */
object HelperHandoff {
    const val SHELL_UID = 2000
    const val METHOD_ATTACH = "attach"
    const val HELPER_CLASS = "com.wangzan101.mika.shell.HelperMain"

    // 助手 → Mika
    /** 对 (epoch, uid, pid) 的 HMAC 证明,见 [HandoffNonces.proof];密钥本身不过线。 */
    const val KEY_PROOF = "proof"
    /** 助手这一次提议的会话纪元。 */
    const val KEY_EPOCH = "epoch"
    const val KEY_BINDER = "binder"
    const val KEY_UID = "uid"
    const val KEY_PID = "pid"
    const val KEY_APK = "apk"
    /** 助手把 Mika 拉起来的记录(见 [HelperRestoreReport]);没拉过时不带。 */
    const val KEY_RESTORED_AT = "restoredAt"
    const val KEY_RESTORES = "restores"
    const val KEY_GAVE_UP_AT = "restoreGaveUpAt"
    /**
     * Build 66: this helper was started by an orphaned helper for a reinstall of the same package (same certificate pin)
     * and asks to be adopted without a proof: the new install never knew the old key. See [HelperAdoption].
     */
    const val KEY_ADOPT = "adopt"

    /** Build 66: the 4th helper argument that sets [KEY_ADOPT]; only the orphan wait passes it (see [command]). */
    const val ADOPT_ARG = "--adopt"

    // Mika → 助手
    const val KEY_ACCEPTED = "accepted"
    /** 双方这一次定下的纪元(收下时);要重新协商时是 Mika 要求的最小纪元。 */
    const val KEY_AGREED_EPOCH = "agreedEpoch"
    const val KEY_RENEGOTIATE = "renegotiate"
    const val KEY_TOKEN = "token"
    const val KEY_REASON = "reason"
    /**
     * Build 66, only in the answer to an accepted adoption: the session key Mika minted for this helper (see
     * [HandoffNonces.adopt]). It travels once, in the binder reply to the very process whose shell uid, pid, APK and
     * binder were just checked; from then on the helper proves with it like any paired helper.
     */
    const val KEY_SESSION_KEY = "sessionKey"

    fun authority(packageName: String) = "$packageName.helper"

    /** 助手的进程名(app_process 的 --nice-name);同时用来认出旧的助手实例。 */
    fun processName(packageName: String) = "$packageName:helper"

    /**
     * 经 adbd 的 exec: 服务执行的命令(adbd 用 `sh -c` 跑它)。流一关,adbd 就把 sh 那一组进程都杀掉,
     * 所以助手用 setsid 另起会话;sh 再 `read` 等着,直到 App 收到交接后关流,
     * 免得 setsid 还没生效 sh 就退出、助手被连带杀掉。
     *
     * 口令不进命令行(同为 shell 的进程能读 /proc/<pid>/cmdline):App 开流后写一行 [stdinLine],
     * sh 读进变量,再用内建 echo 经管道交给助手;助手的标准输入是这条管道,不是 adb 的流。
     * [certPin] 是 Mika 签名证书的指纹,不是秘密,放在参数里。
     * [adopt] (Build 66) adds [ADOPT_ARG]: only an orphaned helper starting a successor for a reinstall passes it.
     */
    fun command(apkPath: String, packageName: String, appUid: Int, certPin: String, adopt: Boolean = false): String =
        "read n; (echo \"\$n\" | CLASSPATH=${quote(apkPath)} setsid app_process /system/bin " +
            "--nice-name=${quote(processName(packageName))} $HELPER_CLASS ${quote(packageName)} $appUid ${quote(certPin)}" +
            (if (adopt) " $ADOPT_ARG" else "") + " >/dev/null 2>&1 &); read _"

    fun stdinLine(nonce: String): ByteArray = "$nonce\n".toByteArray(Charsets.UTF_8)

    /**
     * 经 su 起助手时交给 `su 2000 -c` 的命令:先打一行 `id -u`,App 读到 2000(su 答应了、也切到了 shell 身份)才写口令;
     * 之后和 [command] 一样(口令走标准输入,App 收到交接后关流)。su 没答应时一行也没有,口令就不写出去。
     */
    fun rootCommand(apkPath: String, packageName: String, appUid: Int, certPin: String): String =
        "id -u; " + command(apkPath, packageName, appUid, certPin)

    /** 「用电脑启动」的脚本文件名,放在 App 的外部文件目录里(电脑经 USB 调试以 shell 身份读它)。 */
    const val USB_SCRIPT = "usb-start.sh"

    /** 主用户的外部存储在 shell 里也叫 /sdcard;给用户看的命令用这个短写法。别的用户照实际路径写。 */
    private const val PRIMARY_STORAGE = "/storage/emulated/0/"

    /** 电脑上要跑的那条命令。[scriptPath] 是脚本在手机上的实际路径。 */
    fun usbCommand(scriptPath: String): String =
        "adb shell sh " + (if (scriptPath.startsWith(PRIMARY_STORAGE)) "/sdcard/" + scriptPath.removePrefix(PRIMARY_STORAGE) else scriptPath)

    /**
     * 电脑经 USB 调试跑的启动脚本:起的是和 [command] 同一个助手、同样的参数,口令换成 [nonce](写在脚本里,见 [HandoffNonces.usbNonce])。
     * adb shell 的会话一结束(命令跑完、拔线),adbd 就把它那一组进程杀掉:助手用 nohup 忽略挂断信号,再用 setsid 另起会话,放到后台的子 shell 里起
     * (子 shell 退出后它归 init 管),标准输出和错误丢掉,不再连着 adb 的流;脚本再等一会儿让 setsid 生效,
     * 看助手进程还在就说一句「正在启动」,不在(多半是口令过期或 Mika 不认)就请用户打开 Mika 再跑一次。
     * 多数手机这样起助手后拔线也能继续用;部分系统会在拔线时停止助手,这时插回数据线再跑一次本命令即可恢复,脚本不保证拔线后一定能用。
     * 只用安卓原版 sh 和 toybox 里有的命令。不是 shell 身份(没经 adb 跑)时不起:Mika 只收 shell 交来的助手。
     */
    fun usbScript(apkPath: String, packageName: String, appUid: Int, certPin: String, nonce: String, scriptPath: String): String {
        val name = quote(processName(packageName))
        val again = usbCommand(scriptPath)
        return """
            |#!/system/bin/sh
            |# Written by Mika. Starts Mika's phone helper from a computer: $again
            |if [ "${'$'}(id -u)" != "$SHELL_UID" ]; then
            |  echo "Run this from a computer over USB: $again"
            |  exit 1
            |fi
            |if [ ! -f ${quote(apkPath)} ]; then
            |  echo "Mika was updated or reinstalled. Open Mika once, then run this command again."
            |  exit 1
            |fi
            |n=${quote(nonce)}
            |(echo "${'$'}n" | CLASSPATH=${quote(apkPath)} nohup setsid app_process /system/bin --nice-name=$name $HELPER_CLASS ${quote(packageName)} $appUid ${quote(certPin)} >/dev/null 2>&1 &)
            |sleep 2
            |if pidof $name >/dev/null 2>&1; then
            |  echo "Mika helper starting... Open Mika to confirm phone control is ready."
            |  echo "On most phones it keeps running after you unplug the cable. After a phone restart, or if phone control stopped after unplugging, plug in and run this command again."
            |else
            |  echo "Mika helper did not start. Open Mika once, then run this command again."
            |  exit 1
            |fi
            |""".trimMargin()
    }

    /**
     * 什么时候重写「用电脑启动」脚本:助手来了或走了,以及口令被整体作废([HandoffNonces.resets],如解除配对)时;
     * 发出的值是此刻助手在不在。后一种助手可能一直不在,不跟着它重写的话脚本里留的就是作废的口令。
     */
    fun usbScriptWrites(helper: Flow<Any?>, resets: Flow<Int>): Flow<Boolean> = combine(helper, resets) { h, _ -> h != null }

    /**
     * 此刻该写的脚本:助手连着([connected])就写不带口令的 [usbStub],也不去要口令;否则写带新口令的 [usbScript]。
     * [certPin]、[nonce] 只在要写带口令的脚本时才取。
     */
    fun usbFile(
        connected: Boolean, apkPath: String, packageName: String, appUid: Int, certPin: () -> String, nonce: () -> String, scriptPath: String,
    ): String =
        if (connected) usbStub(packageName, scriptPath)
        else usbScript(apkPath, packageName, appUid, certPin(), nonce(), scriptPath)

    /** 助手已连着时换上的脚本:不带口令,只说一句。进程不在了(比如手机重启过、Mika 还没打开)就请用户先打开 Mika。 */
    fun usbStub(packageName: String, scriptPath: String): String {
        val name = quote(processName(packageName))
        return """
            |#!/system/bin/sh
            |# Written by Mika. The phone helper is connected, so this file holds no start code.
            |if pidof $name >/dev/null 2>&1; then
            |  echo "Mika helper is already running. Nothing to do."
            |else
            |  echo "Mika helper is not running. Open Mika once, then run this command again: ${usbCommand(scriptPath)}"
            |  exit 1
            |fi
            |""".trimMargin()
    }

    /** 签名证书(DER)的 SHA-256 指纹;多个签名者时排序后用逗号连起来。没有证书返回 null。 */
    fun certPin(certs: List<ByteArray>?): String? {
        if (certs.isNullOrEmpty()) return null
        return certs.map { c -> MessageDigest.getInstance("SHA-256").digest(c).joinToString("") { "%02x".format(it) } }
            .sorted().joinToString(",")
    }

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    enum class Reject {
        /** 调用方不是 shell(uid 2000)。 */
        NotShell,
        /** 助手自报的 uid/pid 和 Binder 看到的调用方对不上。 */
        IdMismatch,
        /** 助手跑的不是当前安装的这份 APK(Mika 更新过):让它退出,重新起一个。 */
        StaleApk,
        NoBinder,
        /** 证明和 Mika 手里任何一把有效的密钥都对不上(解除过配对、口令过期、不是 Mika 起的)。 */
        BadProof,
        /** Binder 所在的进程不是来交接的那个。 */
        BinderElsewhere,
    }

    /** 不碰 Binder 就能做的检查;通过返回 null。口令另由 [HandoffNonces] 核对。 */
    fun check(
        callingUid: Int, callingPid: Int, reportedUid: Int, reportedPid: Int,
        helperApk: String?, appApk: String, hasBinder: Boolean,
    ): Reject? = when {
        callingUid != SHELL_UID -> Reject.NotShell
        reportedUid != callingUid || reportedPid != callingPid -> Reject.IdMismatch
        helperApk != appApk -> Reject.StaleApk
        !hasBinder -> Reject.NoBinder
        else -> null
    }
}

/**
 * Persisted pairing state. [session] is the key of the helper currently paired (promoted from the start key it was
 * launched with; it never rotates while that helper lives), [sessionPid]/[epoch] the identity and the epoch of the
 * last accepted attach. [launch] is the start key for a helper just launched from adbd ([launchAt] = ms since boot);
 * [usb] the one written into the "start from a computer" script ([usbAt] = wall clock ms: it must outlive a reboot).
 */
data class NonceSlots(
    val session: String? = null, val launch: String? = null, val launchAt: Long = 0,
    val usb: String? = null, val usbAt: Long = 0,
    val sessionPid: Int = 0, val epoch: Long = 0,
)

interface NonceStore {
    fun load(): NonceSlots
    fun save(slots: NonceSlots)
}

/**
 * Build 66: may a helper that brought no valid proof be adopted? Only a helper started by an orphaned helper for a
 * reinstall of the same package with the same certificate pin asks ([HelperHandoff.KEY_ADOPT]): uninstalling wiped the
 * old install's key, so the reinstall cannot check the old proof, and without adoption Android would ask "Allow USB
 * debugging?" (the new install's new adb key) before a new helper could start.
 *
 * Accepted only on an install that never held a key: no session or launch key, epoch 0, no session pid, and
 * [everHeldKey] false (a durable mark the store keeps even after unpairing resets the slots to empty, which would
 * otherwise look fresh). The usb start key is not counted: the app mints it on its own at every start without a helper
 * (the "start from a computer" script), so a fresh install holds one within moments; that script is readable by shell,
 * so adopting changes nothing a shell caller could not already do. Every other check of [HelperHandoff.check] and the
 * binder identity still applies; a valid proof never goes this way ([verdict] must be [Attach.Refused]).
 */
object HelperAdoption {
    fun allowed(marker: Boolean, verdict: Attach, epoch: Long, slots: NonceSlots, everHeldKey: Boolean): Boolean =
        marker && verdict === Attach.Refused && epoch >= 1 && !everHeldKey &&
            slots.session == null && slots.launch == null && slots.epoch == 0L && slots.sessionPid == 0
}

/** What [HandoffNonces.verify] found. Nothing is stored until [HandoffNonces.commit]. */
sealed interface Attach {
    /** The proof is good; [epoch] is the epoch both sides will use, [key] the key that proved it. */
    class Verified(val key: String, val epoch: Long, val pid: Int, val fromStartKey: Boolean) : Attach

    /** The proof is good but the proposed epoch is behind this pairing: retry with at least [minEpoch]. Never fatal. */
    class Renegotiate(val minEpoch: Long) : Attach

    /** No valid key proves this attach. */
    object Refused : Attach
}

/**
 * Mika's side of the helper pairing, by session epoch (build 57; before it a single-use nonce was handed back at every
 * accept and a lost reply or a killed Mika left the helper holding a nonce Mika no longer knew: BadNonce).
 *
 * The strength of the check is unchanged: a helper proves it holds a key only Mika and the process Mika started know
 * (the start key travels on the helper's stdin, never in the command line). What changed is that nothing rotates:
 *  - the key never crosses the wire: the helper sends `HMAC(key, epoch|uid|pid)` ([proof]) bound to its own process,
 *    so a captured proof is useless to any other process;
 *  - the start keys (launch, usb) are single use: an accepted attach voids them, and the key that proved it becomes
 *    the session key for the life of that helper;
 *  - the epoch is the sync base. Each (re)connection the helper proposes `last agreed + 1` and Mika agrees to it,
 *    unless it is behind this process' last epoch, which answers with [Attach.Renegotiate] (the helper retries once
 *    with the minimum) instead of a rejection. A retry of the same epoch (the reply was lost, Mika was killed after
 *    saving) is accepted: it is the same message from the same process. A helper with a new pid (an upgrade
 *    successor, the same key) starts a new counter.
 * [clock] measures the launch key's life (since boot), [wallClock] the usb key's.
 */
class HandoffNonces(
    private val store: NonceStore,
    private val clock: () -> Long,
    private val wallClock: () -> Long = clock,
    private val random: () -> String = ::randomNonce,
) {
    @Synchronized
    fun issueLaunch(): String = random().also { store.save(store.load().copy(launch = it, launchAt = clock())) }

    /**
     * 写进「用电脑启动」脚本的口令。手上那枚还新(剩下的时效超过一半)就接着用,免得电脑正在跑脚本时被换掉;
     * 否则换发一枚。和启动口令一样用掉一次就作废(见 [commit])。
     */
    @Synchronized
    fun usbNonce(): String {
        val s = store.load()
        val age = wallClock() - s.usbAt
        if (s.usb != null && age in 0..USB_TTL_MS / 2) return s.usb
        return random().also { store.save(s.copy(usb = it, usbAt = wallClock())) }
    }

    /** Pure check of an attach. The binder is not looked at before this passes. */
    @Synchronized
    fun verify(proof: String?, epoch: Long, uid: Int, pid: Int): Attach {
        if (proof == null || epoch < 1) return Attach.Refused
        val s = store.load()
        val launch = s.launch?.takeIf { clock() - s.launchAt in 0..LAUNCH_TTL_MS }
        val usb = s.usb?.takeIf { wallClock() - s.usbAt in 0..USB_TTL_MS }
        // The session key first: a paired helper reconnecting is by far the common case.
        val candidates = listOf(s.session to false, launch to true, usb to true)
        for ((key, start) in candidates) {
            if (key == null || !same(proof, proof(key, epoch, uid, pid))) continue
            // Same process as the last accepted attach: its epoch only moves forward (equal = a retry).
            if (!start && pid == s.sessionPid && epoch < s.epoch) return Attach.Renegotiate(s.epoch)
            return Attach.Verified(key, epoch, pid, start)
        }
        return Attach.Refused
    }

    /**
     * Records an attach that [verify] passed and whose binder checked out. The start keys are used up (all of them:
     * one helper is paired at a time), the proving key becomes the session key, and the epoch and pid are saved
     * before the reply goes out, so a Mika killed right after still agrees with the helper.
     */
    @Synchronized
    fun commit(v: Attach.Verified) {
        store.save(NonceSlots(session = v.key, sessionPid = v.pid, epoch = v.epoch))
    }

    /** The pairing state as stored now (the input of [HelperAdoption.allowed]). */
    @Synchronized
    fun slots(): NonceSlots = store.load()

    /**
     * Build 66: records an adoption that [HelperAdoption.allowed] passed and whose binder checked out. Mints a session
     * key for the adopted helper and saves it exactly like [commit] would (start keys used up, pid and [epoch] saved
     * before the reply), so the next reconnection goes through [verify] like any paired helper. Re-checked under the
     * lock: null (nothing saved) when a session or launch key showed up since the decision.
     */
    @Synchronized
    fun adopt(pid: Int, epoch: Long): String? {
        val s = store.load()
        if (s.session != null || s.launch != null || s.epoch != 0L || epoch < 1) return null
        return random().also { store.save(NonceSlots(session = it, sessionPid = pid, epoch = epoch)) }
    }

    private val _resets = MutableStateFlow(0)
    /** 口令被整体作废([clear])的次数:变了就说明写出去的口令(如脚本里那枚)都不能用了。 */
    val resets: StateFlow<Int> = _resets.asStateFlow()

    @Synchronized
    fun clear() {
        store.save(NonceSlots())
        _resets.value++
    }

    private fun same(a: String, b: String) =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    companion object {
        /** 覆盖 App 开着流等交接、引擎再等一轮交接的总时长。 */
        const val LAUNCH_TTL_MS = 30_000L
        /**
         * 「用电脑启动」口令的时效:脚本写好后,用户可能过一阵才插线跑命令(或重启后再跑一次)。
         * Mika 每次打开、看不到助手、打开引导页时都会重写脚本,用了一半就换新的。
         */
        const val USB_TTL_MS = 24 * 60 * 60_000L
        private val rng = SecureRandom()
        fun randomNonce(): String = ByteArray(32).also(rng::nextBytes).joinToString("") { "%02x".format(it) }

        /** The proof a helper sends: HMAC-SHA256 of `epoch|uid|pid` under [key], lowercase hex. */
        fun proof(key: String, epoch: Long, uid: Int, pid: Int): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            return mac.doFinal("mika-attach|$epoch|$uid|$pid".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }
    }
}
