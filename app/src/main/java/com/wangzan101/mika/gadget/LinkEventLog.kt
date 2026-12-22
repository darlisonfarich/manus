package com.wangzan101.mika.gadget

/**
 * O registro do link sem linhas repetidas (build 65). Depois da reinstalação de 03/12 o par "link: not paired" /
 * "LINK NOT_PAIRED 30 s" a cada 30 s encheu as 100 linhas em 25 minutos e empurrou para fora a única que explicava o
 * problema (o resultado do resgate do pareamento). Agora uma linha igual a uma das últimas [window] não entra de novo:
 * ela ganha um contador e a hora da última vez, no lugar onde apareceu primeiro. Linhas diferentes entram como sempre, até
 * [max]; uma reconexão (mais de [window] linhas distintas) continua legível linha a linha. Thread-safe.
 */
internal class LinkEventLog(private val max: Int, private val window: Int = 4) {
    private class Entry(val firstAt: String, val text: String, var count: Int, var lastAt: String)

    private val entries = ArrayDeque<Entry>()

    @Synchronized
    fun add(at: String, text: String) {
        val recent = entries.subList(maxOf(0, entries.size - window), entries.size).lastOrNull { it.text == text }
        if (recent != null) {
            recent.count++
            recent.lastAt = at
            return
        }
        entries.addLast(Entry(at, text, 1, at))
        while (entries.size > max) entries.removeFirst()
    }

    @Synchronized
    fun lines(): List<String> = entries.map { e ->
        if (e.count == 1) "${e.firstAt} ${e.text}" else "${e.firstAt} ${e.text} (x${e.count}, last ${e.lastAt})"
    }
}
