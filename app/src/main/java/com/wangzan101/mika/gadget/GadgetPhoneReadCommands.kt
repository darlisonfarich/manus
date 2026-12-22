package com.wangzan101.mika.gadget

import com.darlisonfarich.gadgetlink.commands.CommandException
import com.darlisonfarich.gadgetlink.commands.CommandResult
import com.darlisonfarich.gadgetlink.commands.CommandSpec
import com.darlisonfarich.gadgetlink.commands.ErrorCode
import com.darlisonfarich.gadgetlink.commands.PhoneCatalog
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import com.darlisonfarich.gadgetlink.commands.ParamSpec
import com.darlisonfarich.gadgetlink.commands.ParamType
import com.wangzan101.mika.mcp.shrinkJpeg
import java.util.Base64
import kotlinx.serialization.json.jsonPrimitive

internal object GadgetPhoneReadCommands {
    /** Only plain fixed codes reach the log line, never screen content. */
    private val SAFE_DETAIL = Regex("[a-z0-9_]{1,40}")

    /**
     * The link log line for a refused read, the same shape as the actions' (`phone: <command> <code> detail=<code>`).
     * The dispatcher's own `link: invoke` line keeps only the outcome by design; without this, a read refused as
     * `local_gate_denied` left no trace of why.
     */
    internal fun failureLine(name: String, e: CommandException): String =
        "phone: $name ${e.code.wire}" + (e.detail?.takeIf { SAFE_DETAIL.matches(it) }?.let { " detail=$it" } ?: "")

    fun specs(
        replayScope: () -> String?,
        note: (String) -> Unit = {},
        /** Build 60: the same reads on the phone's own screen, for a call with screen=main; null = not offered. */
        readMain: (suspend (screenshot: Boolean, full: Boolean) -> JsonObject)? = null,
        read: suspend (screenshot: Boolean, full: Boolean) -> JsonObject,
    ): List<CommandSpec> {
        fun reader(params: JsonObject): suspend (Boolean, Boolean) -> JsonObject =
            if ((params["screen"] as? JsonPrimitive)?.contentOrNull == "main") readMain ?: throw CommandException(ErrorCode.UNAVAILABLE, "screen_main_unavailable")
            else read
        val screen = mapOf("screen" to GadgetPhoneActions.screenParam)
        fun noted(name: String, block: () -> JsonObject): JsonObject = try {
            block()
        } catch (e: CommandException) {
            runCatching { note(failureLine(name, e)) }
            throw e
        }
        return listOf(
            CommandSpec(
                name = "phone.get_tree",
                description = "Passively read sanitized accessibility elements on the existing phone session's virtual display. " +
                    "`opened` reports an app the last step made appear elsewhere (pulledBack: it is in your window now; " +
                    "needsUser: a screen only the owner handles). local_gate_denied app_needs_user: the app is showing a " +
                    "login/password/verification only the owner can handle; ask the owner whether to open it on their " +
                    "screen (phone.open_app target main) instead of reading again.",
                optional = mapOf("detail" to PhoneCatalog.TREE_DETAIL) + screen,
                timeoutMs = 30_000,
                writes = false,
                implemented = true,
                replayScope = replayScope,
            ) { params ->
                val full = when (params["detail"]?.jsonPrimitive?.content ?: "elements") {
                    "elements" -> false
                    "full" -> true
                    else -> throw CommandException(ErrorCode.EXECUTOR_ERROR, "detail must be elements or full")
                }
                CommandResult.Ok(noted("phone.get_tree") { runBlocking { reader(params)(false, full) } })
            },
            CommandSpec(
                name = "phone.get_screenshot",
                description = "Capture a privacy-checked frame of the existing phone session's virtual display.",
                optional = screen,
                timeoutMs = 30_000,
                writes = false,
                implemented = true,
                replayScope = replayScope,
            ) { params ->
                CommandResult.Ok(noted("phone.get_screenshot") { runBlocking { reader(params)(true, false) } })
            },
        )
    }

    /**
     * Build 88 (5) phone.print_app: abre o app na virtual + espera + print num turno só.
     * Limite documentado: CommandResult.Ok carrega JsonElement — binário puro quebraria o
     * protocolo Gadget Link (JSON); então JPEG menor (default <=90 KiB) em base64, mesmas
     * portas do open_app/get_screenshot (gate de escrita + leitura protegida).
     */
    fun printAppSpec(
        replayScope: () -> String?,
        note: (String) -> Unit = {},
        open: suspend (JsonObject) -> JsonObject,
        read: suspend () -> JsonObject,
    ): CommandSpec = CommandSpec(
        name = "phone.print_app",
        description = "Open an app in the agent's virtual display, wait briefly, and return a small JPEG screenshot " +
            "(base64, <=max_bytes, default 90 KiB) in ONE call. Same gates as phone.open_app + phone.get_screenshot.",
        required = mapOf(
            "package" to ParamSpec(ParamType.STRING, "Exact Android application package name"),
            "request_id" to ParamSpec(ParamType.STRING, "Unique UUID idempotency key for the open. Never reuse for a different operation."),
        ),
        optional = mapOf(
            "wait_ms" to ParamSpec(ParamType.INTEGER, "Settle wait after open [0-5000], default 0 (awaitOpened already confirms first frame)"),
            "max_bytes" to ParamSpec(ParamType.INTEGER, "JPEG cap [20000-170000], default 90000"),
            "user" to ParamSpec(ParamType.INTEGER, "App copy user from phone.list_apps"),
        ),
        timeoutMs = 45_000, writes = true, implemented = true, replayScope = replayScope,
    ) { params ->
        val waitMs = (params["wait_ms"] as? JsonPrimitive)?.longOrNull?.coerceIn(0, 5_000) ?: 0L
        val maxBytes = (params["max_bytes"] as? JsonPrimitive)?.intOrNull?.coerceIn(20_000, 170_000) ?: 90_000
        val openArgs = JsonObject(params.filterKeys { it in setOf("package", "request_id", "user") } +
            ("target" to JsonPrimitive("virtual")))
        val opened = runBlocking { open(openArgs) }
        if (opened["ok"] != JsonPrimitive(true))
            throw CommandException(ErrorCode.UNAVAILABLE,
                (opened["error"] as? JsonPrimitive)?.contentOrNull?.takeIf { SAFE_DETAIL.matches(it) } ?: "open_failed")
        if (waitMs > 0) Thread.sleep(waitMs)
        val shot = try { runBlocking { read() } } catch (e: CommandException) {
            runCatching { note(failureLine("phone.print_app", e)) }; throw e
        }
        val data = (shot["data"] as? JsonPrimitive)?.contentOrNull
            ?: throw CommandException(ErrorCode.EXECUTOR_ERROR, "screenshot_missing")
        val jpeg = shrinkJpeg(runCatching { Base64.getDecoder().decode(data) }.getOrNull()
            ?: throw CommandException(ErrorCode.EXECUTOR_ERROR, "screenshot_decode_failed"), maxBytes)
            ?: throw CommandException(ErrorCode.EXECUTOR_ERROR, "screenshot_encode_failed")
        CommandResult.Ok(JsonObject(mapOf(
            "ok" to JsonPrimitive(true), "package" to (params["package"] ?: JsonPrimitive("")),
            "mimeType" to JsonPrimitive("image/jpeg"),
            "data" to JsonPrimitive(Base64.getEncoder().encodeToString(jpeg)),
            "sizeBytes" to JsonPrimitive(jpeg.size), "waitMs" to JsonPrimitive(waitMs),
        )))
    }
}
