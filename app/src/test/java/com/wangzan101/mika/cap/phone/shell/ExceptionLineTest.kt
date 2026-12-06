package com.wangzan101.mika.cap.phone.shell

import java.lang.reflect.InvocationTargetException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExceptionLineTest {
    @Test fun unwrapsReflectionAndNamesTypeMessageAndFrames() {
        val inner = SecurityException("Permission Denial: starting Intent from uid 2000\nnot allowed | here")
        val line = ExceptionLine.of(InvocationTargetException(inner))
        assertTrue(line, line.startsWith("java.lang.SecurityException: Permission Denial: starting Intent from uid 2000"))
        assertTrue(line, " at ExceptionLineTest.unwrapsReflectionAndNamesTypeMessageAndFrames:" in line)
        // One line, and no "|": it can never forge or split a line of the log.
        assertFalse(line, '\n' in line)
        assertFalse(line, '|' in line)
    }

    @Test fun aMessagelessExceptionStillSaysSoAndLongMessagesAreCut() {
        assertTrue(ExceptionLine.of(IllegalStateException()).startsWith("java.lang.IllegalStateException: (no message)"))
        val long = ExceptionLine.of(RuntimeException("x".repeat(1_000)))
        assertTrue(long, long.contains("x".repeat(ExceptionLine.MESSAGE_MAX)) && !long.contains("x".repeat(ExceptionLine.MESSAGE_MAX + 1)))
    }
}
