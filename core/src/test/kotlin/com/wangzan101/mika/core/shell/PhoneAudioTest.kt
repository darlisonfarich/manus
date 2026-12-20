package com.wangzan101.mika.core.shell

import com.wangzan101.mika.core.shell.PhoneAudio.Plan
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneAudioTest {
    private fun args(vararg pairs: Pair<String, Any>) = JsonObject(pairs.associate { (k, v) ->
        k to when (v) {
            is Number -> JsonPrimitive(v)
            is Boolean -> JsonPrimitive(v)
            else -> JsonPrimitive(v.toString())
        }
    })

    @Test fun aLevelSetsTheVolumeInOneCall() {
        assertEquals(Plan.SetLevel(35), PhoneAudio.volume(args("level" to 35, "request_id" to "r-0000001")))
        assertEquals(Plan.SetLevel(0), PhoneAudio.volume(args("level" to 0)))
        assertEquals(Plan.SetLevel(100), PhoneAudio.volume(args("level" to 100)))
    }

    @Test fun aDirectionStillMovesOneStep() {
        assertEquals(Plan.Step(PhoneAudio.Direction.UP), PhoneAudio.volume(args("direction" to "up")))
        assertEquals(Plan.Step(PhoneAudio.Direction.DOWN), PhoneAudio.volume(args("direction" to "down")))
        assertEquals(Plan.Step(PhoneAudio.Direction.MUTE), PhoneAudio.volume(args("direction" to "mute")))
    }

    @Test fun exactlyOneOfLevelAndDirection() {
        val bad = Plan.Invalid("invalid_volume")
        assertEquals(bad, PhoneAudio.volume(args()))
        assertEquals(bad, PhoneAudio.volume(args("level" to 30, "direction" to "up")))
        assertEquals(bad, PhoneAudio.volume(args("level" to 101)))
        assertEquals(bad, PhoneAudio.volume(args("level" to -1)))
        assertEquals(bad, PhoneAudio.volume(args("level" to "30")))
        assertEquals(bad, PhoneAudio.volume(args("level" to 30.5)))
        assertEquals(bad, PhoneAudio.volume(args("direction" to "loud")))
    }

    @Test fun mediaActionsMapToTheMediaKeys() {
        assertEquals(Plan.Media(87, "next"), PhoneAudio.media(args("action" to "next")))
        assertEquals(Plan.Media(88, "previous"), PhoneAudio.media(args("action" to "previous")))
        assertEquals(Plan.Media(85, "play_pause"), PhoneAudio.media(args("action" to "play_pause")))
        assertEquals(Plan.Media(86, "stop"), PhoneAudio.media(args("action" to "stop")))
        assertEquals(Plan.Invalid("invalid_media_action"), PhoneAudio.media(args("action" to "eject")))
        assertEquals(Plan.Invalid("invalid_media_action"), PhoneAudio.media(args()))
    }

    @Test fun percentAndIndexRoundTripOverTheDeviceRange() {
        // A stream of 0..15 (stock music) and one with a floor (some devices never go below 1).
        assertEquals(0, PhoneAudio.index(0, 0, 15))
        assertEquals(15, PhoneAudio.index(100, 0, 15))
        assertEquals(8, PhoneAudio.index(50, 0, 15))
        assertEquals(5, PhoneAudio.index(35, 0, 15))
        assertEquals(1, PhoneAudio.index(0, 1, 25))
        assertEquals(25, PhoneAudio.index(100, 1, 25))
        assertEquals(53, PhoneAudio.percent(8, 0, 15))
        assertEquals(100, PhoneAudio.percent(15, 0, 15))
        assertEquals(0, PhoneAudio.percent(1, 1, 25))
        assertEquals(0, PhoneAudio.percent(0, 0, 0))
    }

    @Test fun theJournalKeepsWhatWasAskedOnly() {
        assertEquals("level=35", PhoneAudio.audited(Plan.SetLevel(35)))
        assertEquals("direction=up", PhoneAudio.audited(Plan.Step(PhoneAudio.Direction.UP)))
        assertEquals("action=next", PhoneAudio.audited(Plan.Media(87, "next")))
    }

    @Test fun playSearchCarriesTheQueryAndTheAppAskedFor() {
        assertEquals(Plan.Search("Djavan Oceano", "app.morphe.android.apps.youtube.music"),
            PhoneAudio.media(args("action" to "play_search", "query" to "  Djavan Oceano ", "package" to "app.morphe.android.apps.youtube.music")))
        assertEquals(Plan.Search("lofi", null), PhoneAudio.media(args("action" to "play_search", "query" to "lofi")))
        assertEquals(Plan.Search("lofi", null), PhoneAudio.media(args("action" to "play_search", "query" to "lofi", "package" to " ")))
    }

    @Test fun playSearchRefusesAnEmptyLongOrControlQueryAndABadPackage() {
        assertEquals(Plan.Invalid("invalid_media_query"), PhoneAudio.media(args("action" to "play_search")))
        assertEquals(Plan.Invalid("invalid_media_query"), PhoneAudio.media(args("action" to "play_search", "query" to "  ")))
        assertEquals(Plan.Invalid("invalid_media_query"), PhoneAudio.media(args("action" to "play_search", "query" to "a".repeat(201))))
        assertEquals(Plan.Invalid("invalid_media_query"), PhoneAudio.media(args("action" to "play_search", "query" to "a\nb")))
        assertEquals(Plan.Invalid("invalid_media_query"), PhoneAudio.media(args("action" to "play_search", "query" to 5)))
        assertEquals(Plan.Invalid("invalid_media_package"),
            PhoneAudio.media(args("action" to "play_search", "query" to "x", "package" to "rm -rf /")))
    }

    @Test fun theJournalNeverKeepsTheSearchText() {
        val line = PhoneAudio.audited(Plan.Search("minha musica secreta", "com.spotify.music"))
        assertEquals("action=play_search;package=com.spotify.music", line)
        assertEquals("action=play_search;package=auto", PhoneAudio.audited(Plan.Search("x", null)))
    }

    @org.junit.Test fun build88ShellFallbackVolume() {
        org.junit.Assert.assertEquals("cmd media volume --stream 3 --adj lower",
            PhoneAudio.shellFallback(PhoneAudio.Plan.Step(PhoneAudio.Direction.DOWN), 0, 15))
        org.junit.Assert.assertEquals("cmd media volume --stream 3 --set 8",
            PhoneAudio.shellFallback(PhoneAudio.Plan.SetLevel(50), 0, 15))
        org.junit.Assert.assertNull(PhoneAudio.shellFallback(PhoneAudio.Plan.Invalid("x"), 0, 15))
        org.junit.Assert.assertTrue(PhoneAudio.needsShellFallback("SecurityException"))
        org.junit.Assert.assertFalse(PhoneAudio.needsShellFallback("IllegalArgumentException"))
    }


    @Test fun playAndPauseAreNotToggles() {
        assertEquals(Plan.Media(126, "play"), PhoneAudio.media(args("action" to "play")))
        assertEquals(Plan.Media(127, "pause"), PhoneAudio.media(args("action" to "pause")))
        assertEquals(Plan.Invalid("invalid_media_action"), PhoneAudio.media(args("action" to "bogus")))
    }

}
