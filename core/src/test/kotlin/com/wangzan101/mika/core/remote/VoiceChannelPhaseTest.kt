package com.wangzan101.mika.core.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceChannelPhaseTest {
    @Test fun noChannelWhenNothingAttached() {
        val phase = VoiceChannelPhase.of(VoiceA2State(connected = false, ready = false))
        assertEquals(VoiceChannelPhase.NO_CHANNEL, phase)
        assertFalse(phase.canUseVoice)
        assertTrue(phase.detail.contains("Homelink online não é canal de voz"))
    }

    @Test fun attachedButNotReadyAwaitsHello() {
        val phase = VoiceChannelPhase.of(VoiceA2State(connected = true, ready = false))
        assertEquals(VoiceChannelPhase.AWAITING_HELLO, phase)
        assertFalse(phase.canUseVoice)
        assertTrue(phase.label.contains("aguardando HELLO"))
    }

    @Test fun readyOnlyAfterHello() {
        val phase = VoiceChannelPhase.of(VoiceA2State(connected = true, ready = true))
        assertEquals(VoiceChannelPhase.READY, phase)
        assertTrue(phase.canUseVoice)
    }

    @Test fun hubTransitionsThroughAllThree() {
        val hub = VoiceA2Hub()
        assertEquals(VoiceChannelPhase.NO_CHANNEL, VoiceChannelPhase.of(hub.state.value))
        assertTrue(hub.attach { _, _ -> })
        assertEquals(VoiceChannelPhase.AWAITING_HELLO, VoiceChannelPhase.of(hub.state.value))
        hub.onText("""{"type":"HELLO","protocol_version":"1"}""")
        assertEquals(VoiceChannelPhase.READY, VoiceChannelPhase.of(hub.state.value))
    }
}
