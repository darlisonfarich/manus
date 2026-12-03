package com.wangzan101.mika.gadget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkEventLogTest {
    @Test fun theNotPairedPairEveryThirtySecondsStaysTwoLines() {
        // O Diagnóstico de 03/12: 53 voltas do par "not paired" encheram as 100 linhas e apagaram o resgate.
        val log = LinkEventLog(max = 100)
        log.add("13:20:36", "link: rescue no_copy")
        for (i in 0 until 53) {
            val at = "13:%02d:%02d".format(33 + (i * 30) / 60, (22 + i * 30) % 60)
            log.add(at, "link: not paired")
            log.add(at, "LINK NOT_PAIRED 30 s")
        }
        val lines = log.lines()
        assertEquals(3, lines.size)
        assertEquals("13:20:36 link: rescue no_copy", lines[0])
        assertTrue(lines[1], lines[1].startsWith("13:33:22 link: not paired (x53, last "))
        assertTrue(lines[2], lines[2].startsWith("13:33:22 LINK NOT_PAIRED 30 s (x53, last "))
    }

    @Test fun aReconnectionStaysReadableLineByLine() {
        val log = LinkEventLog(max = 100)
        val cycle = listOf("LINK FETCHING_VMS", "LINK CONNECTING vm", "link: connecting to vm", "link: Noise session established",
            "link: registered with the Muse", "LINK REGISTERED")
        repeat(2) { cycle.forEach { line -> log.add("10:00:00", line) } }
        assertEquals(12, log.lines().size)
    }

    @Test fun theOldestLinesLeaveWhenTheLogIsFull() {
        val log = LinkEventLog(max = 3)
        listOf("a", "b", "c", "d").forEach { log.add("t", it) }
        assertEquals(listOf("t b", "t c", "t d"), log.lines())
    }
}
