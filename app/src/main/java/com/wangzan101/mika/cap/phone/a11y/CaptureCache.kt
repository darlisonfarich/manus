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

    fun store(stamp: Stamp) {
        this.stamp = stamp
    }

    fun clear() {
        stamp = null
    }

    fun current(): Stamp? = stamp

    /**
     * A captura guardada ainda é esta tela? [eventSeq] é o contador de eventos relevantes da
     * tela: se andou desde a captura, algo mexeu — mesmo que o hash viesse a dar igual, relê.
     */
    fun reusable(displayId: Int, generation: Long, eventSeq: Long, nowMs: Long): Stamp? =
        stamp?.takeIf {
            it.displayId == displayId && it.generation == generation &&
                it.eventSeq == eventSeq && nowMs - it.atMs in 0..ttlMs
        }

    companion object {
        /** Mesmo teto do veredito checado: um passo inteiro cabe; espera longa reconfere. */
        const val TTL_MS = 1_500L
    }
}
