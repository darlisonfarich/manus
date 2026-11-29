package com.wangzan101.mika.gadget

import android.content.Context
import com.wangzan101.mika.MikaApp

/**
 * Os interruptores PRÓPRIOS do Gadget Link para os comandos phone.* ("link sem burocracia",
 * desenho de 2026-11-29): controle e escrita do celular pelo link vivem nas preferências
 * "gadget_link" — não mais nos interruptores do servidor MCP ("Conectar um computador"),
 * que mandavam no portão do link sem mencionar o link em lugar nenhum.
 *
 * Só a UI local escreve (cartão Telefone): nenhum comando do link chama os setters.
 * A leitura é fresca a cada chamada (o toque no cartão vale no próximo comando, sem
 * reconectar) e falha-fechado: qualquer exceção na leitura vira "desligado".
 *
 * Migração sem toque: na primeira leitura, os valores atuais do McpSettings são semeados
 * uma única vez (marcador [KEY_GATE_V1]) — quem já tinha o link funcionando continua
 * funcionando depois do update, e daí em diante os dois sistemas são independentes para
 * sempre. Se a leitura do MCP falhar, nada é gravado (nem o marcador) e a próxima
 * leitura tenta de novo.
 */
object GadgetPhoneAccess {
    private const val PREFS = "gadget_link"
    private const val KEY_CONTROL = "link_phone_control"
    private const val KEY_WRITES = "link_phone_writes"
    private const val KEY_GATE_V1 = "link_phone_gate_v1"

    private val migrationLock = Any()

    fun controlEnabled(context: Context): Boolean {
        ensureMigrated(context)
        return read(context, KEY_CONTROL)
    }

    fun writesEnabled(context: Context): Boolean {
        ensureMigrated(context)
        return read(context, KEY_WRITES)
    }

    fun setControlEnabled(context: Context, on: Boolean) {
        ensureMigrated(context)
        write(context, KEY_CONTROL, on)
    }

    fun setWritesEnabled(context: Context, on: Boolean) {
        ensureMigrated(context)
        write(context, KEY_WRITES, on)
    }

    private fun read(context: Context, key: String): Boolean =
        runCatching { prefs(context).getBoolean(key, false) }.getOrDefault(false)

    private fun write(context: Context, key: String, on: Boolean) {
        runCatching { prefs(context).edit().putBoolean(key, on).commit() }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun ensureMigrated(context: Context) {
        val app = context.applicationContext
        synchronized(migrationLock) {
            runCatching {
                val prefs = prefs(app)
                if (prefs.getBoolean(KEY_GATE_V1, false)) return
                val settings = (app as MikaApp).mcp.settings
                prefs.edit()
                    .putBoolean(KEY_CONTROL, settings.enabled.value)
                    .putBoolean(KEY_WRITES, settings.directWritesEnabled.value)
                    .putBoolean(KEY_GATE_V1, true)
                    .commit()
            }
        }
    }
}
