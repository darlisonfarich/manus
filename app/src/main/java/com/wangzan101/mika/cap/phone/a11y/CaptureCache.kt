package com.wangzan101.mika.cap.phone.a11y

import java.util.concurrent.atomic.AtomicLong

/**
 * Build 79 (velocidade): a política do cache de captura do comando direto.
 *
 * Um toque de macro lia a árvore inteira ~8 vezes (leitura da macro, pré-voo, superfície, bind,
 * juiz — cada um com sua captura completa). A primeira captura checada do passo passa a servir
 * as seguintes enquanto NADA tiver mexido: mesma tela (display), mesma geração de janela, nenhum
 * evento de interface relevante desde a captura, e captura recente. Qualquer evento invalida —
 * é mais estrito que comparar o hash depois (o hash continua guardado como identidade da árvore
 * e alimenta o "antes" da verificação do passo), e dispensa andar a árvore de novo só pra
 * provar que ela não mudou.
 *
 * Só vale no caminho direto (`fastDirect`: comandos phone e macro pelo link/host direto). A tarefa
 * autônoma continua capturando fresco a cada leitura, como sempre. E só captura passiva
 * (peek e bind) usa o cache: a leitura registrada (`snapshot`, a que o modelo recebe como tela
 * nova) continua sempre fresca, com o lateSpill e o relato de abertura de uma vez só intactos.
 *
 * O que o cache NÃO pula: os portões. Quem consome a captura (DirectPhoneReads, juiz de
 * irreversível/senha) continua rodando suas recusas sobre ela; o cache só evita reler a mesma
 * árvore idêntica. Captura instável (mudou durante a leitura) ou com frame preto nunca entra.
 *
 * Vigia confirmada (conserto do crítico, build 79): o carimbo só entra — e só serve — com a
 * vigia de eventos CONFIRMADAMENTE assinada naquela tela ([WatcherGate]). Antes, a vigia nascia
 * num launch assíncrono e a captura guardava o carimbo antes da assinatura existir: mudança sem
 * troca de janela nesse vão não gerava evento nenhum e a captura velha servia como nova. Vale
 * igual na religada após o idle: sem confirmação, nem guarda nem reusa.
 *
 * Build 80 (toque/cache): a prova da 79 era vacuosa em composição — o contador de eventos andava
 * num coletor assíncrono (IO + SharedFlow DROP_OLDEST + notificationTimeout), então tela
 * pré-mudança servia dentro do TTL enquanto o coletor não drenava; e o store carimbava o seq
 * NOVO numa árvore lida ANTES da mudança (TOCTOU). Agora o seq é síncrono no callback
 * ([SyncEventCounter], antes de qualquer retorno/tryEmit), o store só aceita seq/generation de
 * ANTES da leitura com igualdade depois ([storeChecked]), qualquer ação executada limpa o cache
 * (não só a que mudou a tela), e o ponto de escrita confere um hash fresco contra o carimbo
 * ([proofStamp]/[writeVerdict]): divergiu dentro do TTL = `stale_snapshot`, sem gesto.
 */
internal class CaptureCache(private val ttlMs: Long = TTL_MS) {
    /** A identidade da captura guardada: onde, em que geração, com que hash, após qual evento. */
    class Stamp(
        val displayId: Int,
        val generation: Long,
        val hash: Long,
        val eventSeq: Long,
        val atMs: Long,
        /** Carimbo do frame no momento da captura; frame novo pede reconferir o preto. */
        val frameAtNs: Long?,
    )

    @Volatile private var stamp: Stamp? = null

    /**
     * Guarda o carimbo só com a vigia confirmada na tela dele; sem confirmação, recusa e
     * devolve false (quem chama não atualiza a captura guardada junto).
     */
    fun store(stamp: Stamp, watcherConfirmed: Boolean): Boolean {
        if (!watcherConfirmed) return false
        this.stamp = stamp
        return true
    }

    /**
     * Build 80 (TOCTOU): guarda a captura carimbando seq/generation/tela de ANTES da leitura, e
     * só se os três forem os mesmos DEPOIS dela. Antes o store lia seq/generation na hora de
     * guardar: evento que caía durante a leitura (árvore velha, seq novo) nascia carimbado como
     * fresco e servia a tela pré-mudança pelo TTL inteiro. Devolve o carimbo guardado, ou null
     * se algo mexeu durante a leitura ou a vigia não estava confirmada.
     */
    fun storeChecked(
        displayBefore: Int, displayAfter: Int,
        generationBefore: Long, generationAfter: Long,
        hash: Long,
        seqBefore: Long, seqAfter: Long,
        atMs: Long, frameAtNs: Long?,
        watcherConfirmed: Boolean,
    ): Stamp? {
        if (displayBefore != displayAfter || generationBefore != generationAfter || seqBefore != seqAfter) return null
        val checked = Stamp(displayBefore, generationBefore, hash, seqBefore, atMs, frameAtNs)
        return if (store(checked, watcherConfirmed)) checked else null
    }

    fun clear() {
        stamp = null
    }

    fun current(): Stamp? = stamp

    /**
     * A captura guardada ainda é esta tela? [eventSeq] é o contador de eventos relevantes da
     * tela: se andou desde a captura, algo mexeu — mesmo que o hash viesse a dar igual, relê.
     * Sem vigia confirmada agora, também relê: no vão sem assinatura, evento perdido não anda
     * o contador e o carimbo pareceria fresco sem ser.
     */
    fun reusable(
        displayId: Int, generation: Long, eventSeq: Long, nowMs: Long, watcherConfirmed: Boolean,
    ): Stamp? =
        if (!watcherConfirmed) null
        else stamp?.takeIf {
            it.displayId == displayId && it.generation == generation &&
                it.eventSeq == eventSeq && nowMs - it.atMs in 0..ttlMs
        }

    /**
     * Build 80: o carimbo contra o qual o ponto de escrita prova a tela, se ele ainda pode ser a
     * base deste passo — mesma tela e dentro do TTL. Seq/generation NÃO entram aqui de propósito:
     * se um evento andou o seq mas o conteúdo é o mesmo, o hash fresco bate e o gesto segue; se o
     * conteúdo divergiu (com evento, sem evento, ou com o coletor atrasado), é stale. Carimbo
     * velho (fora do TTL) não é base de passo nenhum: sem prova a fazer, o gesto segue como antes
     * (toque por coordenada sem observação prévia continua responsabilidade de quem chamou).
     */
    fun proofStamp(displayId: Int, nowMs: Long): Stamp? =
        stamp?.takeIf { it.displayId == displayId && nowMs - it.atMs in 0..ttlMs }

    /** O veredito da prova independente do ponto de escrita (ver [proofStamp]). */
    enum class WriteVerdict { NoStamp, Match, Stale }

    companion object {
        /** Mesmo teto do veredito checado: um passo inteiro cabe; espera longa reconfere. */
        const val TTL_MS = 1_500L

        /** Hash fresco (andada nova na árvore) contra o carimbo da captura que baseou o passo. */
        fun writeVerdict(stamp: Stamp?, freshHash: Long): WriteVerdict = when {
            stamp == null -> WriteVerdict.NoStamp
            stamp.hash == freshHash -> WriteVerdict.Match
            else -> WriteVerdict.Stale
        }
    }
}

/**
 * Build 80: o contador de eventos relevantes, síncrono no callback de acessibilidade.
 *
 * Antes o seq andava num coletor assíncrono do AndroidScreen (corrotina IO sobre SharedFlow
 * DROP_OLDEST, com notificationTimeout de 50 ms na origem): entre a mudança da tela e o coletor
 * drenar, o cache servia a tela pré-mudança como fresca dentro do TTL — e evento descartado pelo
 * DROP_OLDEST nem andava o contador. Aqui quem incrementa é o próprio `onAccessibilityEvent`,
 * antes do retorno de app negado e de qualquer tryEmit: quando o callback volta, o seq já andou,
 * haja coletor ou não, esteja o app negado ou não. O contador é global (qualquer tela), como a
 * generation de janela: evento na tela do dono invalida conservadoramente, nunca o contrário.
 * Hover/exploração/foco de acessibilidade ([ignoredMask]) e notificação ([excludedType], não é
 * conteúdo da tela) não contam.
 */
internal class SyncEventCounter(private val ignoredMask: Int, private val excludedType: Int) {
    private val seq = AtomicLong(0)

    /** Registra um evento do callback; true se ele contou (relevante). */
    fun onEvent(eventType: Int): Boolean {
        if (eventType == excludedType || eventType and ignoredMask != 0) return false
        seq.incrementAndGet()
        return true
    }

    fun get(): Long = seq.get()
}

/**
 * O portão da vigia de eventos do cache: confirmado só depois que a assinatura existe de
 * verdade. Quem assina (AndroidScreen) abre com [begin] (fecha o portão e ganha um token),
 * assina de forma síncrona (UNDISPATCHED, padrão do withEventClock) e só então [confirm] —
 * captura no vão entre begin e confirm nem guarda nem reusa carimbo. [end] fecha na morte ou
 * no desligamento por idle, antes de cancelar a assinatura, pelo mesmo motivo. Token velho
 * (vigia substituída) não confirma nem fecha a vigia nova.
 */
internal class WatcherGate {
    private var token = 0L
    private var confirmedDisplayId = -1

    /** Vigia nova (primeira, troca de tela ou religada pós-idle): portão fecha até confirmar. */
    @Synchronized fun begin(): Long {
        confirmedDisplayId = -1
        return ++token
    }

    /** Assinatura estabelecida: abre o portão pra esta tela, se o token ainda é o vigente. */
    @Synchronized fun confirm(token: Long, displayId: Int): Boolean {
        if (token != this.token) return false
        confirmedDisplayId = displayId
        return true
    }

    /** Vigia encerrando/morta: fecha o portão, se o token ainda é o vigente. */
    @Synchronized fun end(token: Long): Boolean {
        if (token != this.token) return false
        confirmedDisplayId = -1
        return true
    }

    @Synchronized fun confirmedFor(displayId: Int): Boolean =
        displayId >= 0 && confirmedDisplayId == displayId
}
