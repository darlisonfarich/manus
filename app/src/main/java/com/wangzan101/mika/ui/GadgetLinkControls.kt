package com.wangzan101.mika.ui

import android.content.ClipData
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
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Switch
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
import com.wangzan101.mika.browser.ui.findActivity
import com.wangzan101.mika.gadget.GadgetLink
import com.wangzan101.mika.gadget.GadgetPhoneAccess
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.delay

/**
 * Controles enxutos do gadget-link dentro da Diagnostics: abrir/fechar a janela de
 * pareamento BLE, colar o token do SDK, conectar/desconectar do Muse e copiar o
 * registro do link e os interruptores do gate fail-closed (controle/escrita nascem
 * desligados; só estes interruptores locais ligam). A permissão "Dispositivos próximos" só é pedida no toque em
 * "Abrir pareamento" — nunca fora de hora; a conexão com o Muse é internet pura
 * (serviço specialUse) e não pede essa permissão. [reload] recoleta o texto da
 * Diagnostics para o estado do pareamento aparecer nele.
 */
@Composable
fun GadgetLinkControls(reload: () -> Unit = {}) {
    val c = MikaTheme.colors
    val context = LocalContext.current
    val phase by GadgetLink.phase.collectAsState()
    val running = phase != GadgetLink.Phase.OFF && phase != GadgetLink.Phase.ERROR && phase != GadgetLink.Phase.PAIRED
    val linkState by GadgetLink.link.collectAsState()
    val linking = linkState != null
    // Gate fail-closed: estado sempre relido das prefs, nunca assumido do toque.
    var controlOn by remember { mutableStateOf(GadgetPhoneAccess.controlEnabled(context)) }
    var writesOn by remember { mutableStateOf(GadgetPhoneAccess.writesEnabled(context)) }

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
    // com a janela aberta ou o link de pé, de tempos em tempos (eventos de MTU, conexão etc.).
    LaunchedEffect(phase) {
        controlOn = GadgetPhoneAccess.controlEnabled(context)
        writesOn = GadgetPhoneAccess.writesEnabled(context)
        reload()
    }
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
        Text(
            "Aviso: desinstalar apaga os dados do app. A cópia de resgate do pareamento (neste aparelho, sem nuvem) tenta voltar na reinstalação — confira em Diagnóstico, linha \"link rescue\" (stored/restored). Desfazer o pareamento apaga a cópia: ela não ressuscita link desfeito.",
            style = MikaType.Caption, color = c.ink3, modifier = Modifier.padding(top = 4.dp),
        )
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
        Row(
            Modifier.fillMaxWidth().padding(top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Controle do celular pelo link", style = MikaType.Caption, color = c.ink3, modifier = Modifier.weight(1f))
            Switch(
                checked = controlOn,
                onCheckedChange = { on ->
                    val saved = GadgetPhoneAccess.setControlEnabled(context, on)
                    controlOn = GadgetPhoneAccess.controlEnabled(context)
                    if (!saved) Toast.makeText(context, "Não deu para salvar o controle do celular.", Toast.LENGTH_LONG).show()
                    reload()
                },
                modifier = Modifier.testTag("gadget-link-phone-control"),
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Escrita (tocar/abrir)", style = MikaType.Caption, color = c.ink3, modifier = Modifier.weight(1f))
            Switch(
                checked = writesOn,
                onCheckedChange = { on ->
                    val saved = GadgetPhoneAccess.setWritesEnabled(context, on)
                    writesOn = GadgetPhoneAccess.writesEnabled(context)
                    if (!saved) Toast.makeText(context, "Não deu para salvar a escrita.", Toast.LENGTH_LONG).show()
                    reload()
                },
                modifier = Modifier.testTag("gadget-link-phone-writes"),
            )
        }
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

/** Copia o registro do link (versão, estado e eventos) para colar numa conversa. */
private fun copyLinkLog(context: Context) {
    val text = runCatching { GadgetLink.copyableLog(context) }.getOrElse {
        Toast.makeText(context, "Não deu para montar o registro: ${it.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        return
    }
    context.getSystemService(ClipboardManager::class.java)
        ?.setPrimaryClip(ClipData.newPlainText("Registro do Gadget Link", text))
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
