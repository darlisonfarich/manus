package com.wangzan101.mika.core.uistate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PressKeysTest {
    @Test fun scopedVolumeReadbackAcceptsAKeyAtItsLimit() {
        assertTrue(PressKeys.volumeVerified(24, PressKeys.VolumeState(15, 15, false), PressKeys.VolumeState(15, 15, false)))
        assertTrue(PressKeys.volumeVerified(25, PressKeys.VolumeState(0, 15, false), PressKeys.VolumeState(0, 15, false)))
        assertTrue(PressKeys.volumeVerified(164, PressKeys.VolumeState(0, 15, true), PressKeys.VolumeState(0, 15, true)))
    }

    @Test fun scopedVolumeAcceptsWhenReadbackIsUnavailable() {
        assertTrue(PressKeys.volumeVerified(24, null, null))
    }

    @Test fun availableVolumeReadbackMustShowExpectedDirection() {
        assertFalse(PressKeys.volumeVerified(24, PressKeys.VolumeState(4, 15, false), PressKeys.VolumeState(3, 15, false)))
        assertFalse(PressKeys.volumeVerified(25, PressKeys.VolumeState(4, 15, false), PressKeys.VolumeState(5, 15, false)))
    }

    @Test fun anyDisplayKeysRemainSeparatelyScoped() {
        assertTrue(PressKeys.resolve("KEYCODE_ENTER", PressKeys.Scope.VirtualDisplay) == 66)
        assertTrue(PressKeys.resolve("KEYCODE_HOME", PressKeys.Scope.VirtualDisplay) == 3)
        assertTrue(PressKeys.resolve("KEYCODE_POWER", PressKeys.Scope.VirtualDisplay) == null)
    }

    @Test fun injectionFailureHasItsOwnStableErrorAndUnchangedEffectKeepsActionFailed() {
        assertTrue(PressKeys.keyFailure(false, false) == "key_injection_failed")
        assertTrue(PressKeys.keyFailure(true, false) == "action_failed")
        assertTrue(PressKeys.keyFailure(true, true) == null)
    }

    @Test fun scopedKeyWithoutDisplayReadbackSucceedsAfterInjection() {
        assertTrue(PressKeys.scopedKeyFailure(true, null) == null)
    }

    @Test fun mediaPlayPauseAreRealKeysVirtualOnly() {
        assertTrue(PressKeys.resolve("KEYCODE_MEDIA_PLAY", PressKeys.Scope.VirtualDisplay) == 126)
        assertTrue(PressKeys.resolve("KEYCODE_MEDIA_PAUSE", PressKeys.Scope.VirtualDisplay) == 127)
        assertTrue(PressKeys.resolve("127", PressKeys.Scope.VirtualDisplay) == 127)
        assertTrue(PressKeys.resolve("KEYCODE_MEDIA_PAUSE", PressKeys.Scope.AnyDisplay) == null)
        assertTrue(PressKeys.resolve("KEYCODE_NOPE", PressKeys.Scope.VirtualDisplay) == null)
    }

    @Test fun plainAliasesResolveWithScope() {
        val v = PressKeys.Scope.VirtualDisplay
        assertTrue(PressKeys.resolve("home", v) == 3)
        assertTrue(PressKeys.resolve("recents", v) == 187)
        assertTrue(PressKeys.resolve("back", v) == 4)
        assertTrue(PressKeys.resolve("enter", v) == 66)
        assertTrue(PressKeys.resolve("escape", v) == 111)
        assertTrue(PressKeys.resolve("tab", v) == 61)
        assertTrue(PressKeys.resolve(" Home ", v) == 3)
        assertTrue(PressKeys.resolve("RECENTS", v) == 187)
        // Virtual-only aliases stay blocked on any-display; any-display aliases work there.
        assertTrue(PressKeys.resolve("home") == null)
        assertTrue(PressKeys.resolve("recents") == null)
        assertTrue(PressKeys.resolve("back") == 4)
        assertTrue(PressKeys.resolve("power", v) == null)
    }

    @Test fun navigationKeysAreHomeBackRecentsOnly() {
        assertTrue(PressKeys.isNavigationKey(3)); assertTrue(PressKeys.isNavigationKey(4))
        assertTrue(PressKeys.isNavigationKey(187))
        assertFalse(PressKeys.isNavigationKey(24)); assertFalse(PressKeys.isNavigationKey(26))
        assertFalse(PressKeys.isNavigationKey(66))
    }
}
