package com.wangzan101.mika.core.shell

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * "Mostrar toques" e "Localização do ponteiro" pelo ajudante (build 61, ordem do dono).
 *
 * A página Opções do desenvolvedor não é lida nem tocada pelo serviço de acessibilidade do app (o Android 14+ guarda
 * telas sensíveis para as ferramentas de acessibilidade, e o app não se declara uma). Estes dois ajustes chegam então
 * pelo ajudante, que roda como shell, por nome, e mais nada chega: nunca a depuração USB, nunca outra opção do
 * desenvolvedor. Os comandos saem só da tabela fixa [KEYS]; nenhum texto de quem chama vai para o shell. Um argumento
 * fora da tabela, ou que não é booleano, recusa a chamada inteira antes de qualquer comando.
 *
 * Responde como as outras ferramentas de telefone: `{ok: true, show_touches, pointer_location}` com o que o sistema tem
 * depois da escrita (lido de volta), ou `{ok: false, error}` com um código fixo.
 */
object TouchOverlays {
    /** Os únicos ajustes alcançáveis: o nome do parâmetro é a chave em Settings.System. */
    val KEYS: List<String> = listOf("show_touches", "pointer_location")

    /** A chave de idempotência das escritas, aceita e ignorada (os dois ajustes são idempotentes). */
    private const val REQUEST_ID = "request_id"

    fun fail(error: String): JsonObject = buildJsonObject { put("ok", false); put("error", error) }

    /** O que a chamada pede: chave -> ligar. Vazio = só ler. null = argumento fora da tabela ou que não é booleano. */
    fun request(args: JsonObject): Map<String, Boolean>? {
        val wanted = LinkedHashMap<String, Boolean>()
        for ((key, value) in args) {
            if (key == REQUEST_ID) continue
            if (key !in KEYS) return null
            val primitive = value as? JsonPrimitive ?: return null
            if (primitive.isString) return null
            wanted[key] = primitive.booleanOrNull ?: return null
        }
        return KEYS.filter { it in wanted }.associateWith { wanted.getValue(it) }
    }

    fun writeCommand(key: String, on: Boolean): String {
        require(key in KEYS) { "not a touch overlay: $key" }
        return "settings put system $key ${if (on) 1 else 0}"
    }

    fun readCommand(key: String): String {
        require(key in KEYS) { "not a touch overlay: $key" }
        return "settings get system $key"
    }

    /** `settings get` dá 1 ou 0, ou "null" quando a chave nunca foi gravada (o ajuste está desligado). */
    fun parse(output: String?): Boolean? = when (output?.trim()) {
        "1" -> true
        "0", "null" -> false
        else -> null
    }

    /**
     * Pede pelo [shell] (o runCommand do ajudante: código de saída e saída; null = sem ajudante) as escritas pedidas e
     * depois lê os dois ajustes de volta. Para na primeira escrita recusada.
     */
    fun run(args: JsonObject, shell: (String) -> Pair<Int, String>?): JsonObject {
        val wanted = request(args) ?: return fail("invalid_arguments")
        for ((key, on) in wanted) {
            val (code, _) = shell(writeCommand(key, on)) ?: return fail("helper_required")
            if (code != 0) return fail("setting_write_failed")
        }
        val state = LinkedHashMap<String, Boolean>()
        for (key in KEYS) {
            val (code, output) = shell(readCommand(key)) ?: return fail("helper_required")
            state[key] = (if (code == 0) parse(output) else null) ?: return fail("setting_read_failed")
        }
        if (wanted.any { (key, on) -> state[key] != on }) return fail("setting_not_applied")
        return buildJsonObject {
            put("ok", true)
            state.forEach { (key, on) -> put(key, on) }
        }
    }
}
