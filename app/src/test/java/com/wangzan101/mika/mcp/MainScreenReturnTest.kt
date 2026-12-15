package com.wangzan101.mika.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MainScreenReturnTest {
    private var clock = 0L
    private var front: MainScreenReturn.FrontApp? = MainScreenReturn.FrontApp(CHAT)
    private val brought = mutableListOf<MainScreenReturn.FrontApp>()
    private val back = MainScreenReturn(IDLE, { clock }, { front }) { app -> brought += app; front = app; true }

    private fun frontIs(pkg: String, user: Int? = null) { front = MainScreenReturn.FrontApp(pkg, user) }

    @Test fun afterTheWorkTheOwnerIsBackInTheChat() {
        back.touch(SPOTIFY)
        frontIs(SPOTIFY)
        clock += IDLE - 1
        assertNull(back.finish())
        clock += 1
        assertEquals("returned", back.finish())
        assertEquals(listOf(MainScreenReturn.FrontApp(CHAT)), brought)
        assertEquals(MainScreenReturn.FrontApp(CHAT), front)
    }

    @Test fun everyNewStepOnTheMainScreenPostponesTheReturn() {
        back.touch(SPOTIFY); frontIs(SPOTIFY)
        clock += IDLE - 10
        back.touch(null)
        clock += IDLE - 10
        assertNull(back.finish())
        assertEquals(10L, back.dueInMs())
        clock += 10
        assertEquals("returned", back.finish())
    }

    @Test fun stayingWasAskedOrTheScreenIsTheOwnersJob() {
        back.touch(SPOTIFY, stay = true); frontIs(SPOTIFY)
        clock += IDLE
        assertEquals("stay", back.finish())
        assertTrue(brought.isEmpty())
    }

    @Test fun theOwnerWhoWentElsewhereIsLeftThere() {
        back.touch(SPOTIFY); frontIs("com.instagram.android")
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
        back.touch(SPOTIFY); frontIs(SPOTIFY)
        clock += IDLE
        assertEquals("returned", back.finish())
        frontIs("com.whatsapp")
        back.touch("com.google.android.youtube"); frontIs("com.google.android.youtube")
        clock += IDLE
        assertEquals("returned", back.finish())
        assertEquals(listOf(MainScreenReturn.FrontApp(CHAT), MainScreenReturn.FrontApp("com.whatsapp")), brought)
    }

    @Test fun aLongBatchOnTheMainScreenIsNeverCutByTheReturn() {
        // Revisão do PR 52: um lote com screen=main pode passar dos 25 s; a volta conta do fim dele, não do começo.
        back.begin(null)
        frontIs(SPOTIFY)
        clock += IDLE * 3
        assertEquals(IDLE, back.dueInMs())
        assertNull(back.finish())
        assertTrue(brought.isEmpty())
        back.end()
        clock += IDLE - 1
        assertNull(back.finish())
        clock += 1
        assertEquals("returned", back.finish())
        assertEquals(listOf(MainScreenReturn.FrontApp(CHAT)), brought)
    }

    @Test fun twoOverlappingStepsWaitForTheLastOne() {
        back.begin(SPOTIFY); frontIs(SPOTIFY)
        back.begin(null)
        back.end()
        clock += IDLE
        assertNull(back.finish())
        back.end()
        clock += IDLE
        assertEquals("returned", back.finish())
    }

    @Test fun theReturnReopensTheSameCopyTheOwnerWasIn() {
        // Critic, build 78, hole C: the owner was in the copy (u999, Shaun's Muse); the return must bring
        // back that copy, not user 0 (Sam's) — package alone could not tell them apart.
        frontIs(CHAT, 999)
        back.touch(SPOTIFY); frontIs(SPOTIFY, 0)
        clock += IDLE
        assertEquals("returned", back.finish())
        assertEquals(listOf(MainScreenReturn.FrontApp(CHAT, 999)), brought)
    }

    @Test fun theOwnerMovingToTheOtherCopyIsLeftThere() {
        frontIs(CHAT, 999)
        back.touch(SPOTIFY); frontIs(SPOTIFY, 0)
        back.end() // worked = Spotify u0, read from the front
        frontIs(CHAT, 0) // the owner went to the normal version himself
        clock += IDLE
        assertEquals("user_moved", back.finish())
        assertTrue(brought.isEmpty())
    }

    private companion object {
        const val IDLE = 25_000L
        const val CHAT = "com.muse.chat"
        const val SPOTIFY = "com.spotify.music"
    }
}
