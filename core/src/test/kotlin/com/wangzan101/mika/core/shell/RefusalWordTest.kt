package com.wangzan101.mika.core.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The gadget link's failure line only carries words matching `[a-z_]{1,40}`; every word the build-55
 * diagnostics can emit has to fit that vocabulary or it is silently dropped on the wire.
 */
class RefusalWordTest {

    @Test fun exceptionClassesFoldIntoFixedWords() {
        assertEquals("display_refused_security", RefusalWord.of("display_refused", "SecurityException"))
        assertEquals("display_refused_state", RefusalWord.of("display_refused", "IllegalStateException"))
        assertEquals("display_refused_argument", RefusalWord.of("display_refused", "IllegalArgumentException"))
        assertEquals("display_refused_null", RefusalWord.of("display_refused", "NullPointerException"))
        assertEquals("display_refused_canceled", RefusalWord.of("display_refused", "CanceledException"))
        assertEquals("display_refused_other", RefusalWord.of("display_refused", "RemoteException"))
        assertEquals("display_refused_other", RefusalWord.of("display_refused", null))
        assertEquals("launch_refused_security", RefusalWord.of("launch_refused", "SecurityException"))
        assertEquals("host_failed_other", RefusalWord.of("host_failed", "RuntimeException"))
    }

    @Test fun everyEmittableDiagnosticWordFitsTheLinkVocabulary() {
        val safe = Regex("[a-z_]{1,40}")
        val words = buildList {
            for (prefix in listOf("display_refused", "launch_refused", "host_failed")) {
                for (cls in listOf(
                    "SecurityException", "IllegalStateException", "IllegalArgumentException",
                    "NullPointerException", "CanceledException", "RemoteException", null,
                )) add(RefusalWord.of(prefix, cls))
            }
            add("display_refused_null")
            add("display_create_refused")
            add("display_create_failed")
            add("display_manager_missing")
            add("background_start_permission_off")
            addAll(listOf("full", "reserve", "half"))
            addAll(listOf("create", "launch", "arrive", "session", "host"))
            addAll(listOf("in_app", "helper", "ok", "none"))
        }
        for (word in words) assertTrue("word '$word' must fit the link vocabulary", safe.matches(word))
    }
}
