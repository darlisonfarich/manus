package com.wangzan101.mika.gadget

import com.darlisonfarich.gadgetlink.commands.CommandResult
import com.darlisonfarich.gadgetlink.commands.CommandSpec
import com.darlisonfarich.gadgetlink.commands.ErrorCode
import com.darlisonfarich.gadgetlink.commands.ParamSpec
import com.darlisonfarich.gadgetlink.commands.PhoneCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Build 69: the Muse hands whole tasks to Mika over the Gadget Link, as it did with mika_run_task over the old bridge.
 *
 * Until build 68 the link announced only direct-screen commands (see [GadgetPhoneActions]): with the bridge gone, the
 * Muse never reached Mika's own agent, the one that brings the owner's memories, profile, approved ways of doing things
 * and app know-how into its prompt. These seven commands go to the very same [McpTaskTools][com.wangzan101.mika.core.mcp.McpTaskTools]
 * the bridge served (same RemoteTaskService, same task origin, same approvals: payments, confirmations and steps handed
 * to the owner are never approved remotely), in a task namespace of the link's own.
 *
 * The local gate is the link's ([GadgetLinkCommands.gate]): phone control on to use them, and the link's write switch
 * for those that start or change a task.
 */
internal object GadgetTaskCommands {
    /** Announced name -> the bridge tool it runs. */
    val TOOLS: Map<String, String> = linkedMapOf(
        "phone.run_task" to "mika_run_task",
        "phone.task_status" to "mika_task_status",
        "phone.wait_task" to "mika_wait_task",
        "phone.answer_task" to "mika_answer",
        "phone.steer_task" to "mika_steer_task",
        "phone.cancel_task" to "mika_cancel_task",
        "phone.list_tasks" to "mika_list_tasks",
    )

    /** Quick reads: never wait behind screen work. wait_task blocks up to 50 s, so it takes an ordinary slot. */
    private val immediate = setOf("phone.task_status", "phone.list_tasks")

    private val runDescription = "Hand Mika, the agent that lives on this phone, a whole task in plain words. Mika knows " +
        "the owner: it brings what the owner told it to remember (preferences, people, ways of doing things the owner " +
        "approved) and its know-how of the phone's apps into the task, works in its own window and records the task " +
        "in a conversation the owner can see in the app. Prefer it to step-by-step taps for anything that depends on the " +
        "owner's preferences or history, or that takes many steps. Returns a task_id right away; follow it with " +
        "phone.wait_task, and pass the returned conversation to the next phone.run_task on the same subject so Mika " +
        "keeps its context. Payments, confirmations and steps handed to the owner are never approved over the link: " +
        "the owner does them on the phone."

    /** The bridge's tool names in what the Muse reads, as the link names them. */
    internal fun linkWords(text: String): String =
        TOOLS.entries.fold(text) { acc, (link, bridge) -> acc.replace(bridge, link) }.replace("over MCP", "over the link")

    fun specs(
        note: (String) -> Unit = {},
        call: suspend (String, JsonObject) -> JsonObject,
    ): List<CommandSpec> =
        PhoneCatalog.stubs().filter { it.name in TOOLS }.map { stub ->
            val description = if (stub.name == "phone.run_task") runDescription
                else linkWords(stub.description.removePrefix(CommandSpec.STUB_PREFIX))
            CommandSpec(
                stub.name, description, linkParams(stub.required), linkParams(stub.optional),
                stub.timeoutMs, stub.writes, implemented = true,
                immediate = stub.name in immediate,
            ) { args ->
                try {
                    CommandResult.Ok(payload(runBlocking { call(TOOLS.getValue(stub.name), args) }))
                } catch (t: Throwable) {
                    if (t is InterruptedException || t is CancellationException) throw t
                    val detail = refusal(t.message)
                    runCatching { note("task: ${stub.name} executor_error detail=$detail") }
                    CommandResult.Err(ErrorCode.EXECUTOR_ERROR, detail)
                }
            }
        }

    private fun linkParams(params: Map<String, ParamSpec>): Map<String, ParamSpec> =
        params.mapValues { (_, p) -> ParamSpec(p.type, linkWords(p.description)) }

    /** The bridge's answer, with its notes in the link's words. The task's own fields (goal, answer, question) stay as they are. */
    internal fun payload(raw: JsonObject): JsonObject = JsonObject(raw.mapValues { (k, v) -> noteInLinkWords(k, v) })

    private fun noteInLinkWords(key: String, value: JsonElement): JsonElement =
        if (key == "note" && value is JsonPrimitive && value.isString) JsonPrimitive(linkWords(value.content)) else value

    /**
     * The bridge's refusal in the fixed vocabulary of a wire detail (never the task's words). The messages are the ones
     * McpTaskTools and RemoteTaskService write; anything else is `task_refused`, with the message in no log.
     */
    internal fun refusal(message: String?): String {
        val m = message.orEmpty()
        return when {
            m.startsWith("No MCP task with id") || m.startsWith("No remote task") -> "no_such_task"
            m.startsWith("conversation must be") -> "bad_conversation"
            m.startsWith("This step needs the user on the phone") -> "needs_owner_on_phone"
            m.startsWith("The question is no longer open") -> "question_closed"
            m.startsWith("Mika could not start the task") -> "task_not_started"
            m.contains(" must be ") || m.contains(" is required") || m.contains("too long") || m.startsWith("Invalid ") -> "invalid_arguments"
            else -> "task_refused"
        }
    }
}
