package com.wangzan101.mika.cap.phone.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LaunchFailureCodesTest {
    @Test fun ownPageLeakAndUnknownAreDoNotRetry() {
        assertEquals("leaked_to_main_do_not_retry", LaunchFailureCodes.of(ShellService.START_LEAKED_TO_MAIN))
        assertEquals("launch_unknown_do_not_retry", LaunchFailureCodes.of(ShellService.START_LAUNCH_UNKNOWN))
        assertEquals("target_on_main_do_not_retry", LaunchFailureCodes.of(ShellService.START_TARGET_ON_MAIN))
        assertEquals("app_in_use_by_user", LaunchFailureCodes.of(ShellService.START_IN_USE_ON_MAIN))
        assertFalse(LaunchFailureCodes.of(ShellService.START_LEAKED_TO_MAIN).contains("launch_failed"))
    }
}
