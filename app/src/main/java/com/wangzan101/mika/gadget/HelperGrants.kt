package com.wangzan101.mika.gadget

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.wangzan101.mika.shell.IMikaShell

/**
 * Build 65: instalou do zero, o app tem de sair funcionando. As permissões de execução que o link precisa (Bluetooth para
 * parear, notificações para o serviço em primeiro plano) voltavam negadas a cada instalação limpa e esperavam toques do
 * dono. O ajudante (shell) pode concedê-las (`pm grant`): faz isso quando sobe, UMA VEZ por instalação. Se depois o dono
 * revogar alguma, a escolha dele vale: o ajudante não concede de novo até a próxima instalação.
 */
internal object HelperGrants {
    private const val PREFS = "helper_grants"
    private const val KEY_INSTALL = "install"

    /** As permissões de execução do app que o ajudante concede: as do link e as notificações (Android 13+). */
    fun wanted(): List<String> = GadgetLink.requiredPermissions().toList() +
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()

    /** Puro: as que pedir agora. Nada se esta instalação ([install]) já passou por aqui ([doneForInstall]). */
    fun toGrant(wanted: List<String>, granted: (String) -> Boolean, doneForInstall: Long?, install: Long): List<String> =
        if (doneForInstall == install) emptyList() else wanted.filterNot(granted)

    /** Pede ao ajudante as que faltam e registra no link o que ele concedeu. Fora da thread principal. */
    fun ensure(context: Context, helper: IMikaShell) {
        val app = context.applicationContext
        val install = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).firstInstallTime }.getOrNull() ?: return
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val done = prefs.getLong(KEY_INSTALL, -1L).takeIf { it >= 0 }
        val missing = toGrant(wanted(), { app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }, done, install)
        var allGranted = true
        if (missing.isNotEmpty()) {
            val results = missing.map { permission ->
                val code = runCatching { helper.runCommand("pm grant ${app.packageName} $permission").getInt("exitCode", -1) }.getOrDefault(-1)
                permission.substringAfterLast('.') to (code == 0)
            }
            allGranted = results.all { it.second }
            runCatching { GadgetLink.log("link: helper granted " + results.joinToString { (p, ok) -> if (ok) p else "$p (refused)" }) }
        }
        // Só fica "feito" quando tudo foi concedido (ou já estava): uma recusa do ajudante tenta de novo quando ele voltar.
        if (done != install && allGranted) prefs.edit().putLong(KEY_INSTALL, install).apply()
    }
}
