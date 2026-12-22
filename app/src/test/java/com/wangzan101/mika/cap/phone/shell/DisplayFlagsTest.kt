package com.wangzan101.mika.cap.phone.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 建虚拟屏的标志:有可信屏权限时和原来完全一样;没有时(有的系统里 shell 没有 ADD_TRUSTED_DISPLAY)
 * 只去掉依赖它的那几项,其余照旧。只有 SecurityException 才值得退回。
 */
class DisplayFlagsTest {
    // DisplayManager.VIRTUAL_DISPLAY_FLAG_*
    private val public = 1 shl 0
    private val ownContentOnly = 1 shl 3
    private val supportsTouch = 1 shl 6
    private val rotatesWithContent = 1 shl 7
    private val destroyContentOnRemoval = 1 shl 8
    private val trusted = 1 shl 10
    private val ownDisplayGroup = 1 shl 11
    private val alwaysUnlocked = 1 shl 12
    private val touchFeedbackDisabled = 1 shl 13
    private val ownFocus = 1 shl 14
    private val stealTopFocusDisabled = 1 shl 16
    private val allowsContentModeSwitch = 1 shl 17

    private val base = public or ownContentOnly or supportsTouch or rotatesWithContent or destroyContentOnRemoval

    @Test fun trustedFlagsOnAndroid14AreUnchanged() {
        assertEquals(
            base or touchFeedbackDisabled or trusted or ownDisplayGroup or alwaysUnlocked or ownFocus or stealTopFocusDisabled,
            ShellService.displayFlags(sdk = 34, trusted = true),
        )
    }

    @Test fun untrustedFlagsOnAndroid14DropOnlyTheTrustedOnes() {
        val flags = ShellService.displayFlags(sdk = 34, trusted = false)
        assertEquals(base or touchFeedbackDisabled, flags)
        // 不能带上的几项
        for (bit in listOf(trusted, ownDisplayGroup, alwaysUnlocked, ownFocus, stealTopFocusDisabled)) {
            assertEquals("flag $bit must be dropped", 0, flags and bit)
        }
        // 不依赖可信屏的照旧留下
        for (bit in listOf(public, ownContentOnly, supportsTouch, rotatesWithContent, destroyContentOnRemoval, touchFeedbackDisabled)) {
            assertEquals("flag $bit must stay", bit, flags and bit)
        }
    }

    @Test fun untrustedFlagsOnAndroid13KeepOnlyTouchFeedbackFromTheVersionSpecificOnes() {
        assertEquals(
            base or touchFeedbackDisabled or trusted or ownDisplayGroup or alwaysUnlocked,
            ShellService.displayFlags(sdk = 33, trusted = true),
        )
        assertEquals(base or touchFeedbackDisabled, ShellService.displayFlags(sdk = 33, trusted = false))
    }

    @Test fun olderSystemsKeepTheBaseFlagsEitherWay() {
        assertEquals(base, ShellService.displayFlags(sdk = 32, trusted = true))
        assertEquals(base, ShellService.displayFlags(sdk = 32, trusted = false))
    }

    @Test fun android17TrustedSwapsOwnContentOnlyForContentModeSwitch() {
        val flags = ShellService.displayFlags(sdk = 37, trusted = true)
        assertEquals(allowsContentModeSwitch, flags and allowsContentModeSwitch)
        assertEquals(0, flags and ownContentOnly)
        assertEquals(trusted, flags and trusted)
        // Untrusted retry on 17: no content-mode-switch (needs TRUSTED), OWN_CONTENT_ONLY stays.
        val untrusted = ShellService.displayFlags(sdk = 37, trusted = false)
        assertEquals(0, untrusted and allowsContentModeSwitch)
        assertEquals(ownContentOnly, untrusted and ownContentOnly)
        // Android 16 trusted: unchanged, no content-mode-switch bit.
        assertEquals(0, ShellService.displayFlags(sdk = 36, trusted = true) and allowsContentModeSwitch)
    }

    @Test fun onlySecurityExceptionGetsTheFallback() {
        assertTrue(ShellService.retryWithoutTrust(SecurityException("no ADD_TRUSTED_DISPLAY")))
        assertFalse(ShellService.retryWithoutTrust(IllegalStateException("create failed")))
        assertFalse(ShellService.retryWithoutTrust(RuntimeException("other")))
        assertFalse(ShellService.retryWithoutTrust(Throwable("other")))
    }
}
