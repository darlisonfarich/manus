// phone.macro — uma viagem só faz a tarefa inteira (2026-12-01).
//
// Medido pelo dono: cada comando phone.* custa ~5–7 s de ida e volta (VM → nuvem → app → volta), e
// "trocar a música por busca" levou 1:09 em 11 comandos. Aqui a sequência inteira viaja UMA vez e roda
// no aparelho, passo a passo, sem voltar à VM entre os passos.
//
// O motor NÃO tem caminho próprio até a tela: cada passo usa exatamente as duas portas que o link já
// usa — a leitura passiva checada (a mesma do phone.get_tree: tela protegida, frame preto, app
// sensível, sessão trocada → recusa) e a ação phone.* com request_id próprio (a mesma do phone.tap /
// phone.type_text / ...: portão de escrita, guard de ações sem efeito, aprovação, tela em uso pelo
// usuário). Recusa em qualquer passo = a macro para ali; nada é tentado "por fora". O portão do
// despachante vale na entrada (phone.macro é escrita) e o host reconfere controle e escrita a cada passo.
package com.darlisonfarich.gadgetlink.commands

import java.util.Locale
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** As duas portas que a macro tem até o aparelho — as mesmas dos comandos avulsos do link. */
interface MacroDevice {
    /** A leitura passiva checada (caminho do phone.get_tree). Recusa = [CommandException] com o código da taxonomia. */
    fun readTree(): JsonObject

    /** Uma ação phone.* pelo mesmo caminho do comando avulso; [args] já traz o request_id próprio do passo. */
    fun act(command: String, args: JsonObject): CommandResult
}

/** Relógio e espera injetáveis (os testes rodam a árvore simulada sem dormir de verdade). */
class MacroClock(val now: () -> Long = System::currentTimeMillis, val sleep: (Long) -> Unit = { Thread.sleep(it) })

object PhoneMacro {
    const val NAME = "phone.macro"
    const val MAX_STEPS = 30
    const val DEFAULT_STEP_TIMEOUT_MS = 5_000L
    const val MAX_STEP_TIMEOUT_MS = 20_000L
    const val MAX_WAIT_MS = 10_000L
    const val DEFAULT_REPORT_TIMEOUT_MS = 3_000L
    /** Prazo do comando no despachante. */
    const val COMMAND_TIMEOUT_MS = 60_000L
    /** O motor encerra antes do despachante, para devolver o progresso em vez de ser interrompido mudo. */
    const val BUDGET_MS = 55_000L
    /** Intervalo entre leituras enquanto a tela não assentou ou o alvo ainda não apareceu. */
    const val POLL_MS = 200L
    /** Sem `field`, quanto o type_text espera um campo editável aparecer antes de digitar no campo focado. */
    const val FOCUS_GRACE_MS = 1_500L
    private const val MAX_NAME_OUT = 120
    private const val MAX_ROW = 4
    private const val MAX_REPORT = 3

    val OPS = setOf("open_app", "tap_text", "tap_desc", "type_text", "wait_text", "media", "volume", "key", "wait_ms")
    private val MEDIA = setOf("next", "previous", "play_pause")
    private val KEYS = setOf("back", "home", "enter")
    private val MATCHES = setOf("exact", "contains", "prefix")
    private val SAFE = Regex("[a-z0-9_]{1,40}")
    private val VAR_NAME = Regex("[A-Za-z_][A-Za-z0-9_]{0,31}")
    private val PLACEHOLDER = Regex("\\{\\{([^{}]*)\\}\\}")
    /** Papéis (nome de classe Android) de campo de texto. */
    private val EDITABLE_ROLE = Regex("(?i)(edittext|autocomplete|searchview|textfield|textinput)")

    // ---------------------------------------------------------------- modelo

    enum class Match { EXACT, CONTAINS, PREFIX }

    /**
     * Quem procurar na árvore: um ou mais textos alternativos, como casar, papel opcional e qual
     * ocorrência (de cima pra baixo). [indexGiven] diz se quem chamou escolheu a ocorrência: sem
     * escolha, mais de uma ocorrência pra tocar é ambiguidade nomeada (build 79), não "a primeira
     * que aparecer" — tocar no elemento errado em silêncio é pior que parar e dizer o porquê.
     */
    class Selector(
        val texts: List<String>, val match: Match, val role: String?, val index: Int,
        val includeResourceId: Boolean, val indexGiven: Boolean = true,
    )

    sealed class Step(val op: String) {
        class OpenApp(val pkg: String, val cold: Boolean?, val target: String?) : Step("open_app")
        class Tap(op: String, val selector: Selector, val timeoutMs: Long) : Step(op)
        class Type(val text: String, val field: Selector?, val enter: Boolean, val timeoutMs: Long) : Step("type_text")
        class WaitText(val selector: Selector, val timeoutMs: Long) : Step("wait_text")
        class Media(val action: String) : Step("media")
        /** Build 61: o volume de mídia do celular direto no nível (phone.volume level), sem tela. */
        class Volume(val level: Int) : Step("volume")
        class Key(val key: String) : Step("key")
        class WaitMs(val ms: Long) : Step("wait_ms")
    }

    class Macro(val steps: List<Step>, val report: Selector?, val reportTimeoutMs: Long)

    // ---------------------------------------------------------------- contrato

    fun spec(
        device: () -> MacroDevice,
        replayScope: (() -> String?)? = null,
        note: (String) -> Unit = {},
        clock: MacroClock = MacroClock(),
    ) = CommandSpec(
        name = NAME,
        description = "Run a whole known phone task in ONE call: an ordered list of steps executed on the phone itself, " +
            "each through the same checked read and gated action path as the single phone.* commands (no round trip " +
            "between steps). Ops: open_app{package,cold?,target?}, tap_text/tap_desc{text|any,match?,role?,index?,timeout_ms?}, " +
            "type_text{text,field?,field_match?,enter?,timeout_ms?}, wait_text{text|any,match?,role?,timeout_ms?}, " +
            "media{action: next|previous|play_pause}, volume{level: 0-100}, key{key: back|home|enter}, wait_ms{ms}. match: exact (default), " +
            "contains or prefix, case-insensitive; matches are ordered topmost first and contains/prefix take the topmost. " +
            "An exact-match tap whose text appears on more than one element stops with reason=ambiguous_match unless index " +
            "picks the occurrence (index=0 is the topmost). " +
            "Repeating the same tap on an unchanged screen stops with reason=repeated_tap_no_change. \"{{name}}\" in any text is " +
            "replaced by vars.name. Stops at the first failing step; the error detail names the step, op, completed " +
            "count and reason. Success returns per-step results, the last tapped element and its row, and the optional report.",
        required = linkedMapOf(
            "steps" to ParamSpec(ParamType.ARRAY, "Ordered steps, each an object with op and its fields. [1–$MAX_STEPS items]"),
            "request_id" to ParamSpec(ParamType.STRING, "Unique UUID idempotency key for this macro; each step derives its own. [max 64 chars]"),
        ),
        optional = linkedMapOf(
            "vars" to ParamSpec(ParamType.OBJECT, "String values substituted for {{name}} in step texts (e.g. the search query)."),
            "report" to ParamSpec(ParamType.OBJECT, "Selector {text|any,match?,role?,timeout_ms?} read once after the last step; matching element texts are returned (e.g. the now-playing title)."),
        ),
        timeoutMs = COMMAND_TIMEOUT_MS,
        writes = true,
        implemented = true,
        replayScope = replayScope,
    ) { params ->
        val requestId = (params["request_id"] as JsonPrimitive).content
        var engine: Engine? = null
        val result = when (val parsed = parse(params)) {
            is Parsed.Bad -> CommandResult.Err(ErrorCode.EXECUTOR_ERROR, parsed.detail)
            is Parsed.Good -> Engine(device(), clock, requestId).also { engine = it }.run(parsed.macro)
        }
        // Só códigos e números (o detail é vocabulário fixo): nada de conteúdo de tela no log do link.
        // Build 63: o tempo de cada passo também, no sucesso e na falha — a prova no aparelho é medida, não estimada.
        runCatching {
            val timeline = engine?.let { " " + it.timeline() }.orEmpty()
            note(if (result is CommandResult.Err) "phone: $NAME ${result.code.wire} ${result.detail.orEmpty()}$timeline"
                else "phone: $NAME ok$timeline")
        }
        result
    }

    // ---------------------------------------------------------------- leitura dos parâmetros

    sealed class Parsed {
        class Good(val macro: Macro) : Parsed()
        class Bad(val detail: String) : Parsed()
    }

    private class Invalid(val detail: String) : RuntimeException(detail)

    fun parse(params: JsonObject): Parsed = try {
        val vars = parseVars(params["vars"])
        val raw = params["steps"] as? JsonArray ?: throw Invalid("invalid_macro field=steps")
        if (raw.isEmpty() || raw.size > MAX_STEPS) throw Invalid("invalid_macro field=steps reason=count")
        val steps = raw.mapIndexed { i, e -> parseStep(i + 1, e as? JsonObject ?: throw Invalid("invalid_macro step=${i + 1} reason=not_object"), vars) }
        val reportObj = params["report"]?.takeUnless { it is JsonNull }
        val report = reportObj?.let {
            val o = it as? JsonObject ?: throw Invalid("invalid_macro field=report")
            checkKeys("report", o, setOf("text", "any", "match", "role", "timeout_ms"))
            selector("report", o, vars, includeResourceId = false)
        }
        val reportTimeout = (reportObj as? JsonObject)?.let { timeout("report", it, DEFAULT_REPORT_TIMEOUT_MS) } ?: DEFAULT_REPORT_TIMEOUT_MS
        Parsed.Good(Macro(steps, report, reportTimeout))
    } catch (e: Invalid) {
        Parsed.Bad(e.detail)
    }

    private fun parseVars(e: JsonElement?): Map<String, String> {
        if (e == null || e is JsonNull) return emptyMap()
        val o = e as? JsonObject ?: throw Invalid("invalid_macro field=vars")
        return o.mapValues { (k, v) ->
            if (!VAR_NAME.matches(k)) throw Invalid("invalid_macro field=vars reason=name")
            (v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw Invalid("invalid_macro field=vars reason=not_string")
        }
    }

    private fun parseStep(n: Int, o: JsonObject, vars: Map<String, String>): Step {
        val where = "step=$n"
        val op = str(where, o, "op") ?: throw Invalid("invalid_macro $where field=op")
        if (op !in OPS) throw Invalid("invalid_macro $where reason=unknown_op")
        return when (op) {
            "open_app" -> {
                checkKeys(where, o, setOf("op", "package", "cold", "target"))
                val pkg = sub(where, str(where, o, "package") ?: throw Invalid("invalid_macro $where field=package"), vars)
                val target = str(where, o, "target")?.also { if (it != "virtual" && it != "main") throw Invalid("invalid_macro $where field=target") }
                Step.OpenApp(pkg, bool(where, o, "cold"), target)
            }
            "tap_text", "tap_desc" -> {
                checkKeys(where, o, setOf("op", "text", "any", "match", "role", "index", "timeout_ms"))
                Step.Tap(op, selector(where, o, vars, includeResourceId = op == "tap_desc"), timeout(where, o, DEFAULT_STEP_TIMEOUT_MS))
            }
            "wait_text" -> {
                checkKeys(where, o, setOf("op", "text", "any", "match", "role", "index", "timeout_ms"))
                Step.WaitText(selector(where, o, vars, includeResourceId = false), timeout(where, o, DEFAULT_STEP_TIMEOUT_MS))
            }
            "type_text" -> {
                checkKeys(where, o, setOf("op", "text", "field", "field_match", "enter", "timeout_ms"))
                val text = sub(where, str(where, o, "text") ?: throw Invalid("invalid_macro $where field=text"), vars)
                if (text.isEmpty() || text.length > 10_000) throw Invalid("invalid_macro $where field=text")
                val field = str(where, o, "field")?.let {
                    Selector(listOf(sub(where, it, vars)), match(where, o, "field_match"), null, 0, includeResourceId = false)
                }
                Step.Type(text, field, bool(where, o, "enter") ?: false, timeout(where, o, DEFAULT_STEP_TIMEOUT_MS))
            }
            "media" -> {
                checkKeys(where, o, setOf("op", "action"))
                Step.Media(str(where, o, "action")?.takeIf { it in MEDIA } ?: throw Invalid("invalid_macro $where field=action"))
            }
            "volume" -> {
                checkKeys(where, o, setOf("op", "level"))
                val level = (o["level"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
                    ?.takeIf { it in 0..100 } ?: throw Invalid("invalid_macro $where field=level")
                Step.Volume(level)
            }
            "key" -> {
                checkKeys(where, o, setOf("op", "key"))
                Step.Key(str(where, o, "key")?.takeIf { it in KEYS } ?: throw Invalid("invalid_macro $where field=key"))
            }
            else -> {
                checkKeys(where, o, setOf("op", "ms"))
                val ms = (o["ms"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
                    ?.takeIf { it in 1..MAX_WAIT_MS } ?: throw Invalid("invalid_macro $where field=ms")
                Step.WaitMs(ms)
            }
        }
    }

    private fun checkKeys(where: String, o: JsonObject, allowed: Set<String>) {
        if (o.keys.any { it !in allowed }) throw Invalid("invalid_macro $where reason=unknown_field")
    }

    private fun str(where: String, o: JsonObject, key: String): String? {
        val v = o[key] ?: return null
        if (v is JsonNull) return null
        return (v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw Invalid("invalid_macro $where field=$key")
    }

    private fun bool(where: String, o: JsonObject, key: String): Boolean? {
        val v = o[key] ?: return null
        if (v is JsonNull) return null
        return (v as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: throw Invalid("invalid_macro $where field=$key")
    }

    private fun timeout(where: String, o: JsonObject, default: Long): Long {
        val v = o["timeout_ms"] ?: return default
        if (v is JsonNull) return default
        return (v as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it in 1..MAX_STEP_TIMEOUT_MS }
            ?: throw Invalid("invalid_macro $where field=timeout_ms")
    }

    private fun match(where: String, o: JsonObject, key: String): Match {
        val m = str(where, o, key) ?: return Match.EXACT
        if (m !in MATCHES) throw Invalid("invalid_macro $where field=$key")
        return Match.valueOf(m.uppercase(Locale.ROOT))
    }

    private fun selector(where: String, o: JsonObject, vars: Map<String, String>, includeResourceId: Boolean): Selector {
        val single = str(where, o, "text")
        val anyEl = o["any"]?.takeUnless { it is JsonNull }
        if ((single == null) == (anyEl == null)) throw Invalid("invalid_macro $where reason=text_or_any")
        val texts = if (single != null) listOf(single) else {
            val arr = anyEl as? JsonArray ?: throw Invalid("invalid_macro $where field=any")
            if (arr.isEmpty() || arr.size > 10) throw Invalid("invalid_macro $where field=any")
            arr.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: throw Invalid("invalid_macro $where field=any") }
        }
        val subbed = texts.map { sub(where, it, vars) }
        if (subbed.any { norm(it).isEmpty() || it.length > 200 }) throw Invalid("invalid_macro $where field=text")
        val index = (o["index"] as? JsonPrimitive)?.let { p -> p.takeIf { !it.isString }?.intOrNull?.takeIf { it in 0..20 } ?: throw Invalid("invalid_macro $where field=index") } ?: 0
        return Selector(subbed, match(where, o, "match"), str(where, o, "role"), index, includeResourceId,
            indexGiven = o["index"] != null && o["index"] !is JsonNull)
    }

    private fun sub(where: String, s: String, vars: Map<String, String>): String =
        PLACEHOLDER.replace(s) { m -> vars[m.groupValues[1]] ?: throw Invalid("invalid_macro $where reason=unknown_var") }

    // ---------------------------------------------------------------- árvore

    /** Um elemento da leitura passiva: só o que a macro precisa. */
    class Element(val ref: String, val role: String, val name: String, val resourceId: String?, val bounds: List<Int>?, val cx: Int, val cy: Int) {
        val top get() = bounds?.getOrNull(1) ?: cy
        val bottom get() = bounds?.getOrNull(3) ?: cy
        val left get() = bounds?.getOrNull(0) ?: cx
        val midY get() = if (bounds != null && bounds.size == 4) (bounds[1] + bounds[3]) / 2 else cy
    }

    class Screen(val snapshotId: String?, val settled: Boolean, val currentApp: String?, val viewportHeight: Int?, val elements: List<Element>) {
        /**
         * Build 79: índice do snapshot por nome normalizado (e por resourceId normalizado, pro
         * tap_desc), montado uma vez por leitura — a busca exata vira consulta, e contains/prefix
         * varrem só os nomes distintos, não cada elemento de novo a cada passo/poll.
         */
        val byName: Map<String, List<Element>> by lazy {
            elements.filter { it.name.isNotBlank() }.groupBy { norm(it.name) }
        }
        val byResource: Map<String, List<Element>> by lazy {
            elements.mapNotNull { e -> e.resourceId?.substringAfterLast('/')?.let { norm(it.replace('_', ' ')) to e } }
                .groupBy({ it.first }, { it.second })
        }

        /** Fingerprint do que a tela mostra (sem o snapshotId): igual = mesma tela pro guard de repetição. */
        val fingerprint: Long by lazy {
            var hash = -3750763034362895579L
            fun mix(text: String) {
                for (c in text) { hash = hash xor c.code.toLong(); hash *= 1099511628211L }
                hash = hash xor 0x2cL; hash *= 1099511628211L
            }
            mix(currentApp.orEmpty())
            for (e in elements) {
                mix(e.ref); mix(e.role); mix(e.name); mix(e.bounds.toString()); mix(e.resourceId.orEmpty())
            }
            hash
        }
    }

    fun screen(tree: JsonObject): Screen {
        fun s(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val elements = (tree["elements"] as? JsonArray).orEmpty().mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val ref = s(o, "ref") ?: return@mapNotNull null
            val center = o["center"] as? JsonObject
            val bounds = (o["bounds"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }?.takeIf { it.size == 4 }
            Element(ref, s(o, "role").orEmpty(), s(o, "name").orEmpty(), s(o, "resourceId"), bounds,
                (center?.get("x") as? JsonPrimitive)?.intOrNull ?: 0, (center?.get("y") as? JsonPrimitive)?.intOrNull ?: 0)
        }
        val changed = (tree["screenChangedDuringRead"] as? JsonPrimitive)?.booleanOrNull == true
        val hasWindow = (tree["hasWindow"] as? JsonPrimitive)?.booleanOrNull != false
        val vh = ((tree["viewport"] as? JsonObject)?.get("height") as? JsonPrimitive)?.intOrNull
        return Screen(s(tree, "snapshotId"), !changed && hasWindow, s(tree, "currentApp"), vh, elements)
    }

    fun norm(s: String): String = s.lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").trim()

    private fun matches(selector: Selector, e: Element): Boolean {
        if (selector.role != null && !e.role.contains(selector.role, ignoreCase = true)) return false
        val candidates = buildList {
            add(norm(e.name))
            if (selector.includeResourceId) e.resourceId?.substringAfterLast('/')?.let { add(norm(it.replace('_', ' '))) }
        }.filter { it.isNotEmpty() }
        return selector.texts.any { t ->
            val want = norm(t)
            candidates.any { c -> when (selector.match) { Match.EXACT -> c == want; Match.CONTAINS -> c.contains(want); Match.PREFIX -> c.startsWith(want) } }
        }
    }

    /**
     * Todas as ocorrências em ordem de tela (de cima pra baixo, depois da esquerda pra direita),
     * pelo índice do snapshot: exata é consulta direta; contains/prefix varrem os nomes distintos
     * do índice. Mesmo resultado da varredura elemento a elemento de antes — sem casamento difuso
     * novo: os três modos continuam sendo os mesmos, só a procura é indexada.
     */
    fun findAll(selector: Selector, screen: Screen): List<Element> {
        val found = LinkedHashSet<Element>()
        for (text in selector.texts) {
            val want = norm(text)
            if (want.isEmpty()) continue
            fun collect(index: Map<String, List<Element>>) {
                when (selector.match) {
                    Match.EXACT -> index[want]?.let(found::addAll)
                    Match.CONTAINS -> for ((name, els) in index) if (name.contains(want)) found.addAll(els)
                    Match.PREFIX -> for ((name, els) in index) if (name.startsWith(want)) found.addAll(els)
                }
            }
            collect(screen.byName)
            if (selector.includeResourceId) collect(screen.byResource)
        }
        return found
            .filter { selector.role == null || it.role.contains(selector.role, ignoreCase = true) }
            .sortedWith(compareBy<Element>({ it.top }, { it.left }))
    }

    /** A ocorrência escolhida ([Selector.index]) em ordem de tela, ou null. */
    fun find(selector: Selector, screen: Screen): Element? =
        findAll(selector, screen).getOrNull(selector.index)

    private fun editable(e: Element) = EDITABLE_ROLE.containsMatchIn(e.role)

    /** Os textos da mesma linha visual do elemento tocado (título + subtítulo de um resultado de lista). */
    fun row(target: Element, screen: Screen): List<String> {
        val b = target.bounds ?: return emptyList()
        val h = (b[3] - b[1]).coerceAtLeast(1)
        val cap = screen.viewportHeight?.let { it * 4 / 100 } ?: h
        val ext = minOf(h * 3 / 2, cap)
        val lo = b[1] - ext
        val hi = b[3] + ext
        return screen.elements.asSequence()
            .filter { it !== target && it.name.isNotBlank() && it.midY in lo..hi }
            .sortedWith(compareBy<Element>({ it.top }, { it.left }))
            .map { clip(it.name) }.distinct().take(MAX_ROW).toList()
    }

    private fun clip(s: String) = s.replace('\n', ' ').let { if (it.length > MAX_NAME_OUT) it.take(MAX_NAME_OUT) else it }

    // ---------------------------------------------------------------- execução

    /** Um passo que parou: o código da taxonomia e um motivo curto em vocabulário fixo. */
    private class StepFailed(val code: ErrorCode, val reason: String) : RuntimeException(reason)

    class Engine(private val device: MacroDevice, private val clock: MacroClock, private val requestId: String) {
        private var attempt = 0
        private var lastScreen: Screen? = null
        private var lastTapped: Element? = null
        private var lastTappedScreen: Screen? = null
        private var budgetEnd = 0L
        private var currentStep = 0

        /** Op e duração de cada passo que rodou, o que falhou inclusive (para o log do link: só ops e números). */
        private val trace = ArrayList<Pair<String, Long>>()
        private var elapsedMs = 0L

        /** "3210ms [open_app 1800, tap_text 310, …]": a linha do Diagnóstico, nunca com texto da tela. */
        fun timeline(): String = "${elapsedMs}ms [" + trace.joinToString(", ") { (op, ms) -> "$op $ms" } + "]"

        fun run(macro: Macro): CommandResult {
            val start = clock.now()
            budgetEnd = start + BUDGET_MS
            val results = ArrayList<JsonObject>()
            for ((i, step) in macro.steps.withIndex()) {
                currentStep = i + 1
                val t0 = clock.now()
                try {
                    if (t0 >= budgetEnd) throw StepFailed(ErrorCode.TIMEOUT, "macro_budget")
                    val extra = runStep(step)
                    val ms = clock.now() - t0
                    trace += step.op to ms
                    results += JsonObject(linkedMapOf<String, JsonElement>(
                        "step" to JsonPrimitive(i + 1), "op" to JsonPrimitive(step.op), "ok" to JsonPrimitive(true),
                        "ms" to JsonPrimitive(ms),
                    ) + extra)
                } catch (f: StepFailed) {
                    trace += step.op to (clock.now() - t0)
                    elapsedMs = clock.now() - start
                    val reason = f.reason.takeIf { SAFE.matches(it) } ?: f.code.wire
                    return CommandResult.Err(f.code,
                        "failed_step=${i + 1} op=${step.op} completed=$i/${macro.steps.size} reason=$reason")
                }
            }
            elapsedMs = clock.now() - start
            val out = linkedMapOf<String, JsonElement>(
                "ok" to JsonPrimitive(true),
                "completed" to JsonPrimitive(results.size),
                "elapsed_ms" to JsonPrimitive(elapsedMs),
                "steps" to JsonArray(results),
            )
            lastTapped?.let { t ->
                out["tapped"] = JsonPrimitive(clip(t.name))
                out["tapped_row"] = JsonArray(row(t, lastTappedScreen!!).map(::JsonPrimitive))
            }
            macro.report?.let { sel ->
                // O efeito já aconteceu: o relatório nunca transforma sucesso em falha, só diz o que achou.
                val found = runCatching { report(sel, macro.reportTimeoutMs) }.getOrNull()
                if (found != null && found.isNotEmpty()) out["report"] = JsonArray(found.map(::JsonPrimitive))
                else out["report_missing"] = JsonPrimitive(true)
            }
            lastScreen?.currentApp?.let { out["currentApp"] = JsonPrimitive(it) }
            return CommandResult.Ok(JsonObject(out))
        }

        private fun runStep(step: Step): Map<String, JsonElement> = when (step) {
            is Step.OpenApp -> {
                lastTapKey = null // outra tela/contexto: o guard de repetição recomeça
                act("phone.open_app", buildMap {
                    put("package", JsonPrimitive(step.pkg))
                    step.cold?.let { put("cold", JsonPrimitive(it)) }
                    step.target?.let { put("target", JsonPrimitive(it)) }
                })
                emptyMap()
            }
            is Step.Tap -> {
                val (el, scr) = tapUntil(step.selector, step.timeoutMs)
                lastTapped = el; lastTappedScreen = scr
                mapOf("tapped" to JsonPrimitive(clip(el.name)))
            }
            is Step.WaitText -> {
                val el = waitFor(step.selector, step.timeoutMs, "text_not_found")
                mapOf("found" to JsonPrimitive(clip(el.name)))
            }
            is Step.Type -> {
                lastTapKey = null
                type(step)
                emptyMap()
            }
            is Step.Media -> { lastTapKey = null; act("phone.media", mapOf("action" to JsonPrimitive(step.action))); emptyMap() }
            is Step.Volume -> { act("phone.volume", mapOf("level" to JsonPrimitive(step.level))); emptyMap() }
            is Step.Key -> {
                lastTapKey = null
                when (step.key) {
                    "back" -> act("phone.press_back", emptyMap())
                    "home" -> act("phone.press_key", mapOf("key" to JsonPrimitive("KEYCODE_HOME")))
                    else -> act("phone.press_key", mapOf("key" to JsonPrimitive("KEYCODE_ENTER")))
                }
                emptyMap()
            }
            is Step.WaitMs -> { sleep(minOf(step.ms, (budgetEnd - clock.now()).coerceAtLeast(0))); emptyMap() }
        }

        /** Cada tentativa de ação tem request_id próprio, derivado do da macro (reenvio idêntico do invoke = mesmos ids). */
        private fun nextRequestId(): String =
            UUID.nameUUIDFromBytes("$NAME|$requestId|$currentStep|${attempt++}".toByteArray()).toString()

        private fun actRaw(command: String, args: Map<String, JsonElement>): CommandResult =
            device.act(command, JsonObject(args + ("request_id" to JsonPrimitive(nextRequestId()))))

        private fun act(command: String, args: Map<String, JsonElement>) {
            when (val r = actRaw(command, args)) {
                is CommandResult.Ok -> Unit
                is CommandResult.Err -> throw StepFailed(r.code, r.detail ?: r.code.wire)
            }
        }

        private fun deadline(timeoutMs: Long) = minOf(clock.now() + timeoutMs, budgetEnd)

        private fun sleep(ms: Long) { if (ms > 0) clock.sleep(ms) }

        /**
         * Uma leitura que serve: tela assentada (nada mudou durante a leitura, há janela). Leitura instável ou
         * janela ainda ilegível (app abrindo) = null, e quem chama tenta de novo dentro do prazo. Qualquer outra
         * recusa (portão, tela protegida, frame preto, sessão) para a macro com o código do link.
         */
        private fun read(): Screen? {
            val tree = try {
                device.readTree()
            } catch (e: CommandException) {
                if (e.code == ErrorCode.STALE_SNAPSHOT || (e.code == ErrorCode.EXECUTOR_ERROR && e.detail == "window_unreadable")) {
                    lastFailure = StepFailed(e.code, e.detail ?: e.code.wire)
                    return null
                }
                throw StepFailed(e.code, e.detail ?: e.code.wire)
            }
            val s = screen(tree)
            lastScreen = s
            if (!s.settled || s.snapshotId == null) {
                lastFailure = StepFailed(ErrorCode.STALE_SNAPSHOT, "screen_unsettled")
                return null
            }
            return s
        }

        /** O último motivo transitório visto, para o timeout dizer por que não achou (instável × ausente). */
        private var lastFailure: StepFailed? = null

        private fun waitFor(selector: Selector, timeoutMs: Long, missing: String): Element {
            val end = deadline(timeoutMs)
            lastFailure = null
            while (true) {
                val s = read()
                if (s != null) {
                    lastFailure = null
                    find(selector, s)?.let { return it }
                }
                if (clock.now() + POLL_MS > end) throw timeoutFailure(missing)
                sleep(POLL_MS)
            }
        }

        private fun timeoutFailure(missing: String): StepFailed {
            val stale = lastFailure
            if (clock.now() >= budgetEnd) return StepFailed(ErrorCode.TIMEOUT, "macro_budget")
            return stale ?: StepFailed(ErrorCode.TIMEOUT, missing)
        }

        /**
         * Build 79, guard de repetição: o último toque que deu certo (alvo + fingerprint da tela
         * em que ele caiu). Repetir o mesmo toque na mesma tela inalterada é o toque sem efeito
         * sendo tentado de novo às cegas — para com motivo nomeado em vez de tocar. Tela mudou
         * (ex.: o dígito entrou na calculadora) = outro fingerprint = toque legítimo, passa.
         */
        private var lastTapKey: String? = null
        private var lastTapFingerprint: Long? = null

        private fun tapKey(selector: Selector, el: Element): String =
            (selector.texts.joinToString("|") + "#" + selector.match + "#" + (selector.role ?: "") +
                "#" + selector.index + "#" + el.ref + "#" + el.bounds.toString())

        /** Acha e toca; se a tela mudou entre a leitura e o toque (stale), lê de novo e repete dentro do prazo do passo. */
        private fun tapUntil(selector: Selector, timeoutMs: Long): Pair<Element, Screen> {
            val end = deadline(timeoutMs)
            lastFailure = null
            while (true) {
                val s = read()
                var el: Element? = null
                if (s != null) {
                    val all = findAll(selector, s)
                    when {
                        // Build 79: texto EXATO repetido sem index escolhido não toca no primeiro em
                        // silêncio — são elementos idênticos pro seletor, escolher um é chute.
                        // Espera dentro do prazo (a tela pode assentar e desempatar); persistindo, o
                        // passo para nomeando a ambiguidade. Contains/prefix são multi-match por
                        // desenho ("a primeira música da lista") e seguem pegando o de cima.
                        all.size > 1 && !selector.indexGiven && selector.match == Match.EXACT ->
                            lastFailure = StepFailed(ErrorCode.EXECUTOR_ERROR, "ambiguous_match")
                        else -> {
                            lastFailure = null
                            el = all.getOrNull(selector.index)
                        }
                    }
                }
                if (s != null && el != null) {
                    val key = tapKey(selector, el)
                    if (key == lastTapKey && s.fingerprint == lastTapFingerprint)
                        throw StepFailed(ErrorCode.EXECUTOR_ERROR, "repeated_tap_no_change")
                    when (val r = actRaw("phone.tap", mapOf("ref" to JsonPrimitive(el.ref), "snapshotId" to JsonPrimitive(s.snapshotId!!)))) {
                        is CommandResult.Ok -> {
                            lastTapKey = key
                            lastTapFingerprint = s.fingerprint
                            return el to s
                        }
                        is CommandResult.Err ->
                            if (r.code == ErrorCode.STALE_SNAPSHOT) lastFailure = StepFailed(r.code, r.detail ?: r.code.wire)
                            else throw StepFailed(r.code, r.detail ?: r.code.wire)
                    }
                }
                if (clock.now() + POLL_MS > end) throw timeoutFailure("text_not_found")
                sleep(POLL_MS)
            }
        }

        /**
         * Digita sem coordenada: no campo cujo texto/dica casa com [Step.Type.field] ou, sem ele, no primeiro campo
         * editável da tela (o de busca, depois de tocar em "Pesquisar"). Se nenhum campo aparece na árvore em
         * [FOCUS_GRACE_MS], digita no campo que tem o foco de entrada (o executor confere a leitura de volta).
         */
        private fun type(step: Step.Type) {
            val end = deadline(step.timeoutMs)
            val graceEnd = if (step.field == null) minOf(clock.now() + FOCUS_GRACE_MS, end) else end
            lastFailure = null
            while (true) {
                val s = read()
                val field = s?.let { scr ->
                    lastFailure = null
                    if (step.field != null) find(step.field, Screen(scr.snapshotId, true, scr.currentApp, scr.viewportHeight, scr.elements.filter(::editable)))
                    else scr.elements.filter(::editable).sortedWith(compareBy<Element>({ it.top }, { it.left })).firstOrNull()
                }
                if (s != null && field != null) {
                    val args = buildMap<String, JsonElement> {
                        put("text", JsonPrimitive(step.text))
                        put("ref", JsonPrimitive(field.ref)); put("snapshotId", JsonPrimitive(s.snapshotId!!))
                        if (step.enter) put("pressEnter", JsonPrimitive(true))
                    }
                    when (val r = actRaw("phone.type_text", args)) {
                        is CommandResult.Ok -> return
                        is CommandResult.Err ->
                            if (r.code == ErrorCode.STALE_SNAPSHOT) lastFailure = StepFailed(r.code, r.detail ?: r.code.wire)
                            else throw StepFailed(r.code, r.detail ?: r.code.wire)
                    }
                }
                if (step.field == null && clock.now() + POLL_MS > graceEnd) {
                    // Nenhum campo na árvore: o campo focado (o executor recusa se nada tem o foco de entrada).
                    act("phone.type_text", buildMap {
                        put("text", JsonPrimitive(step.text))
                        if (step.enter) put("pressEnter", JsonPrimitive(true))
                    })
                    return
                }
                if (clock.now() + POLL_MS > end) throw timeoutFailure("field_not_found")
                sleep(POLL_MS)
            }
        }

        private fun report(selector: Selector, timeoutMs: Long): List<String> {
            val end = minOf(clock.now() + timeoutMs, budgetEnd + 2_000)
            while (true) {
                val s = read()
                if (s != null) {
                    val all = s.elements.filter { matches(selector, it) }.sortedWith(compareBy<Element>({ it.top }, { it.left }))
                    if (all.isNotEmpty()) return all.map { clip(it.name) }.distinct().take(MAX_REPORT)
                }
                if (clock.now() + POLL_MS > end) return emptyList()
                sleep(POLL_MS)
            }
        }
    }
}
