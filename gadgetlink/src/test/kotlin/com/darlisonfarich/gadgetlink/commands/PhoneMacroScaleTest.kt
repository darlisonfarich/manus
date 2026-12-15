package com.darlisonfarich.gadgetlink.commands

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// Build 80, testador em escala: centenas de casos determinísticos parametrizados sobre o
// PhoneMacro — repetição no mesmo ponto com efeito atrasado (fake que só mostra a mudança
// depois de N leituras), sequência rápida ABAB/AABB, visor duplicado exato (actionable),
// calculadora 7+8 e 77+88 (e a grade inteira), tap_xy e reason preservado no detalhe.
// Cada caso conta 1 no contador da família (impresso) e tem assert próprio com rótulo.

private data class SEl(
    val ref: String, val role: String, val name: String, val top: Int,
    val actionable: Boolean = false, val left: Int = 100, val rid: String? = null,
)

/** Telefone simulado genérico: elementos dados por um fornecedor, ações registradas. */
private class ScalePhone(var elements: () -> List<SEl>) {
    val acts = ArrayList<Pair<String, JsonObject>>()
    var reads = 0
    var snapshot = 0
    var unsettledReads = 0
    var readRefusal: CommandException? = null
    val forced = HashMap<String, ArrayDeque<CommandResult>>()
    var beforeRead: () -> Unit = {}
    var onTapRef: (String) -> Unit = {}
    var onAct: (String, JsonObject) -> Unit = { _, _ -> }

    val taps: List<String> get() = acts.filter { it.first == "phone.tap" && it.second["ref"] != null }
        .map { it.second["ref"]!!.jsonPrimitive.content }
    val xyTaps: List<Pair<Int, Int>> get() = acts.filter { it.first == "phone.tap" && it.second["x"] != null }
        .map { it.second["x"]!!.jsonPrimitive.content.toInt() to it.second["y"]!!.jsonPrimitive.content.toInt() }

    fun tree(): JsonObject {
        reads++
        readRefusal?.let { readRefusal = null; throw it }
        beforeRead()
        val changed = unsettledReads > 0
        if (changed) unsettledReads--
        snapshot++
        return buildJsonObject {
            put("ok", true)
            put("currentApp", "test.app")
            put("snapshotId", "s$snapshot")
            put("hasWindow", true)
            put("screenChangedDuringRead", changed)
            put("viewport", buildJsonObject { put("width", 1080); put("height", 2400) })
            put("elements", buildJsonArray {
                for (e in elements()) add(buildJsonObject {
                    put("ref", e.ref); put("role", e.role); put("name", e.name)
                    put("actionable", e.actionable)
                    put("center", buildJsonObject { put("x", (e.left + 100) * 999 / 1080); put("y", (e.top + 25) * 999 / 2400) })
                    put("bounds", JsonArray(listOf(e.left, e.top, e.left + 200, e.top + 50).map(::JsonPrimitive)))
                    e.rid?.let { put("resourceId", it) }
                })
            })
        }
    }

    val device = object : MacroDevice {
        override fun readTree() = tree()
        override fun act(command: String, args: JsonObject): CommandResult {
            acts += command to args
            forced[command]?.removeFirstOrNull()?.let { return it }
            if (command == "phone.tap") args["ref"]?.let { onTapRef(it.jsonPrimitive.content) }
            onAct(command, args)
            return CommandResult.Ok(buildJsonObject { put("ok", true) })
        }
    }
}

private class ScaleClock {
    var t = 1_000_000L
    val slept = ArrayList<Long>()
    val clock = MacroClock(now = { t }, sleep = { slept += it; t += it })
}

/**
 * Visor com efeito atrasado: o toque muda o estado lógico na hora, mas o visor só mostra
 * depois de [delayReads] leituras seguintes (0 = já na próxima leitura). É o efeito que
 * demora a aparecer na árvore — a repetição tem que executar mesmo assim.
 */
private class LaggyDisplay(labels: List<String>, private val delayReads: Int, private val append: Boolean = true) {
    var logical = ""
        private set
    private var shown = ""
    private val pending = ArrayDeque<Pair<Int, String>>()
    val phone: ScalePhone

    init {
        phone = ScalePhone {
            listOf(SEl("visor", "TextView", "visor:$shown", 0)) +
                labels.mapIndexed { i, label -> SEl("btn$i", "Button", label, 100 + i * 100, actionable = true) }
        }
        phone.beforeRead = {
            val due = pending.map { (n, v) -> n - 1 to v }
            pending.clear()
            for ((n, v) in due) if (n < 0) shown = v else pending.addLast(n to v)
        }
        phone.onTapRef = { ref ->
            if (append) {
                logical += labels[ref.removePrefix("btn").toInt()]
                pending.addLast(delayReads to logical)
            }
        }
    }

    fun drain() { repeat(delayReads + 2) { phone.tree() } }
    val shownNow get() = shown
}

/** Calculadora simulada: visor não-acionável (duplica o dígito), botões acionáveis. */
private class ScaleCalc(private val delayReads: Int = 0) {
    var entry = "0"
        private set
    private var shown = "0"
    private var acc: Long? = null
    private var pendingOp: String? = null
    private var fresh = true
    private val pending = ArrayDeque<Pair<Int, String>>()
    val phone: ScalePhone
    private val labels = (0..9).map { it.toString() } + listOf("+", "-", "*", "=", "C")

    init {
        phone = ScalePhone {
            listOf(SEl("visor", "TextView", shown, 0)) +
                labels.mapIndexed { i, label -> SEl("btn$label", "Button", label, 100 + i * 60, actionable = true) }
        }
        phone.beforeRead = {
            val due = pending.map { (n, v) -> n - 1 to v }
            pending.clear()
            for ((n, v) in due) if (n < 0) shown = v else pending.addLast(n to v)
        }
        phone.onTapRef = { ref -> press(ref.removePrefix("btn")) }
    }

    private fun show() { pending.addLast(delayReads to entry) }

    private fun apply(a: Long, op: String, b: Long): Long = when (op) {
        "+" -> a + b; "-" -> a - b; "*" -> a * b; else -> b
    }

    private fun press(label: String) {
        when {
            label.all { it.isDigit() } -> {
                entry = if (fresh || entry == "0") label else entry + label
                fresh = false
            }
            label == "C" -> { entry = "0"; acc = null; pendingOp = null; fresh = true }
            label == "=" -> {
                val a = acc; val op = pendingOp
                if (a != null && op != null) entry = apply(a, op, entry.toLong()).toString()
                acc = null; pendingOp = null; fresh = true
            }
            else -> {
                val a = acc; val op = pendingOp
                acc = if (a != null && op != null && !fresh) apply(a, op, entry.toLong()) else entry.toLong()
                entry = acc.toString()
                pendingOp = label; fresh = true
            }
        }
        show()
    }

    fun drain() { repeat(delayReads + 2) { phone.tree() } }
    val shownNow get() = shown
}

private fun scaleJson(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject

class PhoneMacroScaleTest {
    companion object {
        private var total = 0
        private val perFamily = LinkedHashMap<String, Int>()

        @AfterClass
        @JvmStatic
        fun printTotal() {
            println("SCALE TOTAL casos=$total familias=$perFamily")
            assertTrue("meta de escala: >=300 casos executados (foi $total)", total >= 300)
        }
    }

    private fun counted(family: String) {
        total++
        perFamily[family] = (perFamily[family] ?: 0) + 1
    }

    private fun familyDone(family: String) = println("SCALE familia=$family casos=${perFamily[family]}")

    // ------------------------------------------------------------ infra

    private fun run(phone: ScalePhone, params: JsonObject, clock: ScaleClock = ScaleClock()): CommandResult {
        val spec = PhoneMacro.spec({ phone.device }, clock = clock.clock)
        val (checked, problem) = spec.checkParams(params)
        assertEquals(null, problem)
        return spec.handler.run(checked!!)
    }

    private fun macro(steps: List<JsonObject>, report: JsonObject? = null, vars: JsonObject? = null): JsonObject =
        buildJsonObject {
            put("request_id", "scale-${total}")
            put("steps", JsonArray(steps))
            report?.let { put("report", it) }
            vars?.let { put("vars", it) }
        }

    private fun tapText(text: String, timeoutMs: Long = 1_000, index: Int? = null, match: String? = null, op: String = "tap_text") =
        buildJsonObject {
            put("op", op); put("text", text); put("timeout_ms", timeoutMs)
            index?.let { put("index", it) }
            match?.let { put("match", it) }
        }

    private fun tapXy(x: Int, y: Int, op: String = "tap_xy") = buildJsonObject {
        put("op", op); put("x", x); put("y", y)
    }

    private fun waitMs(ms: Long) = buildJsonObject { put("op", "wait_ms"); put("ms", ms) }

    private fun ok(label: String, r: CommandResult): JsonObject {
        assertTrue("$label: esperava sucesso, veio ${(r as? CommandResult.Err)?.let { it.code.wire + " " + it.detail }}", r is CommandResult.Ok)
        return (r as CommandResult.Ok).payload.jsonObject
    }

    private fun err(label: String, r: CommandResult): CommandResult.Err {
        assertTrue("$label: esperava falha, veio sucesso", r is CommandResult.Err)
        return r as CommandResult.Err
    }

    private fun warnings(out: JsonObject): List<String?> =
        out["steps"]!!.jsonArray.map { it.jsonObject["warning"]?.jsonPrimitive?.content }

    private fun completed(out: JsonObject): Int = out["completed"]!!.jsonPrimitive.content.toInt()

    // ------------------------------------------------------------ repetição, efeito atrasado

    /**
     * Mesmo botão k vezes, visor só muda após D leituras. Build 80: repetição SEMPRE executa;
     * warning=repeated_tap_no_change só nos passos cuja leitura ainda vê a tela do toque anterior
     * (passos 2..min(k, D+1) neste fake). D=0 (efeito já visível) = nenhum aviso.
     */
    @Test
    fun repeticaoMesmoPontoComEfeitoAtrasado() {
        val fam = "repeticao_atraso"
        for (digit in 0..9) for (delay in 0..6) for (k in 2..5) {
            counted(fam)
            val label = "digito=$digit atraso=$delay repeticoes=$k"
            val display = LaggyDisplay(listOf(digit.toString()), delay)
            val out = ok(label, run(display.phone, macro(List(k) { tapText(digit.toString()) })))
            assertEquals(label, k, completed(out))
            assertEquals("$label: todos os toques executaram", List(k) { "btn0" }, display.phone.taps)
            val expected = (1..k).map { i -> if (i in 2..minOf(k, delay + 1)) "repeated_tap_no_change" else null }
            assertEquals("$label: avisos", expected, warnings(out))
            assertEquals("$label: estado logico", digit.toString().repeat(k), display.logical)
            display.drain()
            assertEquals("$label: visor alcanca o logico", display.logical, display.shownNow)
        }
        // Efeito que nunca aparece: executa todas, avisa da 2ª em diante, nunca bloqueia.
        for (k in 2..10) {
            counted(fam)
            val label = "sem_efeito k=$k"
            val display = LaggyDisplay(listOf("7"), delayReads = 0, append = false)
            val out = ok(label, run(display.phone, macro(List(k) { tapText("7") })))
            assertEquals(label, List(k) { "btn0" }, display.phone.taps)
            assertEquals(label, (1..k).map { if (it == 1) null else "repeated_tap_no_change" }, warnings(out))
        }
        familyDone(fam)
    }

    /** Repetição separada por passo não-toque zera a marca: sem aviso, mesmo com a tela parada. */
    @Test
    fun repeticaoSeparadaPorOutroPassoNaoAvisa() {
        val fam = "repeticao_separador"
        val separators: List<Pair<String, JsonObject>> = listOf(
            "wait_ms" to waitMs(1),
            "volume" to buildJsonObject { put("op", "volume"); put("level", 50) },
            "media" to buildJsonObject { put("op", "media"); put("action", "next") },
            "key" to buildJsonObject { put("op", "key"); put("key", "back") },
            "wait_text" to buildJsonObject { put("op", "wait_text"); put("text", "visor:"); put("match", "prefix") },
            "open_app" to buildJsonObject { put("op", "open_app"); put("package", "test.app") },
        )
        for (digit in 0..9) for ((name, separator) in separators) {
            counted(fam)
            val label = "digito=$digit separador=$name"
            val display = LaggyDisplay(listOf(digit.toString()), delayReads = 0, append = false)
            val out = ok(label, run(display.phone, macro(listOf(tapText(digit.toString()), separator, tapText(digit.toString())))))
            assertEquals(label, listOf("btn0", "btn0"), display.phone.taps)
            assertEquals("$label: sem aviso", listOf(null, null, null), warnings(out))
        }
        familyDone(fam)
    }

    // ------------------------------------------------------------ sequência rápida ABAB

    @Test
    fun sequenciaRapidaABABeVariantes() {
        val fam = "abab"
        val pairs = listOf(
            "A" to "B", "7" to "8", "X" to "Y", "+" to "-", "1" to "2",
            "OK" to "Voltar", "Sim" to "Nao", "a" to "b", "<" to ">", "Play" to "Pause",
        )
        // ABAB... com visor mudando e com visor parado: alternar nunca é repetição.
        for ((a, b) in pairs) for (len in listOf(4, 6, 8, 10)) for (append in listOf(true, false)) {
            counted(fam)
            val label = "ABAB $a/$b len=$len append=$append"
            val pattern = List(len) { if (it % 2 == 0) a else b }
            val display = LaggyDisplay(listOf(a, b), delayReads = 0, append = append)
            val out = ok(label, run(display.phone, macro(pattern.map { tapText(it) })))
            assertEquals(label, pattern.map { if (it == a) "btn0" else "btn1" }, display.phone.taps)
            assertEquals("$label: sem avisos", List(len) { null }, warnings(out))
            if (append) assertEquals(label, pattern.joinToString(""), display.logical)
        }
        // AABB / ABBA / AAABBB: com visor parado, aviso só onde o padrão repete o anterior.
        val patterns = listOf("AABB", "ABBA", "AAABBB", "ABABAB", "AAAA", "BBBB")
        for ((a, b) in pairs) for (pattern in patterns) for (append in listOf(true, false)) {
            counted(fam)
            val label = "padrao=$pattern $a/$b append=$append"
            val labels = pattern.map { if (it == 'A') a else b }
            val display = LaggyDisplay(listOf(a, b), delayReads = 0, append = append)
            val out = ok(label, run(display.phone, macro(labels.map { tapText(it) })))
            assertEquals(label, labels.map { if (it == a) "btn0" else "btn1" }, display.phone.taps)
            val expected = labels.indices.map { i ->
                if (!append && i > 0 && labels[i] == labels[i - 1]) "repeated_tap_no_change" else null
            }
            assertEquals("$label: avisos", expected, warnings(out))
        }
        familyDone(fam)
    }

    // ------------------------------------------------------------ visor duplicado exato

    @Test
    fun visorDuplicadoExatoDesempataPeloAcionavel() {
        val fam = "visor_duplicado"
        // Um acionável entre duplicados exatos: toca ele, esteja o visor acima ou abaixo,
        // com 0–2 visores extras e qualquer papel de botão.
        for (digit in 0..9) for (visorAbove in listOf(true, false)) for (extra in 0..2) for (role in listOf("Button", "ImageButton")) {
            counted(fam)
            val label = "digito=$digit visorAcima=$visorAbove extras=$extra role=$role"
            val d = digit.toString()
            val visors = (0..extra).map { SEl("visor$it", "TextView", d, if (visorAbove) it * 60 else 500 + it * 60) }
            val button = SEl("btn", role, d, if (visorAbove) 400 else 0, actionable = true)
            val phone = ScalePhone { visors + button }
            val out = ok(label, run(phone, macro(listOf(tapText(d, timeoutMs = 400)))))
            assertEquals(label, listOf("btn"), phone.taps)
            assertEquals(label, d, out["tapped"]!!.jsonPrimitive.content)
        }
        // Zero ou vários acionáveis: ambiguidade nomeada, nada tocado.
        for (digit in 0..9) for ((actionable, plain) in listOf(0 to 2, 0 to 3, 2 to 0, 2 to 1, 3 to 0, 3 to 2)) {
            counted(fam)
            val label = "ambiguo digito=$digit acionaveis=$actionable simples=$plain"
            val d = digit.toString()
            val els = (0 until plain).map { SEl("visor$it", "TextView", d, it * 60) } +
                (0 until actionable).map { SEl("btn$it", "Button", d, 300 + it * 60, actionable = true) }
            val phone = ScalePhone { els }
            val r = err(label, run(phone, macro(listOf(tapText(d, timeoutMs = 400)))))
            assertEquals(label, ErrorCode.EXECUTOR_ERROR, r.code)
            assertEquals(label, "failed_step=1 op=tap_text completed=0/1 reason=ambiguous_match", r.detail)
            assertTrue("$label: nada tocado", phone.taps.isEmpty())
        }
        // Index explícito manda na ocorrência (ordem de tela), acionável ou não.
        for (digit in 0..9) for (index in 0..3) {
            counted(fam)
            val label = "index digito=$digit index=$index"
            val d = digit.toString()
            val phone = ScalePhone {
                listOf(
                    SEl("visor", "TextView", d, 0),
                    SEl("btn1", "Button", d, 100, actionable = true),
                    SEl("btn2", "Button", d, 200, actionable = true),
                )
            }
            val r = run(phone, macro(listOf(tapText(d, timeoutMs = 400, index = index))))
            if (index < 3) {
                ok(label, r)
                assertEquals(label, listOf(listOf("visor", "btn1", "btn2")[index]), phone.taps)
            } else {
                val e = err(label, r)
                assertTrue(label, e.detail!!.endsWith("reason=text_not_found"))
                assertTrue(label, phone.taps.isEmpty())
            }
        }
        // Contains/prefix são multi-match por desenho: o de cima, mesmo sendo o visor.
        for (digit in 0..9) for (match in listOf("contains", "prefix")) for (visorAbove in listOf(true, false)) {
            counted(fam)
            val label = "multi digito=$digit match=$match visorAcima=$visorAbove"
            val d = digit.toString()
            val phone = ScalePhone {
                listOf(
                    SEl("visor", "TextView", d, if (visorAbove) 0 else 200),
                    SEl("btn", "Button", d, if (visorAbove) 200 else 0, actionable = true),
                )
            }
            ok(label, run(phone, macro(listOf(tapText(d, match = match)))))
            assertEquals(label, listOf(if (visorAbove) "visor" else "btn"), phone.taps)
        }
        // wait_text com duplicado exato não é ambiguidade: acha e segue.
        for (digit in 0..9) {
            counted(fam)
            val d = digit.toString()
            val phone = ScalePhone {
                listOf(SEl("visor", "TextView", d, 0), SEl("btn", "Button", d, 100, actionable = true))
            }
            val out = ok("wait dup $d", run(phone, macro(listOf(
                buildJsonObject { put("op", "wait_text"); put("text", d) },
            ))))
            assertEquals("wait dup $d", 1, completed(out))
        }
        // tap_desc: visor com o texto, botão casando pelo resourceId — um acionável desempata.
        for (digit in 0..9) {
            counted(fam)
            val label = "tap_desc dup digito=$digit"
            val phone = ScalePhone {
                listOf(
                    SEl("visor", "TextView", "btn $digit", 0),
                    SEl("btn", "Button", "Tecla $digit", 100, actionable = true, rid = "test.app:id/btn_$digit"),
                )
            }
            ok(label, run(phone, macro(listOf(tapText("btn $digit", op = "tap_desc")))))
            assertEquals(label, listOf("btn"), phone.taps)
        }
        familyDone(fam)
    }

    // ------------------------------------------------------------ calculadora

    private fun calcMacro(expr: List<String>): JsonObject = macro(expr.map { tapText(it) })

    @Test
    fun calculadora7Mais8e77Mais88() {
        val fam = "calculadora_explicita"
        counted(fam)
        val calc1 = ScaleCalc()
        val out1 = ok("7+8", run(calc1.phone, macro(
            listOf("7", "+", "8", "=").map { tapText(it) },
            report = buildJsonObject { put("text", "15") },
        )))
        assertEquals("7+8 visor", "15", calc1.entry)
        assertEquals("7+8 passos", 4, completed(out1))
        assertEquals("7+8 sem avisos", List(4) { null }, warnings(out1))
        assertEquals("7+8 report", listOf("15"), out1["report"]!!.jsonArray.map { it.jsonPrimitive.content })

        counted(fam)
        val calc2 = ScaleCalc()
        val out2 = ok("77+88", run(calc2.phone, calcMacro(listOf("7", "7", "+", "8", "8", "="))))
        assertEquals("77+88 visor", "165", calc2.entry)
        assertEquals("77+88 passos", 6, completed(out2))
        assertEquals("77+88 sem avisos (visor mudou entre os 7s)", List(6) { null }, warnings(out2))
        assertEquals(
            "77+88 toques",
            listOf("btn7", "btn7", "btn+", "btn8", "btn8", "btn="),
            calc2.phone.taps,
        )
        familyDone(fam)
    }

    @Test
    fun calculadoraGradeInteira() {
        val fam = "calculadora_grade"
        // a+b para todos os dígitos (o visor duplica o dígito no meio do caminho).
        for (a in 0..9) for (b in 0..9) {
            counted(fam)
            val label = "$a+$b"
            val calc = ScaleCalc()
            val out = ok(label, run(calc.phone, calcMacro(listOf("$a", "+", "$b", "="))))
            assertEquals(label, (a + b).toString(), calc.entry)
            assertEquals("$label sem avisos", List(4) { null }, warnings(out))
        }
        // aa+bb: repetição legítima com visor duplicado exato no segundo dígito.
        for (a in 1..9) for (b in 1..9) {
            counted(fam)
            val label = "$a$a+$b$b"
            val calc = ScaleCalc()
            val out = ok(label, run(calc.phone, calcMacro(listOf("$a", "$a", "+", "$b", "$b", "="))))
            assertEquals(label, (11 * a + 11 * b).toString(), calc.entry)
            assertEquals("$label sem avisos", List(6) { null }, warnings(out))
        }
        // Subtração e multiplicação amostradas.
        for (op in listOf("-", "*")) for (a in 0..9) for (b in listOf(0, 1, 2, 5, 9)) {
            counted(fam)
            val label = "$a$op$b"
            val calc = ScaleCalc()
            ok(label, run(calc.phone, calcMacro(listOf("$a", op, "$b", "="))))
            assertEquals(label, (if (op == "-") a - b else a * b).toString(), calc.entry)
        }
        // Encadeado a+b+c.
        for (a in listOf(1, 3, 7)) for (b in listOf(1, 3, 7)) for (c in listOf(1, 3, 7)) {
            counted(fam)
            val label = "$a+$b+$c"
            val calc = ScaleCalc()
            ok(label, run(calc.phone, calcMacro(listOf("$a", "+", "$b", "+", "$c", "="))))
            assertEquals(label, (a + b + c).toString(), calc.entry)
        }
        // 7+8 e 77+88 com o visor atrasado: resultado certo; aviso só onde a leitura
        // da repetição ainda não viu o efeito (2º passo do 77+88 com atraso >= 1).
        for (delay in 0..4) {
            counted(fam)
            val label = "7+8 atraso=$delay"
            val calc = ScaleCalc(delay)
            val out = ok(label, run(calc.phone, calcMacro(listOf("7", "+", "8", "="))))
            assertEquals(label, "15", calc.entry)
            assertEquals("$label sem avisos", List(4) { null }, warnings(out))
            calc.drain()
            assertEquals("$label visor alcanca", "15", calc.shownNow)

            counted(fam)
            val label2 = "77+88 atraso=$delay"
            val calc2 = ScaleCalc(delay)
            val out2 = ok(label2, run(calc2.phone, calcMacro(listOf("7", "7", "+", "8", "8", "="))))
            assertEquals(label2, "165", calc2.entry)
            // Visor mostrado na leitura do passo i = entrada após o toque max(0, i-1-atraso);
            // aviso onde o rótulo repete E o visor mostrado é o mesmo da leitura anterior
            // (com atraso 1, o segundo 8 também repete sobre o visor ainda em "77").
            val labels = listOf("7", "7", "+", "8", "8", "=")
            val entries = listOf("0", "7", "77", "77", "8", "88", "165")
            val shownAt = (1..6).map { i -> entries[maxOf(0, i - 1 - delay)] }
            val expected = (1..6).map { i ->
                if (i > 1 && labels[i - 1] == labels[i - 2] && shownAt[i - 1] == shownAt[i - 2])
                    "repeated_tap_no_change" else null
            }
            assertEquals("$label2 avisos", expected, warnings(out2))
        }
        familyDone(fam)
    }

    // ------------------------------------------------------------ tap_xy

    @Test
    fun tapXyGradeAliasERepeticao() {
        val fam = "tap_xy"
        assertTrue("tap_xy no OPS", "tap_xy" in PhoneMacro.OPS)
        // Grade de coordenadas (bordas inclusive), sem leitura de árvore.
        for (x in listOf(0, 1, 500, 998, 999)) for (y in listOf(0, 1, 500, 998, 999)) {
            counted(fam)
            val label = "xy $x,$y"
            val phone = ScalePhone { listOf(SEl("visor", "TextView", "Pronto", 0)) }
            val out = ok(label, run(phone, macro(listOf(tapXy(x, y)))))
            assertEquals("$label sem leitura", 0, phone.reads)
            assertEquals(label, listOf(x to y), phone.xyTaps)
            val step = out["steps"]!!.jsonArray.single().jsonObject
            assertEquals("$label op canonico", "tap_xy", step["op"]!!.jsonPrimitive.content)
            assertEquals("$label x no resultado", x, step["x"]!!.jsonPrimitive.content.toInt())
            assertEquals("$label y no resultado", y, step["y"]!!.jsonPrimitive.content.toInt())
            assertEquals("$label sem aviso", listOf(null), warnings(out))
            val args = phone.acts.single().second
            assertTrue("$label sem ref/snapshot", args["ref"] == null && args["snapshotId"] == null)
            assertTrue("$label request_id proprio", args["request_id"] != null)
        }
        // Alias "tap": mesmo passo, nome canônico no resultado.
        for (x in listOf(0, 250, 500, 750, 999)) for (y in listOf(0, 250, 500, 750, 999)) {
            counted(fam)
            val label = "alias tap $x,$y"
            val phone = ScalePhone { emptyList() }
            val out = ok(label, run(phone, macro(listOf(tapXy(x, y, op = "tap")))))
            assertEquals(label, listOf(x to y), phone.xyTaps)
            assertEquals("$label op canonico", "tap_xy",
                out["steps"]!!.jsonArray.single().jsonObject["op"]!!.jsonPrimitive.content)
        }
        // Mesmo ponto k vezes: executa todas, avisa da 2ª em diante.
        val points = listOf(0 to 0, 999 to 999, 500 to 500, 123 to 876, 10 to 990, 990 to 10, 333 to 333, 1 to 1, 998 to 2, 450 to 550)
        for ((x, y) in points) for (k in 2..6) {
            counted(fam)
            val label = "xy repetido $x,$y k=$k"
            val phone = ScalePhone { emptyList() }
            val out = ok(label, run(phone, macro(List(k) { tapXy(x, y) })))
            assertEquals(label, List(k) { x to y }, phone.xyTaps)
            assertEquals("$label avisos", (1..k).map { if (it == 1) null else "repeated_tap_no_change" }, warnings(out))
            assertEquals("$label sem leitura", 0, phone.reads)
        }
        // ABAB em coordenadas: sem aviso. A-B-A também.
        for (i in points.indices) for (len in listOf(4, 8)) {
            counted(fam)
            val a = points[i]; val b = points[(i + 3) % points.size]
            val label = "xy ABAB $a/$b len=$len"
            val seq = List(len) { if (it % 2 == 0) a else b }
            val phone = ScalePhone { emptyList() }
            val out = ok(label, run(phone, macro(seq.map { (x, y) -> tapXy(x, y) })))
            assertEquals(label, seq, phone.xyTaps)
            assertEquals("$label sem avisos", List(len) { null }, warnings(out))
        }
        // Repetição de xy separada por outro passo: sem aviso.
        val separators: List<Pair<String, JsonObject>> = listOf(
            "wait_ms" to waitMs(1),
            "volume" to buildJsonObject { put("op", "volume"); put("level", 10) },
            "media" to buildJsonObject { put("op", "media"); put("action", "play_pause") },
            "key" to buildJsonObject { put("op", "key"); put("key", "home") },
            "wait_text" to buildJsonObject { put("op", "wait_text"); put("text", "Pronto") },
            "open_app" to buildJsonObject { put("op", "open_app"); put("package", "test.app") },
            "type_text" to buildJsonObject { put("op", "type_text"); put("text", "oi") },
        )
        for ((x, y) in points) for ((name, separator) in separators) {
            counted(fam)
            val label = "xy separador=$name $x,$y"
            val phone = ScalePhone {
                listOf(SEl("visor", "TextView", "Pronto", 0), SEl("campo", "EditText", "Campo", 100, actionable = true))
            }
            val out = ok(label, run(phone, macro(listOf(tapXy(x, y), separator, tapXy(x, y)))))
            assertEquals(label, listOf(x to y, x to y), phone.xyTaps)
            assertEquals("$label sem avisos", List(3) { null }, warnings(out))
        }
        // tap_text repetido com tap_xy no meio (e vice-versa): a marca troca, sem aviso.
        for (digit in 0..9) {
            counted(fam)
            val label = "texto-xy-texto digito=$digit"
            val display = LaggyDisplay(listOf(digit.toString()), delayReads = 0, append = false)
            val out = ok(label, run(display.phone, macro(listOf(tapText(digit.toString()), tapXy(500, 500), tapText(digit.toString())))))
            assertEquals("$label sem avisos", List(3) { null }, warnings(out))

            counted(fam)
            val label2 = "xy-texto-xy digito=$digit"
            val display2 = LaggyDisplay(listOf(digit.toString()), delayReads = 0, append = false)
            val out2 = ok(label2, run(display2.phone, macro(listOf(tapXy(500, 500), tapText(digit.toString()), tapXy(500, 500)))))
            assertEquals("$label2 sem avisos", List(3) { null }, warnings(out2))
        }
        familyDone(fam)
    }

    @Test
    fun tapXyInvalidoNaoExecutaNada() {
        val fam = "tap_xy_invalido"
        val badValues: List<JsonElement> = listOf(
            JsonPrimitive(-1), JsonPrimitive(1000), JsonPrimitive("500"),
            JsonPrimitive(500.5), JsonPrimitive(true), JsonNull,
        )
        for (op in listOf("tap_xy", "tap")) for (field in listOf("x", "y")) for (bad in badValues) {
            counted(fam)
            val label = "xy invalido op=$op campo=$field valor=$bad"
            val step = buildJsonObject {
                put("op", op)
                put("x", if (field == "x") bad else JsonPrimitive(500))
                put("y", if (field == "y") bad else JsonPrimitive(500))
            }
            val phone = ScalePhone { emptyList() }
            val r = err(label, run(phone, macro(listOf(step))))
            assertEquals(label, "invalid_macro step=1 field=$field", r.detail)
            assertTrue("$label nada executou", phone.acts.isEmpty() && phone.reads == 0)
        }
        for (op in listOf("tap_xy", "tap")) for (missing in listOf("x", "y")) {
            counted(fam)
            val label = "xy sem $missing op=$op"
            val step = buildJsonObject {
                put("op", op)
                if (missing != "x") put("x", 500)
                if (missing != "y") put("y", 500)
            }
            val phone = ScalePhone { emptyList() }
            val r = err(label, run(phone, macro(listOf(step))))
            assertEquals(label, "invalid_macro step=1 field=$missing", r.detail)
            assertTrue(label, phone.acts.isEmpty())
        }
        for (op in listOf("tap_xy", "tap")) for (extra in listOf("timeout_ms", "ref", "text", "index")) {
            counted(fam)
            val label = "xy campo extra=$extra op=$op"
            val step = buildJsonObject {
                put("op", op); put("x", 500); put("y", 500); put(extra, 1)
            }
            val phone = ScalePhone { emptyList() }
            val r = err(label, run(phone, macro(listOf(step))))
            assertEquals(label, "invalid_macro step=1 reason=unknown_field", r.detail)
            assertTrue(label, phone.acts.isEmpty())
        }
        familyDone(fam)
    }

    // ------------------------------------------------------------ reason preservado

    @Test
    fun reasonPreservadoNoDetalhe() {
        val fam = "reason"
        // (detalhe do host, reason esperado ou null = wire do código)
        val details: List<Pair<String, String?>> = listOf(
            "guard_warning: tela protegida" to "guard_warning",
            "no_effect; sem efeito" to "no_effect",
            "write_disabled" to "write_disabled",
            "guard_warning:a:b;c" to "guard_warning",
            "  spaced_code  : x" to "spaced_code",
            "code_1: x" to "code_1",
            "a".repeat(40) + ": x" to "a".repeat(40),
            "UPPER: x" to null,
            "a b: x" to null,
            "code-1: x" to null,
            "code.1: x" to null,
            ": x" to null,
            "; x" to null,
            "" to null,
            "a".repeat(41) to null,
            "acao_com_acento_ç: x" to null,
        )
        val codes = listOf(
            ErrorCode.LOCAL_GATE_DENIED, ErrorCode.EXECUTOR_ERROR,
            ErrorCode.UNAVAILABLE, ErrorCode.APP_IN_USE_BY_USER,
        )
        // Falha no passo p+1 (depois de p waits), com passo seguinte que nunca roda.
        for ((detail, expected) in details) for (code in codes) for (p in 0..2) {
            counted(fam)
            val label = "reason detail='$detail' code=${code.wire} prefixo=$p"
            val phone = ScalePhone { emptyList() }
            phone.forced["phone.tap"] = ArrayDeque(listOf(CommandResult.Err(code, detail)))
            val steps = List(p) { waitMs(1) } + tapXy(500, 500) +
                buildJsonObject { put("op", "media"); put("action", "next") }
            val r = err(label, run(phone, macro(steps)))
            assertEquals(label, code, r.code)
            assertEquals(
                label,
                "failed_step=${p + 1} op=tap_xy completed=$p/${p + 2} reason=${expected ?: code.wire}",
                r.detail,
            )
            assertEquals("$label passo seguinte nao rodou", 1, phone.acts.size)
        }
        // Demais códigos da taxonomia com um subconjunto de detalhes.
        val otherCodes = listOf(ErrorCode.TIMEOUT, ErrorCode.TOO_LARGE, ErrorCode.NOT_IMPLEMENTED, ErrorCode.STALE_SNAPSHOT)
        for ((detail, expected) in details.take(4)) for (code in otherCodes) {
            counted(fam)
            val label = "reason outro code=${code.wire} detail='$detail'"
            val phone = ScalePhone { emptyList() }
            phone.forced["phone.tap"] = ArrayDeque(listOf(CommandResult.Err(code, detail)))
            val r = err(label, run(phone, macro(listOf(tapXy(1, 2)))))
            assertEquals(label, "failed_step=1 op=tap_xy completed=0/1 reason=${expected ?: code.wire}", r.detail)
        }
        // Recusa de leitura: código e reason do link, nenhuma ação.
        val readCodes = listOf(ErrorCode.LOCAL_GATE_DENIED, ErrorCode.UNAVAILABLE, ErrorCode.APP_IN_USE_BY_USER, ErrorCode.EXECUTOR_ERROR)
        val readDetails = listOf(
            "password_requires_takeover" to "password_requires_takeover",
            "display_capture_unavailable" to "display_capture_unavailable",
            "session_replaced" to "session_replaced",
            "guard_warning: x" to "guard_warning",
            "UPPER" to null,
        )
        for (code in readCodes) for ((detail, expected) in readDetails) {
            counted(fam)
            val label = "leitura recusada code=${code.wire} detail=$detail"
            val phone = ScalePhone { listOf(SEl("btn", "Button", "7", 0, actionable = true)) }
            phone.readRefusal = CommandException(code, detail)
            val r = err(label, run(phone, macro(listOf(tapText("7"), tapXy(1, 1)))))
            assertEquals(label, code, r.code)
            assertEquals(label, "failed_step=1 op=tap_text completed=0/2 reason=${expected ?: code.wire}", r.detail)
            assertTrue("$label nenhuma acao", phone.acts.isEmpty())
        }
        // Stale persistente no tap_text: tenta de novo dentro do prazo e o reason sobrevive.
        for (detail in listOf("superseded", "superseded: nova tela", "stale; x", "screen_changed: y", "UPPER: x", "")) {
            counted(fam)
            val label = "stale persistente detail='$detail'"
            val phone = ScalePhone { listOf(SEl("btn", "Button", "7", 0, actionable = true)) }
            phone.forced["phone.tap"] = ArrayDeque(List(10) { CommandResult.Err(ErrorCode.STALE_SNAPSHOT, detail) })
            val r = err(label, run(phone, macro(listOf(tapText("7", timeoutMs = 400)))))
            val expected = detail.substringBefore(':').substringBefore(';').trim()
                .takeIf { Regex("[a-z0-9_]{1,40}").matches(it) } ?: "stale_snapshot"
            assertEquals(label, ErrorCode.STALE_SNAPSHOT, r.code)
            assertEquals(label, "failed_step=1 op=tap_text completed=0/1 reason=$expected", r.detail)
            assertTrue("$label tentou mais de uma vez (${phone.taps.size})", phone.taps.size >= 2)
        }
        // Reasons internos nomeados, em posições variadas.
        for (p in 0..2) {
            counted(fam)
            val phone = ScalePhone { listOf(SEl("btn", "Button", "7", 0, actionable = true)) }
            val r = err("text_not_found p=$p", run(phone, macro(List(p) { waitMs(1) } + tapText("Nada", timeoutMs = 400))))
            assertEquals("text_not_found p=$p", "failed_step=${p + 1} op=tap_text completed=$p/${p + 1} reason=text_not_found", r.detail)

            counted(fam)
            val phone2 = ScalePhone { listOf(SEl("btn", "Button", "7", 0, actionable = true)) }
            phone2.unsettledReads = 1_000
            val r2 = err("screen_unsettled p=$p", run(phone2, macro(List(p) { waitMs(1) } + tapText("7", timeoutMs = 400))))
            assertEquals("screen_unsettled p=$p", "failed_step=${p + 1} op=tap_text completed=$p/${p + 1} reason=screen_unsettled", r2.detail)
            assertEquals("screen_unsettled p=$p", ErrorCode.STALE_SNAPSHOT, r2.code)

            counted(fam)
            val phone3 = ScalePhone { listOf(SEl("campo", "EditText", "Buscar", 0, actionable = true)) }
            val r3 = err("field_not_found p=$p", run(phone3, macro(List(p) { waitMs(1) } + buildJsonObject {
                put("op", "type_text"); put("text", "x"); put("field", "Outro"); put("timeout_ms", 400)
            })))
            assertEquals("field_not_found p=$p", "failed_step=${p + 1} op=type_text completed=$p/${p + 1} reason=field_not_found", r3.detail)
        }
        familyDone(fam)
    }

    // ------------------------------------------------------------ escala extra

    @Test
    fun volumeGradeEParseInvalidoEOrdemDoSeletor() {
        val fam = "extra"
        for (level in 0..100 step 2) {
            counted(fam)
            val label = "volume $level"
            val phone = ScalePhone { emptyList() }
            ok(label, run(phone, macro(listOf(buildJsonObject { put("op", "volume"); put("level", level) }))))
            assertEquals(label, level, phone.acts.single().second["level"]!!.jsonPrimitive.content.toInt())
            assertEquals("$label sem leitura", 0, phone.reads)
        }
        // Parse inválido em passo 1 e 2: detalhe nomeia o passo, nada executa.
        val badSteps: List<Pair<String, String>> = listOf(
            """{"op":"rm_rf"}""" to "reason=unknown_op",
            """{"op":"tap_text","text":"a","x":10}""" to "reason=unknown_field",
            """{"op":"tap_text","any":[]}""" to "field=any",
            """{"op":"tap_text","text":"a","index":21}""" to "field=index",
            """{"op":"tap_text","text":"a","index":-1}""" to "field=index",
            """{"op":"tap_text","text":"a","timeout_ms":0}""" to "field=timeout_ms",
            """{"op":"tap_text","text":"a","timeout_ms":20001}""" to "field=timeout_ms",
            """{"op":"tap_text","text":"a","match":"regex"}""" to "field=match",
            """{"op":"media","action":"stop"}""" to "field=action",
            """{"op":"key","key":"power"}""" to "field=key",
            """{"op":"wait_ms","ms":0}""" to "field=ms",
            """{"op":"wait_ms","ms":10001}""" to "field=ms",
            """{"op":"volume","level":-1}""" to "field=level",
            """{"op":"volume","level":101}""" to "field=level",
            """{"op":"open_app","package":"x","target":"elsewhere"}""" to "field=target",
            """{"op":"type_text","text":""}""" to "field=text",
            """{"op":"type_text","text":"{{nope}}"}""" to "reason=unknown_var",
            """{"op":"wait_text"}""" to "reason=text_or_any",
            """{"op":"tap_desc","text":"a","any":["b"]}""" to "reason=text_or_any",
            """{"op":"tap_xy","x":500,"y":500,"timeout_ms":100}""" to "reason=unknown_field",
        )
        for ((stepJson, suffix) in badSteps) for (p in 0..1) {
            counted(fam)
            val label = "invalido $stepJson prefixo=$p"
            val phone = ScalePhone { emptyList() }
            val steps = List(p) { waitMs(1) } + scaleJson(stepJson)
            val r = err(label, run(phone, macro(steps)))
            assertEquals(label, "invalid_macro step=${p + 1} $suffix", r.detail)
            assertTrue("$label nada executou", phone.acts.isEmpty() && phone.reads == 0)
        }
        // Ordem do seletor: de cima pra baixo mesmo com a árvore embaralhada (rotações).
        for (rotation in 0..9) for (match in listOf(PhoneMacro.Match.PREFIX, PhoneMacro.Match.CONTAINS)) {
            counted(fam)
            val label = "ordem rotacao=$rotation match=$match"
            val items = (0..9).map { SEl("e$it", "TextView", "item$it", it * 100) }
            val shuffled = items.drop(rotation) + items.take(rotation)
            val phone = ScalePhone { shuffled }
            val screen = PhoneMacro.screen(phone.tree())
            val all = PhoneMacro.findAll(PhoneMacro.Selector(listOf("item"), match, null, 0, false), screen)
            assertEquals(label, (0..9).map { "item$it" }, all.map { it.name })
        }
        // request_id por passo: distintos e determinísticos no reenvio idêntico (30 passos).
        counted(fam)
        val steps30 = List(PhoneMacro.MAX_STEPS) { tapXy(it * 30 % 1000, it * 17 % 1000) }
        val params30 = JsonObject(macro(steps30) + ("request_id" to JsonPrimitive("scale-30-passos")))
        val phoneA = ScalePhone { emptyList() }
        ok("30 passos", run(phoneA, params30))
        val idsA = phoneA.acts.map { it.second["request_id"]!!.jsonPrimitive.content }
        assertEquals("ids distintos", idsA.size, idsA.toSet().size)
        counted(fam)
        val phoneB = ScalePhone { emptyList() }
        ok("30 passos reenvio", run(phoneB, params30))
        assertEquals("ids deterministicos", idsA, phoneB.acts.map { it.second["request_id"]!!.jsonPrimitive.content })
        familyDone(fam)
    }
}
