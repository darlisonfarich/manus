package com.wangzan101.mika.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainScreenRequestedTest {
    private fun json(raw: String) = Json.parseToJsonElement(raw) as JsonObject
    @Test fun screenAndTargetMainBothMeanMainScreen() {
        assertTrue(mainScreenRequested(json("""{"key":"KEYCODE_HOME","screen":"main"}""")))
        assertTrue(mainScreenRequested(json("""{"key":"KEYCODE_HOME","target":"main"}""")))
        assertTrue(mainScreenRequested(json("""{"key":"recents","target":"main"}""")))
        assertFalse(mainScreenRequested(json("""{"key":"KEYCODE_HOME","target":"virtual"}""")))
        assertFalse(mainScreenRequested(json("""{"key":"KEYCODE_HOME"}""")))
        assertTrue(mainScreenRequested(json("""{"key":"home","target":"MAIN"}""")))
    }
}
