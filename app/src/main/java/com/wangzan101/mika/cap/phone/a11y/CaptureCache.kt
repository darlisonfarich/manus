package com.wangzan101.mika.cap.phone.a11y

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

    companion object {
        /** Mesmo teto do veredito checado: um passo inteiro cabe; espera longa reconfere. */
        const val TTL_MS = 1_500L
    }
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
