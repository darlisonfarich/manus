package com.wangzan101.mika.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentAppCloseTest {
    private fun args(text: String) = Json.parseToJsonElement(text).jsonObject
    private val music = "app.morphe.android.apps.youtube.music"

    @Test fun theAppToCloseIsAPackageWithAnOptionalUser() {
        assertEquals(AgentAppClose.Plan(music, null, false), AgentAppClose.parse(args("""{"package":"$music","request_id":"abcdefgh"}""")))
        assertEquals(AgentAppClose.Plan("com.whatsapp", 999, true),
            AgentAppClose.parse(args("""{"package":"com.whatsapp","user":999,"force_stop":true}""")))
        assertNull(AgentAppClose.parse(args("""{}""")))
        assertNull(AgentAppClose.parse(args("""{"package":"YT Music"}""")))
        assertNull(AgentAppClose.parse(args("""{"package":"com.whatsapp","user":"999"}""")))
        assertNull(AgentAppClose.parse(args("""{"package":"com.whatsapp","user":-1}""")))
        assertNull(AgentAppClose.parse(args("""{"package":"com.whatsapp","force_stop":"yes"}""")))
    }

    @Test fun onlyAnAppStillPlayingIsForceStoppedUnlessAsked() {
        val plan = AgentAppClose.Plan(music, null, false)
        assertTrue(AgentAppClose.wantsForceStop(plan, AgentAppClose.PLAYING))
        assertFalse(AgentAppClose.wantsForceStop(plan, AgentAppClose.NOT_PLAYING_NOW))
        assertFalse(AgentAppClose.wantsForceStop(plan, -1)) // unreadable: nothing stopped on a guess
        assertTrue(AgentAppClose.wantsForceStop(plan.copy(forceStop = true), AgentAppClose.NOT_PLAYING_NOW))
    }

    @Test fun theSoundIsReportedOnlyAsTheReadsShowIt() {
        assertEquals(AgentAppClose.Media.NOT_PLAYING, AgentAppClose.media(0, null, null))
        assertEquals(AgentAppClose.Media.UNKNOWN, AgentAppClose.media(-1, null, null))
        assertEquals(AgentAppClose.Media.STOPPED, AgentAppClose.media(1, AgentAppClose.FORCE_STOP_DONE, 0))
        // Force-stop said done and nothing could read after it: stopped by the system's own word.
        assertEquals(AgentAppClose.Media.STOPPED, AgentAppClose.media(1, AgentAppClose.FORCE_STOP_DONE, -1))
        assertEquals(AgentAppClose.Media.STILL_PLAYING, AgentAppClose.media(1, AgentAppClose.FORCE_STOP_DONE, 1))
        // Refused because the owner has it open on the main screen: it still plays, and the answer says why.
        assertEquals(AgentAppClose.Media.STILL_PLAYING, AgentAppClose.media(1, AgentAppClose.FORCE_STOP_ON_MAIN, -1))
        assertEquals("app_on_main_screen", AgentAppClose.forceStopRefusal(AgentAppClose.FORCE_STOP_ON_MAIN))
        assertEquals("not_an_app_to_stop", AgentAppClose.forceStopRefusal(AgentAppClose.FORCE_STOP_NOT_ALLOWED))
        assertNull(AgentAppClose.forceStopRefusal(AgentAppClose.FORCE_STOP_DONE))
        assertEquals("app_reopened", AgentAppClose.forceStopRefusal(AgentAppClose.FORCE_STOP_REOPENED))
        assertEquals(AgentAppClose.Media.STILL_PLAYING, AgentAppClose.media(1, AgentAppClose.FORCE_STOP_REOPENED, 1))
        assertNull(AgentAppClose.forceStopRefusal(null))
    }

    @Test fun theAnswerNamesTheAppAndTheWindowsLeft() {
        // The owner's test of 06/12: YT Music, YouTube and the calculator; only YT Music closes, the session stays.
        val plan = AgentAppClose.Plan(music, null, false)
        val a = AgentAppClose.answer(plan, 1, false, AgentAppClose.Media.STOPPED, AgentAppClose.FORCE_STOP_DONE,
            listOf("app.morphe.android.youtube" to null, "com.miui.calculator" to null), mainUnchanged = true)
        assertEquals(JsonPrimitive(true), a["ok"])
        assertEquals(JsonPrimitive(true), a["closed"])
        assertEquals(music, a["package"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(true), a["verified"])
        assertEquals("stopped", a["media"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(true), a["forceStopped"])
        assertEquals(JsonPrimitive(true), a["active"])
        assertEquals(JsonPrimitive(true), a["mainScreenUnchanged"])
        assertEquals(listOf("app.morphe.android.youtube", "com.miui.calculator"),
            a["agentWindows"]!!.jsonArray.map { it.jsonObject["package"]!!.jsonPrimitive.content })
        assertFalse("user" in a)
        assertFalse("forceStopRefused" in a)
    }

    @Test fun anAppStillOnAWindowIsAnErrorNotAClose() {
        val a = AgentAppClose.answer(AgentAppClose.Plan("com.whatsapp", 999, false), 0, true, AgentAppClose.Media.NOT_PLAYING, null,
            emptyList(), mainUnchanged = null)
        assertEquals(JsonPrimitive(false), a["ok"])
        assertEquals(AgentAppClose.APP_NOT_CLOSED, a["error"]!!.jsonPrimitive.content)
        assertFalse("closed" in a)
    }

    @Test fun withoutTheHelperNothingIsClaimed() {
        val a = AgentAppClose.answer(AgentAppClose.Plan("com.miui.calculator", null, false), null, null, AgentAppClose.Media.UNKNOWN,
            null, emptyList(), mainUnchanged = null)
        assertEquals(JsonPrimitive(false), a["verified"])
        assertEquals("unknown", a["media"]!!.jsonPrimitive.content)
        assertFalse("tasksClosed" in a)
        assertFalse("mainScreenUnchanged" in a)
    }

    @Test fun helperFailedIsNotACloseAndRetriesOnce() {
        assertEquals(AgentAppClose.HelperClose.NO_HELPER, AgentAppClose.helperClose(false, null, null, null, 0))
        assertEquals(AgentAppClose.HelperClose.CLOSED, AgentAppClose.helperClose(true, 1, 0, null, 0))
        assertEquals(AgentAppClose.HelperClose.RETRY, AgentAppClose.helperClose(true, 0, 1, null, 0))
        assertEquals(AgentAppClose.HelperClose.FAILED, AgentAppClose.helperClose(true, 0, 1, null, 1))
        assertEquals(AgentAppClose.HelperClose.FAILED, AgentAppClose.helperClose(true, null, null, "SecurityException", 1))
        val a = AgentAppClose.answer(AgentAppClose.Plan(music, null, false), 0, false, AgentAppClose.Media.NOT_PLAYING, null,
            listOf(music to 0), mainUnchanged = true, tasksFailed = 1)
        assertEquals(JsonPrimitive(false), a["ok"])
        assertEquals(AgentAppClose.APP_NOT_CLOSED, a["error"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(1), a["tasksFailed"])
        assertFalse("closed" in a)
    }

    @Test fun taskLeftPollsBrieflyBeforeDeclaringLeft() {
        val reads = ArrayDeque(listOf<Boolean?>(true, true, false))
        assertEquals(false, AgentAppClose.pollTaskLeft { reads.removeFirst() })
        assertEquals(true, AgentAppClose.pollTaskLeft(attempts = 2) { true })
        assertNull(AgentAppClose.pollTaskLeft(attempts = 2) { null })
    }
}
