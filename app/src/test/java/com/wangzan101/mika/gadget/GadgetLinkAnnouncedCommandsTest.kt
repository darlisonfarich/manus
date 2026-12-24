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
        assertTrue(wf.contains("MUSE_MANUS_DEV_KEYSTORE_B64"))
        assertFalse(wf.contains("secrets.MUSE_MANUS_KEYSTORE_B64"))
    }
}
