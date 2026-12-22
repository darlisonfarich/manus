package com.wangzan101.mika.gadget

import android.content.Context

/**
 * Interruptores locais do Gadget Link (adaptador fino, migração 2026-12-22).
 *
 * Só a UI local escreve; nenhum comando do link chama os setters. Leitura fresca a
 * cada chamada e fail-closed: exceção ao ler = desligado/negado. Sem dependência do
 * servidor MCP nem de versões de app (rotas do código antigo que não existem no
 * candidato): controle/escrita nascem DESLIGADOS (fail-closed) e só o dono liga nos
 * interruptores visíveis da Diagnostics (GadgetLinkControls);
 * [quitRequested] e o link desligado negam tudo no portão (ver GadgetLinkCommands.gate).
 */
object GadgetPhoneAccess {
    private const val PREFS = "gadget_link"
    private const val KEY_CONTROL = "link_phone_control"
    private const val KEY_WRITES = "link_phone_writes"
    private const val KEY_QUIT = "link_quit_requested"

    fun controlEnabled(context: Context): Boolean = read(context, KEY_CONTROL, default = false)
    fun writesEnabled(context: Context): Boolean = read(context, KEY_WRITES, default = false)

    /** "Sair totalmente": enquanto true, o portão nega qualquer comando (inclusive linktest.*). */
    fun quitRequested(context: Context): Boolean = read(context, KEY_QUIT, default = false)

    /** @return true somente se gravou de verdade (a UI só mostra sucesso com true). */
    fun setControlEnabled(context: Context, on: Boolean): Boolean = write(context, KEY_CONTROL, on)
    fun setWritesEnabled(context: Context, on: Boolean): Boolean = write(context, KEY_WRITES, on)
    fun setQuitRequested(context: Context, on: Boolean): Boolean = write(context, KEY_QUIT, on)

    private fun read(context: Context, key: String, default: Boolean): Boolean = runCatching {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(key, default)
    }.getOrDefault(false)

    private fun write(context: Context, key: String, on: Boolean): Boolean = runCatching {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(key, on).commit()
    }.getOrDefault(false)
}
