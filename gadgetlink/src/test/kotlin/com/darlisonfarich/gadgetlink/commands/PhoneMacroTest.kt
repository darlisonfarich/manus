package com.darlisonfarich.gadgetlink.commands

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** Um elemento da árvore simulada: o mesmo formato do ScreenJson.passivePhoneTree. */
private data class El(val ref: String, val role: String, val name: String, val l: Int, val t: Int, val r: Int, val b: Int, val rid: String? = null)

/**
 * O telefone simulado: telas em sequência, como o YouTube Music Morphe se comporta no caso de uso do dono.
 * Leituras devolvem a tela atual; ações mudam a tela. Registra tudo que a macro pediu.
 */
private class FakePhone(var screen: String = "launcher") {
    val acts = Collections.synchronizedList(ArrayList<Pair<String, JsonObject>>())
    var reads = 0
    var snapshot = 0
    /** Quantas leituras seguidas ainda vêm "instáveis" (tela mudando durante a leitura). */
    var unsettledReads = 0
    /** Recusa a próxima leitura com este erro (portão/tela protegida/frame preto). */
    var readRefusal: CommandException? = null
    /** Respostas forçadas para a próxima ação deste comando (fila). */
    val forced = HashMap<String, ArrayDeque<CommandResult>>()
    var noEditableInTree = false

    val screens: Map<String, List<El>> get() = mapOf(
        "launcher" to listOf(El("e1", "TextView", "Relógio", 0, 100, 300, 200)),
        "ytm_home" to listOf(
            El("e1", "TextView", "Início", 0, 2200, 300, 2300),
            El("e2", "ImageButton", "Pesquisar", 900, 80, 1000, 180, "app.morphe:id/action_search_button"),
            El("e3", "TextView", "Ouvir novamente", 40, 300, 600, 380),
        ),
        "ytm_search" to buildList {
            add(El("e1", "ImageButton", "Voltar", 0, 80, 100, 180))
            if (!noEditableInTree) add(El("e2", "EditText", "Pesquisar músicas, artistas e podcasts", 120, 80, 900, 180))
            add(El("e3", "TextView", "Pesquisas recentes", 40, 300, 600, 380))
        },
        "ytm_results" to listOf(
            El("e1", "EditText", "sex music", 120, 80, 900, 180),
            El("e2", "Button", "Músicas", 40, 220, 260, 300),
            // Primeira linha é um vídeo: o passo por texto tem que pular ela e pegar a primeira MÚSICA.
            El("e3", "TextView", "Clipe qualquer", 200, 400, 900, 450),
            El("e4", "TextView", "Vídeo • Canal X • 3:00", 200, 455, 900, 500),
            El("e5", "TextView", "Sexual Healing", 200, 600, 900, 650),
            El("e6", "TextView", "Música • Marvin Gaye • 4:00", 200, 655, 900, 700),
            El("e7", "TextView", "Sex on Fire", 200, 800, 900, 850),
            El("e8", "TextView", "Música • Kings of Leon • 3:23", 200, 855, 900, 900),
        ),
        "playing" to listOf(
            El("e1", "TextView", "Sexual Healing", 200, 2050, 800, 2100, "app.morphe:id/mini_player_title"),
            El("e2", "ImageButton", "Pausar vídeo", 900, 2050, 1000, 2150),
        ),
    )

    fun tree(): JsonObject {
        reads++
        readRefusal?.let { readRefusal = null; throw it }
        val changed = unsettledReads > 0
        if (changed) unsettledReads--
        snapshot++
        return buildJsonObject {
            put("ok", true)
            put("currentApp", if (screen == "launcher") "com.android.launcher" else "app.morphe.android.apps.youtube.music")
            put("snapshotId", "s$snapshot")
            put("hasWindow", true)
            put("screenChangedDuringRead", changed)
            put("viewport", buildJsonObject { put("width", 1080); put("height", 2400) })
            put("elements", buildJsonArray {
                for (e in screens.getValue(screen)) add(buildJsonObject {
                    put("ref", e.ref); put("role", e.role); put("name", e.name)
                    put("center", buildJsonObject { put("x", (e.l + e.r) / 2 * 999 / 1080); put("y", (e.t + e.b) / 2 * 999 / 2400) })
                    put("bounds", JsonArray(listOf(e.l, e.t, e.r, e.b).map(::JsonPrimitive)))
                    e.rid?.let { put("resourceId", it) }
                })
            })
        }
    }

    fun nameOf(ref: String) = screens.getValue(screen).single { it.ref == ref }.name

    fun act(command: String, args: JsonObject): CommandResult {
        acts += command to args
        forced[command]?.removeFirstOrNull()?.let { return it }
        when (command) {
            "phone.open_app" -> screen = "ytm_home"
            "phone.tap" -> {
                assertEquals("toque sempre com o snapshot da última leitura", "s$snapshot", args["snapshotId"]!!.jsonPrimitive.content)
                when (nameOf(args["ref"]!!.jsonPrimitive.content)) {
                    "Pesquisar" -> screen = "ytm_search"
                    "Música • Marvin Gaye • 4:00", "Sexual Healing" -> screen = "playing"
                }
            }
            "phone.type_text" -> if (args["pressEnter"] == JsonPrimitive(true)) screen = "ytm_results"
        }
        return CommandResult.Ok(buildJsonObject { put("ok", true) })
    }

    val device = object : MacroDevice {
        override fun readTree() = tree()
        override fun act(command: String, args: JsonObject) = this@FakePhone.act(command, args)
    }
}

private class FakeClock {
    var t = 1_000_000L
    val slept = ArrayList<Long>()
    val clock = MacroClock(now = { t }, sleep = { slept += it; t += it })
}

private fun json(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject

class PhoneMacroTest {
    /** O JSON da macro do caso de uso — o MESMO que vai no relatório da missão. */
    private val acceptance = json(
        """
        {
          "request_id": "6f1c2a7e-3b4d-4e5f-8a9b-0c1d2e3f4a5b",
          "vars": {"query": "sex music"},
          "steps": [
            {"op": "open_app", "package": "app.morphe.android.apps.youtube.music"},
            {"op": "tap_desc", "text": "Pesquisar", "timeout_ms": 6000},
            {"op": "type_text", "text": "{{query}}", "enter": true, "timeout_ms": 5000},
            {"op": "tap_text", "any": ["Música •", "Song •"], "match": "prefix", "timeout_ms": 8000}
          ]
        }
        """,
    )

    private fun run(phone: FakePhone, params: JsonObject, clock: FakeClock = FakeClock()): CommandResult {
        val spec = PhoneMacro.spec({ phone.device }, clock = clock.clock)
        val (checked, problem) = spec.checkParams(params)
        assertEquals(null, problem)
        return spec.handler.run(checked!!)
    }

    private fun ok(r: CommandResult): JsonObject {
        assertTrue("esperava sucesso, veio ${(r as? CommandResult.Err)?.let { it.code.wire + " " + it.detail }}", r is CommandResult.Ok)
        return (r as CommandResult.Ok).payload.jsonObject
    }

    private fun err(r: CommandResult): CommandResult.Err {
        assertTrue("esperava falha", r is CommandResult.Err)
        return r as CommandResult.Err
    }

    /** Runs [params] and returns what went to the link log (the Diagnostics lines). */
    private fun logged(phone: FakePhone, params: JsonObject, clock: FakeClock = FakeClock()): Pair<CommandResult, List<String>> {
        val notes = ArrayList<String>()
        val spec = PhoneMacro.spec({ phone.device }, note = { notes += it }, clock = clock.clock)
        val (checked, problem) = spec.checkParams(params)
        assertEquals(null, problem)
        return spec.handler.run(checked!!) to notes
    }

    /** Build 63: every run leaves ONE Diagnostics line with each step's time — ops and numbers, never screen text. */
    @Test
    fun aRunLeavesOneLogLineWithTheTimeOfEveryStep() {
        val (result, notes) = logged(FakePhone(), json(
            """{"request_id": "r-1", "steps": [{"op": "wait_ms", "ms": 300}, {"op": "wait_ms", "ms": 200}]}""",
        ))
        assertEquals(500L, ok(result)["elapsed_ms"]!!.jsonPrimitive.content.toLong())
        assertEquals(listOf("phone: phone.macro ok 500ms [wait_ms 300, wait_ms 200]"), notes)
    }

    /** A failure keeps its fixed-vocabulary detail and adds the times, the failing step's included. */
    @Test
    fun aFailedRunLogsTheTimesUpToTheFailingStep() {
        val (result, notes) = logged(FakePhone(), json(
            """{"request_id": "r-2", "steps": [{"op": "wait_ms", "ms": 100}, {"op": "wait_text", "text": "Nada", "timeout_ms": 400}]}""",
        ))
        err(result)
        val line = notes.single()
        assertTrue(line, line.startsWith("phone: phone.macro "))
        assertTrue(line, "failed_step=2 op=wait_text completed=1/2" in line)
        assertTrue(line, Regex("""\d+ms \[wait_ms 100, wait_text \d+]$""").containsMatchIn(line))
        // Nothing from the screen: the text it looked for never reaches the log.
        assertTrue(line, "Nada" !in line)
    }

    @Test
    fun theAcceptanceMacroPlaysTheFirstMusicResultInOneCall() {
        val phone = FakePhone()
        phone.unsettledReads = 1 // o app ainda desenhando logo depois de abrir: a macro espera assentar
        val out = ok(run(phone, acceptance))
        assertEquals("playing", phone.screen)
        assertEquals(listOf("phone.open_app", "phone.tap", "phone.type_text", "phone.tap"), phone.acts.map { it.first })
        assertEquals("app.morphe.android.apps.youtube.music", phone.acts[0].second["package"]!!.jsonPrimitive.content)
        // Digitou no campo de busca POR REF (sem coordenada), com Enter.
        val type = phone.acts[2].second
        assertEquals("sex music", type["text"]!!.jsonPrimitive.content)
        assertEquals("e2", type["ref"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(true), type["pressEnter"])
        // Pulou o vídeo e tocou a primeira MÚSICA.
        assertEquals("e6", phone.acts[3].second["ref"]!!.jsonPrimitive.content)
        assertEquals(4, out["completed"]!!.jsonPrimitive.content.toInt())
        assertEquals("Música • Marvin Gaye • 4:00", out["tapped"]!!.jsonPrimitive.content)
        // A faixa que começou a tocar vem junto, sem nova leitura pelo Muse.
        assertEquals(listOf("Sexual Healing"), out["tapped_row"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("app.morphe.android.apps.youtube.music", out["currentApp"]!!.jsonPrimitive.content)
        // Cada ação com request_id próprio, todos distintos, derivados do da macro.
        val ids = phone.acts.map { it.second["request_id"]!!.jsonPrimitive.content }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all { Regex("[0-9a-f-]{36}").matches(it) })
        val again = FakePhone().also { it.unsettledReads = 1 }
        run(again, acceptance)
        assertEquals("mesma macro, mesmos ids (reenvio idempotente no diário do host)", ids, again.acts.map { it.second["request_id"]!!.jsonPrimitive.content })
    }

    @Test
    fun theReportReadsTheNowPlayingTitleAfterTheLastStep() {
        val phone = FakePhone()
        val params = JsonObject(acceptance + ("report" to json("""{"text": "Pausar", "match": "prefix"}""")))
        val out = ok(run(phone, params))
        assertEquals(listOf("Pausar vídeo"), out["report"]!!.jsonArray.map { it.jsonPrimitive.content })
        val missing = ok(run(FakePhone(), JsonObject(acceptance + ("report" to json("""{"text": "Nada disso", "timeout_ms": 400}""")))))
        assertEquals("relatório ausente não derruba o efeito que já aconteceu", JsonPrimitive(true), missing["report_missing"])
    }

    @Test
    fun itStopsAtTheFirstFailingStepAndSaysWhereAndWhy() {
        val phone = FakePhone()
        val clock = FakeClock()
        val r = err(run(phone, json("""
            {"request_id": "r1", "steps": [
              {"op": "open_app", "package": "app.morphe.android.apps.youtube.music"},
              {"op": "tap_text", "text": "Botão que não existe", "timeout_ms": 1000},
              {"op": "media", "action": "next"}
            ]}
        """), clock))
        assertEquals(ErrorCode.TIMEOUT, r.code)
        assertEquals("failed_step=2 op=tap_text completed=1/3 reason=text_not_found", r.detail)
        assertEquals("o passo 3 nunca rodou", listOf("phone.open_app"), phone.acts.map { it.first })
        assertTrue("esperou por sondagem, não um sono grande fixo", clock.slept.all { it == PhoneMacro.POLL_MS })
        assertTrue(clock.slept.sum() <= 1_000)
    }

    @Test
    fun aRefusedReadStopsTheMacroWithTheLinkCodeAndNothingElseRuns() {
        // Tela protegida / frame preto: a leitura checada recusa — a macro não tenta "por fora".
        for (refusal in listOf(
            CommandException(ErrorCode.LOCAL_GATE_DENIED, "password_requires_takeover"),
            CommandException(ErrorCode.LOCAL_GATE_DENIED, "display_capture_unavailable"),
            CommandException(ErrorCode.UNAVAILABLE, "session_replaced"),
        )) {
            val phone = FakePhone(screen = "ytm_home")
            phone.readRefusal = refusal
            val r = err(run(phone, json("""{"request_id": "r2", "steps": [{"op": "tap_desc", "text": "Pesquisar"}, {"op": "key", "key": "back"}]}""")))
            assertEquals(refusal.code, r.code)
            assertEquals("failed_step=1 op=tap_desc completed=0/2 reason=${refusal.detail}", r.detail)
            assertTrue("nenhuma ação depois da recusa", phone.acts.isEmpty())
            assertEquals(1, phone.reads)
        }
    }

    @Test
    fun aRefusedActionStopsTheMacroWithTheSameVocabulary() {
        val phone = FakePhone()
        phone.forced["phone.tap"] = ArrayDeque(listOf(CommandResult.Err(ErrorCode.LOCAL_GATE_DENIED, "guard_warning")))
        val r = err(run(phone, acceptance))
        assertEquals(ErrorCode.LOCAL_GATE_DENIED, r.code)
        assertEquals("failed_step=2 op=tap_desc completed=1/4 reason=guard_warning", r.detail)
        assertEquals(listOf("phone.open_app", "phone.tap"), phone.acts.map { it.first })

        val writeOff = FakePhone()
        writeOff.forced["phone.open_app"] = ArrayDeque(listOf(CommandResult.Err(ErrorCode.LOCAL_GATE_DENIED, "write_disabled")))
        val w = err(run(writeOff, acceptance))
        assertEquals("failed_step=1 op=open_app completed=0/4 reason=write_disabled", w.detail)
        assertEquals(0, writeOff.reads)
    }

    @Test
    fun aTapThatWentStaleIsReadAgainAndRetriedWithAFreshRequestId() {
        val phone = FakePhone()
        phone.forced["phone.tap"] = ArrayDeque(listOf(CommandResult.Err(ErrorCode.STALE_SNAPSHOT, "superseded")))
        val out = ok(run(phone, acceptance))
        val taps = phone.acts.filter { it.first == "phone.tap" }
        assertEquals(3, taps.size) // stale + Pesquisar + música
        assertFalse(taps[0].second["request_id"] == taps[1].second["request_id"])
        assertFalse(taps[0].second["snapshotId"] == taps[1].second["snapshotId"])
        assertEquals(4, out["completed"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun aScreenThatNeverSettlesTimesOutAsStaleNotAsMissing() {
        val phone = FakePhone(screen = "ytm_home")
        phone.unsettledReads = 1_000
        val r = err(run(phone, json("""{"request_id": "r3", "steps": [{"op": "tap_desc", "text": "Pesquisar", "timeout_ms": 1000}]}""")))
        assertEquals(ErrorCode.STALE_SNAPSHOT, r.code)
        assertEquals("failed_step=1 op=tap_desc completed=0/1 reason=screen_unsettled", r.detail)
        assertTrue(phone.acts.isEmpty())
    }

    @Test
    fun typeTextFallsBackToTheFocusedFieldWhenTheTreeShowsNoField() {
        val phone = FakePhone(screen = "ytm_search")
        phone.noEditableInTree = true
        val clock = FakeClock()
        ok(run(phone, json("""{"request_id": "r4", "steps": [{"op": "type_text", "text": "abc", "enter": true}]}"""), clock))
        val (cmd, args) = phone.acts.single()
        assertEquals("phone.type_text", cmd)
        assertFalse("sem ref: o executor usa o campo com foco", "ref" in args)
        assertTrue(clock.slept.sum() <= PhoneMacro.FOCUS_GRACE_MS)
    }

    @Test
    fun typeTextWithAFieldSelectorOnlyTypesIntoAMatchingEditableField() {
        val phone = FakePhone(screen = "ytm_search")
        ok(run(phone, json("""{"request_id": "r5", "steps": [{"op": "type_text", "text": "x", "field": "Pesquisar", "field_match": "prefix"}]}""")))
        assertEquals("e2", phone.acts.single().second["ref"]!!.jsonPrimitive.content)
        val none = FakePhone(screen = "ytm_search")
        val r = err(run(none, json("""{"request_id": "r6", "steps": [{"op": "type_text", "text": "x", "field": "Voltar", "timeout_ms": 600}]}""")))
        assertEquals("failed_step=1 op=type_text completed=0/1 reason=field_not_found", r.detail)
        assertTrue("um botão com o mesmo texto não é campo", none.acts.isEmpty())
    }

    @Test
    fun mediaKeyAndWaitStepsMapToTheExistingCommands() {
        val phone = FakePhone(screen = "playing")
        val clock = FakeClock()
        ok(run(phone, json("""{"request_id": "r7", "steps": [
            {"op": "media", "action": "next"}, {"op": "media", "action": "play_pause"}, {"op": "wait_ms", "ms": 300},
            {"op": "key", "key": "back"}, {"op": "key", "key": "home"}, {"op": "key", "key": "enter"}, {"op": "key", "key": "recents"},
            {"op": "wait_text", "text": "sexual healing"}
        ]}"""), clock))
        assertEquals(listOf("phone.media", "phone.media", "phone.press_back", "phone.press_key", "phone.press_key", "phone.press_key"), phone.acts.map { it.first })
        assertEquals("next", phone.acts[0].second["action"]!!.jsonPrimitive.content)
        assertEquals("KEYCODE_HOME", phone.acts[3].second["key"]!!.jsonPrimitive.content)
        assertEquals("KEYCODE_ENTER", phone.acts[4].second["key"]!!.jsonPrimitive.content)
        assertEquals("KEYCODE_APP_SWITCH", phone.acts[5].second["key"]!!.jsonPrimitive.content)
        assertTrue(300L in clock.slept)
    }

    @Test
    fun aVolumeStepSetsTheLevelInOneAction() {
        // Build 61: the volume is one phone.volume with the level, never a run of single steps.
        val phone = FakePhone(screen = "playing")
        ok(run(phone, json("""{"request_id": "r8", "steps": [{"op": "media", "action": "next"}, {"op": "volume", "level": 35}]}""")))
        assertEquals(listOf("phone.media", "phone.volume"), phone.acts.map { it.first })
        assertEquals(35, phone.acts[1].second["level"]!!.jsonPrimitive.content.toInt())
        for (bad in listOf("""{"op":"volume","level":101}""", """{"op":"volume","level":"35"}""", """{"op":"volume"}""",
            """{"op":"volume","level":35,"direction":"up"}""")) {
            val r = err(run(FakePhone(), json("""{"request_id":"b","steps":[$bad]}""")))
            assertTrue(r.detail, r.detail!!.startsWith("invalid_macro step=1"))
        }
    }

    @Test
    fun build88VolumeDirectionAndKeyVolumeDown() {
        val phone = FakePhone(screen = "playing")
        ok(run(phone, json("""{"request_id":"r88","steps":[{"op":"volume","direction":"down"},{"op":"key","key":"volume_down"}]}""")))
        assertEquals(listOf("phone.volume", "phone.volume"), phone.acts.map { it.first })
        assertEquals("down", phone.acts[0].second["direction"]!!.jsonPrimitive.content)
        assertEquals("down", phone.acts[1].second["direction"]!!.jsonPrimitive.content)
    }

    @Test
    fun selectorsMatchExactContainsPrefixRoleAndIndexTopToBottom() {
        val phone = FakePhone(screen = "ytm_results")
        val s = PhoneMacro.screen(phone.tree())
        fun sel(text: String, m: PhoneMacro.Match, role: String? = null, index: Int = 0) =
            PhoneMacro.find(PhoneMacro.Selector(listOf(text), m, role, index, false), s)?.name
        assertEquals("Sex on Fire", sel("SEX ON FIRE", PhoneMacro.Match.EXACT))
        assertEquals(null, sel("Sex on", PhoneMacro.Match.EXACT))
        assertEquals("sex music", sel("sex", PhoneMacro.Match.CONTAINS))
        assertEquals("Sexual Healing", sel("sex", PhoneMacro.Match.CONTAINS, role = "TextView"))
        assertEquals("Sex on Fire", sel("sex", PhoneMacro.Match.PREFIX, role = "TextView", index = 1))
        assertEquals("Música • Kings of Leon • 3:23", sel("música •", PhoneMacro.Match.PREFIX, index = 1))
        // tap_desc também casa pelo id de recurso legível.
        val home = PhoneMacro.screen(FakePhone(screen = "ytm_home").tree())
        assertEquals("Pesquisar", PhoneMacro.find(PhoneMacro.Selector(listOf("action search"), PhoneMacro.Match.CONTAINS, null, 0, true), home)?.name)
        assertEquals(null, PhoneMacro.find(PhoneMacro.Selector(listOf("action search"), PhoneMacro.Match.CONTAINS, null, 0, false), home)?.name)
    }

    @Test
    fun badMacrosAreRefusedBeforeAnythingRuns() {
        val cases = mapOf(
            """{"request_id":"b","steps":[]}""" to "invalid_macro field=steps reason=count",
            """{"request_id":"b","steps":[{"op":"rm_rf"}]}""" to "invalid_macro step=1 reason=unknown_op",
            """{"request_id":"b","steps":[{"op":"tap_text","text":"a","x":10}]}""" to "invalid_macro step=1 reason=unknown_field",
            """{"request_id":"b","steps":[{"op":"tap_text","text":"a","any":["b"]}]}""" to "invalid_macro step=1 reason=text_or_any",
            """{"request_id":"b","steps":[{"op":"type_text","text":"{{nope}}"}]}""" to "invalid_macro step=1 reason=unknown_var",
            """{"request_id":"b","steps":[{"op":"media","action":"stop"}]}""" to "invalid_macro step=1 field=action",
            """{"request_id":"b","steps":[{"op":"key","key":"power"}]}""" to "invalid_macro step=1 field=key",
            """{"request_id":"b","steps":[{"op":"wait_ms","ms":60000}]}""" to "invalid_macro step=1 field=ms",
            """{"request_id":"b","steps":[{"op":"tap_text","text":"a","timeout_ms":999999}]}""" to "invalid_macro step=1 field=timeout_ms",
            """{"request_id":"b","steps":[{"op":"open_app","package":"x","target":"elsewhere"}]}""" to "invalid_macro step=1 field=target",
            """{"request_id":"b","steps":[{"op":"tap_text","text":"a","match":"regex"}]}""" to "invalid_macro step=1 field=match",
        )
        for ((params, detail) in cases) {
            val phone = FakePhone()
            val r = err(run(phone, json(params)))
            assertEquals(params, ErrorCode.EXECUTOR_ERROR, r.code)
            assertEquals(params, detail, r.detail)
            assertTrue(params, phone.acts.isEmpty() && phone.reads == 0)
        }
        val many = JsonObject(mapOf("request_id" to JsonPrimitive("b"),
            "steps" to JsonArray(List(PhoneMacro.MAX_STEPS + 1) { json("""{"op":"wait_ms","ms":1}""") })))
        assertEquals("invalid_macro field=steps reason=count", err(run(FakePhone(), many)).detail)
    }

    @Test
    fun theMacroBudgetEndsBeforeTheDispatcherTimeout() {
        assertTrue(PhoneMacro.BUDGET_MS + PhoneMacro.DEFAULT_REPORT_TIMEOUT_MS < PhoneMacro.COMMAND_TIMEOUT_MS)
        val phone = FakePhone(screen = "ytm_home")
        val clock = FakeClock()
        val steps = JsonArray(List(7) { json("""{"op":"wait_ms","ms":10000}""") } + json("""{"op":"media","action":"next"}"""))
        val r = err(run(phone, JsonObject(mapOf("request_id" to JsonPrimitive("b"), "steps" to steps)), clock))
        assertEquals(ErrorCode.TIMEOUT, r.code)
        assertTrue(r.detail!!, r.detail!!.endsWith("reason=macro_budget"))
        assertTrue(phone.acts.isEmpty())
    }

    // ---- no catálogo e atrás do portão do despachante --------------------------------------------

    @Test
    fun theCatalogAnnouncesTheMacroAsAnImplementedWriteWithoutTouchingTheStubs() {
        val macro = PhoneMacro.spec({ FakePhone().device })
        val catalog = CommandCatalog.museManus(emptyList(), extraCommands = listOf(macro))
        val entry = catalog.commandsV2()[PhoneMacro.NAME]!!.jsonObject
        assertEquals(setOf("steps", "request_id"), entry["required"]!!.jsonObject.keys)
        assertEquals(setOf("vars", "report"), entry["optional"]!!.jsonObject.keys)
        assertEquals(PhoneMacro.COMMAND_TIMEOUT_MS + CommandSpec.TIMEOUT_GRACE_MS, entry["timeout_ms"]!!.jsonPrimitive.content.toLong())
        assertTrue(catalog.find(PhoneMacro.NAME)!!.writes)
        assertEquals(null, catalog.find("phone.tap"))
        assertEquals(CommandCatalog.museManus().announced.size + 1, catalog.announced.size)
        assertEquals(PhoneCatalog.stubs().size, CommandCatalog.museManus(emptyList(), includeStubs = true, extraCommands = listOf(macro)).announcedStubs)
    }

    @Test
    fun theDispatcherGateRefusesTheMacroBeforeTheEngineTouchesThePhone() {
        val phone = FakePhone()
        val catalog = CommandCatalog.museManus(emptyList(), extraCommands = listOf(PhoneMacro.spec({ phone.device })))
        val gate = LocalGate { c -> if (c.name.startsWith("phone.") && c.writes) "write_disabled" else null }
        val d = CommandDispatcher(catalog, gate)
        try {
            val replies = Collections.synchronizedList(ArrayList<JsonObject>())
            d.onInvoke(JsonObject(mapOf("method" to JsonPrimitive("link.invoke"), "id" to JsonPrimitive("m1"),
                "command" to JsonPrimitive(PhoneMacro.NAME), "params" to acceptance)), { replies += it; true })
            val until = System.currentTimeMillis() + 5_000
            while (replies.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(5)
            val reply = replies.single()
            assertEquals("local_gate_denied", reply["error"]!!.jsonPrimitive.content)
            assertEquals("write_disabled", reply["detail"]!!.jsonPrimitive.content)
            assertTrue(phone.acts.isEmpty() && phone.reads == 0)
        } finally {
            d.close()
        }
    }

    @Test
    fun throughAnOpenDispatcherTheWholeTaskIsOneInvokeAndOneResult() {
        val phone = FakePhone()
        val catalog = CommandCatalog.museManus(emptyList(), extraCommands = listOf(PhoneMacro.spec({ phone.device }, clock = FakeClock().clock)))
        val d = CommandDispatcher(catalog, LocalGate.OPEN)
        try {
            val replies = Collections.synchronizedList(ArrayList<JsonObject>())
            d.onInvoke(JsonObject(mapOf("method" to JsonPrimitive("link.invoke"), "id" to JsonPrimitive("m2"),
                "command" to JsonPrimitive(PhoneMacro.NAME), "params" to acceptance)), { replies += it; true })
            val until = System.currentTimeMillis() + 5_000
            while (replies.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(5)
            val reply = replies.single()
            assertEquals(JsonPrimitive(true), reply["ok"])
            val payload = reply["payload"]!!.jsonObject
            assertEquals(listOf("Sexual Healing"), payload["tapped_row"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(4, phone.acts.size)
        } finally {
            d.close()
        }
    }

    // ---- Build 79: índice por snapshot, ambiguidade nomeada, guard de repetição ----

    /** Telefone mínimo com elementos dados; o toque pode trocar a tela (ou não, pro guard). */
    private class DupPhone(var elements: List<Triple<String, String, Int>>) {
        val taps = ArrayList<String>()
        val xyTaps = ArrayList<Pair<Int, Int>>()
        var reads = 0
        var snapshot = 0
        var onTap: (String) -> Unit = {}
        /** Refs acionáveis (build 80): os demais saem com actionable=false, como o visor da calculadora. */
        var actionable: Set<String> = emptySet()
        /** Resposta forçada da próxima ação / exceção lançada pela próxima ação. */
        var forcedResult: CommandResult? = null
        var throwOnAct: Throwable? = null
        val device = object : MacroDevice {
            override fun readTree(): JsonObject {
                reads++
                snapshot++
                return buildJsonObject {
                    put("ok", true)
                    put("currentApp", "test.app")
                    put("snapshotId", "s$snapshot")
                    put("hasWindow", true)
                    put("screenChangedDuringRead", false)
                    put("viewport", buildJsonObject { put("width", 1080); put("height", 2400) })
                    put("elements", buildJsonArray {
                        for ((ref, name, top) in elements) add(buildJsonObject {
                            put("ref", ref); put("role", "Button"); put("name", name)
                            put("actionable", ref in actionable)
                            put("center", buildJsonObject { put("x", 500); put("y", top + 25) })
                            put("bounds", JsonArray(listOf(100, top, 900, top + 50).map(::JsonPrimitive)))
                        })
                    })
                }
            }
            override fun act(command: String, args: JsonObject): CommandResult {
                throwOnAct?.let { throwOnAct = null; throw it }
                forcedResult?.let { forcedResult = null; return it }
                if (command == "phone.tap") {
                    val ref = args["ref"]?.jsonPrimitive?.content
                    if (ref != null) {
                        taps += ref
                        onTap(ref)
                    } else {
                        xyTaps += args["x"]!!.jsonPrimitive.content.toInt() to args["y"]!!.jsonPrimitive.content.toInt()
                    }
                }
                return CommandResult.Ok(buildJsonObject { put("ok", true) })
            }
        }
    }

    private fun runDup(phone: DupPhone, params: JsonObject): CommandResult {
        val spec = PhoneMacro.spec({ phone.device }, clock = FakeClock().clock)
        val (checked, problem) = spec.checkParams(params)
        assertEquals(null, problem)
        return spec.handler.run(checked!!)
    }

    private fun runDupLogged(phone: DupPhone, params: JsonObject): Pair<CommandResult, List<String>> {
        val notes = ArrayList<String>()
        val spec = PhoneMacro.spec({ phone.device }, note = { notes += it }, clock = FakeClock().clock)
        val (checked, problem) = spec.checkParams(params)
        assertEquals(null, problem)
        return spec.handler.run(checked!!) to notes
    }

    @Test
    fun exactDuplicateWithoutIndexStopsAmbiguousAndTapsNothing() {
        val phone = DupPhone(listOf(Triple("e1", "Excluir", 100), Triple("e2", "Excluir", 300)))
        val r = err(runDup(phone, json(
            """{"request_id":"a1","steps":[{"op":"tap_text","text":"Excluir","timeout_ms":400}]}""")))
        assertTrue(r.detail, "reason=ambiguous_match" in r.detail.orEmpty())
        assertTrue("nada foi tocado", phone.taps.isEmpty())
    }

    @Test
    fun exactDuplicateWithIndexTapsTheChosenOccurrence() {
        val phone = DupPhone(listOf(Triple("e1", "Excluir", 100), Triple("e2", "Excluir", 300)))
        ok(runDup(phone, json(
            """{"request_id":"a2","steps":[{"op":"tap_text","text":"Excluir","index":1}]}""")))
        assertEquals(listOf("e2"), phone.taps)
        // index=0 explícito também é escolha: o de cima, sem ambiguidade.
        val phone2 = DupPhone(listOf(Triple("e1", "Excluir", 100), Triple("e2", "Excluir", 300)))
        ok(runDup(phone2, json(
            """{"request_id":"a3","steps":[{"op":"tap_text","text":"Excluir","index":0}]}""")))
        assertEquals(listOf("e1"), phone2.taps)
    }

    @Test
    fun prefixMultiMatchStillTakesTheTopmost() {
        // Contains/prefix são multi-match por desenho ("primeira música"): sem ambiguidade.
        val phone = DupPhone(listOf(Triple("e1", "Música • A", 100), Triple("e2", "Música • B", 300)))
        ok(runDup(phone, json(
            """{"request_id":"a4","steps":[{"op":"tap_text","text":"Música •","match":"prefix"}]}""")))
        assertEquals(listOf("e1"), phone.taps)
    }

    @Test
    fun repeatingTheSameTapOnAnUnchangedScreenExecutesWithAWarning() {
        // Build 80: sequência explícita finita nunca bloqueia — repete e marca o aviso no passo.
        val phone = DupPhone(listOf(Triple("e1", "7", 100)))
        val steps = (1..10).joinToString(",") { """{"op":"tap_text","text":"7"}""" }
        val out = ok(runDup(phone, json("""{"request_id":"a5","steps":[$steps]}""")))
        assertEquals("os 10 toques saíram", List(10) { "e1" }, phone.taps)
        val results = out["steps"]!!.jsonArray.map { it.jsonObject }
        assertFalse("primeiro toque sem aviso", "warning" in results[0])
        assertTrue(results.drop(1).all { it["warning"]?.jsonPrimitive?.content == "repeated_tap_no_change" })
    }

    @Test
    fun sameTapAfterTheScreenChangedIsLegitimate() {
        // Calculadora: tocar 7, o visor muda, tocar 7 de novo é o 77 — passa.
        val phone = DupPhone(listOf(Triple("e0", "visor 0", 0), Triple("e1", "7", 100)))
        phone.onTap = { phone.elements = listOf(Triple("e0", "visor 7", 0), Triple("e1", "7", 100)) }
        ok(runDup(phone, json(
            """{"request_id":"a6","steps":[{"op":"tap_text","text":"7"},{"op":"tap_text","text":"7"}]}""")))
        assertEquals(listOf("e1", "e1"), phone.taps)
    }

    // ---- Build 80: acionável desempata, tap_xy, repetição explícita, reason, exceção ----

    @Test
    fun exactDuplicateWithOneActionableTapsItDisplayAndButton() {
        // Calculadora: visor "7" (não acionável) + botão "7" (acionável) não é ambiguidade.
        val phone = DupPhone(listOf(Triple("visor", "7", 0), Triple("btn7", "7", 100)))
        phone.actionable = setOf("btn7")
        phone.onTap = { phone.elements = listOf(Triple("visor", "77", 0), Triple("btn7", "7", 100)) }
        ok(runDup(phone, json(
            """{"request_id":"b1","steps":[{"op":"tap_text","text":"7"},{"op":"tap_text","text":"7"}]}""")))
        assertEquals("7→7: os dois toques no botão, nunca no visor", listOf("btn7", "btn7"), phone.taps)
    }

    @Test
    fun exactDuplicateWithTwoActionableStillStopsAmbiguous() {
        val phone = DupPhone(listOf(Triple("e1", "Excluir", 100), Triple("e2", "Excluir", 300)))
        phone.actionable = setOf("e1", "e2")
        val r = err(runDup(phone, json(
            """{"request_id":"b2","steps":[{"op":"tap_text","text":"Excluir","timeout_ms":400}]}""")))
        assertTrue(r.detail, "reason=ambiguous_match" in r.detail.orEmpty())
        assertTrue("nada foi tocado", phone.taps.isEmpty())
        // Zero acionáveis entre duplicados segue ambíguo (exactDuplicateWithoutIndexStopsAmbiguous).
    }

    @Test
    fun tapXyActsWithoutReadingTheTree() {
        // 7+8 por coordenada: duas ações phone.tap com x/y, zero leituras de árvore.
        val phone = DupPhone(listOf(Triple("e1", "7", 100)))
        val out = ok(runDup(phone, json(
            """{"request_id":"b3","steps":[{"op":"tap_xy","x":250,"y":600},{"op":"tap_xy","x":500,"y":600}]}""")))
        assertEquals(listOf(250 to 600, 500 to 600), phone.xyTaps)
        assertEquals("tap_xy não lê a árvore", 0, phone.reads)
        assertEquals(2, out["completed"]!!.jsonPrimitive.content.toInt())
        // Alias "tap" com os mesmos campos estritos, nome canônico no resultado.
        val alias = DupPhone(emptyList())
        val aliasOut = ok(runDup(alias, json(
            """{"request_id":"b4","steps":[{"op":"tap","x":0,"y":999}]}""")))
        assertEquals(listOf(0 to 999), alias.xyTaps)
        assertEquals("tap_xy", aliasOut["steps"]!!.jsonArray[0].jsonObject["op"]!!.jsonPrimitive.content)
    }

    @Test
    fun tapXyRejectsInvalidCoordinatesBeforeAnythingRuns() {
        for (step in listOf(
            """{"op":"tap_xy","x":1000,"y":0}""", """{"op":"tap_xy","x":-1,"y":0}""",
            """{"op":"tap_xy","x":"7","y":0}""", """{"op":"tap_xy","x":7.5,"y":0}""",
            """{"op":"tap_xy","x":7}""", """{"op":"tap_xy","y":7}""",
            """{"op":"tap_xy","x":7,"y":8,"text":"7"}""", """{"op":"tap","x":7,"y":8,"ref":"e1"}""",
        )) {
            val phone = DupPhone(emptyList())
            val r = err(runDup(phone, json("""{"request_id":"b5","steps":[$step]}""")))
            assertTrue(step, r.detail.orEmpty().startsWith("invalid_macro step=1"))
            assertTrue(step, phone.xyTaps.isEmpty() && phone.reads == 0)
        }
    }

    @Test
    fun repeatingTheSamePointTenTimesExecutesEveryTime() {
        val phone = DupPhone(emptyList())
        val steps = (1..10).joinToString(",") { """{"op":"tap_xy","x":250,"y":600}""" }
        val out = ok(runDup(phone, json("""{"request_id":"b6","steps":[$steps]}""")))
        assertEquals(10, phone.xyTaps.size)
        assertEquals(0, phone.reads)
        val results = out["steps"]!!.jsonArray.map { it.jsonObject }
        assertFalse("warning" in results[0])
        assertTrue(results.drop(1).all { it["warning"]?.jsonPrimitive?.content == "repeated_tap_no_change" })
        // wait_ms zera a marca: depois da espera, mesmo ponto não é repetição avisada.
        val waited = DupPhone(emptyList())
        val waitedOut = ok(runDup(waited, json(
            """{"request_id":"b7","steps":[{"op":"tap_xy","x":1,"y":2},{"op":"wait_ms","ms":10},{"op":"tap_xy","x":1,"y":2}]}""")))
        assertFalse("warning" in waitedOut["steps"]!!.jsonArray[2].jsonObject)
    }

    @Test
    fun reasonKeepsTheHostCodeBeforeTheSeparator() {
        for ((detail, reason) in listOf(
            "guard_warning: consequential tap" to "guard_warning",
            "no_effect; screen unchanged" to "no_effect",
        )) {
            val phone = DupPhone(emptyList())
            phone.forcedResult = CommandResult.Err(ErrorCode.EXECUTOR_ERROR, detail)
            val r = err(runDup(phone, json(
                """{"request_id":"b8","steps":[{"op":"tap_xy","x":1,"y":2}]}""")))
            assertEquals(detail, "failed_step=1 op=tap_xy completed=0/1 reason=$reason", r.detail)
        }
    }

    @Test
    fun anUnexpectedExceptionBecomesANamedStepFailureAndIsLogged() {
        val phone = DupPhone(emptyList())
        phone.throwOnAct = IllegalStateException("boom with screen text")
        val (result, notes) = runDupLogged(phone, json(
            """{"request_id":"b9","steps":[{"op":"wait_ms","ms":10},{"op":"tap_xy","x":1,"y":2},{"op":"wait_ms","ms":10}]}"""))
        val r = err(result)
        assertEquals(ErrorCode.EXECUTOR_ERROR, r.code)
        assertEquals("failed_step=2 op=tap_xy completed=1/3 reason=macro_exception:IllegalStateException", r.detail)
        val line = notes.single()
        assertTrue(line, "macro_exception:IllegalStateException" in line)
        assertTrue(line, "boom" !in line)
    }

    @Test
    fun commandExceptionAndErrorAreRethrownNotRebadgedAsMacroException() {
        // Crítico B3: recusa da taxonomia relança com código/detail pro despachante.
        val gate = DupPhone(emptyList())
        gate.throwOnAct = CommandException(ErrorCode.LOCAL_GATE_DENIED, "password_requires_takeover")
        try {
            runDup(gate, json("""{"request_id":"b10","steps":[{"op":"tap_xy","x":1,"y":2}]}"""))
            throw AssertionError("CommandException devia relançar")
        } catch (e: CommandException) {
            assertEquals(ErrorCode.LOCAL_GATE_DENIED, e.code)
            assertEquals("password_requires_takeover", e.detail)
        }
        // Error também relança; só Exception inesperada vira macro_exception (teste acima).
        val boom = DupPhone(emptyList())
        boom.throwOnAct = OutOfMemoryError("boom")
        try {
            runDup(boom, json("""{"request_id":"b11","steps":[{"op":"tap_xy","x":1,"y":2}]}"""))
            throw AssertionError("Error devia relançar")
        } catch (e: OutOfMemoryError) {
            assertEquals("boom", e.message)
        }
    }

    @Test
    fun indexedFindAllMatchesTheOldScanOrder() {
        val phone = FakePhone(screen = "ytm_results")
        val s = PhoneMacro.screen(phone.tree())
        val all = PhoneMacro.findAll(
            PhoneMacro.Selector(listOf("música •"), PhoneMacro.Match.PREFIX, null, 0, false), s)
        assertEquals(
            listOf("Música • Marvin Gaye • 4:00", "Música • Kings of Leon • 3:23"),
            all.map { it.name },
        )
        assertEquals(2, PhoneMacro.findAll(
            PhoneMacro.Selector(listOf("sex"), PhoneMacro.Match.CONTAINS, "TextView", 0, false), s).size)
    }

    @Test fun swipeAndScrollStepsRunDirectCommandsWithTargetDistanceDuration() {
        val phone = FakePhone()
        ok(run(phone, json("""{"request_id":"g1","steps":[
            {"op":"swipe","direction":"up","distance":600,"x":500,"y":500,"duration_ms":250,"target":"main"},
            {"op":"swipe","startX":800,"startY":500,"endX":200,"endY":500,"durationMs":120,"target":"virtual"},
            {"op":"scroll","direction":"down","distance":450,"durationMs":300,"target":"main"},
            {"op":"scroll","direction":"up","amount":5}]}""")))
        assertEquals(listOf("phone.swipe", "phone.swipe", "phone.scroll", "phone.scroll"), phone.acts.map { it.first })
        val a0 = phone.acts[0].second
        assertEquals("up", a0["direction"]!!.jsonPrimitive.content)
        assertEquals(600, a0["distance"]!!.jsonPrimitive.content.toInt())
        assertEquals(250, a0["durationMs"]!!.jsonPrimitive.content.toInt())
        assertEquals("main", a0["screen"]!!.jsonPrimitive.content)
        assertFalse("target" in a0); assertFalse("duration_ms" in a0)
        assertEquals("agent", phone.acts[1].second["screen"]!!.jsonPrimitive.content)
        assertEquals(450, phone.acts[2].second["distance"]!!.jsonPrimitive.content.toInt())
        assertEquals("main", phone.acts[2].second["screen"]!!.jsonPrimitive.content)
        assertEquals(5, phone.acts[3].second["amount"]!!.jsonPrimitive.content.toInt())
        assertEquals(0, phone.reads)
    }

    @Test fun swipeAndScrollStepsRejectBadFieldsByName() {
        for ((step, detail) in listOf(
            """{"op":"swipe"}""" to "field=startX",
            """{"op":"swipe","startX":1,"startY":2,"endX":3}""" to "field=startX",
            """{"op":"swipe","direction":"diagonal"}""" to "field=direction",
            """{"op":"swipe","direction":"up","distance":0}""" to "field=distance",
            """{"op":"swipe","direction":"up","distance":901}""" to "field=distance",
            """{"op":"swipe","direction":"up","durationMs":10}""" to "field=durationMs",
            """{"op":"swipe","direction":"up","durationMs":100,"duration_ms":200}""" to "field=duration_ms",
            """{"op":"swipe","direction":"up","target":"side"}""" to "field=target",
            """{"op":"swipe","direction":"up","x":500}""" to "field=x",
            """{"op":"scroll"}""" to "field=direction",
            """{"op":"scroll","direction":"down","amount":3,"distance":300}""" to "field=distance",
            """{"op":"scroll","direction":"down","amount":21}""" to "field=amount",
        )) {
            val phone = FakePhone()
            val r = err(run(phone, json("""{"request_id":"g2","steps":[$step]}""")))
            assertTrue("$step -> ${r.detail}", detail in (r.detail ?: ""))
            assertTrue(phone.acts.isEmpty())
        }
    }

    @Test fun closeAppStepRunsPhoneCloseAppWithPackageUserAndForceStop() {
        val phone = FakePhone()
        val out = ok(run(phone, json(
            """{"request_id":"c1","steps":[{"op":"close_app","package":"com.example.app","user":999,"force_stop":true}]}""")))
        assertEquals(1, out["completed"]!!.jsonPrimitive.content.toInt())
        assertEquals(listOf("phone.close_app"), phone.acts.map { it.first })
        val args = phone.acts[0].second
        assertEquals("com.example.app", args["package"]!!.jsonPrimitive.content)
        assertEquals(999, args["user"]!!.jsonPrimitive.content.toInt())
        assertEquals(JsonPrimitive(true), args["force_stop"])
        assertTrue("request_id" in args)
    }

    @Test fun closeAppStepRejectsBadFieldsAndKeepsUnknownOpUnknown() {
        for ((step, detail) in listOf(
            """{"op":"close_app"}""" to "field=package",
            """{"op":"close_app","package":"x","user":-1}""" to "field=user",
            """{"op":"close_app","package":"x","user":"999"}""" to "field=user",
            """{"op":"close_app","package":"x","force_stop":"yes"}""" to "field=force_stop",
            """{"op":"close_app","package":"x","target":"main"}""" to "reason=unknown_field",
            """{"op":"rm_rf"}""" to "reason=unknown_op",
        )) {
            val phone = FakePhone()
            val r = err(run(phone, json("""{"request_id":"c2","steps":[$step]}""")))
            assertTrue("$step -> ${r.detail}", detail in (r.detail ?: ""))
            assertTrue(phone.acts.isEmpty())
        }
    }

    @Test fun keyTargetMainHomeBackRecents() {
        val phone = FakePhone()
        ok(run(phone, json("""{"request_id":"k1","steps":[
            {"op":"key","key":"home","target":"main"},
            {"op":"key","key":"recents","target":"main"},
            {"op":"key","key":"back","target":"main"},
            {"op":"key","key":"home"}]}""")))
        assertEquals(listOf("phone.press_key", "phone.press_key", "phone.press_back", "phone.press_key"),
            phone.acts.map { it.first })
        assertEquals("KEYCODE_HOME", phone.acts[0].second["key"]!!.jsonPrimitive.content)
        assertEquals("main", phone.acts[0].second["target"]!!.jsonPrimitive.content)
        assertEquals("KEYCODE_APP_SWITCH", phone.acts[1].second["key"]!!.jsonPrimitive.content)
        assertEquals("main", phone.acts[2].second["target"]!!.jsonPrimitive.content)
        assertFalse("target" in phone.acts[3].second)
        val bad = err(run(FakePhone(), json(
            """{"request_id":"k2","steps":[{"op":"key","key":"home","target":"elsewhere"}]}""")))
        assertTrue(bad.detail, "field=target" in (bad.detail ?: ""))
    }
}
