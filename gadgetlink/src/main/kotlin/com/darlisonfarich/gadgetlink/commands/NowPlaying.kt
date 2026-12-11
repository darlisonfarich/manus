// phone.now_playing — o que está tocando, numa viagem leve (build 70).
//
// Antes, saber a música exigia ler a tela inteira (phone.get_tree) ou uma macro com relatório: caro e
// frágil. Aqui a resposta é um objeto pequeno (<500 bytes) montado no aparelho: a fonte primária é a
// sessão de mídia do Android lida pelo ajudante shell (a mesma rota do phone.status desde a build 64,
// transação 55 do IMikaShell — sem permissão nova e sem NotificationListenerService); sem sessão, o app
// extrai do player visível na janela do agente por acessibilidade, com os mesmos portões da leitura de
// tela. Sem nenhuma fonte (sem ajudante e sem player visível) o comando recusa unavailable em vez de
// inventar um state=none que ninguém mediu.
//
// Privacidade: título/artista só saem no payload do comando (é o que foi pedido); nunca vão para o log
// do link (a linha de registro traz só estado, fonte e tempo). App bloqueado no AppAccess recusa antes
// de qualquer metadado ser lido. Sem sessão e sem player: ok, available=false, state=none, com o motivo.
package com.darlisonfarich.gadgetlink.commands

import java.util.Locale
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

object NowPlaying {
    const val NAME = "phone.now_playing"
    /** Leve: sessão de mídia é instantânea; o fallback é uma única leitura checada. */
    const val COMMAND_TIMEOUT_MS = 5_000L
    /** Teto do payload serializado, em bytes UTF-8. */
    const val MAX_PAYLOAD_BYTES = 500

    enum class State(val wire: String) {
        PLAYING("playing"), PAUSED("paused"), BUFFERING("buffering"), STOPPED("stopped"), NONE("none"),
    }

    enum class Source(val wire: String) {
        MEDIA_SESSION("media_session"), ACCESSIBILITY("accessibility"),
    }

    /**
     * Uma sessão de mídia como o app a viu, sem metadado ainda: título/artista/duração só são
     * preenchidos depois da seleção e da conferência de bloqueio (ver o leitor no app).
     * [updatedAtMs] é o relógio monotônico (elapsedRealtime) da última atualização de posição.
     */
    data class Session(
        val pkg: String,
        val state: State,
        val positionMs: Long? = null,
        val durationMs: Long? = null,
        val updatedAtMs: Long = 0L,
        val speed: Float = 1f,
        val title: String? = null,
        val artist: String? = null,
        val appLabel: String? = null,
        /** Posição na ordem do sistema (a primeira recebe as teclas de mídia); desempate da seleção. */
        val index: Int = 0,
    )

    /** A resposta já resolvida no aparelho; desconhecido é null, nunca inventado. */
    data class Reading(
        val available: Boolean,
        val state: State,
        val title: String? = null,
        val artist: String? = null,
        val app: String? = null,
        val appLabel: String? = null,
        val positionMs: Long? = null,
        val durationMs: Long? = null,
        val source: Source? = null,
        /** Por que não há player (available=false, com evidência): no_media_session. */
        val reason: String? = null,
    ) {
        companion object {
            fun none(reason: String) = Reading(available = false, state = State.NONE, reason = reason)

            fun fromSession(session: Session, nowElapsedMs: Long): Reading {
                // STATE_NONE não é um player: nunca available=true/state=none (a seleção já o filtra;
                // isto é a segunda trava para quem montar a leitura direto).
                if (session.state == State.NONE) return none("no_media_session")
                return Reading(
                    available = true,
                    state = session.state,
                    title = session.title?.takeIf { it.isNotBlank() },
                    artist = session.artist?.takeIf { it.isNotBlank() },
                    app = session.pkg,
                    appLabel = session.appLabel?.takeIf { it.isNotBlank() },
                    positionMs = positionAt(session, nowElapsedMs),
                    durationMs = session.durationMs?.takeIf { it > 0 },
                    source = Source.MEDIA_SESSION,
                )
            }
        }
    }

    /**
     * Qual sessão responde: primeiro a de um app que está nas janelas do agente (é o player que o
     * agente abriu), depois a que está tocando, depois a atualizada mais recentemente. Sessão em
     * STATE_NONE não é player e nunca é selecionada — nem na janela do agente: um player real fora
     * dela vence, e só NONE sobra para o fallback / none com evidência (available=false).
     */
    fun select(sessions: List<Session>, agentPackages: Set<String>): Session? =
        sessions.filter { it.state != State.NONE }.maxWithOrNull(
            compareBy<Session> { it.pkg in agentPackages }
                .thenBy { it.state == State.PLAYING }
                .thenBy { it.updatedAtMs }
                // Empate (ajudante antigo, sem tempos): a ordem do sistema, a primeira é a das teclas de mídia.
                .thenBy { -it.index },
        )

    /**
     * PlaybackState.STATE_* na palavra do fio. Erro/parado/nenhum nunca viram tocando; avançar/retroceder
     * é reprodução (a velocidade diz o resto); pular de faixa é carregando.
     */
    fun stateOf(raw: Int): State = when (raw) {
        3, 4, 5 -> State.PLAYING
        2 -> State.PAUSED
        6, 8, 9, 10, 11 -> State.BUFFERING
        0 -> State.NONE
        else -> State.STOPPED
    }

    /**
     * A posição agora: só extrapola tocando (posição + tempo decorrido × velocidade); pausado,
     * carregando ou parado devolve a posição como veio. Sempre com clamp em [0, duração].
     */
    fun positionAt(session: Session, nowElapsedMs: Long): Long? {
        val base = session.positionMs?.takeIf { it >= 0 } ?: return null
        val extrapolated = if (session.state == State.PLAYING && session.updatedAtMs > 0 && nowElapsedMs > session.updatedAtMs) {
            // Velocidade 0 é ausência (ajudante antigo não manda): vale 1×. Negativa é retroceder.
            val speed = if (session.speed == 0f) 1f else session.speed.coerceIn(-4f, 4f)
            base + ((nowElapsedMs - session.updatedAtMs) * speed).toLong()
        } else {
            base
        }
        val duration = session.durationMs?.takeIf { it > 0 }
        return extrapolated.coerceAtLeast(0).let { if (duration != null) it.coerceAtMost(duration) else it }
    }

    // ---------------------------------------------------------------- fallback por acessibilidade

    /**
     * Um elemento da janela do agente, só o que o parser precisa. Bounds normalizados (0–999).
     * [clickable] separa controle de texto: um título chamado "Play" não é o botão de tocar.
     */
    data class A11yElement(
        val role: String, val name: String, val left: Int, val top: Int, val right: Int, val bottom: Int,
        val clickable: Boolean = false,
    )

    private val CLOCK = Regex("""(-)?(\d{1,3}):([0-5]\d)(?::([0-5]\d))?""")
    private val SECONDS = Regex("""(\d{1,6})\s*(?:de|of)\s*(\d{1,6})\s*(?:segundos|seconds|seg|s)\b""", RegexOption.IGNORE_CASE)
    private val PAUSE_WORDS = setOf("pausar", "pause", "pausar vídeo", "pause video", "pausar música", "pause music")
    private val PLAY_WORDS = setOf("tocar", "play", "reproduzir", "retomar", "resume", "tocar vídeo", "play video")
    // Buffering só por rótulo inteiro ("Carregando…"), nunca substring: "Loading Dock Blues" é título.
    private val BUFFERING_WORDS = setOf("carregando", "buffering", "loading", "conectando", "connecting")
    private val CONTROL_WORDS = PAUSE_WORDS + PLAY_WORDS + BUFFERING_WORDS + setOf(
        "próxima", "próximo", "next", "anterior", "previous", "voltar", "back", "avançar", "forward",
        "aleatório", "shuffle", "repetir", "repeat", "curtir", "like", "compartilhar", "share",
        "mais opções", "more options", "fila", "queue", "letra", "lyrics", "conectar", "connect",
        "tocando agora", "now playing",
    )

    /** Normaliza com teto prévio: nome gigante da árvore não vira trabalho proporcional ao tamanho. */
    private fun norm(s: String): String =
        s.take(256).lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").trim().trimEnd('.', '…').trim()

    /** "1:23" → 83_000; "1:02:03" → 3_723_000. O sinal de restante ("-1:23") vem à parte. */
    private fun clockMs(m: MatchResult): Long {
        val a = m.groupValues[2].toLong()
        val b = m.groupValues[3].toLong()
        val c = m.groupValues[4].toLongOrNull()
        return if (c == null) (a * 60 + b) * 1_000 else ((a * 60 + b) * 60 + c) * 1_000
    }

    private fun isClockOnly(name: String): Boolean = name.length <= 16 && CLOCK.matchEntire(name.trim()) != null

    /**
     * Extrai o player da árvore da janela do agente: a SeekBar do player (tempos no nome dela, em
     * pt/en — "1:23 de 3:45", "1:23 of 3:45", "83 de 225 segundos" — ou nos rótulos de tempo ao lado),
     * o título/artista colados nela (abaixo, ou acima como no YT Music/Spotify: título, artista,
     * SeekBar) e o estado SÓ com evidência explícita: botão pausar (tocando), botão tocar
     * (pausado) ou rótulo/controle de carregando inteiro (buffering). O contrato não tem "unknown",
     * então sem evidência de estado o fallback não responde available=true — devolve null e quem
     * chama cai em none/helper_required, em vez de inventar paused. Sem SeekBar também é null.
     */
    fun parseAccessibility(elements: List<A11yElement>, pkg: String?, appLabel: String?): Reading? {
        val seekBar = elements.filter { it.role.contains("SeekBar", ignoreCase = true) }
            .maxByOrNull { it.right - it.left } ?: return null

        var positionMs: Long? = null
        var durationMs: Long? = null
        val barName = seekBar.name.take(256)
        val inBar = CLOCK.findAll(barName).toList()
        if (inBar.size >= 2) {
            positionMs = clockMs(inBar[0])
            durationMs = clockMs(inBar[1]).takeIf { it >= positionMs }
        } else {
            SECONDS.find(barName)?.let { m ->
                positionMs = m.groupValues[1].toLong() * 1_000
                durationMs = m.groupValues[2].toLong() * 1_000
            }
        }
        if (positionMs == null || durationMs == null) {
            // Rótulos de tempo na faixa da SeekBar: decorrido à esquerda, total (ou restante "-1:23") à direita.
            val labels = elements.filter {
                it !== seekBar && isClockOnly(it.name) &&
                    it.top >= seekBar.top - 60 && it.bottom <= seekBar.bottom + 60
            }.sortedBy { it.left }
            if (labels.isNotEmpty() && positionMs == null) positionMs = clockMs(CLOCK.matchEntire(labels.first().name.trim())!!)
            if (labels.size >= 2 && durationMs == null) {
                val last = CLOCK.matchEntire(labels.last().name.trim())!!
                val value = clockMs(last)
                durationMs = if (last.groupValues[1] == "-" && positionMs != null) positionMs + value else value
            }
        }
        if (durationMs != null && durationMs <= 0) durationMs = null
        positionMs = positionMs?.coerceAtLeast(0)?.let { p -> durationMs?.let { p.coerceAtMost(it) } ?: p }

        // Título/artista colados na SeekBar, dos dois lados: abaixo (título, artista) ou acima
        // (YT Music/Spotify: título, artista, SeekBar — o artista é a linha mais perto dela).
        // Fora tempos, botões/controles e rótulos de estado; longe da SeekBar não é do player.
        fun textCandidate(e: A11yElement): Boolean =
            e.name.isNotBlank() && !isClockOnly(e.name) && norm(e.name) !in CONTROL_WORDS &&
                !e.role.contains("Button", ignoreCase = true) &&
                !e.role.contains("SeekBar", ignoreCase = true) &&
                !e.role.contains("ProgressBar", ignoreCase = true)
        val below = elements.filter { textCandidate(it) && it.top >= seekBar.bottom && it.top - seekBar.bottom <= 240 }
            .sortedWith(compareBy<A11yElement>({ it.top }, { it.left }))
        val above = elements.filter { textCandidate(it) && it.bottom <= seekBar.top && seekBar.top - it.bottom <= 240 }
            .sortedWith(compareByDescending<A11yElement> { it.bottom }.thenBy { it.left })
        // O lado cuja linha está mais colada na SeekBar é o bloco do player; empate fica o de baixo.
        val belowGap = below.firstOrNull()?.let { it.top - seekBar.bottom }
        val aboveGap = above.firstOrNull()?.let { seekBar.top - it.bottom }
        var title: A11yElement? = null
        var artist: A11yElement? = null
        if (above.isNotEmpty() && (belowGap == null || (aboveGap != null && aboveGap < belowGap))) {
            val nearest = above[0]
            val lineAbove = above.drop(1).firstOrNull {
                it.bottom <= nearest.top + 20 && nearest.top - it.bottom <= 80 && norm(it.name) != norm(nearest.name)
            }
            if (lineAbove != null) {
                title = lineAbove
                artist = nearest
            } else {
                title = nearest
            }
        } else if (below.isNotEmpty()) {
            title = below[0]
            artist = below.drop(1).firstOrNull {
                it.top <= below[0].bottom + 80 && norm(it.name) != norm(below[0].name)
            }
        }

        // Estado só com evidência explícita, de controle/rótulo plausível — nunca inventado:
        // pausar/tocar tem que ser botão ou clicável (título "Play" não conta); buffering tem que
        // ser o rótulo inteiro num elemento que não é o título/artista escolhido, ou um ProgressBar.
        fun isControl(e: A11yElement): Boolean =
            e.clickable || e.role.contains("Button", ignoreCase = true)
        // ProgressBar/controle "Carregando" é evidência forte e vence o botão; um rótulo de texto
        // solto é evidência fraca (pode ser o título da faixa) e só decide sem botão play/pause.
        val strongBuffering = elements.any { e ->
            norm(e.name) in BUFFERING_WORDS &&
                (e.role.contains("ProgressBar", ignoreCase = true) || isControl(e))
        }
        val labelBuffering = elements.any { e ->
            norm(e.name) in BUFFERING_WORDS && e !== title && e !== artist
        }
        val state = when {
            strongBuffering -> State.BUFFERING
            elements.any { isControl(it) && norm(it.name) in PAUSE_WORDS } -> State.PLAYING
            elements.any { isControl(it) && norm(it.name) in PLAY_WORDS } -> State.PAUSED
            labelBuffering -> State.BUFFERING
            else -> return null
        }

        return Reading(
            available = true,
            state = state,
            title = title?.name?.trim()?.take(256)?.takeIf { it.isNotEmpty() },
            artist = artist?.name?.trim()?.take(256)?.takeIf { it.isNotEmpty() },
            app = pkg,
            appLabel = appLabel?.takeIf { it.isNotBlank() },
            positionMs = positionMs,
            durationMs = durationMs,
            source = Source.ACCESSIBILITY,
        )
    }

    // ---------------------------------------------------------------- fio

    /** O payload do comando: campos fixos, desconhecido null, sempre abaixo de [MAX_PAYLOAD_BYTES]. */
    fun toJson(reading: Reading, elapsedMs: Long): JsonObject {
        var titleCap = 160
        var artistCap = 96
        var labelCap = 64
        var appCap = 96
        while (true) {
            val json = build(reading, elapsedMs, titleCap, artistCap, labelCap, appCap)
            if (json.toString().toByteArray(Charsets.UTF_8).size < MAX_PAYLOAD_BYTES) return json
            // Encolhe o campo mais folgado até caber; o teto é do fio, não do título.
            when {
                titleCap >= artistCap && titleCap >= labelCap && titleCap >= appCap && titleCap > 0 -> titleCap /= 2
                artistCap >= labelCap && artistCap >= appCap && artistCap > 0 -> artistCap /= 2
                appCap >= labelCap && appCap > 0 -> appCap /= 2
                labelCap > 0 -> labelCap /= 2
                else -> return json
            }
        }
    }

    private fun build(reading: Reading, elapsedMs: Long, titleCap: Int, artistCap: Int, labelCap: Int, appCap: Int): JsonObject {
        fun str(value: String?, cap: Int) =
            // Teto prévio de caracteres antes de qualquer varredura: título gigante não custa O(n)
            // de regex nem alimenta o clip; cap*2 cobre controles/espaços removidos no trim.
            value?.let { clipBytes(it.take(cap * 2).replace(Regex("[\\p{Cntrl}]"), " ").trim(), cap) }
                ?.takeIf { it.isNotEmpty() }?.let(::JsonPrimitive) ?: JsonNull
        fun num(value: Long?) = value?.let(::JsonPrimitive) ?: JsonNull
        return JsonObject(linkedMapOf(
            "ok" to JsonPrimitive(true),
            "available" to JsonPrimitive(reading.available),
            "state" to JsonPrimitive(reading.state.wire),
            "playing" to JsonPrimitive(reading.state == State.PLAYING),
            "title" to str(reading.title, titleCap),
            "artist" to str(reading.artist, artistCap),
            "app" to str(reading.app, appCap),
            "app_label" to str(reading.appLabel, labelCap),
            "position_ms" to num(reading.positionMs),
            "duration_ms" to num(reading.durationMs),
            "source" to (reading.source?.let { JsonPrimitive(it.wire) } ?: JsonNull),
            "reason" to str(reading.reason, 40),
            "elapsed_ms" to JsonPrimitive(elapsedMs.coerceAtLeast(0)),
        ))
    }

    /** Corta em no máximo [maxBytes] bytes UTF-8, sem partir um par substituto. */
    private fun clipBytes(s: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        // Teto prévio: cada caractere custa ≥1 byte, então além de maxBytes caracteres nada
        // sobrevive ao corte — sem isto o laço abaixo era O(n²) num título gigante.
        var out = s.take(maxBytes)
        while (out.toByteArray(Charsets.UTF_8).size > maxBytes) {
            out = out.dropLast(if (out.length >= 2 && out[out.length - 1].isLowSurrogate()) 2 else 1)
        }
        return out
    }

    /**
     * O comando no catálogo (extraCommands, como phone.macro; sem parâmetros, sem request_id). [reader]
     * resolve no aparelho e pode recusar com [CommandException] (portões); [replayScope] amarra o lease
     * vivo ao AppAccess, sem exigir sessão virtual (a sessão de mídia não mora numa janela).
     * Só estado/fonte/tempo vão ao log — título, artista e pacote nunca.
     */
    fun spec(
        reader: () -> Reading,
        replayScope: (() -> String?)? = null,
        note: (String) -> Unit = {},
        clock: () -> Long = System::currentTimeMillis,
    ) = CommandSpec(
        name = NAME,
        description = "What is playing on the phone right now, in one light call: {ok, available, state: " +
            "playing|paused|buffering|stopped|none, playing, title, artist, app, app_label, position_ms, " +
            "duration_ms, source: media_session|accessibility, reason, elapsed_ms}. Unknown fields are null. " +
            "No media session and no player in your window is ok with available=false, state=none, " +
            "reason=no_media_session. With no source at all (helper down and no player visible) it refuses " +
            "unavailable helper_required instead of inventing none. Reads only; never opens or touches the player.",
        timeoutMs = COMMAND_TIMEOUT_MS,
        writes = false,
        implemented = true,
        replayScope = replayScope,
        immediate = true,
    ) {
        val start = clock()
        try {
            val reading = reader()
            val elapsed = clock() - start
            runCatching {
                note("phone: $NAME ok state=${reading.state.wire} source=${reading.source?.wire ?: "none"} elapsed_ms=$elapsed")
            }
            CommandResult.Ok(toJson(reading, elapsed))
        } catch (e: CommandException) {
            runCatching { note("phone: $NAME ${e.code.wire}") }
            CommandResult.Err(e.code, e.detail)
        } catch (e: Exception) {
            // Código fixo, sem a mensagem: uma exceção da fonte pode carregar o título, e ela não pode
            // escapar nem para o fio nem para o log (ExceptionLine do despachante incluído).
            runCatching { note("phone: $NAME ${ErrorCode.EXECUTOR_ERROR.wire}") }
            CommandResult.Err(ErrorCode.EXECUTOR_ERROR, "now_playing_failed")
        }
    }
}
