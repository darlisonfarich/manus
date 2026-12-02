package com.wangzan101.mika.gadget

import com.darlisonfarich.gadgetlink.commands.CommandResult
import com.darlisonfarich.gadgetlink.commands.MacroDevice
import com.darlisonfarich.gadgetlink.commands.PhoneCatalog
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject

/**
 * As portas do phone.macro no app — de propósito, as MESMAS dos comandos avulsos do link:
 *  - [readTree] é a leitura passiva do phone.get_tree (AndroidDirectPhoneHost.readForGadget): recusa tela
 *    protegida, frame preto, app sensível e sessão trocada, e é ela que fixa o alvo (ref/snapshotId) que o
 *    toque seguinte pode usar;
 *  - [act] é o phone.* avulso: o nome anunciado vira o interno do host ([PhoneCatalog.MIKA]) e a resposta
 *    passa pelo MESMO [GadgetPhoneActions.result] (taxonomia, filtro de conteúdo), com a mesma linha de
 *    falha no log do link.
 */
internal class GadgetPhoneMacroDevice(
    private val note: (String) -> Unit = {},
    private val read: suspend () -> JsonObject,
    private val call: suspend (String, JsonObject) -> JsonObject,
) : MacroDevice {
    override fun readTree(): JsonObject = runBlocking { read() }

    override fun act(command: String, args: JsonObject): CommandResult {
        val internal = PhoneCatalog.MIKA[command] ?: error("macro step outside the phone catalog")
        val raw = runBlocking { call(internal, args) }
        return GadgetPhoneActions.result(command, raw).also { r ->
            if (r is CommandResult.Err) runCatching { note(GadgetPhoneActions.failureLine(command, r, raw)) }
        }
    }
}
