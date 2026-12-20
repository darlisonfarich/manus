package com.wangzan101.mika.core.shell

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.math.roundToInt

/**
 * Volume e mídia do celular numa chamada (build 61, velocidade).
 *
 * Antes o `phone_volume` andava um passo de tecla por chamada, numa tela do agente, atrás da fila de ações e com o celular
 * desbloqueado: um ajuste virava dezenas de chamadas (a rajada de 15 em paralelo deu 6 timeouts). E o `phone_media` falhava
 * sem um app aberto na janela do agente, embora tecla de mídia seja global no Android. Agora os dois são do aparelho, não da
 * tela: `level` (0–100 % do volume de mídia) põe o volume direto; `direction` ainda anda um passo; a mídia vai para o
 * player ativo do celular. Puro: o app aplica com o AudioManager.
 */
object PhoneAudio {
    enum class Direction { UP, DOWN, MUTE }

    sealed interface Plan {
        data class SetLevel(val percent: Int) : Plan
        data class Step(val direction: Direction) : Plan
        data class Media(val keyCode: Int, val action: String) : Plan
        /**
         * Build 64: tocar o que [query] achar, direto na sessão de mídia do app (sem tela): [packageName] quando o pedido
         * nomeou o app, senão o player que o celular já usa (ver [PhoneMedia.target]).
         */
        data class Search(val query: String, val packageName: String?) : Plan
        data class Invalid(val error: String) : Plan
    }

    /** KeyEvent.KEYCODE_MEDIA_*: o mesmo número no Android. */
    private val MEDIA = mapOf("play_pause" to 85, "stop" to 86, "next" to 87, "previous" to 88, "play" to 126, "pause" to 127)

    /** Exatamente um de `level` (inteiro 0–100) e `direction` (up, down, mute). */
    fun volume(args: JsonObject): Plan {
        val bad = Plan.Invalid("invalid_volume")
        val levelArg = args["level"] as? JsonPrimitive
        val directionArg = (args["direction"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if ((levelArg == null) == (directionArg == null)) return bad
        if (levelArg != null) {
            if (levelArg.isString) return bad
            val level = levelArg.content.toIntOrNull() ?: return bad
            return if (level in 0..100) Plan.SetLevel(level) else bad
        }
        return when (directionArg) {
            "up" -> Plan.Step(Direction.UP)
            "down" -> Plan.Step(Direction.DOWN)
            "mute" -> Plan.Step(Direction.MUTE)
            else -> bad
        }
    }

    fun media(args: JsonObject): Plan {
        val action = (args["action"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if (action == PLAY_SEARCH) return search(args)
        val code = action?.let(MEDIA::get) ?: return Plan.Invalid("invalid_media_action")
        return Plan.Media(code, action)
    }

    /** `play_search`: `query` (1–[MAX_QUERY] caracteres, sem controle) e, opcional, `package` (nome de pacote Android). */
    private fun search(args: JsonObject): Plan {
        val query = (args["query"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
        if (query.isNullOrEmpty() || query.length > MAX_QUERY || query.any { it.isISOControl() }) return Plan.Invalid("invalid_media_query")
        val pkgArg = args["package"] as? JsonPrimitive
        val pkg = pkgArg?.takeIf { it.isString }?.contentOrNull?.trim()?.ifEmpty { null }
        if (pkgArg != null && pkg != null && !PACKAGE.matches(pkg)) return Plan.Invalid("invalid_media_package")
        return Plan.Search(query, pkg)
    }

    const val PLAY_SEARCH = "play_search"
    const val MAX_QUERY = 200
    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")

    /** O índice do aparelho para [percent] na faixa [min]..[max] do stream. */
    fun index(percent: Int, min: Int, max: Int): Int =
        (min + (percent.coerceIn(0, 100) * (max - min) / 100.0)).roundToInt().coerceIn(min, max)

    /** O percentual que o índice [index] representa na faixa [min]..[max]. */
    fun percent(index: Int, min: Int, max: Int): Int =
        if (max <= min) 0 else ((index - min) * 100.0 / (max - min)).roundToInt().coerceIn(0, 100)

    /** Build 88: fallback shell quando AudioManager recusa (SecurityException: DND sem
     * notification-policy / HyperOS) — antes funcionava, com DND ligado passou a executor_error.
     * `cmd media volume` roda como shell (helper), fora dessa trava. Stream 3 = MUSIC. */
    fun shellFallback(plan: Plan, min: Int, max: Int): String? = when (plan) {
        is Plan.SetLevel -> "cmd media volume --stream 3 --set ${index(plan.percent, min, max)}"
        is Plan.Step -> when (plan.direction) {
            Direction.UP -> "cmd media volume --stream 3 --adj raise"
            Direction.DOWN -> "cmd media volume --stream 3 --adj lower"
            Direction.MUTE -> "cmd media volume --stream 3 --adj mute"
        }
        else -> null
    }
    /** Recusa do AudioManager que merece fallback (não erro de argumento). */
    fun needsShellFallback(errorClass: String): Boolean =
        errorClass in setOf("SecurityException", "IllegalStateException")

    /** O que vai para o diário: só o pedido, em vocabulário fixo. */
    fun audited(plan: Plan): String = when (plan) {
        is Plan.SetLevel -> "level=${plan.percent}"
        is Plan.Step -> "direction=${plan.direction.name.lowercase()}"
        is Plan.Media -> "action=${plan.action}"
        // O texto buscado é do dono: no diário só o pedido e o app, nunca a busca.
        is Plan.Search -> "action=$PLAY_SEARCH;package=${plan.packageName ?: "auto"}"
        is Plan.Invalid -> "invalid"
    }
}
