package com.wangzan101.mika.mcp

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentAppVersionsTest {
    @Test fun whatsAppAndMuseStartOnTheirCopyAndEveryOtherAppOnItsNormalVersion() {
        assertEquals(AgentAppVersion.Copy, AgentAppVersions.versionFor("com.whatsapp", emptyMap()))
        // Owner, 15/12: the normal Muse on his phone is Sam's, the copy (u999) is Shaun's.
        assertEquals(AgentAppVersion.Copy, AgentAppVersions.versionFor("com.facebook.aura", emptyMap()))
        assertEquals(AgentAppVersion.Normal, AgentAppVersions.versionFor("com.android.chrome", emptyMap()))
    }

    @Test fun aSavedChoiceForMuseWinsOverTheCopyDefault() {
        // DEFAULT_COPY (aura) is only the starting point: a choice the owner saved is the rule.
        assertEquals(
            AgentAppVersion.Normal,
            AgentAppVersions.versionFor("com.facebook.aura", mapOf("com.facebook.aura" to AgentAppVersion.Normal)),
        )
    }

    @Test fun theOwnersChoiceWins() {
        val choices = mapOf("com.whatsapp" to AgentAppVersion.Normal, "com.android.chrome" to AgentAppVersion.Copy)
        assertEquals(AgentAppVersion.Normal, AgentAppVersions.versionFor("com.whatsapp", choices))
        assertEquals(AgentAppVersion.Copy, AgentAppVersions.versionFor("com.android.chrome", choices))
    }

    @Test fun theOldGlobalSwitchKeepsAppsSeenWithACopyOnTheCopy() {
        assertEquals(AgentAppVersion.Copy, AgentAppVersions.versionFor("com.android.chrome", emptyMap(), legacyCopyOnly = true, known = setOf("com.android.chrome")))
        assertEquals(AgentAppVersion.Normal, AgentAppVersions.versionFor("com.android.chrome", emptyMap(), legacyCopyOnly = true, known = emptySet()))
        assertEquals(AgentAppVersion.Normal, AgentAppVersions.versionFor("com.android.chrome", mapOf("com.android.chrome" to AgentAppVersion.Normal), true, setOf("com.android.chrome")))
    }

    @Test fun storedChoicesRoundTripAndBadEntriesAreIgnored() {
        val choices = mapOf("com.whatsapp" to AgentAppVersion.Normal, "org.telegram.messenger" to AgentAppVersion.Copy)
        assertEquals(choices, AgentAppVersions.parse(AgentAppVersions.encode(choices)))
        assertEquals(emptyMap<String, AgentAppVersion>(), AgentAppVersions.parse(setOf("garbage", "=copy", "x=maybe")))
        assertEquals(emptyMap<String, AgentAppVersion>(), AgentAppVersions.parse(null))
    }
}
