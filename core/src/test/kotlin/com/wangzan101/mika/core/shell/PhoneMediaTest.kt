package com.wangzan101.mika.core.shell

import com.wangzan101.mika.core.shell.PhoneMedia.Outcome
import com.wangzan101.mika.core.shell.PhoneMedia.Session
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneMediaTest {
    // As duas sessões que o aparelho tinha às 11:05 de 03/12: o YT Music pausado num funk e o Spotify deslogado.
    private val ytMusic = Session("app.morphe.android.apps.youtube.music", "paused", "Automotivo Abaixo de Zero",
        "Mc Buraga, Mc Gw e DJ Marcos ZL", canSearch = true)
    private val spotify = Session("com.spotify.music", "error", error = "Faça login para usar o Spotify.", canSearch = true)

    @Test fun statesAreFixedWords() {
        assertEquals("playing", PhoneMedia.stateWord(3))
        assertEquals("paused", PhoneMedia.stateWord(2))
        assertEquals("error", PhoneMedia.stateWord(7))
        assertEquals("unknown", PhoneMedia.stateWord(99))
    }

    @Test fun playerTextIsOneShortLine() {
        assertEquals("a b c", PhoneMedia.clean(" a\n b\t\tc "))
        assertNull(PhoneMedia.clean("  "))
        assertNull(PhoneMedia.clean(null))
        val long = PhoneMedia.clean("x".repeat(300))!!
        assertEquals(120, long.length)
        assertTrue(long.endsWith("…"))
    }

    @Test fun theAppAskedForTakesTheSearch() {
        assertEquals("com.spotify.music", PhoneMedia.target(listOf(ytMusic, spotify), "com.spotify.music"))
        assertEquals("com.apple.android.music", PhoneMedia.target(emptyList(), "com.apple.android.music"))
    }

    @Test fun withoutAnAppThePlayingOneThenOneThatSearchesThenTheLastUsed() {
        val playingSpotify = spotify.copy(state = "playing", error = null)
        assertEquals("com.spotify.music", PhoneMedia.target(listOf(ytMusic, playingSpotify), null))
        val noSearch = Session("com.other", "paused")
        assertEquals(ytMusic.packageName, PhoneMedia.target(listOf(noSearch, ytMusic), null))
        assertEquals("com.other", PhoneMedia.target(listOf(noSearch), null))
        assertNull(PhoneMedia.target(emptyList(), null))
    }

    @Test fun aLoggedOutPlayerIsAFailureWithItsOwnMessage() {
        val o = PhoneMedia.outcome("com.spotify.music", null, listOf(ytMusic, spotify), settled = false)
        assertEquals(Outcome.Failed(PhoneMedia.PLAYER_ERROR, "Faça login para usar o Spotify."), o)
    }

    @Test fun anotherSongPlayingIsSuccessAtOnce() {
        val after = ytMusic.copy(state = "playing", title = "Oceano", artist = "Djavan")
        val o = PhoneMedia.outcome(ytMusic.packageName, ytMusic, listOf(after), settled = false)
        assertEquals(Outcome.Playing(after), o)
    }

    @Test fun theSameSongStillPlayingWaitsUntilTheAppHadTimeToSwitch() {
        val before = ytMusic.copy(state = "playing")
        assertEquals(Outcome.Pending("playing"), PhoneMedia.outcome(ytMusic.packageName, before, listOf(before), settled = false))
        assertEquals(Outcome.Playing(before), PhoneMedia.outcome(ytMusic.packageName, before, listOf(before), settled = true))
    }

    @Test fun loadingIsNotPlayingYet() {
        val loading = ytMusic.copy(state = "buffering", title = "Oceano")
        assertEquals(Outcome.Pending("buffering"), PhoneMedia.outcome(ytMusic.packageName, ytMusic, listOf(loading), settled = true))
        assertEquals(Outcome.Pending(null), PhoneMedia.outcome("com.absent", null, listOf(ytMusic), settled = true))
    }

    @Test fun theMuseSeesEveryPlayerWithItsAppNameAndWhoGetsTheKeys() {
        val json = PhoneMedia.json(listOf(ytMusic, spotify)) { if (it == "com.spotify.music") "Spotify" else null }
        assertEquals(2, json.size)
        val first = json[0].jsonObject
        assertEquals("paused", first["state"]!!.jsonPrimitive.content)
        assertEquals("Automotivo Abaixo de Zero", first["title"]!!.jsonPrimitive.content)
        assertEquals("true", first["receivesMediaKeys"]!!.jsonPrimitive.content)
        assertFalse("app" in first)
        val second = json[1].jsonObject
        assertEquals("Spotify", second["app"]!!.jsonPrimitive.content)
        assertEquals("Faça login para usar o Spotify.", second["error"]!!.jsonPrimitive.content)
        assertFalse("receivesMediaKeys" in second)
    }
}
