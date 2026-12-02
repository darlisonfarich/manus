package com.wangzan101.mika.core.tool

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Build 61, speed: the remote agent's session (Gadget Link) throws away the inline screen and the judged effect of an
 * action, so its tools must not spend the reads and the waits that build them. The defaults (Mika's own agent, the MCP
 * bridge) keep them.
 */
class LeanSurfaceTest {
    /** One screen that changes after every action; counts every read and wait the surface asks for. */
    private class CountingScreen : ScreenPort by FakeScreen() {
        var snapshots = 0
        var peeks = 0
        var stableWaits = 0
        var taps = 0
        private fun build(id: String) = ScreenSnapshot(id, "com.x", listOf(
            UiElement("@e1", "button", "Next $taps", 500, 1200, listOf(0, 450, 999, 550), null, true, false, false),
        ), 1080, 2400)
        override suspend fun snapshot(): ScreenSnapshot = build("s${++snapshots}")
        override suspend fun peek(): ScreenSnapshot = build("p${++peeks}")
        override suspend fun waitStable(timeoutMs: Long): Boolean { stableWaits++; return true }
        override suspend fun tapRef(ref: String, snapshotId: String): ActionResult { taps++; return ActionResult.Ok(changed = true) }
    }

    private fun call(name: String, args: String = "{}") = Part.ToolCall("c1", name, args)

    private suspend fun tapOnce(screen: CountingScreen, lean: Boolean): JsonObject {
        val d = if (lean) toolDispatcher(screen, stableRefs = true, inlineScreen = false, adaptiveVision = true, reportEffects = false)
        else toolDispatcher(screen, stableRefs = true, inlineScreen = true)
        val observed = d.execute(call("phone_observe")).content
        val element = observed["elements"]!!.jsonArray.first().jsonObject
        val ref = element["ref"]!!.jsonPrimitive.content
        val snapshotId = observed["snapshotId"]!!.jsonPrimitive.content
        return d.execute(call("phone_tap", """{"ref":"$ref","snapshotId":"$snapshotId"}""")).content
    }

    @Test fun theLinkSessionTapsWithoutReadingTheScreenAgain() = runTest {
        val screen = CountingScreen()
        val result = tapOnce(screen, lean = true)
        assertEquals(JsonPrimitive(true), result["ok"])
        assertEquals(1, screen.taps)
        assertEquals("only the observe read the screen", 1, screen.snapshots)
        assertEquals("no look before the tap, none after it to judge the effect", 0, screen.peeks)
        assertEquals("no settle for an inline screen nobody keeps", 0, screen.stableWaits)
        assertFalse("screen" in result)
        assertFalse("effect" in result)
    }

    @Test fun theDefaultSessionKeepsItsInlineScreenAndEffect() = runTest {
        val screen = CountingScreen()
        val result = tapOnce(screen, lean = false)
        assertEquals(JsonPrimitive(true), result["ok"])
        assertTrue("the inline screen is read again after the tap", screen.snapshots > 1)
        assertTrue("screen" in result)
    }
}
