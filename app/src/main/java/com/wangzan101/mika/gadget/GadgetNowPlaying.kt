package com.wangzan101.mika.gadget

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import com.darlisonfarich.gadgetlink.commands.CommandException
import com.darlisonfarich.gadgetlink.commands.ErrorCode
import com.darlisonfarich.gadgetlink.commands.NowPlaying
import com.wangzan101.mika.core.access.AppAccessState
import com.wangzan101.mika.core.shell.PhoneMedia
import com.wangzan101.mika.core.uistate.ScreenSnapshot

/**
 * phone.now_playing no app (build 70): a fonte primária é a rota que já existe — o ajudante shell lê as
 * sessões de mídia do sistema (IMikaShell.mediaSessions, transação 55, desde a build 64). Nenhuma
 * permissão nova, nenhum NotificationListenerService: sem ajudante, o app sozinho não lista sessão de
 * outro app, e aí só o fallback de acessibilidade (player visível na janela do agente) pode responder.
 *
 * Privacidade: a seleção roda sobre pacote/estado/tempos, sem título; o pacote selecionado passa pelo
 * AppAccess antes de título/artista/nome do app serem lidos — bloqueado recusa sem vazar nada e sem
 * reportar outro player permitido no lugar. Sem fonte nenhuma (sem ajudante e sem player visível) a
 * resposta é unavailable helper_required, nunca um state=none inventado; none só com evidência
 * (ajudante leu e não há sessão, e o fallback não achou player). Build 71: ajudante de pé mas a
 * leitura das sessões falhou (neste aparelho o shell não tem MEDIA_CONTENT_CONTROL e a rota Binder
 * lançava SecurityException; o ajudante agora cai para o `dumpsys media_session`) é
 * unavailable helper_media_sessions_failed — falha nomeada, não "sem ajudante".
 */
internal object GadgetNowPlaying {

    /** As sessões como vieram do ajudante, arrays paralelos já defensivos (ajudante antigo: sem tempos). */
    class RawSessions(
        val packages: List<String>,
        val states: List<Int>,
        val titles: List<String?>?,
        val artists: List<String?>?,
        val positions: List<Long>?,
        val durations: List<Long>?,
        val positionUpdatedAts: List<Long>?,
        val speeds: List<Float>?,
    )

    /**
     * O Bundle da transação 55 em arrays; null quando não dá para ler (sem ajudante ou leitura
     * falhou). Build 71, alinhamento: `states` é obrigatório (o ajudante sempre manda) — ausente ou
     * com tamanho diferente de `packages` é falha (null), nunca evidência de "nenhuma sessão" nem
     * estado inventado por índice. Array opcional com tamanho divergente é descartado inteiro
     * (null): título/tempo de outro índice não pode colar na sessão selecionada.
     */
    fun fromBundle(bundle: Bundle?): RawSessions? {
        val b = bundle ?: return null
        val packages = runCatching { b.getStringArray("packages") }.getOrNull() ?: return null
        val states = runCatching { b.getIntArray("states") }.getOrNull() ?: return null
        if (states.size != packages.size) return null
        fun <T> aligned(values: List<T>?): List<T>? = values?.takeIf { it.size == packages.size }
        return RawSessions(
            packages = packages.toList(),
            states = states.toList(),
            titles = aligned(runCatching { b.getStringArray("titles") }.getOrNull()?.toList()),
            artists = aligned(runCatching { b.getStringArray("artists") }.getOrNull()?.toList()),
            positions = aligned(runCatching { b.getLongArray("positions") }.getOrNull()?.toList()),
            durations = aligned(runCatching { b.getLongArray("durations") }.getOrNull()?.toList()),
            positionUpdatedAts = aligned(runCatching { b.getLongArray("positionUpdatedAts") }.getOrNull()?.toList()),
            speeds = aligned(runCatching { b.getFloatArray("speeds") }.getOrNull()?.toList()),
        )
    }

    /**
     * Resolve a resposta: sessão selecionada (janela do agente > tocando > mais recente; sessão
     * STATE_NONE nunca é selecionada), senão o [fallback] de acessibilidade (só evidência
     * positiva), senão none com evidência ou a recusa [unavailableReason] sem fonte (build 71: o
     * host passa helper_media_sessions_failed quando o ajudante está de pé mas a leitura das
     * sessões falhou). [labelFor] só é chamado depois do AppAccess aprovar o pacote.
     */
    suspend fun resolve(
        raw: RawSessions?,
        agentPackages: Set<String>,
        access: AppAccessState,
        labelFor: (String) -> String?,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        unavailableReason: String = "helper_required",
        fallback: suspend () -> NowPlaying.Reading?,
    ): NowPlaying.Reading {
        val candidates = raw?.packages?.mapIndexed { i, pkg ->
            NowPlaying.Session(
                pkg = pkg,
                state = NowPlaying.stateOf(raw.states.getOrElse(i) { 0 }),
                positionMs = raw.positions?.getOrNull(i)?.takeIf { it >= 0 },
                durationMs = raw.durations?.getOrNull(i)?.takeIf { it > 0 },
                updatedAtMs = raw.positionUpdatedAts?.getOrNull(i)?.takeIf { it > 0 } ?: 0L,
                speed = raw.speeds?.getOrNull(i) ?: 0f,
                index = i,
            )
        }.orEmpty()
        val selected = NowPlaying.select(candidates, agentPackages)
        if (selected != null && raw != null) {
            // Bloqueado recusa aqui: nada de título/artista/nome, e nenhum outro player entra no lugar.
            access.denial(selected.pkg)?.let { throw CommandException(ErrorCode.LOCAL_GATE_DENIED, it.code) }
            val filled = selected.copy(
                title = PhoneMedia.clean(raw.titles?.getOrNull(selected.index)),
                artist = PhoneMedia.clean(raw.artists?.getOrNull(selected.index)),
                appLabel = labelFor(selected.pkg),
            )
            return NowPlaying.Reading.fromSession(filled, nowElapsedMs)
        }
        val fromScreen = try {
            fallback()
        } catch (e: CommandException) {
            // O ajudante já provou que não há sessão: uma tela instável no fallback não apaga essa
            // evidência. Recusa de portão (protegida, bloqueada, em uso) continua recusando.
            if (raw != null && e.code == ErrorCode.STALE_SNAPSHOT) null else throw e
        }
        if (fromScreen != null) return fromScreen
        if (raw != null) return NowPlaying.Reading.none("no_media_session")
        throw CommandException(ErrorCode.UNAVAILABLE, unavailableReason)
    }

    /**
     * A extração do fallback sobre o snapshot já checado (um único checkedPeek no host): o parser puro
     * decide se há player; o pacote da janela passa pelo AppAccess antes de qualquer título sair.
     */
    fun fromSnapshot(snapshot: ScreenSnapshot, access: AppAccessState, labelFor: (String) -> String?): NowPlaying.Reading? {
        val pkg = snapshot.packageName ?: return null
        access.denial(pkg)?.let { throw CommandException(ErrorCode.LOCAL_GATE_DENIED, it.code) }
        // A árvore completa das janelas, não a lista de elementos: um SeekBar sem rótulo não vira
        // elemento (nada de nome nem interação), mas o nó continua na árvore — e é ele que marca o
        // player. Sem rangeInfo inventado: tempos só do nome do nó ou dos rótulos ao lado.
        // Só janelas application DO pacote do snapshot (o que passou pelo AppAccess): janela de
        // outro app na mesma tela nunca empresta título/estado a este pacote; havendo janela
        // ativa/focada do pacote, é ela (diálogo do mesmo app não mistura). Elemento secret fica
        // fora com a subárvore inteira.
        val pkgWindows = snapshot.windows.filter { it.type == "application" && it.packageName == pkg }
        val appWindows = pkgWindows.filter { it.active || it.focused }.ifEmpty { pkgWindows }
        val elements = if (appWindows.isNotEmpty()) {
            val out = ArrayList<NowPlaying.A11yElement>()
            fun visit(node: com.wangzan101.mika.core.uistate.UiTreeNode) {
                if (node.secret) return
                out += NowPlaying.A11yElement(
                    role = node.role,
                    name = node.text ?: node.description ?: "",
                    left = node.bounds.getOrElse(0) { 0 },
                    top = node.bounds.getOrElse(1) { 0 },
                    right = node.bounds.getOrElse(2) { 0 },
                    bottom = node.bounds.getOrElse(3) { 0 },
                    clickable = node.clickable,
                )
                node.children.forEach(::visit)
            }
            appWindows.forEach { window -> window.nodes.forEach(::visit) }
            out
        } else if (snapshot.windows.any { it.type == "application" }) {
            // Há janela de app, mas nenhuma do pacote aprovado: não ler a dos outros nem a lista
            // de elementos (que pode vir delas) — sem player evidenciado neste pacote.
            return null
        } else {
            snapshot.elements.filter { !it.secret }.map {
                NowPlaying.A11yElement(
                    role = it.role,
                    name = it.name,
                    left = it.bounds.getOrElse(0) { 0 },
                    top = it.bounds.getOrElse(1) { 0 },
                    right = it.bounds.getOrElse(2) { 0 },
                    bottom = it.bounds.getOrElse(3) { 0 },
                    clickable = it.clickable,
                )
            }
        }
        val reading = NowPlaying.parseAccessibility(elements, pkg, appLabel = null) ?: return null
        return reading.copy(appLabel = labelFor(pkg))
    }

    /** O nome do app como o celular o mostra; só depois do AppAccess aprovar o pacote. */
    fun label(context: Context, pkg: String): String? = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrNull()?.let { PhoneMedia.clean(it, 60) }

    /** Para a Diagnostics: a rota do ajudante está de pé? Sem pacote, título ou artista. */
    fun helperRouteLine(helperUp: Boolean): String =
        "now playing route: " + if (helperUp) "helper media sessions" else "helper down (accessibility fallback only)"
}
