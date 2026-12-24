package com.wangzan101.mika.gadget

import android.content.Context
import com.wangzan101.mika.cap.phone.PhoneServices
import com.wangzan101.mika.cap.phone.shell.ShellService

/**
 * Build 65: a segunda cópia de resgate do link, guardada pelo ajudante (shell) num arquivo fora dos dados do app, que
 * desinstalar não apaga (ver IMikaShell.saveLinkRescue). Sem ajudante, toda chamada lança: [PairingRescue] trata como
 * "indisponível", nunca como "não há cópia". Só fora da thread principal (são chamadas Binder).
 */
internal class HelperRescueVault(context: Context) : RescueVault {
    private val app = context.applicationContext

    private fun helper() = PhoneServices.of(app).hub.shell.value ?: throw IllegalStateException("helper not running")

    override val maxBytes: Int = ShellService.RESCUE_MAX_BYTES

    // Arquivo ausente = sem cópia. Falha de leitura lança: PairingRescue trata como UNAVAILABLE,
    // nunca como "não há cópia". Ajudante mais velho sem o método responde vazio = sem cópia.
    override fun read(timeoutMs: Long): ByteArray? = helper().loadLinkRescue()?.takeIf { it.isNotEmpty() }

    override fun write(bytes: ByteArray) {
        check(helper().saveLinkRescue(bytes)) { "helper did not save the copy" }
    }

    override fun clear() {
        check(helper().clearLinkRescue()) { "helper did not clear the copy" }
    }
}
