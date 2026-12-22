package com.wangzan101.mika.gadget

import android.content.Context
import com.darlisonfarich.gadgetlink.commands.CommandCatalog
import com.darlisonfarich.gadgetlink.commands.CommandDispatcher
import com.darlisonfarich.gadgetlink.commands.CommandResult
import com.darlisonfarich.gadgetlink.commands.CommandSpec
import com.darlisonfarich.gadgetlink.commands.InvokeAuditLog
import com.darlisonfarich.gadgetlink.commands.LinkTestCommands
import com.darlisonfarich.gadgetlink.commands.LocalGate
import com.darlisonfarich.gadgetlink.commands.NowPlaying
import com.darlisonfarich.gadgetlink.commands.ParamSpec
import com.darlisonfarich.gadgetlink.commands.ParamType
import com.darlisonfarich.gadgetlink.commands.PhoneMacro
import com.darlisonfarich.gadgetlink.commands.PhoneUnlockCommands
import com.darlisonfarich.gadgetlink.commands.UnlockEngine
import com.darlisonfarich.gadgetlink.commands.UnlockOutcome
import com.wangzan101.mika.MikaApp
import com.darlisonfarich.gadgetlink.commands.PhoneTaskCommands
import com.darlisonfarich.gadgetlink.commands.Reconcile
import com.darlisonfarich.gadgetlink.commands.RunBatch
import com.darlisonfarich.gadgetlink.commands.StreamControl
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * Catálogo e despachante do Gadget Link (adaptador fino, migração 2026-12-22).
 *
 * Catálogo FECHADO — só isto é anunciado/despachável:
 *  - linktest.* (ping/echo_verify/response_size_probe, sem efeito no aparelho);
 *  - phone.status, phone.get_tree, phone.get_screenshot (virtual/main);
 *  - phone.open_app (virtual/main), phone.tap, phone.volume (nível com read-back);
 *  - grupo A: phone.cancel, phone.close_app, phone.list_apps, phone.press_back,
 *    phone.press_key, phone.print_app, phone.type_text, phone.scroll, phone.swipe,
 *    phone.gesture (virtual padrão; main só explícito; user=999 = clone declarado);
 *  - phone.now_playing e phone.macro (motor do módulo gadgetlink sobre o host fino);
 *  - Grupo C: phone.run_task/list_tasks/task_status/wait_task/steer_task/answer_task/
 *    cancel_task sobre o motor Mika (RemoteTaskService, escopo gadgetlink; sem modelo
 *    = model_not_configured; pagamento/confirmação nunca aprovados pelo link).
 *  - grupo B: phone.media, phone.wake, phone.unlock (só credencial local), phone.touch_overlays,
 *    phone.reconcile (leitura da auditoria), phone.run_batch (allowlist atômica), phone.stream_start/stop.
 * Nada de SMS, contatos, saúde ou chamadas: não há spec, não há handler, não há rota.
 * As specs phone.* reusam os metadados do PhoneCatalog (ver GadgetPhoneReadCommands).
 *
 * Portão fail-closed ([gate], explícito no despachante): quitRequested ou link
 * desligado nega TUDO; phone.* exige ainda controle ligado e, para escrever, escrita
 * liberada. O host reconfere o mesmo portão a cada operação/passo de macro.
 */
object GadgetLinkCommands {
    private const val WAIT_SHOWN_MS = 20L
    private const val PREFS = "gadget_link"
    private const val KEY_STUBS = "link_measure_stubs"

    /**
     * Flag histórica da medição de stubs. O catálogo fino não anuncia stub nenhum
     * (só comandos implementados), então ela não muda o anunciado; mantida para a UI.
     */
    fun measureStubs(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_STUBS, false)

    fun setMeasureStubs(context: Context, on: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_STUBS, on).commit()
    }

    fun auditFile(context: Context) = File(context.applicationContext.filesDir, "gadgetlink/link-invoke-audit.log")

    /** Catálogo fechado do link. [lease] é aceito por compatibilidade e não é usado. */
    internal fun catalog(context: Context, lease: Any? = null): CommandCatalog {
        val host = GadgetPhoneHost.of(context)
        val note: (String) -> Unit = { GadgetLink.log(it) }
        val phone = GadgetPhoneReadCommands.specs(host, note) + listOf(
            GadgetPhoneReadCommands.specFromStub(
                "phone.open_app",
                optional = mapOf(
                    "cold" to ParamSpec(ParamType.BOOLEAN, "Restart the app first (default false, virtual only)."),
                    "target" to ParamSpec(ParamType.STRING, "virtual (default, the agent window) or main (the owner's screen)"),
                ),
            ) { params ->
                CommandResult.Ok(runBlocking {
                    host.openApp(
                        GadgetPhoneReadCommands.str(params, "package").orEmpty(),
                        GadgetPhoneReadCommands.bool(params, "cold") ?: false,
                        GadgetPhoneReadCommands.str(params, "target") ?: "virtual",
                    )
                })
            },
            GadgetPhoneReadCommands.specFromStub(
                "phone.tap",
                optional = mapOf(
                    "ref" to ParamSpec(ParamType.STRING, "Element identifier from phone.get_tree (virtual only)"),
                    "snapshotId" to ParamSpec(ParamType.STRING, "Snapshot identifier corresponding to ref"),
                    "x" to ParamSpec(ParamType.INTEGER, "Normalized X [0-999]"),
                    "y" to ParamSpec(ParamType.INTEGER, "Normalized Y [0-999]"),
                    "clicks" to ParamSpec(ParamType.INTEGER, "Tap count [1-2]"),
                    "screen" to GadgetPhoneReadCommands.screenParam,
                ),
            ) { params -> CommandResult.Ok(runBlocking { host.tap(params) }) },
            GadgetPhoneReadCommands.specFromStub("phone.volume", immediate = true) { params ->
                CommandResult.Ok(host.volume(
                    GadgetPhoneReadCommands.int(params, "level"),
                    GadgetPhoneReadCommands.str(params, "direction"),
                ))
            },
            // Grupo A — sessão/apps. Handler único: host.act reconfere o gate a cada chamada.
            // writes=false de propósito: parar/libertar a sessão tem de funcionar mesmo com escrita desligada (gate de controle continua exigido).
            GadgetPhoneReadCommands.specFromStub("phone.cancel", writes = false) { params ->
                CommandResult.Ok(runBlocking { host.act("phone.cancel", params) })
            },
            GadgetPhoneReadCommands.specManual(
                "phone.close_app",
                "Close one app for real via the helper (force-stop by default; force_stop=false uses am kill). user=999 closes the clone copy; omit user for the main copy. The link session and other apps stay.",
                required = mapOf(
                    "package" to ParamSpec(ParamType.STRING, "Exact Android application package name"),
                    "request_id" to ParamSpec(ParamType.STRING, "Unique UUID idempotency key for this action. Never reuse for a different operation. [max 64 chars]"),
                ),
                optional = mapOf(
                    "user" to ParamSpec(ParamType.INTEGER, "Android user id of the copy to close (999 = clone); omit for the main copy"),
                    "force_stop" to ParamSpec(ParamType.BOOLEAN, "true (default) force-stops; false only kills background processes"),
                ),
            ) { params -> CommandResult.Ok(runBlocking { host.act("phone.close_app", params) }) },
            GadgetPhoneReadCommands.specFromStub(
                "phone.list_apps",
                optional = mapOf(
                    "query" to ParamSpec(ParamType.STRING, "Filter by package or label substring (case-insensitive)"),
                    "limit" to ParamSpec(ParamType.INTEGER, "Max apps returned [1-1000], default 500"),
                ),
            ) { params -> CommandResult.Ok(runBlocking { host.act("phone.list_apps", params) }) },
            GadgetPhoneReadCommands.specFromStub(
                "phone.press_back",
                optional = mapOf("target" to GadgetPhoneReadCommands.screenParam),
            ) { params -> CommandResult.Ok(runBlocking { host.act("phone.press_back", params) }) },
            GadgetPhoneReadCommands.specFromStub(
                "phone.press_key",
                optional = mapOf("target" to GadgetPhoneReadCommands.screenParam),
            ) { params -> CommandResult.Ok(runBlocking { host.act("phone.press_key", params) }) },
            GadgetPhoneReadCommands.specManual(
                "phone.print_app",
                "Screenshot of an app: with package, opens it in the virtual display first (user=999 opens the clone copy) and returns a JPEG; without package, screenshots the current virtual screen. target=main only when explicit.",
                optional = mapOf(
                    "package" to ParamSpec(ParamType.STRING, "Exact Android application package name to open before the screenshot"),
                    "user" to ParamSpec(ParamType.INTEGER, "Android user id of the copy to open (999 = clone, virtual only); omit for the main copy"),
                    "cold" to ParamSpec(ParamType.BOOLEAN, "Restart the app first (default false)"),
                    "target" to GadgetPhoneReadCommands.screenParam,
                    "request_id" to ParamSpec(ParamType.STRING, "Unique UUID idempotency key for this action. Never reuse for a different operation. [max 64 chars]"),
                ),
            ) { params -> CommandResult.Ok(runBlocking { host.act("phone.print_app", params) }) },
            GadgetPhoneReadCommands.specFromStub("phone.type_text") { params ->
                CommandResult.Ok(runBlocking { host.act("phone.type_text", params) })
            },
            GadgetPhoneReadCommands.specFromStub(
                "phone.scroll",
                optional = mapOf(
                    "amount" to ParamSpec(ParamType.INTEGER, "Amount 1-20 (default 3) [1-20]"),
                    "x" to ParamSpec(ParamType.INTEGER, "Normalized X [0-999]"),
                    "y" to ParamSpec(ParamType.INTEGER, "Normalized Y [0-999]"),
                    "distance" to ParamSpec(ParamType.INTEGER, "Normalized distance [1-900]"),
                    "durationMs" to ParamSpec(ParamType.INTEGER, "Gesture duration ms [50-5000]"),
                    "screen" to GadgetPhoneReadCommands.screenParam,
                ),
            ) { params -> CommandResult.Ok(runBlocking { host.act("phone.scroll", params) }) },
            GadgetPhoneReadCommands.specFromStub(
                "phone.swipe",
                optional = mapOf(
                    "startX" to ParamSpec(ParamType.INTEGER, "Start X [0-999]"),
                    "startY" to ParamSpec(ParamType.INTEGER, "Start Y [0-999]"),
                    "endX" to ParamSpec(ParamType.INTEGER, "End X [0-999]"),
                    "endY" to ParamSpec(ParamType.INTEGER, "End Y [0-999]"),
                    "direction" to ParamSpec(ParamType.STRING, "up, down, left or right (instead of endpoints)"),
                    "distance" to ParamSpec(ParamType.INTEGER, "Normalized distance [1-900]"),
                    "durationMs" to ParamSpec(ParamType.INTEGER, "Gesture duration ms [50-5000]"),
                    "screen" to GadgetPhoneReadCommands.screenParam,
                ),
            ) { params -> CommandResult.Ok(runBlocking { host.act("phone.swipe", params) }) },
            GadgetPhoneReadCommands.specFromStub(
                "phone.gesture",
                optional = mapOf(
                    "durationMs" to ParamSpec(ParamType.INTEGER, "Gesture duration ms [50-5000]"),
                    "screen" to GadgetPhoneReadCommands.screenParam,
                ),
            ) { params -> CommandResult.Ok(runBlocking { host.act("phone.gesture", params) }) },
            NowPlaying.spec(reader = { host.nowPlaying() }, note = note),
            PhoneMacro.spec(device = { host.macroDevice() }, note = note),
            // Grupo B (mídia/tela/sistema): motores existentes, gate fail-closed do despachante+host.
            GadgetPhoneReadCommands.specFromStub("phone.media", immediate = true) { params ->
                CommandResult.Ok(host.media(GadgetPhoneReadCommands.str(params, "action").orEmpty()))
            },
            GadgetPhoneReadCommands.specFromStub("phone.touch_overlays", immediate = true) { params ->
                CommandResult.Ok(host.touchOverlays(
                    GadgetPhoneReadCommands.bool(params, "show_touches"),
                    GadgetPhoneReadCommands.bool(params, "pointer_location"),
                ))
            },
            GadgetPhoneReadCommands.specFromStub("phone.reconcile", immediate = true) { params ->
                host.checkAccess(writes = false)
                val audit = auditFile(context)
                val lines = listOf(File(audit.path + ".1"), audit)
                    .filter { it.isFile }.flatMap { runCatching { it.readLines() }.getOrDefault(emptyList()) }
                CommandResult.Ok(Reconcile.lookup(params, lines))
            },
            GadgetPhoneReadCommands.specFromStub("phone.run_batch") { params ->
                val device = host.macroDevice()
                CommandResult.Ok(RunBatch.execute(params) { name, args -> device.act(name, args) })
            },
            StreamControl.startSpec(start = { args -> GadgetStream.start(host, args) }, note = note),
            StreamControl.stopSpec(stop = { GadgetStream.stop() }, note = note),
        ) + PhoneTaskCommands.specs(GadgetTaskEngine(context)) + PhoneUnlockCommands.specs(unlockEngine(context), note)
        return CommandCatalog(LinkTestCommands.all() + phone)
    }

    /** Adaptador unlock/wake estrito (zero param, recusa param, trava do motor local). */
    private fun unlockEngine(context: Context): UnlockEngine {
        val app = context.applicationContext
        check(app is MikaApp) { "phone.unlock requires MikaApp" }
        val access = app.deviceAccess.access
        fun allowed() = !GadgetPhoneAccess.quitRequested(app) && GadgetLink.linkEnabled(app) &&
            GadgetPhoneAccess.controlEnabled(app) && GadgetPhoneAccess.writesEnabled(app)
        fun outcome(r: com.wangzan101.mika.core.device.DeviceAccessResult) = UnlockOutcome(
            status = r.status, awake = r.state?.interactive,
            locked = r.state?.let { it.keyguardShowing || it.deviceLocked },
            credentialConfigured = r.credentialConfigured, attemptBlocked = r.attemptBlocked)
        return object : UnlockEngine {
            override fun wake(): UnlockOutcome =
                if (!allowed()) UnlockOutcome("disabled") else outcome(runBlocking { access.wake() })
            override fun unlock(): UnlockOutcome =
                outcome(runBlocking { access.unlock { allowed() } })
        }
    }

    /** Portão local explícito, fail-closed. Motivo curto vai no detail do local_gate_denied. */
    fun gate(context: Context): LocalGate {
        val app = context.applicationContext
        return LocalGate { command ->
            when {
                GadgetPhoneAccess.quitRequested(app) -> "app stopped (quit requested)"
                !GadgetLink.linkEnabled(app) -> "link disabled"
                command.name.startsWith("phone.") && !GadgetPhoneAccess.controlEnabled(app) ->
                    "phone control disabled"
                command.name.startsWith("phone.") && command.writes && !GadgetPhoneAccess.writesEnabled(app) ->
                    "phone writes disabled"
                else -> null
            }
        }
    }

    /** Despachante com o portão acima e auditoria local fora do caminho do comando. */
    fun dispatcher(context: Context, catalog: CommandCatalog): CommandDispatcher {
        val audit = InvokeAuditLog(auditFile(context))
        return CommandDispatcher(catalog, gate(context), audit = { entry ->
            audit.append(entry)
            GadgetLink.log("link: invoke ${entry.command} ${entry.outcome} ${entry.durationMs}ms" +
                (if (entry.waitMs >= WAIT_SHOWN_MS) " wait=${entry.waitMs}ms" else "") +
                if (entry.deduplicated) " (dedup)" else "")
        }, onHandlerException = { command, e ->
            GadgetLink.log("link: invoke $command threw ${e.javaClass.simpleName}")
        })
    }
}
