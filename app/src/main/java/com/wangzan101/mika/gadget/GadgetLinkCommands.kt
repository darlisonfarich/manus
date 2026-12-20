package com.wangzan101.mika.gadget

import android.content.Context
import com.wangzan101.mika.mcp.GadgetPhoneLease
import com.darlisonfarich.gadgetlink.commands.CommandCatalog
import com.darlisonfarich.gadgetlink.commands.CommandDispatcher
import com.darlisonfarich.gadgetlink.commands.CommandSpec
import com.darlisonfarich.gadgetlink.commands.InvokeAuditLog
import com.darlisonfarich.gadgetlink.commands.LocalGate
import com.darlisonfarich.gadgetlink.commands.NowPlaying
import com.darlisonfarich.gadgetlink.commands.StreamControl
import com.darlisonfarich.gadgetlink.commands.PhoneMacro
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.shell.ExceptionLine
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.core.device.toJson
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * Os comandos do Gadget Link no app (especificação "Gadget Link sem Tailscale", Etapas 0 e 1): o catálogo
 * anunciado no link.register, o despachante dos link.invoke e o portão local que ele consulta.
 *
 * O portão é estado local do app — nada contornado:
 *  - "Sair totalmente" do Mika (a parada do app, [FeatureFlags.quitRequested]) nega tudo;
 *  - comandos phone.* exigem os interruptores PRÓPRIOS do link ([GadgetPhoneAccess], no cartão
 *    Telefone): controle ligado para ler e, para escrever, também a escrita pelo link liberada.
 *    Até 2026-11-29 o portão lia os interruptores do servidor MCP ("Conectar um computador") —
 *    o link ficava negado até alguém ligar um interruptor de outro sistema; a migração dentro de
 *    [GadgetPhoneAccess] semeia os valores antigos uma vez só. Os demais portões (confirmações,
 *    superfícies proibidas, tela principal em uso) ficam no executor de cada comando.
 * linktest.* não tocam no aparelho: só a parada vale para eles.
 */
object GadgetLinkCommands {
    /** Waiting below this (thread start, scheduling) is noise, not a queue: the log line leaves it out. */
    private const val WAIT_SHOWN_MS = 20L
    private const val PREFS = "gadget_link"
    private const val KEY_STUBS = "link_measure_stubs"

    /** A medição da Etapa 1 (anunciar os stubs phone.* restantes). Desligada por padrão; vale na próxima conexão. */
    fun measureStubs(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_STUBS, false)

    fun setMeasureStubs(context: Context, on: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_STUBS, on).commit()
    }

    fun auditFile(context: Context) = File(context.applicationContext.filesDir, "gadgetlink/link-invoke-audit.log")

    internal fun catalog(context: Context, lease: GadgetPhoneLease): CommandCatalog {
        val host = (context.applicationContext as MikaApp).mcp.directHost
        val scope = { host.gadgetReadScope(lease) }
        return CommandCatalog.museManus(
            includeStubs = measureStubs(context),
            readCommands = GadgetPhoneReadCommands.specs(scope, note = { GadgetLink.log(it) },
                readMain = { screenshot, full -> host.readForGadget(lease, screenshot, full, main = true) },
            ) { screenshot, full ->
                host.readForGadget(lease, screenshot, full)
            },
            controlCommands = GadgetPhoneActions.specs(
                lease::scope,
                // A auditoria do despachante só guarda o desfecho ("unavailable"); a linha de falha do
                // GadgetPhoneActions é o único registro com o motivo (detalhe + causa bruta do host,
                // incl. a recusa de criação da tela) — sem este destino ela era calculada e descartada.
                note = { GadgetLink.log(it) },
                deviceCall = { name ->
                    val access = (context.applicationContext as MikaApp).deviceAccess.access
                    when (name) {
                        "phone.wake" -> access.wake().toJson()
                        "phone.unlock" -> access.unlock().toJson()
                        else -> error("unknown device command")
                    }
                },
            ) { name, args -> host.callGadget(lease, name, args) } +
                // Build 69: whole tasks for Mika's own agent (memory, profile, app know-how), as over the old bridge.
                GadgetTaskCommands.specs(note = { GadgetLink.log(it) }) { name, args ->
                    (context.applicationContext as MikaApp).mcp.gadgetTasks.call(name, args)
                },
            // phone.macro: a tarefa inteira numa viagem. Cada passo passa pelas MESMAS portas dos comandos
            // avulsos (leitura passiva checada + ação com request_id próprio): nenhum portão a menos.
            extraCommands = listOf(
                // Build 74: one app of the Muse's windows closed, the session and the other windows kept.
                GadgetPhoneActions.closeAppSpec(lease::scope, note = { GadgetLink.log(it) }) { name, args -> host.callGadget(lease, name, args) },
                GadgetPhoneReadCommands.printAppSpec(scope, note = { GadgetLink.log(it) },
                    open = { args -> host.callGadget(lease, "phone_launch_app", args) },
                    read = { host.readForGadget(lease, true, false) }),
                PhoneMacro.spec(
                    device = { GadgetPhoneMacroDevice(note = { GadgetLink.log(it) }, timing = { GadgetLink.log(it) }, read = { host.readForGadget(lease, false, false) }) { name, args -> host.callGadget(lease, name, args) } },
                    replayScope = lease::scope,
                    note = { GadgetLink.log(it) },
                ),
                // Build 70: o que está tocando, pela rota de sessões de mídia do ajudante (sem permissão
                // nova), com fallback de acessibilidade na janela do agente. Leitura leve, sem
                // parâmetros nem request_id; o escopo amarra lease + AppAccess, sem exigir sessão virtual.
                StreamControl.startSpec(
                    start = { args -> host.streamStartForGadget(lease, args) },
                    replayScope = { host.nowPlayingScope(lease) },
                    note = { GadgetLink.log(it) },
                ),
                StreamControl.stopSpec(
                    stop = { host.streamStopForGadget(lease) },
                    replayScope = { host.nowPlayingScope(lease) },
                    note = { GadgetLink.log(it) },
                ),
                NowPlaying.spec(
                    reader = { runBlocking { host.nowPlayingForGadget(lease) } },
                    replayScope = { host.nowPlayingScope(lease) },
                    note = { GadgetLink.log(it) },
                ),
            ),
        )
    }

    fun gate(context: Context): LocalGate {
        val app = context.applicationContext
        return LocalGate { command: CommandSpec ->
            when {
                FeatureFlags.get(app).quitRequested() -> "app stopped (quit requested)"
                FeatureFlags.get(app).bankMode() -> "bank_mode_active"
                command.name.startsWith("phone.") -> {
                    when {
                        !GadgetPhoneAccess.controlEnabled(app) -> "remote_access_disabled"
                        command.writes && !GadgetPhoneAccess.writesEnabled(app) -> "write_disabled"
                        else -> null
                    }
                }
                else -> null
            }
        }
    }

    /** A auditoria roda no executor próprio do despachante (fila limitada): disco lento ou falhando nunca segura um comando. */
    fun dispatcher(context: Context, catalog: CommandCatalog): CommandDispatcher {
        val audit = InvokeAuditLog(auditFile(context))
        return CommandDispatcher(catalog, gate(context), audit = { entry ->
            audit.append(entry)
            // Build 63: the part spent waiting for a slot, when there was any worth reading: the device proof is measured,
            // and a slow command must say whether it ran slow or waited behind others.
            GadgetLink.log("link: invoke ${entry.command} ${entry.outcome} ${entry.durationMs}ms" +
                (if (entry.waitMs >= WAIT_SHOWN_MS) " wait=${entry.waitMs}ms" else "") + if (entry.deduplicated) " (dedup)" else "")
        }, onHandlerException = { command, e ->
            // Build 68 (diagnosis of 06/12): the exception that escaped before the host answered (the wire keeps only its type).
            GadgetLink.log("link: invoke $command threw ${ExceptionLine.of(e)}")
        })
    }
}
