package com.wangzan101.mika.cap.phone.setup

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.wangzan101.mika.core.adb.AdbConnectPort
import com.wangzan101.mika.core.adb.AdbConnection
import com.wangzan101.mika.core.adb.AdbConnectionException
import com.wangzan101.mika.core.adb.ConnectCandidates
import com.wangzan101.mika.core.adb.AdbPairing
import com.wangzan101.mika.core.adb.AdbServiceTypes
import com.wangzan101.mika.core.adb.AdbTls
import com.wangzan101.mika.core.adb.LocalPortScan
import com.wangzan101.mika.core.adb.ManualPortPolicy
import com.wangzan101.mika.core.adb.NioPortScanner
import com.wangzan101.mika.core.adb.PortCache
import com.wangzan101.mika.core.shell.BankWriteGate
import com.wangzan101.mika.core.shell.BootRestore
import com.wangzan101.mika.core.shell.BuiltinShellEngine
import com.wangzan101.mika.core.shell.BuiltinShellPlatform
import com.wangzan101.mika.core.shell.HelperHandoff
import com.wangzan101.mika.core.shell.PermissionCommands
import com.wangzan101.mika.core.shell.RecoveryCapability
import com.wangzan101.mika.core.shell.RecoveryConsent
import com.wangzan101.mika.core.shell.WirelessDebuggingAutoOn
import com.wangzan101.mika.core.shell.ShellCommandRunner
import com.wangzan101.mika.core.shell.SuAnswer
import com.wangzan101.mika.core.shell.SuProbe
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.shell.HelperHub
import com.wangzan101.mika.core.shell.AccessibilityList
import com.wangzan101.mika.core.shell.BuiltinShellStatus
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.cap.phone.shell.adb.AndroidAdb
import com.wangzan101.mika.cap.phone.shell.adb.NsdAdbServiceFinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * 内置助手的真实现:配对、经本机 adbd 或 su 起助手、看门狗。由 [com.wangzan101.mika.cap.phone.PhoneServices] 建一份,
 * App 启动时由 [start] 开始看着助手;[hub] 是助手交来 Binder 的落点;[consent] 是用户对那几项能力的选择(「自动打开无线调试」看它)。
 */
class BuiltinShellManager(context: Context, private val hub: HelperHub, private val consent: () -> RecoveryConsent) {
    private val app = context.applicationContext
    private var started = false

    private val _scanningPorts = MutableStateFlow(false)
    /** 正在扫本机找无线调试端口(引导页显示「正在本机查找…」)。 */
    val scanningPorts: StateFlow<Boolean> = _scanningPorts.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Shared by bank entry and every final accessibility re-add write (see BankWriteGate). */
    val bankGate = BankWriteGate { FeatureFlags.get(app).bankMode() }

    /** 已 root 的手机上「用 root 启动手机助手」「允许 Mika 执行 root 命令」两个开关;变了就让看门狗按新的情况再试。 */
    val root = RootControl(app, scope) { engine.rootChanged() }

    private val platform: AndroidPlatform by lazy {
        AndroidPlatform(
            app, hub, root,
            { lastConnectCandidates = it },
            { _scanningPorts.value = it },
            { lastHelperLaunchStage = it },
        )
    }

    /** 最近一次找连接端口时各来源给了几个候选(诊断信息用);这次进程里还没连过为 null。 */
    @Volatile var lastConnectCandidates: ConnectCandidates? = null
        private set

    /** 最近一次启动助手走到的确定阶段;不包含口令、地址、命令行或异常原文。 */
    @Volatile var lastHelperLaunchStage: String? = null
        private set

    /** Elapsed-realtime end of a boot restore's wait for Wi-Fi ([BootRestore.autoOnWanted]); 0 when none. */
    @Volatile private var bootRestoreUntil = 0L

    /**
     * The boot restore found no Wi-Fi ([waiting]: the watchdog may open the switch when one connects, for
     * [BootRestore.WIFI_WAIT_MS]) or that wait is over (the helper came up, or it timed out).
     */
    fun bootRestoreWaitsForWifi(waiting: Boolean) {
        bootRestoreUntil = if (waiting) SystemClock.elapsedRealtime() + BootRestore.WIFI_WAIT_MS else 0L
    }

    /**
     * 要起助手时替用户打开无线调试:只由 App 自己写系统设置(要起助手时没有别的连接可用)。
     * Once opened it stays on, gadget or not (no restoreAfterLaunch): on HyperOS (POCO X8 Pro, measured) adbd is
     * restarted on every USB function change while wireless debugging is off, and the helper, in adbd's cgroup,
     * dies with it; with wireless debugging on adbd survives. With USB debugging off, closing it stops adbd outright.
     * The owner can still turn it off by hand: nothing writes it back until the helper is needed again.
     */
    val wirelessAutoOn: WirelessDebuggingAutoOn by lazy {
        WirelessDebuggingAutoOn(
            wants = {
                !FeatureFlags.get(app).bankMode() && BootRestore.autoOnWanted(
                    consent().wants(RecoveryCapability.AutoWirelessDebugging), bootRestoreUntil, SystemClock.elapsedRealtime(),
                )
            },
            canWrite = { app.checkSelfPermission(PermissionCommands.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED },
            read = platform::wirelessDebugging,
            write = { DeveloperSettings.turnOnWirelessDebugging(app.contentResolver) },
        )
    }

    /** 配对客户端 + 看门狗。 */
    val engine: BuiltinShellEngine by lazy {
        BuiltinShellEngine(
            platform, hub.shell, scope, Dispatchers.IO, autoOn = wirelessAutoOn,
            bankMode = { FeatureFlags.get(app).bankMode() },
        )
    }

    /**
     * 恢复和授权开关用:助手在就经它跑(电脑经 USB 起的助手没有配对的连接也能用);
     * 不在才每条命令单独连一次已配对的 adbd,跑完就断。
     */
    val commandRunner = ShellCommandRunner { command ->
        if (FeatureFlags.get(app).bankMode()) throw IllegalStateException("bank_mode_active")
        withContext(Dispatchers.IO) {
            hub.shell.value?.let { it.runCommand(command)?.getString("output").orEmpty() }
                ?: platform.connect().use { it.exec(command).readText() }
        }
    }

    /** 「用电脑启动」的脚本:跟着助手在不在重写。 */
    val usbScript = UsbStartScript(app, hub)

    /** 有人要用助手却没有:看门狗起一个(配对过才行),脚本也备好给电脑用。 */
    fun need() {
        engine.need()
        usbScript.refresh()
    }

    /**
     * Package replacement invalidates the running helper (StaleApk). The watchdog first waits for that
     * helper to start its successor from the updated APK (HelperProcess self-upgrade, no adbd or root),
     * then falls back to the locally authorized root launcher or the paired in-app ADB connection.
     * Never requests a new grant here.
     */
    fun recoverGadgetAfterUpdate() {
        if (!com.wangzan101.mika.gadget.GadgetLink.ownsPhoneRecovery(app) ||
            com.wangzan101.mika.settings.FeatureFlags.get(app).quitRequested() || hub.shell.value != null) return
        start()
        engine.need()
    }

    /** 用户在引导页填了无线调试的端口:下一次连接带上它(只用这一次,连上了就记作缓存),然后重试。 */
    suspend fun connectWithPort(port: Int) {
        if (FeatureFlags.get(app).bankMode()) return
        engine.cancelAutoConnect()
        platform.rememberManualPort(port)
        engine.retryOnce()
    }

    data class BankModeState(
        val active: Boolean,
        val accessibilityOn: Boolean,
        val helperRunning: Boolean,
        val wirelessDebuggingOn: Boolean,
        val usbDebuggingOn: Boolean,
        val canWriteSecureSettings: Boolean,
        /** Measured open overlay windows (capsule/card/panel), not assumed from the flag. */
        val overlayOn: Boolean = false,
        /** A helper launch is still in flight: I/O may yet bring the helper up. */
        val launchInFlight: Boolean = false,
    ) {
        val fullyPaused: Boolean
            get() = active && !accessibilityOn && !helperRunning && !overlayOn && !launchInFlight
    }

    fun bankModeState(): BankModeState {
        val flags = FeatureFlags.get(app)
        val me = PermissionCommands.accessibilityService(app.packageName)
        val listed = AccessibilityList.contains(
            Settings.Secure.getString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), me,
        )
        return BankModeState(
            active = flags.bankMode(),
            accessibilityOn = listed || ScreenAccessibility.instance.value != null,
            helperRunning = engine.status.value == BuiltinShellStatus.Running || hub.shell.value != null,
            wirelessDebuggingOn = DeveloperSettings.wirelessDebugging(app.contentResolver),
            usbDebuggingOn = DeveloperSettings.usbDebugging(app.contentResolver),
            canWriteSecureSettings = app.checkSelfPermission(PermissionCommands.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED,
            overlayOn = (ScreenAccessibility.instance.value?.overlayOpenCount() ?: 0) > 0,
            launchInFlight = engine.launchInFlight,
        )
    }

    /**
     * Um toque: flag primeiro (nada religa), para helper, fecha overlay, desliga acessibilidade.
     * Depuração USB/Wi-Fi fica como está: evidência no aparelho (2026-12-07) de que ela não interfere no banco,
     * e mantê-la torna o retorno do helper fácil.
     */
    fun enterBankMode(linkWasOn: Boolean = FeatureFlags.get(app).bankLinkWasOn()): BankModeState {
        // Flag (and captured link intention) persisted FIRST, before any teardown of this tap:
        // nothing may relaunch between the tap and the flag landing.
        FeatureFlags.get(app).setBankMode(true, linkWasOn = linkWasOn)
        engine.pauseForBank()
        runCatching { ScreenAccessibility.instance.value?.overlays()?.closeAll() }
        runCatching { ScreenAccessibility.instance.value?.disableSelf() }
        // Listed but not bound: disableSelf() has no instance to act on; remove from the list directly.
        // Under the bank gate: a repair write in flight finishes first, then this removal lands after it.
        if (!bankGate.tryEnter { removeAccessibilityFromList() }) {
            scope.launch {
                bankGate.enterWhenFree {
                    if (FeatureFlags.get(app).bankMode()) removeAccessibilityFromList()
                }
            }
        }
        return bankModeState()
    }

    private fun removeAccessibilityFromList() {
        if (!bankModeState().canWriteSecureSettings) return
        runCatching {
            val me = PermissionCommands.accessibilityService(app.packageName)
            val raw = Settings.Secure.getString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            val remaining = AccessibilityList.without(raw, me)
            Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, remaining.ifEmpty { null })
            if (remaining.isEmpty()) {
                Settings.Secure.putInt(app.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            }
        }
    }

    /** Retorno fácil: limpa flag e pede helper de novo; acessibilidade volta pelo reparo ou em Permissões. */
    fun exitBankMode(): BankModeState {
        FeatureFlags.get(app).setBankMode(false)
        scope.launch { engine.retry() }
        return bankModeState()
    }

    @Synchronized
    fun start() {
        if (started || Build.VERSION.SDK_INT < MIN_SDK) return
        started = true
        usbScript.start()
        root.refresh()
        val e = engine
        // 无线调试一打开就试着连回去;关掉时状态马上变成「无线调试已关」
        app.contentResolver.registerContentObserver(
            DeveloperSettings.wirelessDebuggingUri, false,
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) = e.wirelessDebuggingChanged()
            },
        )
        // Developer options turned back on: the paired connection can work again, try at once.
        app.contentResolver.registerContentObserver(
            DeveloperSettings.developerOptionsUri, false,
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) = e.developerOptionsChanged()
            },
        )
        // 卡在「没有 Wi-Fi」或无线调试关着时,一连上任意 Wi-Fi(不用能上网)就再试
        runCatching {
            app.getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = e.wifiAvailable()
                },
            )
        }
        e.start()
    }

    private class AndroidPlatform(
        private val app: Context,
        private val hub: HelperHub,
        private val root: RootControl,
        private val candidates: (ConnectCandidates) -> Unit,
        private val scanning: (Boolean) -> Unit,
        private val launchStage: (String) -> Unit,
    ) : BuiltinShellPlatform {
        private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        /** 用户填的端口:持久化,重试时还在,连上才清。 */
        val manualPort = AtomicReference<Int?>(prefs.getInt(KEY_MANUAL_PORT, 0).takeIf { it > 0 })
        private val scanner = NioPortScanner()
        private val scan = LocalPortScan(scanner, ::localHosts, { LocalPortScan.parseRange(portRangeText()) })
        private val finder = NsdAdbServiceFinder(app) { FeatureFlags.get(app).bankMode() }
        private val portCache = object : PortCache {
            override fun load() = prefs.getInt("port", 0).takeIf { it > 0 }
            override fun save(port: Int) { prefs.edit().putInt("port", port).apply() }
        }

        override fun paired() = Build.VERSION.SDK_INT >= MIN_SDK && prefs.getBoolean("paired", false)

        override fun setPaired(paired: Boolean) {
            prefs.edit().putBoolean("paired", paired).apply()
        }

        override fun rootStart() = root.rootStart()

        override fun setRootAnswer(answer: SuAnswer?) = root.setStartAnswer(answer)

        override fun requestRootStart(): Boolean {
            root.requestStart()
            return true
        }

        override fun developerOptions(): Boolean? =
            runCatching { DeveloperSettings.developerOptions(app.contentResolver) }.getOrNull()

        override fun selfUpgradeWaitMs(): Long {
            val sinceStale = hub.staleRejectedAt.takeIf { it > 0 }?.let { android.os.SystemClock.elapsedRealtime() - it }
            // Right after an update the old helper may not have tried its handoff yet; only gadget-owned
            // recovery waits for that, everyone else relaunches at once unless a StaleApk refusal was seen.
            val sinceUpdate = if (!com.wangzan101.mika.gadget.GadgetLink.ownsPhoneRecovery(app)) null else runCatching {
                System.currentTimeMillis() - app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime
            }.getOrNull()
            return listOfNotNull(sinceStale, sinceUpdate).filter { it >= 0 }
                .maxOfOrNull { SELF_UPGRADE_WINDOW_MS - it }?.coerceAtLeast(0) ?: 0
        }

        /**
         * 经 su 以 shell 身份起同一个助手:`su 2000 -c '<id -u; 和无线调试同样的命令>'`。先读到 2000(su 答应了、也切到了 shell)
         * 才把口令写进标准输入;交接核对和无线调试起的完全一样(shell 身份、APK、口令、签名指纹)。
         * 交接到了(或超时)再关标准输入,sh 读到结尾就退出;助手在 setsid 另起的会话里,不受影响。
         */
        override suspend fun launchHelperAsRoot(): SuAnswer? {
            val su = RootShell.su() ?: return null.also { root.suGone() }
            val command = HelperHandoff.rootCommand(app.applicationInfo.sourceDir, app.packageName, Process.myUid(), ownCertPin(app))
            val p = RootShell.start(SuProbe.shellArgs(su, command))
            val before = hub.shell.value
            try {
                val uid = try {
                    runInterruptible { RootShell.readUid(p, ROOT_ASK_MS) }
                } catch (e: TimeoutException) {
                    return SuAnswer.NoAnswer
                } catch (e: ExecutionException) {
                    return SuAnswer.Denied
                }
                when (uid) {
                    null -> return SuAnswer.Denied
                    HelperHandoff.SHELL_UID -> Unit
                    else -> return SuAnswer.WrongUid
                }
                p.outputStream.apply {
                    write(HelperHandoff.stdinLine(hub.issueLaunchNonce()))
                    flush()
                }
                withTimeoutOrNull(HANDOFF_WAIT_MS) { hub.shell.first { s -> s != null && s !== before } }
                return SuAnswer.Granted
            } finally {
                runCatching { p.outputStream.close() }
                if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroy()
            }
        }

        override fun usbStarted() = prefs.getBoolean("usbStarted", false)

        override fun setUsbStarted(on: Boolean) {
            prefs.edit().putBoolean("usbStarted", on).apply()
        }

        // 这一项没写过时读出 null:看不清就不拦着
        override fun wirelessDebugging(): Boolean? =
            Settings.Global.getString(app.contentResolver, DeveloperSettings.ADB_WIFI_ENABLED)?.let { it == "1" }

        override fun wifiConnected(): Boolean = runCatching {
            val cm = app.getSystemService(ConnectivityManager::class.java)
            @Suppress("DEPRECATION")
            cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        }.getOrDefault(true)

        override suspend fun findPairingPort(timeoutMs: Long): Int? =
            finder.findPorts(AdbServiceTypes.PAIRING, timeoutMs).firstOrNull()
                .also { Log.i(PAIRING_TAG, if (it != null) "found the pairing window on port $it" else "no pairing window within $timeoutMs ms") }

        override fun pair(port: Int, code: String) {
            AdbPairing(AndroidAdb.tls(AndroidAdb.pairingIdentity(app))).pair(LOCALHOST, port, code)
        }

        override suspend fun launchHelper() {
            launchStage("preparing")
            val tls = AndroidAdb.tls(AndroidAdb.identity(app))
            // 助手每次交接前都核对 Mika 的签名
            val command = HelperHandoff.command(app.applicationInfo.sourceDir, app.packageName, Process.myUid(), ownCertPin(app))
            launchStage("adb_connecting")
            val connection = connect(tls)
            launchStage("adb_connected")
            // Off unless the owner turns it on: open the local tcp port while there is a way in, so the helper comes
            // back over 127.0.0.1 after any adbd restart, with no Wi-Fi, until the next reboot (the port does not survive
            // one: both adb tcp port properties come back empty, and shell may not set them). Off by default because
            // adbd then listens on every interface, Wi-Fi and mobile data included.
            // Opening restarts adbd, which ends this connection, so the launch itself is left to the next attempt:
            // the engine tries the port first and, if it refuses us (its key trust is adbd's own, not the wireless
            // pairing), comes back here.
            if (localPortAutoOpen() && localPortEnabled() && !localPortListening() && openLocalPort(connection)) {
                runCatching { connection.close() }
                throw AdbConnectionException(AdbConnectionException.Reason.CONNECT_FAILED, "opened the local adb port; retrying through it")
            }
            startHelper(connection, command)
        }

        /** Runs the helper command on [connection], writes the launch nonce, waits for the handoff, then closes. */
        private suspend fun startHelper(connection: AdbConnection, command: String) {
            // 流开着 sh 就一直等;交接到了(或超时)再关,交接结果仍由引擎从 HelperHub 判断
            val before = hub.shell.value
            connection.use {
                val stream = it.exec(command)
                launchStage("exec_opened")
                stream.write(HelperHandoff.stdinLine(hub.issueLaunchNonce()))
                launchStage("launch_nonce_written")
                val handedOff = withTimeoutOrNull(HANDOFF_WAIT_MS) { hub.shell.first { s -> s != null && s !== before } }
                launchStage(if (handedOff != null) "handoff_received" else "handoff_timeout")
            }
        }

        /** Use the local adb port when it is open (someone ran `adb tcpip 5555`): on by default, opens nothing. */
        override fun localPortEnabled() = Build.VERSION.SDK_INT >= MIN_SDK && prefs.getBoolean(KEY_LOCAL_PORT, true)

        /** Open the local adb port by itself from a wireless-debugging connection: off by default (see [launchHelper]). */
        private fun localPortAutoOpen() = prefs.getBoolean(KEY_LOCAL_PORT_AUTO_OPEN, false)

        override suspend fun launchHelperOverLocalPort(): Boolean {
            // Probe first: a closed port must not spend the key-offer window, and this is the common case while the
            // watchdog polls (after every boot, until `adb tcpip 5555` is run again).
            if (!localPortListening()) {
                launchStage("local_port_closed")
                return false
            }
            launchStage("local_port_connecting")
            val tls = AndroidAdb.tls(AndroidAdb.identity(app))
            val command = HelperHandoff.command(app.applicationInfo.sourceDir, app.packageName, Process.myUid(), ownCertPin(app))
            val connection = try {
                AdbConnection.open(LOCALHOST, LOCAL_ADB_PORT, tls, offerKeyMs = keyOfferWindowMs())
            } catch (e: AdbConnectionException) {
                if (e.reason == AdbConnectionException.Reason.CONNECT_FAILED) {
                    launchStage("local_port_closed")
                    return false
                }
                launchStage("local_port_refused")
                throw e
            }
            launchStage("local_port_connected")
            startHelper(connection, command)
            return true
        }

        /** Something accepts connections on 127.0.0.1:[LOCAL_ADB_PORT] (adbd in tcp mode). */
        private fun localPortListening(): Boolean = runCatching {
            Socket().use { it.connect(InetSocketAddress(LOCALHOST, LOCAL_ADB_PORT), LOCAL_PROBE_MS) }
            true
        }.getOrDefault(false)

        /** Asks adbd for `tcpip:<port>` and waits for it to come back listening there. */
        private suspend fun openLocalPort(connection: AdbConnection): Boolean {
            launchStage("local_port_opening")
            val reply = runCatching { connection.open("tcpip:$LOCAL_ADB_PORT").readText().trim() }.getOrElse {
                Log.w(PAIRING_TAG, "tcpip:$LOCAL_ADB_PORT refused", it)
                launchStage("local_port_open_failed")
                return false
            }
            Log.i(PAIRING_TAG, "tcpip:$LOCAL_ADB_PORT -> $reply")
            val up = withTimeoutOrNull(LOCAL_PORT_UP_MS) {
                while (!localPortListening()) delay(250)
                true
            } == true
            launchStage(if (up) "local_port_open" else "local_port_open_timeout")
            return up
        }

        /**
         * How long to wait for "Allow debugging?" when the phone does not know Mika's key on the tcp port yet. The dialog
         * is shown at most once per [KEY_OFFER_EVERY_MS]; in between an unknown key fails at once (no dialog storm
         * while the watchdog retries). Whether the dialog outlives our disconnect varies by system, so the gap stays
         * short enough that a missed dialog gets another chance soon.
         */
        private fun keyOfferWindowMs(): Int {
            val now = System.currentTimeMillis()
            val last = prefs.getLong(KEY_LAST_KEY_OFFER, 0)
            if (now - last in 0 until KEY_OFFER_EVERY_MS) return 0
            prefs.edit().putLong(KEY_LAST_KEY_OFFER, now).apply()
            return KEY_OFFER_WAIT_MS
        }

        fun rememberManualPort(port: Int) {
            manualPort.set(port)
            prefs.edit()
                .putInt(KEY_MANUAL_PORT, port)
                .putLong(KEY_MANUAL_PORT_AT, System.currentTimeMillis())
                .putString(KEY_MANUAL_PORT_NETWORK, networkFingerprint())
                .apply()
        }

        private fun clearManualPort() {
            manualPort.set(null)
            prefs.edit().remove(KEY_MANUAL_PORT).remove(KEY_MANUAL_PORT_AT)
                .remove(KEY_MANUAL_PORT_NETWORK).apply()
        }

        /**
         * The typed port only counts while fresh (30 min) and on the same
         * Wi-Fi: wireless debugging changes port every toggle, and a stale
         * manual port must not shadow discovery/scan. Expired = cleared.
         */
        private fun currentManualPort(): Int? {
            val port = manualPort.get() ?: return null
            val valid = ManualPortPolicy.isValid(
                savedAtMs = prefs.getLong(KEY_MANUAL_PORT_AT, 0),
                nowMs = System.currentTimeMillis(),
                savedNetwork = prefs.getString(KEY_MANUAL_PORT_NETWORK, null),
                currentNetwork = networkFingerprint(),
            )
            if (!valid) {
                clearManualPort()
                return null
            }
            return port
        }

        /** Current Wi-Fi IPv4 as the network fingerprint for the manual port. */
        private fun networkFingerprint(): String? =
            localHosts().firstOrNull { ':' !in it && !it.startsWith("127.") }

        suspend fun connect(tls: AdbTls = AndroidAdb.tls(AndroidAdb.identity(app))): AdbConnection =
            AdbConnectPort(
                ::tlsPort, finder, portCache, report = candidates, scan = scan,
                // 手动端口不消费:重试时还在,连上才清。每个候选在 Wi-Fi IPv4/IPv6 和回环上都试。
                manual = { currentManualPort() }, scanning = scanning,
                hosts = ::localHosts,
                screen = { ScreenConnectEndpoint.current(app) },
                // Unconfirmed candidates are probed (CNXN -> STLS) before the
                // key is offered; mDNS/scan candidates arrive pre-probed.
                probe = { host, port -> scanner.speaksAdbTls(host, port, PROBE_TIMEOUT_MS) },
            ).connect { host, port -> AdbConnection.open(host, port, tls, timeoutMs = CONNECT_TIMEOUT_MS) }
                .also { clearManualPort() }

        /** 本机地址:Wi-Fi IPv4、Wi-Fi IPv6 在前,回环最后。adbd 可能只绑其中一个,每个候选都试。 */
        private fun localHosts(): List<String> {
            val wifi = runCatching {
                val cm = app.getSystemService(ConnectivityManager::class.java)
                @Suppress("DEPRECATION")
                cm.allNetworks.filter { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
                    .flatMap { cm.getLinkProperties(it)?.linkAddresses.orEmpty() }
                    .map { it.address }
                    .filter { !it.isLoopbackAddress }
                    .sortedBy { if (it is Inet4Address) 0 else 1 }
                    .mapNotNull { it.hostAddress }
            }.getOrDefault(emptyList())
            val v4 = wifi.firstOrNull { ':' !in it }
            val v6 = wifi.firstOrNull { ':' in it }
            return listOfNotNull(v4, v6, LOCALHOST).distinct()
        }

        /** 系统分配临时端口的范围;有的系统不让 App 读,读不到就扫默认的一段。 */
        private fun portRangeText(): String? = runCatching { File(PORT_RANGE_FILE).readText() }.getOrNull()

        override fun stopHelper() {
            // destroy 会让助手进程当场退出,这一调用多半以 DeadObjectException 结束
            runCatching { hub.shell.value?.destroy() }
        }

        override fun forget() {
            root.turnOffStart()
            // Build 66: a forgotten key must not come back with a later reinstall.
            runCatching { hub.shell.value?.clearAdbKeyCopy() }
            hub.forget()
            AndroidAdb.forget(app)
            prefs.edit().remove("port").remove(KEY_MANUAL_PORT).remove(KEY_MANUAL_PORT_AT).remove(KEY_MANUAL_PORT_NETWORK).apply()
            manualPort.set(null)
        }

        @SuppressLint("PrivateApi")
        private fun tlsPort(): Int? = runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
                .invoke(null, TLS_PORT_PROPERTY) as String?
        }.getOrNull()?.trim()?.toIntOrNull()
    }

    companion object {
        /** 内置助手从安卓 12 起启用;旧系统使用不带较新屏幕标志的兼容路径。 */
        const val MIN_SDK = Build.VERSION_CODES.S
        private const val PREFS = "builtin_shell"
        /** 和配对其余几处(PairingCoordinator、PairingCodeReader)用同一个,按它一条命令就能看完配对经过。 */
        private const val PAIRING_TAG = "MikaPairing"
        /** 安卓原版 adbd 把无线调试的连接端口写在这个系统属性里;读不到时靠缓存、mDNS、扫本机端口和用户填的端口。 */
        private const val TLS_PORT_PROPERTY = "service.adb.tls.port"
        private const val LOCALHOST = AdbConnectPort.LOCALHOST
        private const val PORT_RANGE_FILE = "/proc/sys/net/ipv4/ip_local_port_range"
        private const val HANDOFF_WAIT_MS = 15_000L
        /** adbd's tcp port on this phone (`adb tcpip`); the same number the PC command uses. */
        const val LOCAL_ADB_PORT = 5555
        private const val KEY_LOCAL_PORT = "localPort"
        private const val KEY_MANUAL_PORT = "manualPort"
        private const val KEY_MANUAL_PORT_AT = "manualPortAt"
        private const val KEY_MANUAL_PORT_NETWORK = "manualPortNetwork"
        private const val PROBE_TIMEOUT_MS = 450
        private const val CONNECT_TIMEOUT_MS = 3_000

        /** Build 66: the wireless-paired flag carried with the adb key (see AdbKeyCarry). */
        fun pairedFlag(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("paired", false)

        /** Build 66: an adopted reinstall whose saved key was paired is paired again (adbd still trusts that key). */
        fun markPaired(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("paired", true).commit()
        }
        private const val KEY_LOCAL_PORT_AUTO_OPEN = "localPortAutoOpen"
        private const val KEY_LAST_KEY_OFFER = "localPortKeyOfferedAt"
        private const val LOCAL_PROBE_MS = 300
        private const val LOCAL_PORT_UP_MS = 15_000L
        private const val KEY_OFFER_WAIT_MS = 60_000
        private const val KEY_OFFER_EVERY_MS = 10 * 60_000L
        /** After an update or a StaleApk refusal, how long the old helper gets to start its successor. */
        private const val SELF_UPGRADE_WINDOW_MS = 20_000L
        /** 看门狗经 su 起助手时等 su 回话(授权过的马上回;要弹授权框时给用户一点时间)。 */
        private const val ROOT_ASK_MS = 45_000L
    }
}
