package com.darlisonfarich.gadgetlink.commands

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneTaskCommandsTest {
    private class Fake(var modelConfigured: Boolean = true) : TaskEngine {
        val calls = mutableListOf<String>()
        var waitingOnPhone = false
        private fun ok(vararg kv: Pair<String, Any>) = buildJsonObject {
            kv.forEach { (k, v) -> when (v) { is String -> put(k, v); is Boolean -> put(k, v); is Int -> put(k, v) } }
        }
        override fun runTask(goal: String, requestId: String?, conversation: String?): JsonObject {
            calls += "run:$goal:$requestId:$conversation"
            if (!modelConfigured) throw TaskEngineException(ErrorCode.UNAVAILABLE, "model_not_configured")
            return ok("task_id" to (requestId ?: "t1"), "status" to "starting")
        }
        override fun listTasks(limit: Int): JsonObject { calls += "list:$limit"; return ok("count" to limit) }
        override fun taskStatus(taskId: String): JsonObject {
            calls += "status:$taskId"
            if (taskId == "nope") throw TaskEngineException(ErrorCode.EXECUTOR_ERROR, "not_found")
            return ok("task_id" to taskId, "status" to if (waitingOnPhone) "waiting_on_phone" else "running",
                "answerable" to false)
        }
        override fun waitTask(taskId: String, timeoutS: Int): JsonObject {
            calls += "wait:$taskId:$timeoutS"; return ok("task_id" to taskId, "status" to "done", "changed" to true)
        }
        override fun steerTask(taskId: String, text: String): JsonObject {
            calls += "steer:$taskId:$text"
            if (waitingOnPhone) throw TaskEngineException(ErrorCode.EXECUTOR_ERROR, "needs_phone")
            return ok("task_id" to taskId, "message_id" to "m1", "accepted" to true)
        }
        override fun answerTask(taskId: String, text: String): JsonObject {
            calls += "answer:$taskId:$text"
            if (waitingOnPhone) throw TaskEngineException(ErrorCode.EXECUTOR_ERROR, "needs_phone")
            return ok("task_id" to taskId, "accepted" to true)
        }
        override fun cancelTask(taskId: String): JsonObject {
            calls += "cancel:$taskId"; return ok("task_id" to taskId, "accepted" to true)
        }
    }

    private fun specs(fake: Fake) = PhoneTaskCommands.specs(fake).associateBy { it.name }
    private fun params(vararg kv: Pair<String, Any>) = JsonObject(kv.associate { (k, v) ->
        k to when (v) { is String -> JsonPrimitive(v); is Int -> JsonPrimitive(v); else -> JsonPrimitive(v.toString()) }
    })
    private fun okPayload(r: CommandResult): JsonObject {
        assertTrue(r is CommandResult.Ok); return (r as CommandResult.Ok).payload as JsonObject
    }
    private fun err(r: CommandResult): CommandResult.Err {
        assertTrue(r is CommandResult.Err); return r as CommandResult.Err
    }

    @Test fun allSevenImplementedWithStubContract() {
        val s = specs(Fake())
        assertEquals(PhoneTaskCommands.NAMES.toSet(), s.keys)
        assertTrue(s.values.all { it.implemented })
        assertTrue(s.getValue("phone.run_task").writes)
        assertTrue(!s.getValue("phone.list_tasks").writes)
        assertEquals(55_000L, s.getValue("phone.wait_task").timeoutMs)
    }

    @Test fun eachCommandReachesEngine() {
        val fake = Fake(); val s = specs(fake)
        assertEquals("t1", (okPayload(s.getValue("phone.run_task").handler.run(params("goal" to "abrir app")))["task_id"] as JsonPrimitive).content)
        okPayload(s.getValue("phone.list_tasks").handler.run(params()))
        okPayload(s.getValue("phone.task_status").handler.run(params("task_id" to "t1")))
        okPayload(s.getValue("phone.wait_task").handler.run(params("task_id" to "t1", "timeout_s" to 5)))
        okPayload(s.getValue("phone.steer_task").handler.run(params("task_id" to "t1", "text" to "usa o virtual")))
        okPayload(s.getValue("phone.answer_task").handler.run(params("task_id" to "t1", "text" to "sim")))
        okPayload(s.getValue("phone.cancel_task").handler.run(params("task_id" to "t1")))
        assertEquals(listOf("run:abrir app:null:null", "list:10", "status:t1", "wait:t1:5",
            "steer:t1:usa o virtual", "answer:t1:sim", "cancel:t1"), fake.calls)
    }

    @Test fun noModelIsHonestErrorNeverFakeTask() {
        val s = specs(Fake(modelConfigured = false))
        val e = err(s.getValue("phone.run_task").handler.run(params("goal" to "x")))
        assertEquals(ErrorCode.UNAVAILABLE, e.code); assertEquals("model_not_configured", e.detail)
    }

    @Test fun paymentConfirmationNeverApprovedOverLink() {
        val fake = Fake().apply { waitingOnPhone = true }; val s = specs(fake)
        val st = okPayload(s.getValue("phone.task_status").handler.run(params("task_id" to "t1")))
        assertEquals("waiting_on_phone", (st["status"] as JsonPrimitive).content)
        assertEquals("needs_phone", err(s.getValue("phone.answer_task").handler.run(
            params("task_id" to "t1", "text" to "aprovo o pagamento"))).detail)
        assertEquals("needs_phone", err(s.getValue("phone.steer_task").handler.run(
            params("task_id" to "t1", "text" to "confirma"))).detail)
    }

    @Test fun validationAndNotFound() {
        val fake = Fake(); val s = specs(fake)
        assertEquals("invalid_argument:goal", err(s.getValue("phone.run_task").handler.run(params("goal" to "  "))).detail)
        assertEquals("invalid_argument:limit", err(s.getValue("phone.list_tasks").handler.run(params("limit" to 99))).detail)
        assertEquals("invalid_argument:timeout_s", err(s.getValue("phone.wait_task").handler.run(
            params("task_id" to "t1", "timeout_s" to 0))).detail)
        assertEquals("invalid_argument:text", err(s.getValue("phone.steer_task").handler.run(
            params("task_id" to "t1", "text" to "x".repeat(4001)))).detail)
        assertEquals("not_found", err(s.getValue("phone.task_status").handler.run(params("task_id" to "nope"))).detail)
        assertEquals(listOf("status:nope"), fake.calls) // inválidos nem chegam ao motor
    }
}
