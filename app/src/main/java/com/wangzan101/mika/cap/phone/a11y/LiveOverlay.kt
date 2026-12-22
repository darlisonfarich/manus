package com.wangzan101.mika.cap.phone.a11y

import android.os.SystemClock
import android.view.Gravity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.sp
import com.wangzan101.mika.core.live.ANNOUNCEMENT_DURATION_MS
import com.wangzan101.mika.core.live.Announcement
import com.wangzan101.mika.core.live.Ink
import com.wangzan101.mika.core.live.OverlayBounds
import com.wangzan101.mika.core.live.OverlayModel
import com.wangzan101.mika.core.live.OverlayPoint
import com.wangzan101.mika.core.live.OverlayValidation
import com.wangzan101.mika.core.live.cursorPlacement
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.min

/**
 * Overlay visual da sessão live explícita, na tela FÍSICA do aparelho.
 *
 * Decisão de produto: físico e visível, e só durante a sessão live explícita —
 * quem abre é a LiveSession ao começar a sessão e quem fecha é ela ao encerrar
 * (ou [targetChanged] ao trocar de alvo). Nada aqui abre sozinho.
 *
 * Mecanismo: janela `TYPE_ACCESSIBILITY_OVERLAY` fullscreen e não-tocável
 * (`touchable = false`) via [OverlayHost] existente ([ScreenAccessibility.overlays]);
 * o toque atravessa para o app de baixo. O desenho é um [Canvas] Compose sobre
 * o snapshot do modelo puro (`OverlayModel`/`InkStore`): tinta, anúncio de
 * [ANNOUNCEMENT_DURATION_MS] (6,5 s) e cursor posicionado por [cursorPlacement].
 *
 * Coordenadas chegam no espaço abstrato do alvo ([OverlayBounds]) e são
 * escaladas para pixels pela área física corrente ([OverlayHost.area]):
 * `px = unidade * area.width / bounds.width` (idem altura). Rotação/resize
 * relê a área; troca de alvo (bounds novos) é [targetChanged].
 *
 * Só na main thread (como o [OverlayHost]).
 */
class LiveOverlay private constructor(
    private val host: OverlayHost,
    initialBounds: OverlayBounds,
    private val model: OverlayModel,
) {

    /** Estado imutável entregue ao Canvas; cada mutação publica um novo. */
    data class Frame(
        val bounds: OverlayBounds,
        val area: OverlayArea,
        val ink: List<Ink>,
        val announcementText: String?,
        val announcementExpiresAtMs: Long,
        val cursor: OverlayPoint?,
    )

    private var frame by mutableStateOf(
        Frame(initialBounds, host.area(), emptyList(), null, 0L, null),
    )
    private var window: OverlayWindow? = null

    val isOpen: Boolean get() = window?.isOpen == true && !model.isClosed

    /** Bounds correntes do alvo (espaço abstrato das coordenadas). */
    val bounds: OverlayBounds get() = frame.bounds

    private fun publish() {
        val announcement = model.currentAnnouncement()
        frame = Frame(
            bounds = frame.bounds,
            area = host.area(),
            ink = model.inkSnapshot(),
            announcementText = announcement?.text,
            announcementExpiresAtMs = announcement?.expiresAtMs() ?: 0L,
            cursor = model.cursorPoint(),
        )
    }

    /** Traço livre (xy achatado, validado pelo modelo; fora dos bounds rejeita). */
    fun addStroke(xy: List<Double>, size: Double): OverlayValidation<Ink?> =
        model.addStroke(xy, size, frame.bounds).also { if (it is OverlayValidation.Valid) publish() }

    /** Rótulo de texto ancorado em [point]. */
    fun addText(point: OverlayPoint, text: String, size: Double): OverlayValidation<Ink?> =
        model.addText(point, text, size, frame.bounds).also { if (it is OverlayValidation.Valid) publish() }

    /** Banner temporário de 6,5 s; anunciar de novo substitui e reinicia o prazo. */
    fun announce(text: String): OverlayValidation<Announcement> =
        model.announce(text).also { if (it is OverlayValidation.Valid) publish() }

    /** Move o cursor (ponta) para [point]; zona segura do topo não barra o cursor. */
    fun moveCursor(point: OverlayPoint): OverlayValidation<OverlayPoint> =
        model.moveCursor(point, frame.bounds).also { if (it is OverlayValidation.Valid) publish() }

    /**
     * Republicar após mutar o [OverlayModel] compartilhado por fora (rota da
     * LiveSession, que já valida no modelo dela): relê snapshot/anúncio/cursor
     * e a área física. Sem efeito se fechado.
     */
    fun refresh() { if (!model.isClosed) publish() }

    /** Alvo trocou: limpa tinta/anúncio/cursor e adota os [newBounds] do novo alvo. */
    fun targetChanged(newBounds: OverlayBounds) {
        if (model.isClosed) return
        model.targetChanged()
        frame = frame.copy(bounds = newBounds)
        publish()
    }

    /** Encerra: limpa o modelo e remove a janela. Idempotente. */
    fun close() {
        model.close()
        window?.close()
        window = null
    }

    @Composable
    private fun Content() {
        val current = frame
        // Recompõe no vencimento do anúncio para o banner sumir aos 6,5 s
        // mesmo sem nenhuma outra mutação.
        LaunchedEffect(current.announcementExpiresAtMs) {
            val remaining = current.announcementExpiresAtMs - SystemClock.uptimeMillis()
            if (current.announcementText != null && remaining > 0) {
                delay(remaining)
                publish()
            }
        }
        LiveCanvas(current)
    }

    companion object {
        /**
         * Abre o overlay fullscreen não-tocável sobre a tela física.
         * Retorna null se o serviço não aceitar a janela (desconectado etc.).
         * Só chamar dentro de uma sessão live explícita.
         */
        fun open(service: ScreenAccessibility, bounds: OverlayBounds): LiveOverlay? =
            open(service, bounds, OverlayModel { SystemClock.uptimeMillis() })

        /** Idem, compartilhando o [model] que a LiveSession já mantém: ela muta
         *  o modelo e chama [LiveOverlay.refresh] (ou usa os métodos daqui). */
        fun open(service: ScreenAccessibility, bounds: OverlayBounds, model: OverlayModel): LiveOverlay? {
            val host = service.overlays()
            val overlay = LiveOverlay(host, bounds, model)
            val window = host.open(
                placement = OverlayPlacement(Gravity.TOP or Gravity.START),
                touchable = false,
            ) { overlay.Content() } ?: return null
            overlay.window = window
            window.setFullScreen(true)
            // Rotação/resize: relê area() para a escala acompanhar a tela física.
            window.onResize { if (overlay.isOpen) overlay.publish() }
            overlay.publish()
            return overlay
        }
    }
}

private val InkColor = Color(0xFFFFD54F)
private val InkOutline = Color(0xCC000000)
private val BannerBg = Color(0xE61B1B1F)
private val BannerText = Color.White
private val CursorFill = Color.White
private val CursorEdge = Color(0xFF111111)

@Composable
private fun LiveCanvas(frame: LiveOverlay.Frame) {
    val measurer = rememberTextMeasurer()
    Canvas(Modifier.fillMaxSize()) {
        // Escala area()->px: a janela é fullscreen, então o Canvas mede a tela
        // física; area() é a referência e o tamanho real do Canvas manda se
        // divergirem (ex.: frame de rotação ainda assentando).
        val areaW = if (size.width > 0f) size.width else frame.area.width.toFloat()
        val areaH = if (size.height > 0f) size.height else frame.area.height.toFloat()
        if (areaW <= 0f || areaH <= 0f) return@Canvas
        val sx = areaW / frame.bounds.width.toFloat()
        val sy = areaH / frame.bounds.height.toFloat()
        fun px(p: OverlayPoint) = Offset((p.x * sx).toFloat(), (p.y * sy).toFloat())
        val unit = min(sx, sy)

        // --- Tinta (snapshot do InkStore) ---
        for (ink in frame.ink) {
            when (ink) {
                is Ink.Stroke -> {
                    if (ink.points.isEmpty()) continue
                    val widthPx = max(1f, (ink.size * unit).toFloat())
                    if (ink.points.size == 1) {
                        drawCircle(InkOutline, widthPx * 0.75f, px(ink.points[0]))
                        drawCircle(InkColor, widthPx * 0.55f, px(ink.points[0]))
                    } else {
                        val path = Path().apply {
                            val first = px(ink.points[0]); moveTo(first.x, first.y)
                            for (point in ink.points.drop(1)) { val o = px(point); lineTo(o.x, o.y) }
                        }
                        drawPath(path, InkOutline, style = Stroke(widthPx + 3f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                        drawPath(path, InkColor, style = Stroke(widthPx, cap = StrokeCap.Round, join = StrokeJoin.Round))
                    }
                }
                is Ink.Text -> {
                    val fontPx = max(10f, (ink.size * unit).toFloat())
                    val layout = measurer.measure(
                        ink.text,
                        TextStyle(color = InkColor, fontSize = (fontPx / density).sp, fontWeight = FontWeight.Bold),
                    )
                    val anchor = px(ink.point)
                    val topLeft = Offset(
                        anchor.x.coerceIn(0f, max(0f, areaW - layout.size.width)),
                        anchor.y.coerceIn(0f, max(0f, areaH - layout.size.height)),
                    )
                    drawRoundRect(
                        InkOutline, topLeft - Offset(6f, 3f),
                        Size(layout.size.width + 12f, layout.size.height + 6f), CornerRadius(8f, 8f),
                    )
                    drawText(layout, topLeft = topLeft)
                }
            }
        }

        // --- Cursor via cursorPlacement (flip nas bordas, pivô no alvo) ---
        frame.cursor?.let { target ->
            val cursorWpx = 30f * density
            val cursorHpx = 42f * density
            // cursorPlacement trabalha em unidades do alvo: converte o tamanho px.
            val placement = runCatching {
                cursorPlacement(target, (cursorWpx / sx).toDouble(), (cursorHpx / sy).toDouble(), frame.bounds)
            }.getOrNull() ?: return@let
            val origin = px(placement.origin)
            val pivot = px(OverlayPoint(placement.origin.x + placement.pivotOffset.x,
                                         placement.origin.y + placement.pivotOffset.y))
            val dirX = if (placement.flipX) -1f else 1f
            val dirY = if (placement.flipY) -1f else 1f
            // Seta clássica a partir do pivô, espelhada conforme o flip.
            val arrow = Path().apply {
                moveTo(pivot.x, pivot.y)
                lineTo(pivot.x + dirX * cursorWpx * 0.18f, pivot.y + dirY * cursorHpx * 0.72f)
                lineTo(pivot.x + dirX * cursorWpx * 0.42f, pivot.y + dirY * cursorHpx * 0.52f)
                lineTo(pivot.x + dirX * cursorWpx * 0.62f, pivot.y + dirY * cursorHpx * 0.92f)
                lineTo(pivot.x + dirX * cursorWpx * 0.82f, pivot.y + dirY * cursorHpx * 0.80f)
                lineTo(pivot.x + dirX * cursorWpx * 0.60f, pivot.y + dirY * cursorHpx * 0.42f)
                lineTo(pivot.x + dirX * cursorWpx * 0.95f, pivot.y + dirY * cursorHpx * 0.38f)
                close()
            }
            check(origin.x.isFinite() && origin.y.isFinite())
            drawPath(arrow, CursorFill)
            drawPath(arrow, CursorEdge, style = Stroke(2.5f * density, join = StrokeJoin.Round))
        }

        // --- Anúncio (banner no topo, dentro da zona segura) ---
        frame.announcementText?.let { text ->
            val pad = 16f * density
            val maxTextW = max(1, (areaW - pad * 4).toInt())
            val layout = measurer.measure(
                text,
                TextStyle(color = BannerText, fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
                constraints = Constraints(maxWidth = maxTextW),
                maxLines = 3,
            )
            val bannerW = layout.size.width + pad * 2
            val bannerH = layout.size.height + pad * 1.2f
            val top = frame.area.insetTop.toFloat() + 10f * density
            val left = (areaW - bannerW) / 2f
            drawRoundRect(BannerBg, Offset(left, top), Size(bannerW, bannerH), CornerRadius(14f * density, 14f * density))
            drawText(layout, topLeft = Offset(left + pad, top + pad * 0.6f))
        }
    }
}
