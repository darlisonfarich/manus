package com.wangzan101.mika.mcp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DirectPhonePreflightTest {
    private val asked = mutableListOf<String>()

    private fun first(opening: Boolean, ready: Boolean = true, helper: Boolean = false, screen: String? = "display_capture_unavailable") =
        runBlocking {
            DirectPhonePreflight.first(
                opening = opening,
                notReady = { asked += "phone"; if (ready) null else "needs_user:device_locked" },
                openRefusal = { asked += "helper"; if (helper) null else "helper_absent" },
                screenRefusal = { asked += "screen"; screen },
            )
        }

    @Test fun anOpeningWithoutTheHelperSaysSoEvenOnABlackFrame() {
        // The 19:27 shape: helper dead, black frame cached. The opening must name the helper, not `needs_user`.
        assertEquals("helper_absent", first(opening = true))
        assertEquals(listOf("phone", "helper"), asked)
    }

    @Test fun anythingElseOnABlackFrameIsTheScreenRefusal() {
        assertEquals("display_capture_unavailable", first(opening = false))
        assertEquals(listOf("phone", "screen"), asked)
    }

    @Test fun withTheHelperUpTheScreenStillRefuses() {
        assertEquals("display_capture_unavailable", first(opening = true, helper = true))
        assertEquals("needs_user", first(opening = true, helper = true, screen = "needs_user"))
    }

    @Test fun aLockedPhoneComesFirst() {
        assertEquals("needs_user:device_locked", first(opening = true, ready = false))
        assertEquals(listOf("phone"), asked)
    }

    @Test fun nothingInTheWayIsNull() {
        assertNull(first(opening = true, helper = true, screen = null))
    }
}
