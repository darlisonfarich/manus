package com.wangzan101.mika.gadget

import com.darlisonfarich.gadgetlink.commands.CommandCatalog
import com.darlisonfarich.gadgetlink.commands.CommandException
import com.darlisonfarich.gadgetlink.commands.ErrorCode
import com.darlisonfarich.gadgetlink.commands.NowPlaying
import com.wangzan101.mika.cap.phone.shell.VirtualWindowProtection
import com.wangzan101.mika.core.access.AppAccessPolicy
import com.wangzan101.mika.core.access.AppAccessState
import com.wangzan101.mika.core.uistate.AppAccessScreenPort
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import com.wangzan101.mika.core.uistate.UiTreeNode
import com.wangzan101.mika.core.uistate.UiWindowTree
import com.wangzan101.mika.mcp.DirectPhoneReads
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/**
 * phone.now_playing (build 70) no app: catálogo, privacidade do AppAccess, sem fonte não inventa none,
 * ajudante antigo sem tempos, e o fallback com um único peek checado. Sem NotificationListenerService:
 * a rota é a sessão de mídia do ajudante shell (transação 55).
 */
class GadgetNowPlayingTest {

    private fun raw(
        packages: List<String>,
        states: List<Int>,
        titles: List<String?>? = null,
        artists: List<String?>? = null,
        positions: List<Long>? = null,
        durations: List<Long>? = null,
        updatedAts: List<Long>? = null,
        speeds: List<Float>? = null,
    ) = GadgetNowPlaying.RawSessions(packages, states, titles, artists, positions, durations, updatedAts, speeds)

    @Test fun catalogAnnouncesNowPlayingAsLightRead() {
        val catalog = CommandCatalog.museManus(
            emptyList(),
            extraCommands = listOf(NowPlaying.spec(reader = { NowPlaying.Reading.none("no_media_session") }, replayScope = { "scope" })),
        )
        val spec = catalog.find("phone.now_playing")!!
        assertTrue(spec.implemented)
        assertFalse(spec.writes)
        assertTrue(spec.immediate)
        assertEquals(5_000L, spec.timeoutMs)
        assertTrue(spec.required.isEmpty() && spec.optional.isEmpty())
        assertTrue(catalog.announced.any { it.name == "phone.now_playing" })
        // Sem permissão nova no manifesto: nada de listener de notificações.
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertFalse(manifest.contains("BIND_NOTIFICATION_LISTENER_SERVICE"))
        assertFalse(manifest.contains("NotificationListener"))
    }

    @Test fun blockedSelectedAppRefusesWithoutLeakingOrSubstituting() = runBlocking {
        val labels = ArrayList<String>()
        val sessions = raw(
            packages = listOf("com.blocked.player", "com.allowed.player"),
            states = listOf(3, 3),
            titles = listOf("Título Bloqueado", "Título Permitido"),
            artists = listOf("Artista Bloqueado", "Artista Permitido"),
            updatedAts = listOf(9_000L, 1_000L),
        )
        try {
            GadgetNowPlaying.resolve(
                sessions, emptySet(), AppAccessState(blocked = setOf("com.blocked.player")),
                labelFor = { labels += it; "Nome" }, nowElapsedMs = 10_000,
            ) { null }
            fail("blocked selected app must refuse")
        } catch (e: CommandException) {
            assertEquals(ErrorCode.LOCAL_GATE_DENIED, e.code)
            assertEquals("app_blocked", e.detail)
            assertFalse(e.toString().contains("Bloqueado"))
            assertFalse(e.toString().contains("com.blocked"))
        }
        // Nem o nome do app foi lido, e o player permitido não entrou no lugar.
        assertTrue(labels.isEmpty())
    }

    @Test fun selectedSessionAnswersWithExtrapolatedPosition() = runBlocking {
        val reading = GadgetNowPlaying.resolve(
            raw(
                packages = listOf("com.owner.music", "app.agent.music"),
                states = listOf(3, 2),
                titles = listOf("Do Dono", "Do Agente"),
                artists = listOf("A", "B"),
                positions = listOf(10_000L, 60_000L),
                durations = listOf(200_000L, 200_000L),
                updatedAts = listOf(9_000L, 1_000L),
                speeds = listOf(1f, 1f),
            ),
            agentPackages = setOf("app.agent.music"),
            access = AppAccessState(),
            labelFor = { "Player" },
            nowElapsedMs = 11_000,
        ) { null }
        // Janela do agente vence; pausado não extrapola.
        assertEquals("Do Agente", reading.title)
        assertEquals(NowPlaying.State.PAUSED, reading.state)
        assertEquals(60_000L, reading.positionMs)
        assertEquals(NowPlaying.Source.MEDIA_SESSION, reading.source)
    }

    @Test fun stateNoneSessionFallsToFallbackOrNone() = runBlocking {
        // Só sessão STATE_NONE (0): não responde available=true/state=none; sem player na tela,
        // cai em none com evidência, available=false.
        val none = GadgetNowPlaying.resolve(
            raw(
                packages = listOf("app.agent.music"),
                states = listOf(0),
                titles = listOf("Fantasma"),
                updatedAts = listOf(99_000L),
            ),
            agentPackages = setOf("app.agent.music"),
            access = AppAccessState(),
            labelFor = { "Player" },
            nowElapsedMs = 100_000,
        ) { null }
        assertFalse(none.available)
        assertEquals(NowPlaying.State.NONE, none.state)
        assertEquals("no_media_session", none.reason)
        assertNull(none.title)
        // NONE na janela do agente não esconde player real fora dela.
        val real = GadgetNowPlaying.resolve(
            raw(
                packages = listOf("app.agent.music", "com.owner.music"),
                states = listOf(0, 2),
                titles = listOf("Fantasma", "Real"),
                updatedAts = listOf(99_000L, 1_000L),
            ),
            agentPackages = setOf("app.agent.music"),
            access = AppAccessState(),
            labelFor = { "Player" },
            nowElapsedMs = 100_000,
        ) { null }
        assertTrue(real.available)
        assertEquals("Real", real.title)
        assertEquals(NowPlaying.State.PAUSED, real.state)
    }

    @Test fun oldHelperWithoutTimesReadsUnknownPosition() = runBlocking {
        val reading = GadgetNowPlaying.resolve(
            raw(
                packages = listOf("com.old.player"),
                states = listOf(3),
                titles = listOf("Música"),
                artists = listOf("Artista"),
                // Sem positions/durations/updatedAts/speeds: ajudante anterior à build 70.
            ),
            agentPackages = emptySet(),
            access = AppAccessState(),
            labelFor = { "Player" },
            nowElapsedMs = 11_000,
        ) { null }
        assertEquals(NowPlaying.State.PLAYING, reading.state)
        assertNull(reading.positionMs)
        assertNull(reading.durationMs)
    }

    @Test fun noSourceRefusesInsteadOfInventingNone() = runBlocking {
        // Sem ajudante (raw null) e sem player visível: unavailable, nunca available=false state=none.
        try {
            GadgetNowPlaying.resolve(null, emptySet(), AppAccessState(), labelFor = { null }, nowElapsedMs = 0) { null }
            fail("no source must refuse")
        } catch (e: CommandException) {
            assertEquals(ErrorCode.UNAVAILABLE, e.code)
            assertEquals("helper_required", e.detail)
        }
        // Com evidência (ajudante leu, zero sessões) e fallback vazio: aí sim, none com motivo.
        val none = GadgetNowPlaying.resolve(
            raw(emptyList(), emptyList()), emptySet(), AppAccessState(), labelFor = { null }, nowElapsedMs = 0,
        ) { null }
        assertFalse(none.available)
        assertEquals(NowPlaying.State.NONE, none.state)
        assertEquals("no_media_session", none.reason)
        // Sem ajudante mas com player visível: o fallback responde.
        val fromScreen = GadgetNowPlaying.resolve(null, emptySet(), AppAccessState(), labelFor = { null }, nowElapsedMs = 0) {
            NowPlaying.Reading(true, NowPlaying.State.PLAYING, title = "Da Tela", source = NowPlaying.Source.ACCESSIBILITY)
        }
        assertEquals("Da Tela", fromScreen.title)
    }

    @Test fun helperUpButSessionsFailedRefusesWithNamedReason() = runBlocking {
        // Build 71: ajudante de pé, leitura das sessões falhou (raw null) e nenhum player visível:
        // a recusa nomeia a falha, não culpa um ajudante ausente. E o fallback ainda responde
        // quando há player visível — o motivo só aparece sem fonte nenhuma.
        try {
            GadgetNowPlaying.resolve(
                null, emptySet(), AppAccessState(), labelFor = { null }, nowElapsedMs = 0,
                unavailableReason = "helper_media_sessions_failed",
            ) { null }
            fail("failed session read must refuse")
        } catch (e: CommandException) {
            assertEquals(ErrorCode.UNAVAILABLE, e.code)
            assertEquals("helper_media_sessions_failed", e.detail)
        }
        val fromScreen = GadgetNowPlaying.resolve(
            null, emptySet(), AppAccessState(), labelFor = { null }, nowElapsedMs = 0,
            unavailableReason = "helper_media_sessions_failed",
        ) {
            NowPlaying.Reading(true, NowPlaying.State.PLAYING, title = "Da Tela", source = NowPlaying.Source.ACCESSIBILITY)
        }
        assertEquals("Da Tela", fromScreen.title)
    }

    @Test fun fallbackExtractsWithOneCheckedPeekAndSameGates() = runBlocking {
        val peeks = AtomicInteger()
        val snapshot = ScreenSnapshot(
            snapshotId = "s1",
            packageName = "app.agent.music",
            // A lista de elementos omite o SeekBar sem rótulo; ele só existe na árvore completa.
            elements = listOf(
                UiElement("@e2", "TextView", "Sexual Healing", 370, 780, listOf(40, 760, 700, 800), null, false, false, false),
                UiElement("@e3", "ImageButton", "Pausar", 500, 920, listOf(450, 880, 550, 960), null, true, false, false),
            ),
            width = 1080,
            height = 2400,
            windows = listOf(UiWindowTree(1, "application", 0, null, "app.agent.music", true, true, listOf(
                UiTreeNode("SeekBar", listOf(120, 700, 880, 740)),
                UiTreeNode("TextView", listOf(40, 705, 110, 735), text = "1:23"),
                UiTreeNode("TextView", listOf(890, 705, 970, 735), text = "3:45"),
                UiTreeNode("TextView", listOf(40, 760, 700, 800), text = "Sexual Healing"),
                UiTreeNode("ImageButton", listOf(450, 880, 550, 960), description = "Pausar", clickable = true),
            ))),
        )
        fun port(snap: ScreenSnapshot): ScreenPort =
            Proxy.newProxyInstance(ScreenPort::class.java.classLoader, arrayOf(ScreenPort::class.java)) { _, method, _ ->
                when (method.name) {
                    "peek" -> { peeks.incrementAndGet(); snap }
                    "isProtected" -> false
                    else -> throw AssertionError("unexpected screen operation ${method.name}")
                }
            } as ScreenPort
        fun reads(screen: ScreenPort) = DirectPhoneReads(
            screen, { 1L }, { VirtualWindowProtection.Clear }, { false },
            { error("no screenshot") }, { _, _ -> null },
        )

        val reading = reads(port(snapshot)).peekOnce { GadgetNowPlaying.fromSnapshot(it, AppAccessState()) { "Player" } }
        assertEquals(1, peeks.get())
        assertEquals("Sexual Healing", reading?.title)
        assertEquals(83_000L, reading?.positionMs)
        assertEquals(225_000L, reading?.durationMs)
        assertEquals(NowPlaying.Source.ACCESSIBILITY, reading?.source)

        // App bloqueado na janela: o mesmo portão da leitura de tela recusa, sem título.
        val blocked = AppAccessScreenPort(
            port(snapshot), AppAccessPolicy { AppAccessState(blocked = setOf("app.agent.music")) },
            packages = { listOf("app.agent.music") },
        )
        try {
            reads(blocked).peekOnce { GadgetNowPlaying.fromSnapshot(it, AppAccessState(blocked = setOf("app.agent.music"))) { "Player" } }
            fail("blocked app in the window must refuse")
        } catch (e: CommandException) {
            assertEquals(ErrorCode.LOCAL_GATE_DENIED, e.code)
            assertEquals("app_blocked", e.detail)
            assertFalse(e.toString().contains("Sexual"))
        }
    }

    @Test fun fallbackIgnoresOtherPackageWindowsAndSecretElements() {
        fun playerWindow(id: Int, pkg: String, title: String, active: Boolean) = UiWindowTree(
            id, "application", 0, null, pkg, active, active, listOf(
                UiTreeNode("TextView", listOf(40, 560, 700, 600), text = title),
                UiTreeNode("SeekBar", listOf(40, 700, 960, 740), description = "1:23 de 3:45"),
                UiTreeNode("ImageButton", listOf(450, 800, 550, 880), description = "Pausar", clickable = true),
            ),
        )
        // Janela application de outro pacote não empresta o player ao pacote do snapshot.
        val otherOnly = ScreenSnapshot(
            snapshotId = "s2", packageName = "app.agent.music", elements = emptyList(),
            width = 1080, height = 2400,
            windows = listOf(playerWindow(2, "com.other.player", "De Outro App", active = true)),
        )
        assertNull(GadgetNowPlaying.fromSnapshot(otherOnly, AppAccessState()) { "Player" })
        // Com as duas, lê a do pacote do snapshot — e elemento secret (com filho) fica fora.
        val secretTitle = UiTreeNode(
            "TextView", listOf(40, 560, 700, 600), text = "Segredo", secret = true,
            children = listOf(UiTreeNode("TextView", listOf(40, 560, 700, 600), text = "Filho Secreto")),
        )
        val both = ScreenSnapshot(
            snapshotId = "s3", packageName = "app.agent.music", elements = emptyList(),
            width = 1080, height = 2400,
            windows = listOf(
                playerWindow(2, "com.other.player", "De Outro App", active = false),
                UiWindowTree(1, "application", 0, null, "app.agent.music", true, true, listOf(
                    secretTitle,
                    UiTreeNode("TextView", listOf(40, 610, 700, 645), text = "Do Agente"),
                    UiTreeNode("SeekBar", listOf(40, 700, 960, 740), description = "1:23 de 3:45"),
                    UiTreeNode("ImageButton", listOf(450, 800, 550, 880), description = "Pausar", clickable = true),
                )),
            ),
        )
        val reading = GadgetNowPlaying.fromSnapshot(both, AppAccessState()) { "Player" }!!
        assertEquals("Do Agente", reading.title)
        assertEquals(NowPlaying.State.PLAYING, reading.state)
    }

    @Test fun diagnosticsLineCarriesNoPackageTitleOrArtist() {
        val up = GadgetNowPlaying.helperRouteLine(true)
        val down = GadgetNowPlaying.helperRouteLine(false)
        assertTrue(up.contains("helper"))
        assertTrue(down.contains("helper down"))
        assertFalse(up.contains("."))
    }
}
