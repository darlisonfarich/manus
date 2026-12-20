package com.wangzan101.mika.cap.phone.shell

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeGuardTest {
    @Test fun resolvedAndKnownLaunchersAreProtected() {
        assertTrue(HomeGuard.isHomePackage("com.example.launcher", setOf("com.example.launcher")))
        assertTrue(HomeGuard.isHomePackage("com.miui.home", emptySet())) // PM resolution failed: fallback
        assertFalse(HomeGuard.isHomePackage("com.whatsapp", setOf("com.miui.home")))
        assertFalse(HomeGuard.isHomePackage(null, setOf("com.miui.home")))
    }
    @Test fun homeActivityTypeProtectsEvenUnknownPackage() {
        assertTrue(HomeGuard.isProtectedTask(listOf("com.unknown"), HomeGuard.ACTIVITY_TYPE_HOME, emptySet()))
        assertTrue(HomeGuard.isProtectedTask(listOf("com.whatsapp", "com.miui.home"), 1, emptySet()))
        assertFalse(HomeGuard.isProtectedTask(listOf("com.whatsapp"), 1, setOf("com.miui.home")))
        assertFalse(HomeGuard.isProtectedTask(emptyList(), null, emptySet()))
    }
}
