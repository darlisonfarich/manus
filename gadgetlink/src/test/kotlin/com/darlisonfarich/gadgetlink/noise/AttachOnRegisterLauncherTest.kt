package com.darlisonfarich.gadgetlink.noise

import com.darlisonfarich.gadgetlink.Vm
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Build 78, bug do juiz: noiseHost salvo inválido faz o OkHttpLinkLauncher entregar
 * onEnded(CLOSED) SÍNCRONO, dentro de launch() e antes de ele retornar. A fiação da
 * delegação lia o handle de um lateinit nesse ponto e derrubava o processo
 * (UninitializedPropertyAccessException) em vez da queda graciosa. Estes testes cobrem
 * esse caminho exato — delegate síncrono e o lançador real com host inválido — mais o
 * registro normal (anexa no registro, desanexa na queda).
 */
class AttachOnRegisterLauncherTest {
    private val pairing = PairingRecord("a", "r", "", "", 0, null)
    private val vm = Vm("wss://ignored", "vm-token-123", "Alpha", "vm-id-9", true)

    private class Handle : SessionLauncher.Handle {
        var stopped = false
        override fun stop() { stopped = true }
    }

    private class Events : SessionLauncher.Events {
        val seen = ArrayList<String>()
        override fun onRegistered() { seen += "registered" }
        override fun onEnded(outcome: LinkOutcome, lastedMs: Long) { seen += "ended:$outcome:$lastedMs" }
    }

    /** Delegate que entrega [script] síncrono dentro do launch, antes de retornar o handle. */
    private fun synchronous(script: (SessionLauncher.Events) -> Unit): Pair<AttachOnRegisterLauncher, MutableList<String>> {
        val calls = ArrayList<String>()
        val handle = Handle()
        val launcher = AttachOnRegisterLauncher(
            delegate = object : SessionLauncher {
                override fun launch(vm: Vm, pairing: PairingRecord, events: SessionLauncher.Events): SessionLauncher.Handle {
                    script(events)
                    return handle
                }
            },
            onAttach = { calls += "attach:${it === handle}" },
            onDetach = { calls += "detach:${it === handle}" },
        )
        return launcher to calls
    }

    @Test
    fun anEndDeliveredSynchronouslyInsideLaunchClosesGracefullyWithoutAttachOrDetach() {
        val (launcher, calls) = synchronous { it.onEnded(LinkOutcome.CLOSED, 0) }
        val events = Events()
        val handle = launcher.launch(vm, pairing, events)
        assertEquals("fim repassado a quem chamou", listOf("ended:CLOSED:0"), events.seen)
        assertEquals("nada anexado nem desanexado: o handle ainda não existia", emptyList<String>(), calls)
        handle.stop()
        assertTrue("handle retornado segue utilizável", (handle as Handle).stopped)
    }

    @Test
    fun anInvalidSavedNoiseHostThroughTheRealLauncherClosesGracefullyWithoutCrash() {
        val calls = ArrayList<String>()
        val logs = ArrayList<String>()
        val launcher = AttachOnRegisterLauncher(
            delegate = OkHttpLinkLauncher(
                client = OkHttpClient(),
                device = { DeviceDescription("homelink-abc123", "Celular", "0.1.7") },
                clock = object : LinkClock {
                    override fun nowMs() = 0L
                    override fun wallSeconds() = 0L
                },
                log = { logs += it },
            ),
            onAttach = { calls += "attach" },
            onDetach = { calls += "detach" },
        )
        val events = Events()
        // Host com caminho/consulta: não vira URL, o lançador real entrega CLOSED na hora.
        val handle = launcher.launch(vm, pairing.copy(noiseHost = "evil.com/x?y"), events)
        assertEquals("CLOSED síncrono, já entregue ao retornar", listOf("ended:CLOSED:0"), events.seen)
        assertEquals("delegação nunca anexou a sessão morta", emptyList<String>(), calls)
        assertTrue(logs.toString(), logs.any { it.contains("invalid noise host") })
        handle.stop() // Done: parar a sessão que nunca abriu é seguro
    }

    @Test
    fun registrationAfterLaunchAttachesAndTheEndDetachesTheSameHandle() {
        val handle = Handle()
        val calls = ArrayList<String>()
        lateinit var delegateEvents: SessionLauncher.Events
        val launcher = AttachOnRegisterLauncher(
            delegate = object : SessionLauncher {
                override fun launch(vm: Vm, pairing: PairingRecord, events: SessionLauncher.Events): SessionLauncher.Handle {
                    delegateEvents = events
                    return handle
                }
            },
            onAttach = { calls += "attach:${it === handle}" },
            onDetach = { calls += "detach:${it === handle}" },
        )
        val events = Events()
        assertSame(handle, launcher.launch(vm, pairing, events))
        delegateEvents.onRegistered()
        assertEquals(listOf("attach:true"), calls)
        delegateEvents.onEnded(LinkOutcome.CLOSED, 5_000)
        assertEquals(listOf("attach:true", "detach:true"), calls)
        assertEquals(listOf("registered", "ended:CLOSED:5000"), events.seen)
    }

    @Test
    fun registrationDeliveredSynchronouslyInsideLaunchAttachesOnceTheHandleExists() {
        val (launcher, calls) = synchronous { it.onRegistered() }
        val events = Events()
        launcher.launch(vm, pairing, events)
        assertEquals("anexou uma vez só, com o handle retornado", listOf("attach:true"), calls)
        assertEquals(listOf("registered"), events.seen)
    }

    @Test
    fun aSessionThatRegisteredAndEndedInsideLaunchNeverAttaches() {
        val (launcher, calls) = synchronous {
            it.onRegistered()
            it.onEnded(LinkOutcome.CLOSED, 0)
        }
        val events = Events()
        launcher.launch(vm, pairing, events)
        assertEquals("sessão morta não anexa nem desanexa", emptyList<String>(), calls)
        assertEquals(listOf("registered", "ended:CLOSED:0"), events.seen)
    }
}
