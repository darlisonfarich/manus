package com.wangzan101.mika.core.shell

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * O que toca no celular (build 64). Antes o Muse mandava pausar e pular sem saber em que app nem o quê: pediu "tira esses
 * funks" e respondeu "não consigo ver de onde tá vindo", embora o Android soubesse (o YT Music, com a música e o artista), e
 * abriu o Spotify sem saber que ele estava deslogado, coisa que a própria sessão dele dizia ("Faça login para usar o
 * Spotify"). Aqui fica o puro: as sessões que o ajudante lê do sistema viram palavras fixas para o Muse, quem recebe um
 * `play_search` e como ler o resultado dele.
 */
object PhoneMedia {
    /** Uma sessão de mídia, na ordem do sistema (a primeira é a que recebe as teclas de mídia). */
    data class Session(
        val packageName: String,
        /** [stateWord] do PlaybackState. */
        val state: String,
        val title: String? = null,
        val artist: String? = null,
        /** A mensagem de erro do próprio player (ex.: "Faça login para usar o Spotify."), só com [state] `error`. */
        val error: String? = null,
        /** A sessão declara ACTION_PLAY_FROM_SEARCH. */
        val canSearch: Boolean = false,
    ) {
        val playing: Boolean get() = state in PLAYING_LIKE
    }

    /** PlaybackState.STATE_* em palavras. */
    fun stateWord(state: Int): String = when (state) {
        0 -> "none"; 1 -> "stopped"; 2 -> "paused"; 3 -> "playing"; 4 -> "fast_forwarding"; 5 -> "rewinding"
        6 -> "buffering"; 7 -> "error"; 8 -> "connecting"; 9 -> "skipping_previous"; 10 -> "skipping_next"
        11 -> "skipping_to_item"; else -> "unknown"
    }

    /** PlaybackState.ACTION_PLAY_FROM_SEARCH. */
    const val ACTION_PLAY_FROM_SEARCH = 1L shl 11

    /** Texto vindo do player cabe numa linha curta: sem quebras nem controle, cortado em [max]. */
    fun clean(text: String?, max: Int = MAX_TEXT): String? =
        text?.map { if (it.isISOControl()) ' ' else it }?.joinToString("")?.trim()?.replace(SPACES, " ")
            ?.let { if (it.length > max) it.take(max - 1).trimEnd() + "…" else it }?.ifEmpty { null }

    /**
     * Quem recebe um `play_search`: o app pedido; sem pedido, o que está tocando, senão o primeiro da ordem do sistema que
     * aceita busca, senão o primeiro de todos (o último player usado). Sem sessão nenhuma: null (o app escolhe o player
     * padrão que o celular tiver instalado).
     */
    fun target(sessions: List<Session>, asked: String?): String? = asked
        ?: sessions.firstOrNull { it.playing }?.packageName
        ?: sessions.firstOrNull { it.canSearch }?.packageName
        ?: sessions.firstOrNull()?.packageName

    /** Como acabou um `play_search` de [packageName], olhando as sessões de depois. */
    sealed interface Outcome {
        data class Playing(val session: Session) : Outcome
        /** O player recusou: [code] fixo e a mensagem dele. */
        data class Failed(val code: String, val message: String?) : Outcome
        /** Ainda carregando ([state]) ou sem sinal nenhum ainda. */
        data class Pending(val state: String?) : Outcome
    }

    /**
     * O resultado a esta altura: tocando (o mesmo app), erro do player (ex.: deslogado) ou ainda não. [before] é a sessão do
     * app antes do pedido: tocando a mesma música de antes ainda não prova que a busca pegou, então só conta com outro título
     * ou depois de [settled] (o app já teve tempo de trocar).
     */
    fun outcome(packageName: String, before: Session?, after: List<Session>, settled: Boolean): Outcome {
        val now = after.firstOrNull { it.packageName == packageName } ?: return Outcome.Pending(null)
        if (now.state == "error") return Outcome.Failed(PLAYER_ERROR, now.error)
        // Carregando (buffering, connecting) ainda não é tocando: o título pode ser o de antes.
        if (now.state == "playing") {
            val sameAsBefore = before?.playing == true && before.title == now.title
            if (!sameAsBefore || settled) return Outcome.Playing(now)
        }
        return Outcome.Pending(now.state)
    }

    /** As sessões para o Muse, com o nome do app ([label]) quando o celular sabe. */
    fun json(sessions: List<Session>, label: (String) -> String?): JsonArray = buildJsonArray {
        sessions.take(MAX_SESSIONS).forEachIndexed { i, s ->
            add(buildJsonObject {
                put("package", s.packageName)
                label(s.packageName)?.let { put("app", it) }
                put("state", s.state)
                s.title?.let { put("title", it) }
                s.artist?.let { put("artist", it) }
                s.error?.let { put("error", it) }
                if (i == 0) put("receivesMediaKeys", true)
            })
        }
    }

    const val PLAYER_ERROR = "player_error"
    private val PLAYING_LIKE = setOf("playing", "buffering", "connecting", "fast_forwarding", "rewinding",
        "skipping_next", "skipping_previous", "skipping_to_item")
    private const val MAX_TEXT = 120
    private const val MAX_SESSIONS = 8
    private val SPACES = Regex("\\s+")
}
