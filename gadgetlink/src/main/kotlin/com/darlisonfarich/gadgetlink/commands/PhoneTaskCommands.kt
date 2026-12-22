package com.darlisonfarich.gadgetlink.commands

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Grupo C: tarefas do motor Mika pelo Gadget Link (phone.run_task e família).
 * O motor real vive no app (RemoteTaskService/RemoteTaskHub, o mesmo do MCP);
 * aqui só o contrato testável. Erro do motor nunca vira sucesso fingido:
 * [TaskEngineException.detail] é um código fixo curto (ex.: model_not_configured,
 * needs_phone, not_found) — sem texto da tarefa, sem credencial.
 * Pagamento/confirmação: o motor mantém esses passos waiting_on_phone e recusa
 * answer/steer neles (needs_phone); nada aqui aprova nada.
 */
interface TaskEngine {
    fun runTask(goal: String, requestId: String?, conversation: String?): JsonObject
    fun listTasks(limit: Int): JsonObject
    fun taskStatus(taskId: String): JsonObject
    fun waitTask(taskId: String, timeoutS: Int): JsonObject
    fun steerTask(taskId: String, text: String): JsonObject
    fun answerTask(taskId: String, text: String): JsonObject
    fun cancelTask(taskId: String): JsonObject
}

class TaskEngineException(val error: ErrorCode, val detail: String) : RuntimeException(detail)

object PhoneTaskCommands {
    val NAMES = listOf(
        "phone.run_task", "phone.list_tasks", "phone.task_status", "phone.wait_task",
        "phone.steer_task", "phone.answer_task", "phone.cancel_task",
    )

    fun specs(engine: TaskEngine): List<CommandSpec> = NAMES.map { name ->
        val stub = PhoneCatalog.stubs().first { it.name == name }
        CommandSpec(
            name = name,
            description = stub.description.removePrefix(CommandSpec.STUB_PREFIX),
            required = stub.required,
            optional = stub.optional.filterKeys { it != "approval_token" },
            timeoutMs = stub.timeoutMs,
            writes = stub.writes,
            implemented = true,
            handler = { params -> dispatch(engine, name, params) },
        )
    }

    private fun dispatch(engine: TaskEngine, name: String, p: JsonObject): CommandResult = try {
        CommandResult.Ok(when (name) {
            "phone.run_task" -> engine.runTask(
                requiredText(p, "goal", 4_000), str(p, "request_id"), str(p, "conversation"))
            "phone.list_tasks" -> engine.listTasks(intIn(p, "limit", 10, 1..50))
            "phone.task_status" -> engine.taskStatus(requiredText(p, "task_id", 256))
            "phone.wait_task" -> engine.waitTask(
                requiredText(p, "task_id", 256), intIn(p, "timeout_s", 20, 1..50))
            "phone.steer_task" -> engine.steerTask(
                requiredText(p, "task_id", 256), requiredText(p, "text", 4_000))
            "phone.answer_task" -> engine.answerTask(
                requiredText(p, "task_id", 256), requiredText(p, "text", 2_000))
            "phone.cancel_task" -> engine.cancelTask(requiredText(p, "task_id", 256))
            else -> throw TaskEngineException(ErrorCode.NOT_IMPLEMENTED, "unknown_task_command")
        })
    } catch (e: TaskEngineException) {
        CommandResult.Err(e.error, e.detail)
    }

    private fun str(p: JsonObject, key: String): String? =
        (p[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private fun requiredText(p: JsonObject, key: String, max: Int): String {
        val v = str(p, key) ?: throw TaskEngineException(ErrorCode.EXECUTOR_ERROR, "invalid_argument:$key")
        if (v.length > max) throw TaskEngineException(ErrorCode.EXECUTOR_ERROR, "invalid_argument:$key")
        return v
    }

    private fun intIn(p: JsonObject, key: String, default: Int, range: IntRange): Int {
        val raw = p[key] ?: return default
        val v = (raw as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
            ?: throw TaskEngineException(ErrorCode.EXECUTOR_ERROR, "invalid_argument:$key")
        if (v !in range.first.toLong()..range.last.toLong())
            throw TaskEngineException(ErrorCode.EXECUTOR_ERROR, "invalid_argument:$key")
        return v.toInt()
    }
}
