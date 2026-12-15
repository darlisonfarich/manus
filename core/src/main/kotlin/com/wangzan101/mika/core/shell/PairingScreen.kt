package com.wangzan101.mika.core.shell

import com.wangzan101.mika.core.adb.AdbEndpoint

/** 从系统配对窗口上读到的配对码和端口;没读到或有歧义时为 null。 */
data class PairingScreenReading(val code: String?, val port: Int?, val host: String? = null)

/** 用读到的码去配对;[port] 为空时用找到的配对端口。 */
data class PairingAttempt(val code: String, val port: Int?)

/**
 * 从一个窗口的全部文字里认出配对码和「IP:端口」。只看文字的样子,不靠控件 id、界面语言或某种布局:
 * 配对码是整段文字恰好 6 位数字(中间可以有空格);端口取「IPv4:端口」或「[IPv6]:端口」里冒号后的数字。
 * 同一窗口里出现两个不同的码或端口就当没读到,宁可退回让用户手动填。
 */
object PairingScreen {
    private val CODE = Regex("""\d{6}""")
    private val IPV4_PORT = Regex("""(?<![\w.:])(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3}):(\d{1,5})(?![\w.:])""")
    private val IPV6_PORT = Regex("""\[([0-9A-Fa-f]*:[0-9A-Fa-f:.]*(?:%[\w.]+)?)]:(\d{1,5})(?![\w.:])""")

    fun read(texts: List<String>): PairingScreenReading {
        val codes = texts.mapNotNull { t -> t.filterNot { it.isWhitespace() }.takeIf { CODE.matches(it) } }.toSet()
        val endpoints = texts.flatMap(::endpoints).toSet()
        val single = endpoints.singleOrNull()
        return PairingScreenReading(codes.singleOrNull(), single?.second, single?.first)
    }

    /** 文字里的「IP:端口」连接端点(无线调试主页显示的那个);host 和端口一起给,连接时不用猜地址。 */
    private fun endpoints(text: String): List<Pair<String, Int>> {
        val v4 = IPV4_PORT.findAll(text)
            .filter { m -> (1..4).all { m.groupValues[it].toInt() <= 255 } }
            .map { "${it.groupValues[1]}.${it.groupValues[2]}.${it.groupValues[3]}.${it.groupValues[4]}" to it.groupValues[5] }
        val v6 = IPV6_PORT.findAll(text).map { it.groupValues[1] to it.groupValues[2] }
        return (v4 + v6).mapNotNull { (host, p) -> p.toIntOrNull()?.takeIf { it in 1..65535 }?.let { host to it } }.toList()
    }

    /**
     * Screen connect endpoint, only from a window WITHOUT a pairing code:
     * a window showing a code is the pairing dialog, and its IP:port is the
     * pairing port, not the connect port. The wireless-debugging home page
     * (no code) shows the real connect endpoint.
     */
    fun connectEndpoint(reading: PairingScreenReading): AdbEndpoint? {
        if (reading.code != null) return null
        val host = reading.host ?: return null
        val port = reading.port?.takeIf { it in 1..65535 } ?: return null
        return AdbEndpoint(host, port)
    }

    /**
     * 该不该拿读到的码去配对:有码、有端口(屏上读到,或已找到配对窗口)、这个码没试过,
     * 而且助手正等着配对(不在配对中、没有已经好了)。码不对时同一个码不会再试,等配对窗口换新码。
     */
    fun attempt(reading: PairingScreenReading, portFound: Boolean, status: BuiltinShellStatus, tried: Set<String>): PairingAttempt? {
        val code = reading.code ?: return null
        if (code in tried) return null
        if (reading.port == null && !portFound) return null
        val waiting = when (status) {
            BuiltinShellStatus.NotPaired, BuiltinShellStatus.WirelessDebuggingOff -> true
            is BuiltinShellStatus.Failed -> status.reason.duringPairing || status.fix == BuiltinShellFix.RePair
            BuiltinShellStatus.Connecting, BuiltinShellStatus.Running -> false
        }
        return if (waiting) PairingAttempt(code, reading.port) else null
    }
}
