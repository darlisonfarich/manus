package com.wangzan101.mika.about

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.test.runTest

class UpdatePolicyTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun productionPackageKeepsUpdates() {
        assertTrue(UpdatePolicy.updatesEnabled(devVariant = false, packageName = "com.darlisonfarich.musemanus"))
    }

    @Test fun devFlagDisablesUpdates() {
        assertFalse(UpdatePolicy.updatesEnabled(devVariant = true, packageName = "com.darlisonfarich.musemanus"))
    }

    @Test fun devPackageSuffixDisablesUpdatesEvenWithoutFlag() {
        assertFalse(UpdatePolicy.updatesEnabled(devVariant = false, packageName = "com.darlisonfarich.musemanus.dev"))
        assertFalse(UpdatePolicy.updatesEnabled(devVariant = true, packageName = "com.darlisonfarich.musemanus.dev"))
    }

    /** Disabled checker performs no check: no state change beyond completing a manual round. */
    @Test fun disabledCheckerNeverChecks() = runTest {
        val c = UpdateChecker(
            tmp.root.resolve("update.json"), "0.1.0",
            releaseApi = "http://127.0.0.1:1/api", // unreachable: any fetch would fail the round
            updatesEnabled = false,
        )
        assertFalse(c.autoCheck())
        c.check(manual = true)
        assertEquals(CheckStatus.Done, c.state.value.status)
        assertEquals(1, c.state.value.manualRounds)
        assertFalse(c.state.value.hasUpdate)
        assertEquals(null, c.state.value.latest)
    }
}
