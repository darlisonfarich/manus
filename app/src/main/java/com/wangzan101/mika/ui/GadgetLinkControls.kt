package com.wangzan101.mika.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import com.darlisonfarich.gadgetlink.GadgetState
import com.wangzan101.mika.core.shell.BackgroundSurvival
import com.darlisonfarich.gadgetlink.Delegation
import com.wangzan101.mika.gadget.DelegationHub
import com.wangzan101.mika.gadget.GadgetBackgroundState
import com.wangzan101.mika.gadget.GadgetLink
import com.wangzan101.mika.gadget.GadgetLinkCommands
import com.wangzan101.mika.gadget.GadgetPhoneAccess
import com.wangzan101.mika.mcp.AgentAppVersion
import com.wangzan101.mika.mcp.AgentAppVersions
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.delay

/**
 * Controles do gadget-link (spike) dentro da Diagnostics: abrir/fechar a janela de
 * pareamento BLE, colar o token do SDK e o cartão Telefone (os interruptores do
 * controle pelo link, [GadgetPhoneAccess]). A permissão "Dispositivos próximos" só é
 * pedida no toque em "Abrir" — nunca fora de hora. [reload] recoleta o texto da
 * Diagnostics para o estado do pareamento aparecer nele. [onOpenHelperSetup] abre a
 * configuração do ajudante do Mika (sistema separado do link).
 */
@Composable
fun GadgetLinkControls(reload: () -> Unit, onOpenHelperSetup: () -> Unit = {}) {
    val c = MikaTheme.colors
    val context = LocalContext.current
    val phase by GadgetLink.phase.collectAsState()
    val running = phase != GadgetLink.Phase.OFF && phase != GadgetLink.Phase.ERROR && phase != GadgetLink.Phase.PAIRED
    val linkState by GadgetLink.link.collectAsState()
    val linking = linkState != null

    // A conexão com o Muse é internet pura (serviço specialUse): não pede "Dispositivos próximos"; só o pareamento BLE pede.

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.isNotEmpty() && result.values.all { it }) {
            openIfReady(context, reload)
            return@rememberLauncherForActivityResult
        }
        val activity = context.findActivity()
        val askedForGood = activity != null &&
            GadgetLink.missingPermissions(context).none { ActivityCompat.shouldShowRequestPermissionRationale(activity, it) }
        if (askedForGood) {
            // O sistema não pergunta mais: leva às configurações do app.
            Toast.makeText(context, "Permita \"Dispositivos próximos\" para o Manus e volte.", Toast.LENGTH_LONG).show()
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        } else {
            Toast.makeText(context, "Sem \"Dispositivos próximos\" o pareamento não abre.", Toast.LENGTH_LONG).show()
        }
    }

    // O texto da Diagnostics acompanha o pareamento: recoleta a cada mudança de fase e,
    // com a janela aberta, de tempos em tempos (eventos de MTU, conexão etc.).
    LaunchedEffect(phase) { reload() }
    LaunchedEffect(linkState) { reload() }
    LaunchedEffect(running, linking) {
        while (running || linking) {
            delay(3_000)
            reload()
        }
    }

    Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Text("Pareamento — ${phase.label}", style = MikaType.Caption, color = c.ink3)
        Text("Muse — ${GadgetLink.linkLabel(linkState, GadgetLink.linkDetail)}", style = MikaType.Caption, color = c.ink3)
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MikaButton(
                if (running) "Fechar pareamento" else "Abrir pareamento",
                {
                    if (running) {
                        GadgetLink.close(context)
                    } else {
                        val missing = GadgetLink.missingPermissions(context)
                        if (missing.isEmpty()) openIfReady(context, reload) else permissions.launch(missing.toTypedArray())
                    }
                },
                Modifier.weight(1f).testTag("gadget-link-toggle"),
            )
            MikaButton(
                "Colar token SDK",
                {
                    pasteSdkToken(context)
                    reload()
                },
                Modifier.weight(1f).testTag("gadget-link-token"),
                kind = ButtonKind.Tonal,
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MikaButton(
                if (linking) "Desconectar do Muse" else "Conectar ao Muse",
                {
                    if (linking) {
                        GadgetLink.disconnect(context)
                        reload()
                    } else {
                        connectNow(context, reload)
                    }
                },
                Modifier.weight(1f).testTag("gadget-link-connect"),
                kind = ButtonKind.Tonal,
            )
            MikaButton(
                "Copiar registro do link",
                { copyLinkLog(context) },
                Modifier.weight(1f).testTag("gadget-link-copy-log"),
                kind = ButtonKind.Tonal,
            )
        }
        // Cartão Telefone: a casa dos interruptores do controle pelo Gadget Link (GadgetPhoneAccess).
        // Ativar/Desativar grava a pref do link na hora — NÃO abre a configuração do ajudante (outro
        // sistema, com a linha própria no fim desta seção) nem depende do "Conectar um computador" (MCP).
        var phoneControl by remember { mutableStateOf(GadgetPhoneAccess.controlEnabled(context)) }
        var phoneWrites by remember { mutableStateOf(GadgetPhoneAccess.writesEnabled(context)) }
        Text("Telefone", style = MikaType.Label, color = c.ink, modifier = Modifier.padding(top = 14.dp))
        Text(
            if (phoneControl) "O seu agente no Muse pode ver e usar este celular pelo link, sem Wi-Fi e sem o ajudante."
            else "Este telefone como dispositivo do seu agente no Muse. O link mantém a conexão; o controle do celular pelo link está desligado.",
            style = MikaType.Caption, color = c.ink3, modifier = Modifier.padding(top = 2.dp),
        )
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MikaButton(
                if (phoneControl) "Desativar" else "Ativar",
                {
                    // R4: o sucesso só aparece se o commit gravou de verdade; o estado
                    // mostrado é relido das prefs, nunca o otimismo do toque.
                    val target = !phoneControl
                    val saved = GadgetPhoneAccess.setControlEnabled(context, target)
                    phoneControl = GadgetPhoneAccess.controlEnabled(context)
                    Toast.makeText(
                        context,
                        when {
                            !saved -> "Não consegui salvar a alteração neste aparelho; ela pode se perder ao fechar o app."
                            target -> "Controle pelo link ativado."
                            else -> "Controle pelo link desativado. O link continua conectado; o agente não vê nem usa o celular."
                        },
                        Toast.LENGTH_LONG,
                    ).show()
                    reload()
                },
                Modifier.weight(1f).testTag("gadget-link-phone-toggle"),
                kind = if (phoneControl) ButtonKind.Tonal else ButtonKind.Primary,
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Permitir escrita pelo link", style = MikaType.Label, color = c.ink)
                Text(
                    "Tocar, digitar, abrir apps e rolar pelo link. Desligado, o agente só observa (status, lista de apps, tela). Senhas, compras e ações consequenciais continuam bloqueadas.",
                    style = MikaType.Caption, color = c.ink3, modifier = Modifier.padding(top = 2.dp),
                )
            }
            MikaSwitch(
                phoneWrites,
                { on ->
                    // R4: idem o botão Ativar — confere o commit e relê o estado real.
                    val saved = GadgetPhoneAccess.setWritesEnabled(context, on)
                    phoneWrites = GadgetPhoneAccess.writesEnabled(context)
                    if (!saved) {
                        Toast.makeText(
                            context,
                            "Não consegui salvar a alteração neste aparelho; ela pode se perder ao fechar o app.",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    reload()
                },
                Modifier.testTag("gadget-link-phone-writes"),
                enabled = phoneControl,
            )
        }
        // Build 68 (dono, 06/12): qual versão de cada app com cópia (Apps duplos, perfil de trabalho) o agente usa, app
        // por app. Substitui o interruptor único "o agente usa só a cópia". WhatsApp começa na cópia; o resto na normal.
        var versionsOpen by remember { mutableStateOf(false) }
        var versions by remember { mutableStateOf(GadgetPhoneAccess.agentVersionChoices(context)) }
        val copyApps = remember(versionsOpen) { if (versionsOpen) appsWithCopy(context) else emptyList() }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Qual versão o agente usa", style = MikaType.Label, color = c.ink)
                Text(
                    "Para apps que existem duas vezes no celular (Apps duplos, perfil de trabalho): escolha, app por app, se o agente usa a versão normal (a sua) ou a cópia. Quando ele usa a cópia, a sua versão nunca abre na janela dele.",
                    style = MikaType.Caption, color = c.ink3, modifier = Modifier.padding(top = 2.dp),
                )
            }
            MikaButton(
                if (versionsOpen) "Fechar" else "Escolher",
                { versionsOpen = !versionsOpen; versions = GadgetPhoneAccess.agentVersionChoices(context) },
                Modifier.heightIn(min = 56.dp).testTag("gadget-link-agent-versions"),
                kind = ButtonKind.Tonal,
                enabled = phoneControl,
            )
        }
        if (versionsOpen) {
            if (copyApps.isEmpty()) Text(
                "Nenhum app com cópia visto ainda. A lista aparece depois que o agente ler a lista de apps com o ajudante ligado.",
                style = MikaType.Caption, color = c.ink3, modifier = Modifier.padding(top = 6.dp),
            )
            copyApps.forEach { app ->
                // Lê [versions] para a linha mudar no toque; sem escolha salva vale o padrão (e o interruptor antigo).
                val current = versions[app.pkg] ?: GadgetPhoneAccess.agentVersion(context, app.pkg)
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(app.label, style = MikaType.Label, color = c.ink)
                        Text(
                            if (current == AgentAppVersion.Copy) "O agente usa a cópia" else "O agente usa a versão normal (a sua)",
                            style = MikaType.Caption, color = c.ink3,
                        )
                    }
                    for (option in AgentAppVersion.entries) {
                        MikaButton(
                            if (option == AgentAppVersion.Copy) "Cópia" else "Normal",
                            {
                                val saved = GadgetPhoneAccess.setAgentVersion(context, app.pkg, option)
                                versions = GadgetPhoneAccess.agentVersionChoices(context)
                                if (!saved) Toast.makeText(
                                    context,
                                    "Não consegui salvar a alteração neste aparelho; ela pode se perder ao fechar o app.",
                                    Toast.LENGTH_LONG,
                                ).show()
                            },
                            Modifier.padding(start = 6.dp).heightIn(min = 56.dp).testTag("gadget-link-agent-version-${app.pkg}-${option.key}"),
                            kind = if (option == current) ButtonKind.Primary else ButtonKind.Tonal,
                            enabled = phoneControl,
                        )
                    }
                }
            }
        }
        // O ajudante é OUTRO sistema (o controle que o próprio app usa nas tarefas dele): linha separada,
        // abrindo a configuração DELE — nunca mais sequestra o Ativar do cartão Telefone.
        Text("Ajudante do Mika (controle interno)", style = MikaType.Label, color = c.ink, modifier = Modifier.padding(top = 12.dp))
        Text(
            "Outro sistema: é o controle que o próprio app usa nas tarefas dele. Não tem relação com o link.",
            style = MikaType.Caption, color = c.ink3, modifier = Modifier.padding(top = 2.dp),
        )
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MikaButton(
                "Configurar ajudante",
                { onOpenHelperSetup() },
                Modifier.weight(1f).testTag("gadget-link-helper-setup"),
                kind = ButtonKind.Tonal,
            )
        }
        // Medição da Etapa 1 do Gadget Link: anuncia também os 29 stubs phone.* (sem efeito nenhum, todos
        // devolvem not_implemented). Desligado por padrão; vale a partir da próxima conexão.
        // A linha mostra o que o link.register da conexão atual REALMENTE anunciou (contado do catálogo
        // registrado); a preferência só aparece como pendente quando ainda não vale.
        var stubs by remember { mutableStateOf(GadgetLinkCommands.measureStubs(context)) }
        val announced by GadgetLink.announced.collectAsState()
        val shown = announced
        val pendingNote = when {
            shown == null -> if (stubs) " · medição ligada (vale na próxima conexão)" else ""
            stubs != (shown.stubs > 0) -> " · medição ${if (stubs) "ligada" else "desligada"} (vale na próxima conexão)"
            else -> ""
        }
        Text(
            (if (shown == null) "Comandos: nada anunciado" else "Comandos anunciados: ${shown.commands}" + (if (shown.stubs > 0) " (${shown.stubs} stubs phone.*)" else " (linktest.*)") + ", registro ${shown.registerBytes} B") + pendingNote,
            style = MikaType.Caption, color = c.ink3, modifier = Modifier.padding(top = 6.dp),
        )
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MikaButton(
                if (stubs) "Medição: desligar stubs" else "Medição: anunciar stubs",
                {
                    stubs = !stubs
                    GadgetLinkCommands.setMeasureStubs(context, stubs)
                    Toast.makeText(context, "Vale na próxima conexão com o Muse.", Toast.LENGTH_SHORT).show()
                },
                Modifier.weight(1f).testTag("gadget-link-stubs"),
                kind = ButtonKind.Tonal,
            )
        }
        // Segundo plano: o que o sistema precisa deixar ligado para o link seguir vivo com o Manus fechado. O usuário faz
        // isto UMA vez; os botões só abrem a tela certa (HyperOS primeiro, Android puro depois).
        Text(
            "Segundo plano — bateria sem restrição: ${if (GadgetBackgroundState.batteryUnrestricted(context) == "yes") "sim" else "não"} · notificações: ${if (GadgetBackgroundState.notificationsAllowed(context) == "yes") "sim" else "não"}",
            style = MikaType.Caption, color = c.ink3, modifier = Modifier.padding(top = 10.dp),
        )
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MikaButton(
                "Autostart",
                { openBackgroundSetting(context, BackgroundSurvival.SurvivalSetting.Autostart) },
                Modifier.weight(1f).testTag("gadget-bg-autostart"),
                kind = ButtonKind.Tonal,
            )
            MikaButton(
                "Bateria",
                { openBackgroundSetting(context, BackgroundSurvival.SurvivalSetting.BatteryUnrestricted) },
                Modifier.weight(1f).testTag("gadget-bg-battery"),
                kind = ButtonKind.Tonal,
            )
            MikaButton(
                "Detalhes do app",
                { openBackgroundSetting(context, BackgroundSurvival.SurvivalSetting.AppDetails) },
                Modifier.weight(1f).testTag("gadget-bg-details"),
                kind = ButtonKind.Tonal,
            )
        }
        VoiceAdmissionControls()
        DelegationControls()
    }
}

/**
 * Build 78: delegação Mika -> Shaun. A tarefa nasce aqui (ou na cápsula/chat sem modelo local), sobe
 * pelo link registrado como /chat/stream numa side chat própria, e o estado/pergunta/resposta ficam
 * visíveis neste cartão. Portão (pagamento, senha, apagar, enviar a terceiro, confirmação) nunca é
 * respondido pelo link: a tarefa espera o dono no aparelho.
 */
@Composable
private fun DelegationControls() {
    val c = MikaTheme.colors
    val context = LocalContext.current
    val task by DelegationHub.task.collectAsState()
    var goal by remember { mutableStateOf("") }
    var answer by remember { mutableStateOf("") }
    val active = task?.takeIf { !it.terminal }
    Text("Delegar pro Shaun", style = MikaType.Label, color = c.ink, modifier = Modifier.padding(top = 14.dp))
    Text(
        "Sem modelo local: a tarefa sobe pelo link pro Shaun, que pensa na VM e comanda este celular de volta. " +
            "Pagamento, senha, apagar, enviar a terceiro e confirmação nunca são respondidos pelo link.",
        style = MikaType.Caption, color = c.ink3, modifier = Modifier.padding(top = 2.dp),
    )
    OutlinedTextField(
        goal, { goal = it },
        label = { Text("Tarefa pro Shaun") },
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp).testTag("delegation-goal"),
        enabled = active == null,
    )
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        MikaButton(
            "Delegar",
            {
                val sent = DelegationHub.start(goal)
                goal = ""
                Toast.makeText(
                    context,
                    when (sent.state) {
                        Delegation.State.WAITING_OWNER -> "Objetivo de portão: não subiu pelo link. Veja o cartão."
                        Delegation.State.FAILED -> sent.error ?: "Delegação não subiu."
                        else -> "Delegado pro Shaun."
                    },
                    Toast.LENGTH_LONG,
                ).show()
            },
            Modifier.weight(1f).testTag("delegation-start"),
            enabled = active == null && goal.isNotBlank(),
        )
        if (active != null) MikaButton(
            "Cancelar",
            { DelegationHub.cancel() },
            Modifier.weight(1f).testTag("delegation-cancel"),
            kind = ButtonKind.Tonal,
        )
        if (task?.state == Delegation.State.FAILED) MikaButton(
            "Tentar de novo",
            { DelegationHub.retry() },
            Modifier.weight(1f).testTag("delegation-retry"),
            kind = ButtonKind.Tonal,
        )
    }
    task?.let { t ->
        val line = when (t.state) {
            Delegation.State.QUEUED -> "Na fila…"
            Delegation.State.SENT -> "Subiu pro Shaun, esperando…"
            Delegation.State.RUNNING -> t.progress ?: "Shaun trabalhando…"
            Delegation.State.WAITING_OWNER -> t.question ?: "Esperando você."
            Delegation.State.DONE -> t.answer ?: "Pronto."
            Delegation.State.FAILED -> t.error ?: "Falhou."
            Delegation.State.CANCELLED -> "Cancelada."
        }
        Text(
            "Delegação (${t.sessionId}): $line",
            style = MikaType.Caption, color = c.ink3, modifier = Modifier.padding(top = 6.dp).testTag("delegation-status"),
        )
        if (t.state == Delegation.State.WAITING_OWNER && t.gate == null) {
            OutlinedTextField(
                answer, { answer = it },
                label = { Text("Sua resposta pro Shaun") },
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp).testTag("delegation-answer"),
            )
            MikaButton(
                "Responder",
                {
                    if (DelegationHub.answer(answer)) answer = ""
                    else Toast.makeText(context, "Resposta de portão não sobe pelo link.", Toast.LENGTH_LONG).show()
                },
                Modifier.fillMaxWidth().padding(top = 6.dp).testTag("delegation-answer-send"),
                enabled = answer.isNotBlank(),
            )
        }
    }
}

private fun openBackgroundSetting(context: Context, setting: BackgroundSurvival.SurvivalSetting) {
    if (GadgetBackgroundState.open(context, setting) == null) {
        Toast.makeText(context, "Não consegui abrir essa tela; use Detalhes do app.", Toast.LENGTH_LONG).show()
    }
}

private fun connectNow(context: Context, reload: () -> Unit) {
    runCatching { GadgetLink.connect(context) }.onFailure {
        Toast.makeText(context, "Não deu para conectar: ${it.javaClass.simpleName}", Toast.LENGTH_LONG).show()
    }
    reload()
}

private fun openIfReady(context: Context, reload: () -> Unit) {
    if (!GadgetLink.bluetoothOn(context)) {
        Toast.makeText(context, "Ligue o Bluetooth e toque de novo.", Toast.LENGTH_LONG).show()
        return
    }
    runCatching { GadgetLink.open(context) }.onFailure {
        Toast.makeText(context, "Não deu para abrir: ${it.javaClass.simpleName}", Toast.LENGTH_LONG).show()
    }
    reload()
}

/** Copia o registro do link (versão, estado do ajudante e eventos) para colar numa conversa. */
private fun copyLinkLog(context: Context) {
    val text = runCatching { GadgetLink.copyableLog(context) }.getOrElse {
        Toast.makeText(context, "Não deu para montar o registro: ${it.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        return
    }
    context.getSystemService(ClipboardManager::class.java)
        ?.setPrimaryClip(android.content.ClipData.newPlainText("Registro do Gadget Link", text))
    Toast.makeText(context, "Registro do link copiado.", Toast.LENGTH_SHORT).show()
}

/** Lê o token do SDK da área de transferência (só no toque) e grava no estado do gadget. */
private fun pasteSdkToken(context: Context) {
    val text = context.getSystemService(ClipboardManager::class.java)?.primaryClip
        ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
    val message = if (GadgetState.isValidSdkToken(text)) {
        runCatching { GadgetLink.state(context).saveSdkToken(text) }.fold(
            onSuccess = { "Token do SDK salvo (${GadgetState.sdkTokenHint(text)}…). Vale no próximo pareamento." },
            onFailure = { "Não deu para salvar o token: ${it.javaClass.simpleName}" },
        )
    } else {
        "Copie o token do gadgets.muse.ai (começa com mgst_) e toque de novo."
    }
    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
}

/** Build 68: um app com cópia, como a tela "Qual versão o agente usa" mostra. */
private data class CopyApp(val pkg: String, val label: String)

/**
 * Os apps já vistos com outra cópia (lembrados quando o agente lê a lista de apps com o ajudante ligado), mais os que
 * começam na cópia (WhatsApp) se estiverem instalados, para o padrão aparecer desde a primeira vez.
 */
private fun appsWithCopy(context: Context): List<CopyApp> {
    val pm = context.packageManager
    fun label(pkg: String): String? = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrNull()
    val known = GadgetPhoneAccess.knownCopyPackages(context)
    val defaults = AgentAppVersions.DEFAULT_COPY.filter { label(it) != null }
    return (known + defaults).distinct().map { CopyApp(it, label(it) ?: it) }.sortedBy { it.label.lowercase() }
}
