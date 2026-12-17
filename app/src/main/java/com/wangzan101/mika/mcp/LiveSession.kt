package com.wangzan101.mika.mcp

import android.os.Handler
import android.os.Looper
import com.wangzan101.mika.cap.phone.a11y.AndroidScreen
import com.wangzan101.mika.cap.phone.a11y.LiveOverlay
import android.os.SystemClock
import com.wangzan101.mika.core.live.CommandParser
import com.wangzan101.mika.core.live.CommandParserConfig
import com.wangzan101.mika.core.live.ContinuousGesture
import com.wangzan101.mika.core.live.Frame
import com.wangzan101.mika.core.live.InputGate
import com.wangzan101.mika.core.live.LiveCommand
import com.wangzan101.mika.core.live.MouseButton
import com.wangzan101.mika.core.live.OverlayBounds
import com.wangzan101.mika.core.live.OverlayModel
import com.wangzan101.mika.core.live.OverlayPoint
import com.wangzan101.mika.core.live.OverlayValidation
import com.wangzan101.mika.core.live.ParseResult
import com.wangzan101.mika.core.live.PictureMap
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Sessão "live" (Joyride) sobre um [ScreenPort]: traduz [LiveCommand] já
 * validado pelo [CommandParser] em gestos/teclas, com o [InputGate] como
 * portão — input só despacha com token da observação corrente e frame
 * aceito depois dela.
 *
 * Protocolo (mapa já decodificado, ex. via [fromJson]):
 * - `{"type":"begin"}` abre/reabre o portão (limpa stop; serial do parser
 *   continua monotônico entre aberturas — replay não ressuscita).
 * - `{"type":"frame","stamp":N,"width":W,"height":H,"target":"pkg"?}`
 *   registra o frame visto: [PictureMap] (bounds do parser) + observe +
 *   acceptFrame no gate, nessa ordem (frame depois da observação libera).
 * - demais tipos são o vocabulário fechado do [CommandParser].
 *
 * Garantias:
 * - [ParseResult.Invalid]/[ParseResult.Fatal] nunca executam; devolvem erro
 *   estruturado (`error=live_invalid|live_fatal`, `reason`, `skipped`).
 *   Fatal também fecha o gate (a sessão caiu; só `begin` reabre).
 * - Stop/Hangup sempre passam: sem gate, sem stamp, mesmo parado/encerrado
 *   (idempotentes). Stop cancela o gesto contínuo e barra input até `begin`;
 *   Hangup fecha gate+overlay e encerra a sessão live.
 * - Input passa por `gate.dispatch(token)`: a reivindicação é síncrona sob o
 *   lock do gate; a execução suspensa roda logo depois, com reconferência de
 *   `isCurrent` — um interrupt entre reivindicar e executar cancela antes do
 *   gesto sair. (Rodar o gesto suspenso dentro do lock do gate travaria
 *   interrupt/cancel atrás do Binder.)
 * - Limites honestos do toque Android: botão != left, hotkey com modificador
 *   (sem porta de acorde) e hold de tecla (sem key-down/up separados) não são
 *   fingidos — hotkey/hold devolvem `live_unsupported`; hold de caractere
 *   digita e espera a duração, marcado `held=false`.
 */
class LiveSession(
    private val screen: ScreenPort,
    /** Physical screen behind [screen], resolved lazily (built on first opening). */
    private val androidProvider: () -> AndroidScreen? = { null },
    holdMs: Long = DEFAULT_HOLD_MS,
    private val clockMs: () -> Long = SystemClock::uptimeMillis,
) {
    private val pictures = PictureMap()
    private val parser = CommandParser(CommandParserConfig(holdMs), pictures)
    private val overlay = OverlayModel(clockMs)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var gesture: ContinuousGesture = newGesture()
    @Volatile private var gestureSeq = 0L
    private val gate = InputGate(onCancelGesture = {
        cancelGesture(); runCatching { androidProvider()?.cancelLiveGesture() }
    })
    @Volatile private var visual: LiveOverlay? = null
    private val main = Handler(Looper.getMainLooper())
    private fun onMain(block: () -> Unit) { if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block) }
    private fun refreshVisual() { val v = visual ?: return; onMain { v.refresh() } }
    private fun openVisual(width: Int, height: Int) {
        val android = androidProvider() ?: return
        onMain {
            val bounds = OverlayBounds(width.toDouble(), height.toDouble())
            val existing = visual
            if (existing != null && existing.isOpen) {
                if (existing.bounds != bounds) existing.targetChanged(bounds) else existing.refresh()
            } else {
                visual = LiveOverlay.open(android.liveService(), bounds, overlay)
            }
        }
    }

    @Volatile private var token: InputGate.ObservationToken? = null
    @Volatile private var cursor: Pair<Int, Int>? = null
    @Volatile private var lastDims: Pair<Int, Int>? = null
    @Volatile private var stopped = false
    @Volatile var ended = false
        private set

    private fun newGesture() = ContinuousGesture(
        dispatch = { segment, done ->
            val path = segment.points.map { it.x.toInt() to it.y.toInt() }
            val android = androidProvider()
            if (android != null) {
                runCatching { android.dispatchLiveSegment(path, segment.durationMs, segment.willContinue, done) }
                    .onFailure { done(false) }
            } else scope.launch {
                val ok = runCatching {
                    screen.gesture(listOf(path), segment.durationMs) is ActionResult.Ok
                }.getOrDefault(false)
                done(ok)
            }
        },
        scheduler = ContinuousGesture.Scheduler { delayMs, task ->
            val job: Job = scope.launch { delay(delayMs); task() }
            ContinuousGesture.Cancellable { job.cancel() }
        },
    )

    private fun cancelGesture() {
        runCatching { gesture.cancel(gestureSeq) }
    }

    /** Abre o portão numa geração nova; limpa stop/cursor, mantém serial e frames. */
    fun begin(): JsonObject {
        // Explicit (re)begin supersedes any gesture still in flight.
        cancelGesture(); runCatching { androidProvider()?.cancelLiveGesture() }
        ended = false
        stopped = false
        cursor = null
        overlay.open()
        androidProvider()?.attachInputGate(gate)
        lastDims?.let { openVisual(it.first, it.second) }
        token = gate.begin()
        return ok("begin")
    }

    /** Stop do stream/sessão: barra input até novo begin, cancela gesto. Idempotente. */
    fun stop() {
        stopped = true
        gate.cancel { cancelGesture() }
    }

    /** Fecha gate+overlay e cancela gesto. Idempotente; `begin` reabre. */
    fun close() {
        cancelGesture()
        gate.end()
        androidProvider()?.attachInputGate(null)
        val v = visual; visual = null
        if (v != null) onMain { v.close() } // also closes the shared model
        overlay.close()
        token = null
    }

    /** Registra frame visto (stamp crescente). Ver contrato no topo. */
    fun registerFrame(stamp: Long, width: Int, height: Int, target: String?): JsonObject {
        if (ended) return error("live_ended", "hangup")
        // Frame never (re)opens: only explicit begin does (also after stop).
        if (stopped) return error("live_stopped", "begin_to_resume")
        if (!gate.isOpen) return error("live_not_begun", "begin_first")
        if (width <= 0 || height <= 0) return error("live_invalid", "frame_size")
        if (!pictures.register(stamp, Frame(width, height)))
            return error("live_invalid", "stamp_not_increasing", skipped = true)
        // Tamanho novo invalida observação/coordenadas antigas antes de observar.
        if (lastDims != null && lastDims != width to height) gate.resize(width, height)
        lastDims = width to height
        androidProvider()?.attachInputGate(gate)
        openVisual(width, height)
        token = gate.observe(target, InputGate.Bounds(0, 0, width, height))
        if (!gate.acceptFrame(stamp, width, height))
            return error("live_invalid", "frame_not_accepted", skipped = true)
        return ok("frame") { put("stamp", stamp); put("width", width); put("height", height) }
    }

    suspend fun handle(input: Map<String, Any?>): JsonObject {
        when (input["type"] as? String) {
            "begin" -> return begin()
            "frame" -> {
                val stamp = (input["stamp"] as? Number)?.toLong()
                    ?: return error("live_invalid", "missing_or_non_integer_stamp")
                val width = (input["width"] as? Number)?.toInt()
                    ?: return error("live_invalid", "missing_or_non_integer_width")
                val height = (input["height"] as? Number)?.toInt()
                    ?: return error("live_invalid", "missing_or_non_integer_height")
                return registerFrame(stamp, width, height, input["target"] as? String)
            }
        }
        return when (val parsed = parser.parse(input)) {
            is ParseResult.Invalid ->
                error("live_invalid", parsed.reason, skipped = parsed.skipped)
            is ParseResult.Fatal -> {
                // Violação de protocolo: nada executa e a sessão cai (só begin reabre),
                // exceto que stop/hangup continuam passando pelo parser depois disto.
                if (input["type"] !in setOf("stop", "hangup")) { close(); ended = true }
                error("live_fatal", parsed.reason)
            }
            is ParseResult.Ok -> execute(parsed)
        }
    }

    private suspend fun execute(parsed: ParseResult.Ok): JsonObject {
        val cmd = parsed.command
        // Emergência primeiro: stop/hangup nunca esperam gate/stamp/estado.
        when (cmd) {
            LiveCommand.Stop -> {
                stopped = true
                gate.cancel { cancelGesture() }
                return ok("stop", parsed)
            }
            LiveCommand.Hangup -> {
                close()
                ended = true
                return ok("hangup", parsed)
            }
            else -> Unit
        }
        if (ended) return error("live_ended", "hangup", parsed)
        if (!gate.isOpen) return error("live_not_begun", "begin_first", parsed)
        if (stopped && cmd.isInput) return error("live_stopped", "begin_to_resume", parsed)

        if (cmd.isInput && cmd !is LiveCommand.Release) {
            var claimed = false
            val dispatched = gate.dispatch(token) { claimed = true }
            if (!dispatched || !claimed || !gate.isCurrent(token))
                return error("live_stale", "no_current_frame", parsed, skipped = true)
        }
        // Release é cancelamento: sempre passa, como stop.
        if (cmd is LiveCommand.Release) gate.cancel { cancelGesture() }

        val frame = pictures.resolve(parsed.stamp)
        return try {
            translate(cmd, frame, parsed)
        } catch (e: Exception) {
            error("live_failed", e.javaClass.simpleName, parsed)
        }
    }

    private suspend fun translate(cmd: LiveCommand, frame: Frame?, p: ParseResult.Ok): JsonObject {
        return when (cmd) {
            is LiveCommand.Move -> {
                val (x, y) = resolve(cmd.x, cmd.y, cmd.relative, frame)
                    ?: return error("live_invalid", "move_without_cursor_or_frame", p)
                cursor = x to y
                frame?.let { overlay.moveCursor(OverlayPoint(x.toDouble(), y.toDouble()), bounds(it)) }; refreshVisual()
                ok("move", p) { put("x", x); put("y", y) }
            }
            is LiveCommand.Click -> {
                if (cmd.button != MouseButton.LEFT)
                    return error("live_unsupported", "button_${cmd.button.name.lowercase()}", p)
                val (x, y) = cursor ?: return error("live_invalid", "click_without_cursor", p)
                val result = when (cmd.count) {
                    1 -> screen.tapXY(x, y)
                    2 -> screen.doubleTapXY(x, y)
                    else -> screen.doubleTapXY(x, y).let {
                        if (it is ActionResult.Ok) screen.tapXY(x, y) else it
                    }
                }
                result.toJson("click", p)
            }
            is LiveCommand.Drag -> drag(cmd, frame, p)
            is LiveCommand.Release -> ok("release", p) // gesto já cancelado em execute()
            is LiveCommand.Scroll -> {
                val (x, y) = cursor ?: return error("live_invalid", "scroll_without_cursor", p)
                val f = frame ?: return error("live_invalid", "scroll_without_frame", p)
                // Conteúdo segue o delta: o dedo vai ao contrário, preso ao frame.
                val x2 = (x - cmd.dx).coerceIn(0, f.width - 1)
                val y2 = (y - cmd.dy).coerceIn(0, f.height - 1)
                if (x2 == x && y2 == y) error("live_invalid", "scroll_clamped_to_noop", p)
                else screen.swipe(x, y, x2, y2, SCROLL_MS).toJson("scroll", p)
            }
            is LiveCommand.Press -> press(cmd.key, cmd.character, p)
            is LiveCommand.Hotkey -> {
                val main = cmd.keys.singleOrNull { it !in MODIFIERS }
                if (main == null || cmd.keys.any { it in MODIFIERS })
                    error("live_unsupported", "hotkey_chord", p)
                else press(main, null, p)
            }
            is LiveCommand.Hold -> {
                if (cmd.key != null) error("live_unsupported", "hold_key", p)
                else {
                    val r = press(null, cmd.character, p)
                    if (r["ok"] == JsonPrimitive(true)) {
                        delay(cmd.durationMs)
                        ok("hold", p) { put("held", false); put("durationMs", cmd.durationMs) }
                    } else r
                }
            }
            is LiveCommand.Text -> screen.typeText(null, null, cmd.text).toJson("text", p)
            is LiveCommand.Sleep -> { delay(cmd.ms); ok("sleep", p) { put("ms", cmd.ms) } }
            is LiveCommand.Ink -> {
                val f = frame ?: return error("live_invalid", "ink_without_frame", p)
                val xy = cmd.points.flatMap { listOf(it.x.toDouble(), it.y.toDouble()) }
                when (val v = overlay.addStroke(xy, cmd.width.toDouble(), bounds(f))) {
                    is OverlayValidation.Valid -> { refreshVisual(); ok("ink", p) {
                        put("points", cmd.points.size); cmd.color?.let { put("color", it) }
                    } }
                    is OverlayValidation.Invalid ->
                        error("live_invalid", "overlay_${v.reason.name.lowercase()}", p)
                }
            }
            is LiveCommand.Label -> {
                val f = frame
                val lx = cmd.x; val ly = cmd.y
                val v: OverlayValidation<*> = if (lx != null && ly != null && f != null)
                    overlay.addText(
                        OverlayPoint(lx.toDouble(), ly.toDouble()),
                        cmd.text, LABEL_SIZE, bounds(f),
                    )
                else overlay.announce(cmd.text)
                when (v) {
                    is OverlayValidation.Valid -> { refreshVisual(); ok("label", p) }
                    is OverlayValidation.Invalid ->
                        error("live_invalid", "overlay_${v.reason.name.lowercase()}", p)
                }
            }
            LiveCommand.Stop, LiveCommand.Hangup -> ok("noop", p) // tratados em execute()
        }
    }

    /** Drag como gesto contínuo down→move→up; espera o fim (teto curto). */
    private suspend fun drag(cmd: LiveCommand.Drag, frame: Frame?, p: ParseResult.Ok): JsonObject {
        val from = cursor ?: return error("live_invalid", "drag_without_cursor", p)
        val to = resolve(cmd.x, cmd.y, cmd.relative, frame)
            ?: return error("live_invalid", "drag_without_frame", p)
        if (gesture.currentState == ContinuousGesture.State.FAILED) gesture = newGesture()
        val android = androidProvider()
        val sessionToken = if (android != null) runCatching { android.beginLiveContinuous() }.getOrNull() else null
        try { return dragInner(from, to, p) } finally { if (sessionToken != null) android?.endLiveContinuous(sessionToken) }
    }

    private suspend fun dragInner(from: Pair<Int, Int>, to: Pair<Int, Int>, p: ParseResult.Ok): JsonObject {
        val id = ++gestureSeq
        if (!gesture.down(id, from.first.toFloat(), from.second.toFloat()))
            return error("live_failed", "gesture_down_rejected", p)
        // down é assíncrono (callback do segmento): espera ACTIVE antes do move.
        val active = withTimeoutOrNull(SEGMENT_WAIT_MS) {
            while (gesture.currentState == ContinuousGesture.State.PENDING_DOWN) delay(2)
            gesture.currentState == ContinuousGesture.State.ACTIVE
        } ?: false
        if (!active) { cancelGesture(); return error("live_failed", "gesture_down_timeout", p) }
        if (!gesture.move(id, to.first.toFloat(), to.second.toFloat())) {
            cancelGesture(); return error("live_failed", "gesture_move_rejected", p)
        }
        val moved = withTimeoutOrNull(SEGMENT_WAIT_MS) {
            while (gesture.currentState == ContinuousGesture.State.PENDING_MOVE) delay(2)
            gesture.currentState == ContinuousGesture.State.ACTIVE
        } ?: false
        if (!moved) { cancelGesture(); return error("live_failed", "gesture_move_timeout", p) }
        gesture.up(id)
        val done = withTimeoutOrNull(SEGMENT_WAIT_MS) {
            while (gesture.isPending) delay(2)
            gesture.currentState == ContinuousGesture.State.IDLE
        } ?: false
        if (!done) return error("live_failed", "gesture_release_unconfirmed", p)
        cursor = to
        return ok("drag", p) { put("x", to.first); put("y", to.second) }
    }

    private suspend fun press(key: String?, character: Char?, p: ParseResult.Ok): JsonObject {
        if (character != null) return screen.typeText(null, null, character.toString()).toJson("press", p)
        val code = key?.let { KEYCODES[it] }
            ?: return error("live_unsupported", "key_${key ?: "none"}", p)
        return screen.pressKey(code).toJson("press", p)
    }

    private fun resolve(x: Int, y: Int, relative: Boolean, frame: Frame?): Pair<Int, Int>? {
        if (!relative) return x to y
        val (cx, cy) = cursor ?: return null
        val f = frame ?: return null
        return (cx + x).coerceIn(0, f.width - 1) to (cy + y).coerceIn(0, f.height - 1)
    }

    private fun bounds(f: Frame) = OverlayBounds(f.width.toDouble(), f.height.toDouble())

    private fun ActionResult.toJson(type: String, p: ParseResult.Ok): JsonObject = when (this) {
        is ActionResult.Ok -> ok(type, p)
        is ActionResult.Failed -> error("live_failed", reason, p)
    }

    private fun ok(
        type: String,
        p: ParseResult.Ok? = null,
        extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
    ) = buildJsonObject {
        put("ok", true); put("type", type); put("executed", true)
        p?.let { put("serial", it.serial); put("stamp", it.stamp) }
        extra()
    }

    private fun error(
        code: String,
        reason: String,
        p: ParseResult.Ok? = null,
        skipped: Boolean = false,
    ) = buildJsonObject {
        put("ok", false); put("error", code); put("reason", reason)
        put("executed", false); put("skipped", skipped)
        p?.let { put("serial", it.serial); put("stamp", it.stamp) }
    }

    companion object {
        const val DEFAULT_HOLD_MS = 10_000L
        private const val SCROLL_MS = 300L
        private const val SEGMENT_WAIT_MS = 5_000L
        private const val LABEL_SIZE = 16.0
        private val MODIFIERS = setOf("ctrl", "alt", "shift", "meta")
        // Vocabulário do CommandParser -> Android keycodes (só os com porta real).
        private val KEYCODES: Map<String, Int> = mapOf(
            "enter" to 66, "escape" to 111, "tab" to 61, "space" to 62,
            "backspace" to 67, "delete" to 112, "insert" to 124,
            "home" to 122, "end" to 123, "pageup" to 92, "pagedown" to 93,
            "up" to 19, "down" to 20, "left" to 21, "right" to 22,
        ) + ('a'..'z').associate { it.toString() to (29 + (it - 'a')) } +
            ('0'..'9').associate { it.toString() to (7 + (it - '0')) } +
            (1..12).associate { "f$it" to (130 + it) }

        /** JsonObject -> mapa que o [CommandParser] espera (inteiro vira Long). */
        fun fromJson(obj: JsonObject): Map<String, Any?> = obj.mapValues { (_, v) -> decode(v) }

        private fun decode(v: JsonElement): Any? = when (v) {
            JsonNull -> null
            is JsonObject -> fromJson(v)
            is JsonArray -> v.map { decode(it) }
            is JsonPrimitive -> when {
                v.isString -> v.content
                v.booleanOrNull != null -> v.booleanOrNull
                v.longOrNull != null -> v.longOrNull
                else -> v.doubleOrNull
            }
            else -> null
        }
    }
}
