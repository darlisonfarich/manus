package com.darlisonfarich.gadgetlink.commands

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamConnectTest {
    @Test fun connectingIsNotOk() {
        assertFalse(StreamConnect.ready("connecting"))
        assertFalse(StreamConnect.ready("failed"))
        assertTrue(StreamConnect.ready("streaming"))
        assertTrue(StreamConnect.failed("failed"))
        assertFalse(StreamConnect.failed("connecting"))
    }
}
