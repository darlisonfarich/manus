package com.wangzan101.mika.cap.phone.setup

import android.content.Context
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.a11y.SystemPickers
import com.wangzan101.mika.core.adb.AdbEndpoint
import com.wangzan101.mika.core.shell.PairingScreen

/**
 * 无障碍读到的无线调试连接端点(IP:端口),给连接当候选来源——不用线、不用用户抄端口。
 * 两个来源:配对时 [PairingCodeReader] 顺手记下的,以及连接当下系统设置页正开着时现读的。
 * 只认系统设置窗口里的文字;端点过期([MAX_AGE_MS])就不用,端口换了宁可没有。
 */
internal object ScreenConnectEndpoint {
    private const val MAX_AGE_MS = 10 * 60_000L
    private const val MAX_NODES = 400

    @Volatile private var seen: AdbEndpoint? = null
    @Volatile private var seenAt: Long = 0

    /** Only code-free windows: a pairing dialog's IP:port is the pairing port. */
    fun record(reading: com.wangzan101.mika.core.shell.PairingScreenReading) {
        val ep = PairingScreen.connectEndpoint(reading) ?: return
        seen = ep
        seenAt = System.currentTimeMillis()
    }

    private fun record(ep: AdbEndpoint) {
        seen = ep
        seenAt = System.currentTimeMillis()
    }

    /** 连接当下要试的屏上端点:先现读设置页(正开着才有),没有再用最近记下的。 */
    fun current(context: Context): AdbEndpoint? {
        readNow(context)?.let {
            record(it)
            return it
        }
        val ep = seen ?: return null
        return ep.takeIf { System.currentTimeMillis() - seenAt in 0..MAX_AGE_MS }
    }

    private fun readNow(context: Context): AdbEndpoint? = runCatching {
        val settings = SystemPickers.settingsPackage(context.packageManager) ?: return null
        val service = ScreenAccessibility.instance.value ?: return null
        service.windowsOn(Display.DEFAULT_DISPLAY).firstNotNullOfOrNull { w ->
            val root = runCatching { w.root }.getOrNull() ?: return@firstNotNullOfOrNull null
            if (root.packageName?.toString() != settings) return@firstNotNullOfOrNull null
            PairingScreen.connectEndpoint(PairingScreen.read(texts(root)))
        }
    }.getOrNull()

    private fun texts(root: AccessibilityNodeInfo): List<String> {
        val out = mutableListOf<String>()
        val queue = ArrayDeque(listOf(root))
        var seenNodes = 0
        while (queue.isNotEmpty() && seenNodes++ < MAX_NODES) {
            val n = queue.removeFirst()
            n.text?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
            for (i in 0 until n.childCount) n.getChild(i)?.let(queue::add)
        }
        return out
    }
}
