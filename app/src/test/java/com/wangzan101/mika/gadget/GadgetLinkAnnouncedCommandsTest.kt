package com.wangzan101.mika.gadget

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** O catálogo vivo do link anuncia os três comandos que faltavam, com handler no adaptador. */
class GadgetLinkAnnouncedCommandsTest {
    private fun src(path: String) = File(path).takeIf { it.isFile }?.readText()
        ?: File("../$path").readText()

    @Test fun liveCatalogAnnouncesTheThreeHandlers() {
        val commands = src("app/src/main/java/com/wangzan101/mika/gadget/GadgetLinkCommands.kt")
        val reads = src("app/src/main/java/com/wangzan101/mika/gadget/GadgetPhoneReadCommands.kt")
        val host = src("app/src/main/java/com/wangzan101/mika/gadget/GadgetPhoneHost.kt")
        assertTrue(reads.contains("phone.get_state"))
        assertTrue(reads.contains("phone.device_state"))
        assertTrue(commands.contains("phone.approval_issue"))
        assertTrue(host.contains("fun issueApproval"))
        assertTrue(host.contains("fun deviceState"))
        assertTrue(host.contains("ChatApprovalTokens"))
        assertFalse(reads.contains("filterKeys { it != \"approval_token\" }"))
    }

    @Test fun releaseWorkflowRunsTheFullAppSuite() {
        val wf = src(".github/workflows/dev-release.yml")
        assertFalse(wf.contains("--tests"))
        assertTrue(wf.contains("testDebugUnitTest"))
        assertTrue(wf.contains("./gradlew --stop"))
        assertFalse(wf.lineSequence().any { line ->
            line.contains("gradlew") && line.contains("test_task") && line.contains("compile_task")
        })
        assertTrue(wf.contains("MUSE_MANUS_DEV_KEYSTORE_B64"))
        assertTrue(wf.contains("b9f6be7f270ef124a867b2b7f6ac04cfe1d1bb874e35454c10bd7ca0f875dfc3"))
        assertFalse(wf.contains("2606cffcbb001a8d63b0f64eaad713cc4f537ec6389de8cdd0a921838822f855"))
        assertTrue(wf.contains("abortando sem fallback debug"))
    }
}
