package com.wangzan101.mika.mcp

import com.darlisonfarich.gadgetlink.commands.CommandException
import com.darlisonfarich.gadgetlink.commands.ErrorCode
import com.wangzan101.mika.cap.phone.a11y.VirtualScreenshot
import com.wangzan101.mika.cap.phone.shell.VirtualWindowProtection
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * Build 79: o veredito checado de um passo (dumpsys de proteção + app em uso) é pago uma vez e
 * reusado enquanto a tela aprovada for a mesma — mesma geração, mesmo fingerprint, veredito
 * recente. Qualquer mudança volta pra checagem completa, e recusa nunca entra no cache.
 */
class CheckedVerdictCacheTest {
    private val bounds = listOf(0, 0, 30, 30)
    private fun element(name: String, secret: Boolean = false) =
        UiElement("@e1", if (secret) "EditText" else "TextView", name, 2, 3, bounds, null, false, secret, false, secret = secret)

    private fun snapshot(name: String = "hello", secret: Boolean = false, id: String = "s1") =
        ScreenSnapshot(id, "test.app", listOf(element(name, secret)), 100, 200)

    /** O telefone falso: conta quantas vezes cada checagem cara rodou de verdade. */
    private class Fake {
        var current: ScreenSnapshot? = null
        var protection = VirtualWindowProtection.Clear
        var generation = 1L
        var now = 0L
        var protectionCalls = 0
        /** Build 80: a janela troca durante o dumpsys (TOCTOU do store do veredito). */
        var bumpGenerationOnProtection = false
        var peekCalls = 0
        val timing = StepTiming { now }

        fun reads(cache: CheckedVerdictCache? = CheckedVerdictCache()): DirectPhoneReads {
            val screen = Proxy.newProxyInstance(ScreenPort::class.java.classLoader, arrayOf(ScreenPort::class.java)) { _, method, _ ->
                when (method.name) {
                    "peek" -> { peekCalls++; current }
                    "isProtected" -> false
                    else -> throw AssertionError("unexpected screen operation ${method.name}")
                }
            } as ScreenPort
            return DirectPhoneReads(
                screen, { generation },
                { protectionCalls++; if (bumpGenerationOnProtection) generation++; protection },
                { VirtualScreenshot.Png("png".toByteArray()) },
                { data, limit -> encodePhoneScreenshot(data, limit) { _, _ -> null } },
                verdictCache = cache, timing = timing, nowMs = { now },
            )
        }
    }

    @Test fun oneStepPaysDumpsysOnce() = runBlocking {
        val fake = Fake().apply { current = snapshot() }
        val phone = fake.reads()
        // O passo inteiro: leitura da macro (double-peek) + superfície da ação (double-peek).
        phone.tree(full = false)
        phone.checkActionSurface()
        assertEquals("dumpsys uma vez por passo", 1, fake.protectionCalls)
        assertTrue("peek continua acontecendo (a prova é sobre a leitura atual)", fake.peekCalls >= 4)
        val line = fake.timing.drain("phone_tap")!!
        assertTrue(line, line.contains("protection_ms=0x1"))
        assertTrue(line, line.contains("verdict_cache_hit_ms=0x3"))
    }

    @Test fun contentChangeWithoutWindowChangeRechecksEverything() = runBlocking {
        val fake = Fake().apply { current = snapshot("hello") }
        val phone = fake.reads()
        phone.tree(full = false)
        fake.current = snapshot("mudou", id = "s2")
        phone.checkActionSurface()
        assertEquals(2, fake.protectionCalls)
    }

    @Test fun windowGenerationChangeRechecksEverything() = runBlocking {
        val fake = Fake().apply { current = snapshot() }
        val phone = fake.reads()
        phone.tree(full = false)
        fake.generation = 2L
        phone.checkActionSurface()
        assertEquals(2, fake.protectionCalls)
    }

    @Test fun staleVerdictExpires() = runBlocking {
        val fake = Fake().apply { current = snapshot() }
        val phone = fake.reads()
        phone.tree(full = false)
        fake.now += CheckedVerdictCache.TTL_MS + 1
        phone.checkActionSurface()
        assertEquals(2, fake.protectionCalls)
    }

    @Test fun secureWindowIsNeverCachedAndNeverSkipped() = runBlocking {
        val fake = Fake().apply { current = snapshot() }
        val phone = fake.reads()
        phone.tree(full = false)
        // A janela vira segura com o mesmo conteúdo: a geração muda (janela nova) e a checagem
        // completa pega. E a recusa não gruda: segura de novo, recusa de novo, sempre conferindo.
        fake.protection = VirtualWindowProtection.Secure
        fake.generation = 2L
        repeat(2) {
            try {
                phone.checkActionSurface()
                fail("janela segura tem que recusar")
            } catch (e: CommandException) {
                assertEquals(ErrorCode.LOCAL_GATE_DENIED, e.code)
            }
        }
        assertEquals("cada recusa conferiu o dumpsys", 3, fake.protectionCalls)
    }

    @Test fun passwordFieldAppearingIsReadableAndRechecksOnCacheMiss() = runBlocking {
        val fake = Fake().apply { current = snapshot("hello") }
        val phone = fake.reads()
        phone.tree(full = false)
        // Mesmo pacote, mesma geração: um campo de senha aparece no conteúdo. O fingerprint muda
        // e cai pra checagem completa, mas senha é legível/acionável por ordem do dono: sem recusa.
        fake.current = snapshot("senha", secret = true, id = "s2")
        phone.checkActionSurface()
        assertEquals("fingerprint novo pagou a checagem completa", 2, fake.protectionCalls)
    }

    @Test fun appInUseByOwnerNoLongerRefusesSurface() = runBlocking {
        // Build 89: content change rechecks protection, but main-screen use never refuses.
        val fake = Fake().apply { current = snapshot("hello") }
        val phone = fake.reads()
        phone.tree(full = false)
        fake.current = snapshot("outra tela", id = "s2")
        phone.checkActionSurface()
        assertEquals(2, fake.protectionCalls)
    }

    @Test fun withoutCacheEveryPeekPaysFullCheck() = runBlocking {
        val fake = Fake().apply { current = snapshot() }
        val phone = fake.reads(cache = null)
        phone.tree(full = false)
        phone.checkActionSurface()
        assertEquals("comportamento antigo intacto sem cache", 4, fake.protectionCalls)
    }

    @Test fun fingerprintIgnoresSnapshotIdButNotContent() {
        val a = snapshot("hello", id = "s1")
        val b = snapshot("hello", id = "s99")
        val c = snapshot("hello!", id = "s1")
        assertEquals(CheckedVerdictCache.fingerprint(a), CheckedVerdictCache.fingerprint(b))
        assertTrue(CheckedVerdictCache.fingerprint(a) != CheckedVerdictCache.fingerprint(c))
    }

    @Test fun verdictCheckedAcrossWindowChangeIsNotStored() = runBlocking {
        // Build 80 (TOCTOU): generation de antes do dumpsys != depois da leitura = proteção e
        // snapshot podem ser de telas diferentes; a composição não entra no cache e a próxima
        // leitura paga a checagem completa de novo. peekOnce: uma checagem só, sem o double-peek
        // do guarded (que responderia stale pela troca de generation, outro caminho).
        val fake = Fake().apply { current = snapshot(); bumpGenerationOnProtection = true }
        val phone = fake.reads()
        phone.peekOnce { it.packageName }
        phone.peekOnce { it.packageName }
        assertEquals("veredito atravessando troca de janela não cacheia", 2, fake.protectionCalls)
    }

    @Test fun verdictCacheIsPerDisplay() {
        val cache = CheckedVerdictCache()
        cache.store(1L, 10L, VirtualWindowProtection.Clear, 0L, displayId = 2)
        cache.store(1L, 20L, VirtualWindowProtection.Clear, 0L, displayId = 3)
        // Alternating 5 windows: neither evicts the other; wrong generation/display misses.
        assertEquals(10L, cache.lookup(1L, 100L, displayId = 2)?.fingerprint)
        assertEquals(20L, cache.lookup(1L, 100L, displayId = 3)?.fingerprint)
        assertEquals(null, cache.lookup(2L, 100L, displayId = 2))
        assertEquals(null, cache.lookup(1L, 100L, displayId = 4))
        assertEquals(null, cache.lookup(1L, CheckedVerdictCache.TTL_MS + 1, displayId = 2))
    }

}
