package com.wangzan101.mika.gadget

import com.darlisonfarich.gadgetlink.commands.CommandException
import com.darlisonfarich.gadgetlink.commands.CommandResult
import com.darlisonfarich.gadgetlink.commands.CommandSpec
import com.darlisonfarich.gadgetlink.commands.ParamSpec
import com.darlisonfarich.gadgetlink.commands.ParamType
import com.darlisonfarich.gadgetlink.commands.PhoneCatalog
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Leituras phone.* do Gadget Link (adaptador fino): status, árvore e print, sempre
 * pelo [GadgetPhoneHost] — que reconfere o portão local a cada chamada. As specs
 * reusam os metadados do [PhoneCatalog] do módulo gadgetlink (descrição, parâmetros,
 * prazo, writes) quando o comando existe lá; só o handler é novo e implementado.
 */
internal object GadgetPhoneReadCommands {

    /** Parâmetro de tela compartilhado: virtual (padrão, janela do agente) ou main (tela do dono). */
    val screenParam = ParamSpec(ParamType.STRING, "virtual (default, the agent window) or main (the owner's screen)")

    fun specs(host: GadgetPhoneHost, note: (String) -> Unit = {}): List<CommandSpec> = listOf(
        specFromStub("phone.status", immediate = true) {
            CommandResult.Ok(host.status())
        },
        specFromStub("phone.get_state", immediate = true) {
            CommandResult.Ok(host.status())
        },
        specFromStub("phone.device_state", immediate = true) {
            CommandResult.Ok(host.deviceState())
        },
        specFromStub(
            "phone.get_tree",
            optional = mapOf("detail" to PhoneCatalog.TREE_DETAIL, "screen" to screenParam, "target" to screenParam),
        ) { params ->
            val full = when (str(params, "detail") ?: "elements") {
                "elements" -> false
                "full" -> true
                else -> throw CommandException(
                    com.darlisonfarich.gadgetlink.commands.ErrorCode.EXECUTOR_ERROR,
                    "detail must be elements or full",
                )
            }
            CommandResult.Ok(noted("phone.get_tree", note) {
                val screen = com.darlisonfarich.gadgetlink.commands.PhoneGroupA.screenOf(params)
                    ?: throw CommandException(
                        com.darlisonfarich.gadgetlink.commands.ErrorCode.EXECUTOR_ERROR,
                        "screen must be virtual or main",
                    )
                runBlocking { host.tree(screen, full) }
            })
        },
        specFromStub(
            "phone.get_screenshot",
            optional = mapOf("screen" to screenParam, "target" to screenParam),
        ) { params ->
            CommandResult.Ok(noted("phone.get_screenshot", note) {
                val screen = com.darlisonfarich.gadgetlink.commands.PhoneGroupA.screenOf(params)
                    ?: throw CommandException(
                        com.darlisonfarich.gadgetlink.commands.ErrorCode.EXECUTOR_ERROR,
                        "screen must be virtual or main",
                    )
                runBlocking { host.screenshot(screen) }
            })
        },
    )

    /**
     * Spec implementada a partir do stub homônimo do [PhoneCatalog]: mesmo contrato
     * anunciado (descrição sem o prefixo de stub, parâmetros, prazo, writes), handler real.
     * [optional]/[required] substituem os do stub quando o adaptador fino difere.
     */
    fun specFromStub(
        name: String,
        required: Map<String, ParamSpec>? = null,
        optional: Map<String, ParamSpec>? = null,
        immediate: Boolean = false,
        writes: Boolean? = null,
        handler: (JsonObject) -> CommandResult,
    ): CommandSpec {
        val stub = PhoneCatalog.stubs().firstOrNull { it.name == name }
            ?: error("no PhoneCatalog stub for $name")
        return CommandSpec(
            name = name,
            description = stub.description.removePrefix(CommandSpec.STUB_PREFIX),
            required = required ?: stub.required,
            optional = run {
                val base = optional ?: stub.optional
                val token = stub.optional["approval_token"]
                if (token != null && "approval_token" !in base) base + ("approval_token" to token) else base
            },
            timeoutMs = stub.timeoutMs,
            writes = writes ?: stub.writes,
            implemented = true,
            immediate = immediate,
            handler = handler,
        )
    }

    /** Linha de log de recusa só com código fixo — nunca conteúdo de tela. */
    private fun noted(name: String, note: (String) -> Unit, block: () -> JsonObject): JsonObject = try {
        block()
    } catch (e: CommandException) {
        runCatching {
            note("phone: $name ${e.code.wire}" +
                (e.detail?.takeIf { SAFE_DETAIL.matches(it) }?.let { " detail=$it" } ?: ""))
        }
        throw e
    }

    private val SAFE_DETAIL = Regex("[a-z0-9_]{1,40}")

    fun str(params: JsonObject, key: String): String? =
        (params[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    fun int(params: JsonObject, key: String): Int? =
        (params[key] as? JsonPrimitive)?.takeIf { !it.isString }
            ?.let { runCatching { it.content.toInt() }.getOrNull() }

    fun bool(params: JsonObject, key: String): Boolean? =
        (params[key] as? JsonPrimitive)?.takeIf { !it.isString }
            ?.let { runCatching { it.content.toBooleanStrict() }.getOrNull() }

    /** Spec manual p/ comando sem stub no PhoneCatalog (close_app/print_app do grupo A). */
    fun specManual(
        name: String,
        description: String,
        required: Map<String, ParamSpec> = emptyMap(),
        optional: Map<String, ParamSpec> = emptyMap(),
        timeoutMs: Long = 30_000L,
        writes: Boolean = true,
        handler: (JsonObject) -> CommandResult,
    ): CommandSpec = CommandSpec(
        name = name, description = description, required = required, optional = optional,
        timeoutMs = timeoutMs, writes = writes, implemented = true, handler = handler,
    )
}
