package com.darlisonfarich.gadgetlink.commands

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GadgetVirtualLeakTest {
    @Test fun behindOnMainOrA11yOrNewRecentsIsLeak() {
        assertTrue(GadgetVirtualLeak.leaked(onMain = true, a11yHasPackage = false, inRecents = false, recentsBefore = false))
        assertTrue(GadgetVirtualLeak.leaked(onMain = false, a11yHasPackage = true, inRecents = false, recentsBefore = false))
        assertTrue(GadgetVirtualLeak.leaked(onMain = false, a11yHasPackage = false, inRecents = true, recentsBefore = false))
        assertTrue(GadgetVirtualLeak.leaked(onMain = false, a11yHasPackage = false, inRecents = true, recentsBefore = null))
    }

    @Test fun preexistingRecentsCardAloneIsNotANewLeak() {
        assertFalse(GadgetVirtualLeak.leaked(onMain = false, a11yHasPackage = false, inRecents = true, recentsBefore = true))
        assertFalse(GadgetVirtualLeak.leaked(onMain = false, a11yHasPackage = false, inRecents = false, recentsBefore = false))
    }
}
