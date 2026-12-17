package com.wangzan101.mika.core.live

/**
 * Portão de entrada da sessão ao vivo (lógica pura, sem Android): garante que um gesto só é
 * despachado sobre o frame que o agente realmente viu — nunca sobre um frame velho.
 *
 * Desenho (adaptado do Joyride): toda observação válida carrega um [ObservationToken] com a
 * geração corrente. Qualquer coisa que torne a observação obsoleta — alvo mudou de lugar ou de
 * identidade, toque físico do usuário, resize, fim da sessão — avança a geração (ou a fecha em
 * -1), e token de geração antiga não passa mais no [dispatch]. Cancelar é a exceção: [cancel]
 * sempre passa, mesmo fechado ou com token velho, porque parar um gesto nunca pode ficar preso
 * atrás do portão.
 *
 * - [generation] é -1 com o portão fechado (antes do [begin] e depois do [end]);
 * - as gerações vêm de um serial monotônico que nunca volta nem se repete, nem entre sessões:
 *   reabrir não ressuscita token antigo;
 * - [observe] só invalida quando o alvo ou os bounds mudaram de verdade — observar a mesma
 *   coisa de novo devolve o mesmo token e não derruba o frame aceito;
 * - [interruptInput] (toque físico) invalida a observação e cancela o gesto em curso pelo
 *   callback [onCancelGesture];
 * - [resize] zera o frame aceito: coordenada calculada no tamanho antigo não vale no novo;
 * - [acceptFrame] só aceita frame de epoch estritamente maior que o último aceito, então
 *   frame atrasado/fora de ordem não substitui o corrente;
 * - [dispatch] exige portão aberto, token da observação corrente e um frame aceito DEPOIS
 *   dessa observação — frame aceito antes do [observe] (inclusive o primeiro) não libera,
 *   e observar sem frame novo depois de uma invalidação também não;
 * - toda invalidação (restart no [begin], alvo mudou, [resize], frame de tamanho novo)
 *   chama [onCancelGesture] fora do lock, como [interruptInput]/[end].
 *
 * Thread-safe: a checagem e a ação do [dispatch] rodam sob o mesmo lock, então um
 * [interruptInput] concorrente ou entra antes (e o dispatch é recusado) ou depois (e cancela
 * o gesto já despachado pelo callback) — nunca no meio.
 */
class InputGate(private val onCancelGesture: () -> Unit = {}) {

    /** Retângulo do alvo observado, em pixels da superfície. */
    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /**
     * Token de uma observação: só vale enquanto [generation] for a geração corrente do portão.
     * Quem observa guarda o token e o apresenta no [dispatch]; não se fabrica token à mão.
     */
    data class ObservationToken(val generation: Long, val targetKey: String?, val bounds: Bounds?)

    /** Frame aceito: epoch da fonte e tamanho; [generation] é a geração em que foi aceito. */
    data class Frame(val epoch: Long, val width: Int, val height: Int, val generation: Long)

    private val lock = Any()

    /** Serial monotônico das gerações; nunca zera, nem entre sessões. */
    private var serial = 0L

    /** Geração corrente, ou -1 com o portão fechado. */
    var generation: Long = CLOSED
        private set

    /** Última observação (alvo + bounds) da geração corrente, ou null se ainda não observou. */
    private var observed: ObservationToken? = null

    /** Frame aceito na geração corrente, ou null (nenhum ainda, ou zerado por resize/invalidação). */
    var frame: Frame? = null
        private set

    /** Frame corrente foi aceito depois da observação corrente (só então libera dispatch). */
    private var frameAfterObserve = false

    /** Maior epoch já aceito, em qualquer sessão: frame velho nunca volta a ser aceito. */
    private var lastEpoch = Long.MIN_VALUE

    /** Tamanho esperado da superfície (último [resize]/frame); 0 = ainda desconhecido. */
    private var surfaceWidth = 0
    private var surfaceHeight = 0

    /** Portão aberto (entre [begin] e [end]). */
    val isOpen: Boolean get() = synchronized(lock) { generation != CLOSED }

    /**
     * Abre o portão numa geração nova e devolve o token inicial (sem alvo observado).
     * Chamar com o portão já aberto reinicia a sessão: invalida token e frame anteriores.
     */
    fun begin(): ObservationToken {
        var restart = false
        val token = synchronized(lock) {
            restart = generation != CLOSED
            generation = ++serial
            observed = null
            frame = null
            frameAfterObserve = false
            ObservationToken(generation, null, null)
        }
        if (restart) onCancelGesture()
        return token
    }

    /**
     * Registra a observação do alvo [targetKey] nos [bounds] e devolve o token dela, ou null
     * com o portão fechado. Se alvo/bounds são os mesmos da observação corrente, nada muda:
     * mesmo token, frame aceito continua valendo. Se mudaram, a geração avança e o frame
     * aceito é zerado — o gesto seguinte precisa de um frame novo, já com o alvo no lugar novo.
     */
    fun observe(targetKey: String?, bounds: Bounds?): ObservationToken? {
        var invalidated = false
        val token = synchronized(lock) {
            if (generation == CLOSED) return null
            val current = observed
            if (current != null && current.targetKey == targetKey && current.bounds == bounds) {
                return current
            }
            if (current != null) {
                invalidateLocked()
                invalidated = true
            }
            // Observação nova (inclusive a primeira): frame anterior não libera.
            frameAfterObserve = false
            ObservationToken(generation, targetKey, bounds).also { observed = it }
        }
        if (invalidated) onCancelGesture()
        return token
    }

    /** Token da observação corrente, ou null se fechado ou ainda sem observação nesta geração. */
    fun currentToken(): ObservationToken? = synchronized(lock) {
        if (generation == CLOSED) null else observed
    }

    /** [token] ainda é o da geração corrente (portão aberto e nada invalidou desde então). */
    fun isCurrent(token: ObservationToken?): Boolean = synchronized(lock) {
        token != null && generation != CLOSED && token.generation == generation
    }

    /**
     * Toque físico do usuário: ele manda na tela. Invalida a observação (geração avança, frame
     * zera, alvo esquecido) e cancela o gesto em curso pelo callback — mesmo com o portão
     * fechado, porque pode haver gesto residual para parar. O callback roda fora do lock.
     */
    fun interruptInput() {
        synchronized(lock) {
            if (generation != CLOSED) {
                invalidateLocked()
                observed = null
            }
        }
        onCancelGesture()
    }

    /**
     * Superfície mudou de tamanho: zera o frame aceito e invalida a observação (bounds e
     * coordenadas do tamanho antigo não valem). Mesmo tamanho é no-op. Fechado, só registra
     * o tamanho para a próxima sessão.
     */
    fun resize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        var invalidated = false
        synchronized(lock) {
            if (width == surfaceWidth && height == surfaceHeight) return
            surfaceWidth = width
            surfaceHeight = height
            frame = null
            frameAfterObserve = false
            if (generation != CLOSED) {
                invalidateLocked()
                observed = null
                invalidated = true
            }
        }
        if (invalidated) onCancelGesture()
    }

    /**
     * Aceita um frame da fonte. Recusa (false) com o portão fechado, tamanho inválido ou
     * [epoch] que não seja estritamente maior que o último aceito — frame atrasado não
     * substitui o corrente. Frame de tamanho diferente do registrado conta como resize:
     * invalida a observação antes de aceitar, e o token passa a ser o da geração nova
     * (quem tinha token velho precisa observar de novo).
     */
    fun acceptFrame(epoch: Long, width: Int, height: Int): Boolean {
        var invalidated = false
        val accepted = synchronized(lock) {
            if (generation == CLOSED || width <= 0 || height <= 0 || epoch <= lastEpoch) {
                return false
            }
            if (surfaceWidth != 0 && (width != surfaceWidth || height != surfaceHeight)) {
                invalidateLocked()
                observed = null
                invalidated = true
            }
            surfaceWidth = width
            surfaceHeight = height
            lastEpoch = epoch
            frame = Frame(epoch, width, height, generation)
            // Só libera se já havia observação corrente; frame antes do observe, não.
            frameAfterObserve = observed != null && !invalidated
            true
        }
        if (invalidated) onCancelGesture()
        return accepted
    }

    /**
     * O gesto de [token] pode ser despachado agora: portão aberto, token da geração corrente
     * e frame aceito já nesta geração (frame de antes da última invalidação não conta).
     */
    fun canDispatch(token: ObservationToken?): Boolean = synchronized(lock) { canDispatchLocked(token) }

    /**
     * Despacha [action] só se [canDispatch]; devolve se despachou. Checagem e ação sob o
     * mesmo lock: um [interruptInput] concorrente não fura entre uma e outra.
     */
    fun dispatch(token: ObservationToken?, action: () -> Unit): Boolean = synchronized(lock) {
        if (!canDispatchLocked(token)) return false
        action()
        true
    }

    /**
     * Cancela o gesto em curso: sempre passa — portão fechado, token velho ou null não
     * seguram um cancelamento. Roda [action] (se dada) e o callback [onCancelGesture].
     */
    fun cancel(action: () -> Unit = {}) {
        action()
        onCancelGesture()
    }

    /**
     * Fecha o portão: geração volta a -1, observação e frame são esquecidos e o gesto em
     * curso é cancelado pelo callback. Idempotente; o serial não volta, então a próxima
     * sessão nasce numa geração maior que qualquer token já emitido.
     */
    fun end() {
        val wasOpen = synchronized(lock) {
            val open = generation != CLOSED
            generation = CLOSED
            observed = null
            frame = null
            frameAfterObserve = false
            open
        }
        if (wasOpen) onCancelGesture()
    }

    private fun canDispatchLocked(token: ObservationToken?): Boolean =
        token != null &&
            generation != CLOSED &&
            token == observed &&
            token.generation == generation &&
            frameAfterObserve &&
            frame?.generation == generation

    /** Avança a geração e zera o frame; quem chama decide se esquece também a observação. */
    private fun invalidateLocked() {
        generation = ++serial
        frame = null
        frameAfterObserve = false
    }

    companion object {
        /** [generation] com o portão fechado. */
        const val CLOSED = -1L
    }
}
