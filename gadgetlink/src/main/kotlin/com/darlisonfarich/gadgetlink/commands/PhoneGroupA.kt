// Grupo A (sessão/apps) — validação pura dos comandos phone.* promovidos ao catálogo
// do Dev (2026-12-22): cancel, close_app, list_apps, press_back, press_key, print_app,
// type_text, scroll, swipe, gesture. Sem Android aqui: o host (app) executa sobre o
// motor Mika; este arquivo só decide o que é aceitável, fail-closed — entrada fora do
// contrato é recusa, nunca coerção silenciosa (coordenada 1000 não vira 999).
package com.darlisonfarich.gadgetlink.commands

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

object PhoneGroupA {
    /** Os 10 comandos do grupo, na ordem anunciada. */
    val COMMANDS = listOf(
        "phone.cancel", "phone.close_app", "phone.list_apps", "phone.press_back",
        "phone.press_key", "phone.print_app", "phone.type_text", "phone.scroll",
        "phone.swipe", "phone.gesture",
    )

    /** Teclas permitidas na tela virtual. Power/volume/mídia ficam fora (volume/media têm comando próprio). */
    val VIRTUAL_KEYS = setOf(
        "KEYCODE_BACK", "KEYCODE_HOME", "KEYCODE_APP_SWITCH", "KEYCODE_ENTER",
        "KEYCODE_DEL", "KEYCODE_FORWARD_DEL", "KEYCODE_TAB", "KEYCODE_ESCAPE",
        "KEYCODE_DPAD_UP", "KEYCODE_DPAD_DOWN", "KEYCODE_DPAD_LEFT", "KEYCODE_DPAD_RIGHT",
        "KEYCODE_DPAD_CENTER", "KEYCODE_PAGE_UP", "KEYCODE_PAGE_DOWN",
        "KEYCODE_MOVE_HOME", "KEYCODE_MOVE_END",
    )

    /** Na tela principal só ações globais de navegação — nunca digitar/tecla arbitrária no dono. */
    val MAIN_KEYS = setOf("KEYCODE_BACK", "KEYCODE_HOME", "KEYCODE_APP_SWITCH")

    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    fun validPackage(pkg: String?): Boolean = pkg != null && pkg.length <= 200 && PACKAGE.matches(pkg)

    /**
     * Usuário Android do app: null = cópia principal; 999 = clone declarado (o caso do
     * dono). Qualquer outro id válido também é aceito, mas sempre explícito no pedido —
     * nunca inferido. Fora de 0..999999 = recusa (null aqui significa inválido quando
     * [present]); quem chama distingue ausência de invalidez.
     */
    fun validUser(user: Int?): Boolean = user == null || user in 0..999_999

    /**
     * Tela pedida: virtual é o padrão; main só quando dito. [target] é alias de [screen]
     * (contrato do Manus 96). Valor inválido ou screen/target em desacordo = null (recusa).
     */
    fun screenOf(params: JsonObject): String? {
        fun norm(k: String): String? = when (str(params, k)?.lowercase()) {
            "main" -> "main"
            "agent", "virtual" -> "virtual"
            null -> if (k in params) null else "absent"
            else -> null
        }
        val screen = norm("screen")
        val target = norm("target")
        if (screen == null || target == null) return null
        if (screen != "absent" && target != "absent" && screen != target) return null
        return when {
            screen != "absent" -> screen
            target != "absent" -> target
            else -> "virtual"
        }
    }

    /** Coordenada normalizada estrita: inteiro JSON em 0..999, sem string nem fração. */
    fun coord(params: JsonObject, key: String): Int? =
        (params[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull?.takeIf { it in 0..999 }

    fun hasCoord(params: JsonObject, key: String): Boolean = params[key] != null

    /**
     * Caminhos do phone.gesture: 1–2 dedos, 2–32 pontos [x,y] normalizados 0..999.
     * Qualquer desvio (tipo, tamanho, faixa) = null, recusa inteira — gesto parcial
     * sobre a tela do dono é pior que gesto nenhum.
     */
    fun gesturePaths(params: JsonObject): List<List<Pair<Int, Int>>>? {
        val paths = params["paths"] as? JsonArray ?: return null
        if (paths.size !in 1..2) return null
        return paths.map { path ->
            val points = path as? JsonArray ?: return null
            if (points.size !in 2..32) return null
            points.map { point ->
                val xy = point as? JsonArray ?: return null
                if (xy.size != 2) return null
                val x = (xy[0] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
                val y = (xy[1] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
                if (x == null || y == null || x !in 0..999 || y !in 0..999) return null
                x to y
            }
        }
    }

    /** Duração de gesto/swipe/scroll: padrão 400ms, faixa fechada 50..5000; fora = null. */
    fun durationMs(params: JsonObject): Long? {
        val raw = params["durationMs"] ?: return 400L
        val v = (raw as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: return null
        return v.toLong().takeIf { it in 50..5_000 }
    }

    /** Filtro do list_apps: casa pacote ou rótulo, sem caixa; query vazia = tudo. */
    fun appMatches(pkg: String, label: String, query: String?): Boolean {
        val q = query?.trim()?.lowercase().orEmpty()
        return q.isEmpty() || q in pkg.lowercase() || q in label.lowercase()
    }

    fun str(params: JsonObject, key: String): String? =
        (params[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    fun int(params: JsonObject, key: String): Int? =
        (params[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
}
