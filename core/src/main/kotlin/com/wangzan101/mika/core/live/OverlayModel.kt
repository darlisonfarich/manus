package com.wangzan101.mika.core.live

/**
 * Peça 4 — núcleo puro do overlay Joyride: modelo e validação, sem Android.
 *
 * Este arquivo NÃO cria janela nenhuma. A janela Android
 * `TYPE_ACCESSIBILITY_OVERLAY` é camada `app` futura, que vai consumir este
 * modelo (desenhar [Ink], [Announcement] e o cursor) e traduzir unidades.
 * Também está PENDENTE a decisão de em qual tela o overlay aparece — tela
 * física do aparelho ou tela virtual —; nada aqui pressupõe uma das duas.
 *
 * Todas as coordenadas são unidades abstratas do espaço do alvo (bounds),
 * não pixels nem dp: quem chama define a escala ao mapear para a tela.
 * A zona segura do topo ([TOP_SAFE_ZONE] = 44 unidades) é onde tinta e texto
 * não entram (faixa reservada, ex.: barra de status/controles da chamada).
 */

/** Ponto no espaço abstrato do alvo. */
data class OverlayPoint(val x: Double, val y: Double)

/** Tamanho do espaço do alvo, em unidades abstratas. Deve ser positivo e finito. */
data class OverlayBounds(val width: Double, val height: Double) {
    init {
        require(width.isFinite() && width > 0.0) { "width deve ser finito e > 0: $width" }
        require(height.isFinite() && height > 0.0) { "height deve ser finito e > 0: $height" }
    }
}

/** Motivo de rejeição de uma validação. Rejeitar nunca faz clamp silencioso de coordenada. */
enum class OverlayRejection {
    /** Lista xy ímpar, ou fora de 2..8192 valores. */
    XY_COUNT,
    /** Coordenada NaN ou infinita. */
    NOT_FINITE,
    /** Ponto fora dos bounds (estrito: 0 <= x < width, 0 <= y < height). */
    OUT_OF_BOUNDS,
    /** Ponto dentro da zona segura do topo (y < [TOP_SAFE_ZONE]). */
    TOP_SAFE_ZONE,
    /** Texto vazio ou acima de 8192 caracteres. */
    TEXT_LENGTH,
    /** Anúncio em branco (vazio ou só espaços) ou acima de 8192 caracteres. */
    ANNOUNCEMENT_TEXT,
    /** Tamanho NaN ou infinito (finito fora de 1..64 é clampado, não rejeitado). */
    SIZE_NOT_FINITE,
    /** Modelo fechado por [OverlayModel.close]; reabra com [OverlayModel.open]. */
    CLOSED,
}

/** Resultado de validação: ou o valor aceito (já normalizado), ou o motivo da rejeição. */
sealed interface OverlayValidation<out T> {
    data class Valid<T>(val value: T) : OverlayValidation<T>
    data class Invalid(val reason: OverlayRejection) : OverlayValidation<Nothing>
}

/**
 * Tinta desenhável no overlay. [size] já vem clampado em 1..64 pela validação.
 * Construtores internos: fora deste módulo só se obtém [Ink] via validação
 * ([validateStroke]/[validateText]), nunca fabricando tinta sem validar.
 */
sealed interface Ink {
    val size: Double

    /** Traço livre: [points] na ordem desenhada, pelo menos 1 ponto. */
    data class Stroke internal constructor(
        val points: List<OverlayPoint>,
        override val size: Double,
    ) : Ink

    /** Rótulo de texto ancorado em exatamente 1 ponto. */
    data class Text internal constructor(
        val point: OverlayPoint,
        val text: String,
        override val size: Double,
    ) : Ink
}

/** Anúncio temporário (banner) com instante de início no relógio injetado. */
data class Announcement(val text: String, val startedAtMs: Long) {
    /** Expira exatamente [ANNOUNCEMENT_DURATION_MS] após o início (inclusive). */
    fun isVisibleAt(nowMs: Long): Boolean =
        nowMs >= startedAtMs && nowMs - startedAtMs < ANNOUNCEMENT_DURATION_MS

    fun expiresAtMs(): Long = startedAtMs + ANNOUNCEMENT_DURATION_MS
}

/**
 * Colocação pura do cursor: onde desenhar o retângulo do cursor e onde fica
 * o pivô (a ponta que aponta para o ponto alvo) dentro dele.
 *
 * Por padrão o cursor se estende para baixo-direita a partir do pivô no canto
 * superior-esquerdo. Perto da borda direita ele vira ([flipX]: estende para a
 * esquerda, pivô no canto superior-direito); perto da borda inferior vira
 * ([flipY]: estende para cima, pivô no canto inferior). [origin] é o canto
 * superior-esquerdo do retângulo a desenhar, de modo que
 * `origin + pivotOffset == ponto alvo` sempre.
 */
data class CursorPlacement(
    val origin: OverlayPoint,
    val pivotOffset: OverlayPoint,
    val flipX: Boolean,
    val flipY: Boolean,
)

const val MAX_INK_ITEMS: Int = 64
const val MIN_XY_VALUES: Int = 2
const val MAX_XY_VALUES: Int = 8192
const val MAX_TEXT_LENGTH: Int = 8192
const val MAX_ANNOUNCEMENT_LENGTH: Int = 8192
const val MIN_INK_SIZE: Double = 1.0
const val MAX_INK_SIZE: Double = 64.0

/** Altura da zona segura do topo, em unidades abstratas: tinta/texto exigem y >= 44. */
const val TOP_SAFE_ZONE: Double = 44.0

const val ANNOUNCEMENT_DURATION_MS: Long = 6500L

/** Clampa [size] em 1..64; NaN/infinito é rejeitado, não clampado. */
fun clampInkSize(size: Double): OverlayValidation<Double> =
    if (size.isFinite()) OverlayValidation.Valid(size.coerceIn(MIN_INK_SIZE, MAX_INK_SIZE))
    else OverlayValidation.Invalid(OverlayRejection.SIZE_NOT_FINITE)

private fun checkPoint(point: OverlayPoint, bounds: OverlayBounds): OverlayRejection? = when {
    !point.x.isFinite() || !point.y.isFinite() -> OverlayRejection.NOT_FINITE
    point.x < 0.0 || point.x >= bounds.width || point.y < 0.0 || point.y >= bounds.height ->
        OverlayRejection.OUT_OF_BOUNDS
    point.y < TOP_SAFE_ZONE -> OverlayRejection.TOP_SAFE_ZONE
    else -> null
}

/**
 * Valida uma lista xy achatada `[x0, y0, x1, y1, ...]`: contagem par entre
 * 2 e 8192 valores, tudo finito e estritamente dentro de [bounds] e fora da
 * zona segura do topo. Coordenada fora NÃO é clampada — a lista inteira é
 * rejeitada, para o desenho nunca aparecer deslocado do que foi pedido.
 */
fun validateXy(xy: List<Double>, bounds: OverlayBounds): OverlayValidation<List<OverlayPoint>> {
    if (xy.size % 2 != 0 || xy.size < MIN_XY_VALUES || xy.size > MAX_XY_VALUES) {
        return OverlayValidation.Invalid(OverlayRejection.XY_COUNT)
    }
    val points = ArrayList<OverlayPoint>(xy.size / 2)
    var i = 0
    while (i < xy.size) {
        val point = OverlayPoint(xy[i], xy[i + 1])
        checkPoint(point, bounds)?.let { return OverlayValidation.Invalid(it) }
        points.add(point)
        i += 2
    }
    return OverlayValidation.Valid(points)
}

/** Valida um traço a partir da lista xy achatada; [size] é clampado em 1..64. */
fun validateStroke(
    xy: List<Double>,
    size: Double,
    bounds: OverlayBounds,
): OverlayValidation<Ink.Stroke> {
    val clamped = when (val s = clampInkSize(size)) {
        is OverlayValidation.Valid -> s.value
        is OverlayValidation.Invalid -> return s
    }
    return when (val points = validateXy(xy, bounds)) {
        is OverlayValidation.Valid -> OverlayValidation.Valid(Ink.Stroke(points.value, clamped))
        is OverlayValidation.Invalid -> points
    }
}

/**
 * Valida um rótulo de texto: exatamente 1 ponto (dentro dos bounds e fora da
 * zona segura), texto de 1..8192 caracteres, [size] clampado em 1..64.
 */
fun validateText(
    point: OverlayPoint,
    text: String,
    size: Double,
    bounds: OverlayBounds,
): OverlayValidation<Ink.Text> {
    if (text.isEmpty() || text.length > MAX_TEXT_LENGTH) {
        return OverlayValidation.Invalid(OverlayRejection.TEXT_LENGTH)
    }
    val clamped = when (val s = clampInkSize(size)) {
        is OverlayValidation.Valid -> s.value
        is OverlayValidation.Invalid -> return s
    }
    checkPoint(point, bounds)?.let { return OverlayValidation.Invalid(it) }
    return OverlayValidation.Valid(Ink.Text(point, text, clamped))
}

/** Valida o texto de um anúncio: não-branco e no máximo 8192 caracteres. */
fun validateAnnouncementText(text: String): OverlayValidation<String> =
    if (text.isBlank() || text.length > MAX_ANNOUNCEMENT_LENGTH) {
        OverlayValidation.Invalid(OverlayRejection.ANNOUNCEMENT_TEXT)
    } else {
        OverlayValidation.Valid(text)
    }

/**
 * Cálculo puro do flip do cursor nas bordas. [cursorWidth]/[cursorHeight] são
 * o tamanho do desenho do cursor nas mesmas unidades abstratas. Vira no eixo
 * em que o desenho padrão (baixo-direita) passaria da borda; tocar a borda
 * exatamente (`x + width == bounds.width`) ainda cabe, sem flip.
 * Não clampa a origem: se o cursor for maior que os bounds, a origem pode
 * sair do espaço — cabe à camada de desenho decidir o recorte.
 */
fun cursorPlacement(
    point: OverlayPoint,
    cursorWidth: Double,
    cursorHeight: Double,
    bounds: OverlayBounds,
): CursorPlacement {
    require(cursorWidth.isFinite() && cursorWidth > 0.0) { "cursorWidth finito e > 0: $cursorWidth" }
    require(cursorHeight.isFinite() && cursorHeight > 0.0) { "cursorHeight finito e > 0: $cursorHeight" }
    // Ponto alvo tem de ser finito e estar dentro dos bounds (estrito, como
    // o resto do modelo; zona segura do topo não se aplica ao cursor).
    require(point.x.isFinite() && point.y.isFinite()) { "ponto do cursor finito: $point" }
    require(point.x >= 0.0 && point.x < bounds.width &&
        point.y >= 0.0 && point.y < bounds.height) { "ponto do cursor dentro dos bounds: $point" }
    val flipX = point.x + cursorWidth > bounds.width
    val flipY = point.y + cursorHeight > bounds.height
    val pivotOffset = OverlayPoint(
        x = if (flipX) cursorWidth else 0.0,
        y = if (flipY) cursorHeight else 0.0,
    )
    return CursorPlacement(
        origin = OverlayPoint(point.x - pivotOffset.x, point.y - pivotOffset.y),
        pivotOffset = pivotOffset,
        flipX = flipX,
        flipY = flipY,
    )
}

/**
 * Guarda de tinta com teto de [MAX_INK_ITEMS] itens: ao passar do teto, o
 * item mais antigo sai primeiro (FIFO), sem erro para quem desenha.
 */
class InkStore {
    private val items = ArrayDeque<Ink>()

    val size: Int get() = items.size

    /** Itens do mais antigo para o mais novo (cópia profunda dos pontos). */
    fun snapshot(): List<Ink> = items.map { copyOf(it) }

    /** Acrescenta [ink] (copiado); devolve o item expulso pelo teto, ou null. */
    fun add(ink: Ink): Ink? {
        items.addLast(copyOf(ink))
        return if (items.size > MAX_INK_ITEMS) items.removeFirst() else null
    }

    private fun copyOf(ink: Ink): Ink = when (ink) {
        is Ink.Stroke -> Ink.Stroke(ink.points.toList(), ink.size)
        is Ink.Text -> Ink.Text(ink.point, ink.text, ink.size)
    }

    fun clear() = items.clear()
}

/**
 * Estado do overlay de um alvo: tinta, anúncio vigente e posição do cursor.
 *
 * [clockMs] é injetado (milissegundos monotônicos de quem chama) para o
 * anúncio ser testável sem relógio real. Anunciar de novo substitui o anúncio
 * anterior e reinicia a contagem de [ANNOUNCEMENT_DURATION_MS], mesmo com o
 * mesmo texto.
 *
 * Troca de alvo ([targetChanged]) e fechamento ([close]) limpam tudo —
 * tinta, anúncio e cursor — para nada do alvo anterior vazar para o próximo.
 * Depois de [close], operações são rejeitadas com [OverlayRejection.CLOSED]
 * até [open]; [targetChanged] não reabre um modelo fechado.
 */
class OverlayModel(private val clockMs: () -> Long) {
    private val ink = InkStore()

    /** Tinta corrente (snapshot; mutar a lista devolvida não afeta o modelo). */
    fun inkSnapshot(): List<Ink> = ink.snapshot()

    val inkSize: Int get() = ink.size

    private var announcement: Announcement? = null
    private var cursor: OverlayPoint? = null

    var isClosed: Boolean = false
        private set

    fun open() {
        isClosed = false
    }

    /** Valida e guarda um traço; devolve o item expulso pelo teto FIFO, se houve. */
    fun addStroke(
        xy: List<Double>,
        size: Double,
        bounds: OverlayBounds,
    ): OverlayValidation<Ink?> {
        if (isClosed) return OverlayValidation.Invalid(OverlayRejection.CLOSED)
        return when (val stroke = validateStroke(xy, size, bounds)) {
            is OverlayValidation.Valid -> OverlayValidation.Valid(ink.add(stroke.value))
            is OverlayValidation.Invalid -> stroke
        }
    }

    /** Valida e guarda um rótulo de texto; devolve o item expulso pelo teto FIFO, se houve. */
    fun addText(
        point: OverlayPoint,
        text: String,
        size: Double,
        bounds: OverlayBounds,
    ): OverlayValidation<Ink?> {
        if (isClosed) return OverlayValidation.Invalid(OverlayRejection.CLOSED)
        return when (val label = validateText(point, text, size, bounds)) {
            is OverlayValidation.Valid -> OverlayValidation.Valid(ink.add(label.value))
            is OverlayValidation.Invalid -> label
        }
    }

    /**
     * Mostra [text] como anúncio, substituindo o anterior e reiniciando o
     * prazo de [ANNOUNCEMENT_DURATION_MS] a partir de agora (relógio injetado).
     */
    fun announce(text: String): OverlayValidation<Announcement> {
        if (isClosed) return OverlayValidation.Invalid(OverlayRejection.CLOSED)
        return when (val valid = validateAnnouncementText(text)) {
            is OverlayValidation.Valid -> {
                val shown = Announcement(valid.value, clockMs())
                announcement = shown
                OverlayValidation.Valid(shown)
            }
            is OverlayValidation.Invalid -> valid
        }
    }

    /** Anúncio visível agora, ou null se não há ou já expirou (expirado é descartado). */
    fun currentAnnouncement(): Announcement? {
        val current = announcement ?: return null
        if (!current.isVisibleAt(clockMs())) {
            announcement = null
            return null
        }
        return current
    }

    /**
     * Move o cursor para [point]: bounds estritos, mas a zona segura do topo
     * NÃO se aplica — apontar para a faixa do topo é uso legítimo do cursor;
     * a zona só barra tinta e texto desenhados.
     */
    fun moveCursor(point: OverlayPoint, bounds: OverlayBounds): OverlayValidation<OverlayPoint> {
        if (isClosed) return OverlayValidation.Invalid(OverlayRejection.CLOSED)
        val rejection = checkPoint(point, bounds)
        if (rejection != null && rejection != OverlayRejection.TOP_SAFE_ZONE) {
            return OverlayValidation.Invalid(rejection)
        }
        cursor = point
        return OverlayValidation.Valid(point)
    }

    fun cursorPoint(): OverlayPoint? = cursor

    /** O alvo mudou: limpa tinta, anúncio e cursor. Não reabre modelo fechado. */
    fun targetChanged() = clearAll()

    /** Fecha o overlay: limpa tudo e rejeita operações até [open]. */
    fun close() {
        clearAll()
        isClosed = true
    }

    private fun clearAll() {
        ink.clear()
        announcement = null
        cursor = null
    }
}
