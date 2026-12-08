package com.wangzan101.mika.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.darlisonfarich.gadgetlink.GadgetStateSnapshot
import com.darlisonfarich.gadgetlink.noise.SupervisorState
import com.wangzan101.mika.core.shell.BackgroundSurvival
import com.wangzan101.mika.core.shell.BuiltinShellStatus
import com.wangzan101.mika.gadget.GadgetBackgroundState
import com.wangzan101.mika.gadget.GadgetLink
import com.wangzan101.mika.cap.phone.PhoneServices
import com.wangzan101.mika.gadget.GadgetPhoneAccess
import com.wangzan101.mika.settings.AccessibilityState
import com.wangzan101.mika.settings.SystemStatus
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Novo design do Manus (build 72), aprovado no protótipo: em 3 segundos ele sabe
 * como está, qual o próximo passo e como parar. Quatro abas grandes, cartões de
 * uma linha, busca por sinônimo e diagnóstico em camadas. A lógica continua a
 * mesma: os controles existentes ([GadgetLinkControls]) moram na aba Conectar e
 * o texto completo do diagnóstico segue atrás de um toque.
 */
@Composable
fun ManusHomeScreen(
    status: SystemStatus,
    taskBusy: Boolean,
    onStopTask: () -> Unit,
    onOpenPhoneSetup: () -> Unit,
    diagnostics: () -> String,
    onBack: () -> Unit,
) {
    val c = MikaTheme.colors
    val context = LocalContext.current
    var tab by rememberSaveable { mutableStateOf(ManusTab.Inicio) }
    var generation by remember { mutableIntStateOf(0) }
    var showDiagnostics by remember { mutableStateOf(false) }
    val phase by GadgetLink.phase.collectAsState()
    val link by GadgetLink.link.collectAsState()

    // Leitura real das pernas; até terminar, o título é NÃO VERIFICADO.
    val snapshot by produceState<ManusSnapshot?>(null, generation, phase, link, status, taskBusy) {
        value = null
        value = withContext(Dispatchers.IO) {
            val paired = runCatching { GadgetStateSnapshot.isPaired(GadgetLink.state(context)) }.getOrNull()
            val control = runCatching { GadgetPhoneAccess.controlEnabled(context) }.getOrNull()
            val writes = runCatching { GadgetPhoneAccess.writesEnabled(context) }.getOrNull()
            val battery = GadgetBackgroundState.batteryUnrestricted(context)
            ManusSnapshot(
                legs = listOf(
                    ManusLegStatus(
                        ManusLeg.Pareamento,
                        when {
                            link == SupervisorState.INVALID_PAIRING || link == SupervisorState.NOT_PAIRED -> LegState.Falhou
                            paired == null && phase != GadgetLink.Phase.PAIRED -> LegState.NaoTestado
                            paired == true || phase == GadgetLink.Phase.PAIRED -> LegState.Ok
                            else -> LegState.Falhou
                        },
                        when {
                            link == SupervisorState.INVALID_PAIRING -> "O pareamento salvo não serve mais. Pareie de novo."
                            paired == true || phase == GadgetLink.Phase.PAIRED -> "Pareamento salvo neste celular."
                            paired == null -> "Não consegui conferir o pareamento."
                            else -> "Este celular ainda não pareou com o Muse."
                        },
                    ),
                    ManusLegStatus(
                        ManusLeg.Conexao,
                        if (link == SupervisorState.REGISTERED) LegState.Ok else LegState.Falhou,
                        when (link) {
                            SupervisorState.REGISTERED -> "Conectado ao Muse agora."
                            null, SupervisorState.STOPPED -> "A conexão está desligada."
                            SupervisorState.NOT_PAIRED -> "Sem pareamento, não conecta."
                            SupervisorState.INVALID_PAIRING -> "O pareamento salvo não serve mais."
                            SupervisorState.NO_VM -> "O Muse não achou sua máquina."
                            SupervisorState.WAITING_TO_RECONNECT -> "Caiu; tentando voltar sozinho."
                            else -> "Conectando…"
                        },
                    ),
                    ManusLegStatus(
                        ManusLeg.Controle,
                        when {
                            control == null || writes == null -> LegState.NaoTestado
                            control && writes -> LegState.Ok
                            else -> LegState.Falhou
                        },
                        when {
                            control == null || writes == null -> "Não consegui conferir o controle."
                            control && writes -> "O agente pode ver e usar este celular."
                            control -> "Só observação: a escrita está desligada."
                            else -> "O agente não pode usar este celular."
                        },
                    ),
                    ManusLegStatus(
                        ManusLeg.Ajudante,
                        if (status.builtinShell == BuiltinShellStatus.Running) LegState.Ok else LegState.Falhou,
                        if (status.builtinShell == BuiltinShellStatus.Running) "Ajudante ligado." else "Ajudante parado.",
                    ),
                    ManusLegStatus(
                        ManusLeg.Acessibilidade,
                        if (status.accessibility == AccessibilityState.On && status.sdkInt >= 31) LegState.Ok else LegState.Falhou,
                        when {
                            status.sdkInt < 31 -> "Este Android é antigo demais para o controle."
                            status.accessibility == AccessibilityState.On -> "Acessibilidade ligada."
                            status.accessibility == AccessibilityState.EnabledNotRunning -> "Ligada nas configurações, mas parada. Desligue e ligue de novo."
                            else -> "Falta permitir a acessibilidade."
                        },
                    ),
                    ManusLegStatus(
                        ManusLeg.Notificacoes,
                        if (status.notificationsAllowed && !status.attentionLowered && !status.resultLowered) LegState.Ok else LegState.Falhou,
                        when {
                            !status.notificationsAllowed -> "Notificações desligadas."
                            status.attentionLowered || status.resultLowered -> "Canal de aviso rebaixado: pode não aparecer."
                            else -> "Notificações permitidas."
                        },
                    ),
                    ManusLegStatus(
                        ManusLeg.Bateria,
                        if (battery == "yes") LegState.Ok else LegState.Falhou,
                        when (battery) {
                            "yes" -> "Bateria sem restrição."
                            "no" -> "O sistema pode matar o Manus em segundo plano."
                            else -> "Não consegui conferir a bateria."
                        },
                        degradante = true,
                    ),
                ),
                verificado = true,
                verificadoAs = SimpleDateFormat("HH:mm", Locale("pt", "BR")).format(Date()),
                tarefaRodando = taskBusy,
            )
        }
    }
    // Reverifica sozinho ao voltar de uma tela de permissão e de tempos em tempos.
    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000)
            generation++
        }
    }

    val snap = snapshot ?: ManusSnapshot(emptyList(), verificado = false, tarefaRodando = taskBusy)
    val baseVerdict = ManusStatus.verdict(snap)
    val phone = remember { PhoneServices.of(context) }
    var bankState by remember(generation) { mutableStateOf(phone.shellManager.bankModeState()) }
    val verdict = if (bankState.active) ManusVerdict(
        "MODO BANCO",
        if (bankState.fullyPaused) "Manus pausado de propósito. Isso não garante que o banco aceite."
        else "Algo ainda está ligado — não abra o banco ainda.",

        "Sair do Modo Banco", ManusTab.Inicio, 0, false,
    ) else baseVerdict

    Column(Modifier.fillMaxSize().background(c.bg).statusBarsPadding().imePadding()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MikaButton("Voltar", onBack, Modifier.heightIn(min = 56.dp).testTag("manus-back"), kind = ButtonKind.Tonal)
            Spacer(Modifier.weight(1f))
            Text("Manus", style = MikaType.Title, color = c.ink)
            Spacer(Modifier.weight(1f))
            MikaButton("Verificar", { generation++ }, Modifier.heightIn(min = 56.dp).testTag("manus-verify"), kind = ButtonKind.Tonal)
        }

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (tab) {
                ManusTab.Inicio -> InicioTab(
                    verdict = verdict,
                    snapshot = snap,
                    bankState = bankState,
                    onBankMode = { activate ->
                        if (activate) {
                            // Capture the link INTENTION (persisted), not its transient state:
                            // a link momentarily down still comes back on exit.
                            val linkWasOn = GadgetLink.linkEnabled(context)
                            // bank_mode=true persisted FIRST (with the captured intention),
                            // only then the rest of the teardown.
                            bankState = phone.shellManager.enterBankMode(linkWasOn)
                            runCatching { phone.pairing.end() }
                            if (taskBusy) onStopTask()
                            runCatching { GadgetLink.disconnect(context) }
                            runCatching { GadgetLink.close(context) }
                        } else {
                            bankState = phone.shellManager.exitBankMode()
                            if (com.wangzan101.mika.settings.FeatureFlags.get(context).bankLinkWasOn() &&
                                GadgetLink.hasPairing(context)
                            ) {
                                runCatching { GadgetLink.connect(context) }
                            }
                        }
                        generation++
                    },
                    onNext = {
                        when {
                            bankState.active -> {
                                bankState = phone.shellManager.exitBankMode()
                                if (com.wangzan101.mika.settings.FeatureFlags.get(context).bankLinkWasOn() &&
                                    GadgetLink.hasPairing(context)
                                ) {
                                    runCatching { GadgetLink.connect(context) }
                                }
                                generation++
                            }
                            verdict.proximoPasso == "Verificar agora" -> generation++
                            else -> tab = verdict.proximaAba
                        }
                    },
                    onOpenFunction = { tab = it },
                )
                ManusTab.Conectar -> {
                    Text("Conectar", style = MikaType.LargeTitle, color = c.ink)
                    if (bankState.active) {
                        Text("Modo Banco ativo: saia dele no Início para conectar.", style = MikaType.Body, color = c.ink2)
                    } else {
                        Text("Parear, conectar e o controle do celular.", style = MikaType.Body, color = c.ink2)
                        GadgetLinkControls(reload = { generation++ }, onOpenHelperSetup = onOpenPhoneSetup)
                    }
                }
                ManusTab.Permissoes -> if (bankState.active) {
                    Text("Permissões", style = MikaType.LargeTitle, color = c.ink)
                    Text(
                        when {
                            bankState.fullyPaused ->
                                "Modo Banco ativo: acessibilidade desligada de propósito. Saia dele no Início para mexer aqui."
                            bankState.accessibilityOn ->
                                "Modo Banco ativo, mas a acessibilidade ainda está ligada — não abra o banco ainda. Saia dele no Início para mexer aqui."
                            else ->
                                "Modo Banco ativo: acessibilidade desligada, mas algo ainda está ligado — não abra o banco ainda. Saia dele no Início para mexer aqui."
                        },
                        style = MikaType.Body, color = c.ink2,
                    )
                } else PermissoesTab(snap, onOpenPhoneSetup)
                ManusTab.Diagnostico -> DiagnosticoTab(
                    snapshot = snap,
                    verdict = verdict,
                    onVerify = { generation++ },
                    onFullText = { showDiagnostics = true },
                    onGoTab = { tab = it },
                )
            }
            Spacer(Modifier.height(8.dp))
        }

        // PARAR sempre visível e achável.
        run {
            val canStop = taskBusy || (link != null && link != SupervisorState.STOPPED) ||
                (phase != GadgetLink.Phase.OFF && phase != GadgetLink.Phase.PAIRED && phase != GadgetLink.Phase.ERROR)
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                MikaButton(
                    "PARAR",
                    {
                        if (taskBusy) onStopTask()
                        runCatching { GadgetLink.disconnect(context) }
                        runCatching { GadgetLink.close(context) }
                        Toast.makeText(context, "Parando tarefa e link.", Toast.LENGTH_SHORT).show()
                        generation++
                    },
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("manus-stop")
                        .semantics { contentDescription = "Parar a tarefa e o link" },
                    enabled = canStop,
                )
                if (!canStop) Text("Nada rodando agora.", style = MikaType.Body, color = c.ink2)
            }
        }

        // Navegação inferior: 4 abas grandes, ícone em palavra + rótulo.
        Row(
            Modifier.fillMaxWidth().background(c.surface).navigationBarsPadding()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ManusTab.entries.forEach { t ->
                val isSelected = t == tab
                Column(
                    Modifier.weight(1f).heightIn(min = 56.dp)
                        .background(if (isSelected) c.accentSoft else c.surface, RoundedCornerShape(14.dp))
                        .border(1.dp, if (isSelected) c.accent else c.edge, RoundedCornerShape(14.dp))
                        .clickable { tab = t }
                        .padding(vertical = 8.dp)
                        .testTag("manus-tab-${t.name}")
                        .semantics(mergeDescendants = true) { contentDescription = "Aba ${t.label}"; role = Role.Tab; selected = isSelected },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        when (t) {
                            ManusTab.Inicio -> "●"
                            ManusTab.Conectar -> "⇄"
                            ManusTab.Permissoes -> "✓"
                            ManusTab.Diagnostico -> "≡"
                        },
                        style = MikaType.BodyStrong,
                        color = if (isSelected) c.accent else c.ink2,
                    )
                    Text(
                        t.label,
                        style = if (isSelected) MikaType.BodyStrong else MikaType.Body,
                        color = if (isSelected) c.ink else c.ink2,
                    )
                }
            }
        }
    }

    if (showDiagnostics) {
        DiagnosticsSheet(load = diagnostics, onDismiss = { showDiagnostics = false })
    }
}

@Composable
private fun InicioTab(
    verdict: ManusVerdict,
    snapshot: ManusSnapshot,
    bankState: com.wangzan101.mika.cap.phone.setup.BuiltinShellManager.BankModeState,
    onBankMode: (Boolean) -> Unit,
    onNext: () -> Unit,
    onOpenFunction: (ManusTab) -> Unit,
) {
    val c = MikaTheme.colors
    val (bg, fg) = when {
        verdict.pronto -> c.okSoft to c.ink
        verdict.titulo == "DEGRADADO" || verdict.titulo == "NÃO VERIFICADO" || verdict.titulo == "MODO BANCO" -> c.warnSoft to c.ink
        else -> c.badSoft to c.ink
    }
    Column(
        Modifier.fillMaxWidth().background(bg, RoundedCornerShape(20.dp)).padding(20.dp)
            .semantics { contentDescription = "Estado: ${verdict.titulo}. ${verdict.motivo}" },
    ) {
        Text(
            verdict.titulo,
            style = TextStyle(fontSize = 36.sp, lineHeight = 40.sp, fontWeight = FontWeight.Bold),
            color = fg,
            modifier = Modifier.testTag("manus-status"),
        )
        Text(verdict.motivo, style = MikaType.Body, color = c.ink2, modifier = Modifier.padding(top = 6.dp))
        if (verdict.problemas > 0) {
            Text(
                if (verdict.problemas == 1) "1 problema" else "${verdict.problemas} problemas",
                style = MikaType.BodyStrong, color = c.ink, modifier = Modifier.padding(top = 4.dp),
            )
        }
        verdict.proximoPasso?.let { passo ->
            MikaButton(
                passo, onNext,
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(top = 14.dp).testTag("manus-next"),
            )
        }
    }

    Column(
        Modifier.fillMaxWidth().background(c.surface, RoundedCornerShape(20.dp))
            .border(1.dp, c.edge, RoundedCornerShape(20.dp)).padding(20.dp),
    ) {
        Text("Modo Banco", style = MikaType.BodyStrong, color = c.ink)
        Text(
            when {
                bankState.fullyPaused -> "Ativo: acessibilidade, overlay e helper pausados. Depuração mantida."
                bankState.active -> "Ativo, mas algo ainda está ligado. Confira abaixo."
                else -> "Um toque pausa acessibilidade, overlay e helper para usar banco sem interferência."
            },
            style = MikaType.Body, color = c.ink2, modifier = Modifier.padding(top = 6.dp),
        )
        Text(
            "Acessibilidade ${if (bankState.accessibilityOn) "ligada" else "desligada"} · " +
                "Overlay ${if (bankState.overlayOn) "ligado" else "desligado"} · " +
                "Helper ${if (bankState.helperRunning) "ligado" else "parado"}${if (bankState.launchInFlight) " (subindo)" else ""} · " +
                "Depuração sem fio ${if (bankState.wirelessDebuggingOn) "ligada" else "desligada"} · " +
                "USB ${if (bankState.usbDebuggingOn) "ligada" else "desligada"}",
            style = MikaType.Body, color = c.ink2, modifier = Modifier.padding(top = 6.dp),
        )
        if (!bankState.active && !bankState.accessibilityOn) {
            Text(
                "Se a acessibilidade não voltar sozinha ao sair, ligue em Permissões.",
                style = MikaType.Body, color = c.ink2, modifier = Modifier.padding(top = 6.dp),
            )
        }
        MikaButton(
            if (bankState.active) "Sair do Modo Banco" else "Ativar Modo Banco",
            { onBankMode(!bankState.active) },
            Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(top = 14.dp).testTag("manus-bank-mode"),
            kind = if (bankState.active) ButtonKind.Tonal else ButtonKind.Primary,
        )
    }

    // Instalação guiada: um passo de cada vez, o atual destacado.
    val steps = ManusStatus.installSteps(snapshot)
    val current = steps.indexOfFirst { !it.second }
    if (current >= 0 && snapshot.verificado && !bankState.active) {
        Text("Instalação — passo ${current + 1} de ${steps.size}", style = MikaType.BodyStrong, color = c.ink)
        steps.forEachIndexed { i, (label, done) ->
            BigCard(
                title = "${if (done) "✓" else "${i + 1}."} $label",
                detail = when {
                    done -> "Feito"
                    i == current -> "É este agora"
                    else -> "Depois"
                },
                highlighted = i == current,
                onClick = onNext,
            )
        }
    }

    // Busca de função por sinônimo.
    var query by rememberSaveable { mutableStateOf("") }
    OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        label = { Text("Buscar função") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("manus-search"),
    )
    val results = ManusSearch.search(query)
    if (query.isBlank()) {
        Text("Digite: parear, zap, bateria, erro…", style = MikaType.Body, color = c.ink2)
    } else if (results.isEmpty()) {
        Text("Não achei. Tente: parear, zap, erro.", style = MikaType.Body, color = c.ink2)
        MikaButton("Ver diagnóstico", { onOpenFunction(ManusTab.Diagnostico) }, Modifier.fillMaxWidth().heightIn(min = 56.dp), kind = ButtonKind.Tonal)
    } else {
        results.forEach { f ->
            BigCard(title = f.nome, detail = f.detalhe, highlighted = false) { onOpenFunction(f.tab) }
        }
    }
}

@Composable
private fun PermissoesTab(snapshot: ManusSnapshot, onOpenPhoneSetup: () -> Unit) {
    val c = MikaTheme.colors
    Text("Permissões", style = MikaType.LargeTitle, color = c.ink)
    Text("Uma de cada vez. Volte aqui que eu confiro sozinho.", style = MikaType.Body, color = c.ink2)
    val context = LocalContext.current
    snapshot.legs.filter { it.leg.tab == ManusTab.Permissoes }.forEach { leg ->
        BigCard(
            title = "${stateMark(leg.state)} ${leg.leg.label}",
            detail = leg.detail,
            highlighted = leg.state == LegState.Falhou,
            onClick = {
                when (leg.leg) {
                    ManusLeg.Bateria -> GadgetBackgroundState.open(context, BackgroundSurvival.SurvivalSetting.BatteryUnrestricted)
                    ManusLeg.Notificacoes -> GadgetBackgroundState.open(context, BackgroundSurvival.SurvivalSetting.AppDetails)
                    else -> onOpenPhoneSetup()
                }
            },
        )
    }
    MikaButton(
        "Abrir configuração do ajudante", onOpenPhoneSetup,
        Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("manus-permissions-setup"),
    )
}

@Composable
private fun DiagnosticoTab(
    snapshot: ManusSnapshot,
    verdict: ManusVerdict,
    onVerify: () -> Unit,
    onFullText: () -> Unit,
    onGoTab: (ManusTab) -> Unit,
) {
    val c = MikaTheme.colors
    Text("Diagnóstico", style = MikaType.LargeTitle, color = c.ink)
    Text(verdict.titulo + " — " + verdict.motivo, style = MikaType.Body, color = c.ink2)
    snapshot.legs.forEach { leg ->
        BigCard(
            title = "${stateMark(leg.state)} ${leg.leg.label}",
            detail = leg.detail,
            highlighted = leg.state == LegState.Falhou && !leg.degradante,
        ) { onGoTab(leg.leg.tab) }
    }
    MikaButton("Testar de novo", onVerify, Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("manus-diag-verify"))
    MikaButton(
        "Ver texto completo", onFullText,
        Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("manus-diag-full"),
        kind = ButtonKind.Tonal,
    )
}

private fun stateMark(state: LegState): String = when (state) {
    LegState.Ok -> "✓"
    LegState.Falhou -> "✕"
    LegState.NaoTestado -> "?"
}

@Composable
private fun BigCard(title: String, detail: String, highlighted: Boolean, onClick: () -> Unit) {
    val c = MikaTheme.colors
    Column(
        Modifier.fillMaxWidth().heightIn(min = 72.dp)
            .background(c.surface, RoundedCornerShape(16.dp))
            .border(if (highlighted) 2.dp else 1.dp, if (highlighted) c.accent else c.edge, RoundedCornerShape(16.dp))
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .semantics(mergeDescendants = true) { contentDescription = "$title. $detail" },
        verticalArrangement = Arrangement.Center,
    ) {
        Text(title, style = MikaType.BodyStrong, color = c.ink)
        Text(detail, style = MikaType.Body, color = c.ink2, modifier = Modifier.padding(top = 2.dp))
    }
}
