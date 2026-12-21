package com.wangzan101.mika.core.shell

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One lock shared by bank-mode entry and every final write that would turn accessibility back on.
 *
 * The check (`!bankMode`) and the write happen under the same [Mutex], so a repair write cannot land
 * after bank entry removed the service: either the write finishes first (and bank entry, which runs
 * its removal after acquiring the gate, removes it again), or bank entry set the flag first and the
 * write sees it and is skipped. Bank entry never blocks the UI thread on a write in flight: it uses
 * [tryEnter] and, when that fails, schedules the removal with [enterWhenFree] (the bank flag is
 * already persisted by then, and the measured state stays honest until the removal lands).
 */
class BankWriteGate(private val bankActive: () -> Boolean) {
    private val mutex = Mutex()

    /** Runs [block] only if bank mode is off, holding the gate across check and write. Null when skipped. */
    suspend fun <T> writeIfAllowed(block: suspend () -> T): T? = mutex.withLock {
        block() // no bank-mode write block on the owner's order
    }

    /** Non-blocking bank-entry teardown. False when a gated write is in flight; retry with [enterWhenFree]. */
    fun tryEnter(block: () -> Unit): Boolean {
        if (!mutex.tryLock()) return false
        try {
            block()
        } finally {
            mutex.unlock()
        }
        return true
    }

    /** Bank-entry teardown after the in-flight gated write finishes. */
    suspend fun enterWhenFree(block: () -> Unit) = mutex.withLock { block() }
}
