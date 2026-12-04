package com.wangzan101.mika.cap.phone.shell

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import com.wangzan101.mika.cap.phone.PhoneServices
import com.wangzan101.mika.core.shell.Attach
import com.wangzan101.mika.core.shell.HandoffNonces
import com.wangzan101.mika.core.shell.HandoffRejectionState
import com.wangzan101.mika.cap.phone.shell.adb.AdbKeyCarry
import com.wangzan101.mika.core.shell.HelperAdoption
import com.wangzan101.mika.core.shell.HelperHandoff
import com.wangzan101.mika.core.shell.HelperRestoreReport
import com.wangzan101.mika.core.shell.NonceSlots
import com.wangzan101.mika.core.shell.NonceStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import android.os.ParcelFileDescriptor
import java.io.IOException
import com.wangzan101.mika.shell.IMikaShell

/**
 * Mika 进程里内置助手 Binder 的落点。助手经 [HandoffProvider] 交来 Binder,在这里核对后收下;
 * 由 [com.wangzan101.mika.cap.phone.PhoneServices] 建一份(助手只认一个进程里的一个落点),
 * [BuiltinShellConnection] 和看门狗都看它的 [shell]。
 */
class HelperHub(context: Context) {
    private val app = context.applicationContext

    private val _shell = MutableStateFlow<IMikaShell?>(null)
    /** 现在手里的助手接口;助手进程死了就变回 null。 */
    val shell: StateFlow<IMikaShell?> = _shell.asStateFlow()

    private val _restores = MutableStateFlow<HelperRestoreReport?>(null)
    /** 助手交接时报来的「Mika 被杀后由它拉起来」的记录(诊断信息用);没拉过为 null。 */
    val restores: StateFlow<HelperRestoreReport?> = _restores.asStateFlow()

    /** 最近一次交接拒绝的固定枚举;不含口令、Binder、包路径或调用方数据。 */
    @Volatile var lastHandoffRejection: String? = null
        private set

    /** The session epoch agreed with the helper in hand (0 before any); shown in the diagnostics. */
    @Volatile var epoch: Long = 0L
        private set

    @Volatile private var rejectedAt = 0L
    @Volatile private var rejections = 0
    @Volatile private var acceptedAt = 0L

    /**
     * The last rejection with its age and a running count (see [com.wangzan101.mika.core.shell.HandoffStatus]):
     * the bare reason used to stay in the log for ever and read like a current fault.
     */
    fun rejectionState() = HandoffRejectionState(lastHandoffRejection, rejectedAt, rejections, acceptedAt)

    /** [SystemClock.elapsedRealtime] of the last StaleApk refusal; 0 when none. Such a helper may be upgrading itself. */
    @Volatile var staleRejectedAt: Long = 0L
        private set

    /** 经助手代连本进程的 WebView 调试套接字;助手不在时抛 IOException,助手拒绝或连不上为 null。 */
    fun openDevtoolsSocket(endpoint: String): ParcelFileDescriptor? {
        val sh = shell.value ?: throw IOException("phone helper is not running")
        return sh.openDevtoolsSocket(endpoint)
    }

    /** 交给助手的本进程令牌:Mika 进程一死,助手就从它的死亡通知得知,撤掉 Mika 留下的改动。 */
    private val token = Binder()
    private val nonceStore: PrefsNonceStore by lazy { PrefsNonceStore(app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)) }
    private val nonces: HandoffNonces by lazy {
        HandoffNonces(nonceStore, SystemClock::elapsedRealtime, System::currentTimeMillis)
    }

    /** 经 adbd 起新助手前调:这个一次性口令经 exec 流的标准输入交给助手。 */
    fun issueLaunchNonce(): String = nonces.issueLaunch()

    /** 写进「用电脑启动」脚本的一次性口令(见 [HandoffNonces.usbNonce]);交接走的是同一个 [offer]。 */
    fun usbNonce(): String = nonces.usbNonce()

    /** 口令被整体作废的次数(见 [HandoffNonces.resets]):「用电脑启动」脚本跟着它重写。 */
    val nonceResets: StateFlow<Int> get() = nonces.resets

    /** 解除配对:口令全部作废(还活着的助手下次交接会被拒绝并退出),手里的接口也放掉。 */
    fun forget() {
        nonces.clear()
        _shell.value = null
    }

    /**
     * 助手来交接。只收 shell(uid 2000)、自报 uid/pid 与调用方一致、跑的是当前这份 APK、口令对的;
     * 再调一次 Binder 确认它确实在来交接的这个进程里,最后才用掉口令并换发下一枚。
     */
    @Synchronized
    fun offer(extras: Bundle?, callingUid: Int, callingPid: Int): Bundle {
        val binder = extras?.getBinder(HelperHandoff.KEY_BINDER)
        HelperHandoff.check(
            callingUid, callingPid,
            reportedUid = extras?.getInt(HelperHandoff.KEY_UID, -1) ?: -1,
            reportedPid = extras?.getInt(HelperHandoff.KEY_PID, -1) ?: -1,
            helperApk = extras?.getString(HelperHandoff.KEY_APK),
            appApk = app.applicationInfo.sourceDir,
            hasBinder = binder != null,
        )?.let { return reject(it) }
        val gate = nonces
        // The key never crosses the wire: the helper proves it holds it, for this epoch and this process (see [HandoffNonces]).
        val verdict = gate.verify(
            proof = extras?.getString(HelperHandoff.KEY_PROOF),
            epoch = extras?.getLong(HelperHandoff.KEY_EPOCH, 0L) ?: 0L,
            uid = callingUid, pid = callingPid,
        )
        // Behind this pairing's epoch: not a rejection, a renegotiation. The helper retries once with the minimum.
        if (verdict is Attach.Renegotiate) {
            Log.i(TAG, "helper pid $callingPid asked to renegotiate the epoch")
            return Bundle().apply {
                putBoolean(HelperHandoff.KEY_ACCEPTED, false)
                putBoolean(HelperHandoff.KEY_RENEGOTIATE, true)
                putLong(HelperHandoff.KEY_AGREED_EPOCH, verdict.minEpoch)
            }
        }
        // Build 66: no valid proof, but a helper for a reinstall asking to be adopted by an install that never held a key
        // (see HelperAdoption); the checks above and the binder identity below apply all the same.
        val proposedEpoch = extras?.getLong(HelperHandoff.KEY_EPOCH, 0L) ?: 0L
        val adopting = verdict !is Attach.Verified && HelperAdoption.allowed(
            marker = extras?.getBoolean(HelperHandoff.KEY_ADOPT, false) == true,
            verdict = verdict, epoch = proposedEpoch, slots = gate.slots(), everHeldKey = nonceStore.everHeldKey(),
        )
        // A proof that fits no valid key: the binder the other side hands over is not touched
        if (verdict !is Attach.Verified && !adopting) return reject(HelperHandoff.Reject.BadProof)
        val shell = IMikaShell.Stub.asInterface(binder!!)
        val ids = runCatching { shell.identity() }.getOrNull()
        if (ids == null || ids.size < 2 || ids[0] != callingUid || ids[1] != callingPid) {
            return reject(HelperHandoff.Reject.BinderElsewhere)
        }
        try {
            binder.linkToDeath({ if (_shell.compareAndSet(shell, null)) recordLoss() }, 0)
        } catch (e: Exception) {
            return reject(HelperHandoff.Reject.NoBinder)
        }
        // The epoch is saved before the answer leaves: a Mika killed right after still agrees with the helper.
        val agreed: Long
        var sessionKey: String? = null
        if (verdict is Attach.Verified) {
            gate.commit(verdict)
            agreed = verdict.epoch
        } else {
            // Adopted: a new session key, saved like a commit; the helper proves with it from the next reconnection on.
            sessionKey = gate.adopt(callingPid, proposedEpoch) ?: return reject(HelperHandoff.Reject.BadProof)
            agreed = proposedEpoch
            runCatching { app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(KEY_ADOPTED_AT, System.currentTimeMillis()).apply() }
            Log.i(TAG, "helper pid $callingPid adopted after a reinstall")
            // Before the helper is published (and so before anything uses adb): take back the previous install's adb key,
            // which adbd already trusts, so no "Allow USB debugging?" dialog shows up.
            runCatching { AdbKeyCarry.restore(app, shell) }.onFailure { Log.w(TAG, "adb key copy not restored", it) }
        }
        epoch = agreed
        // 换了新的助手:旧的随后会被新的结束,它的死亡通知因为不是当前这个而被忽略
        lastHandoffRejection = null
        acceptedAt = SystemClock.elapsedRealtime()
        _shell.value = shell
        runCatching { app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(KEY_HANDED_OFF_AT, System.currentTimeMillis()).apply() }
        if (extras?.containsKey(HelperHandoff.KEY_RESTORED_AT) == true) {
            _restores.value = HelperRestoreReport(
                extras.getLong(HelperHandoff.KEY_RESTORED_AT), extras.getInt(HelperHandoff.KEY_RESTORES), extras.getLong(HelperHandoff.KEY_GAVE_UP_AT),
            )
        }
        Log.i(TAG, "helper pid $callingPid handed off")
        return Bundle().apply {
            putBoolean(HelperHandoff.KEY_ACCEPTED, true)
            putLong(HelperHandoff.KEY_AGREED_EPOCH, agreed)
            putBinder(HelperHandoff.KEY_TOKEN, token)
            sessionKey?.let { putString(HelperHandoff.KEY_SESSION_KEY, it) }
        }
    }

    /**
     * The running helper's process died while Mika was alive. Kept across app updates (prefs), with the
     * debugging switches as they were right then: when they are all off, adbd stopped and took the helper.
     */
    private fun recordLoss() {
        runCatching {
            val cr = app.contentResolver
            fun global(name: String) = android.provider.Settings.Global.getInt(cr, name, 0) == 1
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_LOST_AT, System.currentTimeMillis())
                .putBoolean(KEY_LOST_USB, global(android.provider.Settings.Global.ADB_ENABLED))
                .putBoolean(KEY_LOST_WIFI, global("adb_wifi_enabled"))
                .putBoolean(KEY_LOST_DEV, global(android.provider.Settings.Global.DEVELOPMENT_SETTINGS_ENABLED))
                .apply()
        }
    }

    /** Last helper loss and handoff, for the copied link log; fixed vocabulary only. */
    fun lifecycleLines(format: (Long) -> String): List<Pair<String, String>> {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        fun onOff(key: String) = if (prefs.getBoolean(key, false)) "on" else "off"
        val handedOff = prefs.getLong(KEY_HANDED_OFF_AT, 0L)
        val lost = prefs.getLong(KEY_LOST_AT, 0L)
        val adopted = prefs.getLong(KEY_ADOPTED_AT, 0L)
        return listOf(
            "helper last handoff" to (if (handedOff > 0) format(handedOff) else "none"),
            "helper adopted" to (if (adopted > 0) format(adopted) else "none"),
            "helper last lost" to (if (lost > 0) format(lost) +
                " (usb debugging ${onOff(KEY_LOST_USB)}, wireless debugging ${onOff(KEY_LOST_WIFI)}, developer options ${onOff(KEY_LOST_DEV)})"
            else "none"),
        )
    }

    private fun reject(why: HelperHandoff.Reject): Bundle {
        lastHandoffRejection = why.name
        rejectedAt = SystemClock.elapsedRealtime()
        rejections++
        if (why == HelperHandoff.Reject.StaleApk) staleRejectedAt = SystemClock.elapsedRealtime()
        Log.w(TAG, "helper handoff rejected: $why")
        return Bundle().apply {
            putBoolean(HelperHandoff.KEY_ACCEPTED, false)
            putString(HelperHandoff.KEY_REASON, why.name)
        }
    }

    private companion object {
        const val TAG = "MikaHelperHub"
        const val PREFS = "builtin_helper"
        const val KEY_HANDED_OFF_AT = "handedOffAt"
        const val KEY_LOST_AT = "lostAt"
        const val KEY_LOST_USB = "lostUsbDebugging"
        const val KEY_LOST_WIFI = "lostWirelessDebugging"
        const val KEY_LOST_DEV = "lostDeveloperOptions"
        /** Build 66: when a helper for a reinstall was adopted (see [HelperAdoption]); kept for the diagnostics. */
        const val KEY_ADOPTED_AT = "adoptedAt"
    }

    /**
     * The pairing state in prefs. Takes the prefs themselves (not the Context) so the migration below is testable
     * on the JVM with a fake prefs.
     */
    internal class PrefsNonceStore(private val prefs: SharedPreferences) : NonceStore {
        override fun load() = NonceSlots(
            // v56 → v57 (review C1): the v56 session key lived under "resume" (the first slot was named that, and a
            // v56 helper alive across the update still proves with it). A v57 install that only reads "session"
            // would answer that proof with BadProof and leave the phone with no helper until a new launch by cable.
            // The legacy key is read as the initial session key; the first save after a successful attach rewrites
            // it under "session" and drops "resume" (see [save]).
            session = prefs.getString(KEY_SESSION, null) ?: prefs.getString(KEY_LEGACY_RESUME, null),
            launch = prefs.getString("launch", null), launchAt = prefs.getLong("launchAt", 0),
            usb = prefs.getString("usb", null), usbAt = prefs.getLong("usbAt", 0),
            sessionPid = prefs.getInt("sessionPid", 0), epoch = prefs.getLong("epoch", 0),
        )

        // 同步写:助手拿到纪元后 Mika 可能马上被杀,新进程要认得它
        override fun save(slots: NonceSlots) {
            val edit = prefs.edit().putString(KEY_SESSION, slots.session).putString("launch", slots.launch).putLong("launchAt", slots.launchAt)
                .putString("usb", slots.usb).putLong("usbAt", slots.usbAt)
                .putInt("sessionPid", slots.sessionPid).putLong("epoch", slots.epoch).remove(KEY_LEGACY_RESUME)
            if (slots.session != null || slots.launch != null) edit.putBoolean(KEY_EVER_KEYED, true)
            edit.commit()
        }

        /**
         * Build 66: has this install ever held a session or launch key? Durable: unpairing saves empty slots and epoch 0,
         * which alone would look like a fresh install, so the mark is never removed. Installs from before the mark count
         * through what they left behind: a session key (also the v56 one), a launch key, an epoch, or a handoff time
         * (written on every accepted handoff and never cleared). Such an install never adopts (see [HelperAdoption]).
         */
        fun everHeldKey(): Boolean = prefs.getBoolean(KEY_EVER_KEYED, false) || prefs.getString(KEY_SESSION, null) != null ||
            prefs.getString(KEY_LEGACY_RESUME, null) != null || prefs.getString("launch", null) != null ||
            prefs.getLong("epoch", 0L) > 0 || prefs.contains(KEY_HANDED_OFF_AT)

        companion object {
            const val KEY_SESSION = "session"

            /** See [everHeldKey]. */
            const val KEY_EVER_KEYED = "everKeyed"

            /** The v56 session key, read once as the initial session key and then removed. */
            const val KEY_LEGACY_RESUME = "resume"
        }
    }
}

/**
 * 内置助手交接 Binder 的入口。要对 shell 开放所以是 exported,清单里另要求 INTERACT_ACROSS_USERS_FULL
 * (shell 有,普通 App 没有),普通 App 连 provider 都拿不到;真正的把关在 [HelperHub.offer]。
 * 落点是 App 的那一份([PhoneServices.of]):App 对象在 provider 之前就构造好了,但交接调用可能早于或与 Application.onCreate 同时到达;
 * 安全靠 MikaApp.phone 与 [HelperHub] 里口令都是同步的 lazy(谁先到谁建、只建一次),[HelperHub.offer] 本身也加了锁,不依赖 onCreate 先跑完。
 */
open class HandoffProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != HelperHandoff.METHOD_ATTACH) return null
        val ctx = context ?: return null
        return PhoneServices.of(ctx).hub.offer(extras, Binder.getCallingUid(), Binder.getCallingPid())
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
