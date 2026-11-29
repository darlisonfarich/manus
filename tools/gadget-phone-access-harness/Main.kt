import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.gadget.GadgetBoolStore
import com.wangzan101.mika.gadget.GadgetPhoneAccess
import com.wangzan101.mika.gadget.GadgetPhoneAccessCore
import kotlin.system.exitProcess

/**
 * Harness JVM do GadgetPhoneAccess (correção da 2ª revisão, REVISAO-MAUSBOT):
 * roda a lógica de PRODUÇÃO — GadgetPhoneAccessCore e, nos cenários S, o objeto
 * GadgetPhoneAccess inteiro contra stubs de Android — nos cenários A/B/C/E que a
 * revisão executou contra a versão antiga (onde A, B e E falhavam).
 *
 * Rode com tools/gadget-phone-access-harness/run.sh. Sai com código 1 se qualquer
 * cenário falhar.
 */

private var failures = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    println("  " + (if (cond) "PASS " else "FAIL ") + name + (if (!cond && detail.isNotEmpty()) " — $detail" else ""))
    if (!cond) failures++
}

/** GadgetBoolStore com memória + "disco" separados, mesma semântica do FakePrefs da revisão. */
private class FakeBoolStore(val disk: MutableMap<String, Boolean> = HashMap()) : GadgetBoolStore {
    private var mem = HashMap(disk)
    var diskFails = false
    override fun get(key: String, default: Boolean) = mem[key] ?: default
    override fun contains(key: String) = mem.containsKey(key)
    override fun putAll(values: Map<String, Boolean>): Boolean {
        mem.putAll(values)
        if (diskFails) return false
        disk.putAll(values)
        return true
    }
    fun restart() {
        mem = HashMap(disk)
    }
}

private class FakeMcp(var enabled: Boolean, var writes: Boolean, var throws: Boolean = false) {
    var accesses = 0
    fun state(): Pair<Boolean, Boolean> {
        accesses++
        if (throws) throw IllegalStateException("McpRuntime init falhou")
        return enabled to writes
    }
}

private fun core(store: FakeBoolStore, mcp: FakeMcp, isUpdate: Boolean) =
    GadgetPhoneAccessCore(store, mcp::state, { isUpdate })

fun main() {
    println("== A) instalação limpa: MCP on/on ANTES de tocar no link; 1ª leitura (B1)")
    run {
        val store = FakeBoolStore()
        val mcp = FakeMcp(enabled = true, writes = true)
        val access = core(store, mcp, isUpdate = false)
        check("controle nasce desligado", !access.controlEnabled())
        check("escrita nasce desligada", !access.writesEnabled())
        check("MCP nem foi consultado", mcp.accesses == 0, "acessos=${mcp.accesses}")
        check(
            "disco: marcador + false/false",
            store.disk == mapOf(
                GadgetPhoneAccessCore.KEY_CONTROL to false,
                GadgetPhoneAccessCore.KEY_WRITES to false,
                GadgetPhoneAccessCore.KEY_GATE_V1 to true,
            ),
            "disco=${store.disk}",
        )
    }

    println("== A2) ATUALIZAÇÃO com MCP on/on (o setup do Darlison): semeia e desacopla")
    run {
        val store = FakeBoolStore()
        val mcp = FakeMcp(enabled = true, writes = true)
        val access = core(store, mcp, isUpdate = true)
        check("controle semeado ligado", access.controlEnabled())
        check("escrita semeada ligada", access.writesEnabled())
        mcp.enabled = false
        mcp.writes = false
        check("MCP desligado depois NÃO derruba o link", access.controlEnabled() && access.writesEnabled())
    }

    println("== B) migração falha -> dono toca DESATIVAR -> MCP volta on/on -> leitura (B2)")
    run {
        val store = FakeBoolStore()
        val mcp = FakeMcp(enabled = true, writes = true, throws = true)
        val access = core(store, mcp, isUpdate = true)
        check("migração quebrada: leitura falha-fechado", !access.controlEnabled() && !access.writesEnabled())
        check("migração quebrada: nada gravado", store.disk.isEmpty(), "disco=${store.disk}")
        check("setter do dono grava", access.setControlEnabled(false))
        check(
            "disco: decisão do dono + marcador no mesmo commit (outra chave false)",
            store.disk == mapOf(
                GadgetPhoneAccessCore.KEY_CONTROL to false,
                GadgetPhoneAccessCore.KEY_WRITES to false,
                GadgetPhoneAccessCore.KEY_GATE_V1 to true,
            ),
            "disco=${store.disk}",
        )
        check("segundo setter grava", access.setWritesEnabled(false))
        mcp.throws = false
        check("MCP recuperado NÃO religa: controle segue desligado", !access.controlEnabled())
        check("MCP recuperado NÃO religa: escrita segue desligada", !access.writesEnabled())
    }

    println("== C) semeado true/true -> Desativar -> Ativar (comportamento atual; R1 pendente de decisão)")
    run {
        val store = FakeBoolStore()
        val mcp = FakeMcp(enabled = true, writes = true)
        val access = core(store, mcp, isUpdate = true)
        check("semeado true/true", access.controlEnabled() && access.writesEnabled())
        access.setControlEnabled(false)
        check("após Desativar: controle off, escrita armada e inerte", !access.controlEnabled() && access.writesEnabled())
        access.setControlEnabled(true)
        check("após Ativar: true/true (a escrita volta com o controle — D4)", access.controlEnabled() && access.writesEnabled())
    }

    println("== D) migração quebrada: leituras repetidas seguem falha-fechado (custo = R5, fora do escopo)")
    run {
        val store = FakeBoolStore()
        val mcp = FakeMcp(enabled = true, writes = true, throws = true)
        val access = core(store, mcp, isUpdate = true)
        repeat(5) { access.controlEnabled() }
        check("5 leituras, tudo negado", !access.controlEnabled())
        println("  info: MCP acessado ${mcp.accesses}x em 6 leituras (a migração tenta de novo a cada leitura enquanto falha)")
    }

    println("== E) instalação limpa, disco falha no commit da semeadura; dono liga o MCP; reinício (R4+B1)")
    run {
        val store = FakeBoolStore()
        val mcp = FakeMcp(enabled = false, writes = false)
        val access = core(store, mcp, isUpdate = false)
        store.diskFails = true
        check("leitura com disco falhando: desligado", !access.controlEnabled())
        check("marcador NÃO persistiu no disco", store.disk.isEmpty(), "disco=${store.disk}")
        store.diskFails = false
        mcp.enabled = true
        mcp.writes = true
        store.restart()
        check("após reinício: NÃO semeia do MCP atual (instalação nova)", !access.controlEnabled() && !access.writesEnabled())
        check(
            "disco: marcador + false/false gravados na nova tentativa",
            store.disk[GadgetPhoneAccessCore.KEY_GATE_V1] == true &&
                store.disk[GadgetPhoneAccessCore.KEY_CONTROL] == false &&
                store.disk[GadgetPhoneAccessCore.KEY_WRITES] == false,
            "disco=${store.disk}",
        )
    }

    println("== R4-setter) disco falhando: o setter devolve false (a UI não mostra sucesso)")
    run {
        val store = FakeBoolStore()
        val mcp = FakeMcp(enabled = false, writes = false)
        val access = core(store, mcp, isUpdate = false)
        access.controlEnabled() // migra (instalação nova) com disco ok
        store.diskFails = true
        check("setControlEnabled com disco falhando devolve false", !access.setControlEnabled(true))
        store.diskFails = false
        check("setControlEnabled com disco ok devolve true", access.setControlEnabled(true))
        check("e o valor vale", access.controlEnabled())
    }

    println("== S1) OBJETO de produção, instalação limpa (tempos iguais), MCP on/on")
    run {
        val app = MikaApp()
        app.settings.enabled.value = true
        app.settings.directWritesEnabled.value = true
        check("controle desligado", !GadgetPhoneAccess.controlEnabled(app))
        check("escrita desligada", !GadgetPhoneAccess.writesEnabled(app))
        check("MCP nem consultado pelo objeto", app.mcpAccesses == 0, "acessos=${app.mcpAccesses}")
    }

    println("== S2) OBJETO de produção, ATUALIZAÇÃO (lastUpdateTime > firstInstallTime), MCP on/on")
    run {
        val app = MikaApp()
        app.lastUpdateTime = 2_000L
        app.settings.enabled.value = true
        app.settings.directWritesEnabled.value = true
        check("controle ligado sem toque (mãos do Darlison seguem ligadas)", GadgetPhoneAccess.controlEnabled(app))
        check("escrita ligada sem toque", GadgetPhoneAccess.writesEnabled(app))
    }

    println("== S3) OBJETO de produção: migração falha -> Desativar -> MCP volta (B2 ponta a ponta)")
    run {
        val app = MikaApp()
        app.lastUpdateTime = 2_000L
        app.settings.enabled.value = true
        app.settings.directWritesEnabled.value = true
        app.mcpThrows = true
        check("leitura falha-fechado", !GadgetPhoneAccess.controlEnabled(app))
        check("setter grava a decisão", GadgetPhoneAccess.setControlEnabled(app, false))
        app.mcpThrows = false
        check("não religa sozinho", !GadgetPhoneAccess.controlEnabled(app) && !GadgetPhoneAccess.writesEnabled(app))
    }

    println()
    if (failures > 0) {
        println("RESULTADO: $failures cenário(s) FALHARAM")
        exitProcess(1)
    }
    println("RESULTADO: todos os cenários passaram")
}
