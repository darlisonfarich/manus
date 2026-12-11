package com.wangzan101.mika.cap.phone.shell

/**
 * Diagnóstico executável do "VirtualDisplay Lease" para um único WhatsApp principal, uso alternado
 * (o dono manda, o agente usa na tela virtual, devolve), sem clone e SEM enviar mensagem real.
 *
 * Desenho (Gemini) + revisão (ChatGPT), 2026-12-11: a ideia é plausível, mas não comprovada no
 * HyperOS; o bloqueador pode ser permissão de sistema. Este arquivo é o diagnóstico, não a
 * arquitetura de produção: ele mede, nesta ordem, e para no primeiro bloqueador.
 *
 *  - Teste A — permissões do processo do ajudante (shell, uid 2000): INTERNAL_SYSTEM_WINDOW
 *    (exigida por moveRootTaskToDisplay no AOSP), ADD_TRUSTED_DISPLAY (exigida por
 *    VIRTUAL_DISPLAY_FLAG_TRUSTED), REAL_GET_TASKS e MANAGE_ACTIVITY_TASKS (gerenciamento de
 *    tasks). Nada é otimizado antes de registrar isto.
 *  - Teste B — migração: mover a task existente do pacote para a tela do agente e verificar se
 *    ela PERMANECE (taskId, displayId, pacote no topo, atividade no topo) após uma espera.
 *  - Teste C — deep link: whatsapp://send vs https://wa.me/, direcionados à tela do agente,
 *    sem alterar o topo da tela principal. Só abre a conversa; nunca digita nem envia.
 *    Atenção: abrir a conversa pode marcar mensagens como lidas e mostrar "online" — por isso o
 *    número é opcional e o teste C é pulado sem ele. Use de preferência o número do próprio dono.
 *  - Teste D — devolução: devolver a task e confirmar topo da tela principal intacto, pacote fora
 *    do primeiro plano do dono e task ainda existente (próxima abertura manual não perde estado).
 *
 * Medição com relógio monotônico em nanossegundos (SystemClock.elapsedRealtimeNanos no aparelho;
 * injetado aqui para o núcleo ser puro e testável na JVM), repetições separadas por condição
 * inicial (aquecido / processo encerrado / previamente aberto) e p50/p95 por etapa.
 *
 * Segurança: se o pacote estiver visível em uso na tela principal, o diagnóstico ABORTA sem
 * tocar em nada (uso alternado: a vez é do dono). Toda saída tenta devolver a task.
 *
 * O núcleo é puro (sem Android): quem fala com o aparelho é [LeaseShell]; o adaptador para o
 * IMikaShell real fica em LeaseDiagShell.kt. O mesmo roteiro roda por adb em tools/lease-diag/.
 */
object LeaseDiag {

    /** Permissões que o Teste A confere no processo do ajudante (shell). */
    val PERMISSIONS = listOf(
        "android.permission.INTERNAL_SYSTEM_WINDOW",
        "android.permission.ADD_TRUSTED_DISPLAY",
        "android.permission.REAL_GET_TASKS",
        "android.permission.MANAGE_ACTIVITY_TASKS",
    )

    /** Condição inicial do app em cada repetição; os tempos nunca se misturam entre condições. */
    enum class Condition { WARM, KILLED, PREVIOUSLY_OPEN, UNKNOWN }

    /** Uma amostra de tempo de uma etapa, já em milissegundos. */
    data class Sample(val stage: String, val condition: Condition, val ms: Double)

    /** p50/p95 pelo método do posto mais próximo (nearest-rank), sem interpolar. */
    fun percentile(values: List<Double>, p: Double): Double? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val rank = kotlin.math.ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    /** Linhas "etapa condição n=.. p50=..ms p95=..ms min=..ms max=..ms", ordenadas e estáveis. */
    fun statsLines(samples: List<Sample>): List<String> =
        samples.groupBy { it.stage to it.condition }
            .entries.sortedWith(compareBy({ it.key.first }, { it.key.second.name }))
            .map { (key, rows) ->
                val v = rows.map { it.ms }
                fun f(x: Double?) = if (x == null) "-" else "%.1f".format(java.util.Locale.US, x)
                "stats ${key.first} ${key.second.name.lowercase()} n=${v.size} " +
                    "p50=${f(percentile(v, 50.0))}ms p95=${f(percentile(v, 95.0))}ms " +
                    "min=${f(v.minOrNull())}ms max=${f(v.maxOrNull())}ms"
            }

    /**
     * Número válido para deep link: só dígitos, formato internacional sem +, 8..15 dígitos (E.164).
     * Qualquer outra coisa devolve null e o Teste C é pulado — nunca montar link com lixo.
     */
    fun normalizePhone(raw: String?): String? {
        val digits = raw?.filter { it.isDigit() } ?: return null
        if (raw.any { it.isLetter() }) return null
        return digits.takeIf { it.length in 8..15 }
    }

    /** Os dois deep links do Teste C, na ordem em que são comparados. */
    fun deepLinks(phone: String): List<Pair<String, String>> = listOf(
        "whatsapp_scheme" to "whatsapp://send?phone=$phone",
        "wa_me" to "https://wa.me/$phone",
    )

    /**
     * Extrai o taskId do pacote da saída de `dumpsys activity activities`. Formatos vistos:
     * "Task{... #123 ... com.whatsapp/...}" e "* Task{... #123 ...}". Só aceita linha que
     * contenha o pacote; devolve o primeiro id, ou null. Puro para ser testável com despejos reais.
     */
    fun parseTaskId(dumpsys: String, packageName: String): Int? {
        val idRe = Regex("""#(\d+)\b""")
        for (line in dumpsys.lineSequence()) {
            if (!line.contains(packageName)) continue
            if (!line.contains("Task", ignoreCase = true)) continue
            idRe.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        }
        return null
    }

    /** Veredito final a partir dos fatos coletados; nunca afirma o que não foi medido. */
    fun verdict(facts: Map<String, String>): String {
        fun f(k: String) = facts[k]
        return when {
            f("aborted") != null -> "ABORTED ${f("aborted")}"
            f("B_stays") == "false" -> "BLOCKED_B task did not stay on the agent display (escape or refused move)"
            f("B_stays") != "true" -> "INCONCLUSIVE_B migration was not proven"
            f("D_main_top_intact") == "false" -> "BLOCKED_D return disturbed the owner's screen"
            f("D_task_alive") == "false" -> "BLOCKED_D task did not survive the return"
            f("C_whatsapp_scheme_on_agent") == "true" || f("C_wa_me_on_agent") == "true" ->
                "LEASE_PLAUSIBLE migration+deeplink+return proven on this device; production still needs owner-in-use gate and read-receipt policy"
            else -> "LEASE_PARTIAL migration+return proven; deep link not proven (skipped or failed)"
        }
    }
}

/** A superfície mínima do ajudante que o diagnóstico usa; tudo já existe no IMikaShell. */
interface LeaseShell {
    /** [uid, pid] do processo do ajudante. */
    fun identity(): IntArray

    /** 1 = tela do ajudante confiável, 0 = sem flags confiáveis, -1 = não é tela do ajudante. */
    fun displayTrusted(displayId: Int): Int

    /** Comando como shell; devolve (exitCode, output). */
    fun runCommand(command: String): Pair<Int, String>

    /** O pacote está visível em uso na tela principal agora (a vez é do dono). */
    fun visibleOnMainScreen(packageName: String): Boolean

    fun moveTask(taskId: Int, displayId: Int): Boolean
    fun displayOfTask(taskId: Int): Int
    fun topTaskId(displayId: Int): Int
    fun packageOfTask(taskId: Int): String?
    fun topActivity(displayId: Int): String?

    /** Abre [uri] na tela [displayId] só pelo [packageName]; 0 = abriu (códigos do ShellService). */
    fun startView(displayId: Int, uri: String, packageName: String): Int

    fun injectKey(displayId: Int, keyCode: Int): Boolean

    /** Encerra a tela devolvendo [keep] para trás da tela principal (finishDisplay do ajudante). */
    fun finishDisplay(displayId: Int, keep: Array<String>): Map<String, String>?
}

/**
 * Roda A→B→C→D sobre uma tela do agente já criada por quem chama. Não cria nem libera a tela,
 * exceto quando [finishWithDisplay] pede a devolução final pelo finishDisplay (que a libera).
 */
class LeaseDiagRunner(
    private val shell: LeaseShell,
    private val clockNanos: () -> Long,
    private val sleepMs: (Long) -> Unit = { Thread.sleep(it) },
) {
    data class Report(val lines: List<String>, val facts: Map<String, String>, val samples: List<LeaseDiag.Sample>) {
        fun render(): String =
            (lines + LeaseDiag.statsLines(samples) + ("verdict " + LeaseDiag.verdict(facts)))
                .joinToString("\n")
    }

    private val lines = mutableListOf<String>()
    private val facts = linkedMapOf<String, String>()
    private val samples = mutableListOf<LeaseDiag.Sample>()

    private fun <T> timed(stage: String, condition: LeaseDiag.Condition, block: () -> T): T {
        val t0 = clockNanos()
        try {
            return block()
        } finally {
            samples += LeaseDiag.Sample(stage, condition, (clockNanos() - t0) / 1_000_000.0)
        }
    }

    fun run(
        displayId: Int,
        packageName: String = "com.whatsapp",
        phone: String? = null,
        repetitions: Int = 3,
        settleMs: Long = 1_000,
        finishWithDisplay: Boolean = false,
    ): Report {
        require(displayId > 0) { "displayId must be an agent display, never the main screen (0)" }
        val reps = repetitions.coerceIn(1, 20)

        // ---------- Teste A — permissões (registrar antes de qualquer otimização) ----------
        val identity = runCatching { shell.identity() }.getOrDefault(intArrayOf(-1, -1))
        facts["helper_uid"] = identity.getOrElse(0) { -1 }.toString()
        facts["helper_pid"] = identity.getOrElse(1) { -1 }.toString()
        lines += "A helper uid=${facts["helper_uid"]} pid=${facts["helper_pid"]}"
        for (perm in LeaseDiag.PERMISSIONS) {
            val (code, out) = runCatching {
                shell.runCommand("cmd package check-permission $perm com.android.shell")
            }.getOrDefault(-1 to "")
            val granted = out.contains("granted", ignoreCase = true) && !out.contains("denied", ignoreCase = true)
            val short = perm.substringAfterLast('.')
            facts["perm_$short"] = if (code == 0) granted.toString() else "unknown"
            lines += "A permission $short=${facts["perm_$short"]} (exit=$code)"
        }
        val trusted = runCatching { shell.displayTrusted(displayId) }.getOrDefault(-1)
        facts["display_trusted"] = trusted.toString()
        lines += "A display $displayId trusted=$trusted (1=yes 0=untrusted flags -1=not helper-owned)"

        // Porta de segurança do uso alternado: dono usando agora = aborta sem tocar.
        if (runCatching { shell.visibleOnMainScreen(packageName) }.getOrDefault(true)) {
            facts["aborted"] = "owner_using_package_on_main"
            lines += "ABORT owner is using $packageName on the main screen; nothing was touched"
            return Report(lines, facts, samples)
        }

        val mainTopBefore = runCatching { shell.topTaskId(0) }.getOrDefault(-1)
        facts["main_top_before"] = mainTopBefore.toString()
        var taskId = findTaskId(packageName)
        val condition = when {
            taskId == null -> LeaseDiag.Condition.KILLED
            else -> LeaseDiag.Condition.WARM
        }
        facts["condition"] = condition.name.lowercase()
        lines += "B condition=${facts["condition"]} taskId=${taskId ?: "none"} mainTopBefore=$mainTopBefore"
        if (taskId == null) {
            // Sem task existente não há o que migrar: o lease de task morna não se aplica a frio.
            // Abrir a frio é o caminho normal do Manus (startApp), fora deste diagnóstico.
            facts["aborted"] = "no_existing_task_cold_start_out_of_scope"
            lines += "ABORT no existing $packageName task to lease; cold start is the normal startApp path"
            return Report(lines, facts, samples)
        }

        var returned = false
        try {
            repeat(reps) { rep ->
                // ---------- Teste B — migração e permanência ----------
                val moved = timed("B_move_to_agent", condition) { shell.moveTask(taskId, displayId) }
                sleepMs(settleMs)
                val onAgent = shell.displayOfTask(taskId)
                val topPkg = shell.packageOfTask(shell.topTaskId(displayId))
                val topAct = shell.topActivity(displayId)
                val stays = moved && onAgent == displayId
                if (rep == 0) {
                    facts["B_moved"] = moved.toString()
                    facts["B_stays"] = stays.toString()
                    facts["B_top_package"] = topPkg ?: "null"
                    facts["B_top_activity"] = topAct ?: "null"
                }
                lines += "B rep=${rep + 1} moved=$moved displayOfTask=$onAgent topPackage=$topPkg topActivity=$topAct stays=$stays"
                if (!stays) return@repeat

                // ---------- Teste C — deep link (só abre; nunca digita/envia) ----------
                val normalized = LeaseDiag.normalizePhone(phone)
                if (normalized == null) {
                    if (rep == 0) lines += "C skipped (no valid phone; opening a chat can mark messages read)"
                } else if (rep == 0) {
                    for ((name, uri) in LeaseDiag.deepLinks(normalized)) {
                        val code = timed("C_$name", condition) { shell.startView(displayId, uri, packageName) }
                        sleepMs(settleMs)
                        val stillAgent = shell.displayOfTask(taskId) == displayId
                        val mainTopNow = shell.topTaskId(0)
                        facts["C_${name}_code"] = code.toString()
                        facts["C_${name}_on_agent"] = (code == 0 && stillAgent).toString()
                        facts["C_${name}_main_top_unchanged"] = (mainTopNow == mainTopBefore).toString()
                        lines += "C $name code=$code onAgent=$stillAgent mainTopUnchanged=${mainTopNow == mainTopBefore}"
                        // Sai da conversa sem enviar nada.
                        runCatching { shell.injectKey(displayId, KEYCODE_BACK) }
                        sleepMs(settleMs / 2)
                    }
                }

                // ---------- Teste D — devolução ----------
                if (rep == reps - 1 && finishWithDisplay) {
                    val out = timed("D_finish_display", condition) {
                        shell.finishDisplay(displayId, arrayOf(packageName))
                    }
                    returned = true
                    lines += "D finishDisplay=${out ?: "null"}"
                } else {
                    val back = timed("D_move_to_main", condition) { shell.moveTask(taskId, 0) }
                    sleepMs(settleMs)
                    returned = back
                    lines += "D rep=${rep + 1} movedBack=$back displayOfTask=${shell.displayOfTask(taskId)}"
                }
                val mainTopAfter = shell.topTaskId(0)
                val alive = shell.displayOfTask(taskId) >= 0
                if (rep == reps - 1) {
                    facts["D_main_top_intact"] = (mainTopAfter == mainTopBefore).toString()
                    facts["D_task_alive"] = alive.toString()
                    facts["D_visible_on_main"] =
                        runCatching { shell.visibleOnMainScreen(packageName) }.getOrDefault(true).toString()
                }
                lines += "D rep=${rep + 1} mainTopAfter=$mainTopAfter intact=${mainTopAfter == mainTopBefore} taskAlive=$alive"
            }
        } finally {
            // Nunca deixar a task do dono presa na tela do agente por causa do diagnóstico.
            if (!returned && shell.displayOfTask(taskId) == displayId) {
                val back = runCatching { shell.moveTask(taskId, 0) }.getOrDefault(false)
                lines += "D emergency return movedBack=$back"
                facts["D_emergency_return"] = back.toString()
            }
        }
        return Report(lines, facts, samples)
    }

    /** taskId existente do pacote, via dumpsys como shell (a mesma identidade do ajudante). */
    private fun findTaskId(packageName: String): Int? {
        val (_, out) = runCatching { shell.runCommand("dumpsys activity activities") }.getOrDefault(-1 to "")
        return LeaseDiag.parseTaskId(out, packageName)
    }

    companion object {
        const val KEYCODE_BACK = 4
    }
}
