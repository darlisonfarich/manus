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
}
