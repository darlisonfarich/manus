package com.wangzan101.mika.cap.phone.shell

import java.lang.reflect.InvocationTargetException

/**
 * Build 68 (diagnosis of 06/12): an exception as one line for the link's log ("Copiar registro do link"): its type, its
 * message and the first frames, with a reflection wrapper unwrapped to the exception of the call itself (the helper calls
 * hidden system APIs by reflection, so the real refusal sits inside an InvocationTargetException). Printable ASCII only,
 * with no "|" and no line breaks, so a line in the log can never be forged or split. Local log only: the wire never
 * carries it.
 */
internal object ExceptionLine {
    const val MESSAGE_MAX = 240
    const val FRAMES = 3

    fun of(t: Throwable): String {
        val e = generateSequence(t) { (it as? InvocationTargetException)?.targetException }.last()
        val frames = e.stackTrace.take(FRAMES).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
        val message = e.message?.take(MESSAGE_MAX) ?: "(no message)"
        return clean("${e.javaClass.name}: $message" + if (frames.isEmpty()) "" else " at $frames")
    }

    internal fun clean(text: String): String = text.map { if (it.code in 0x20..0x7E && it != '|') it else ' ' }.joinToString("")
}
