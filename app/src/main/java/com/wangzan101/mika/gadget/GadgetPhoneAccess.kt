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
 * A lógica (migração, setters, conferência do commit) vive no núcleo puro
 * [GadgetPhoneAccessCore], testado em JVM pelo harness em
 * tools/gadget-phone-access-harness. Este objeto é só o adaptador Android: monta o
 * núcleo com o SharedPreferences real, o estado do McpSettings e a evidência de
 * atualização do pacote.
 *
 * Migração sem toque: quem ATUALIZA de uma versão anterior tem os valores atuais do
 * McpSettings semeados uma única vez (marcador link_phone_gate_v1) — o setup do
 * Darlison (MCP ligado + escrita ligada) continua com as mãos ligadas sem tocar em
 * nada. Instalação nova NÃO semeia do MCP: nasce desligada e liga no cartão (B1).
 */
object GadgetPhoneAccess {
    private const val PREFS = "gadget_link"

    private val migrationLock = Any()

    fun controlEnabled(context: Context): Boolean = core(context).controlEnabled()

    fun writesEnabled(context: Context): Boolean = core(context).writesEnabled()

    /** @return true somente se gravou de verdade (a UI só mostra sucesso com true). */
    fun setControlEnabled(context: Context, on: Boolean): Boolean = core(context).setControlEnabled(on)

    /** @return true somente se gravou de verdade (a UI só mostra sucesso com true). */
    fun setWritesEnabled(context: Context, on: Boolean): Boolean = core(context).setWritesEnabled(on)

    /**
     * Build 68: "o agente usa só a cópia" (dono, 05/12). Ligado, uma abertura na janela do agente de um app que tem outra
     * cópia (Apps duplos, perfil de trabalho) usa essa cópia, e a cópia do dono nunca abre na janela do agente (só na tela
     * dele, com target main). Só a UI local grava; leitura falha-fechada para desligado. Ver [com.wangzan101.mika.mcp.DirectPhoneCopyRouting].
     */
    fun agentUsesCopy(context: Context): Boolean =
        runCatching { prefs(context).getBoolean(KEY_AGENT_USES_COPY, false) }.getOrDefault(false)

    /** @return true somente se gravou de verdade. */
    fun setAgentUsesCopy(context: Context, on: Boolean): Boolean =
        runCatching { prefs(context).edit().putBoolean(KEY_AGENT_USES_COPY, on).commit() }.getOrDefault(false)

    /** Pacotes já vistos com outra cópia: sem o ajudante a lista de cópias não é lida, e isso não pode virar "não tem cópia". */
    fun knownCopyPackages(context: Context): Set<String> =
        runCatching { prefs(context).getStringSet(KEY_COPY_PACKAGES, null)?.toSet() }.getOrNull().orEmpty()

    fun rememberCopyPackages(context: Context, packages: Collection<String>) {
        if (packages.isEmpty()) return
        val known = knownCopyPackages(context)
        if (known.containsAll(packages)) return
        runCatching { prefs(context).edit().putStringSet(KEY_COPY_PACKAGES, known + packages).apply() }
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private const val KEY_AGENT_USES_COPY = "link_agent_uses_copy"
    private const val KEY_COPY_PACKAGES = "link_copy_packages"

    private fun core(context: Context): GadgetPhoneAccessCore {
        val app = context.applicationContext
        return GadgetPhoneAccessCore(
            store = PrefsBoolStore(app),
            mcpState = {
                val settings = (app as MikaApp).mcp.settings
                settings.enabled.value to settings.directWritesEnabled.value
            },
            updateEvidence = { isUpdateInstall(app) },
            lock = migrationLock,
        )
    }

    /**
     * Evidência de atualização (B1): o pacote foi instalado antes e atualizado depois
     * (firstInstallTime != lastUpdateTime). Instalação nova tem os dois iguais — e
     * nenhum dado gravado por esta própria versão (link_enabled, pareamento) conta
     * como evidência, porque ela pode ter sido instalada, ligado o MCP e pareado
     * antes da primeira leitura do link. Falha ao ler o pacote = sem evidência
     * (fail-closed: nasce desligado).
     */
    private fun isUpdateInstall(context: Context): Boolean = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        info.firstInstallTime != info.lastUpdateTime
    }.getOrDefault(false)

    /** O [GadgetBoolStore] de produção: o SharedPreferences "gadget_link". */
    private class PrefsBoolStore(private val app: Context) : GadgetBoolStore {
        private fun prefs() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        override fun get(key: String, default: Boolean): Boolean = prefs().getBoolean(key, default)

        override fun contains(key: String): Boolean = prefs().contains(key)

        override fun putAll(values: Map<String, Boolean>): Boolean {
            val editor = prefs().edit()
            for ((key, value) in values) editor.putBoolean(key, value)
            return editor.commit()
        }
    }
}
