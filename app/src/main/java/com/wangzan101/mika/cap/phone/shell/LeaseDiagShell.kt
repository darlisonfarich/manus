package com.wangzan101.mika.cap.phone.shell

import android.os.SystemClock
import com.wangzan101.mika.shell.IMikaShell

/**
 * Adaptador do diagnóstico do VirtualDisplay Lease ([LeaseDiag]) para o ajudante real.
 * Só usa métodos que o IMikaShell já tem — nenhum método novo no AIDL, então ajudante antigo
 * continua compatível. Quem chama cria a tela do agente do jeito normal (AgentDisplay) e decide
 * o gatilho (self-check, comando do link ou uso manual); este arquivo não liga nada sozinho.
 */
internal fun IMikaShell.asLeaseShell(userId: Int = 0): LeaseShell = object : LeaseShell {
    override fun identity(): IntArray = this@asLeaseShell.identity()
    override fun displayTrusted(displayId: Int): Int = this@asLeaseShell.displayTrusted(displayId)
    override fun runCommand(command: String): Pair<Int, String> {
        val bundle = this@asLeaseShell.runCommand(command)
        return bundle.getInt("exitCode", -1) to (bundle.getString("output") ?: "")
    }
    override fun visibleOnMainScreen(packageName: String): Boolean =
        // userId é a cópia do dono (usuário principal, 0): -1 aqui não casaria com nenhuma cópia.
        this@asLeaseShell.visibleOnMainScreen(packageName, userId)
    override fun moveTask(taskId: Int, displayId: Int): Boolean = this@asLeaseShell.moveTask(taskId, displayId)
    override fun displayOfTask(taskId: Int): Int = this@asLeaseShell.displayOfTask(taskId)
    override fun topTaskId(displayId: Int): Int = this@asLeaseShell.topTaskId(displayId)
    override fun packageOfTask(taskId: Int): String? = this@asLeaseShell.packageOfTask(taskId)
    override fun topActivity(displayId: Int): String? = this@asLeaseShell.topActivity(displayId)
    override fun startView(displayId: Int, uri: String, packageName: String): Int =
        this@asLeaseShell.startView(displayId, null, uri, packageName)
    override fun injectKey(displayId: Int, keyCode: Int): Boolean =
        this@asLeaseShell.injectKey(displayId, keyCode)
    override fun finishDisplay(displayId: Int, keep: Array<String>): Map<String, String>? {
        val bundle = this@asLeaseShell.finishDisplay(displayId, keep, emptyArray()) ?: return null
        return mapOf(
            "kept" to (bundle.getStringArray(AppsAfterTask.KEY_KEPT)?.joinToString(",") ?: ""),
            "closed" to (bundle.getStringArray(AppsAfterTask.KEY_CLOSED)?.joinToString(",") ?: ""),
            "note" to (bundle.getString(AppsAfterTask.KEY_NOTE) ?: ""),
        )
    }
}

/** Roda o diagnóstico A→B→C→D na tela [displayId] com o relógio monotônico do aparelho. */
internal fun IMikaShell.leaseDiag(
    displayId: Int,
    packageName: String = "com.whatsapp",
    phone: String? = null,
    repetitions: Int = 3,
    finishWithDisplay: Boolean = false,
): LeaseDiagRunner.Report = LeaseDiagRunner(
    shell = asLeaseShell(),
    clockNanos = { SystemClock.elapsedRealtimeNanos() },
).run(displayId, packageName, phone, repetitions, finishWithDisplay = finishWithDisplay)
