package com.wangzan101.mika.core.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayModelTest {

    private val bounds = OverlayBounds(width = 1000.0, height = 2000.0)

    private fun <T> OverlayValidation<T>.valid(): T = when (this) {
        is OverlayValidation.Valid -> value
        is OverlayValidation.Invalid -> throw AssertionError("esperava Valid, veio Invalid($reason)")
    }

    private fun OverlayValidation<*>.rejectedWith(reason: OverlayRejection) {
        assertTrue("esperava Invalid($reason), veio $this", this is OverlayValidation.Invalid)
        assertEquals(reason, (this as OverlayValidation.Invalid).reason)
    }

    // --- InkStore: teto 64 FIFO ---

    @Test
    fun inkStoreKeepsAtMost64EvictingOldestFirst() {
        val store = InkStore()
        val strokes = (1..70).map { Ink.Stroke(listOf(OverlayPoint(it.toDouble(), 100.0)), size = 4.0) }
        val evicted = strokes.map { store.add(it) }

        assertEquals(MAX_INK_ITEMS, store.size)
        assertTrue(evicted.take(MAX_INK_ITEMS).all { it == null }) // nada sai até encher
        assertEquals(strokes[0], evicted[64]) // o 65º expulsa o 1º
        assertEquals(strokes[5], evicted[69])
        assertEquals(strokes.drop(6), store.snapshot()) // restam os 64 mais novos, em ordem
    }

    @Test
    fun inkStoreClearEmpties() {
        val store = InkStore()
        store.add(Ink.Text(OverlayPoint(10.0, 100.0), "oi", size = 12.0))
        store.clear()
        assertEquals(0, store.size)
        assertTrue(store.snapshot().isEmpty())
    }

    // --- validação xy: par, 2..8192, bounds estritos sem clamp, zona segura ---

    @Test
    fun xyAcceptsEvenCountFrom2To8192() {
        assertEquals(1, validateXy(listOf(10.0, 100.0), bounds).valid().size)
        val max = List(MAX_XY_VALUES) { if (it % 2 == 0) 10.0 else 100.0 }
        assertEquals(MAX_XY_VALUES / 2, validateXy(max, bounds).valid().size)
    }

    @Test
    fun xyRejectsOddEmptyAndOversizedCounts() {
        validateXy(emptyList(), bounds).rejectedWith(OverlayRejection.XY_COUNT)
        validateXy(listOf(10.0), bounds).rejectedWith(OverlayRejection.XY_COUNT)
        validateXy(listOf(10.0, 100.0, 20.0), bounds).rejectedWith(OverlayRejection.XY_COUNT)
        val over = List(MAX_XY_VALUES + 2) { if (it % 2 == 0) 10.0 else 100.0 }
        validateXy(over, bounds).rejectedWith(OverlayRejection.XY_COUNT)
    }

    @Test
    fun xyRejectsOutOfBoundsStrictlyWithoutClamping() {
        // Borda exata de width/height está fora (estrito); negativo também.
        validateXy(listOf(1000.0, 100.0), bounds).rejectedWith(OverlayRejection.OUT_OF_BOUNDS)
        validateXy(listOf(10.0, 2000.0), bounds).rejectedWith(OverlayRejection.OUT_OF_BOUNDS)
        validateXy(listOf(-0.1, 100.0), bounds).rejectedWith(OverlayRejection.OUT_OF_BOUNDS)
        validateXy(listOf(10.0, -1.0), bounds).rejectedWith(OverlayRejection.OUT_OF_BOUNDS)
        // Um ponto ruim rejeita a lista inteira, mesmo com os demais bons.
        validateXy(listOf(10.0, 100.0, 5000.0, 100.0), bounds)
            .rejectedWith(OverlayRejection.OUT_OF_BOUNDS)
        // Logo abaixo da borda passa, sem alteração de valor.
        val points = validateXy(listOf(999.9, 1999.9), bounds).valid()
        assertEquals(OverlayPoint(999.9, 1999.9), points.single())
    }

    @Test
    fun xyRejectsNonFinite() {
        validateXy(listOf(Double.NaN, 100.0), bounds).rejectedWith(OverlayRejection.NOT_FINITE)
        validateXy(listOf(10.0, Double.POSITIVE_INFINITY), bounds)
            .rejectedWith(OverlayRejection.NOT_FINITE)
    }

    @Test
    fun topSafeZoneBarsInkBelow44() {
        validateXy(listOf(10.0, 43.9), bounds).rejectedWith(OverlayRejection.TOP_SAFE_ZONE)
        validateXy(listOf(10.0, 0.0), bounds).rejectedWith(OverlayRejection.TOP_SAFE_ZONE)
        // Exatamente 44 já está fora da zona segura.
        assertEquals(1, validateXy(listOf(10.0, TOP_SAFE_ZONE), bounds).valid().size)
    }

    // --- size clamp 1..64 ---

    @Test
    fun sizeIsClampedTo1To64() {
        assertEquals(1.0, clampInkSize(0.0).valid(), 0.0)
        assertEquals(1.0, clampInkSize(-50.0).valid(), 0.0)
        assertEquals(64.0, clampInkSize(1000.0).valid(), 0.0)
        assertEquals(12.5, clampInkSize(12.5).valid(), 0.0)
        clampInkSize(Double.NaN).rejectedWith(OverlayRejection.SIZE_NOT_FINITE)
        clampInkSize(Double.POSITIVE_INFINITY).rejectedWith(OverlayRejection.SIZE_NOT_FINITE)
        // O clamp vale dentro do traço/texto validado.
        assertEquals(64.0, validateStroke(listOf(10.0, 100.0), 999.0, bounds).valid().size, 0.0)
        assertEquals(1.0, validateText(OverlayPoint(10.0, 100.0), "oi", 0.2, bounds).valid().size, 0.0)
    }

    // --- texto: 1 ponto, até 8192 ---

    @Test
    fun textNeedsOneValidPointAndUpTo8192Chars() {
        val ok = validateText(OverlayPoint(10.0, 100.0), "x".repeat(MAX_TEXT_LENGTH), 12.0, bounds)
        assertEquals(MAX_TEXT_LENGTH, ok.valid().text.length)
        validateText(OverlayPoint(10.0, 100.0), "x".repeat(MAX_TEXT_LENGTH + 1), 12.0, bounds)
            .rejectedWith(OverlayRejection.TEXT_LENGTH)
        validateText(OverlayPoint(10.0, 100.0), "", 12.0, bounds)
            .rejectedWith(OverlayRejection.TEXT_LENGTH)
        validateText(OverlayPoint(10.0, 10.0), "oi", 12.0, bounds)
            .rejectedWith(OverlayRejection.TOP_SAFE_ZONE)
        validateText(OverlayPoint(1000.0, 100.0), "oi", 12.0, bounds)
            .rejectedWith(OverlayRejection.OUT_OF_BOUNDS)
    }

    // --- anúncio: não-branco, ≤8192, 6500ms, substituir reinicia ---

    @Test
    fun announcementValidation() {
        assertEquals("oi", validateAnnouncementText("oi").valid())
        validateAnnouncementText("").rejectedWith(OverlayRejection.ANNOUNCEMENT_TEXT)
        validateAnnouncementText("   \n\t ").rejectedWith(OverlayRejection.ANNOUNCEMENT_TEXT)
        validateAnnouncementText("x".repeat(MAX_ANNOUNCEMENT_LENGTH)).valid()
        validateAnnouncementText("x".repeat(MAX_ANNOUNCEMENT_LENGTH + 1))
            .rejectedWith(OverlayRejection.ANNOUNCEMENT_TEXT)
    }

    @Test
    fun announcementLasts6500MsFromInjectedClock() {
        var now = 10_000L
        val model = OverlayModel { now }
        val shown = model.announce("atenção").valid()
        assertEquals(10_000L, shown.startedAtMs)
        assertEquals(16_500L, shown.expiresAtMs())

        now = 16_499L
        assertEquals(shown, model.currentAnnouncement())
        now = 16_500L // exatamente 6500 depois: expirou
        assertNull(model.currentAnnouncement())
        now = 99_000L
        assertNull(model.currentAnnouncement())
    }

    @Test
    fun announcingAgainReplacesAndRestartsTheClock() {
        var now = 0L
        val model = OverlayModel { now }
        model.announce("primeiro").valid()
        now = 6_000L
        val second = model.announce("primeiro").valid() // mesmo texto: reinicia igual
        assertEquals(6_000L, second.startedAtMs)

        now = 6_500L // o primeiro já teria expirado; o substituto segue vivo
        assertEquals(second, model.currentAnnouncement())
        now = 12_499L
        assertEquals(second, model.currentAnnouncement())
        now = 12_500L
        assertNull(model.currentAnnouncement())
    }

    @Test
    fun invalidAnnouncementDoesNotReplaceCurrent() {
        var now = 0L
        val model = OverlayModel { now }
        val shown = model.announce("válido").valid()
        now = 1_000L
        model.announce("  ").rejectedWith(OverlayRejection.ANNOUNCEMENT_TEXT)
        assertEquals(shown, model.currentAnnouncement())
    }

    // --- cursor: flip nas bordas e pivô ---

    @Test
    fun cursorDefaultsDownRightWithPivotAtTarget() {
        val placement = cursorPlacement(OverlayPoint(100.0, 100.0), 40.0, 60.0, bounds)
        assertFalse(placement.flipX)
        assertFalse(placement.flipY)
        assertEquals(OverlayPoint(100.0, 100.0), placement.origin)
        assertEquals(OverlayPoint(0.0, 0.0), placement.pivotOffset)
    }

    @Test
    fun cursorFlipsAtRightAndBottomEdges() {
        val right = cursorPlacement(OverlayPoint(980.0, 100.0), 40.0, 60.0, bounds)
        assertTrue(right.flipX)
        assertFalse(right.flipY)
        assertEquals(OverlayPoint(940.0, 100.0), right.origin)
        assertEquals(OverlayPoint(40.0, 0.0), right.pivotOffset)

        val corner = cursorPlacement(OverlayPoint(980.0, 1970.0), 40.0, 60.0, bounds)
        assertTrue(corner.flipX)
        assertTrue(corner.flipY)
        assertEquals(OverlayPoint(940.0, 1910.0), corner.origin)
        assertEquals(OverlayPoint(40.0, 60.0), corner.pivotOffset)
    }

    @Test
    fun cursorTouchingEdgeExactlyDoesNotFlip() {
        val placement = cursorPlacement(OverlayPoint(960.0, 1940.0), 40.0, 60.0, bounds)
        assertFalse(placement.flipX)
        assertFalse(placement.flipY)
    }

    @Test
    fun cursorOriginPlusPivotAlwaysEqualsTarget() {
        val targets = listOf(
            OverlayPoint(0.0, 0.0),
            OverlayPoint(500.0, 1000.0),
            OverlayPoint(999.0, 1999.0),
            OverlayPoint(999.0, 0.0),
            OverlayPoint(0.0, 1999.0),
        )
        for (target in targets) {
            val p = cursorPlacement(target, 40.0, 60.0, bounds)
            assertEquals(target.x, p.origin.x + p.pivotOffset.x, 0.0)
            assertEquals(target.y, p.origin.y + p.pivotOffset.y, 0.0)
        }
    }

    @Test
    fun cursorMayPointIntoTopSafeZoneButNotOutsideBounds() {
        val model = OverlayModel { 0L }
        model.moveCursor(OverlayPoint(10.0, 5.0), bounds).valid() // zona segura não barra cursor
        assertEquals(OverlayPoint(10.0, 5.0), model.cursorPoint())
        model.moveCursor(OverlayPoint(1000.0, 100.0), bounds)
            .rejectedWith(OverlayRejection.OUT_OF_BOUNDS)
        assertEquals(OverlayPoint(10.0, 5.0), model.cursorPoint()) // rejeitado não move
    }

    // --- modelo: targetChanged e close limpam tudo ---

    private fun filledModel(now: () -> Long): OverlayModel {
        val model = OverlayModel(now)
        model.addStroke(listOf(10.0, 100.0, 20.0, 120.0), 4.0, bounds).valid()
        model.addText(OverlayPoint(30.0, 100.0), "rótulo", 12.0, bounds).valid()
        model.announce("aviso").valid()
        model.moveCursor(OverlayPoint(50.0, 100.0), bounds).valid()
        return model
    }

    @Test
    fun targetChangedClearsInkAnnouncementAndCursor() {
        val model = filledModel { 0L }
        model.targetChanged()
        assertEquals(0, model.inkSize)
        assertTrue(model.inkSnapshot().isEmpty())
        assertNull(model.currentAnnouncement())
        assertNull(model.cursorPoint())
        assertFalse(model.isClosed) // segue utilizável no novo alvo
        model.addStroke(listOf(10.0, 100.0), 4.0, bounds).valid()
        assertEquals(1, model.inkSize)
    }

    @Test
    fun closeClearsEverythingAndRejectsUntilReopened() {
        val model = filledModel { 0L }
        model.close()
        assertTrue(model.isClosed)
        assertEquals(0, model.inkSize)
        assertNull(model.currentAnnouncement())
        assertNull(model.cursorPoint())

        model.addStroke(listOf(10.0, 100.0), 4.0, bounds).rejectedWith(OverlayRejection.CLOSED)
        model.addText(OverlayPoint(10.0, 100.0), "oi", 12.0, bounds)
            .rejectedWith(OverlayRejection.CLOSED)
        model.announce("oi").rejectedWith(OverlayRejection.CLOSED)
        model.moveCursor(OverlayPoint(10.0, 100.0), bounds).rejectedWith(OverlayRejection.CLOSED)
        assertEquals(0, model.inkSize)

        model.targetChanged() // trocar de alvo não reabre
        assertTrue(model.isClosed)

        model.open()
        model.addStroke(listOf(10.0, 100.0), 4.0, bounds).valid()
        assertEquals(1, model.inkSize)
    }

    @Test
    fun modelAddReportsFifoEviction() {
        val model = OverlayModel { 0L }
        var lastEvicted: Ink? = null
        repeat(MAX_INK_ITEMS + 1) { i ->
            lastEvicted = model.addStroke(listOf(i.toDouble(), 100.0), 4.0, bounds).valid()
        }
        assertEquals(MAX_INK_ITEMS, model.inkSize)
        assertEquals(0.0, (lastEvicted as Ink.Stroke).points.single().x, 0.0)
    }

    @Test
    fun inkSnapshotIsPrivateCopy() {
        val model = OverlayModel { 0L }
        model.addStroke(listOf(10.0, 100.0, 20.0, 120.0), 4.0, bounds).valid()
        val snapshot = model.inkSnapshot()
        assertEquals(1, snapshot.size)
        // Mutar o que saiu no snapshot não alcança o modelo.
        @Suppress("UNCHECKED_CAST")
        (snapshot as MutableList<Ink>).clear()
        assertEquals(1, model.inkSize)
        assertEquals(1, model.inkSnapshot().size)
        val stroke = model.inkSnapshot().single() as Ink.Stroke
        @Suppress("UNCHECKED_CAST")
        (stroke.points as MutableList<OverlayPoint>).clear()
        assertEquals(2, (model.inkSnapshot().single() as Ink.Stroke).points.size)
    }

    @Test
    fun cursorPlacementRejectsNonFiniteOrOutsideBounds() {
        for (point in listOf(
            OverlayPoint(Double.NaN, 100.0),
            OverlayPoint(100.0, Double.POSITIVE_INFINITY),
            OverlayPoint(-0.1, 100.0),
            OverlayPoint(1000.0, 100.0), // borda estrita
            OverlayPoint(100.0, 2000.0),
            OverlayPoint(100.0, -1.0),
        )) {
            try {
                cursorPlacement(point, 40.0, 60.0, bounds)
                throw AssertionError("esperava IllegalArgumentException para $point")
            } catch (expected: IllegalArgumentException) {
                // esperado
            }
        }
        // Dentro dos bounds, inclusive zona segura do topo, segue válido.
        cursorPlacement(OverlayPoint(0.0, 0.0), 40.0, 60.0, bounds)
    }
}
