package com.wangzan101.mika.mcp

import com.wangzan101.mika.cap.phone.shell.VirtualWindowProtection
import com.wangzan101.mika.core.uistate.ScreenSnapshot

/**
 * Build 79 (velocidade): o veredito checado de um passo, reutilizado dentro do passo.
 *
 * Antes, cada toque pagava 4× `virtualWindowProtection` (um processo `dumpsys window --proto`
 * inteiro por vez) e 4× a checagem de "app em uso pelo dono": a leitura da macro (double-peek),
 * o pré-voo, o `checkActionSurface` (double-peek) e o bind — tudo sobre a MESMA tela, a poucos
 * milissegundos de distância. Aqui o primeiro veredito permissivo do passo (proteção Clear/Empty,
 * não em uso, sem recusa de conteúdo) fica guardado com a geração da janela e o fingerprint da
 * árvore que ele aprovou; os próximos só o reusam se a geração for a mesma, o fingerprint da
 * leitura atual for idêntico e o veredito for recente ([TTL_MS]). Qualquer diferença — janela
 * nova, conteúdo mexido, veredito velho — volta pra checagem completa, dumpsys e tudo.
 *
 * Só veredito permissivo entra: recusa nunca é cacheada (tela protegida/senha/em uso sempre é
 * reconferida na hora, e uma recusa que acabou não fica grudada). O que o reuso pula é só o
 * dumpsys e o inUse; as recusas de conteúdo (protegida, campo de senha, frame preto) rodam
 * sempre sobre a leitura atual, cache ou não.
 *
 * Risco residual, dito plainamente: uma janela que vira FLAG_SECURE sem trocar de janela nem de
 * conteúdo, ou o dono pegando o app na tela principal, dentro do [TTL_MS] e com a árvore do
 * agente idêntica, só é vista na próxima checagem completa. Troca de janela (o caminho normal
 * de uma tela segura aparecer) muda a geração e invalida na hora; o toque continua caindo na
 * janela do agente, nunca na do dono.
 */
internal class CheckedVerdictCache(private val ttlMs: Long = TTL_MS) {
    class Entry(val generation: Long, val fingerprint: Long, val protection: VirtualWindowProtection, val atMs: Long)

    // Build 89 (5 windows): one entry PER display — alternating windows no longer evict
    // each other's verdict (single entry meant every switch paid a full dumpsys).
    private val entries = java.util.concurrent.ConcurrentHashMap<Int, Entry>()

    /** O veredito guardado, se ainda vale pra [generation] em [nowMs]; senão null (checar tudo). */
    fun lookup(generation: Long, nowMs: Long, displayId: Int = -1): Entry? =
        entries[displayId]?.takeIf { it.generation == generation && nowMs - it.atMs in 0..ttlMs }

    fun store(generation: Long, fingerprint: Long, protection: VirtualWindowProtection, nowMs: Long, displayId: Int = -1) {
        entries[displayId] = Entry(generation, fingerprint, protection, nowMs)
        // Bound: drop expired, then oldest beyond a handful of displays. Secure gate is
        // untouched: only permissive verdicts are ever stored (see class doc).
        entries.entries.removeIf { nowMs - it.value.atMs > ttlMs }
        while (entries.size > MAX_DISPLAYS) entries.minByOrNull { it.value.atMs }?.let { entries.remove(it.key) } ?: break
    }

    fun clear() {
        entries.clear()
    }

    companion object {
        /**
         * Quanto um veredito permissivo pode ser reusado. Um passo de macro (ler → achar → tocar)
         * roda bem dentro disto; uma espera (`wait_ms`, poll de `wait_text`) estoura e reconfere —
         * no poll, o dumpsys cai de 1×/200 ms pra no máximo 1×/TTL.
         */
        const val TTL_MS = 1_500L
        const val MAX_DISPLAYS = 8

        /**
         * Fingerprint do que o veredito aprovou: pacote, flags de recusa e os elementos (ref,
         * papel, nome, limites, id, interatividade, foco, segredo, estados) mais a forma das
         * janelas. Sem o snapshotId (cada leitura tem o seu) e sem `opened` (relato de uma vez
         * só, não é o que a tela mostra — mesmo critério do fingerprint do host).
         */
        fun fingerprint(snapshot: ScreenSnapshot): Long {
            var hash = FNV_OFFSET
            fun mix(value: Any?) {
                val text = value?.toString() ?: return
                for (c in text) {
                    hash = hash xor c.code.toLong()
                    hash *= FNV_PRIME
                }
                hash = hash xor 0x2cL
                hash *= FNV_PRIME
            }
            mix(snapshot.packageName)
            mix(snapshot.protected)
            mix(snapshot.hasWindow)
            mix(snapshot.unreadableApp)
            mix(snapshot.captureError)
            mix(snapshot.width)
            mix(snapshot.height)
            for (e in snapshot.elements) {
                mix(e.ref); mix(e.role); mix(e.name); mix(e.bounds); mix(e.resourceId)
                mix(e.clickable); mix(e.editable); mix(e.scrollable); mix(e.focused)
                mix(e.secret); mix(e.hint); mix(e.placeholder); mix(e.states.sorted())
            }
            for (w in snapshot.windows) {
                mix(w.type); mix(w.layer); mix(w.packageName); mix(w.active); mix(w.focused)
                mix(w.nodes.size)
            }
            return hash
        }

        private const val FNV_OFFSET = -3750763034362895579L // 0xcbf29ce484222325
        private const val FNV_PRIME = 1099511628211L // 0x100000001b3
    }
}

/**
 * Build 79: os tempos por trecho de um passo, acumulados pra UMA linha no log do link.
 *
 * O log do link é curto de propósito; em vez de uma linha por checagem, cada trecho soma aqui
 * (proteção/dumpsys, captura, inUse, pré-voo, bind, fsync, execução) com os contadores de
 * quantas vezes cada um rodou de verdade, e o host drena no fim do passo. Só números e nomes
 * de trecho — nunca conteúdo de tela.
 */
internal class StepTiming(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val segments = LinkedHashMap<String, Long>()
    private val counts = LinkedHashMap<String, Int>()
    private var startedAtMs = 0L

    @Synchronized
    fun add(segment: String, ms: Long) {
        if (segments.isEmpty() && counts.isEmpty()) startedAtMs = nowMs()
        segments[segment] = (segments[segment] ?: 0L) + ms
        counts[segment] = (counts[segment] ?: 0) + 1
    }

    /** Mede [block] e soma no trecho [segment]. */
    suspend fun <T> measure(segment: String, block: suspend () -> T): T {
        val start = nowMs()
        try {
            return block()
        } finally {
            add(segment, nowMs() - start)
        }
    }

    fun <T> measureSync(segment: String, block: () -> T): T {
        val start = nowMs()
        try {
            return block()
        } finally {
            add(segment, nowMs() - start)
        }
    }

    /** Há trechos esperando drenagem, e o mais velho é de [ageMs] atrás ou menos. */
    @Synchronized
    fun pendingWithin(ageMs: Long): Boolean =
        segments.isNotEmpty() && nowMs() - startedAtMs <= ageMs

    @Synchronized
    fun isEmpty(): Boolean = segments.isEmpty()

    /**
     * A linha do passo e limpa o balde: `step-timing cmd=phone_tap protection_ms=..x1 peek_ms=..x3 …`.
     * O `xN` é quantas vezes o trecho rodou — é ele que prova o "4 dumpsys viraram 1".
     */
    @Synchronized
    fun drain(command: String): String? {
        if (segments.isEmpty()) return null
        val parts = segments.entries.joinToString(" ") { (segment, ms) -> "${segment}_ms=${ms}x${counts[segment] ?: 1}" }
        segments.clear()
        counts.clear()
        return "step-timing cmd=$command $parts"
    }
}
