package com.wangzan101.mika.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MainScreenReturnTest {
    private var clock = 0L
    private var front: String? = CHAT
    private val brought = mutableListOf<String>()
    private val back = MainScreenReturn(IDLE, { clock }, { front }) { pkg -> brought += pkg; front = pkg; true }

    @Test fun afterTheWorkTheOwnerIsBackInTheChat() {
        back.touch(SPOTIFY)
        front = SPOTIFY
        clock += IDLE - 1
        assertNull(back.finish())
        clock += 1
        assertEquals("returned", back.finish())
        assertEquals(listOf(CHAT), brought)
        assertEquals(CHAT, front)
    }

    @Test fun everyNewStepOnTheMainScreenPostponesTheReturn() {
        back.touch(SPOTIFY); front = SPOTIFY
        clock += IDLE - 10
        back.touch(null)
        clock += IDLE - 10
        assertNull(back.finish())
        assertEquals(10L, back.dueInMs())
        clock += 10
        assertEquals("returned", back.finish())
    }

    @Test fun stayingWasAskedOrTheScreenIsTheOwnersJob() {
        back.touch(SPOTIFY, stay = true); front = SPOTIFY
        clock += IDLE
        assertEquals("stay", back.finish())
        assertTrue(brought.isEmpty())
    }

    @Test fun theOwnerWhoWentElsewhereIsLeftThere() {
        back.touch(SPOTIFY); front = "com.instagram.android"
        clock += IDLE
        assertEquals("user_moved", back.finish())
        assertTrue(brought.isEmpty())
    }

    @Test fun alreadyBackOrUnknownDoesNothing() {
        back.touch(SPOTIFY)
        clock += IDLE
        assertEquals("already_back", back.finish())
        back.touch(SPOTIFY); front = null
        clock += IDLE
        assertEquals("unknown", back.finish())
        assertTrue(brought.isEmpty())
    }

    @Test fun noFrontKnownNoEpisode() {
        front = null
        back.touch(SPOTIFY)
        assertNull(back.dueInMs())
        assertNull(back.finish())
    }

    @Test fun theNextWorkAfterAReturnStartsFromWhereTheOwnerIsNow() {
        back.touch(SPOTIFY); front = SPOTIFY
        clock += IDLE
        assertEquals("returned", back.finish())
        front = "com.whatsapp"
        back.touch("com.google.android.youtube"); front = "com.google.android.youtube"
        clock += IDLE
        assertEquals("returned", back.finish())
        assertEquals(listOf(CHAT, "com.whatsapp"), brought)
    }

    @Test fun aLongBatchOnTheMainScreenIsNeverCutByTheReturn() {
        // Revisão do PR 52: um lote com screen=main pode passar dos 25 s; a volta conta do fim dele, não do começo.
        back.begin(null)
        front = SPOTIFY
        clock += IDLE * 3
        assertEquals(IDLE, back.dueInMs())
        assertNull(back.finish())
        assertTrue(brought.isEmpty())
        back.end()
        clock += IDLE - 1
        assertNull(back.finish())
        clock += 1
        assertEquals("returned", back.finish())
        assertEquals(listOf(CHAT), brought)
    }

    @Test fun twoOverlappingStepsWaitForTheLastOne() {
        back.begin(SPOTIFY); front = SPOTIFY
        back.begin(null)
        back.end()
        clock += IDLE
        assertNull(back.finish())
        back.end()
        clock += IDLE
        assertEquals("returned", back.finish())
    }

    private companion object {
        const val IDLE = 25_000L
        const val CHAT = "com.muse.chat"
        const val SPOTIFY = "com.spotify.music"
    }
}
