package com.wangzan101.mika.cap.phone.a11y

import com.wangzan101.mika.cap.phone.display.FrameMath

/**
 * 动作之后等界面稳定再判断有没有变化。只看事件安静不够:反应慢的页面安静时可能还没开始画,
 * 会被误判为没变,模型就会重复点。
 *
 * - 无障碍事件安静 [QUIET_MS] 且控件树变了:立即判为变了,不等画面停(视频、直播的画面永远在动)。
 * - 只有画面变了(自绘界面):还要前后两帧相近,才判为变了,免得把画到一半的过渡当结果。
 * - 判「没变」要事件安静且画面稳定,在此之前一直等到 [CAP_MS]。
 * - 到 [CAP_MS] 时不管事件是否还在来、画面是否还在动,都按当时的状态下结论:
 *   控件树或画面与动作前不同就是变了。事件一直不停的页面(进度条、计时器)也不会让动作卡住超过上限。
 *
 * 只差事件安静时按剩余的安静时间睡,普通页面在最后一个事件之后约 [QUIET_MS] 就能返回。
 * 时钟、等待、取帧都由调用方注入,便于在 JVM 上测。
 *
 * Build 78 (velocidade, comando direto do dono): com [awaitStableChange] `earlyExit`, mudança da
 * árvore PROVADA e estável por [EARLY_STABLE_MS] dispensa os [QUIET_MS] de silêncio — a espera
 * quieta era a maior fatia fixa de cada toque (~400 ms mesmo com a tela já mudada). Só o veredito
 * "mudou" sai cedo; "não mudou" nunca sai cedo (página lenta pode começar a desenhar depois, e
 * sair cedo aí faria o chamador repetir o toque às cegas), e mudança só de frame (interface
 * desenhada à mão) segue a regra clássica. Enquanto a árvore já mudou, nem o frame é amostrado:
 * a prova é o fingerprint da árvore, não a árvore cheia nem a imagem.
 *
 * Build 79 (velocidade): com [awaitStableChange] `awaitEvent`, a espera acorda no evento de
 * acessibilidade em vez de sondar a cada [EARLY_POLL_MS] — a mudança é vista quando acontece,
 * não no próximo poll (até 40 ms de atraso médio por toque, e um hash da árvore por poll à toa).
 * A estabilidade de [EARLY_STABLE_MS] continua sendo exigida do mesmo jeito: evento durante a
 * janela só faz reconferir o fingerprint; se ele for o mesmo, o resto da janela continua correndo,
 * se mudou, a janela recomeça. Sem `awaitEvent` (tarefa autônoma, testes antigos), o poll fica.
 */
internal object ChangeWait {
    const val POLL_MS = 150L
    const val QUIET_MS = 400L
    const val CAP_MS = 2_500L
    private const val MIN_SLEEP_MS = 10L

    /** Build 78: de quanto em quanto tempo a saída cedo confere o fingerprint da árvore. */
    const val EARLY_POLL_MS = 40L

    /** Build 78: fingerprint mudado precisa ficar igual por este tempo pra saída cedo valer. */
    const val EARLY_STABLE_MS = 80L

    /** Build 78: janela em que a saída cedo procura a mudança da árvore a cada [EARLY_POLL_MS]; depois, ritmo clássico. */
    const val EARLY_WINDOW_MS = 400L

    /**
     * Build 79: teto de uma espera por evento sem acordar — rede de segurança pra mudança que não
     * gera evento (a árvore muda calada): o fingerprint é reconferido ao menos a cada isto.
     */
    const val EVENT_SAFETY_MS = 120L

    /**
     * @param frame 当前预览帧的亮度格子,没有画面时为 null(此时只靠控件树和事件安静)
     * @param quietForMs 距最近一次界面事件过了多久
     * @param treeChanged 控件树指纹是否与动作前不同
     * @param beforeFrame 动作前的亮度格子
     * @param earlyExit Build 78: saída cedo com mudança da árvore provada e estável (comando direto)
     * @param treeFingerprint fingerprint atual da árvore; obrigatório pra saída cedo valer
     * @param beforeFingerprint fingerprint da árvore antes da ação
     * @param onDone chamado uma vez no fim com (espera em ms, saiu cedo?) — tempos por passo pro log
     * @param awaitEvent Build 79: espera até [timeoutMs] por um evento de interface; true se um chegou.
     *   A espera acorda no evento e reconfere na hora, em vez de sondar. Null = poll clássico.
     */
    suspend fun awaitStableChange(
        now: () -> Long,
        sleep: suspend (Long) -> Unit,
        frame: () -> IntArray?,
        quietForMs: () -> Long,
        treeChanged: () -> Boolean,
        beforeFrame: IntArray?,
        earlyExit: Boolean = false,
        treeFingerprint: (() -> Long)? = null,
        beforeFingerprint: Long = 0L,
        onDone: ((waitedMs: Long, early: Boolean) -> Unit)? = null,
        awaitEvent: (suspend (timeoutMs: Long) -> Boolean)? = null,
    ): Boolean {
        val start = now()
        val deadline = start + CAP_MS
        val early = earlyExit && treeFingerprint != null
        var prev = frame()
        var wait = if (early) EARLY_POLL_MS else POLL_MS
        var changedFp: Long? = null
        var changedSince = 0L
        var lastCheckAt = start
        fun done(changed: Boolean, earlyOut: Boolean): Boolean {
            onDone?.invoke(now() - start, earlyOut)
            return changed
        }
        while (true) {
            val bounded = minOf(wait, (deadline - now()).coerceAtLeast(0))
            if (awaitEvent != null) {
                // Acorda no evento; o piso de MIN_SLEEP_MS entre conferências evita que uma
                // enxurrada de eventos vire um hash da árvore por evento.
                awaitEvent(bounded)
                val sinceCheck = now() - lastCheckAt
                if (sinceCheck < MIN_SLEEP_MS)
                    sleep(minOf(MIN_SLEEP_MS - sinceCheck, (deadline - now()).coerceAtLeast(0)))
            } else sleep(bounded)
            lastCheckAt = now()
            if (early) {
                val fp = treeFingerprint!!()
                if (fp != beforeFingerprint) {
                    if (fp == changedFp) {
                        if (now() - changedSince >= EARLY_STABLE_MS) return done(true, true)
                    } else {
                        changedFp = fp
                        changedSince = now()
                    }
                    // Árvore já mudou e ainda assentando: só fingerprint, sem amostrar frame.
                    if (now() >= deadline) return done(true, false)
                    // Com evento, dorme o resto da janela de estabilidade (acorda se algo mexer);
                    // sem evento, sonda como antes.
                    wait = if (awaitEvent != null)
                        (EARLY_STABLE_MS - (now() - changedSince)).coerceAtLeast(MIN_SLEEP_MS)
                    else EARLY_POLL_MS
                    continue
                }
                changedFp = null
            }
            val cur = frame()
            val quietFor = quietForMs()
            val quiet = quietFor >= QUIET_MS
            if (quiet && treeChanged()) return done(true, false)
            val stable = if (prev == null || cur == null) prev == null && cur == null else !FrameMath.differs(prev, cur)
            val frameChanged = FrameMath.differs(beforeFrame, cur)
            if (quiet && stable && frameChanged) return done(true, false)
            if (now() >= deadline) return done(frameChanged || treeChanged(), false)
            wait = when {
                early && now() - start < EARLY_WINDOW_MS ->
                    // Com evento, espera o evento (tetos: a rede de segurança e o fim da janela cedo).
                    if (awaitEvent != null) minOf(EVENT_SAFETY_MS, start + EARLY_WINDOW_MS - now())
                        .coerceAtLeast(MIN_SLEEP_MS)
                    else EARLY_POLL_MS
                quiet -> POLL_MS
                else -> minOf(POLL_MS, QUIET_MS - quietFor).coerceAtLeast(MIN_SLEEP_MS)
            }
            prev = cur
        }
    }
}
