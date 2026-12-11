package com.wangzan101.mika.core.shell

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BankWriteGateTest {
    @Test
    fun writeIsSkippedWhenBankActive() = runTest {
        var bank = true
        val gate = BankWriteGate { bank }
        var wrote = false
        assertNull(gate.writeIfAllowed { wrote = true })
        assertEquals(false, wrote)
        bank = false
        assertEquals("done", gate.writeIfAllowed { wrote = true; "done" })
        assertEquals(true, wrote)
    }

    @Test
    fun bankEntryRemovalLandsAfterInFlightWrite() = runTest {
        var bank = false
        val gate = BankWriteGate { bank }
        val order = mutableListOf<String>()
        // Repair final write in flight, holding the gate.
        val write = async {
            gate.writeIfAllowed {
                delay(5_000)
                order += "write"
            }
        }
        runCurrent()
        // Bank entry: flag first, removal cannot interleave with the write.
        bank = true
        assertEquals(false, gate.tryEnter { order += "remove" })
        val removal = launch {
            gate.enterWhenFree {
                if (bank) order += "remove"
            }
        }
        advanceTimeBy(5_001)
        write.await()
        removal.join()
        assertEquals(listOf("write", "remove"), order)
        // And a later repair write is skipped outright.
        assertNull(gate.writeIfAllowed { order += "write2" })
        assertEquals(listOf("write", "remove"), order)
    }
}
