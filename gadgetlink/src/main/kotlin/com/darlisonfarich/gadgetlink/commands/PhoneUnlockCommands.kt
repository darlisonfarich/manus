package com.darlisonfarich.gadgetlink.commands

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * phone.wake / phone.unlock (decisão Darlison 2026-12-22): como antes, só a
 * permissão/credencial configuradas LOCALMENTE no aparelho (motor antigo
 * DeviceAccess + DeviceAccessSettings, no app). Senha/PIN nunca passa pelo fio:
 * as specs têm ZERO parâmetros, o resultado/log só carregam status nomeado de
 * uma lista fechada e nenhum diagnóstico do motor é repassado. Falha de
 * credencial deixa a trava persistente do motor (attempt_blocked) até
 * reconfigurar no aparelho — aqui ela só é nomeada, nunca contornada.
 * wake só acorda a tela: não desbloqueia nem abre app (motor: port.wake()).
 */
data class UnlockOutcome(
    val status: String,
    val awake: Boolean? = null,
    val locked: Boolean? = null,
    val credentialConfigured: Boolean = false,
    val attemptBlocked: Boolean = false,
)

interface UnlockEngine {
    fun wake(): UnlockOutcome
    fun unlock(): UnlockOutcome
}

object PhoneUnlockCommands {
    val NAMES = listOf("phone.wake", "phone.unlock")

    // Status do motor antigo aceitos; qualquer outro vira erro genérico sem eco.
    private val GATE = setOf("disabled", "attempt_blocked", "credential_required",
        "credential_unavailable", "credential_kind_mismatch", "first_unlock_required")
    private val UNAVAILABLE = setOf("device_unavailable", "helper_unavailable", "unsupported_keyguard")
    private val FAILED = setOf("wake_failed", "unlock_failed", "dismiss_failed", "input_failed", "key_inject_denied")

    fun specs(engine: UnlockEngine, note: (String) -> Unit = {}): List<CommandSpec> = NAMES.map { name ->
        val stub = PhoneCatalog.stubs().first { it.name == name }
        check(stub.required.isEmpty() && stub.optional.isEmpty()) { "$name must take no parameters" }
        CommandSpec(
            name = name,
            description = stub.description.removePrefix(CommandSpec.STUB_PREFIX),
            required = emptyMap(), optional = emptyMap(),
            timeoutMs = stub.timeoutMs, writes = true, implemented = true,
            handler = { params -> dispatch(engine, name, params, note) },
        )
    }

    private fun dispatch(engine: UnlockEngine, name: String, params: JsonObject,
                         note: (String) -> Unit): CommandResult {
        // Defesa em profundidade: mesmo se o despachante um dia repassar params
        // não declarados, nada além de {} executa — e o valor nunca é logado/ecoado.
        if (params.isNotEmpty()) {
            note("phone: $name local_gate_denied detail=unexpected_parameters")
            return CommandResult.Err(ErrorCode.LOCAL_GATE_DENIED, "unexpected_parameters")
        }
        val outcome = try {
            if (name == "phone.wake") engine.wake() else engine.unlock()
        } catch (e: Exception) {
            note("phone: $name executor_error detail=unlock_engine_failed")
            return CommandResult.Err(ErrorCode.EXECUTOR_ERROR, "unlock_engine_failed")
        }
        val okStatus = if (name == "phone.wake") "awake" else "unlocked"
        return when {
            outcome.status == okStatus -> {
                note("phone: $name ok status=${outcome.status}")
                CommandResult.Ok(buildJsonObject {
                    put("status", outcome.status)
                    outcome.awake?.let { put("awake", it) }
                    outcome.locked?.let { put("locked", it) }
                    put("credential_configured", outcome.credentialConfigured)
                    put("attempt_blocked", outcome.attemptBlocked)
                })
            }
            outcome.status in GATE -> err(note, name, ErrorCode.LOCAL_GATE_DENIED, outcome.status)
            outcome.status in UNAVAILABLE -> err(note, name, ErrorCode.UNAVAILABLE, outcome.status)
            outcome.status in FAILED -> err(note, name, ErrorCode.EXECUTOR_ERROR, outcome.status)
            else -> err(note, name, ErrorCode.EXECUTOR_ERROR,
                if (name == "phone.wake") "wake_failed" else "unlock_failed")
        }
    }

    private fun err(note: (String) -> Unit, name: String, code: ErrorCode, detail: String): CommandResult {
        note("phone: $name ${code.wire} detail=$detail")
        return CommandResult.Err(code, detail)
    }
}
