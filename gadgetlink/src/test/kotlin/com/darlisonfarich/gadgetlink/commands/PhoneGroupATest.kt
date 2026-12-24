package com.darlisonfarich.gadgetlink.commands

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneGroupATest {
    private fun params(json: String): JsonObject = Json.parseToJsonElement(json) as JsonObject

    @Test fun `grupo tem os 10 comandos`() {
        assertEquals(10, PhoneGroupA.COMMANDS.size)
        assertEquals(PhoneGroupA.COMMANDS.toSet().size, 10)
        assertTrue(PhoneGroupA.COMMANDS.all { it.startsWith("phone.") })
    }

    @Test fun `tela padrao virtual, main so explicito, resto recusa`() {
        assertEquals("virtual", PhoneGroupA.screenOf(params("{}")))
        assertEquals("virtual", PhoneGroupA.screenOf(params("""{"screen":"agent"}""")))
        assertEquals("main", PhoneGroupA.screenOf(params("""{"target":"main"}""")))
        assertEquals("virtual", PhoneGroupA.screenOf(params("""{"target":"virtual"}""")))
        assertNull(PhoneGroupA.screenOf(params("""{"screen":"clone"}""")))
        assertNull(PhoneGroupA.screenOf(params("""{"target":"clone"}""")))
        assertNull(PhoneGroupA.screenOf(params("""{"screen":"main","target":"virtual"}""")))
    }

    @Test fun `clone 999 declarado e usuario fora da faixa recusa`() {
        assertTrue(PhoneGroupA.validUser(null))
        assertTrue(PhoneGroupA.validUser(999))
        assertTrue(PhoneGroupA.validUser(0))
        assertFalse(PhoneGroupA.validUser(-1))
        assertFalse(PhoneGroupA.validUser(1_000_000))
    }

    @Test fun `pacote valido estrito`() {
        assertTrue(PhoneGroupA.validPackage("com.example.app"))
        assertFalse(PhoneGroupA.validPackage("com.example.app; rm"))
        assertFalse(PhoneGroupA.validPackage("single"))
        assertFalse(PhoneGroupA.validPackage(null))
    }

    @Test fun `teclas main sao subconjunto e power fora`() {
        assertTrue(PhoneGroupA.VIRTUAL_KEYS.containsAll(PhoneGroupA.MAIN_KEYS))
        assertFalse("KEYCODE_POWER" in PhoneGroupA.VIRTUAL_KEYS)
        assertFalse("KEYCODE_VOLUME_UP" in PhoneGroupA.VIRTUAL_KEYS)
        assertFalse("KEYCODE_ENTER" in PhoneGroupA.MAIN_KEYS)
    }

    @Test fun `gesture paths validos 1 e 2 dedos`() {
        assertEquals(
            listOf(listOf(0 to 999, 500 to 500)),
            PhoneGroupA.gesturePaths(params("""{"paths":[[[0,999],[500,500]]]}""")),
        )
        assertEquals(2, PhoneGroupA.gesturePaths(
            params("""{"paths":[[[1,2],[3,4]],[[5,6],[7,8],[9,10]]]}"""))!!.size)
    }

    @Test fun `gesture invalido recusa inteiro`() {
        for (bad in listOf(
            """{}""",
            """{"paths":[]}""",
            """{"paths":[[[1,2]]]}""",
            """{"paths":[[[1,2],[1000,4]]]}""",
            """{"paths":[[[1,2],["3",4]]]}""",
            """{"paths":[[[1,2],[3,4]],[[1,2],[3,4]],[[1,2],[3,4]]]}""",
            """{"paths":[[[1,2,3],[3,4]]]}""",
        )) assertNull(bad, PhoneGroupA.gesturePaths(params(bad)))
    }

    @Test fun `duracao faixa fechada`() {
        assertEquals(400L, PhoneGroupA.durationMs(params("{}")))
        assertEquals(50L, PhoneGroupA.durationMs(params("""{"durationMs":50}""")))
        assertNull(PhoneGroupA.durationMs(params("""{"durationMs":49}""")))
        assertNull(PhoneGroupA.durationMs(params("""{"durationMs":5001}""")))
        assertNull(PhoneGroupA.durationMs(params("""{"durationMs":"400"}""")))
    }

    @Test fun `coordenada estrita sem coercao`() {
        assertEquals(999, PhoneGroupA.coord(params("""{"x":999}"""), "x"))
        assertNull(PhoneGroupA.coord(params("""{"x":1000}"""), "x"))
        assertNull(PhoneGroupA.coord(params("""{"x":"5"}"""), "x"))
    }

    @Test fun `list_apps filtro pacote e rotulo`() {
        assertTrue(PhoneGroupA.appMatches("com.whatsapp", "WhatsApp", "whats"))
        assertTrue(PhoneGroupA.appMatches("com.example", "Banco", "BANCO"))
        assertTrue(PhoneGroupA.appMatches("com.example", "Banco", null))
        assertFalse(PhoneGroupA.appMatches("com.example", "Banco", "spotify"))
    }
}
