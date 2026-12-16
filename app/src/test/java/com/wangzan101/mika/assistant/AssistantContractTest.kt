package com.wangzan101.mika.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Contrato da build 81: manifesto/XML do assistente e honestidade da sonda/ponte. */
class AssistantContractTest {
    private val ns = "http://schemas.android.com/apk/res/android"

    private fun parse(path: String): Element {
        val f = File(path)
        assertTrue("$path não encontrado de ${File(".").absolutePath}", f.exists())
        return DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(f).documentElement
    }

    private fun services(): Map<String, Element> {
        val nodes = parse("src/main/AndroidManifest.xml").getElementsByTagName("service")
        return (0 until nodes.length).map { nodes.item(it) as Element }
            .associateBy { it.getAttributeNS(ns, "name") }
    }

    private fun actions(s: Element): List<String> {
        val nodes = s.getElementsByTagName("action")
        return (0 until nodes.length).map { (nodes.item(it) as Element).getAttributeNS(ns, "name") }
    }

    private fun meta(s: Element, name: String): String? {
        val nodes = s.getElementsByTagName("meta-data")
        return (0 until nodes.length).map { nodes.item(it) as Element }
            .firstOrNull { it.getAttributeNS(ns, "name") == name }?.getAttributeNS(ns, "resource")
    }

    @Test fun voiceInteractionServiceContract() {
        val s = services().getValue(".assistant.ManusVoiceInteractionService")
        assertEquals("true", s.getAttributeNS(ns, "exported"))
        assertEquals("android.permission.BIND_VOICE_INTERACTION", s.getAttributeNS(ns, "permission"))
        assertEquals("@string/app_name", s.getAttributeNS(ns, "label"))
        assertEquals(listOf("android.service.voice.VoiceInteractionService"), actions(s))
        assertEquals("@xml/voice_interaction_service", meta(s, "android.voice_interaction"))
    }

    @Test fun sessionServiceContract() {
        val s = services().getValue(".assistant.ManusVoiceInteractionSessionService")
        assertEquals("true", s.getAttributeNS(ns, "exported"))
        assertEquals("android.permission.BIND_VOICE_INTERACTION", s.getAttributeNS(ns, "permission"))
        assertEquals(0, s.getElementsByTagName("intent-filter").length)
    }

    @Test fun recognitionStubContract() {
        val s = services().getValue(".assistant.ManusRecognitionService")
        assertEquals("true", s.getAttributeNS(ns, "exported"))
        assertEquals("android.permission.BIND_RECOGNITION_SERVICE", s.getAttributeNS(ns, "permission"))
        assertEquals(listOf("android.speech.RecognitionService"), actions(s))
        val cats = s.getElementsByTagName("category")
        assertEquals(
            listOf("android.intent.category.DEFAULT"),
            (0 until cats.length).map { (cats.item(it) as Element).getAttributeNS(ns, "name") },
        )
        assertEquals("@xml/recognition_service", meta(s, "android.speech"))
        val xml = parse("src/main/res/xml/recognition_service.xml")
        assertEquals("false", xml.getAttributeNS(ns, "selectableAsDefault"))
    }

    @Test fun voiceInteractionXmlContract() {
        val xml = parse("src/main/res/xml/voice_interaction_service.xml")
        assertEquals(
            "com.wangzan101.mika.assistant.ManusVoiceInteractionSessionService",
            xml.getAttributeNS(ns, "sessionService"),
        )
        assertEquals(
            "com.wangzan101.mika.assistant.ManusRecognitionService",
            xml.getAttributeNS(ns, "recognitionService"),
        )
        assertEquals("true", xml.getAttributeNS(ns, "supportsAssist"))
        assertEquals("false", xml.getAttributeNS(ns, "supportsLaunchVoiceAssistFromKeyguard"))
        assertEquals("false", xml.getAttributeNS(ns, "supportsLocalInteraction"))
        assertFalse(xml.hasAttributeNS(ns, "usesAssistData"))
        assertFalse(xml.hasAttributeNS(ns, "supportsScreenshot")) // nome real é supportsAssistScreenshot
        assertFalse(xml.hasAttributeNS(ns, "supportsAssistScreenshot"))
    }

    @Test fun noNewPermissionsForAssistant() {
        val root = parse("src/main/AndroidManifest.xml")
        val nodes = root.getElementsByTagName("uses-permission")
        val perms = (0 until nodes.length).map { (nodes.item(it) as Element).getAttributeNS(ns, "name") }
        assertFalse(perms.any { it.contains("HOTWORD") })
        assertTrue(perms.contains("android.permission.RECORD_AUDIO"))
    }

    @Test fun dspProbeNeverClaimsSuccess() {
        val blocked = DspProbe.Inputs(35, true, true, false, false)
        assertTrue(DspProbe.verdict(blocked).contains("bloqueado para app comum"))
        // Nem com tudo "sim" a sonda afirma DSP funcionando.
        val all = DspProbe.Inputs(35, true, true, true, true)
        val text = DspProbe.lines(all).joinToString(" ") { it.second }
        assertFalse(text.contains("funcionando"))
        assertTrue(DspProbe.verdict(all).contains("não provado"))
        assertTrue(DspProbe.lines(blocked).any { it.first == "hotword" && it.second.contains("desligado") })
    }

    @Test fun noHotwordReflectionOrSystemApiUse() {
        // Juiz build 81: sonda DSP nunca usa/reflete a API @SystemApi.
        val dir = File("src/main/java/com/wangzan101/mika/assistant")
        val sources = dir.listFiles { f -> f.extension == "kt" }!!.joinToString("\n") { it.readText() }
        assertFalse(sources.contains("Class.forName"))
        assertFalse(sources.contains("createAlwaysOnHotwordDetector"))
        assertFalse(sources.contains("startRecognition"))
    }

    @Test fun extraTextBecomesVisibleDraftNeverSilentDelegation() {
        assertEquals("abre o spotify", AssistantBridge.draftText("  abre o spotify "))
        assertEquals(null, AssistantBridge.draftText("  "))
        assertEquals(null, AssistantBridge.draftText(null))
        // Nenhuma delegação silenciosa no caminho do assistente.
        val dir = File("src/main/java/com/wangzan101/mika/assistant")
        val sources = dir.listFiles { f -> f.extension == "kt" }!!.joinToString("\n") { it.readText() }
        assertFalse("DelegationHub não pode voltar ao assistente", sources.contains("DelegationHub"))
    }

    @Test fun dspProbeReflectsWakeLocal() {
        val wakeOn = DspProbe.Inputs(35, true, true, false, false, wakeLocalActive = true)
        assertTrue(DspProbe.lines(wakeOn).any {
            it.first == "hotword" && it.second.contains("escuta local em software") && it.second.contains("ativa")
        })
        val wakeOff = DspProbe.Inputs(35, true, true, false, false, wakeLocalActive = false)
        assertTrue(DspProbe.lines(wakeOff).any { it.first == "hotword" && it.second.contains("sem escuta contínua") })
    }
}
