package com.wangzan101.mika.gadget

import com.darlisonfarich.gadgetlink.commands.CommandException
import com.darlisonfarich.gadgetlink.commands.CommandResult
import com.darlisonfarich.gadgetlink.commands.ErrorCode
import com.darlisonfarich.gadgetlink.commands.MacroClock
import com.darlisonfarich.gadgetlink.commands.PhoneMacro
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GadgetPhoneMacroDeviceTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test fun stepsReachTheHostUnderTheSameInternalNamesAsTheSingleCommands() {
        val calls = mutableListOf<String>()
        val device = GadgetPhoneMacroDevice(read = { json("{}") }) { name, _ -> calls += name; json("""{"ok":true}""") }
        for (c in listOf("phone.open_app", "phone.tap", "phone.type_text", "phone.media", "phone.press_key", "phone.press_back"))
            device.act(c, json("""{"request_id":"abcdefgh"}"""))
        assertEquals(listOf("phone_launch_app", "phone_tap", "phone_type", "phone_media", "phone_key", "phone_back"), calls)
    }

    @Test fun hostRepliesGoThroughTheSameMappingAndFilterAsTheSingleCommands() {
        val lines = mutableListOf<String>()
        val device = GadgetPhoneMacroDevice(note = { lines += it }, read = { json("{}") }) { _, _ ->
            json("""{"ok":false,"error":"guard_warning","gateDenied":true}""")
        }
        val r = device.act("phone.tap", json("""{"request_id":"abcdefgh"}""")) as CommandResult.Err
        assertEquals(ErrorCode.LOCAL_GATE_DENIED, r.code)
        assertEquals("guard_warning", r.detail)
        assertEquals("phone: phone.tap local_gate_denied detail=guard_warning raw=guard_warning etapa=tap motivo=guard_warning", lines.single())
        // Conteúdo que o executor devolve inline (árvore, texto digitado) não sai pelo resultado da ação.
        val leaky = GadgetPhoneMacroDevice(read = { json("{}") }) { _, _ -> json("""{"ok":true,"text":"segredo","elements":["x"]}""") }
        assertEquals(json("""{"ok":true}"""), (leaky.act("phone.type_text", json("""{"request_id":"abcdefgh"}""")) as CommandResult.Ok).payload)
    }

    @Test fun aProtectedScreenRefusalFromTheCheckedReadStopsTheWholeMacro() {
        val calls = mutableListOf<String>()
        val device = GadgetPhoneMacroDevice(read = { throw CommandException(ErrorCode.LOCAL_GATE_DENIED, "password_requires_takeover") }) { name, _ ->
            calls += name; json("""{"ok":true}""")
        }
        val spec = PhoneMacro.spec({ device }, clock = MacroClock(now = { 0L }, sleep = {}))
        val r = spec.handler.run(json("""{"request_id":"m","steps":[
            {"op":"open_app","package":"app.morphe.android.apps.youtube.music"},
            {"op":"tap_desc","text":"Pesquisar"},{"op":"type_text","text":"x","enter":true}]}""")) as CommandResult.Err
        assertEquals(ErrorCode.LOCAL_GATE_DENIED, r.code)
        assertEquals("failed_step=2 op=tap_desc completed=1/3 reason=password_requires_takeover", r.detail)
        assertEquals(listOf("phone_launch_app"), calls)
        assertTrue(r.detail!!.length <= 200)
    }

    @Test fun stepTimingLineCarriesReadAndActMs() {
        var now = 0L
        val lines = mutableListOf<String>()
        val device = GadgetPhoneMacroDevice(
            timing = { lines += it },
            clockMs = { now },
            read = { now += 30; json("{}") },
        ) { _, _ -> now += 120; json("{\"ok\":true}") }
        device.readTree()
        device.act("phone.tap", json("{\"request_id\":\"abcdefgh\"}"))
        assertEquals(listOf("macro step: cmd=phone.tap read_ms=30 act_ms=120"), lines)
        // Passo sem leitura (open_app) reporta read_ms=-1, não o da leitura anterior.
        device.act("phone.open_app", json("{\"request_id\":\"abcdefgh\"}"))
        assertEquals("macro step: cmd=phone.open_app read_ms=-1 act_ms=120", lines.last())
    }
}
