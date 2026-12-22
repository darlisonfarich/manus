package com.wangzan101.mika.cap.phone.shell

import com.wangzan101.mika.core.tool.LinkPolicy

/** 外壳服务打开链接前的一项判断,不依赖安卓类,单元测试直接调。 */
internal object ShellLinks {
    /** 链接不允许打开时返回 [ShellService.START_INVALID_LINK],允许为 null。分发器已查过,这里再查一次。 */
    fun refuse(action: String?, uri: String?, pkg: String?): Int? =
        if (LinkPolicy.check(action, uri, pkg) != null) ShellService.START_INVALID_LINK else null
}
