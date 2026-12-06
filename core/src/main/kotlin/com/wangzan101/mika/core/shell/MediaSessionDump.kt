package com.wangzan101.mika.core.shell

/**
 * Leitura pura do `dumpsys media_session` (build 71). Neste aparelho o shell não tem
 * MEDIA_CONTENT_CONTROL, então `MediaSessionManager.getActiveSessions(null)` lança
 * SecurityException e a rota Binder das sessões de mídia nunca respondeu (desde a build 64 o
 * `phone.status` dizia `media=needs_helper` com o ajudante de pé, e o `phone.now_playing` da
 * build 70 caía em `unavailable helper_required`). O dump, que o shell pode ler, traz as mesmas
 * sessões em texto; aqui só o parse, sem Android, para o ajudante montar o mesmo Bundle da
 * transação 55 quando a rota Binder falha.
 *
 * Sem inventar: dump sem o marcador da seção de sessões é `null` (leitura falhou, não é
 * evidência de "nada tocando"); marcador presente e nenhuma sessão é lista vazia (evidência).
 * Só a seção de sessões é lida — a seção "Audio playback" (e as que a seguem) não vaza para cá.
 * Campo ausente fica no desconhecido: posição/duração -1, instante 0, velocidade 0, estado 0
 * (STATE_NONE), ações 0, título/artista/erro null.
 */
object MediaSessionDump {

    /** Uma sessão do dump, na ordem em que o sistema a lista. Tempos em ms; -1/0 = desconhecido. */
    data class Entry(
        val packageName: String,
        /** PlaybackState.STATE_* (0 = STATE_NONE quando o dump não traz estado). */
        val state: Int = 0,
        /** PlaybackState actions (bits ACTION_*). */
        val actions: Long = 0L,
        val title: String? = null,
        val artist: String? = null,
        /** A mensagem de erro do próprio player, quando o PlaybackState a traz. */
        val error: String? = null,
        val positionMs: Long = -1L,
        val durationMs: Long = -1L,
        /** Quando a posição era verdade (elapsedRealtime), o `updated=` do PlaybackState. */
        val updatedAtMs: Long = 0L,
        val speed: Float = 0f,
    )

    private class Builder(val packageName: String) {
        var state = 0
        var actions = 0L
        var title: String? = null
        var artist: String? = null
        var error: String? = null
        var positionMs = -1L
        var durationMs = -1L
        var updatedAtMs = 0L
        var speed = 0f
        var sawDescription = false

        fun build() = Entry(packageName, state, actions, title, artist, error, positionMs, durationMs, updatedAtMs, speed)
    }

    /**
     * As sessões do [dump], ou null quando ele não contém a seção de sessões (dump cortado, erro
     * do serviço, formato desconhecido) — quem chama trata null como falha, nunca como "nenhuma".
     */
    fun parse(dump: String): List<Entry>? {
        val lines = dump.lines()
        val start = lines.indexOfFirst { line ->
            val trimmed = line.trim()
            trimmed.contains("Sessions Stack") || trimmed.contains("Media sessions:")
        }
        if (start < 0) return null
        val entries = ArrayList<Entry>()
        var current: Builder? = null
        fun flush() {
            current?.let { entries += it.build() }
            current = null
        }
        for (line in lines.subList(start + 1, lines.size)) {
            val trimmed = line.trim()
            // Fim da seção de sessões: o que vem depois (playback de áudio, botão de mídia,
            // ouvintes) não é sessão e não pode entrar como uma.
            if (trimmed.startsWith("Audio playback") ||
                trimmed.startsWith("Media button session") ||
                trimmed.startsWith("Sessions listeners")
            ) break
            if (trimmed.startsWith("package=")) {
                flush()
                val pkg = trimmed.substringAfter('=').trim().substringBefore(' ').trim()
                if (pkg.isNotEmpty()) current = Builder(pkg)
                continue
            }
            val builder = current ?: continue
            if (trimmed.contains("PlaybackState")) parsePlaybackState(trimmed, builder)
            // Duração só de um campo duration= explícito (o dump comum não a traz: fica -1).
            // Fora da parte da descrição, para um título com "duration=" no texto não virar tempo.
            if (builder.durationMs < 0) {
                DURATION_RE.find(trimmed.substringBefore("description="))?.let {
                    builder.durationMs = it.groupValues[1].toLongOrNull() ?: -1L
                }
            }
            if (!builder.sawDescription && trimmed.contains("description=")) {
                builder.sawDescription = true
                parseDescription(trimmed.substringAfter("description="), builder)
            }
        }
        flush()
        return entries
    }

    /** `state=PlaybackState {state=N, position=N, speed=F, updated=N, actions=N, error=...}`. */
    private fun parsePlaybackState(line: String, builder: Builder) {
        val open = line.indexOf('{')
        if (open < 0) return
        val close = line.lastIndexOf('}')
        val inner = if (close > open) line.substring(open + 1, close) else line.substring(open + 1)
        STATE_RE.find(inner)?.let { builder.state = it.groupValues[1].toIntOrNull() ?: builder.state }
        POSITION_RE.find(inner)?.let { builder.positionMs = it.groupValues[1].toLongOrNull() ?: builder.positionMs }
        SPEED_RE.find(inner)?.let { builder.speed = it.groupValues[1].toFloatOrNull() ?: builder.speed }
        UPDATED_RE.find(inner)?.let { builder.updatedAtMs = it.groupValues[1].toLongOrNull() ?: builder.updatedAtMs }
        ACTIONS_RE.find(inner)?.let { builder.actions = it.groupValues[1].toLongOrNull() ?: builder.actions }
        val errorField = ERROR_RE.find(inner)
        if (errorField != null) {
            var error = inner.substring(errorField.range.last + 1)
            // O erro é texto livre e pode trazer vírgulas; ele só termina num campo conhecido
            // seguinte (a ordem dos campos varia) ou no fim do PlaybackState.
            NEXT_FIELD_RE.find(error)?.let { error = error.substring(0, it.range.first) }
            builder.error = error.trim().removeSurrounding("\"").trim()
                .takeIf { it.isNotEmpty() && it != "null" }
        }
    }

    /** `description=Title, Artist, Album`: título é o 1º campo, artista o 2º quando existe. */
    private fun parseDescription(value: String, builder: Builder) {
        val text = value.trim().removeSuffix("}").trim()
        if (text.isEmpty() || text == "null") return
        val parts = text.split(',')
        builder.title = parts.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
        builder.artist = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
    }

    private val STATE_RE = Regex("""\bstate\s*=\s*(-?\d+)""")
    // "buffered position=" não é a posição: sem posição explícita, ela fica desconhecida.
    private val POSITION_RE = Regex("""(?<!buffered )\bposition\s*=\s*(-?\d+)""")
    private val SPEED_RE = Regex("""\bspeed\s*=\s*(-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)""")
    private val UPDATED_RE = Regex("""\bupdated\s*=\s*(-?\d+)""")
    private val ACTIONS_RE = Regex("""\bactions\s*=\s*(-?\d+)""")
    private val DURATION_RE = Regex("""\bduration\s*=\s*(-?\d+)""")
    private val ERROR_RE = Regex("""\berror\s*=""")
    private val NEXT_FIELD_RE = Regex(
        """,\s*(?:state|position|buffered position|speed|updated|actions|custom actions|active item id)\s*=""",
    )
}
