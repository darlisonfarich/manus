package com.wangzan101.mika.cap.phone.a11y

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChangeWaitTest {
    private val before = IntArray(288) { 200 }
    private val after = IntArray(288) { 20 }
    /** 每 50 ms 画面都不一样的中间态(还在画、在播放)。 */
    private fun moving(t: Long) = IntArray(288) { ((t / 50 * 37 + it * 11) % 256).toInt() }

    /** 假时钟:sleep 推进时间;frameAt/lastEventAt 按时间给出画面与最近一次事件时刻。 */
    private class Fake(
        val frameAt: (Long) -> IntArray?,
        val lastEventAt: (Long) -> Long = { -10_000 },
        val treeChangedAt: Long = Long.MAX_VALUE,
    ) {
        var now = 0L
        suspend fun run(before: IntArray?) = ChangeWait.awaitStableChange(
            now = { now },
            sleep = { now += it },
            frame = { frameAt(now) },
            quietForMs = { now - lastEventAt(now) },
            treeChanged = { now >= treeChangedAt },
            beforeFrame = before,
        )
    }

    @Test fun slowPageChangeIsReportedAfterFramesSettle() = runTest {
        // 页面 1.2 s 后才开始画,1.6 s 才画完;事件一直很安静,控件树没变(自绘界面)
        val f = Fake(frameAt = { t -> when { t < 1_200 -> before; t < 1_600 -> moving(t); else -> after } })
        assertTrue(f.run(before))
        assertTrue("waited for the frame to settle, at ${f.now}", f.now >= 1_600)
        assertTrue(f.now <= ChangeWait.CAP_MS)
    }

    @Test fun fastPathReturnsAsSoonAsChangeIsStable() = runTest {
        val f = Fake(frameAt = { t -> if (t < 100) before else after })
        assertTrue(f.run(before))
        assertTrue("returned early, at ${f.now}", f.now <= 2 * ChangeWait.POLL_MS)
    }

    @Test fun normalPageChangeReturnsSoonAfterEventsQuiet() = runTest {
        // 普通翻页:事件持续到 100 ms,控件树和画面都变了
        val f = Fake(frameAt = { t -> if (t < 100) before else after }, lastEventAt = { t -> minOf(t, 100) }, treeChangedAt = 50)
        assertTrue(f.run(before))
        assertTrue("returned at ${f.now}", f.now in 100 + ChangeWait.QUIET_MS..100 + ChangeWait.QUIET_MS + ChangeWait.POLL_MS)
    }

    @Test fun neverStillPageWithTreeChangeReturnsFast() = runTest {
        // 视频、直播:画面一直在动,但事件安静了、控件树变了,不用等画面停
        val f = Fake(frameAt = ::moving, treeChangedAt = 0)
        assertTrue(f.run(before))
        assertTrue("returned at ${f.now}", f.now <= ChangeWait.POLL_MS)
    }

    @Test fun nothingChangesReturnsFalseAtCap() = runTest {
        val f = Fake(frameAt = { before })
        assertFalse(f.run(before))
        assertTrue(f.now >= ChangeWait.CAP_MS)
        assertTrue(f.now < ChangeWait.CAP_MS + ChangeWait.POLL_MS)
    }

    @Test fun waitsForEventQuietBeforeJudging() = runTest {
        // 控件树一开始就变了,但事件持续到 1 s
        val f = Fake(frameAt = { after }, lastEventAt = { t -> minOf(t, 1_000) }, treeChangedAt = 0)
        assertTrue(f.run(before))
        assertTrue("judged at ${f.now}", f.now >= 1_000 + ChangeWait.QUIET_MS)
    }

    @Test fun treeChangeWithoutFrameCounts() = runTest {
        // 没有画面(预览帧不可用):只看控件树
        val f = Fake(frameAt = { null }, treeChangedAt = 900)
        assertTrue(f.run(null))
        assertTrue(f.now in 900..ChangeWait.CAP_MS)
    }

    @Test fun stillAnimatingAtCapButChangedCountsAsChanged() = runTest {
        val f = Fake(frameAt = ::moving)
        assertTrue(f.run(before))
        assertTrue(f.now >= ChangeWait.CAP_MS)
    }

    @Test fun eventsNeverQuietDecidesAtCapWithCurrentState() = runTest {
        // 事件一直不停(例如进度条):到上限按当时的状态下结论
        val changed = Fake(frameAt = { after }, lastEventAt = { it }, treeChangedAt = 0)
        assertTrue(changed.run(before))
        assertTrue(changed.now >= ChangeWait.CAP_MS)
        assertFalse(Fake(frameAt = { before }, lastEventAt = { it }).run(before))
    }

    // ---- Build 78: saída cedo do comando direto (mudança provada dispensa tela quieta) ----

    /** Fingerprint muda em [changeAt] e fica; eventos nunca ficam quietos. */
    private class EarlyFake(val changeAt: Long, val fpAt: (Long) -> Long) {
        var now = 0L
        var frameCalls = 0
        var waitedMs = -1L
        var early = false
        suspend fun run(before: IntArray?) = ChangeWait.awaitStableChange(
            now = { now },
            sleep = { now += it },
            frame = { frameCalls++; before },
            quietForMs = { 0L },
            treeChanged = { fpAt(now) != 1L },
            beforeFrame = before,
            earlyExit = true,
            treeFingerprint = { fpAt(now) },
            beforeFingerprint = 1L,
            onDone = { waited, e -> waitedMs = waited; early = e },
        )
    }

    @Test fun earlyExitWhenTreeChangeProvedAndStable() = runTest {
        // Árvore muda aos 50 ms e assenta; eventos nunca quietos (clássico esperaria o teto).
        val f = EarlyFake(changeAt = 50) { t -> if (t < 50) 1L else 2L }
        assertTrue(f.run(before))
        assertTrue("saiu cedo, aos ${f.now}", f.early && f.now <= 50 + ChangeWait.EARLY_STABLE_MS + 2 * ChangeWait.EARLY_POLL_MS)
        assertEquals(f.now, f.waitedMs)
    }

    @Test fun earlyExitDoesNotSampleFrameWhileTreeSettles() = runTest {
        val f = EarlyFake(changeAt = 0) { 2L }
        assertTrue(f.run(before))
        // Só a amostra inicial; durante a prova por fingerprint o frame não é lido.
        assertEquals(1, f.frameCalls)
    }

    @Test fun earlyExitWaitsWhileTreeKeepsChanging() = runTest {
        // Fingerprint muda a cada poll até 600 ms: sem estabilidade, sem saída cedo.
        val f = EarlyFake(changeAt = 0) { t -> if (t < 600) 2L + t / ChangeWait.EARLY_POLL_MS else 99L }
        assertTrue(f.run(before))
        assertTrue("só depois de assentar, aos ${f.now}", f.now >= 600 + ChangeWait.EARLY_STABLE_MS)
    }

    @Test fun earlyExitNeverJudgesUnchangedEarly() = runTest {
        // Nada muda: veredito "não mudou" continua no teto, nunca cedo (anti toque repetido).
        val f = EarlyFake(changeAt = Long.MAX_VALUE) { 1L }
        assertFalse(f.run(before))
        assertFalse(f.early)
        assertTrue(f.now >= ChangeWait.CAP_MS)
    }

    @Test fun earlyExitOffKeepsClassicQuietRule() = runTest {
        // Sem earlyExit (tarefa autônoma): árvore mudada mas eventos até 1 s -> espera quietude.
        val f = Fake(frameAt = { after }, lastEventAt = { t -> minOf(t, 1_000) }, treeChangedAt = 0)
        assertTrue(f.run(before))
        assertTrue(f.now >= 1_000 + ChangeWait.QUIET_MS)
    }
}
