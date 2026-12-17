package com.wangzan101.mika.core.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Tradução mapa->comando (valores/defaults exatos) e recusas fail-closed. */
class LiveTranslationRefusalTest {
    private fun parser(): CommandParser {
        val pictures = PictureMap()
        assertTrue(pictures.register(7L, Frame(100, 80)))
        return CommandParser(CommandParserConfig(1_000), pictures)
    }

    private fun cmd(type: String, serial: Long = 1, vararg f: Pair<String, Any?>) =
        mapOf<String, Any?>("type" to type, "serial" to serial, "stamp" to 7L, *f)

    private fun ok(r: ParseResult): ParseResult.Ok = when (r) {
        is ParseResult.Ok -> r
        else -> fail("expected Ok, was $r").let { error("unreachable") }
    }

    @Test fun translationEchoesSerialStampAndDefaults() {
        val p = parser()
        val ink = ok(p.parse(cmd("ink", 41, "points" to listOf(mapOf("x" to 3, "y" to 4)))))
        assertEquals(41L, ink.serial); assertEquals(7L, ink.stamp)
        assertEquals(LiveCommand.Ink(listOf(LiveCommand.InkPoint(3, 4)), null, 1), ink.command)
        assertEquals(LiveCommand.Scroll(5, 0), ok(p.parse(cmd("scroll", 42, "dx" to 5))).command)
        assertEquals(LiveCommand.Drag(-100, 80, true, 250L),
            ok(p.parse(cmd("drag", 43, "dx" to -100, "dy" to 80, "durationMs" to 250))).command)
        // Texto traduzido verbatim: sem trim/normalização.
        assertEquals(LiveCommand.Text("  olá\nmundo  "),
            ok(p.parse(cmd("text", 44, "text" to "  olá\nmundo  "))).command)
        // Ordem do hotkey preservada como enviada.
        assertEquals(LiveCommand.Hotkey(listOf("shift", "ctrl", "z")),
            ok(p.parse(cmd("hotkey", 45, "keys" to listOf("shift", "ctrl", "z")))).command)
    }

    @Test fun vocabularyIsCaseSensitiveAndRefusesLookalikes() {
        // type fora do vocabulário exato = Fatal; botão/tecla fora = Invalid. Sem ação.
        assertTrue(parser().parse(cmd("Move", 1, "x" to 1, "y" to 1)) is ParseResult.Fatal)
        assertTrue(parser().parse(cmd(" move", 1, "x" to 1, "y" to 1)) is ParseResult.Fatal)
        assertTrue(parser().parse(cmd("click", 1, "button" to "LEFT")) is ParseResult.Invalid)
        assertTrue(parser().parse(cmd("press", 1, "key" to "Enter")) is ParseResult.Invalid)
        assertTrue(parser().parse(cmd("hotkey", 1, "keys" to listOf("CTRL", "a"))) is ParseResult.Invalid)
        // Caractere: par surrogate (emoji) e controle não são um Char imprimível.
        assertTrue(parser().parse(cmd("press", 1, "character" to "🐑")) is ParseResult.Invalid)
        assertTrue(parser().parse(cmd("press", 1, "character" to "\n")) is ParseResult.Invalid)
    }

    @Test fun guardRefusalsAreExactAndFailClosed() {
        // Pacote negado com espaços em volta continua negado (trim antes da lista).
        assertFalse(TargetGuard.navigationAllowed(
            " com.android.permissioncontroller ", TargetGuard.TYPE_APPLICATION))
        // View-id de painel SystemUI é exato: variação de caixa não abre.
        assertFalse(TargetGuard.navigationAllowed(TargetGuard.SYSTEM_UI_PACKAGE,
            TargetGuard.TYPE_SYSTEM, "com.android.systemui:id/QS_PANEL"))
        assertTrue(TargetGuard.navigationAllowed(TargetGuard.SYSTEM_UI_PACKAGE,
            TargetGuard.TYPE_SYSTEM, " com.android.systemui:id/qs_panel "))
        // Flags altas não escondem variação de senha.
        assertTrue(TargetGuard.sensitive(0x00080081))
        assertFalse(TargetGuard.sensitive(0x00080001))
    }

    @Test fun editDenialPriorityAndSelectionRules() {
        // Campo sensível vence clipboard: a recusa nomeia o motivo mais grave.
        assertEquals(TargetGuard.EditVerdict.Denied(TargetGuard.EditDenial.SENSITIVE_FIELD),
            TargetGuard.validateEdit(TargetGuard.EditAction.PASTE, 0x81, text = "x"))
        // SELECT_ALL com require_selection exige seleção não-vazia prévia.
        assertEquals(TargetGuard.EditVerdict.Denied(TargetGuard.EditDenial.SELECTION_REQUIRED),
            TargetGuard.validateEdit(TargetGuard.EditAction.SELECT_ALL, 0x01,
                selectionStart = 2, selectionEnd = 2, requireSelection = true))
        assertEquals(TargetGuard.EditVerdict.Allowed,
            TargetGuard.validateEdit(TargetGuard.EditAction.SELECT_ALL, 0x01,
                selectionStart = 0, selectionEnd = 2, currentTextLength = 2, requireSelection = true))
        // Enter: flags altas comuns não bloqueiam NEXT; só NO_ENTER_ACTION bloqueia.
        assertTrue(TargetGuard.enterAllowed(0x08000000 or TargetGuard.IME_ACTION_NEXT))
        assertFalse(TargetGuard.enterAllowed(
            TargetGuard.IME_FLAG_NO_ENTER_ACTION or TargetGuard.IME_ACTION_PREVIOUS))
    }
}
