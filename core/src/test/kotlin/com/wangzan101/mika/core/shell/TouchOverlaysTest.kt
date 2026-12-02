package com.wangzan101.mika.core.shell

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchOverlaysTest {
    /** A helper that stores the two settings like Settings.System does ("null" until written). */
    private class FakeHelper(var showTouches: String = "1", var pointerLocation: String = "1") {
        val commands = ArrayList<String>()
        var failPut = false
        var ignorePut = false
        var getOutput: String? = null

        fun run(command: String): Pair<Int, String> {
            commands += command
            val parts = command.split(" ")
            return when (parts.getOrNull(1)) {
                "put" -> {
                    if (failPut) return 1 to "Error"
                    if (!ignorePut) when (parts[3]) {
                        "show_touches" -> showTouches = parts[4]
                        "pointer_location" -> pointerLocation = parts[4]
                    }
                    0 to ""
                }
                "get" -> 0 to (getOutput ?: if (parts[3] == "show_touches") "$showTouches\n" else "$pointerLocation\n")
                else -> 127 to "not found"
            }
        }
    }

    private fun args(vararg pairs: Pair<String, Any>) = JsonObject(pairs.associate { (k, v) ->
        k to when (v) {
            is Boolean -> JsonPrimitive(v)
            is Number -> JsonPrimitive(v)
            else -> JsonPrimitive(v.toString())
        }
    })

    private val expected = buildJsonObject { put("ok", true); put("show_touches", false); put("pointer_location", false) }

    @Test fun turnsBothOffAndAnswersWithWhatTheSystemNowHas() {
        val helper = FakeHelper()
        val result = TouchOverlays.run(args("show_touches" to false, "pointer_location" to false), helper::run)
        assertEquals(expected, result)
        assertEquals(
            listOf(
                "settings put system show_touches 0", "settings put system pointer_location 0",
                "settings get system show_touches", "settings get system pointer_location",
            ),
            helper.commands,
        )
    }

    @Test fun onlyTheSettingNamedIsWritten() {
        val helper = FakeHelper(showTouches = "0", pointerLocation = "null")
        val result = TouchOverlays.run(args("show_touches" to true), helper::run)
        assertEquals(buildJsonObject { put("ok", true); put("show_touches", true); put("pointer_location", false) }, result)
        assertEquals(1, helper.commands.count { it.startsWith("settings put") })
    }

    @Test fun withoutArgumentsItOnlyReads() {
        val helper = FakeHelper()
        val result = TouchOverlays.run(JsonObject(emptyMap()), helper::run)
        assertEquals(buildJsonObject { put("ok", true); put("show_touches", true); put("pointer_location", true) }, result)
        assertTrue(helper.commands.none { it.startsWith("settings put") })
    }

    @Test fun anyOtherSettingIsRefusedBeforeTheShell() {
        // USB debugging and every other developer option are out of reach, alone or mixed with an allowed one.
        for (bad in listOf(
            args("adb_enabled" to false),
            args("development_settings_enabled" to false),
            args("show_touches" to false, "adb_enabled" to false),
            args("show_touches" to "0"),
            args("pointer_location" to 0),
            args("show_touches" to "false; settings put global adb_enabled 0"),
        )) {
            val helper = FakeHelper()
            assertEquals(bad.toString(), TouchOverlays.fail("invalid_arguments"), TouchOverlays.run(bad, helper::run))
            assertTrue(bad.toString(), helper.commands.isEmpty())
        }
    }

    @Test fun theRequestIdOfAWriteIsAccepted() {
        val helper = FakeHelper()
        assertEquals(expected, TouchOverlays.run(args("request_id" to "r-1", "show_touches" to false, "pointer_location" to false), helper::run))
    }

    @Test fun withoutTheHelperNothingRuns() {
        assertEquals(TouchOverlays.fail("helper_required"), TouchOverlays.run(args("show_touches" to false)) { null })
    }

    @Test fun aWriteTheSystemRefusedStopsThere() {
        val helper = FakeHelper().apply { failPut = true }
        assertEquals(TouchOverlays.fail("setting_write_failed"), TouchOverlays.run(args("show_touches" to false, "pointer_location" to false), helper::run))
        assertEquals(listOf("settings put system show_touches 0"), helper.commands)
    }

    @Test fun aWriteThatDidNotTakeIsSaid() {
        val helper = FakeHelper().apply { ignorePut = true }
        assertEquals(TouchOverlays.fail("setting_not_applied"), TouchOverlays.run(args("pointer_location" to false), helper::run))
    }

    @Test fun anUnreadableStateIsSaid() {
        val helper = FakeHelper().apply { getOutput = "Exception: denied" }
        assertEquals(TouchOverlays.fail("setting_read_failed"), TouchOverlays.run(JsonObject(emptyMap()), helper::run))
    }

    @Test fun everyCommandEverSentTouchesOnlyTheTwoSettings() {
        val allowed = Regex("settings (put system (show_touches|pointer_location) [01]|get system (show_touches|pointer_location))")
        for (show in listOf(null, true, false)) for (pointer in listOf(null, true, false)) {
            val helper = FakeHelper()
            val pairs = listOfNotNull(show?.let { "show_touches" to it }, pointer?.let { "pointer_location" to it })
            TouchOverlays.run(args(*pairs.toTypedArray()), helper::run)
            assertTrue(helper.commands.toString(), helper.commands.all { allowed.matches(it) })
        }
        assertEquals(listOf("show_touches", "pointer_location"), TouchOverlays.KEYS)
    }

    @Test fun neverWrittenReadsAsOff() {
        assertEquals(false, TouchOverlays.parse("null\n"))
        assertEquals(false, TouchOverlays.parse("0"))
        assertEquals(true, TouchOverlays.parse(" 1 "))
        assertEquals(null, TouchOverlays.parse("2"))
        assertEquals(null, TouchOverlays.parse(null))
    }
}
