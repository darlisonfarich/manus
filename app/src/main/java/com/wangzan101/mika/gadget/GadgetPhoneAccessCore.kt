package com.wangzan101.mika.gadget

/**
 * Armazenamento booleano mínimo do núcleo do [GadgetPhoneAccess]: na produção é o
 * SharedPreferences "gadget_link"; no harness JVM (tools/gadget-phone-access-harness)
 * é um mapa com a mesma semântica documentada do Android.
 */
interface GadgetBoolStore {
    fun get(key: String, default: Boolean): Boolean
    fun contains(key: String): Boolean

    /**
     * Grava o lote inteiro numa única operação (um `commit()` na produção).
     * Devolve true somente se persistiu de verdade; pode lançar — quem chama
     * trata exceção como "não gravou".
     */
    fun putAll(values: Map<String, Boolean>): Boolean
}

/**
 * A lógica dos interruptores próprios do Gadget Link, pura e testável em JVM:
 * armazenamento, estado do MCP e evidência de atualização são injetados
 * ([GadgetPhoneAccess] monta o núcleo com as fontes reais do Android).
 *
 * Regras (desenho de 2026-11-29 + correção da 2ª revisão, REVISAO-MAUSBOT):
 *  - Leitura fresca e falha-fechado: exceção ou chave ausente = desligado.
 *  - Migração sem toque, UMA vez (marcador [KEY_GATE_V1]): só copia o McpSettings
 *    quando há evidência de ATUALIZAÇÃO — instalação nova nasce desligada (D3),
 *    sem nem consultar o MCP (B1). Em atualização, se a leitura do MCP falhar,
 *    nada é gravado (nem o marcador) e a próxima leitura tenta de novo.
 *  - A semeadura NUNCA sobrescreve chave que já existe (checagem por chave, B2).
 *  - Decisão do dono encerra a migração: o setter grava o valor E o marcador no
 *    MESMO commit; a outra chave, se ainda não existe, nasce `false` (B2).
 *  - Toda escrita confere o resultado do commit: false = não gravou (R4). Na
 *    migração, marcador que não persistiu não dá a migração por feita — neste
 *    processo a memória do SharedPreferences já reflete os valores, e no próximo
 *    processo a semeadura roda de novo, porque o marcador não está no disco.
 */
class GadgetPhoneAccessCore(
    private val store: GadgetBoolStore,
    /** Estado atual do McpSettings (controle, escrita). Pode lançar. */
    private val mcpState: () -> Pair<Boolean, Boolean>,
    /** true somente com evidência de que este processo é um UPDATE de uma versão anterior. */
    private val updateEvidence: () -> Boolean,
    private val lock: Any = Any(),
) {
    companion object {
        const val KEY_CONTROL = "link_phone_control"
        const val KEY_WRITES = "link_phone_writes"
        const val KEY_GATE_V1 = "link_phone_gate_v1"
    }

    fun controlEnabled(): Boolean {
        ensureMigrated()
        return read(KEY_CONTROL)
    }

    fun writesEnabled(): Boolean {
        ensureMigrated()
        return read(KEY_WRITES)
    }

    /** @return true somente se o commit persistiu. */
    fun setControlEnabled(on: Boolean): Boolean = decide(KEY_CONTROL, on)

    /** @return true somente se o commit persistiu. */
    fun setWritesEnabled(on: Boolean): Boolean = decide(KEY_WRITES, on)

    private fun read(key: String): Boolean =
        runCatching { store.get(key, false) }.getOrDefault(false)

    private fun contains(key: String): Boolean =
        runCatching { store.contains(key) }.getOrDefault(false)

    /**
     * O toque do dono é uma decisão final: valor + marcador no mesmo commit —
     * nenhuma migração tardia regrava por cima dela (B2). A outra chave, se ainda
     * não existe, é gravada `false` no mesmo lote: nasce desligada, nunca semeada.
     */
    private fun decide(key: String, on: Boolean): Boolean = synchronized(lock) {
        val values = LinkedHashMap<String, Boolean>()
        values[key] = on
        val other = if (key == KEY_CONTROL) KEY_WRITES else KEY_CONTROL
        if (!contains(other)) values[other] = false
        values[KEY_GATE_V1] = true
        runCatching { store.putAll(values) }.getOrDefault(false)
    }

    private fun ensureMigrated() {
        synchronized(lock) {
            runCatching {
                if (store.get(KEY_GATE_V1, false)) return
                val isUpdate = runCatching { updateEvidence() }.getOrDefault(false)
                val seed: Pair<Boolean, Boolean> = if (isUpdate) {
                    // Atualização: copia o estado que o dono já usava via MCP. Se a
                    // leitura falhar, não grava nada (nem o marcador) — fail-closed e
                    // a próxima leitura tenta de novo (desenho §3.2, item 4).
                    runCatching { mcpState() }.getOrNull() ?: return
                } else {
                    // Instalação nova: nasce desligada (D3/B1), sem consultar o MCP.
                    false to false
                }
                val values = LinkedHashMap<String, Boolean>()
                // B2: a semeadura preenche só o que falta; chave existente é decisão
                // (ou resto de decisão) e nunca é sobrescrita.
                if (!store.contains(KEY_CONTROL)) values[KEY_CONTROL] = seed.first
                if (!store.contains(KEY_WRITES)) values[KEY_WRITES] = seed.second
                values[KEY_GATE_V1] = true
                store.putAll(values)
                // R4: retorno do commit conferido pelo chamador lógico — se não
                // persistiu, o marcador não está no disco e o próximo processo
                // semeia de novo; nada aqui finge que gravou.
            }
        }
    }
}
