package com.wangzan101.mika.gadget

import com.darlisonfarich.gadgetlink.DelegationLog
import com.darlisonfarich.gadgetlink.commands.CommandResult
import com.darlisonfarich.gadgetlink.commands.CommandSpec
import com.darlisonfarich.gadgetlink.commands.ErrorCode
import com.darlisonfarich.gadgetlink.commands.ParamSpec
import com.darlisonfarich.gadgetlink.commands.ParamType
import com.darlisonfarich.gadgetlink.commands.PhoneCatalog
import com.wangzan101.mika.cap.phone.shell.ExceptionLine
import com.wangzan101.mika.core.shell.BackgroundSurvival
import com.wangzan101.mika.core.shell.PhoneState
import com.wangzan101.mika.core.shell.RefusalWord
import com.wangzan101.mika.core.uistate.ScreenDiagnosis
import com.wangzan101.mika.mcp.DirectPhoneBatchSteps
import com.wangzan101.mika.mcp.DirectPhoneStaleRetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** Only direct-screen tools. Task submission, credential entry and issuing approvals are separate local capabilities. */
internal object GadgetPhoneActions {
    private val deviceActions = setOf("phone.wake", "phone.unlock")
    private val actions = setOf("phone.open_app", "phone.tap", "phone.type_text", "phone.scroll", "phone.swipe",
        "phone.gesture", "phone.press_key", "phone.volume", "phone.media", "phone.press_back", "phone.run_batch")
    private val metadata = mapOf(
        // Build 64: `device` is the phone's portrait (screen, app in front, players, volumes, battery, network, helper).
        "phone.status" to setOf("active", "writeEnabled", "busy", "sessionTtlMs", "pendingIntents", "launchInFlight", "launchClosePending",
            "device"),
        "phone.reconcile" to setOf("kind", "journalState", "checkpointState", "executionUnknown", "retryable",
            "requiresFreshObservation", "total", "completed", "nextIndex", "nextJournalState"),
        "phone.list_apps" to setOf("apps"),
        "phone.run_batch" to setOf("completed"),
        // Build 74: which apps of the released windows still play (their process outlives the window), or were stopped.
        "phone.cancel" to setOf("closed", "cancelledIntents", "closePending", "stillPlaying", "appsStopped", "mediaChecked"),
        // Build 74: one app closed, the session kept (see AgentAppClose).
        CLOSE_APP to setOf("closed", "package", "user", "tasksClosed", "verified", "media", "forceStopped", "forceStopRefused",
            "active", "agentWindows", "mainScreenUnchanged", "tasksFailed"),
        // Build 61: Show taps and Pointer location through the helper (TouchOverlays); not a screen action, never a batch step.
        "phone.touch_overlays" to setOf("show_touches", "pointer_location"),
        // Build 61: the level the phone now has (read back), and the media key that was sent.
        "phone.volume" to setOf("level", "index", "max", "muted"),
        // Build 64: what a play_search left playing (or the player's own error).
        "phone.media" to setOf("action", "playing", "state", "package", "app", "title", "artist", "playerError", "openedInAgentWindow"),
    )

    /**
     * The names a batch step may carry as announced in commands_v2, with the internal name the host runs. The host
     * only knows the internal ones, so a step is translated here exactly like the command itself is.
     */
    private val batchSteps: Map<String, String> = (actions - "phone.run_batch").associateWith { PhoneCatalog.MIKA.getValue(it) }

    // Build 78: the two modes are named on the wire and distinct — target "virtual" is the agent's own window
    // (the agent's computer), target "main" is the owner's screen. No user on main opens the agent's version.
    private val openAppDescription = "Open an installed application. Two modes: target \"virtual\" (the default) opens it in the agent's virtual display, its own " +
        "window (invisible to the owner); target \"main\" opens it on the phone's main screen, in front of the owner, which only the " +
        "owner may ask for (or approve when you ask). The owner's previous app comes back by itself ~25 s after your last " +
        "step there, unless stay is true. If the app shows a screen only the owner can handle (login, password, " +
        "verification) the call fails with app_needs_user and that screen is kept in your window: ask the owner whether to " +
        "open it on their screen, and if yes call this again with target main (it hands that very screen over). If the call " +
        "fails with app_left_agent_window, the app moved itself to the owner's screen: stop acting on it and tell the owner. " +
        "An app installed twice (dual apps, work profile: the phone shows both as the same name, told apart by a badge) " +
        "has two phone.list_apps entries with user and profile (normal, user 0; copy, e.g. user 999), and agentUses true " +
        "on the one the owner set you to use: open that one (user from that entry). Leaving user out opens the agentUses " +
        "version on both screens — on the owner's screen too, so a copy the agent uses (e.g. WhatsApp, or Muse itself) " +
        "opens in front of the owner, never the owner's normal one by accident; pass user 0 only when the owner asked " +
        "for their normal version. In your window the other version is refused (main_copy_reserved / " +
        "normal_version_chosen, saying which to use); on the owner's screen an explicit user is respected either way. " +
        "A copy already open in your window asked onto the owner's screen is refused by name " +
        "(app_open_on_virtual_display), never moved silently. A copy has its own task and " +
        "account, so it opens in your window even while the owner uses the normal one " +
        "(build 89: the owner using the normal version on their screen never blocks your window; " +
        "only another agent task holding the copy refuses, as app_in_use_by_other_task). Never type " +
        "the owner's passwords. The local app, stop and write authorization applies to both."
    /** Build 68 (owner, 06/12): the list tells the two versions of an app apart. */
    private val listAppsDescription = "List installed application package names and labels. An app installed twice (dual " +
        "apps, work profile) is listed once per version, each with user, profile (normal or copy), a label saying which " +
        "(e.g. \"WhatsApp (normal, u0)\", \"WhatsApp (cópia, u999)\") and agentUses: true on the version the owner set you " +
        "to use. An entry without user is an app installed once."
    /** Build 68: the link reaches the copy in another user (dual apps, work profile) the host already opens for its own tasks. */
    private val userParam = ParamSpec(ParamType.INTEGER,
        "Only to name a version of an app installed twice (dual apps, work profile): the user of that version's phone.list_apps entry. Leave out to open the version the owner set you to use (agentUses true), on either screen; user 0 is the owner's normal version.")
    private val stayParam = ParamSpec(ParamType.BOOLEAN,
        "With target main: keep the app in front of the owner when you finish (they want to use it); default false.")

    /** Build 74 (owner, 09/12): the command to close one app; until now phone.cancel ended the whole session. */
    internal const val CLOSE_APP = "phone.close_app"
    internal const val CLOSE_APP_HOST = "phone_close_app"
    private val requestIdParam = ParamSpec(ParamType.STRING,
        "Unique idempotency key for this action, 8-64 characters of A-Z, a-z, 0-9, _ or -. Never reuse for a different operation.")
    private val closeAppDescription = "Close ONE app open in your windows (phone.status device.agentWindows) and keep the " +
        "session and every other window. It closes that app's task on your window only (like swiping it away in recents; " +
        "never anything on the owner's screen), releases its window and checks the app is gone. If it still plays sound " +
        "after that (a music app's player outlives its screen), its process is stopped: force-stop of that copy only, " +
        "refused while the owner has it open on their screen. Answers closed, media (not_playing, stopped, still_playing " +
        "or unknown), forceStopped, forceStopRefused and agentWindows (the windows left). Say the app is closed only when " +
        "closed is true, and that it stopped playing only when media is stopped or not_playing. force_stop true also stops " +
        "a silent app's process (only when the owner asked to quit the app for good: it loses where it was). phone.cancel " +
        "ends the whole session instead."
    private val closeAppRequired = linkedMapOf(
        "package" to ParamSpec(ParamType.STRING, "Exact package of the app to close, as in phone.status device.agentWindows."),
        "request_id" to requestIdParam,
    )
    private val closeAppOptional = linkedMapOf(
        "user" to ParamSpec(ParamType.INTEGER,
            "Only to pick between copies of an app installed twice: the user of that copy's device.agentWindows entry. Leave out to close the copy open in your window (the normal version, or the only copy held)."),
        "force_stop" to ParamSpec(ParamType.BOOLEAN,
            "Also stop the app's process when it is silent (default false: only an app still playing is stopped)."),
    )
    private val cancelDescription = "End your control session and release all your windows. It does not end the apps' " +
        "processes: an app playing sound keeps playing (music the owner asked for goes on), and the answer lists it in " +
        "stillPlaying. Never report an app as closed after this command alone. To close one app and keep the session, use " +
        "phone.close_app; close_apps true here also stops every app of the session still playing (appsStopped)."
    private val closeAppsParam = ParamSpec(ParamType.BOOLEAN,
        "Also stop the apps of the released windows that still play (default false: music keeps playing).")
    private val pressKeyDescription = "Press a key allowed by the agent virtual-display key policy. HOME, volume and media " +
        "keys work the same in your window and, with screen=main (or target=main), on the phone main screen " +
        "(home/back/recents included); Power remains blocked. Recents (KEYCODE_APP_SWITCH) is allowed in your " +
        "window too (build 89). Plain aliases home, recents, back, enter, escape and tab are accepted too. " +
        "To close an app use phone.close_app, never keys. An unknown or disallowed key answers invalid_key."

    /**
     * Build 64: what the Muse reads about the two commands that now do more than the generated catalog (the mika golden)
     * says. Kept here, like [openAppDescription], so PhoneCatalog stays exactly the generated one.
     */
    private val statusDescription = "Everything about the phone at once, in milliseconds: device.screen (on/off), " +
        "device.locked, device.inFrontOfUser (the app on the owner's screen), device.agentWindows (apps open in your own " +
        "windows), device.media (every player: app, playing/paused/error, title, artist, the player's own error such as " +
        "logged out; the first receives media keys), device.volume, device.battery, device.network, device.helper; plus " +
        "session state and whether writes are permitted. Call it first whenever the request depends on what the phone is " +
        "doing (what is playing and where, which app is open, whether an app is ready) instead of opening apps to find out."
    private val mediaDescription = "Control the phone's music without touching any screen. play, pause (real play/pause, not toggles), " +
        "play_pause, stop, next or previous go to the active player (the music playing, wherever it is). play_search plays what query finds straight " +
        "in a player (package, else the one in use), opening nothing on the owner's screen, and answers playing, app, title " +
        "and artist, or the player's own error in playerError (e.g. logged out: tell the owner). Use play_search to play " +
        "music instead of opening the app. Works with no app open and the screen off."
    private val mediaRequired = linkedMapOf(
        "action" to ParamSpec(ParamType.STRING, "play, pause, play_pause, stop, next, previous or play_search"),
        "request_id" to ParamSpec(ParamType.STRING, "Unique UUID idempotency key for this action. Never reuse for a different operation. [max 64 chars]"),
    )
    private val mediaSearchParams = linkedMapOf(
        "query" to ParamSpec(ParamType.STRING, "For play_search: what to play (song, artist, album, playlist or genre). [max 200 chars]"),
        "package" to ParamSpec(ParamType.STRING, "For play_search: the player app's package (see phone.status device.media); omit for the one in use."),
    )
    /**
     * Build 60: which screen the call works on. Absent or "agent": the agent's own window (invisible to the owner).
     * "main": the phone's own screen, in front of the owner, only when the owner asked for it in the conversation.
     */
    internal val screenParam = ParamSpec(ParamType.STRING,
        "Screen: agent (default, the agent's own invisible window) or main (the phone's own screen, in front of the owner; only when the owner asked for it, or approved it when you asked because the agent's window could not do the job).")
    /** Build 90: callers naturally send target=main/virtual (open_app vocabulary); accept it as screen alias. */
    private val targetParam = ParamSpec(ParamType.STRING,
        "Alias of screen: virtual/agent (default, agent's window) or main (phone's own screen; only when the owner asked).")
    /** Build 90: gesto controlável no avulso — direção/distância/duração além dos endpoints. */
    private val gestureParams = mapOf(
        "phone.swipe" to linkedMapOf(
            "direction" to ParamSpec(ParamType.STRING, "Finger direction up/down/left/right; alternative to startX/startY/endX/endY, with distance and optional center x/y."),
            "distance" to ParamSpec(ParamType.INTEGER, "Finger travel with direction, normalized 1-900 (default 300). [1-900]"),
            "x" to ParamSpec(ParamType.INTEGER, "Gesture center X [0-999] (with y; default 500)."),
            "y" to ParamSpec(ParamType.INTEGER, "Gesture center Y [0-999] (with x; default 500)."),
            "duration_ms" to ParamSpec(ParamType.INTEGER, "Alias of durationMs [50-5000]."),
        ),
        "phone.scroll" to linkedMapOf(
            "distance" to ParamSpec(ParamType.INTEGER, "Exact finger travel, normalized 1-900 (overrides amount). [1-900]"),
            "durationMs" to ParamSpec(ParamType.INTEGER, "Gesture duration ms [50-5000]."),
            "duration_ms" to ParamSpec(ParamType.INTEGER, "Alias of durationMs [50-5000]."),
        ),
    )
    private val screenActions = setOf("phone.open_app", "phone.tap", "phone.type_text", "phone.scroll", "phone.swipe",
        "phone.gesture", "phone.press_key", "phone.press_back", "phone.run_batch")

    /**
     * Build 63: no screen and milliseconds long (the host answers them before its lock and the intention queue), so the
     * link's dispatcher keeps a slot for them and serves them before queued screen work (see CommandSpec.immediate).
     */
    private val immediateActions = setOf("phone.volume", "phone.media", "phone.status")

    private val openAppTarget = ParamSpec(ParamType.STRING,
        "Which of the two modes receives the app: virtual (default, the agent's own window — its computer, invisible to the owner) or main (the owner's screen, in front of the owner; only when the owner asked).")

    /**
     * [scope] is the live registration (see [GadgetPhoneLease.scope]), deliberately not the session's read
     * scope: a write that already ran must never be reported as `unavailable` because a local task or a
     * helper restart retired the session meanwhile, and reconcile/status/cancel must keep answering
     * exactly then. The host's journal deduplicates writes by request_id across sessions.
     */
    fun specs(
        scope: () -> String?,
        /** Where [failureLine] goes: the link's own log. The wire audit never carries a detail, so this line is the only place a failure keeps both the wire code and the host's raw reason. */
        note: (String) -> Unit = {},
        deviceCall: suspend (String) -> JsonObject = { JsonObject(mapOf("status" to JsonPrimitive("device_unavailable"))) },
        call: suspend (String, JsonObject) -> JsonObject,
    ): List<CommandSpec> =
        PhoneCatalog.stubs().filter { it.name in actions || it.name in metadata || it.name in deviceActions }.map { stub ->
            val openApp = stub.name == "phone.open_app"
            val media = stub.name == "phone.media"
            val description = when (stub.name) {
                "phone.open_app" -> openAppDescription
                "phone.list_apps" -> listAppsDescription
                "phone.status" -> statusDescription
                "phone.media" -> mediaDescription
                "phone.cancel" -> cancelDescription
                "phone.press_key" -> pressKeyDescription
                "phone.swipe" -> "Swipe on the agent window (target virtual, default) or the phone main screen (target main, only when the owner asked). " +
                    "Give startX/startY/endX/endY (0-999), or direction (finger direction up/down/left/right) with distance 1-900 and optional center x/y. durationMs/duration_ms 50-5000."
                "phone.scroll" -> "Scroll on the agent window (target virtual, default) or the phone main screen (target main, only when the owner asked). " +
                    "direction is where the content goes (down = further down); amount 1-20 or exact distance 1-900, optional center x/y, durationMs/duration_ms 50-5000."
                else -> stub.description.removePrefix(CommandSpec.STUB_PREFIX)
            }
            CommandSpec(stub.name, description,
                if (media) mediaRequired else stub.required,
                (if (openApp) stub.optional + ("target" to openAppTarget) + ("stay" to stayParam) + ("user" to userParam)
                else if (media) mediaSearchParams + stub.optional
                else if (stub.name == "phone.cancel") stub.optional + (CLOSE_APPS_PARAM to closeAppsParam)
                else stub.optional + gestureParams[stub.name].orEmpty()) +
                    (if (stub.name in screenActions) mapOf("screen" to screenParam) + (if (openApp) emptyMap() else mapOf("target" to targetParam)) else emptyMap()),
                stub.timeoutMs, stub.writes, implemented = true,
                // Cancel ends the registration's pending work as its expected effect.
                replayScope = if (stub.name == "phone.cancel") null else scope,
                immediate = stub.name in immediateActions,
            ) { args ->
                if (stub.name in screenActions && !openApp) targetProblem(args)?.let {
                    return@CommandSpec CommandResult.Err(ErrorCode.EXECUTOR_ERROR, it)
                }
                val raw = try {
                    runBlocking {
                        if (stub.name in deviceActions) deviceCall(stub.name)
                        else call(PhoneCatalog.MIKA.getValue(stub.name), translate(stub.name, args))
                    }
                } catch (t: Throwable) {
                    // The host itself blew up before answering: the dispatcher still names the exception
                    // on the wire, and the link log keeps the stage too, like every other failure line.
                    // An interrupt or a cancellation is the dispatcher's own timeout, not a host failure.
                    // Build 68 (diagnosis of 06/12): the exception itself (type, message, first frames) too, in the local log only.
                    // Build 80 (crítico B4): o motivo novo é só a classe — exceptionSummary levaria a
                    // mensagem (que pode ecoar tela/token) pra linha, mesmo sanitizada.
                    if (t !is InterruptedException && t !is CancellationException) runCatching {
                        note("phone: ${stub.name} executor_error stage=host kind=${RefusalWord.of("host_failed", t.javaClass.simpleName)} " +
                            "threw ${ExceptionLine.of(t)} etapa=host motivo=${t.javaClass.simpleName.ifBlank { "Throwable" }}")
                    }
                    throw t
                }
                val outcome = if (stub.name in deviceActions) deviceResult(stub.name, raw) else result(stub.name, raw)
                outcome.also { r -> if (r is CommandResult.Err) runCatching { note(failureLine(stub.name, r, raw)) } }
            }
        }

    /**
     * Build 74: phone.close_app, made here with the same handler as the others. It is not in the generated mika catalog, so
     * it enters the link's catalog among the extra commands (CommandCatalog.museManus), not as a replaced stub.
     */
    fun closeAppSpec(scope: () -> String?, note: (String) -> Unit = {}, call: suspend (String, JsonObject) -> JsonObject): CommandSpec =
        CommandSpec(CLOSE_APP, closeAppDescription, closeAppRequired, closeAppOptional, CLOSE_APP_TIMEOUT_MS, writes = true,
            implemented = true, replayScope = scope) { args ->
            val raw = try {
                runBlocking { call(CLOSE_APP_HOST, args) }
            } catch (t: Throwable) {
                if (t !is InterruptedException && t !is CancellationException) runCatching {
                    note("phone: $CLOSE_APP executor_error stage=host kind=${RefusalWord.of("host_failed", t.javaClass.simpleName)} threw ${ExceptionLine.of(t)} etapa=host motivo=${t.javaClass.simpleName.ifBlank { "Throwable" }}")
                }
                throw t
            }
            result(CLOSE_APP, raw).also { r -> if (r is CommandResult.Err) runCatching { note(failureLine(CLOSE_APP, r, raw)) } }
        }

    /** Lock wait behind an action (up to the launch cap is refused as launch_in_flight), the close, and the player's stop. */
    private const val CLOSE_APP_TIMEOUT_MS = 20_000L
    /** phone.cancel's option (AndroidDirectPhoneHost.CLOSE_APPS_ARG). */
    private const val CLOSE_APPS_PARAM = "close_apps"

    private fun deviceResult(name: String, raw: JsonObject): CommandResult {
        val status = (raw["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "device_unavailable"
        val success = if (name == "phone.wake") status == "awake" else status == "unlocked"
        return if (success) CommandResult.Ok(JsonObject(mapOf("ok" to JsonPrimitive(true), "status" to JsonPrimitive(status))))
        else CommandResult.Err(ErrorCode.UNAVAILABLE, deviceUnavailableReason(status))
    }

    internal fun deviceUnavailableReason(status: String): String = when (status) {
        "helper_unavailable" -> "helper_required_for_credential_unlock"
        "disabled" -> "device_access_disabled"
        "first_unlock_required" -> "first_unlock_required"
        "attempt_blocked" -> "credential_attempt_blocked"
        "credential_required" -> "credential_not_configured"
        "credential_unavailable" -> "credential_unavailable"
        "unsupported_keyguard" -> "unsupported_keyguard"
        "credential_kind_mismatch" -> "credential_kind_mismatch"
        "wake_failed" -> "wake_failed"
        "dismiss_failed" -> "keyguard_dismiss_failed"
        "input_failed" -> "credential_entry_failed"
        "unlock_failed" -> "unlock_failed"
        else -> "device_unavailable"
    }

    /**
     * One log line for a failed phone command: the code and detail that go on the wire, then the host's raw reason and
     * cause, which the wire detail may have folded away (`launch_timeout_unknown` + `start_app_timeout` leave as the
     * bare `reconcile_request_id`), the stage the failure stopped at (create/launch/arrive/session — the host's own
     * field when it sent one, derived from the raw reason otherwise), the shell facts the host attached (which shell
     * served, the display refusal kind, the ladder rung and flag set tried, the hands state and what an opening needs when the helper is absent), and,
     * for an open that did not reach the front, what was in front and whether the background-launch token was
     * present. Fixed vocabulary only: every value is a plain code, a number or a package name, never screen content.
     * Build 80: the line always ends `etapa=<stage or command> motivo=<fixed code or sem_motivo_registrado>`, so a
     * failed tap, macro step or batch is never mute in the link log (the macro device logs through here too).
     */
    internal fun failureLine(name: String, err: CommandResult.Err, raw: JsonObject): String {
        val failedStep = ((raw["results"] as? JsonArray)?.lastOrNull() as? JsonObject)?.takeIf { it["ok"] != JsonPrimitive(true) }
        val source = failedStep ?: raw
        fun word(key: String) = (source[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { SAFE_CODE.matches(it) }
        fun num(key: String) = (source[key] as? JsonPrimitive)?.content?.takeIf { SHORT_NUMBER.matches(it) }
        val message = (source["message"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        val front = FRONT_PACKAGE.find(message)?.groupValues?.get(1)
        val rawError = (source["error"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        // Build 80: `operation_failed:<Classe>` (ToolDispatcher) é tipo, não texto: a linha guarda a classe.
        val operationFailed = rawError?.takeIf { OPERATION_FAILED.matches(it) }
        val reason = word("error")
        // A cause may be an exception class name (operation_failed's cause); fixed shape only, never free text.
        val cause = word("cause") ?: (source["cause"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { EXCEPTION_NAME.matches(it) }
        val stage = word("stage") ?: when {
            cause == "session_replaced" || reason == "session_not_found" -> "session"
            reason == "phone_unavailable" && cause?.startsWith("display_") == true -> "create"
            reason == "launch_failed" -> "launch"
            reason == "app_not_in_front" -> "arrive"
            else -> null
        }
        // Build 80 (FAILED nunca mudo): toda falha de toque/macro/batch sai com etapa e motivo nomeados.
        // Etapa: a do host quando ele mandou; senão o próprio comando (tap, batch, open_app...).
        // Motivo: só código fixo (erro do host, cause ou o código do detail) passado pelo sanitizador do
        // link; texto livre — tela, argumento, token, e-mail — nunca vira motivo: sem código, a linha diz
        // que não há motivo registrado em vez de fingir um.
        val etapa = stage ?: name.removePrefix("phone.").replace('.', '_')
            .takeIf { SAFE_CODE.matches(it) } ?: "desconhecida"
        val motivo = (operationFailed ?: reason ?: cause
            ?: err.detail?.substringBefore(':')?.trim()?.takeIf { SAFE_CODE.matches(it) })
            ?.let { DelegationLog.safe(it) }?.takeIf { it.isNotBlank() } ?: "sem_motivo_registrado"
        return buildString {
            append("phone: ").append(name).append(' ').append(err.code.wire)
            // Build 68: an explained detail ("code: explanation") logs its code; the explanation is fixed text the log does not need.
            err.detail?.substringBefore(':')?.takeIf { SAFE_CODE.matches(it) }?.let { append(" detail=").append(it) }
            reason?.let { append(" raw=").append(it) }
            cause?.let { append(" cause=").append(it) }
            // The start was sent and silently never arrived while Mika had no visible window: the probable
            // cause on this device class is the vendor background-start permission being off (build 55).
            if (cause == null && reason == "app_not_in_front" && BackgroundSurvival.BACKGROUND_LAUNCH_TOKEN in message)
                append(" cause=background_start_permission_off")
            stage?.let { append(" stage=").append(it) }
            word("shell")?.let { append(" shell=").append(it) }
            word("kind")?.let { append(" kind=").append(it) }
            word("rung")?.let { append(" rung=").append(it) }
            num("set")?.let { append(" set=").append(it) }
            word("hands")?.let { append(" hands=").append(it) }
            word("display_mode")?.let { append(" display_mode=").append(it) }
            word("need")?.let { append(" need=").append(it) }
            if ("Nothing came to the foreground" in message) append(" front=none")
            else if (front != null) append(" front=").append(front)
            if (BackgroundSurvival.BACKGROUND_LAUNCH_TOKEN in message) append(" bal=1")
            append(" etapa=").append(etapa).append(" motivo=").append(motivo)
        }
    }

    /** Build 90: invalid/conflicting screen/target named, never silently dropped to the virtual window. */
    internal fun targetProblem(args: JsonObject): String? {
        fun norm(k: String): String? = when ((args[k] as? JsonPrimitive)?.content?.lowercase()) {
            "main" -> "main"; "agent", "virtual" -> "agent"; else -> null
        }
        if ("screen" in args && norm("screen") == null) return "invalid_target: screen must be agent or main"
        if ("target" in args && norm("target") == null) return "invalid_target: target must be virtual or main"
        if ("screen" in args && "target" in args && norm("screen") != norm("target"))
            return "invalid_target: screen and target disagree; give one"
        return null
    }

    /** A batch (and the reconcile of one) reaches the host with internal step names; other commands are untouched. */
    internal fun translate(name: String, args: JsonObject): JsonObject {
        // Build 90: target=main/virtual -> screen=main/agent (open_app keeps its own target).
        val aliased = if (name != "phone.open_app" && "target" in args) {
            val screen = when ((args["target"] as? JsonPrimitive)?.content?.lowercase()) {
                "main" -> "main"; "virtual", "agent" -> "agent"; else -> null
            }
            if (screen == null) args else JsonObject(args - "target" + ("screen" to JsonPrimitive(screen)))
        } else args
        if (name != "phone.run_batch" && name != "phone.reconcile") return aliased
        val commands = aliased["commands"] as? JsonArray ?: return aliased
        return JsonObject(aliased + ("commands" to DirectPhoneBatchSteps.toInternal(commands, batchSteps)))
    }

    internal fun result(name: String, raw: JsonObject): CommandResult {
        if (raw["ok"] == JsonPrimitive(true)) {
            // Executor replies may include an inline tree, typed text or target labels.
            // Screen content is available only via the two checked passive reads.
            // Build 64: `opened` (an app the action made appear elsewhere: pulled back into the agent's window, or a screen
            // only the owner can handle) is a package and fixed flags, never screen content; without it the Muse was blind
            // to a login thrown on the owner's screen.
            return CommandResult.Ok(JsonObject(raw.filterKeys { it == "ok" || it in metadata[name].orEmpty() || (it == "opened" && name in screenActions) }))
        }
        val failedStep = ((raw["results"] as? JsonArray)?.lastOrNull() as? JsonObject)
            ?.takeIf { it["ok"] != JsonPrimitive(true) }
        val error = (failedStep?.get("error") ?: raw["error"]) as? JsonPrimitive
        // A batch step carries its own host hint (including background_launch_blocked); preserve it
        // when the batch wrapper has no top-level cause.
        // Build 94: ScreenContext buries the launch hint in message (no cause). Recover ONLY the
        // fixed allowlisted token (display_refused/start_error), never free message text.
        val message = ((failedStep?.get("message") ?: raw["message"]) as? JsonPrimitive)?.content.orEmpty()
        val cause = ((failedStep?.get("cause") ?: raw["cause"]) as? JsonPrimitive)?.content
            ?: LAUNCH_HINT_TOKENS.firstOrNull { "$it:" in message } // legacy fallback; structured cause above wins
        val reason = error?.content
        // Part of a batch already ran: whatever stopped the rest, Muse must reconcile instead of retrying.
        // Build 80: completed counts successes only. When the step results ride along they are the proof —
        // an inflated completed (the failed step counted) must not force a reconcile of a batch where
        // nothing actually ran; without results (reconcile of a checkpoint) the host's count stands.
        // Crítico B5: successes-only alone also dropped the reconcile for a step that EXECUTED and
        // failed (a gesture that may have landed, a half-typed field) — retrying the batch would run
        // it again. So the reconcile is only suppressed when the failed step provably never ran:
        // the host said executed=false, a gate denied it, or it died resolving its target
        // (stale/ref) before any gesture. Every other failed step keeps the reconcile.
        val stepResults = raw["results"] as? JsonArray
        val completed = if (stepResults != null)
            stepResults.count { (it as? JsonObject)?.get("ok") == JsonPrimitive(true) }
        else (raw["completed"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
        val failedStepNotExecuted = failedStep != null && (
            failedStep["executed"] == JsonPrimitive(false) ||
                failedStep["gateDenied"] == JsonPrimitive(true) ||
                reason in NOT_EXECUTED_STEP_REASONS
            )
        if (completed > 0 || raw["executed"] == JsonPrimitive(true) ||
            (failedStep != null && !failedStepNotExecuted)
        )
            return CommandResult.Err(ErrorCode.EXECUTOR_ERROR, "reconcile_request_id")
        val gate = (failedStep ?: raw)["gateDenied"] == JsonPrimitive(true)
        return when {
            gate -> CommandResult.Err(ErrorCode.LOCAL_GATE_DENIED, reason?.takeIf { SAFE_CODE.matches(it) })
            reason == "app_in_use_by_user" || cause == "app_in_use_by_user" -> CommandResult.Err(ErrorCode.APP_IN_USE_BY_USER)
            reason in setOf("target_unresolved", "stale_ref", "stale_snapshot") -> {
                // The host retries a stale read itself before giving up; the count tells how persistent it was.
                val retries = ((failedStep ?: raw)["staleRetries"] as? JsonPrimitive)?.content?.toIntOrNull()?.takeIf { it > 0 }
                CommandResult.Err(ErrorCode.STALE_SNAPSHOT, retries?.let(DirectPhoneStaleRetry::retriesDetail))
            }
            // The phone is locked or dark (or accessibility is off), or the virtual screen gives only a black frame:
            // name it instead of the bare "needs the user".
            reason == "needs_user" && (cause in PHONE_STATES || cause == ScreenDiagnosis.DISPLAY_CAPTURE_UNAVAILABLE) ->
                CommandResult.Err(ErrorCode.LOCAL_GATE_DENIED, cause)
            reason in setOf("needs_user", "app_needs_user", "payment_requires_takeover", "password_requires_takeover", "approval_unavailable",
                "confirmation_required", "approval_required", "own_app", "app_access_denied", "guard_warning", "guard_stopped",
                "remote_access_disabled", "write_disabled") -> CommandResult.Err(ErrorCode.LOCAL_GATE_DENIED, reason)
            reason in setOf("delivery_unknown", "launch_timeout_unknown", "reconciliation_required", "checkpoint_unavailable") ->
                CommandResult.Err(ErrorCode.EXECUTOR_ERROR, "reconcile_request_id")
            // Never started because the phone had no session for the command in time: not a slow command, a missing
            // precondition. Say which one (the last blocker) instead of a bare timeout.
            reason == "wait_timeout" && cause == SESSION_PENDING -> CommandResult.Err(ErrorCode.UNAVAILABLE, SESSION_PENDING)
            // The wait ended on a resource that never freed (task_running, host_busy, slot_budget_exhausted): still a
            // timeout, but one that says what held it. Nothing was executed, so the detail is safe to name.
            reason == "wait_timeout" -> CommandResult.Err(ErrorCode.TIMEOUT, cause?.takeIf { SAFE_CODE.matches(it) })
            // Build 68: a copy (or the agent's window) is missing something the phone can get back by itself or with the
            // helper (the helper, the list of copies, the copy's user): nothing ran, so unavailable, explained, and never cached.
            reason in MISSING_SOMETHING -> CommandResult.Err(ErrorCode.UNAVAILABLE, explained(reason!!))
            // No app-only route for this key and no helper running.
            reason == "helper_required" -> CommandResult.Err(ErrorCode.UNAVAILABLE, "helper_required")
            // An opening that did not reach the virtual screen (cold start: no display, no owner, cold service). The
            // phone did not run anything, so this is a missing precondition, never a bare executor error. When Mika had
            // no visible window Android blocks the start without throwing, and the host's hint carries that token.
            reason in OPEN_NOT_REACHED -> CommandResult.Err(ErrorCode.UNAVAILABLE,
                openNotReachedDetail(reason!!, cause) + traceSuffix(cause, message))
            // The host names why it is unavailable (accessibility_off, gadget_link_down, ...) when it knows.
            reason in setOf("phone_unavailable", "launch_in_flight", "cancelled", "intent_queue_full", "session_not_found") ->
                CommandResult.Err(ErrorCode.UNAVAILABLE, cause?.takeIf { SAFE_CODE.matches(it) })
            // Build 89: close_app refusals are named states, not executor failures: not-in-windows is a
            // precondition the caller fixes from status; not-closed/close-failed say read status first.
            reason in CLOSE_REFUSALS -> CommandResult.Err(ErrorCode.UNAVAILABLE, explained(reason!!))
            // Build 95: main-screen launch outcomes are named states with a fixed explanation
            // (+ the host's safe structured cause when present), never a bare executor_error.
            reason in MAIN_LAUNCH_REFUSALS -> CommandResult.Err(ErrorCode.UNAVAILABLE,
                explained(reason!!) + (cause?.takeIf { SAFE_CODE.matches(it) }?.let { "; cause=$it" } ?: "") + traceSuffix(cause, message))
            // Build 68 (owner, 06/12): the owner set which version of this app the agent uses; say which one to open.
            reason in VERSION_REFUSALS -> CommandResult.Err(ErrorCode.EXECUTOR_ERROR, versionDetail(reason!!, (raw["useUser"] as? JsonPrimitive)?.intOrNull))
            // Build 80: the executor's own exception, named by type only (ToolDispatcher allowlists the class);
            // the class is the detail, never the exception message.
            reason != null && OPERATION_FAILED.matches(reason) ->
                CommandResult.Err(ErrorCode.EXECUTOR_ERROR, reason)
            // Build 90: key/action failures keep their route name + fixed explanation, never bare executor_error.
            reason != null && (reason == "action_failed" || reason.startsWith("action_failed_")) && SAFE_CODE.matches(reason) ->
                CommandResult.Err(ErrorCode.EXECUTOR_ERROR, "$reason: ${EXPLANATIONS.getValue("action_failed")}")
            // Never mute: an internal code without a mapping (invalid_commands, request_id_required, ...) still
            // reaches the caller as the detail, as long as it is a plain fixed code and not screen content.
            // Build 80: no usable code at all is named too (host_error_missing), never a bare executor_error.
            else -> CommandResult.Err(ErrorCode.EXECUTOR_ERROR,
                reason?.takeIf { SAFE_CODE.matches(it) }?.let(::explained) ?: "host_error_missing")
        }
    }

    /**
     * Build 68 (diagnosis of 06/12): every dual-apps copy failed as a bare "executor_error" and the Muse could only say
     * "erro de execução". A code that falls through to executor_error now leaves as "code: short explanation", the
     * explanation being fixed text from [EXPLANATIONS] (never the host's hint, which may carry an app's label or screen
     * text). A code without an explanation leaves as the bare code, as before.
     */
    internal fun explained(code: String): String = EXPLANATIONS[code]?.let { "$code: $it" } ?: code

    /**
     * Build 68 (coordinator, 06/12): codes that mean "something is missing right now", not "it went wrong": they leave as
     * unavailable (with their explanation) instead of executor_error.
     */
    internal val VERSION_REFUSALS = setOf("main_copy_reserved", "normal_version_chosen")

    /**
     * Build 80 (crítico B5): os únicos motivos de passo de batch que provam, pelo nome, que nada
     * executou — a tela/ref morreu antes do gesto. Gate e `executed=false` explícito são as outras
     * duas provas (ver [result]); qualquer outro passo falho mantém o reconcile.
     */
    internal val NOT_EXECUTED_STEP_REASONS = setOf(
        // stale/ref: o alvo morreu antes do gesto.
        "stale_snapshot", "stale_ref", "target_unresolved", "ref_expired", "ref_not_found",
        // gate: recusa antes de executar (needs_user só nasce de preflight/superfície/guard,
        // nunca do gesto; app_needs_user fica fora — esse app abriu de verdade).
        "needs_user", "payment_requires_takeover", "password_requires_takeover",
        "approval_unavailable", "confirmation_required", "approval_required", "own_app",
        "app_access_denied", "guard_warning", "guard_stopped",
        "remote_access_disabled", "write_disabled",
    )

    /** A version refusal, naming the copy's user when the host knows it (one copy): "...; use user 999". */
    internal fun versionDetail(code: String, useUser: Int?): String =
        explained(code) + if (code == "main_copy_reserved" && useUser != null && useUser in 0..USER_MAX) "; use user $useUser" else ""

    private const val USER_MAX = 100_000

    internal val CLOSE_REFUSALS = setOf("app_not_in_agent_windows", "app_not_closed", "close_failed")
    internal val MAIN_LAUNCH_REFUSALS = setOf(
        "app_open_on_virtual_display", "main_launch_failed", "main_launch_not_visible", "main_launch_unsupported")
    internal val MISSING_SOMETHING = setOf("copy_needs_helper", "copy_list_unreadable", "copy_unavailable", "app_closed_helper_lost")

    /** Fixed, ASCII, short: detail is cut at 200 characters by the dispatcher. */
    internal val EXPLANATIONS: Map<String, String> = mapOf(
        "app_not_found" to "the phone found no screen to open for this app in that copy (user); check phone.list_apps",
        "copy_not_found" to "that copy of the app is not in a user the agent may open; check phone.list_apps",
        "copy_not_opened" to "the copy was asked to open but did not reach your window; nothing was left on the owner's screen",
        "copy_chooser_shown" to "the phone asked which copy to open and nothing was picked; only the owner may choose",
        "app_stuck_on_main_screen" to "a background task of the app on the owner's screen could not be closed or moved, so it was not opened",
        "copy_list_unreadable" to "the list of the app's copies could not be read right now; try again",
        "copy_needs_helper" to "opening another copy of an app needs the Mika helper running",
        "copy_unavailable" to "that copy is listed no more (its user stopped); ask the owner",
        "copy_choice_required" to "the app has more than one copy; pass user from phone.list_apps",
        "app_closed_helper_lost" to "the Mika helper restarted and the app in your window closed with it; open the app again",
        "main_copy_reserved" to "the owner set this app to its copy for you; the owner's normal version is kept for the owner; open the copy (user from phone.list_apps)",
        "normal_version_chosen" to "the owner set this app to its normal version (user 0) for you; open it without user",
        // Build 78 (the copy on the owner's screen).
        "copy_user_not_allowed" to "that copy's user is not one the agent may open (private, paused or another person's); check phone.list_apps",
        "copy_on_main_unsupported" to "this build cannot open a copy on the owner's screen yet; open the copy in your window or ask the owner",
        "app_open_on_virtual_display" to "that app (or its copy) is already open in your window; it was not moved to the owner's screen",
        "main_launch_failed" to "the phone refused to open that app on the owner's screen; read phone.status before retrying",
        "main_launch_not_visible" to "that app was asked to open on the owner's screen but never became visible there",
        "main_launch_unsupported" to "the helper could not run the main-screen opening; update/restart the helper and retry",
        // Build 74 (phone.close_app and keys).
        "app_not_in_agent_windows" to "that app (and user) is not open in any of your windows, so nothing was closed; see phone.status device.agentWindows",
        "app_not_closed" to "its window was released but the app still has a task in one of your windows; read phone.status before saying it closed",
        "close_failed" to "closing the app failed before an answer; read phone.status device.agentWindows to see whether it is still open",
        "invalid_key" to "that key is unknown or not allowed here; use home, recents, back, enter, escape, tab or an allowed KEYCODE_* name (e.g. KEYCODE_HOME, KEYCODE_APP_SWITCH for Recents, KEYCODE_BACK)",
        "key_not_allowed" to "that key is not allowed on this display; use home, recents, back, enter, escape, tab or an allowed KEYCODE_* name",
        "key_injection_failed" to "the key was allowed but the phone refused to inject it; read phone.status and retry once",
        "action_failed" to "the action was sent but its effect could not be verified; read the screen/status before retrying",
        "volume_blocked_dnd" to "the phone refused the volume change (do-not-disturb/policy) and no helper could apply it; turn off do-not-disturb or start the helper",
        "volume_not_applied" to "the system held the volume (fixed volume, headphone safety limit or policy); the answer level is the real one",
        "audio_unavailable" to "the phone audio service refused; try again",
        "invalid_arguments" to "an argument was not accepted; check the command's parameters and their allowed values (keys: the allowed KEYCODE_* names)",
    )

    private const val SESSION_PENDING = "phone_session_pending"

    /** Host codes for an opening that was started but never arrived on Mika's virtual screen. */
    private val OPEN_NOT_REACHED = setOf("app_not_in_front", "launch_failed")

    /** `background_launch_blocked` when the host's own hint says Android blocked a start with no visible window; else the host code. */
    internal fun openNotReachedDetail(reason: String, cause: String?): String = when {
        cause?.contains(BackgroundSurvival.BACKGROUND_LAUNCH_TOKEN) == true -> BackgroundSurvival.BACKGROUND_LAUNCH_TOKEN
        cause != null && SAFE_CODE.matches(cause) -> "$reason: $cause" // Build 95: structured cause, not only 2 tokens
        else -> reason
    }

    internal val LAUNCH_HINT_TOKENS = listOf("display_refused", "start_error")

    /**
     * Build 96: sanitized excerpt of the host's `build95_trace=` (ShellService start trace,
     * carried in the raw hint/cause/message) appended to the launch-failure detail, so the
     * caller sees which stage stopped without logcat. Allowlist only: fixed key=value fields
     * (stage/code/route/result/exit/...), package/component names and numbers — never the
     * free-text parts of the trace (`out=`, `note=`, resolve notes), which may carry an app
     * label or screen text. Truncated; absent trace = empty suffix, detail unchanged.
     */
    internal fun traceSuffix(vararg rawHints: String?): String {
        val hint = rawHints.firstOrNull { it != null && "build95_trace=" in it } ?: return ""
        val trace = hint.substringAfter("build95_trace=").substringBefore("; note=")
        val fields = TRACE_FIELD.findAll(trace).map { it.value }.distinct().toList()
        if (fields.isEmpty()) return ""
        return "; build95_trace=" + fields.joinToString(" ").take(TRACE_MAX)
    }
    private const val TRACE_MAX = 360
    private val TRACE_FIELD = Regex(
        "(stage|code|route|result|exit|errored|form|why|ok|display|user|displayTrusted|directMethod|preRoute|inUse|match|owner|component|pkg|uid|pid)=" +
            "[A-Za-z0-9_./@:+\\[\\]-]{1,80}")

    private val PHONE_STATES = setOf(PhoneState.DEVICE_LOCKED, PhoneState.SCREEN_OFF, PhoneState.ACCESSIBILITY_OFF)

    /** Fixed local refusal codes only; anything else is withheld from the detail. Build 80: digits allowed (`http_500`). */
    private val SAFE_CODE = Regex("[a-z][a-z0-9_]{0,39}")
    /** `operation_failed:<Classe>` from ToolDispatcher: the exception type only, already allowlisted there. */
    private val OPERATION_FAILED = Regex("operation_failed:[A-Z][A-Za-z0-9]{0,63}")
    /** An exception class name as a cause: type only, fixed shape. */
    private val EXCEPTION_NAME = Regex("[A-Z][A-Za-z0-9]{2,63}(Exception|Error)")
    /** A short unsigned number (a flag-set index), the only numeric field the failure line carries. */
    private val SHORT_NUMBER = Regex("\\d{1,3}")

    /** The package of the window the open found in front (see `AndroidScreen.awaitOpened`); a package name, not screen content. */
    private val FRONT_PACKAGE = Regex("In the foreground now: ([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)")
}
