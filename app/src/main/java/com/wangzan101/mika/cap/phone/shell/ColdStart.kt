package com.wangzan101.mika.cap.phone.shell

/**
 * launch_app cold=true 时能不能结束进程。结束进程会连带清掉这个 App 在任何屏上的状态,
 * 所以只要它在 Mika 的屏以外还有任务(哪怕在后台)、或用户正在主屏用它(可见/刚用过/在播),
 * 就不结束,改为普通启动(任务照 [MainScreenClaim] 挪到 Mika 的屏),绝不因在用而拒绝。
 */
enum class ColdStart {
    RESTART, WARM;

    companion object {
        fun decide(taskDisplays: List<Int>, agentDisplay: Int, inUseOnMain: Boolean): ColdStart = when {
            inUseOnMain -> WARM
            taskDisplays.any { it != agentDisplay } -> WARM
            else -> RESTART
        }
    }
}
