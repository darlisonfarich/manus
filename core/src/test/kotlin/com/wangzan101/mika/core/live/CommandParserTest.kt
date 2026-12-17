package com.wangzan101.mika.core.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CommandParserTest {
    private val frame = Frame(100, 80)

    private fun parser(holdMs: Long = 1_000): Pair<CommandParser, PictureMap> {
        val pictures = PictureMap()
        assertTrue(pictures.register(7L, frame))
        return CommandParser(CommandParserConfig(holdMs), pictures) to pictures
    }

    private fun cmd(type: String, serial: Long = 1, stamp: Long = 7, vararg fields: Pair<String, Any?>) =
        mapOf<String, Any?>("type" to type, "serial" to serial, "stamp" to stamp, *fields)

    private fun ok(result: ParseResult): LiveCommand = when (result) {
        is ParseResult.Ok -> result.command
        else -> fail("expected Ok, was $result").let { error("unreachable") }
    }

    /** Inválido não produz ação e não consome o serial: corrigir e reenviar passa. */
    private fun invalidNoAction(input: Map<String, Any?>, skipped: Boolean = false) {
        val (parser, _) = parser()
        val result = parser.parse(input)
        assertTrue("expected Invalid, was $result", result is ParseResult.Invalid)
        assertEquals(skipped, (result as ParseResult.Invalid).skipped)
        val serial = (input["serial"] as? Number)?.toLong() ?: 1L
        ok(parser.parse(cmd("stop", serial = serial)))
    }

    private fun fatalNoAction(input: Map<String, Any?>) {
        val (parser, _) = parser()
        val result = parser.parse(input)
        assertTrue("expected Fatal, was $result", result is ParseResult.Fatal)
    }

    // ---- válidos, um por vocábulo ----

    @Test fun validVocabulary() {
        val (parser, _) = parser()
        var s = 0L
        fun next(type: String, vararg f: Pair<String, Any?>) = ok(parser.parse(cmd(type, ++s, 7, *f)))
        assertEquals(LiveCommand.Move(10, 20, false), next("move", "x" to 10, "y" to 20))
        assertEquals(LiveCommand.Move(-5, 5, true), next("move", "dx" to -5, "dy" to 5))
        assertEquals(LiveCommand.Click(MouseButton.LEFT, 1), next("click"))
        assertEquals(LiveCommand.Click(MouseButton.RIGHT, 2), next("click", "button" to "right", "count" to 2))
        assertEquals(LiveCommand.Drag(99, 79, false, 0), next("drag", "x" to 99, "y" to 79))
        assertEquals(LiveCommand.Release(MouseButton.MIDDLE), next("release", "button" to "middle"))
        assertEquals(LiveCommand.Scroll(0, -3), next("scroll", "dy" to -3))
        assertEquals(LiveCommand.Press("enter", null), next("press", "key" to "enter"))
        assertEquals(LiveCommand.Press(null, 'ç'), next("press", "character" to "ç"))
        assertEquals(LiveCommand.Hotkey(listOf("ctrl", "shift", "a")),
            next("hotkey", "keys" to listOf("ctrl", "shift", "a")))
        assertEquals(LiveCommand.Hold("a", null, 1_000), next("hold", "key" to "a", "durationMs" to 1_000))
        assertEquals(LiveCommand.Text("olá"), next("text", "text" to "olá"))
        assertEquals(LiveCommand.Sleep(999), next("sleep", "ms" to 999))
        assertEquals(
            LiveCommand.Ink(listOf(LiveCommand.InkPoint(0, 0), LiveCommand.InkPoint(99, 79)), "#FF0000", 2),
            next("ink", "points" to listOf(mapOf("x" to 0, "y" to 0), mapOf("x" to 99, "y" to 79)),
                "color" to "#FF0000", "width" to 2),
        )
        assertEquals(LiveCommand.Label("aqui", 1, 2), next("label", "text" to "aqui", "x" to 1, "y" to 2))
        assertEquals(LiveCommand.Stop, next("stop"))
        assertEquals(LiveCommand.Hangup, next("hangup"))
    }

    @Test fun labelSleepInkStopHangupAreNeverInput() {
        val (parser, _) = parser()
        var s = 0L
        for (c in listOf(
            ok(parser.parse(cmd("label", ++s, 7, "text" to "x"))),
            ok(parser.parse(cmd("sleep", ++s, 7, "ms" to 1))),
            ok(parser.parse(cmd("ink", ++s, 7, "points" to listOf(mapOf("x" to 0, "y" to 0))))),
            ok(parser.parse(cmd("stop", ++s))),
            ok(parser.parse(cmd("hangup", ++s))),
        )) assertFalse("$c must not be input", c.isInput)
        assertTrue(ok(parser.parse(cmd("click", ++s))).isInput)
    }

    @Test fun boundsUseStampedFrameNotAnother() {
        val pictures = PictureMap()
        pictures.register(1L, Frame(10, 10))
        pictures.register(2L, Frame(100, 80))
        val parser = CommandParser(CommandParserConfig(1_000), pictures)
        invalidOn(parser, cmd("move", 1, 1, "x" to 50, "y" to 5)) // fora do frame do stamp 1
        ok(parser.parse(cmd("move", 1, 2, "x" to 50, "y" to 5))) // dentro do stamp 2, mesmo serial
    }

    private fun invalidOn(parser: CommandParser, input: Map<String, Any?>) {
        assertTrue(parser.parse(input) is ParseResult.Invalid)
    }

    // ---- protocolo: Fatal ----

    @Test fun fatalProtocolViolations() {
        fatalNoAction(emptyMap())
        fatalNoAction(mapOf("type" to 42, "serial" to 1, "stamp" to 7))
        fatalNoAction(cmd("explode"))                       // fora do vocabulário
        fatalNoAction(cmd("MOVE", 1, 7, "x" to 1, "y" to 1)) // caixa importa
        fatalNoAction(mapOf("type" to "click", "serial" to 1))           // sem stamp
        fatalNoAction(mapOf("type" to "stop", "stamp" to 7))             // sem serial
        fatalNoAction(cmd("stop", serial = -1))
        fatalNoAction(mapOf("type" to "stop", "serial" to "1", "stamp" to 7))
        fatalNoAction(mapOf("type" to "stop", "serial" to 1.5, "stamp" to 7))
        fatalNoAction(mapOf("type" to "stop", "serial" to true, "stamp" to 7))
        fatalNoAction(mapOf("type" to "click", "serial" to 1, "stamp" to null))
    }

    @Test fun serialMustBeStrictlyMonotonic() {
        val (parser, _) = parser()
        ok(parser.parse(cmd("click", serial = 5)))
        assertTrue(parser.parse(cmd("click", serial = 5)) is ParseResult.Fatal) // replay
        assertTrue(parser.parse(cmd("hangup", serial = 4)) is ParseResult.Fatal) // retrocesso
        ok(parser.parse(cmd("click", serial = 6)))
    }

    @Test fun stopHangupReleaseAreStampExempt() {
        val (parser, _) = parser()
        assertEquals(LiveCommand.Stop, ok(parser.parse(mapOf("type" to "stop", "serial" to 1))))
        assertEquals(LiveCommand.Hangup,
            ok(parser.parse(mapOf("type" to "hangup", "serial" to 2, "stamp" to 999))))
        assertEquals(LiveCommand.Release(MouseButton.LEFT),
            ok(parser.parse(mapOf("type" to "release", "serial" to 3, "stamp" to null))))
        assertEquals(-1L, (parser.parse(mapOf("type" to "stop", "serial" to 4))
            as ParseResult.Ok).stamp)
    }

    @Test fun stopAndReleasePassOnRepeatedSerialWithoutConsuming() {
        val (parser, _) = parser()
        ok(parser.parse(cmd("click", serial = 5)))
        assertEquals(LiveCommand.Stop, ok(parser.parse(cmd("stop", serial = 5))))
        assertEquals(LiveCommand.Release(MouseButton.LEFT),
            ok(parser.parse(cmd("release", serial = 3))))
        // Não consumiram: o próximo serial válido continua sendo 6.
        assertTrue(parser.parse(cmd("click", serial = 5)) is ParseResult.Fatal)
        ok(parser.parse(cmd("click", serial = 6)))
    }

    @Test fun inputStampCannotRegressBelowLastAccepted() {
        val pictures = PictureMap()
        pictures.register(7L, frame); pictures.register(8L, frame)
        val parser = CommandParser(CommandParserConfig(1_000), pictures)
        ok(parser.parse(cmd("move", 1, 8, "x" to 1, "y" to 1)))
        val regressed = parser.parse(cmd("move", 2, 7, "x" to 1, "y" to 1))
        assertTrue(regressed is ParseResult.Invalid && regressed.skipped)
        // Não-input pode usar stamp antigo; igual ao último de input também passa.
        ok(parser.parse(cmd("label", 2, 7, "text" to "x")))
        ok(parser.parse(cmd("move", 3, 8, "x" to 2, "y" to 2)))
    }

    @Test fun clipboardHotkeysDeniedButSelectAllAllowed() {
        for (keys in listOf(listOf("ctrl", "v"), listOf("ctrl", "c"), listOf("ctrl", "x"),
            listOf("meta", "v"), listOf("ctrl", "shift", "v"))) {
            invalidNoAction(cmd("hotkey", 1, 7, "keys" to keys))
        }
        val (parser, _) = parser()
        assertEquals(LiveCommand.Hotkey(listOf("ctrl", "a")),
            ok(parser.parse(cmd("hotkey", 1, 7, "keys" to listOf("ctrl", "a")))))
        // shift+v sozinho não é clipboard.
        ok(parser.parse(cmd("hotkey", 2, 7, "keys" to listOf("shift", "v"))))
    }

    @Test fun doubleBeyond2Pow53Rejected() {
        fatalNoAction(mapOf("type" to "click", "serial" to 9007199254740994.0, "stamp" to 7))
        invalidNoAction(cmd("move", 1, 7, "x" to 9007199254740994.0, "y" to 0))
        val (parser, _) = parser()
        ok(parser.parse(mapOf("type" to "click",
            "serial" to 9007199254740992.0, "stamp" to 7))) // exatamente 2^53 passa
    }

    @Test fun explicitNullButtonAndColorRejected() {
        invalidNoAction(cmd("click", 1, 7, "button" to null))
        invalidNoAction(cmd("release", 1, 7, "button" to null))
        invalidNoAction(cmd("ink", 1, 7,
            "points" to listOf(mapOf("x" to 0, "y" to 0)), "color" to null))
    }

    @Test fun staleStampIsSkippedAndConsumesNoSerial() {
        invalidNoAction(cmd("click", stamp = 999), skipped = true)
        invalidNoAction(cmd("click", stamp = 0), skipped = true)
    }

    @Test fun pictureMapCapsAt64EvictingOldest() {
        val pictures = PictureMap()
        for (stamp in 1L..70L) assertTrue(pictures.register(stamp, frame))
        assertEquals(64, pictures.size)
        assertNull(pictures.resolve(6L))
        assertEquals(frame, pictures.resolve(7L))
        assertEquals(frame, pictures.resolve(70L))
        val parser = CommandParser(CommandParserConfig(1_000), pictures)
        val stale = parser.parse(cmd("click", 1, 6))
        assertTrue(stale is ParseResult.Invalid && stale.skipped)
        ok(parser.parse(cmd("click", 1, 70)))
    }

    @Test fun pictureMapRejectsDuplicateAndRegressingStamps() {
        val pictures = PictureMap()
        assertTrue(pictures.register(10L, frame))
        assertFalse(pictures.register(10L, Frame(1, 1)))
        assertFalse(pictures.register(9L, frame))
        assertEquals(frame, pictures.resolve(10L))
        assertEquals(1, pictures.size)
    }

    // ---- ambiguidade e chaves fechadas: Invalid, sem ação ----

    @Test fun ambiguousAndUnknownKeysRejected() {
        invalidNoAction(cmd("press", 1, 7, "key" to "a", "character" to "a"))
        invalidNoAction(cmd("hold", 1, 7, "key" to "a", "character" to "a", "durationMs" to 10))
        invalidNoAction(cmd("click", 1, 7, "x" to 10, "y" to 10))   // x em click
        invalidNoAction(cmd("click", 1, 7, "dx" to 1, "dy" to 1))
        invalidNoAction(cmd("move", 1, 7, "x" to 1, "y" to 1, "dx" to 1, "dy" to 1))
        invalidNoAction(cmd("drag", 1, 7, "x" to 1, "dx" to 1, "dy" to 1))
        invalidNoAction(cmd("move", 1, 7, "x" to 1))                // metade da posição
        invalidNoAction(cmd("move", 1, 7, "dy" to 1))
        invalidNoAction(cmd("move", 1, 7))                          // sem posição
        invalidNoAction(cmd("scroll", 1, 7, "x" to 1, "dy" to 1))
        invalidNoAction(cmd("text", 1, 7, "text" to "a", "key" to "enter"))
        invalidNoAction(cmd("hotkey", 1, 7, "keys" to listOf("ctrl", "a"), "character" to "a"))
        invalidNoAction(cmd("label", 1, 7, "text" to "a", "key" to "enter")) // label nunca input
        invalidNoAction(cmd("label", 1, 7, "text" to "a", "button" to "left"))
        invalidNoAction(cmd("stop", 1, 7, "force" to true))
        invalidNoAction(cmd("hangup", 1, 7, "x" to 0))
        invalidNoAction(cmd("release", 1, 7, "x" to 0, "y" to 0))
        invalidNoAction(cmd("sleep", 1, 7, "ms" to 1, "durationMs" to 1))
        invalidNoAction(cmd("press", 1, 7, "key" to "a", "extra" to null))
    }

    // ---- bounds e tipos por comando ----

    @Test fun positionBounds() {
        invalidNoAction(cmd("move", 1, 7, "x" to -1, "y" to 0))
        invalidNoAction(cmd("move", 1, 7, "x" to 100, "y" to 0))  // width é exclusivo
        invalidNoAction(cmd("move", 1, 7, "x" to 0, "y" to 80))
        invalidNoAction(cmd("move", 1, 7, "dx" to 101, "dy" to 0))
        invalidNoAction(cmd("move", 1, 7, "dx" to 0, "dy" to -81))
        invalidNoAction(cmd("move", 1, 7, "x" to 1.5, "y" to 0))
        invalidNoAction(cmd("move", 1, 7, "x" to "1", "y" to 0))
        invalidNoAction(cmd("move", 1, 7, "x" to true, "y" to 0))
        invalidNoAction(cmd("move", 1, 7, "x" to Double.NaN, "y" to 0))
        invalidNoAction(cmd("drag", 1, 7, "x" to 0, "y" to 0, "durationMs" to 0))
        invalidNoAction(cmd("drag", 1, 7, "x" to 0, "y" to 0, "durationMs" to 1_001))
    }

    @Test fun clickReleaseScrollValidation() {
        invalidNoAction(cmd("click", 1, 7, "button" to "LEFT"))
        invalidNoAction(cmd("click", 1, 7, "button" to 0))
        invalidNoAction(cmd("click", 1, 7, "count" to 0))
        invalidNoAction(cmd("click", 1, 7, "count" to 4))
        invalidNoAction(cmd("release", 1, 7, "button" to "back"))
        invalidNoAction(cmd("scroll", 1, 7))
        invalidNoAction(cmd("scroll", 1, 7, "dx" to 0, "dy" to 0))
        invalidNoAction(cmd("scroll", 1, 7, "dy" to 81))
        invalidNoAction(cmd("scroll", 1, 7, "dx" to -101))
    }

    @Test fun pressHoldHotkeyValidation() {
        invalidNoAction(cmd("press", 1, 7))
        invalidNoAction(cmd("press", 1, 7, "key" to "banana"))
        invalidNoAction(cmd("press", 1, 7, "key" to "Enter"))
        invalidNoAction(cmd("press", 1, 7, "key" to 13))
        invalidNoAction(cmd("press", 1, 7, "character" to ""))
        invalidNoAction(cmd("press", 1, 7, "character" to "ab"))
        invalidNoAction(cmd("press", 1, 7, "character" to "\n"))
        invalidNoAction(cmd("hold", 1, 7, "key" to "a")) // sem durationMs
        invalidNoAction(cmd("hold", 1, 7, "key" to "a", "durationMs" to 0))
        invalidNoAction(cmd("hold", 1, 7, "key" to "a", "durationMs" to 1_001)) // acima do holdMs
        invalidNoAction(cmd("hotkey", 1, 7, "keys" to "ctrl+a"))
        invalidNoAction(cmd("hotkey", 1, 7, "keys" to listOf("ctrl")))
        invalidNoAction(cmd("hotkey", 1, 7, "keys" to listOf("a", "b")))        // sem modificador
        invalidNoAction(cmd("hotkey", 1, 7, "keys" to listOf("ctrl", "alt")))   // só modificador
        invalidNoAction(cmd("hotkey", 1, 7, "keys" to listOf("ctrl", "ctrl", "a")))
        invalidNoAction(cmd("hotkey", 1, 7, "keys" to listOf("ctrl", "banana")))
        invalidNoAction(cmd("hotkey", 1, 7, "keys" to listOf("ctrl", 1)))
        invalidNoAction(cmd("hotkey", 1, 7,
            "keys" to listOf("ctrl", "alt", "shift", "meta", "a", "b")))        // >5
    }

    @Test fun textAndSleepLimits() {
        invalidNoAction(cmd("text", 1, 7, "text" to ""))
        invalidNoAction(cmd("text", 1, 7, "text" to "a".repeat(8193)))
        invalidNoAction(cmd("text", 1, 7, "text" to 42))
        invalidNoAction(cmd("text", 1, 7))
        val (parser, _) = parser()
        assertEquals(8192, (ok(parser.parse(cmd("text", 1, 7, "text" to "a".repeat(8192))))
            as LiveCommand.Text).text.length)
        invalidNoAction(cmd("sleep", 1, 7, "ms" to 0))
        invalidNoAction(cmd("sleep", 1, 7, "ms" to -5))
        invalidNoAction(cmd("sleep", 1, 7, "ms" to 1_000)) // sleep < holdMs, estrito
        invalidNoAction(cmd("sleep", 1, 7, "ms" to 5_000))
        invalidNoAction(cmd("sleep", 1, 7, "ms" to "10"))
        invalidNoAction(cmd("sleep", 1, 7))
    }

    @Test fun inkValidation() {
        invalidNoAction(cmd("ink", 1, 7, "points" to emptyList<Any>()))
        invalidNoAction(cmd("ink", 1, 7, "points" to "0,0"))
        invalidNoAction(cmd("ink", 1, 7,
            "points" to List(4097) { mapOf("x" to 0, "y" to 0) }))
        invalidNoAction(cmd("ink", 1, 7, "points" to listOf(mapOf("x" to 100, "y" to 0))))
        invalidNoAction(cmd("ink", 1, 7, "points" to listOf(mapOf("x" to 0, "y" to -1))))
        invalidNoAction(cmd("ink", 1, 7, "points" to listOf(mapOf("x" to 0))))
        invalidNoAction(cmd("ink", 1, 7, "points" to listOf(mapOf("x" to 0, "y" to 0, "z" to 0))))
        invalidNoAction(cmd("ink", 1, 7, "points" to listOf(listOf(0, 0))))
        invalidNoAction(cmd("ink", 1, 7, "points" to listOf(mapOf("x" to 0.5, "y" to 0))))
        invalidNoAction(cmd("ink", 1, 7,
            "points" to listOf(mapOf("x" to 0, "y" to 0)), "color" to "red"))
        invalidNoAction(cmd("ink", 1, 7,
            "points" to listOf(mapOf("x" to 0, "y" to 0)), "width" to 0))
        invalidNoAction(cmd("ink", 1, 7,
            "points" to listOf(mapOf("x" to 0, "y" to 0)), "width" to 65))
        val (parser, _) = parser()
        val ink = ok(parser.parse(cmd("ink", 1, 7,
            "points" to List(4096) { mapOf("x" to 0, "y" to 0) }))) as LiveCommand.Ink
        assertEquals(4096, ink.points.size)
    }

    @Test fun labelValidation() {
        invalidNoAction(cmd("label", 1, 7, "text" to ""))
        invalidNoAction(cmd("label", 1, 7, "text" to "a".repeat(257)))
        invalidNoAction(cmd("label", 1, 7, "text" to "a", "x" to 1)) // x sem y
        invalidNoAction(cmd("label", 1, 7, "text" to "a", "x" to 100, "y" to 0))
        invalidNoAction(cmd("label", 1, 7, "x" to 0, "y" to 0))     // sem texto
    }

    @Test fun integralDoublesFromJsonDecodersAreAccepted() {
        val (parser, _) = parser()
        val result = parser.parse(mapOf(
            "type" to "move", "serial" to 1.0, "stamp" to 7.0, "x" to 3.0, "y" to 4.0))
        assertEquals(LiveCommand.Move(3, 4, false), ok(result))
    }
}
