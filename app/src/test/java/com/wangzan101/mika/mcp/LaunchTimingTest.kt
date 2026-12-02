package com.wangzan101.mika.mcp

import com.darlisonfarich.gadgetlink.commands.PhoneCatalog
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchTimingTest {
    @Test fun anOpeningIsAnsweredInsideTheMusesTimeForOpenApp() {
        val openApp = PhoneCatalog.stubs().first { it.name == "phone.open_app" }.timeoutMs
        // Queue wait + the launch answer must fit, with a margin for the preflight and the wire.
        assertTrue(AndroidDirectPhoneHost.GADGET_WAIT_MS + AndroidDirectPhoneHost.LAUNCH_ANSWER_MS <= openApp - 3_000L)
        // The work may outlive the answer (it then settles the window itself), never the other way round.
        assertTrue(AndroidDirectPhoneHost.LAUNCH_WORK_CAP_MS >= AndroidDirectPhoneHost.LAUNCH_ANSWER_MS)
        // The device showed openings in a new window passing the old 10 s.
        assertTrue(AndroidDirectPhoneHost.LAUNCH_ANSWER_MS > 10_000L)
    }
}
