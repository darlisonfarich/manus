package com.wangzan101.mika.core.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Build 66: the release and '.dev' packages run side by side; each helper keeps its own shell-only copies. */
class HelperStateFilesTest {
    private val release = HelperStateFiles.RELEASE_PACKAGE
    private val dev = "$release.dev"

    @Test fun eachPackageNamesItsOwnFiles() {
        assertEquals("adb-key-com.darlisonfarich.musemanus.bin", HelperStateFiles.adbKey(release))
        assertEquals("adb-key-com.darlisonfarich.musemanus.dev.bin", HelperStateFiles.adbKey(dev))
        assertEquals("link-rescue-com.darlisonfarich.musemanus.json", HelperStateFiles.linkRescue(release))
        assertEquals("link-rescue-com.darlisonfarich.musemanus.dev.json", HelperStateFiles.linkRescue(dev))
    }

    @Test fun aNameThatIsNotAPackageNeverReachesAPath() {
        val bad = listOf(
            null, "", "musemanus", "../x", "com/evil", "com.x/../../y", "com..x", ".com.x", "com.x.", "com.x y",
            "1com.x", "com.1x", "com.x\u0000", "com.x\n", "a." + "b".repeat(300),
        )
        for (name in bad) {
            assertNull(name, HelperStateFiles.adbKey(name))
            assertNull(name, HelperStateFiles.linkRescue(name))
        }
    }

    @Test fun onlyTheReleasePackageReadsTheFixedNamesOfBuilds65And66() {
        assertEquals("adb-key.bin", HelperStateFiles.legacy(release, HelperStateFiles.LEGACY_ADB_KEY))
        assertEquals("link-rescue.json", HelperStateFiles.legacy(release, HelperStateFiles.LEGACY_LINK_RESCUE))
        // The '.dev' build must never read (or clear) the release copy under the old shared name.
        assertNull(HelperStateFiles.legacy(dev, HelperStateFiles.LEGACY_ADB_KEY))
        assertNull(HelperStateFiles.legacy(dev, HelperStateFiles.LEGACY_LINK_RESCUE))
        assertNull(HelperStateFiles.legacy(null, HelperStateFiles.LEGACY_ADB_KEY))
    }
}
