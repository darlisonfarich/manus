package com.darlisonfarich.gadgetlink

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A cópia de resgate do estado do link (build 58): identidade, pareamento e token do SDK em um JSON compacto, para o
 * app reinstalado voltar como o MESMO gadget (mesmo homelink-xxxxxx, mesmos tokens) sem colar o token nem parear de
 * novo. Onde a cópia mora é do app (fora deste módulo); aqui só o que entra e o que sai.
 *
 * Regras:
 *  - a cópia segue o estado local: despareou, a cópia perde o pareamento; nada local, não há cópia ([capture] = null);
 *  - restaurar só numa instalação limpa ([isFresh]): nunca por cima de estado local, nem de um token recém-colado;
 *  - cópia que não passa nas mesmas validações do estado local é recusada inteira, sem gravar nada pela metade.
 *
 * O refresh token gira a cada renovação; por isso a cópia tem de ser regravada a cada mudança (o [GadgetState.onChange]),
 * e uma cópia periódica (Auto Backup) não serve: voltaria com um refresh token já trocado.
 */
object GadgetStateSnapshot {
    const val VERSION = 1

    /** Os campos do pairing.json que o link usa (GadgetPairingStore e a conta do registro). */
    private val ESSENTIAL_PAIRING = listOf(
        "access_token", "refresh_token", "access_token_saved_at", "api_url_v2", "noise_host", "sdk_token_hint", "username",
    )

    private val compact = Json { prettyPrint = false }

    sealed interface Restore {
        data object Restored : Restore
        /** Já há identidade, pareamento ou token aqui: a cópia não é usada. */
        data object LocalStateExists : Restore
        data class Invalid(val reason: String) : Restore
    }

    /** Nenhum dos três arquivos existe: uma instalação limpa (ou estado apagado de propósito). */
    fun isFresh(state: GadgetState): Boolean =
        listOf(GadgetState.IDENTITY_FILE, GadgetState.PAIRING_FILE, GadgetState.SDK_TOKEN_FILE)
            .none { java.io.File(state.dir, it).exists() }

    /**
     * O estado atual em bytes, no máximo [maxBytes]: com o pairing.json inteiro se couber, senão só com os campos que o
     * link usa; null quando não há nada a guardar ou nem assim cabe.
     */
    fun capture(state: GadgetState, maxBytes: Int = Int.MAX_VALUE): ByteArray? {
        val mac = (state.loadJson(GadgetState.IDENTITY_FILE)?.get("mac") as? JsonPrimitive)
            ?.takeIf { it.isString && Identity.isValidMac(it.content) }?.content
        val token = runCatching { state.sdkToken() }.getOrNull()
        val pairing = state.pairing()?.takeIf { it.isNotEmpty() }
        if (mac == null && token == null && pairing == null) return null
        fun encode(p: JsonObject?): ByteArray = compact.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("v", VERSION)
            if (mac != null) put("identity", buildJsonObject { put("mac", mac) })
            if (p != null) put("pairing", p)
            if (token != null) put("sdk_token", token)
        }).toByteArray(Charsets.UTF_8)
        encode(pairing).takeIf { it.size <= maxBytes }?.let { return it }
        val trimmed = pairing?.let { JsonObject(it.filterKeys { key -> key in ESSENTIAL_PAIRING }) }
        return encode(trimmed).takeIf { it.size <= maxBytes }
    }

    /** Grava a cópia numa instalação limpa; ver [Restore]. Ordem: identidade, token, pareamento (o que o link lê por último). */
    fun restore(state: GadgetState, bytes: ByteArray): Restore {
        if (!isFresh(state)) return Restore.LocalStateExists
        val copy = when (val d = decode(bytes)) {
            is Decoded.Ok -> d
            is Decoded.Bad -> return Restore.Invalid(d.reason)
        }
        write(state, copy)
        return Restore.Restored
    }

    /** O estado tem pareamento salvo (o link tem com quem falar). */
    fun isPaired(state: GadgetState): Boolean = runCatching { state.pairing() }.getOrNull()?.isNotEmpty() == true

    /** A cópia gravada traz pareamento: gravar estado sem pareamento por cima dela apagaria o vínculo. */
    fun bytesHavePairing(bytes: ByteArray): Boolean {
        val json = runCatching { Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject }.getOrNull()
            ?: return false
        val pairing = json["pairing"] as? JsonObject ?: return false
        return pairing.isNotEmpty()
    }

    /**
     * Build 65: a cópia que o ajudante guardou fora do app, por cima de um link SEM pareamento. Numa reinstalação o ajudante
     * sobe depois que o link já sorteou uma identidade nova (sem pareamento, sem serventia): trocá-la pela do gadget que o
     * Muse conhece não perde nada. Só cópia com pareamento serve aqui (sem ele, trocar uma identidade por outra não ganha
     * nada); estado já pareado nunca é tocado ([Restore.LocalStateExists]). O token colado aqui fica quando a cópia não traz um.
     */
    fun restoreOverUnpaired(state: GadgetState, bytes: ByteArray): Restore {
        if (isPaired(state)) return Restore.LocalStateExists
        val copy = when (val d = decode(bytes)) {
            is Decoded.Ok -> d
            is Decoded.Bad -> return Restore.Invalid(d.reason)
        }
        if (copy.pairing == null) return Restore.Invalid("copy without pairing")
        write(state, copy)
        return Restore.Restored
    }

    private sealed interface Decoded {
        data class Ok(val mac: String?, val token: String?, val pairing: JsonObject?) : Decoded
        data class Bad(val reason: String) : Decoded
    }

    /** As mesmas validações do estado local, antes de gravar qualquer coisa: cópia ruim é recusada inteira. */
    private fun decode(bytes: ByteArray): Decoded {
        val json = runCatching { Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject }.getOrNull()
            ?: return Decoded.Bad("not a JSON object")
        if (json["v"] != JsonPrimitive(VERSION)) return Decoded.Bad("unknown version")
        val identity = json["identity"] as? JsonObject
        val mac = (identity?.get("mac") as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (identity != null && (mac == null || !Identity.isValidMac(mac))) return Decoded.Bad("bad identity")
        val token = (json["sdk_token"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (json["sdk_token"] != null && (token == null || !GadgetState.isValidSdkToken(token))) return Decoded.Bad("bad sdk token")
        val pairing = json["pairing"]?.let { it as? JsonObject ?: return Decoded.Bad("bad pairing") }
        if (pairing != null) {
            fun text(key: String) = (pairing[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
            if (text("access_token") == null || text("refresh_token") == null) return Decoded.Bad("pairing lacks device tokens")
            // Um pareamento só vale com a identidade a que foi dado.
            if (mac == null) return Decoded.Bad("pairing without identity")
        }
        if (mac == null && token == null) return Decoded.Bad("empty copy")
        return Decoded.Ok(mac, token, pairing)
    }

    private fun write(state: GadgetState, copy: Decoded.Ok) {
        if (copy.mac != null) state.saveJson(GadgetState.IDENTITY_FILE, buildJsonObject { put("mac", copy.mac) })
        if (copy.token != null) state.saveSdkToken(copy.token)
        if (copy.pairing != null) state.saveJson(GadgetState.PAIRING_FILE, copy.pairing)
    }
}
