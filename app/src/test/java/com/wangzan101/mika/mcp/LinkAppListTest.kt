package com.wangzan101.mika.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LinkAppListTest {
    private val list = Json.parseToJsonElement("""{"ok":true,"apps":[
        {"package":"com.whatsapp","label":"WhatsApp"},
        {"package":"com.whatsapp","label":"WhatsApp (another copy: Dual apps)","user":999},
        {"package":"com.android.chrome","label":"Chrome"},
        {"package":"com.android.chrome","label":"Chrome (another copy: Dual apps)","user":999},
        {"package":"com.android.calculator","label":"Calculadora","blocked":true}
    ]}""").jsonObject

    private fun apps(o: JsonObject) = (o["apps"] as JsonArray).map { it.jsonObject }
    private fun str(o: JsonObject, k: String) = (o[k] as JsonPrimitive).content

    @Test fun bothVersionsOfAnAppSayWhichIsWhichAndWhichTheAgentUses() {
        val out = apps(LinkAppList.annotate(list, 0) { AgentAppVersions.versionFor(it, emptyMap()) })
        assertEquals("WhatsApp (normal, u0)", str(out[0], "label"))
        assertEquals("0", str(out[0], "user"))
        assertEquals("normal", str(out[0], "profile"))
        assertEquals("false", str(out[0], "agentUses"))
        assertEquals("WhatsApp (cópia, u999)", str(out[1], "label"))
        assertEquals("copy", str(out[1], "profile"))
        assertEquals("true", str(out[1], "agentUses"))
        // Chrome is on its normal version by default.
        assertEquals("true", str(out[2], "agentUses"))
        assertEquals("false", str(out[3], "agentUses"))
    }

    @Test fun anAppWithOneVersionKeepsItsPlainEntry() {
        val calc = apps(LinkAppList.annotate(list, 0) { AgentAppVersion.Normal })[4]
        assertEquals(setOf("package", "label", "blocked"), calc.keys)
        assertFalse("user" in calc)
    }

    @Test fun aFailedOrCopylessListIsLeftAlone() {
        val failed = Json.parseToJsonElement("""{"ok":false,"error":"x"}""").jsonObject
        assertEquals(failed, LinkAppList.annotate(failed, 0) { AgentAppVersion.Copy })
        val plain = Json.parseToJsonElement("""{"ok":true,"apps":[{"package":"a","label":"A"}]}""").jsonObject
        assertEquals(plain, LinkAppList.annotate(plain, 0) { AgentAppVersion.Copy })
    }
}
