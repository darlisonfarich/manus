package com.darlisonfarich.gadgetlink.commands

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

// A MATRIZ DO PORTÃO NOVO ("link sem burocracia", frente de 2026-11-29; desenho em
// ~/workspace/missao-manus/menos-burocracia/DESENHO.md, seções 4 e 9).
//
// Hoje o portão de produção (GadgetLinkCommands.gate, no app) lê os interruptores do "Conectar um
// computador" (McpSettings): foi por isso que o link ficou horas negando phone.* com
// local_gate_denied/remote_access_disabled até alguém ligar um interruptor de outro recurso. A
// correção (DESENHO.md) cria as prefs próprias do link (link_phone_control/link_phone_writes no
// SharedPreferences gadget_link, objeto GadgetPhoneAccess) com migração que semeia das do MCP uma
// única vez — e SÓ em atualização (correção B1 da 2ª revisão: instalação nova nasce desligada,
// sem semear do MCP): depois de semeadas, as prefs do link mandam e o MCP é ignorado —
// desacoplamento total.
//
// ESCOPO deste arquivo: o ponto 0 do inventário do desenho (o portão do dispatcher) e a semântica
// da migração VISTA PELO PORTÃO. Os pontos 1–9 (resolvedor do AndroidDirectPhoneHost por origem e
// o payload writeEnabled do phone.status) vivem no módulo app (Android) e NÃO rodam na receita JVM
// da casa — estão listados como pendentes em TESTES.md, com as asserções exatas a rodar lá.
//
// [LinkGateState] é a implementação de REFERÊNCIA da tabela de decisão, escrita como o portão tem
// que se comportar — semeadura ÚNICA com marcador, NÃO fallback por leitura: prefs ausentes =
// ainda não semeadas; a primeira avaliação de um phone.* semeia de uma vez e grava o marcador
// (link_phone_gate_v1 na produção; o campo migrated aqui) — copiando os dois valores do MCP
// SOMENTE se houver evidência de atualização (o campo isUpdate aqui; na produção,
// firstInstallTime != lastUpdateTime); instalação nova semeia false/false. Daí em diante o MCP
// nunca mais é lido, nem se ele mudar depois. A decisão de produção vive em GadgetPhoneAccess +
// GadgetLinkCommands.gate (módulo app, branch feat/link-sem-burocracia) e segue esta mesma tabela;
// a lógica de produção em si (migração, setters, commit) é provada em JVM pelo harness em
// tools/gadget-phone-access-harness, que roda o GadgetPhoneAccessCore real — esta matriz fixa o
// contrato do portão e a composição com o despachante.
// Enquanto isso, estes testes fixam o contrato e provam a composição com o despachante de verdade
// e o catálogo de verdade:
//  - o portão é consultado por comando, com a flag writes do catálogo (leitura x escrita);
//  - passar pelo portão aqui = o stub responde not_implemented (nada executa além do portão);
//  - linktest.* não passa pelo portão do telefone: só a parada total do app (quit) nega linktest;
//  - exceção ao ler a pref = negado (o despachante falha fechado — DESENHO.md §9.1).
private class LinkGateState(
    var quit: Boolean = false,
    /** Preferência própria do link: controle do celular. null = ainda não semeada. */
    var linkControl: Boolean? = null,
    /** Preferência própria do link: escrita pelo link. null = ainda não semeada. */
    var linkWrites: Boolean? = null,
    var mcpEnabled: Boolean = false,
    var mcpWrites: Boolean = false,
    /** Evidência de atualização (na produção: firstInstallTime != lastUpdateTime). Sem ela, não semeia do MCP. */
    var isUpdate: Boolean = true,
    /** Simula a leitura da pref lançando exceção (prefs corrompidas): o portão tem que negar. */
    var brokenRead: Boolean = false,
) {
    /** O marcador link_phone_gate_v1: prefs já presentes (ou já semeadas) = nunca mais lê o MCP. */
    private var migrated = linkControl != null && linkWrites != null

    /**
     * Semeadura única (o ensureMigrated do GadgetPhoneAccess em produção): com evidência de
     * atualização, copia o MCP 1× e marca; instalação nova marca com false/false (B1).
     */
    private fun ensureMigrated() {
        if (migrated) return
        linkControl = if (isUpdate) mcpEnabled else false
        linkWrites = if (isUpdate) mcpWrites else false
        migrated = true
    }

    fun gate(): LocalGate = LocalGate { command ->
        when {
            quit -> "app stopped (quit requested)"
            command.name.startsWith("phone.") -> {
                if (brokenRead) throw IllegalStateException("prefs broken")
                ensureMigrated()
                when {
                    linkControl != true -> "remote_access_disabled"
                    command.writes && linkWrites != true -> "write_disabled"
                    else -> null
                }
            }
            else -> null
        }
    }
}

class LinkGateMatrixTest {
    private val opened = ArrayList<CommandDispatcher>()

    @After fun close() = opened.forEach { it.close() }

    // A partição leitura/escrita que a matriz espera — conferida contra o catálogo no primeiro teste.
    private val reads = listOf(
        "phone.task_status", "phone.wait_task", "phone.list_tasks", "phone.device_state",
        "phone.status", "phone.get_state", "phone.reconcile", "phone.get_tree",
        "phone.get_screenshot", "phone.list_apps",
    )
    private val writes = listOf(
        "phone.run_task", "phone.answer_task", "phone.steer_task", "phone.cancel_task",
        "phone.wake", "phone.unlock", "phone.approval_issue", "phone.open_app", "phone.tap",
        "phone.type_text", "phone.scroll", "phone.swipe", "phone.gesture", "phone.press_key",
        "phone.volume", "phone.media", "phone.press_back", "phone.run_batch", "phone.cancel",
        "phone.touch_overlays",
    )

    private fun dispatcher(state: LinkGateState): CommandDispatcher =
        CommandDispatcher(CommandCatalog.museManus(includeStubs = true), state.gate()).also { opened += it }

    private fun s(v: String) = JsonPrimitive(v)

    /** Parâmetros mínimos válidos (só o tipo é conferido nesta camada) para o stub ser alcançado. */
    private fun paramsFor(name: String): JsonObject = when (name) {
        "phone.run_task" -> JsonObject(mapOf("goal" to s("x")))
        "phone.task_status", "phone.wait_task", "phone.cancel_task" ->
            JsonObject(mapOf("task_id" to s("t")))
        "phone.answer_task", "phone.steer_task" ->
            JsonObject(mapOf("task_id" to s("t"), "text" to s("x")))
        "phone.reconcile" -> JsonObject(mapOf("request_id" to s("r"), "kind" to s("action")))
        "phone.approval_issue" ->
            JsonObject(mapOf("tool" to s("phone_tap"), "arguments" to JsonObject(emptyMap())))
        "phone.open_app" -> JsonObject(mapOf("package" to s("com.example"), "request_id" to s("r")))
        "phone.tap", "phone.swipe", "phone.press_back" -> JsonObject(mapOf("request_id" to s("r")))
        "phone.type_text" -> JsonObject(mapOf("text" to s("x"), "request_id" to s("r")))
        "phone.scroll" -> JsonObject(mapOf("direction" to s("down"), "request_id" to s("r")))
        "phone.gesture" -> JsonObject(mapOf(
            "paths" to JsonArray(listOf(JsonArray(listOf(
                JsonArray(listOf(JsonPrimitive(0), JsonPrimitive(0))),
                JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(1))),
            )))),
            "request_id" to s("r"),
        ))
        "phone.press_key" -> JsonObject(mapOf("key" to s("KEYCODE_BACK"), "request_id" to s("r")))
        "phone.volume" -> JsonObject(mapOf("direction" to s("up"), "request_id" to s("r")))
        "phone.media" -> JsonObject(mapOf("action" to s("play_pause"), "request_id" to s("r")))
        "phone.run_batch" ->
            JsonObject(mapOf("commands" to JsonArray(emptyList()), "request_id" to s("r")))
        else -> JsonObject(emptyMap())
    }

    private fun CommandDispatcher.invokeOne(id: String, command: String): JsonObject {
        val replies = Collections.synchronizedList(ArrayList<JsonObject>())
        onInvoke(
            JsonObject(mapOf(
                "method" to JsonPrimitive("link.invoke"),
                "id" to JsonPrimitive(id),
                "command" to JsonPrimitive(command),
                "params" to paramsFor(command),
            )),
        ) { replies.add(it); true }
        val until = System.currentTimeMillis() + 5_000
        while (replies.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(5)
        assertTrue("sem resposta para $command", replies.isNotEmpty())
        return replies.single()
    }

    private fun JsonObject.error(): String? = (this["error"] as? JsonPrimitive)?.content
    private fun JsonObject.detail(): String? = (this["detail"] as? JsonPrimitive)?.content

    private fun assertPassedGate(result: JsonObject, what: String) =
        assertEquals("$what: passou pelo portão (stub responde not_implemented)", "not_implemented", result.error())

    private fun assertDenied(result: JsonObject, detail: String, what: String) {
        assertEquals("$what: erro", "local_gate_denied", result.error())
        assertEquals("$what: detail", detail, result.detail())
    }

    /** Uma linha da matriz: detail null = passa pelo portão; senão, negado com esse detail. */
    private fun assertRow(d: CommandDispatcher, row: String, readDetail: String?, writeDetail: String?) {
        for (name in reads) {
            val r = d.invokeOne("$row-$name", name)
            if (readDetail == null) assertPassedGate(r, "$row $name") else assertDenied(r, readDetail, "$row $name")
        }
        for (name in writes) {
            val r = d.invokeOne("$row-$name", name)
            if (writeDetail == null) assertPassedGate(r, "$row $name") else assertDenied(r, writeDetail, "$row $name")
        }
        val ping = d.invokeOne("$row-ping", LinkTestCommands.PING)
        assertEquals("$row linktest.ping segue respondendo", JsonPrimitive(true), ping["ok"])
    }

    @Test
    fun catalogPartitionsMatchTheMatrix() {
        val catalog = CommandCatalog.museManus(includeStubs = true)
        val phone = catalog.announced.filter { it.name.startsWith("phone.") }
        assertEquals((reads + writes).toSet(), phone.map { it.name }.toSet())
        for (spec in phone) {
            assertEquals("${spec.name}: flag writes", spec.name in writes, spec.writes)
            assertTrue("${spec.name}: neste catálogo é stub", !spec.implemented)
        }
    }

    @Test
    fun controlOffDeniesEveryPhoneCommandButLinkTestStillAnswers() {
        val d = dispatcher(LinkGateState(linkControl = false, linkWrites = false))
        assertRow(d, "off", readDetail = "remote_access_disabled", writeDetail = "remote_access_disabled")
    }

    @Test
    fun controlOffWritesOnIsInert() {
        // DESENHO.md D4: escrita sem controle é inerte — nega com remote_access_disabled, nunca write_disabled.
        val d = dispatcher(LinkGateState(linkControl = false, linkWrites = true))
        assertRow(d, "off-writes-on", readDetail = "remote_access_disabled", writeDetail = "remote_access_disabled")
    }

    @Test
    fun controlOnWritesOffReadsPassAndWritesAreDeniedWriteDisabled() {
        val d = dispatcher(LinkGateState(linkControl = true, linkWrites = false))
        assertRow(d, "sem-escrita", readDetail = null, writeDetail = "write_disabled")
    }

    @Test
    fun controlOnWritesOnEverythingPasses() {
        val d = dispatcher(LinkGateState(linkControl = true, linkWrites = true))
        assertRow(d, "tudo-on", readDetail = null, writeDetail = null)
    }

    @Test
    fun quitDeniesEverythingIncludingLinkTest() {
        val d = dispatcher(LinkGateState(quit = true, linkControl = true, linkWrites = true))
        for (name in listOf(LinkTestCommands.PING, LinkTestCommands.ECHO_VERIFY, LinkTestCommands.RESPONSE_SIZE_PROBE)) {
            assertDenied(d.invokeOne("quit-$name", name), "app stopped (quit requested)", "quit $name")
        }
        assertDenied(d.invokeOne("quit-read", "phone.get_tree"), "app stopped (quit requested)", "quit leitura")
        assertDenied(d.invokeOne("quit-write", "phone.tap"), "app stopped (quit requested)", "quit escrita")
    }

    @Test
    fun prefReadExceptionDeniesPhoneCommandsAndLinkTestStillAnswers() {
        // DESENHO.md §9.1: exceção na leitura da pref = negado (falha fechada), sem derrubar o linktest.
        val d = dispatcher(LinkGateState(brokenRead = true, linkControl = true, linkWrites = true))
        for (name in listOf("phone.get_tree", "phone.status", "phone.tap", "phone.open_app")) {
            val r = d.invokeOne("broken-$name", name)
            assertEquals("$name: erro", "local_gate_denied", r.error())
            assertTrue("$name: detail de falha do portão", r.detail()?.startsWith("gate failed") == true)
        }
        val ping = d.invokeOne("broken-ping", LinkTestCommands.PING)
        assertEquals("linktest.ping segue respondendo", JsonPrimitive(true), ping["ok"])
    }

    @Test
    fun migrationNoPrefsFollowsMcpFullyOn() {
        val d = dispatcher(LinkGateState(mcpEnabled = true, mcpWrites = true))
        assertRow(d, "mig-on", readDetail = null, writeDetail = null)
    }

    @Test
    fun migrationNoPrefsFollowsMcpWritesOff() {
        val d = dispatcher(LinkGateState(mcpEnabled = true, mcpWrites = false))
        assertRow(d, "mig-sem-escrita", readDetail = null, writeDetail = "write_disabled")
    }

    @Test
    fun migrationNoPrefsFollowsMcpOff() {
        // Instalação que nunca mexeu em nada: o comportamento de hoje (negado) se mantém.
        val d = dispatcher(LinkGateState(mcpEnabled = false, mcpWrites = false))
        assertRow(d, "mig-off", readDetail = "remote_access_disabled", writeDetail = "remote_access_disabled")
    }

    @Test
    fun freshInstallDoesNotSeedFromMcpEvenWithMcpFullyOn() {
        // Correção B1 da 2ª revisão: instalação nova (sem evidência de atualização) com o dono
        // tendo ligado o MCP antes de parear — o link nasce DESLIGADO, sem herdar o MCP.
        val d = dispatcher(LinkGateState(isUpdate = false, mcpEnabled = true, mcpWrites = true))
        assertRow(d, "fresh", readDetail = "remote_access_disabled", writeDetail = "remote_access_disabled")
    }

    @Test
    fun migrationSeedsOnceAndNeverFollowsMcpAgain() {
        // Desenho, plano de testes 2(c): semeado o marcador, mudar o MCP não anda a pref.
        val state = LinkGateState(mcpEnabled = true, mcpWrites = true)
        val d = dispatcher(state)
        assertRow(d, "seed", readDetail = null, writeDetail = null)
        state.mcpEnabled = false
        state.mcpWrites = false
        assertRow(d, "seed2", readDetail = null, writeDetail = null)
    }

    @Test
    fun explicitOffBeatsMcpOn() {
        // Desacoplamento, caso (b): pref do link desligada nega pelo link mesmo com o MCP ligado.
        val d = dispatcher(LinkGateState(linkControl = false, linkWrites = false, mcpEnabled = true, mcpWrites = true))
        assertRow(d, "off-explicito", readDetail = "remote_access_disabled", writeDetail = "remote_access_disabled")
    }

    @Test
    fun explicitOnBeatsMcpOff() {
        // Desacoplamento, caso (a) — o coração do "sem burocracia": prefs do link ligadas funcionam
        // com o "Conectar um computador" DESLIGADO. O link não depende mais do interruptor do MCP.
        val d = dispatcher(LinkGateState(linkControl = true, linkWrites = true, mcpEnabled = false, mcpWrites = false))
        assertRow(d, "on-explicito", readDetail = null, writeDetail = null)
    }
}
