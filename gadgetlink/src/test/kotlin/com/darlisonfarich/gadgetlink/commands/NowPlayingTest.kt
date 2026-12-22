package com.darlisonfarich.gadgetlink.commands

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** phone.now_playing (build 70): seleção, extrapolação, parser do fallback e o teto de bytes do fio. */
class NowPlayingTest {

    private fun session(
        pkg: String,
        state: NowPlaying.State,
        updatedAtMs: Long = 0L,
        positionMs: Long? = null,
        durationMs: Long? = null,
        speed: Float = 1f,
        index: Int = 0,
    ) = NowPlaying.Session(pkg, state, positionMs, durationMs, updatedAtMs, speed, index = index)

    @Test fun selectionPrefersAgentWindowThenPlayingThenMostRecent() {
        val ownerPlaying = session("com.owner.music", NowPlaying.State.PLAYING, updatedAtMs = 9_000, index = 0)
        val agentPaused = session("app.agent.music", NowPlaying.State.PAUSED, updatedAtMs = 1_000, index = 1)
        // A janela do agente vence mesmo pausada e mais antiga: é o player que o agente abriu.
        assertEquals(agentPaused, NowPlaying.select(listOf(ownerPlaying, agentPaused), setOf("app.agent.music")))
        // Sem janela do agente: tocando vence pausado mais recente.
        val pausedRecent = session("com.other", NowPlaying.State.PAUSED, updatedAtMs = 99_000, index = 2)
        assertEquals(ownerPlaying, NowPlaying.select(listOf(pausedRecent, ownerPlaying), emptySet()))
        // Ninguém tocando: a atualizada mais recentemente.
        val older = session("com.old", NowPlaying.State.PAUSED, updatedAtMs = 5_000, index = 0)
        val newer = session("com.new", NowPlaying.State.STOPPED, updatedAtMs = 7_000, index = 1)
        assertEquals(newer, NowPlaying.select(listOf(older, newer), emptySet()))
        // Empate sem tempos (ajudante antigo): a ordem do sistema, a primeira é a das teclas de mídia.
        val first = session("com.first", NowPlaying.State.PAUSED, index = 0)
        val second = session("com.second", NowPlaying.State.PAUSED, index = 1)
        assertEquals(first, NowPlaying.select(listOf(second, first), emptySet()))
        assertNull(NowPlaying.select(emptyList(), emptySet()))
    }

    @Test fun stateNoneSessionIsNeverSelectedNorAvailable() {
        // STATE_NONE na janela do agente não vence um player real fora dela.
        val noneAgent = session("app.agent.music", NowPlaying.State.NONE, updatedAtMs = 99_000, index = 0)
        val realOwner = session("com.owner.music", NowPlaying.State.PAUSED, updatedAtMs = 1_000, index = 1)
        assertEquals(realOwner, NowPlaying.select(listOf(noneAgent, realOwner), setOf("app.agent.music")))
        // Só NONE: nada selecionado (quem chama cai no fallback / none available=false).
        assertNull(NowPlaying.select(listOf(noneAgent), setOf("app.agent.music")))
        // E montar a leitura direto de uma sessão NONE nunca dá available=true/state=none.
        val reading = NowPlaying.Reading.fromSession(noneAgent.copy(title = "Fantasma"), nowElapsedMs = 100_000)
        assertFalse(reading.available)
        assertEquals(NowPlaying.State.NONE, reading.state)
        assertEquals("no_media_session", reading.reason)
        assertNull(reading.title)
    }

    @Test fun positionExtrapolatesOnlyWhilePlayingAndClampsToDuration() {
        val playing = session("com.a", NowPlaying.State.PLAYING, updatedAtMs = 10_000, positionMs = 60_000, durationMs = 200_000)
        assertEquals(65_000L, NowPlaying.positionAt(playing, 15_000))
        // Clamp na duração: extrapolar além do fim não passa do fim.
        assertEquals(200_000L, NowPlaying.positionAt(playing, 999_000))
        // Velocidade entra na conta, inclusive retrocedendo; 0 é ausência (ajudante antigo) e vale 1×.
        assertEquals(70_000L, NowPlaying.positionAt(playing.copy(speed = 2f), 15_000))
        assertEquals(50_000L, NowPlaying.positionAt(playing.copy(speed = -2f), 15_000))
        assertEquals(65_000L, NowPlaying.positionAt(playing.copy(speed = 0f), 15_000))
        // Pausado/carregando/parado: a posição como veio, sem extrapolar.
        for (state in listOf(NowPlaying.State.PAUSED, NowPlaying.State.BUFFERING, NowPlaying.State.STOPPED)) {
            assertEquals(60_000L, NowPlaying.positionAt(playing.copy(state = state), 999_000))
        }
        // Sem posição conhecida, ou posição negativa do player: desconhecido, nunca inventado.
        assertNull(NowPlaying.positionAt(playing.copy(positionMs = null), 15_000))
        assertNull(NowPlaying.positionAt(playing.copy(positionMs = -1), 15_000))
        // Sem duração, extrapola sem teto; posição além da duração é aparada mesmo pausada.
        assertEquals(65_000L, NowPlaying.positionAt(playing.copy(durationMs = null), 15_000))
        assertEquals(200_000L, NowPlaying.positionAt(playing.copy(state = NowPlaying.State.PAUSED, positionMs = 250_000), 15_000))
    }

    @Test fun rawStatesNeverInventPlaying() {
        assertEquals(NowPlaying.State.PLAYING, NowPlaying.stateOf(3))
        assertEquals(NowPlaying.State.PAUSED, NowPlaying.stateOf(2))
        assertEquals(NowPlaying.State.BUFFERING, NowPlaying.stateOf(6))
        assertEquals(NowPlaying.State.BUFFERING, NowPlaying.stateOf(8))
        assertEquals(NowPlaying.State.STOPPED, NowPlaying.stateOf(1))
        assertEquals(NowPlaying.State.STOPPED, NowPlaying.stateOf(7)) // error
        assertEquals(NowPlaying.State.NONE, NowPlaying.stateOf(0))
        assertEquals(NowPlaying.State.STOPPED, NowPlaying.stateOf(99))
    }

    private fun el(role: String, name: String, l: Int, t: Int, r: Int, b: Int) =
        NowPlaying.A11yElement(role, name, l, t, r, b)

    @Test fun accessibilityParserReadsPortuguesePlayer() {
        val reading = NowPlaying.parseAccessibility(
            listOf(
                el("SeekBar", "1:23 de 3:45", 40, 700, 960, 740),
                el("TextView", "Sexual Healing", 40, 760, 700, 800),
                el("TextView", "Marvin Gaye", 40, 805, 500, 840),
                el("ImageButton", "Pausar", 450, 880, 550, 960),
                el("ImageButton", "Próxima", 650, 880, 750, 960),
            ),
            pkg = "app.morphe.android.apps.youtube.music",
            appLabel = "YouTube Music",
        )!!
        assertTrue(reading.available)
        assertEquals(NowPlaying.State.PLAYING, reading.state)
        assertEquals("Sexual Healing", reading.title)
        assertEquals("Marvin Gaye", reading.artist)
        assertEquals(83_000L, reading.positionMs)
        assertEquals(225_000L, reading.durationMs)
        assertEquals(NowPlaying.Source.ACCESSIBILITY, reading.source)
    }

    @Test fun accessibilityParserReadsEnglishPlayerWithSideLabels() {
        val reading = NowPlaying.parseAccessibility(
            listOf(
                el("SeekBar", "", 120, 700, 880, 740),
                el("TextView", "0:45", 40, 705, 110, 735),
                el("TextView", "-2:15", 890, 705, 970, 735),
                el("TextView", "Blue in Green", 40, 760, 700, 800),
                el("ImageButton", "Play", 450, 880, 550, 960),
            ),
            pkg = "com.spotify.music",
            appLabel = "Spotify",
        )!!
        assertEquals(NowPlaying.State.PAUSED, reading.state)
        assertEquals("Blue in Green", reading.title)
        assertEquals(45_000L, reading.positionMs)
        // Restante "-2:15" vira duração: 45 s decorridos + 135 s restantes.
        assertEquals(180_000L, reading.durationMs)

        val seconds = NowPlaying.parseAccessibility(
            listOf(
                el("SeekBar", "83 of 225 seconds", 40, 700, 960, 740),
                el("TextView", "Song", 40, 760, 700, 800),
                el("ImageButton", "Pause", 450, 880, 550, 960),
            ),
            pkg = "com.example",
            appLabel = null,
        )!!
        assertEquals(83_000L, seconds.positionMs)
        assertEquals(225_000L, seconds.durationMs)
    }

    @Test fun accessibilityParserNeedsPositivePlayerEvidence() {
        // Sem SeekBar não é player, mesmo com título e botão.
        assertNull(NowPlaying.parseAccessibility(
            listOf(el("TextView", "Sexual Healing", 40, 760, 700, 800), el("ImageButton", "Pausar", 450, 880, 550, 960)),
            "com.example", null,
        ))
        // SeekBar sozinha (um slider qualquer) sem título abaixo nem play/pause: não é evidência.
        assertNull(NowPlaying.parseAccessibility(
            listOf(el("SeekBar", "50%", 40, 700, 960, 740), el("TextView", "Volume", 40, 600, 400, 640)),
            "com.example", null,
        ))
        // Título acima da SeekBar conta (YT Music/Spotify põem título/artista acima dela).
        val aboveOnly = NowPlaying.parseAccessibility(
            listOf(
                el("TextView", "Cabeçalho", 40, 600, 700, 640),
                el("SeekBar", "0:10 de 1:00", 40, 700, 960, 740),
                el("ImageButton", "Pausar", 450, 880, 550, 960),
            ),
            "com.example", null,
        )!!
        assertEquals("Cabeçalho", aboveOnly.title)
        assertEquals(NowPlaying.State.PLAYING, aboveOnly.state)
    }

    @Test fun accessibilityParserReadsTitleArtistAboveSeekBar() {
        // Layout YT Music/Spotify: título, artista, SeekBar, controles.
        val reading = NowPlaying.parseAccessibility(
            listOf(
                el("TextView", "Sexual Healing", 40, 560, 700, 600),
                el("TextView", "Marvin Gaye", 40, 610, 500, 645),
                el("SeekBar", "1:23 de 3:45", 40, 700, 960, 740),
                el("ImageButton", "Pausar", 450, 800, 550, 880),
            ),
            pkg = "com.spotify.music",
            appLabel = "Spotify",
        )!!
        assertEquals("Sexual Healing", reading.title)
        assertEquals("Marvin Gaye", reading.artist)
        assertEquals(NowPlaying.State.PLAYING, reading.state)
        assertEquals(83_000L, reading.positionMs)
    }

    @Test fun accessibilityParserNeverInventsState() {
        // SeekBar + título, sem botão play/pause nem rótulo de carregando: sem evidência de
        // estado não responde available=true como paused inventado — null.
        assertNull(NowPlaying.parseAccessibility(
            listOf(
                el("TextView", "Sexual Healing", 40, 560, 700, 600),
                el("SeekBar", "1:23 de 3:45", 40, 700, 960, 740),
            ),
            "com.example", null,
        ))
        // "Loading" dentro do título não é buffering; o botão Pausar manda.
        val titled = NowPlaying.parseAccessibility(
            listOf(
                el("TextView", "Loading Dock Blues", 40, 560, 700, 600),
                el("SeekBar", "1:23 de 3:45", 40, 700, 960, 740),
                el("ImageButton", "Pausar", 450, 800, 550, 880),
            ),
            "com.example", null,
        )!!
        assertEquals(NowPlaying.State.PLAYING, titled.state)
        assertEquals("Loading Dock Blues", titled.title)
        // Título chamado "Play" (texto, não controle) não vira estado pausado.
        assertNull(NowPlaying.parseAccessibility(
            listOf(
                el("TextView", "Play", 40, 560, 700, 600),
                el("SeekBar", "1:23 de 3:45", 40, 700, 960, 740),
            ),
            "com.example", null,
        ))
        // Buffering por rótulo inteiro / ProgressBar plausível, sim.
        val buffering = NowPlaying.parseAccessibility(
            listOf(
                el("TextView", "Sexual Healing", 40, 560, 700, 600),
                el("ProgressBar", "Carregando…", 450, 620, 550, 680),
                el("SeekBar", "0:00 de 3:45", 40, 700, 960, 740),
            ),
            "com.example", null,
        )!!
        assertEquals(NowPlaying.State.BUFFERING, buffering.state)
        val labelOnly = NowPlaying.parseAccessibility(
            listOf(
                el("TextView", "Sexual Healing", 40, 560, 700, 600),
                el("TextView", "Carregando", 40, 650, 400, 685),
                el("SeekBar", "0:00 de 3:45", 40, 700, 960, 740),
            ),
            "com.example", null,
        )!!
        assertEquals(NowPlaying.State.BUFFERING, labelOnly.state)
        assertEquals("Sexual Healing", labelOnly.title)
    }

    @Test fun payloadStaysUnder500BytesWithLongUnicodeTitle() {
        val reading = NowPlaying.Reading(
            available = true,
            state = NowPlaying.State.PLAYING,
            title = "🎵".repeat(200) + "\"aspas\" e \\ barra",
            artist = "é".repeat(200),
            app = "com.example.very.long.package.name.for.a.music.player.app",
            appLabel = "Nome Bem Comprido do Aplicativo de Música",
            positionMs = 83_000,
            durationMs = 225_000,
            source = NowPlaying.Source.MEDIA_SESSION,
        )
        val json = NowPlaying.toJson(reading, elapsedMs = 12)
        val bytes = json.toString().toByteArray(Charsets.UTF_8).size
        assertTrue("payload $bytes bytes", bytes < 500)
        assertTrue(bytes < 1024)
        assertEquals("playing", json.getValue("state").jsonPrimitive.content)
        assertEquals("true", json.getValue("playing").jsonPrimitive.content)
        // O corte não parte par substituto: o título continua texto válido.
        val title = json.getValue("title").jsonPrimitive.content
        assertFalse(title.any { it.isHighSurrogate() && title.indexOf(it) == title.length - 1 })
        // Título gigante é aparado antes do clip (sem O(n²)) e o payload continua <500 bytes.
        val huge = NowPlaying.toJson(reading.copy(title = "🎵".repeat(100_000), artist = "é".repeat(100_000)), elapsedMs = 1)
        assertTrue(huge.toString().toByteArray(Charsets.UTF_8).size < 500)
    }

    @Test fun nonePayloadNamesTheReasonAndNullsTheRest() {
        val json = NowPlaying.toJson(NowPlaying.Reading.none("no_media_session"), elapsedMs = 3)
        assertEquals("true", json.getValue("ok").jsonPrimitive.content)
        assertEquals("false", json.getValue("available").jsonPrimitive.content)
        assertEquals("none", json.getValue("state").jsonPrimitive.content)
        assertEquals("false", json.getValue("playing").jsonPrimitive.content)
        assertEquals("no_media_session", json.getValue("reason").jsonPrimitive.content)
        for (field in listOf("title", "artist", "app", "app_label", "position_ms", "duration_ms", "source")) {
            assertEquals(field, JsonNull, json[field])
        }
        assertTrue(json.toString().toByteArray(Charsets.UTF_8).size < 500)
    }

    @Test fun specIsALightReadAndLogNeverCarriesTitle() {
        val notes = ArrayList<String>()
        var now = 1_000L
        val spec = NowPlaying.spec(
            reader = {
                now += 7
                NowPlaying.Reading(
                    available = true, state = NowPlaying.State.PLAYING,
                    title = "Segredo do Título", artist = "Artista Secreto", app = "com.secret.player",
                    source = NowPlaying.Source.MEDIA_SESSION,
                )
            },
            replayScope = { "scope" },
            note = { notes += it },
            clock = { now },
        )
        assertEquals("phone.now_playing", spec.name)
        assertFalse(spec.writes)
        assertTrue(spec.implemented)
        assertTrue(spec.immediate)
        assertEquals(5_000L, spec.timeoutMs)
        assertTrue(spec.required.isEmpty() && spec.optional.isEmpty())
        val result = spec.handler.run(JsonObject(emptyMap()))
        val payload = (result as CommandResult.Ok).payload as JsonObject
        assertEquals("Segredo do Título", payload.getValue("title").jsonPrimitive.content)
        assertEquals("7", payload.getValue("elapsed_ms").jsonPrimitive.content)
        assertEquals(1, notes.size)
        assertFalse(notes[0].contains("Segredo"))
        assertFalse(notes[0].contains("Artista"))
        assertFalse(notes[0].contains("com.secret"))
    }

    @Test fun specMapsGateRefusalWithoutLeaking() {
        val notes = ArrayList<String>()
        val spec = NowPlaying.spec(
            reader = { throw CommandException(ErrorCode.LOCAL_GATE_DENIED, "app_blocked") },
            replayScope = { "scope" },
            note = { notes += it },
        )
        val result = spec.handler.run(JsonObject(emptyMap()))
        val err = result as CommandResult.Err
        assertEquals(ErrorCode.LOCAL_GATE_DENIED, err.code)
        assertEquals("app_blocked", err.detail)
        assertEquals(listOf("phone: phone.now_playing local_gate_denied"), notes)
        // Exceção da fonte vira código fixo: a mensagem (que pode carregar o título) não sai nem vai ao log.
        val boomNotes = ArrayList<String>()
        val boom = NowPlaying.spec(
            reader = { error("falhou lendo Segredo do Título") },
            replayScope = { "s" },
            note = { boomNotes += it },
        ).handler.run(JsonObject(emptyMap())) as CommandResult.Err
        assertEquals(ErrorCode.EXECUTOR_ERROR, boom.code)
        assertEquals("now_playing_failed", boom.detail)
        assertFalse(boomNotes.joinToString().contains("Segredo"))
    }
}
