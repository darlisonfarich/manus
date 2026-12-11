package com.wangzan101.mika.cap.phone.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Diagnóstico do VirtualDisplay Lease (WhatsApp único, uso alternado): o núcleo puro e o roteiro
 * A→B→C→D contra um ajudante falso. Nada aqui prova o HyperOS — prova que o diagnóstico mede,
 * aborta com o dono usando, nunca envia mensagem e sempre devolve a task.
 */
class LeaseDiagTest {

    @Test fun percentileNearestRank() {
        val v = (1..20).map { it.toDouble() }
        assertEquals(10.0, LeaseDiag.percentile(v, 50.0)!!, 0.0)
        assertEquals(19.0, LeaseDiag.percentile(v, 95.0)!!, 0.0)
        assertEquals(7.0, LeaseDiag.percentile(listOf(7.0), 95.0)!!, 0.0)
        assertNull(LeaseDiag.percentile(emptyList(), 50.0))
    }

    @Test fun statsSeparateConditions() {
        val lines = LeaseDiag.statsLines(
            listOf(
                LeaseDiag.Sample("B_move_to_agent", LeaseDiag.Condition.WARM, 100.0),
                LeaseDiag.Sample("B_move_to_agent", LeaseDiag.Condition.WARM, 300.0),
                LeaseDiag.Sample("B_move_to_agent", LeaseDiag.Condition.KILLED, 1500.0),
            ),
        )
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("killed"))
        assertTrue(lines[1].contains("warm n=2 p50=100.0ms p95=300.0ms"))
    }

    @Test fun phoneNormalizationRefusesGarbage() {
        assertEquals("5596999999999", LeaseDiag.normalizePhone("+55 (96) 99999-9999"))
        assertNull(LeaseDiag.normalizePhone("call-me"))
        assertNull(LeaseDiag.normalizePhone("123"))
        assertNull(LeaseDiag.normalizePhone(null))
        assertEquals(
            listOf("whatsapp://send?phone=5596999999999", "https://wa.me/5596999999999"),
            LeaseDiag.deepLinks("5596999999999").map { it.second },
        )
    }

    @Test fun parseTaskIdFromDumpsys() {
        val dump = """
            Display #0 (activities from top to bottom):
              * Task{abc #42 type=standard A=1000:com.whatsapp U=0 visible=true}
                mResumedActivity: ActivityRecord{xyz u0 com.whatsapp/.HomeActivity}
              * Task{def #7 type=standard A=1000:com.miui.home U=0}
        """.trimIndent()
        assertEquals(42, LeaseDiag.parseTaskId(dump, "com.whatsapp"))
        assertNull(LeaseDiag.parseTaskId(dump, "com.example.absent"))
    }

    @Test fun verdictNeverOverclaims() {
        assertTrue(LeaseDiag.verdict(mapOf("aborted" to "owner_using")).startsWith("ABORTED"))
        assertTrue(LeaseDiag.verdict(mapOf("B_stays" to "false")).startsWith("BLOCKED_B"))
        assertTrue(LeaseDiag.verdict(emptyMap()).startsWith("INCONCLUSIVE_B"))
        assertTrue(
            LeaseDiag.verdict(
                mapOf("B_stays" to "true", "D_main_top_intact" to "true", "D_task_alive" to "true"),
            ).startsWith("LEASE_PARTIAL"),
        )
    }

    /** Ajudante falso: task 42 do WhatsApp dormindo na tela principal (topo = launcher, task 7). */
    private class FakeLeaseShell(
        var ownerUsing: Boolean = false,
        var moveWorks: Boolean = true,
        var escapesBack: Boolean = false,
    ) : LeaseShell {
        var taskDisplay = 0
        var mainTop = 7
        val startedUris = mutableListOf<String>()
        var finished = false

        override fun identity() = intArrayOf(2000, 1234)
        override fun displayTrusted(displayId: Int) = 1
        override fun runCommand(command: String): Pair<Int, String> = when {
            command.startsWith("cmd package check-permission") ->
                0 to if (command.contains("ADD_TRUSTED_DISPLAY")) "denied" else "granted"
            command == "dumpsys activity activities" ->
                0 to "* Task{abc #42 type=standard A=1000:com.whatsapp U=0 visible=false}"
            else -> 0 to ""
        }
        override fun visibleOnMainScreen(packageName: String) = ownerUsing
        override fun moveTask(taskId: Int, displayId: Int): Boolean {
            if (!moveWorks) return false
            taskDisplay = if (escapesBack && displayId != 0) 0 else displayId
            return true
        }
        override fun displayOfTask(taskId: Int) = taskDisplay
        override fun topTaskId(displayId: Int) = if (displayId == 0) mainTop else 42
        override fun packageOfTask(taskId: Int) = if (taskId == 42) "com.whatsapp" else "com.miui.home"
        override fun topActivity(displayId: Int) = "com.whatsapp.HomeActivity"
        override fun startView(displayId: Int, uri: String, packageName: String): Int {
            startedUris += uri
            return 0
        }
        override fun injectKey(displayId: Int, keyCode: Int) = true
        override fun finishDisplay(displayId: Int, keep: Array<String>): Map<String, String> {
            finished = true
            taskDisplay = 0
            return mapOf("kept" to keep.joinToString(","), "closed" to "", "note" to "")
        }
    }

    private fun runner(shell: FakeLeaseShell): LeaseDiagRunner {
        var now = 0L
        return LeaseDiagRunner(shell, clockNanos = { now += 50_000_000; now }, sleepMs = {})
    }

    @Test fun fullCycleMeasuresAndReturnsTask() {
        val shell = FakeLeaseShell()
        val report = runner(shell).run(displayId = 9, phone = "5596999999999", repetitions = 3)
        assertEquals("2000", report.facts["helper_uid"])
        assertEquals("false", report.facts["perm_ADD_TRUSTED_DISPLAY"])
        assertEquals("true", report.facts["perm_INTERNAL_SYSTEM_WINDOW"])
        assertEquals("true", report.facts["B_stays"])
        assertEquals("true", report.facts["C_whatsapp_scheme_on_agent"])
        assertEquals("true", report.facts["C_wa_me_on_agent"])
        assertEquals("true", report.facts["D_main_top_intact"])
        assertEquals("true", report.facts["D_task_alive"])
        // Só abriu conversa (2 links, 1 vez); nenhum envio existe neste roteiro.
        assertEquals(2, shell.startedUris.size)
        assertEquals(0, shell.taskDisplay)
        assertTrue(report.render().contains("verdict LEASE_PLAUSIBLE"))
        assertTrue(report.samples.any { it.stage == "B_move_to_agent" })
    }

    @Test fun ownerUsingAbortsWithoutTouching() {
        val shell = FakeLeaseShell(ownerUsing = true)
        val report = runner(shell).run(displayId = 9, repetitions = 3)
        assertEquals("owner_using_package_on_main", report.facts["aborted"])
        assertEquals(0, shell.taskDisplay)
        assertTrue(shell.startedUris.isEmpty())
    }

    @Test fun escapeIsReportedAsBlocked() {
        val shell = FakeLeaseShell(escapesBack = true)
        val report = runner(shell).run(displayId = 9, repetitions = 2)
        assertEquals("false", report.facts["B_stays"])
        assertTrue(report.render().contains("verdict BLOCKED_B"))
    }

    @Test fun noPhoneSkipsDeepLink() {
        val shell = FakeLeaseShell()
        val report = runner(shell).run(displayId = 9, phone = null, repetitions = 1)
        assertTrue(shell.startedUris.isEmpty())
        assertTrue(report.lines.any { it.startsWith("C skipped") })
        assertTrue(report.render().contains("verdict LEASE_PARTIAL"))
    }

    @Test fun finishWithDisplayUsesFinishPath() {
        val shell = FakeLeaseShell()
        val report = runner(shell).run(displayId = 9, repetitions = 1, finishWithDisplay = true)
        assertTrue(shell.finished)
        assertEquals(0, shell.taskDisplay)
        assertFalse(report.facts.containsKey("aborted"))
    }
}
