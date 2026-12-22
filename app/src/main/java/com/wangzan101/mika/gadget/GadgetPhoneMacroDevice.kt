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
 *
 * Build 78 (velocidade): o lote já roda inteiro no aparelho, sem round-trip com o cérebro entre
 * passos; o que faltava era enxergar onde o tempo de cada passo vai. [timing] recebe uma linha por
 * passo com os ms da leitura da árvore e da ação (só números e o nome do comando, nunca conteúdo
 * de tela), pro juiz conferir o antes/depois no log do link.
 */
internal class GadgetPhoneMacroDevice(
    private val note: (String) -> Unit = {},
    private val timing: (String) -> Unit = {},
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val read: suspend () -> JsonObject,
    private val call: suspend (String, JsonObject) -> JsonObject,
) : MacroDevice {
    /** Ms da última leitura de árvore; -1 quando o passo não leu (ex.: open_app). */
    private var lastReadMs = -1L

    override fun readTree(): JsonObject {
        val start = clockMs()
        return runBlocking { read() }.also { lastReadMs = clockMs() - start }
    }

    override fun act(command: String, args: JsonObject): CommandResult {
        val internal = PhoneCatalog.MIKA[command] ?: if (command == GadgetPhoneActions.CLOSE_APP) GadgetPhoneActions.CLOSE_APP_HOST else error("macro step outside the phone catalog")
        val readMs = lastReadMs.also { lastReadMs = -1L }
        val start = clockMs()
        val raw = runBlocking { call(internal, args) }
        runCatching { timing("macro step: cmd=$command read_ms=$readMs act_ms=${clockMs() - start}") }
        return GadgetPhoneActions.result(command, raw).also { r ->
            if (r is CommandResult.Err) runCatching { note(GadgetPhoneActions.failureLine(command, r, raw)) }
        }
    }
}
