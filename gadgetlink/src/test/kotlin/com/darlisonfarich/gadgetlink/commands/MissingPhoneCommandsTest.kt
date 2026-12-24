package com.darlisonfarich.gadgetlink.commands

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MissingPhoneCommandsTest {
    @Test fun catalogStubsExistForTheThreeMissingCommands() {
        val names = PhoneCatalog.stubs().map { it.name }.toSet()
        assertTrue(names.containsAll(listOf("phone.approval_issue", "phone.device_state", "phone.get_state")))
        val approval = PhoneCatalog.stubs().first { it.name == "phone.approval_issue" }
        assertTrue(approval.writes)
        assertTrue("tool" in approval.required && "arguments" in approval.required)
        assertFalse(PhoneCatalog.stubs().first { it.name == "phone.device_state" }.writes)
        assertFalse(PhoneCatalog.stubs().first { it.name == "phone.get_state" }.writes)
    }
}
