package com.wangzan101.mika.core.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Build 71: o parse do `dumpsys media_session`, a rota que responde neste aparelho (o shell não
 * tem MEDIA_CONTENT_CONTROL e a rota Binder lança SecurityException). Sem marcador é falha (null),
 * nunca "nenhuma sessão"; marcador sem sessão é evidência (lista vazia).
 */
class MediaSessionDumpTest {

    private val playingDump = """
        MEDIA SESSION SERVICE (dumpsys media_session)
        1 sessions listeners.
        Sessions Stack - have 2 sessions:
          MediaSessionRecord com.example.music/Example (userId=0)
            ownerPid=1234 ownerUid=10123 userId=0
            package=com.example.music
            launchIntent=Intent { act=android.intent.action.MAIN }
            active=true
            flags=3
            state=PlaybackState {state=3, position=61000, buffered position=0, speed=1.0, updated=987654, actions=822, custom actions=[], active item id=-1, error=null}
            audioAttrs=AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC
            metadata: size=7, description=Sexual Healing, Marvin Gaye, Midnight Love
            queueTitle=null
            queue size=0
          MediaSessionRecord com.example.video/Video (userId=0)
            ownerPid=2345 ownerUid=10124 userId=0
            package=com.example.video
            active=false
            state=PlaybackState {state=2, position=5000, buffered position=0, speed=0.0, updated=900000, actions=514, custom actions=[], active item id=-1, error=null}
            metadata: size=3, description=Um Vídeo Qualquer
        Media button session is com.example.music/Example (userId=0)
        Audio playback (lastly played comes first)
          AudioPlaybackConfiguration piid:5678 uid:10123 type:android.media.AudioTrack
            package=com.example.audioonly
            state=started
    """.trimIndent()

    @Test
    fun playingAndPausedSessionsParseWithTimesAndMetadata() {
        val entries = MediaSessionDump.parse(playingDump)
        assertNotNull(entries)
        assertEquals(2, entries!!.size)
        val playing = entries[0]
        assertEquals("com.example.music", playing.packageName)
        assertEquals(3, playing.state)
        assertEquals(822L, playing.actions)
        assertEquals("Sexual Healing", playing.title)
        assertEquals("Marvin Gaye", playing.artist)
        assertNull(playing.error)
        assertEquals(61_000L, playing.positionMs)
        assertEquals(-1L, playing.durationMs)
        assertEquals(987_654L, playing.updatedAtMs)
        assertEquals(1.0f, playing.speed)
        val paused = entries[1]
        assertEquals("com.example.video", paused.packageName)
        assertEquals(2, paused.state)
        assertEquals(5_000L, paused.positionMs)
        assertEquals(0.0f, paused.speed)
        // description só com título: artista não é inventado.
        assertEquals("Um Vídeo Qualquer", paused.title)
        assertNull(paused.artist)
    }

    @Test
    fun audioPlaybackSectionDoesNotLeakIntoSessions() {
        val entries = MediaSessionDump.parse(playingDump)!!
        assertTrue(entries.none { it.packageName == "com.example.audioonly" })
    }

    @Test
    fun markerWithZeroSessionsIsEmptyEvidence() {
        val dump = """
            MEDIA SESSION SERVICE (dumpsys media_session)
            Sessions Stack - have 0 sessions:
            Media button session is null
            Audio playback (lastly played comes first)
        """.trimIndent()
        val entries = MediaSessionDump.parse(dump)
        assertNotNull(entries)
        assertTrue(entries!!.isEmpty())
        // A variante "Media sessions:" também é marcador, mesmo sem sessão nenhuma.
        assertTrue(MediaSessionDump.parse("Media sessions:\nAudio playback\n")!!.isEmpty())
    }

    @Test
    fun dumpWithoutMarkerIsFailureNotEvidence() {
        assertNull(MediaSessionDump.parse(""))
        assertNull(MediaSessionDump.parse("MEDIA SESSION SERVICE (dumpsys media_session)\n"))
        assertNull(MediaSessionDump.parse("Permission Denial: can't dump media_session"))
        // package= fora da seção de sessões não cria sessão sem o marcador.
        assertNull(MediaSessionDump.parse("Audio playback\n  package=com.example.audioonly\n"))
    }

    @Test
    fun playerErrorIsReadAndNullArtistIsNotInvented() {
        val dump = """
            Sessions Stack - have 1 sessions:
              MediaSessionRecord com.example.player/Player (userId=0)
                package=com.example.player
                state=PlaybackState {state=7, position=-1, buffered position=0, speed=0.0, updated=123, actions=0, custom actions=[], active item id=-1, error=Faça login para usar o player.}
                metadata: size=1, description=null
        """.trimIndent()
        val entry = MediaSessionDump.parse(dump)!!.single()
        assertEquals(7, entry.state)
        assertEquals("Faça login para usar o player.", entry.error)
        assertEquals(-1L, entry.positionMs)
        assertNull(entry.title)
        assertNull(entry.artist)
    }

    @Test
    fun fieldOrderAndSpacingAreTolerated() {
        // Ordem trocada, espaços a mais, erro no meio seguido de campo conhecido, artista null.
        val dump = """
            Media sessions:
                package = com.example.spaced
                metadata: description=  Só Título , null , Álbum
                state = PlaybackState { actions = 42 , error = caiu a rede , updated = 555 , speed = 1.5 , position = 7000 , state = 3 }
        """.trimIndent()
        // package com espaço antes do = não é a linha do bloco; a sessão válida é a de baixo.
        val withPackage = dump.replace("package = com.example.spaced", "package=com.example.spaced")
        val entry = MediaSessionDump.parse(withPackage)!!.single()
        assertEquals("com.example.spaced", entry.packageName)
        assertEquals(3, entry.state)
        assertEquals(42L, entry.actions)
        assertEquals("caiu a rede", entry.error)
        assertEquals(555L, entry.updatedAtMs)
        assertEquals(1.5f, entry.speed)
        assertEquals(7_000L, entry.positionMs)
        assertEquals("Só Título", entry.title)
        assertNull(entry.artist)
    }

    @Test
    fun sessionWithoutPlaybackStateStaysUnknown() {
        val dump = """
            Sessions Stack - have 1 sessions:
              MediaSessionRecord com.example.quiet/Quiet (userId=0)
                package=com.example.quiet
                active=false
        """.trimIndent()
        val entry = MediaSessionDump.parse(dump)!!.single()
        assertEquals(0, entry.state)
        assertEquals(0L, entry.actions)
        assertEquals(-1L, entry.positionMs)
        assertEquals(-1L, entry.durationMs)
        assertEquals(0L, entry.updatedAtMs)
        assertEquals(0f, entry.speed)
        assertNull(entry.title)
        assertNull(entry.error)
    }
}
