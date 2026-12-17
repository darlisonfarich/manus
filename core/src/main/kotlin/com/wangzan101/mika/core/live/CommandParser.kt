package com.wangzan101.mika.core.live

/**
 * Peça 5 — parser fechado de comandos "live".
 *
 * Pure Kotlin, sem lib JSON: a entrada já vem decodificada como
 * [Map]<String, Any?> (o que um decoder JSON produz: String, Number,
 * Boolean, List<*>, Map<*, *>, null).
 *
 * Contrato:
 * - Vocabulário fechado: move/click/drag/release/scroll/press/hotkey/hold/
 *   text/sleep/ink/label/stop/hangup. Qualquer outro `type` é [ParseResult.Fatal].
 * - Chaves fechadas por comando: chave desconhecida ou ambígua
 *   (key+character, coordenadas em click, absoluto+relativo) é
 *   [ParseResult.Invalid] e NUNCA produz ação.
 * - `stamp` obrigatório e endereçável via [PictureMap] (teto 64): os bounds
 *   são os do frame carimbado; stamp fora do mapa = skipped/stale
 *   ([ParseResult.Invalid] com `skipped=true`), sem ação. Exceção de
 *   emergência: stop/hangup/release são isentos de stamp (ausente, stale ou
 *   malformado não os bloqueia; [ParseResult.Ok.stamp] vem -1 sem stamp
 *   válido). Stamp de comando de input aceito nunca regride: input com
 *   stamp abaixo do último stamp de input aceito é stale/skipped.
 * - `serial` obrigatório e estritamente monotônico entre comandos aceitos;
 *   replay/retrocesso é [ParseResult.Fatal]. Inválido não consome serial
 *   (pode corrigir e reenviar o mesmo serial). Exceção de emergência:
 *   stop/release são aceitos mesmo com serial repetido/retrocedido e não
 *   consomem serial (parar/soltar nunca fica preso atrás do protocolo).
 * - `label` é anotação visual: [LiveCommand.isInput] é sempre false para ele
 *   e ele não aceita campos de input.
 */
data class Frame(val width: Int, val height: Int) {
    init { require(width > 0 && height > 0) { "frame must be positive" } }
    fun contains(x: Int, y: Int): Boolean = x in 0 until width && y in 0 until height
}

data class CommandParserConfig(
    /** Teto de duração de hold; sleep tem de ser estritamente menor que isto. */
    val holdMs: Long,
) {
    init { require(holdMs > 1) { "holdMs must allow a positive sleep below it" } }
}

/**
 * Mapa stamp -> frame, teto [CAPACITY] com despejo FIFO do mais antigo.
 * Stamps registram em ordem estritamente crescente; duplicado/retrocesso
 * é recusado (false) e não altera o mapa.
 */
class PictureMap {
    private val frames = LinkedHashMap<Long, Frame>()
    private var lastStamp: Long? = null

    val size: Int get() = frames.size

    fun register(stamp: Long, frame: Frame): Boolean {
        val last = lastStamp
        if (last != null && stamp <= last) return false
        frames[stamp] = frame
        lastStamp = stamp
        while (frames.size > CAPACITY) frames.remove(frames.keys.first())
        return true
    }

    fun resolve(stamp: Long): Frame? = frames[stamp]

    companion object { const val CAPACITY = 64 }
}

enum class MouseButton { LEFT, RIGHT, MIDDLE }

sealed interface LiveCommand {
    /** True só para comandos que injetam input; label/stop/hangup/sleep/ink não. */
    val isInput: Boolean

    data class Move(val x: Int, val y: Int, val relative: Boolean) : LiveCommand {
        override val isInput get() = true
    }
    /** Click na posição corrente: coordenadas são ambiguidade e são rejeitadas. */
    data class Click(val button: MouseButton, val count: Int) : LiveCommand {
        override val isInput get() = true
    }
    data class Drag(val x: Int, val y: Int, val relative: Boolean, val durationMs: Long) : LiveCommand {
        override val isInput get() = true
    }
    data class Release(val button: MouseButton) : LiveCommand {
        override val isInput get() = true
    }
    data class Scroll(val dx: Int, val dy: Int) : LiveCommand {
        override val isInput get() = true
    }
    /** Exatamente um de [key] / [character]. */
    data class Press(val key: String?, val character: Char?) : LiveCommand {
        override val isInput get() = true
    }
    data class Hotkey(val keys: List<String>) : LiveCommand {
        override val isInput get() = true
    }
    data class Hold(val key: String?, val character: Char?, val durationMs: Long) : LiveCommand {
        override val isInput get() = true
    }
    data class Text(val text: String) : LiveCommand {
        override val isInput get() = true
    }
    data class Sleep(val ms: Long) : LiveCommand {
        override val isInput get() = false
    }
    data class InkPoint(val x: Int, val y: Int)
    data class Ink(val points: List<InkPoint>, val color: String?, val width: Int) : LiveCommand {
        override val isInput get() = false
    }
    /** Anotação visual. Nunca input, por construção. */
    data class Label(val text: String, val x: Int?, val y: Int?) : LiveCommand {
        override val isInput get() = false
    }
    data object Stop : LiveCommand { override val isInput get() = false }
    data object Hangup : LiveCommand { override val isInput get() = false }
}

sealed interface ParseResult {
    data class Ok(val command: LiveCommand, val serial: Long, val stamp: Long) : ParseResult
    /** Malformado/ambíguo/fora de bounds. [skipped]=true só para stamp stale. Sem ação. */
    data class Invalid(val reason: String, val skipped: Boolean = false) : ParseResult
    /** Violação de protocolo (type/stamp/serial). Sem ação; a sessão deve cair. */
    data class Fatal(val reason: String) : ParseResult
}

class CommandParser(
    private val config: CommandParserConfig,
    private val pictures: PictureMap,
) {
    private var lastSerial: Long? = null
    private var lastAcceptedInputStamp: Long? = null

    fun parse(input: Map<String, Any?>): ParseResult {
        val type = input["type"] as? String
            ?: return ParseResult.Fatal("missing_or_non_string_type")
        if (type !in VOCABULARY) return ParseResult.Fatal("unknown_type:$type")

        val stampExempt = type in STAMP_EXEMPT
        val emergency = type in EMERGENCY // stop/release: serial repetido passa, sem consumir
        val stamp = longField(input, "stamp")
        if (!stampExempt && stamp == null) {
            return ParseResult.Fatal("missing_or_non_integer_stamp")
        }
        val serial = longField(input, "serial")
            ?: return ParseResult.Fatal("missing_or_non_integer_serial")
        if (serial < 0) return ParseResult.Fatal("negative_serial")
        val last = lastSerial
        val repeatedSerial = last != null && serial <= last
        if (repeatedSerial && !emergency) return ParseResult.Fatal("non_monotonic_serial")

        // Isento de stamp não precisa de frame; os demais resolvem no mapa.
        val frame = if (stampExempt) null else pictures.resolve(stamp!!)
            ?: return ParseResult.Invalid("stale_stamp", skipped = true)

        val allowed = ALLOWED_KEYS.getValue(type)
        val unknown = input.keys - allowed
        if (unknown.isNotEmpty()) return ParseResult.Invalid("unknown_keys:${unknown.sorted()}")

        val command = try {
            build(type, input, frame ?: Frame(1, 1))
        } catch (e: Reject) {
            return ParseResult.Invalid(e.reason)
        }
        if (command.isInput && !stampExempt) {
            val lastStamp = lastAcceptedInputStamp
            if (lastStamp != null && stamp!! < lastStamp) {
                return ParseResult.Invalid("regressing_input_stamp", skipped = true)
            }
            lastAcceptedInputStamp = stamp
        }
        if (!emergency) lastSerial = serial
        return ParseResult.Ok(command, serial, stamp ?: -1L)
    }

    private class Reject(val reason: String) : Exception(reason)
    private fun reject(reason: String): Nothing = throw Reject(reason)

    private fun build(type: String, input: Map<String, Any?>, frame: Frame): LiveCommand =
        when (type) {
            "move" -> position(input, frame).let { (x, y, rel) -> LiveCommand.Move(x, y, rel) }
            "click" -> LiveCommand.Click(button(input), count(input))
            "drag" -> position(input, frame).let { (x, y, rel) ->
                LiveCommand.Drag(x, y, rel, duration(input, required = false))
            }
            "release" -> LiveCommand.Release(button(input))
            "scroll" -> scroll(input, frame)
            "press" -> keyOrCharacter(input).let { (k, c) -> LiveCommand.Press(k, c) }
            "hotkey" -> LiveCommand.Hotkey(hotkeyKeys(input))
            "hold" -> keyOrCharacter(input).let { (k, c) ->
                LiveCommand.Hold(k, c, duration(input, required = true))
            }
            "text" -> LiveCommand.Text(textField(input, MAX_TEXT))
            "sleep" -> LiveCommand.Sleep(sleepMs(input))
            "ink" -> ink(input, frame)
            "label" -> label(input, frame)
            "stop" -> LiveCommand.Stop
            "hangup" -> LiveCommand.Hangup
            else -> reject("unreachable_type") // vocabulário já conferido
        }

    // ---- campos ----

    /** Inteiro estrito: Number integral finito; Boolean/String/fração não passam. */
    private fun longField(input: Map<String, Any?>, name: String): Long? {
        val v = input[name] ?: return null
        return when (v) {
            is Byte, is Short, is Int, is Long -> (v as Number).toLong()
            is Float, is Double -> {
                val d = (v as Number).toDouble()
                // Acima de 2^53 um Double não representa todo inteiro: o valor
                // já veio arredondado do decoder, aceitar seria inventar número.
                if (d.isFinite() && d == Math.floor(d) &&
                    d >= -MAX_EXACT_DOUBLE && d <= MAX_EXACT_DOUBLE
                ) d.toLong() else null
            }
            else -> null
        }
    }

    private fun intField(input: Map<String, Any?>, name: String): Int? {
        val v = longField(input, name) ?: return null
        return if (v in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) v.toInt() else null
    }

    private fun requiredInt(input: Map<String, Any?>, name: String): Int =
        intField(input, name) ?: reject("missing_or_non_integer:$name")

    /**
     * Posição absoluta (x,y) XOR relativa (dx,dy). Misturar, faltar metade
     * ou sair do frame é inválido. Relativo é limitado à dimensão do frame.
     */
    private fun position(input: Map<String, Any?>, frame: Frame): Triple<Int, Int, Boolean> {
        val absolute = "x" in input || "y" in input
        val relative = "dx" in input || "dy" in input
        if (absolute && relative) reject("ambiguous_absolute_and_relative")
        if (!absolute && !relative) reject("missing_position")
        return if (absolute) {
            val x = requiredInt(input, "x"); val y = requiredInt(input, "y")
            if (!frame.contains(x, y)) reject("position_outside_frame")
            Triple(x, y, false)
        } else {
            val dx = requiredInt(input, "dx"); val dy = requiredInt(input, "dy")
            if (dx !in -frame.width..frame.width || dy !in -frame.height..frame.height) {
                reject("relative_outside_frame")
            }
            Triple(dx, dy, true)
        }
    }

    private fun button(input: Map<String, Any?>): MouseButton {
        if ("button" !in input) return MouseButton.LEFT
        // null explícito em campo presente não é "ausente": rejeita.
        return when (val b = input["button"] ?: reject("null_button")) {
            "left" -> MouseButton.LEFT
            "right" -> MouseButton.RIGHT
            "middle" -> MouseButton.MIDDLE
            else -> reject("invalid_button:$b")
        }
    }

    private fun count(input: Map<String, Any?>): Int {
        if ("count" !in input) return 1
        val c = requiredInt(input, "count")
        if (c !in 1..3) reject("count_out_of_range")
        return c
    }

    private fun scroll(input: Map<String, Any?>, frame: Frame): LiveCommand.Scroll {
        if ("dx" !in input && "dy" !in input) reject("missing_scroll_delta")
        val dx = if ("dx" in input) requiredInt(input, "dx") else 0
        val dy = if ("dy" in input) requiredInt(input, "dy") else 0
        if (dx == 0 && dy == 0) reject("zero_scroll")
        if (dx !in -frame.width..frame.width || dy !in -frame.height..frame.height) {
            reject("scroll_outside_frame")
        }
        return LiveCommand.Scroll(dx, dy)
    }

    /** key XOR character: os dois, ou nenhum, é ambíguo/inválido. */
    private fun keyOrCharacter(input: Map<String, Any?>): Pair<String?, Char?> {
        val hasKey = "key" in input
        val hasCharacter = "character" in input
        if (hasKey && hasCharacter) reject("ambiguous_key_and_character")
        if (!hasKey && !hasCharacter) reject("missing_key_or_character")
        if (hasKey) {
            val key = input["key"] as? String ?: reject("non_string_key")
            if (key !in KEYS) reject("unknown_key:$key")
            return key to null
        }
        val s = input["character"] as? String ?: reject("non_string_character")
        if (s.length != 1 || s[0].isISOControl()) reject("character_must_be_single_printable")
        return null to s[0]
    }

    private fun hotkeyKeys(input: Map<String, Any?>): List<String> {
        val raw = input["keys"] as? List<*> ?: reject("missing_or_non_list_keys")
        if (raw.size !in 2..5) reject("hotkey_size_out_of_range")
        val keys = raw.map { it as? String ?: reject("non_string_hotkey_key") }
        if (keys.any { it !in KEYS && it !in MODIFIERS }) reject("unknown_hotkey_key")
        if (keys.distinct().size != keys.size) reject("duplicate_hotkey_key")
        if (keys.none { it in MODIFIERS }) reject("hotkey_needs_modifier")
        if (keys.all { it in MODIFIERS }) reject("hotkey_needs_non_modifier")
        // Clipboard nunca via hotkey (ctrl/meta+v/c/x); ctrl+a (select_all) segue permitido.
        if (keys.any { it == "ctrl" || it == "meta" } && keys.any { it in CLIPBOARD_KEYS }) {
            reject("clipboard_hotkey_forbidden")
        }
        return keys
    }

    private fun duration(input: Map<String, Any?>, required: Boolean): Long {
        if ("durationMs" !in input) {
            if (required) reject("missing_durationMs")
            return 0
        }
        val ms = longField(input, "durationMs") ?: reject("non_integer_durationMs")
        if (ms !in 1..config.holdMs) reject("durationMs_out_of_range")
        return ms
    }

    private fun sleepMs(input: Map<String, Any?>): Long {
        val ms = longField(input, "ms") ?: reject("missing_or_non_integer_ms")
        if (ms < 1 || ms >= config.holdMs) reject("sleep_must_be_positive_and_below_holdMs")
        return ms
    }

    private fun textField(input: Map<String, Any?>, max: Int): String {
        val s = input["text"] as? String ?: reject("missing_or_non_string_text")
        if (s.isEmpty() || s.length > max) reject("text_length_out_of_range")
        return s
    }

    private fun ink(input: Map<String, Any?>, frame: Frame): LiveCommand.Ink {
        val raw = input["points"] as? List<*> ?: reject("missing_or_non_list_points")
        if (raw.isEmpty() || raw.size > MAX_INK_POINTS) reject("ink_points_out_of_range")
        val points = raw.map { entry ->
            @Suppress("UNCHECKED_CAST")
            val p = entry as? Map<String, Any?> ?: reject("ink_point_not_object")
            if (p.keys != setOf("x", "y")) reject("ink_point_keys_must_be_x_y")
            val x = intField(p, "x") ?: reject("ink_point_non_integer_x")
            val y = intField(p, "y") ?: reject("ink_point_non_integer_y")
            if (!frame.contains(x, y)) reject("ink_point_outside_frame")
            LiveCommand.InkPoint(x, y)
        }
        val color = if ("color" !in input) null else {
            // null explícito em campo presente não é "ausente": rejeita.
            val c = input["color"] as? String ?: reject("null_or_non_string_color")
            if (!COLOR.matches(c)) reject("invalid_color")
            c
        }
        val width = if ("width" in input) requiredInt(input, "width") else 1
        if (width !in 1..64) reject("ink_width_out_of_range")
        return LiveCommand.Ink(points, color, width)
    }

    private fun label(input: Map<String, Any?>, frame: Frame): LiveCommand.Label {
        val text = textField(input, MAX_LABEL_TEXT)
        val hasX = "x" in input; val hasY = "y" in input
        if (hasX != hasY) reject("label_position_needs_x_and_y")
        if (!hasX) return LiveCommand.Label(text, null, null)
        val x = requiredInt(input, "x"); val y = requiredInt(input, "y")
        if (!frame.contains(x, y)) reject("label_outside_frame")
        return LiveCommand.Label(text, x, y)
    }

    companion object {
        const val MAX_TEXT = 8192
        const val MAX_LABEL_TEXT = 256
        const val MAX_INK_POINTS = 4096

        private const val MAX_EXACT_DOUBLE = 9007199254740992.0 // 2^53
        private val STAMP_EXEMPT = setOf("stop", "hangup", "release")
        private val EMERGENCY = setOf("stop", "release")
        private val CLIPBOARD_KEYS = setOf("v", "c", "x")
        private val COLOR = Regex("#[0-9a-fA-F]{6}")
        private val MODIFIERS = setOf("ctrl", "alt", "shift", "meta")
        private val KEYS = MODIFIERS + setOf(
            "enter", "escape", "tab", "space", "backspace", "delete", "insert",
            "home", "end", "pageup", "pagedown",
            "up", "down", "left", "right",
            "f1", "f2", "f3", "f4", "f5", "f6", "f7", "f8", "f9", "f10", "f11", "f12",
        ) + ('a'..'z').map { it.toString() } + ('0'..'9').map { it.toString() }

        private val BASE = setOf("type", "stamp", "serial")
        private val ALLOWED_KEYS: Map<String, Set<String>> = mapOf(
            "move" to BASE + setOf("x", "y", "dx", "dy"),
            // click é na posição corrente: x/y/dx/dy aqui caem em unknown_keys.
            "click" to BASE + setOf("button", "count"),
            "drag" to BASE + setOf("x", "y", "dx", "dy", "durationMs"),
            "release" to BASE + setOf("button"),
            "scroll" to BASE + setOf("dx", "dy"),
            "press" to BASE + setOf("key", "character"),
            "hotkey" to BASE + setOf("keys"),
            "hold" to BASE + setOf("key", "character", "durationMs"),
            "text" to BASE + setOf("text"),
            "sleep" to BASE + setOf("ms"),
            "ink" to BASE + setOf("points", "color", "width"),
            // label nunca carrega campo de input (key/button/character/...).
            "label" to BASE + setOf("text", "x", "y"),
            "stop" to BASE,
            "hangup" to BASE,
        )
        private val VOCABULARY = ALLOWED_KEYS.keys
    }
}
