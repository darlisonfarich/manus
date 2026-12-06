package com.wangzan101.mika.gadget

import com.darlisonfarich.gadgetlink.commands.CommandCatalog
import com.darlisonfarich.gadgetlink.commands.CommandResult
import com.darlisonfarich.gadgetlink.commands.ErrorCode
import com.wangzan101.mika.core.mcp.McpTaskTools
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class GadgetTaskCommandsTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun catalog(call: suspend (String, JsonObject) -> JsonObject): CommandCatalog {
        val actions = GadgetPhoneActions.specs({ "active" }) { _, _ -> json("""{"ok":true}""") }
        return CommandCatalog.museManus(emptyList(), controlCommands = actions + GadgetTaskCommands.specs(call = call))
    }

    @Test fun theSevenTaskCommandsAreAnnouncedNextToTheScreenOnes() {
        val c = catalog { _, _ -> json("{}") }
        for (name in GadgetTaskCommands.TOOLS.keys) assertNotNull(name, c.find(name))
        assertNotNull(c.find("phone.tap"))
        // Starting or changing a task needs the link's write switch; reading one does not.
        assertTrue(c.find("phone.run_task")!!.writes)
        assertTrue(c.find("phone.answer_task")!!.writes)
        assertTrue(c.find("phone.steer_task")!!.writes)
        assertTrue(c.find("phone.cancel_task")!!.writes)
        assertFalse(c.find("phone.task_status")!!.writes)
        assertFalse(c.find("phone.wait_task")!!.writes)
        assertFalse(c.find("phone.list_tasks")!!.writes)
        // wait_task blocks: it never takes the slot kept for quick commands.
        assertFalse(c.find("phone.wait_task")!!.immediate)
        assertTrue(c.find("phone.task_status")!!.immediate)
        // Approval issuing and credentials stay local.
        assertNull(c.find("phone.approval_issue"))
        assertTrue(CommandCatalog.registerBytes(c, "device", "POCO", "test") < 256 * 1024)
    }

    @Test fun whatTheMuseReadsNamesTheLinkCommandsNotTheBridgeTools() {
        val c = catalog { _, _ -> json("{}") }
        for (name in GadgetTaskCommands.TOOLS.keys) {
            val spec = c.find(name)!!
            val text = spec.description + (spec.required + spec.optional).values.joinToString(" ") { it.description }
            assertFalse("$name: $text", text.contains("mika_"))
            assertFalse(name, text.contains("STUB"))
        }
        val run = c.find("phone.run_task")!!
        assertTrue(run.description.contains("phone.wait_task"))
        assertTrue(run.description.contains("conversation"))
        assertEquals(setOf("goal"), run.required.keys)
        assertEquals(setOf("request_id", "conversation"), run.optional.keys)
    }

    @Test fun eachCommandRunsItsBridgeToolWithTheSameArguments() {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val c = catalog { name, args -> calls += name to args; json("""{"task_id":"t1","status":"running","conversation":"mcp-x"}""") }
        val args = json("""{"goal":"manda bom dia pra minha mãe no WhatsApp","conversation":"mcp-1"}""")
        val ok = c.find("phone.run_task")!!.handler.run(args) as CommandResult.Ok
        assertEquals("t1", ok.payload.jsonObject["task_id"]!!.jsonPrimitive.content)
        c.find("phone.wait_task")!!.handler.run(json("""{"task_id":"t1","timeout_s":5}"""))
        c.find("phone.answer_task")!!.handler.run(json("""{"task_id":"t1","text":"sim"}"""))
        assertEquals(listOf("mika_run_task", "mika_wait_task", "mika_answer"), calls.map { it.first })
        assertEquals(args, calls[0].second)
    }

    @Test fun theBridgeNotesSpeakInLinkWordsAndTheTaskFieldsStayAsTheyAre() {
        val c = catalog { _, _ ->
            json("""{"task_id":"t1","status":"waiting_for_answer","question":"use mika_answer?","note":"Mika is asking a question. Reply with mika_answer; the user can also answer on the phone."}""")
        }
        val p = (c.find("phone.task_status")!!.handler.run(json("""{"task_id":"t1"}""")) as CommandResult.Ok).payload.jsonObject
        assertEquals("Mika is asking a question. Reply with phone.answer_task; the user can also answer on the phone.", p["note"]!!.jsonPrimitive.content)
        assertEquals("use mika_answer?", p["question"]!!.jsonPrimitive.content)
    }

    @Test fun refusalsLeaveAsFixedWordsNeverTheTaskText() {
        val c = catalog { _, _ -> throw McpTaskTools.ToolError("No MCP task with id secret-goal-text") }
        val err = c.find("phone.cancel_task")!!.handler.run(json("""{"task_id":"x"}""")) as CommandResult.Err
        assertEquals(ErrorCode.EXECUTOR_ERROR, err.code)
        assertEquals("no_such_task", err.detail)
        assertEquals("bad_conversation", GadgetTaskCommands.refusal("conversation must be one returned by an earlier MCP task (looks like mcp-<uuid>)"))
        assertEquals("needs_owner_on_phone", GadgetTaskCommands.refusal("This step needs the user on the phone and cannot be answered over MCP."))
        assertEquals("question_closed", GadgetTaskCommands.refusal("The question is no longer open; check mika_task_status."))
        assertEquals("task_not_started", GadgetTaskCommands.refusal("Mika could not start the task on the phone. Check its status before trying again."))
        assertEquals("invalid_arguments", GadgetTaskCommands.refusal("timeout_s must be between 1 and 50"))
        assertEquals("invalid_arguments", GadgetTaskCommands.refusal("goal is too long (at most 4000 characters)"))
        assertEquals("task_refused", GadgetTaskCommands.refusal("anything else the owner wrote"))
        assertEquals("task_refused", GadgetTaskCommands.refusal(null))
    }
}
