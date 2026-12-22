package com.wangzan101.mika.mcp

import android.app.KeyguardManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.PowerManager
import com.darlisonfarich.gadgetlink.DelegationLog
import com.darlisonfarich.gadgetlink.commands.CommandException
import com.darlisonfarich.gadgetlink.commands.ErrorCode
import com.darlisonfarich.gadgetlink.commands.NowPlaying
import com.darlisonfarich.gadgetlink.commands.StreamControl
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.PhoneServices
import com.wangzan101.mika.cap.phone.a11y.AndroidScreen
import com.wangzan101.mika.cap.phone.a11y.LazyPhoneScreen
import com.wangzan101.mika.cap.phone.a11y.MainSurface
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.a11y.VirtualScreenshot
import com.wangzan101.mika.cap.phone.a11y.launchableApps
import com.wangzan101.mika.cap.phone.display.AgentDisplay
import com.wangzan101.mika.cap.phone.display.AgentScreenSlot
import com.wangzan101.mika.cap.phone.display.AgentWindows
import com.wangzan101.mika.cap.phone.display.AgentSurface
import com.wangzan101.mika.cap.phone.display.LazyAgentDisplay
import com.wangzan101.mika.cap.phone.shell.InAppShell
import com.wangzan101.mika.cap.phone.shell.RoutedShell
import com.wangzan101.mika.cap.phone.shell.ShellService
import com.wangzan101.mika.cap.phone.shell.VirtualWindowProtection
import com.wangzan101.mika.core.action.ActionExecutor
import com.wangzan101.mika.cap.phone.setup.DeveloperSettings
import com.wangzan101.mika.cap.phone.shell.ExceptionLine
import com.wangzan101.mika.core.shell.DebuggingWarning
import com.wangzan101.mika.core.shell.DisplayHealth
import com.wangzan101.mika.core.shell.DisplayMode
import com.wangzan101.mika.core.shell.Hands
import com.wangzan101.mika.core.shell.HelperlessRouting
import com.wangzan101.mika.core.shell.OpenGate
import com.wangzan101.mika.core.shell.PhoneState
import com.wangzan101.mika.core.shell.SessionReadiness
import com.wangzan101.mika.core.shell.ShellOwner
import com.wangzan101.mika.core.shell.PhoneAudio
import com.wangzan101.mika.core.shell.PhoneMedia
import com.wangzan101.mika.core.shell.TouchOverlays
import com.wangzan101.mika.core.cap.phone.GesturePacing
import com.wangzan101.mika.core.uistate.PressKeys
import com.wangzan101.mika.core.action.ActionRecorder
import com.wangzan101.mika.core.action.ApprovalSettings
import com.wangzan101.mika.core.action.Origin
import com.wangzan101.mika.core.action.execution
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.gate.ChatApprovalChannel
import com.wangzan101.mika.core.gate.ChatApprovalSlot
import com.wangzan101.mika.core.gate.ChatApprovalTokens
import com.wangzan101.mika.core.guard.OperationGuards
import com.wangzan101.mika.core.mcp.DirectPhoneHost
import com.wangzan101.mika.core.mcp.McpPhoneTools
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.record.RunSink
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.core.run.Attendance
import com.wangzan101.mika.core.run.RunOrigin
import com.wangzan101.mika.core.run.RunProvenance
import com.wangzan101.mika.core.tool.ToolDispatcher
import com.wangzan101.mika.core.uistate.AppAccessScreenPort
import com.wangzan101.mika.core.uistate.bindPhoneTarget
import com.wangzan101.mika.core.uistate.ScreenDiagnosis
import com.wangzan101.mika.core.uistate.ScreenJson
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.gadget.GadgetLink
import com.wangzan101.mika.gadget.GadgetNowPlaying
import com.wangzan101.mika.gadget.GadgetPhoneAccess
import com.wangzan101.mika.settings.McpSettings
import com.wangzan101.mika.task.GerIntentAttempt
import com.wangzan101.mika.task.GerIntentOutcome
import android.content.Intent
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * One persistent virtual-screen session for one authenticated MCP owner. No model
 * is instantiated: an external brain supplies atomic actions, ActionExecutor checks
 * the same gates as local tasks, and the Android port verifies their effects.
 */
class AndroidDirectPhoneHost(private val context: Context, private val settings: McpSettings) : DirectPhoneHost {
    private val app get() = context.applicationContext as MikaApp
    private val lock = Mutex()
    private val launchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val launchBoundary = DirectPhoneLaunchBoundary(launchScope, LAUNCH_ANSWER_MS, ::onLaunchSettled)
    private val pendingClose = mutableSetOf<String>()
    @Volatile private var closeAfterLaunch = false
    private val journal = File(context.filesDir, "direct-phone-audit.jsonl")
    // GER PR-6: chat approval tokens (Keystore-held HMAC key + fsync'd consumed-id ledger).
    private val chatApprovalStore by lazy { ChatApprovalTokenStore(context.filesDir) }
    private val chatApprovalSlot = ChatApprovalSlot()
    // Append-only fsync’d batch progress; the audit remains the replay gate.
    private val checkpoints = DirectPhoneBatchCheckpoints(File(context.filesDir, "direct-phone-batches.log"))
    private val seen = HashSet<String>()
    private var loaded = false
    private val sessions = ConcurrentHashMap<String, Session>()
    private var step = 0
    private val ttlMs get() = app.resources.ger.budgets.sessionTtlMs

    private class Session(
        val owner: String,
        val shell: RoutedShell,
        val link: GadgetPhoneLease?,
        val sourcesCurrent: () -> Boolean,
        val androidScreen: () -> AndroidScreen?,
        val display: AgentScreenSlot,
        val screen: ScreenPort,
        val tools: ToolDispatcher,
        val executor: ActionExecutor,
        val captureVirtualPng: suspend () -> VirtualScreenshot,
        val releaseBinding: () -> Unit,
        @Volatile var lastUsed: Long,
        /** Releases the app screen parked by the fallback switch, if any (build 57, review M1). */
        val releaseParked: () -> Unit = {},
        /** The last hands state written to the link log (see noteHands). */
        @Volatile var lastHands: String? = null,
        /** The last debugging warning state written to the link log (see noteDebugging). */
        @Volatile var lastDebugging: String? = null,
        /** The last refusal written to the link log (cause, keyboard, hands) and when; see [noteScreenRefusal]. */
        @Volatile var lastRefusal: String? = null,
        @Volatile var lastRefusalAt: Long = 0L,
        /**
         * Build 58: the session works the phone's own screen through the accessibility service (the Muse's hands
         * without the helper); false for the agent's own virtual screen.
         */
        val main: Boolean = false,
        /** Review B, item 5: set when the agent's window died with its helper (the app on it closed). */
        val helperLoss: HelperLoss = HelperLoss(),
    ) {
        val readScope = UUID.randomUUID().toString()
        var passiveTarget: PassiveTarget? = null

        /**
         * Build 79 (velocidade): o veredito checado do passo e os tempos por trecho, só na sessão
         * do link (macro/comando direto lê e age na mesma tela em seguida). Sessão MCP mantém o
         * comportamento antigo: cada leitura paga sua checagem completa.
         */
        val verdictCache: CheckedVerdictCache? = if (link != null) CheckedVerdictCache() else null
        val stepTiming: StepTiming? = if (link != null) StepTiming() else null
        /**
         * Build 60: the hands on the phone's own screen, for a call that names it (screen=main, only on the owner's
         * order). Made on first such call, closed with this session.
         */
        @Volatile var twin: Session? = null

        /** Sessão live (Joyride) desta tela, criada no primeiro callLive; morre com a sessão. */
        @Volatile var live: LiveSession? = null
        @Volatile var stream: GadgetStreamController? = null

        fun close() {
            try { stream?.stop(); stream = null } catch (_: Exception) {}
            try { live?.close(); live = null } catch (_: Exception) {}
            try { twin?.let { runCatching { it.close() } }; twin = null } catch (_: Exception) {}
            try { display.all().forEach { runCatching { it.release() } } } finally {
                try { releaseParked() } finally {
                    try { shell.releaseOwn() } finally { releaseBinding() }
                }
            }
        }
    }

    private data class PassiveTarget(val id: String, val fingerprint: String, val generation: Long)

    // `opened` (build 64) is a one-time report of the read that caught it, not part of what the screen shows.
    private fun treeFingerprint(tree: JsonObject) =
        digest(JsonObject(tree.filterKeys { it != "snapshotId" && it != "tree" && it != "opened" }).toString())

    suspend fun close() {
        // A stopped listener cancels queued calls, but an already issued Binder
        // start cannot safely be interrupted or have its display torn down.
        app.resources.ger.intentions.cancelMatching { it !in gadgetOwners }
        lock.withLock {
            sessions.values.filter { it.link == null }.forEach { retire(it.owner) }
        }
    }

    private fun retire(owner: String) {
        if (launchBoundary.isInFlight()) {
            pendingClose.add(owner)
            closeAfterLaunch = true
        } else closeActive(owner)
    }

    private fun onLaunchSettled() {
        launchScope.launch {
            lock.withLock {
                if (!launchBoundary.isInFlight()) {
                    pendingClose.forEach(::closeActive)
                    pendingClose.clear()
                    closeAfterLaunch = false
                }
            }
        }
    }

    private fun directOwner(owner: String): String = "mcp:" + digest(owner)

    private fun closeActive(owner: String) {
        val session = sessions[owner] ?: return
        sessions.remove(session.owner)
        val key = directOwner(session.owner)
        try {
            session.close()
        } finally {
            // Release every package held by this screen before revoking its GER lease.
            gadgetSlots.remove(key)
            app.resources.releaseOwner(key)
            app.resources.ger.releaseDirect(key)
            app.resources.ger.releaseSlot(key)
        }
    }

    private val gadgetSlots = ConcurrentHashMap.newKeySet<String>()
    /** Queue keys of connected gadget registrations, held or not: stopping the MCP bridge never cancels them. */
    private val gadgetOwners = ConcurrentHashMap.newKeySet<String>()

    /**
     * Quem manda neste acesso, pela ORIGEM da chamada ("link sem burocracia", 2026-11-29): com lease do
     * Gadget Link, os interruptores são os do próprio link ([GadgetPhoneAccess], cartão Telefone); sem
     * lease (origem MCP), são os do "Conectar um computador" — bit a bit o comportamento de sempre.
     * Até esta correção TODOS os pontos abaixo liam o McpSettings, e o comando do link morria aqui
     * dentro mesmo depois de passar pelo portão.
     */
    private fun remoteEnabled(link: GadgetPhoneLease?): Boolean =
        if (link != null) true else settings.enabled.value // build 91: link sem gate local

    private fun writesEnabled(link: GadgetPhoneLease?): Boolean =
        if (link != null) true else settings.directWritesEnabled.value // build 91

    private fun allowed(link: GadgetPhoneLease) = link.connected && remoteEnabled(link) &&
        !FeatureFlags.get(context).quitRequested()

    /** The call names the phone's own screen (build 60: `screen=main`, only on the owner's order in the conversation). */
    private fun onMainScreen(args: JsonObject): Boolean = mainScreenRequested(args)

    // mainScreenRequested: top-level below (build 90).

    /** [base]'s hands on the phone's own screen, made on first use (see [Session.twin]). */
    private suspend fun mainTwin(base: Session, now: Long): Session =
        base.twin ?: create(base.owner, now, base.link, main = true).also {
            base.twin = it
            // The owner's screen in use is worth a line every time it starts: it should only happen on their order.
            runCatching { GadgetLink.log("link: hands $MAIN_HANDS display_mode=main (screen=main)") }
        }

    /** [pkg] is open on [s]'s principal window now (the helper's task list, else the accessibility windows). */
    private fun appOnPrincipal(s: Session, pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        val id = s.display.current?.displayId ?: return false
        if (runCatching { s.shell.displayOfPackage(pkg) }.getOrDefault(-1) == id) return true
        return runCatching {
            ScreenAccessibility.instance.value?.windowsOn(id)?.any { it.root?.packageName?.toString() == pkg }
        }.getOrNull() == true
    }

    /** Build 93: confirmation interval before settleOpen(false) destroys a late-arriving window. */
    private suspend fun appOnPrincipalConfirmed(s: Session, pkg: String?): Boolean {
        repeat(20) { if (appOnPrincipal(s, pkg)) return true; delay(100) }
        return appOnPrincipal(s, pkg)
    }

    /** [s] is the live gadget session, or the twin of it on the phone's own screen. */
    private fun isLiveGadget(s: Session): Boolean {
        val link = s.link ?: return true
        val live = gadgetSession(link) ?: return false
        return live === s || live.twin === s
    }

    private fun gadgetSession(link: GadgetPhoneLease): Session? =
        sessions[link.owner]?.takeIf {
            it.link === link && allowed(link) && it.sourcesCurrent() && !launchBoundary.isInFlight() &&
                !closeAfterLaunch && app.resources.ger.canUseSlot(directOwner(link.owner))
        }

    /**
     * Why [gadgetSession] has nothing to give right now, as a fixed code the caller can read. A cold start has no session
     * until the maintenance loop builds one ([SESSION_PENDING]); a session built against an older accessibility service or
     * helper is stale ("session_replaced"); the rest are the same refusals the actions already name.
     */
    private fun gadgetSessionBlocker(link: GadgetPhoneLease): String {
        val s = sessions[link.owner]?.takeIf { it.link === link } ?: return SESSION_PENDING
        return when {
            !allowed(link) -> "link_not_authorized"
            !s.sourcesCurrent() -> "session_replaced"
            launchBoundary.isInFlight() || closeAfterLaunch -> "launch_in_flight"
            else -> "task_running"
        }
    }

    internal suspend fun maintainGadget(link: GadgetPhoneLease): Boolean = lock.withLock {
        val old = sessions[link.owner]
        if (link.connected) gadgetOwners.add(directOwner(link.owner))
        // The helper is optional: the session needs the link, the enabled switch and the accessibility service only.
        if (!allowed(link) || ScreenAccessibility.instance.value == null) {
            if (old?.link === link) retire(link.owner)
            return@withLock false
        }
        if (launchBoundary.isInFlight() || closeAfterLaunch) return@withLock false
        // A local task takes precedence: hand back the gadget's slot, display and app reservations
        // instead of parking on them. The next maintenance pass after the task builds a fresh session
        // (which also requires a fresh passive read before ref-based writes).
        if (busy()) {
            if (old?.link === link) retire(link.owner)
            return@withLock false
        }
        val key = directOwner(link.owner)
        if (old != null && (old.link !== link || !old.sourcesCurrent())) closeActive(link.owner)
        if (!app.resources.ger.claimSlot(key).admitted) return@withLock false
        gadgetSlots.add(key)
        try {
            val now = System.currentTimeMillis()
            val session = sessions[link.owner] ?: create(link.owner, now, link).also { sessions[link.owner] = it }
            session.lastUsed = now
            replaceDeadDisplay(session)
            // Reconnect the hands: a helper that came back takes the existing screen over, with nobody doing anything.
            // The phone's own screen has no helper to reattach.
            noteHands(session, if (session.main) 0 else session.shell.reattach())
            gadgetSession(link) != null
        } finally {
            if (!sessions.containsKey(link.owner)) {
                gadgetSlots.remove(key)
                app.resources.ger.releaseSlot(key)
            }
        }
    }

    internal suspend fun releaseGadget(link: GadgetPhoneLease) = lock.withLock {
        if (sessions[link.owner]?.link === link || sessions[link.owner] == null) gadgetOwners.remove(directOwner(link.owner))
        if (sessions[link.owner]?.link === link) {
            app.resources.ger.intentions.cancelOwner(directOwner(link.owner))
            retire(link.owner)
        }
    }

    internal fun gadgetReadScope(link: GadgetPhoneLease): String? {
        val session = gadgetSession(link) ?: return null
        val access = app.appAccess.current()
        return "${session.readScope}:${access.revision}:${access.available}:${app.appAccess.sensitiveUi}"
    }

    /**
     * Build 70 (phone.now_playing): the replay scope without a virtual session — a media session does not
     * live in a window, so requiring one (gadgetReadScope) would refuse exactly when nothing is open.
     * Live lease + the link switches + AppAccess revision/availability + the sensitive-UI guard; any of
     * them moving revokes a queued or replayed answer, same as the screen reads.
     */
    internal fun nowPlayingScope(link: GadgetPhoneLease): String? {
        val lease = link.scope() ?: return null
        if (!remoteEnabled(link) || FeatureFlags.get(context).quitRequested()) return null
        val access = app.appAccess.current()
        return "$lease:${access.revision}:${access.available}:${app.appAccess.sensitiveUi}"
    }

    /**
     * Build 70: what is playing, through the helper's media-session route (the phone.status route), with
     * the accessibility fallback on the agent's window when there is a session to peek at. No AUDIO_TOOLS
     * routing and no request_id: this is a read, gated like the other reads, and it never opens a player.
     */
    internal suspend fun nowPlayingForGadget(link: GadgetPhoneLease): NowPlaying.Reading {
        if (!remoteEnabled(link) || FeatureFlags.get(context).quitRequested())
            throw CommandException(ErrorCode.LOCAL_GATE_DENIED, "remote_access_disabled")
        val access = app.appAccess.current()
        val guarded = app.appAccess.sensitiveUi
        val helper = PhoneServices.of(context).hub.shell.value
        val raw = withContext(Dispatchers.IO) {
            GadgetNowPlaying.fromBundle(helper?.let { runCatching { it.mediaSessions() }.getOrNull() })
        }
        val agentPackages = agentApps(link.owner).map { it.first }.toSet()
        val session = sessions[link.owner]?.takeIf { it.link === link && !it.main && it.sourcesCurrent() }
        val reading = try {
            // Build 71: helper up but its media-session read failed is its own named refusal —
            // helper_required would blame a missing helper that is standing right there.
            GadgetNowPlaying.resolve(
                raw, agentPackages, access,
                labelFor = { GadgetNowPlaying.label(context, it) },
                unavailableReason = if (helper != null && raw == null) "helper_media_sessions_failed" else "helper_required",
            ) {
                // One checked peek, extracted on the phone; no session, no fallback (and no invented none).
                session?.let { s -> reader(s).peekOnce { snapshot -> GadgetNowPlaying.fromSnapshot(snapshot, access) { GadgetNowPlaying.label(context, it) } } }
            }
        } catch (e: CommandException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Fixed code only: a source exception can carry the title in its message, and it must not
            // reach the wire or the link log through ExceptionLine.
            throw CommandException(ErrorCode.EXECUTOR_ERROR, "now_playing_failed")
        }
        if (!link.connected || app.appAccess.current() != access || app.appAccess.sensitiveUi != guarded)
            throw CommandException(ErrorCode.LOCAL_GATE_DENIED, "app_access_changed")
        return reading
    }

    /**
     * A passive read that finds the screen unstable is repeated here, after a short settle, before the caller ever
     * sees `stale_snapshot`. The waiting happens between attempts and outside the host mutex, which each attempt
     * takes on its own. What is left after the limit is either the same `stale_snapshot` (its detail counts the
     * retries) or, for a window that stays unreadable, a specific `window_unreadable` error with a diagnosis in
     * the log and the audit, never an empty tree with a success face.
     */
    internal suspend fun readForGadget(link: GadgetPhoneLease, screenshot: Boolean, full: Boolean, main: Boolean = false): JsonObject = try {
        DirectPhoneStaleRetry.run(
            finalize = { e, retries ->
                if (e.detail == DirectPhoneReads.WINDOW_UNREADABLE) CommandException(ErrorCode.EXECUTOR_ERROR, DirectPhoneReads.WINDOW_UNREADABLE)
                else CommandException(ErrorCode.STALE_SNAPSHOT, if (retries > 0) DirectPhoneStaleRetry.retriesDetail(retries) else e.detail)
            },
            settled = { retries, ok -> auditStaleRetry(if (screenshot) "phone_screenshot" else "phone_observe", retries, ok) },
        ) { readForGadgetOnce(link, screenshot, full, main) }
    } catch (e: CommandException) {
        if (e.detail == DirectPhoneReads.WINDOW_UNREADABLE) recordUnreadableWindow(link, if (screenshot) "phone_screenshot" else "phone_observe")
        // Build 64: the agent's window cannot be read because the app showed a screen only the owner handles (a login kept
        // in the agent's window): say that, not "stale" (six stale reads made the Muse claim its hands were down).
        if (!main && screenReadFailure(e) &&
            gadgetSession(link)?.androidScreen()?.recentNeedsUser(NEEDS_USER_REPORT_MS) != null
        ) throw CommandException(ErrorCode.LOCAL_GATE_DENIED, APP_NEEDS_USER)
        throw e
    }

    /** A read that failed on what the window shows (stale, unreadable, a screen for the user), not on a switch or a session. */
    private fun screenReadFailure(e: CommandException) = e.code == ErrorCode.STALE_SNAPSHOT ||
        (e.code == ErrorCode.EXECUTOR_ERROR && e.detail == DirectPhoneReads.WINDOW_UNREADABLE) ||
        (e.code == ErrorCode.LOCAL_GATE_DENIED && e.detail in setOf("needs_user", "password_requires_takeover"))

    /** Which exception ended an opening, by class name only (no message: it can carry screen text), so a cold-start failure is named afterwards. */
    private fun auditLaunchException(where: String, e: Exception) {
        runCatching { audit("launch_exception", where, "class=${e.javaClass.simpleName}") }
    }

    private fun auditStaleRetry(command: String, retries: Int, succeeded: Boolean) {
        runCatching { audit("stale_retry", command, "retries=$retries;result=${if (succeeded) "ok" else "stale"}") }
    }

    /** What the reader and the window manager saw when a window could not be read; no screen content, only shapes. */
    private suspend fun recordUnreadableWindow(link: GadgetPhoneLease, command: String) {
        val line = lock.withLock {
            val session = sessions[link.owner]?.takeIf { it.link === link } ?: return@withLock null
            val shell = session.shell
            val wm = withContext(Dispatchers.IO) {
                val id = session.display.current?.displayId
                if (id == null) null
                else runCatching { VirtualWindowProtection.fromCode(shell.virtualWindowProtection(id)).name }.getOrNull()
            }
            "wm=${wm ?: "n/a"} " + (session.androidScreen()?.windowDiagnostics() ?: "screen=none")
        } ?: return
        Log.w(TAG, "$command: window_unreadable $line")
        runCatching { audit("window_unreadable", command, line) }
    }

    private suspend fun readForGadgetOnce(link: GadgetPhoneLease, screenshot: Boolean, full: Boolean, main: Boolean): JsonObject = lock.withLock {
        if (!remoteEnabled(link)) throw CommandException(ErrorCode.LOCAL_GATE_DENIED, "remote_access_disabled")
        val base = gadgetSession(link) ?: throw CommandException(ErrorCode.UNAVAILABLE, gadgetSessionBlocker(link))
        // Build 60: the agent's window by default; the phone's own screen only when the call names it.
        val session = if (main) {
            try { mainTwin(base, System.currentTimeMillis()) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { throw CommandException(ErrorCode.UNAVAILABLE, "session_create_failed") }
        } else base
        // The phone's own screen is only readable lit and unlocked (a dark or locked phone shows the lock screen): say
        // which, so the Muse can wake or unlock it (phone.wake / phone.unlock) instead of reading the wrong screen.
        if (session.main && !ready(session)) throw CommandException(ErrorCode.LOCAL_GATE_DENIED, phoneStateCause() ?: "needs_user")
        // Review B, item 5: the agent's window died with its helper; say so once instead of reading an empty new window.
        if (!session.main && session.helperLoss.take()) {
            session.androidScreen()?.forgetTarget()
            runCatching { GadgetLink.log("link: app_closed_helper_lost tool=${if (screenshot) "screenshot" else "observe"}") }
            throw CommandException(ErrorCode.UNAVAILABLE, APP_CLOSED_HELPER_LOST)
        }
        val access = app.appAccess.current()
        val guarded = app.appAccess.sensitiveUi
        // Build 79: trechos de uma leitura avulsa antiga (sem ação depois dela) viram a linha dela
        // agora; os da leitura deste passo esperam a ação drenar tudo numa linha só.
        session.stepTiming?.let { timing ->
            if (!timing.isEmpty() && !timing.pendingWithin(STEP_TIMING_FRESH_MS))
                timing.drain(if (screenshot) "get_screenshot" else "get_tree")?.let { line ->
                    runCatching { GadgetLink.log("link: $line") }
                }
        }
        val reader = reader(session)
        val generation = ScreenAccessibility.windowGeneration(session.display.current?.displayId ?: -1)
        val result = if (screenshot) reader.screenshot() else reader.tree(full)
        if (gadgetSession(link) !== base) throw CommandException(ErrorCode.UNAVAILABLE, "session_replaced")
        if (app.appAccess.current() != access || app.appAccess.sensitiveUi != guarded)
            throw CommandException(ErrorCode.LOCAL_GATE_DENIED, "app_access_changed")
        if (!screenshot) {
            val id = (result["snapshotId"] as JsonPrimitive).content
            session.passiveTarget = PassiveTarget(id, treeFingerprint(result), generation)
        }
        result
    }

    private fun reader(session: Session) = DirectPhoneReads(
        screen = session.screen,
        generation = { ScreenAccessibility.windowGeneration(session.display.current?.displayId ?: -1) },
        displayId = { session.display.current?.displayId ?: -1 },
        windowProtection = {
            val displayId = session.display.current?.displayId
            if (displayId == null) VirtualWindowProtection.Empty else withContext(Dispatchers.IO) {
                VirtualWindowProtection.fromCode(session.shell.virtualWindowProtection(displayId))
            }
        },
        capture = session.captureVirtualPng,
        compress = ::compressPhoneScreenshot,
        onRefusal = { cause -> noteScreenRefusal(session, cause) },
        verdictCache = session.verdictCache,
        timing = session.stepTiming,
    )

    /**
     * Null means the screen did not match the observation this time, which waiting may fix; a snapshot that was
     * already replaced (another observation or a window change since) can never match again and says so with
     * [DirectPhoneStaleRetry.SUPERSEDED], so the retry does not spend its budget on it.
     */
    private suspend fun bindGadgetTarget(session: Session, args: JsonObject): JsonObject? {
        val ref = (args["ref"] as? JsonPrimitive)?.content ?: return args.takeUnless { "snapshotId" in it }
        val superseded = CommandException(ErrorCode.STALE_SNAPSHOT, DirectPhoneStaleRetry.SUPERSEDED)
        val target = session.passiveTarget ?: throw superseded
        if (args["snapshotId"] != JsonPrimitive(target.id) || target.generation != ScreenAccessibility.windowGeneration(session.display.current?.displayId ?: -1)) throw superseded
        val fresh = session.androidScreen()?.bindPassiveReference { snapshot ->
            !snapshot.protected && snapshot.captureError == null &&
                treeFingerprint(ScreenJson.passivePhoneTree(snapshot, false)) == target.fingerprint
        } ?: return null
        if (target.generation != ScreenAccessibility.windowGeneration(session.display.current?.displayId ?: -1)) throw superseded
        val (modelRef, modelId) = session.tools.bindPhoneTarget(fresh, ref) ?: return null
        return JsonObject(args + mapOf("ref" to JsonPrimitive(modelRef), "snapshotId" to JsonPrimitive(modelId)))
    }


    /**
     * Cancellation/status are out-of-band. All other phone_* calls go through
     * GER's per-owner FIFO, NOT through TaskCenter's persistent task queue.
     * The host mutex is held for an atomic attempt, never for parked waiting.
     */
    override suspend fun call(owner: String, name: String, args: JsonObject): JsonObject =
        call(owner, name, args, null)

    /** phone.stream_start: tap na superfície do agente da sessão do lease; watchdog no controller. */
    internal fun streamStartForGadget(link: GadgetPhoneLease, args: StreamControl.StartArgs): JsonObject {
        if (!allowed(link)) throw CommandException(ErrorCode.LOCAL_GATE_DENIED, "link_not_authorized")
        val s = gadgetSession(link) ?: throw CommandException(ErrorCode.UNAVAILABLE, gadgetSessionBlocker(link))
        if (s.live?.ended == true) s.live = null
        val live = s.live ?: LiveSession(s.screen, androidProvider = { s.androidScreen() }).also { s.live = it }
        val ctl = s.stream ?: GadgetStreamController(
            surface = { s.display.current }, live = { live }, leaseAlive = { allowed(link) },
        ).also { s.stream = it }
        return ctl.start(args)
    }

    /** phone.stream_stop (writes=false): parar nunca espera permissão de escrita. */
    internal fun streamStopForGadget(link: GadgetPhoneLease): JsonObject {
        val s = sessions[link.owner]?.takeIf { it.link === link }
        return s?.stream?.stop() ?: JsonObject(mapOf(
            "ok" to JsonPrimitive(true), "state" to JsonPrimitive("stopped"),
            "sent" to JsonPrimitive(0), "dropped" to JsonPrimitive(0)))
    }

    internal suspend fun callGadget(link: GadgetPhoneLease, name: String, args: JsonObject): JsonObject =
        call(link.owner, name, args, link)

    /**
     * Entrada live (Joyride), ao lado de [call]: mesmo auth (owner + lease do
     * gadget + remote/writes) e mesma fila serial do host (mutex — live não
     * entra na fila GER de intenções, que é por request_id e mataria a
     * latência do gesto; o mutex garante que live e call nunca agem juntos).
     * Journal: uma linha de auditoria por comando (digest do owner, tipo,
     * serial, desfecho) — nunca o conteúdo (text/label ficam fora).
     * Stop/hangup passam mesmo com writes desligado: parar nunca espera permissão.
     * [args] é o comando live, ou `{"command": {...}}`.
     */
    internal suspend fun callLive(owner: String, args: JsonObject, link: GadgetPhoneLease? = null): JsonObject {
        val command = (args["command"] as? JsonObject) ?: args
        val type = (command["type"] as? JsonPrimitive)?.contentOrNull
        val emergency = type == "stop" || type == "hangup"
        if (owner.isBlank()) return fail("unauthenticated")
        if (link != null && !allowed(link)) return fail("phone_unavailable", "link_not_authorized")
        if (emergency) {
            // Emergency never waits for the host lock (a sleep/drag may hold
            // it) and never creates a session just to stop it.
            if (link != null && !allowed(link)) return fail("phone_unavailable", "link_not_authorized")
            val s = sessions[owner]?.takeIf { link == null || it.link === link }
            val live = s?.live ?: return buildJsonObject {
                put("ok", true); put("type", type); put("executed", false); put("noop", true)
            }
            val result = live.handle(LiveSession.fromJson(command))
            runCatching { audit(digest("live|" + owner), "live",
                "type=" + (type ?: "?") + ";emergency=true;ok=" + (result["ok"] == JsonPrimitive(true))) }
            return result
        }
        if (!remoteEnabled(link)) return fail("remote_access_disabled")
        if (!writesEnabled(link)) return fail("write_disabled")
        return lock.withLock {
            if (link != null && !allowed(link)) return@withLock fail("phone_unavailable", "link_not_authorized")
            val now = System.currentTimeMillis()
            val s = sessions[owner]?.takeIf { link == null || it.link === link }
                ?: if (link != null) return@withLock fail("phone_unavailable", SESSION_PENDING)
                else try {
                    create(owner, now).also { sessions[owner] = it }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { return@withLock fail("phone_unavailable", "session_create_failed") }
            s.lastUsed = now
            // Hangup/fatal encerram a sessão live; o próximo comando (não-emergência)
            // nasce numa LiveSession nova, com parser/serial novos.
            if (s.live?.ended == true) s.live = null
            val live = s.live ?: LiveSession(s.screen, androidProvider = { s.androidScreen() }).also { s.live = it }
            val result = live.handle(LiveSession.fromJson(command))
            runCatching {
                audit(
                    digest("live|" + owner), "live",
                    "type=" + (type ?: "?") +
                        ";serial=" + ((command["serial"] as? JsonPrimitive)?.contentOrNull ?: "-") +
                        ";ok=" + (result["ok"] == JsonPrimitive(true)) +
                        ";error=" + ((result["error"] as? JsonPrimitive)?.contentOrNull ?: "-"),
                )
            }
            result
        }
    }

    /**
     * Build 64: the Muse's work on the owner's screen ends with the owner back where they were (see [MainScreenReturn]):
     * every opening there and every action there marks the work; `stay` on the opening, or a screen only the owner handles
     * handed over to them, keeps the app in front instead. The rest of the call never sees `stay`.
     */
    private suspend fun call(owner: String, name: String, rawArgs: JsonObject, link: GadgetPhoneLease?): JsonObject {
        val stay = rawArgs[STAY_ARG] == JsonPrimitive(true)
        val args = if (STAY_ARG in rawArgs) JsonObject(rawArgs - STAY_ARG) else rawArgs
        // Build 67: which screen the Muse asked an opening for, written down (05/12: the WhatsApp on the owner's screen could
        // only be told apart from the log by inference; target main and an app that left the agent's window look alike).
        if (link != null && name == "phone_launch_app") runCatching {
            val asked = (rawArgs["package"] as? JsonPrimitive)?.contentOrNull
            GadgetLink.log("link: open_app $asked target=${DirectPhoneMainLaunch.target(args)?.wire ?: "invalid"} stay=$stay" + ((args["user"] as? JsonPrimitive)?.intOrNull?.let { " user=$it" } ?: ""))
        }
        val mainLaunch = link != null && name == "phone_launch_app" &&
            DirectPhoneMainLaunch.target(args) == DirectPhoneMainLaunch.Target.Main
        val pkg = (args["package"] as? JsonPrimitive)?.contentOrNull
        val mainWork = link != null && (mainLaunch || (name !in READS && onMainScreen(args)))
        if (!mainWork) return callOnce(owner, name, args, link)
        // BEFORE the call: the app in front of the owner right now is where they come back to; after an opening it is the new app.
        // The return waits for the work itself (a batch on the owner's screen can outlast the 25 s): it counts from its end.
        runCatching { mainReturn.begin(if (mainLaunch) pkg else null) }
        if (mainLaunch) handedOver.remove(pkg)
        val result = try {
            callOnce(owner, name, args, link)
        } finally {
            runCatching { mainReturn.end() }
        }
        val keep = mainLaunch && result["ok"] == JsonPrimitive(true) && (stay || handedOver.remove(pkg))
        scheduleMainReturn(if (keep) pkg else null)
        return result
    }

    private val mainReturn = MainScreenReturn(MAIN_RETURN_IDLE_MS, SystemClock::uptimeMillis,
        front = {
            // Build 78 (critic, hole C): the front app WITH its copy (userOfTask), so the return reopens the
            // same version the owner was in — package alone brought back user 0.
            PhoneServices.of(context).hub.shell.value?.let { h ->
                runCatching {
                    val task = h.topTaskId(android.view.Display.DEFAULT_DISPLAY).takeIf { it >= 0 } ?: return@runCatching null
                    val pkg = h.packageOfTask(task) ?: return@runCatching null
                    MainScreenReturn.FrontApp(pkg, h.userOfTask(task).takeIf { it >= 0 })
                }.getOrNull()
            }
        },
        bringBack = { app -> bringBackOnMain(app) },
    )
    private val mainReturnScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var mainReturnJob: Job? = null
    /** Packages handed over to the owner's screen by [handOverToMain] since their opening began (build 64). */
    private val handedOver: MutableSet<String?> = java.util.Collections.synchronizedSet(HashSet())

    /** After a piece of work on the owner's screen: [stayIn] keeps that app in front; the timer (re)starts from now. */
    private fun scheduleMainReturn(stayIn: String?) {
        if (stayIn != null) runCatching { mainReturn.touch(stayIn, stay = true) }
        mainReturnJob?.cancel()
        mainReturnJob = mainReturnScope.launch {
            while (true) {
                val due = mainReturn.dueInMs() ?: return@launch
                if (due > 0) { delay(due); continue }
                val done = mainReturn.finish() ?: continue
                runCatching { GadgetLink.log("link: main screen work over: $done") }
                return@launch
            }
        }
    }

    /** The owner's previous app back in front, same copy (build 78, hole C): its own entry, or home for the launcher. */
    private fun bringBackOnMain(app: MainScreenReturn.FrontApp): Boolean {
        val pkg = app.pkg
        val shell = PhoneServices.of(context).hub.shell.value ?: return false
        val ownUser = android.os.Process.myUid() / 100_000
        val started = runCatching {
            if (app.user == null || app.user == ownUser) shell.startAppOnMain(pkg)
            else shell.startAppOnMainInUser(pkg, app.user)
        }.getOrDefault(-1)
        if (started == ShellService.START_OK) return true
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val homes = runCatching { context.packageManager.queryIntentActivities(home, 0).map { it.activityInfo.packageName } }.getOrDefault(emptyList())
        // Build 78: HOME on display 0 is the accessibility global action (InAppShell), never the helper, which
        // refuses scoped keys outside its own displays by design — this fallback was dead code.
        return pkg in homes && runCatching {
            InAppShell(context).injectKey(android.view.Display.DEFAULT_DISPLAY, android.view.KeyEvent.KEYCODE_HOME)
        }.getOrDefault(false)
    }

    private suspend fun callOnce(owner: String, name: String, rawArgs: JsonObject, link: GadgetPhoneLease?): JsonObject {
        // Build 60: `screen=main` sends this call to the phone's own screen; the rest of the call never sees the key.
        val onMain = link != null && (if (name == "phone_launch_app") (rawArgs[SCREEN_ARG] as? JsonPrimitive)?.contentOrNull == SCREEN_MAIN else onMainScreen(rawArgs))
        val args = JsonObject(rawArgs - SCREEN_ARG - (if (name == "phone_launch_app") emptySet() else setOf("target")))
        // A gadget call is authorized by its live registration, not by its session: a session retired
        // for a local task or a helper restart is re-created by maintainGadget, and until then queued
        // calls wait ("phone_session_pending"), while reconcile, status and cancel answer at once.
        fun authorized() = link == null || allowed(link)
        // A stopped app (or any local refusal) answers an opening on the main screen with the local gate's
        // verdict, not with the generic "unavailable" every other command gets.
        if (link != null) mainLaunchDenial(name, args)?.let { return gateDenied(it) }
        if (!authorized()) return fail("phone_unavailable", "link_not_authorized")
        if (owner.isBlank()) return fail("unauthenticated")
        val scheduler = app.resources
        val sessionOwner = directOwner(owner)
        if (name == "phone_reconcile") {
            if (!remoteEnabled(link)) return fail("remote_access_disabled")
            // Read-only and out of the intention queue: no display/session is
            // created, no action is submitted, no pending marker is written.
            return lock.withLock { if (authorized()) reconcile(owner, args) else fail("phone_unavailable", "link_not_authorized") }
        }
        if (name == "phone_approval_issue") {
            if (!remoteEnabled(link)) return fail("remote_access_disabled")
            if (!writesEnabled(link)) return fail("write_disabled")
            // Minting is out of the intention queue: no display/session is
            // created and nothing executes. The token only takes effect when
            // the approval gate consumes it for the exact bound action.
            return lock.withLock { issueApproval(owner, args) }
        }
        // Build 61 (the owner's order): Show taps and Pointer location, through the helper only (TouchOverlays). No session
        // and no screen: Developer options is never opened or touched, and nothing else of it is reachable.
        if (name == McpPhoneTools.TOUCH_OVERLAYS) {
            if (!remoteEnabled(link)) return fail("remote_access_disabled")
            if (!writesEnabled(link)) return fail("write_disabled")
            return touchOverlays(owner, args)
        }
        // Build 61, speed: volume and media are the phone's, not a screen's (see [PhoneAudio]): no session, no queue behind
        // screen actions, no unlocked screen. One call sets a level; a media key goes to the player that is playing.
        if (name in AUDIO_TOOLS) {
            if (!remoteEnabled(link)) return fail("remote_access_disabled")
            if (!writesEnabled(link)) return fail("write_disabled")
            return audio(owner, name, args, link)
        }
        // Build 74 (owner, 09/12): ONE app of the agent's windows closed; the session and the other windows stay.
        if (name == AgentAppClose.TOOL) {
            if (link == null) return fail("unknown_tool")
            if (!remoteEnabled(link)) return fail("remote_access_disabled")
            if (!writesEnabled(link)) return fail("write_disabled")
            return closeApp(owner, args, link)
        }
        // Build 89 (owner's order): Recents allowed on the agent's window too — APP_SWITCH goes via
        // the scoped-key route (injectKey on virtual display; helperless maps to GLOBAL_ACTION_RECENTS).
        // pressScopedKey verifies the task changed, answering action_failed if no Recents shows.
        if (name == "phone_cancel") {
            val cancelled = scheduler.ger.intentions.cancelOwner(sessionOwner)
            // Build 74: the apps the released windows held. Their screens go with the windows, their processes do not: a
            // player keeps playing (YT Music, 06/12). The answer names them; close_apps stops them too.
            var released: List<Pair<String, Int?>> = emptyList()
            val answer = lock.withLock {
                if (!authorized()) return@withLock fail("phone_unavailable", "link_not_authorized")
                val hadSession = sessions[owner]?.let { link == null || it.link === link } == true
                val deferredClose = hadSession && launchBoundary.isInFlight()
                if (hadSession && !deferredClose) released = agentApps(owner)
                if (hadSession) retire(owner)
                if (!hadSession && cancelled == 0) fail("session_not_found")
                else buildJsonObject {
                    put("ok", true); put("closed", hadSession && !deferredClose)
                    put("cancelledIntents", cancelled)
                    if (deferredClose) put("closePending", true)
                }
            }
            if (answer["ok"] != JsonPrimitive(true) || released.isEmpty()) return answer
            val after = withContext(Dispatchers.IO) { afterCancel(released, args[CLOSE_APPS_ARG] == JsonPrimitive(true)) }
            return JsonObject(answer + after)
        }
        // Build 60: status never waits for the host (a launch holds it for seconds): every field is a snapshot.
        if (name == "phone_status" || name == "phone_get_state") return run {
            // Build 64: the whole phone at once, so the Muse knows before it opens anything (see [AndroidDevicePortrait]).
            val device = withContext(Dispatchers.IO) {
                runCatching { devicePortrait.read(PhoneServices.of(context).hub.shell.value, agentApps(owner)) }.getOrNull()
            }
            buildJsonObject {
                device?.let { put("device", it) }
                put("ok", true); put("active", sessions.containsKey(owner))
                put("writeEnabled", remoteEnabled(link) && writesEnabled(link))
                put("busy", busy()); put("sessionTtlMs", ttlMs)
                put("pendingIntents", scheduler.ger.intentions.pendingCount(sessionOwner))
                put("launchInFlight", launchBoundary.isInFlight())
                put("launchClosePending", closeAfterLaunch)
            }
        }
        if (name !in READS && name != "phone_run" && name !in ACTIONS) return fail("unknown_tool")
        // Do not queue behind an Android launch whose Binder call can still
        // complete after its caller timed out. No new journal entry is written.
        if (launchBoundary.isInFlight() || closeAfterLaunch) return fail("launch_in_flight")
        // A rejected/missing ID must not occupy a queue slot. Read tools have no
        // request_id in the unchanged MCP schema and get a synthetic queue key.
        val request = if (name in READS) UUID.randomUUID().toString() else requestId(args)
            ?: run {
                // Build 69 (diagnosis of 06/12): a refused request_id is in the link's log, so it never hides behind another error.
                if (link != null && name == "phone_launch_app") runCatching { GadgetLink.log("link: open_app refused=request_id_required ${requestTag(args)}") }
                return fail("request_id_required")
            }
        val progress = BatchProgress()
        // A gadget caller gives up after seconds: waiting for a resource past that only turns a clear refusal into a
        // silent timeout, so the wait is cut short and the last blocker is reported as the reason.
        val waitMs = if (link != null) minOf(settings.directWaitTimeoutMs, GADGET_WAIT_MS) else settings.directWaitTimeoutMs
        // The maintenance loop builds the session in about a second when nothing blocks it; if it still is not there
        // after SESSION_BUILD_WAIT_MS it will not be soon, and the caller hears the named reason instead of waiting out
        // the rest of the wait (worst case: this bound plus one 500 ms queue poll, under the 2 s the battery expects).
        val startedAt = System.currentTimeMillis()
        val outcome = scheduler.ger.intentions.dispatch(
            sessionOwner, request, waitMs,
        ) attempt@{ isCancelled ->
            // Never park waiting for an already-running host action. This also
            // lets phone_cancel revoke queued calls without waiting on its mutex.
            if (!lock.tryLock()) return@attempt GerIntentAttempt.Blocked("host_busy")
            try {
                if (launchBoundary.isInFlight() || closeAfterLaunch)
                    return@attempt GerIntentAttempt.Done(fail("launch_in_flight"))
                if (!authorized()) return@attempt GerIntentAttempt.Done(fail("phone_unavailable", "link_not_authorized"))
                if (isCancelled()) return@attempt GerIntentAttempt.Done(fail("cancelled"))
                if (!remoteEnabled(link)) return@attempt GerIntentAttempt.Done(fail("remote_access_disabled"))
                if (name !in READS && !writesEnabled(link))
                    return@attempt GerIntentAttempt.Done(fail("write_disabled"))
                val now = System.currentTimeMillis()
                sessions.values.filter { it.link == null && now - it.lastUsed > ttlMs }.map { it.owner }.forEach(::closeActive)
                if (busy()) return@attempt GerIntentAttempt.Blocked("task_running")
                val admission = scheduler.ger.claimSlot(sessionOwner)
                if (!admission.admitted) return@attempt GerIntentAttempt.Blocked("slot_budget_exhausted")
                // Only maintainGadget creates a gadget session (with its lease and identity).
                if (link != null && sessions[owner]?.link !== link) {
                    if (!sessions.containsKey(owner)) scheduler.ger.releaseSlot(sessionOwner)
                    // Missing for a reason only the person can fix (switch off, no link, accessibility off): say so now.
                    // Otherwise the maintenance loop is about to build it, which is worth the short wait.
                    val cause = SessionReadiness.blocker(
                        remoteAccessEnabled = remoteEnabled(link), linkConnected = link.connected,
                        accessibilityUp = ScreenAccessibility.instance.value != null,
                    )
                    if (cause != null) return@attempt GerIntentAttempt.Done(fail("phone_unavailable", cause))
                    if (System.currentTimeMillis() - startedAt >= SESSION_BUILD_WAIT_MS)
                        return@attempt GerIntentAttempt.Done(fail("phone_unavailable", SESSION_PENDING))
                    return@attempt GerIntentAttempt.Blocked(SESSION_PENDING)
                }
                val s = try {
                    (sessions[owner] ?: create(owner, now).also { sessions[owner] = it })
                        .let { base -> if (onMain) mainTwin(base, now) else base }
                } catch (e: CancellationException) {
                    if (!sessions.containsKey(owner)) scheduler.ger.releaseSlot(sessionOwner)
                    throw e
                } catch (e: Exception) {
                    if (!sessions.containsKey(owner)) scheduler.ger.releaseSlot(sessionOwner)
                    // Build 68 (diagnosis of 06/12): the exception goes to the link's log instead of vanishing.
                    if (link != null) runCatching { GadgetLink.log("link: $name session_create_failed threw ${ExceptionLine.of(e)}") }
                    return@attempt GerIntentAttempt.Done(fail("phone_unavailable", "session_create_failed"))
                }
                if (!scheduler.ger.canUseSlot(sessionOwner))
                    return@attempt GerIntentAttempt.Blocked("task_running")
                if (isCancelled()) return@attempt GerIntentAttempt.Done(fail("cancelled"))
                s.lastUsed = now
                try {
                    // Virtual-display reads must work with the physical screen off.
                    // Only actions require an unlocked, interactive physical phone.
                    if (DirectPhoneScreenPolicy.requiresInteractivePhysicalScreen(name) && !ready(s))
                        return@attempt GerIntentAttempt.Done(fail("needs_user", phoneStateCause()))
                    refusal(s)?.let { return@attempt GerIntentAttempt.Done(refused(it)) }
                    // Review B, item 5: the agent's window died with its helper and the app on it closed. Said once, by
                    // name, instead of reading or tapping an empty new window; an opening or the app list goes ahead.
                    if (!s.main && s.helperLoss.take()) {
                        s.androidScreen()?.forgetTarget()
                        if (name != "phone_launch_app" && name != "phone_list_apps") {
                            runCatching { GadgetLink.log("link: app_closed_helper_lost tool=$name") }
                            return@attempt GerIntentAttempt.Done(fail(APP_CLOSED_HELPER_LOST, "helper_screen_lost"))
                        }
                    }
                    when (name) {
                        "phone_observe", "phone_list_apps" -> {
                            val before = refusal(s)
                            if (before != null) GerIntentAttempt.Done(refused(before))
                            else {
                                val read = s.tools.executeRead(Part.ToolCall(UUID.randomUUID().toString(), name, "{}")).content
                                // Build 68 (owner, 06/12): over the link, both versions of an app say which is which and
                                // which one the owner set the agent to use.
                                val observed = if (name == "phone_list_apps" && s.link != null)
                                    runCatching { LinkAppList.annotate(read, android.os.Process.myUid() / 100_000) { GadgetPhoneAccess.agentVersion(context, it) } }.getOrDefault(read)
                                else read
                                // Review B, item 8: copies the list showed are remembered, so a copy listed no more reads as unavailable.
                                if (name == "phone_list_apps" && s.link != null)
                                    s.androidScreen()?.copiedSoFar?.takeIf { it.isNotEmpty() }?.let { GadgetPhoneAccess.rememberCopyPackages(context, it.toList()) }
                                if (!scheduler.ger.canUseSlot(sessionOwner)) GerIntentAttempt.Blocked("task_running")
                                else refusal(s)?.let { GerIntentAttempt.Done(refused(it)) } ?: GerIntentAttempt.Done(observed)
                            }
                        }
                        "phone_screenshot" -> {
                            val result = screenshot(s)
                            if (!scheduler.ger.canUseSlot(sessionOwner)) GerIntentAttempt.Blocked("task_running")
                            else GerIntentAttempt.Done(result)
                        }
                        "phone_run" -> batch(s, args, progress, isCancelled)
                        else -> {
                            // Build 68: which copy of the app this opening uses, before anything checks "in use" on it.
                            val (routed, copyRefusal) = routeCopy(s, name, args)
                            if (copyRefusal != null || routed == null) return@attempt GerIntentAttempt.Done(copyRefusal ?: fail("copy_not_found"))
                            val reason = launchBlocker(s, name, routed)
                            if (reason != null) GerIntentAttempt.Blocked(reason)
                            else if (busy()) GerIntentAttempt.Blocked("task_running")
                            else action(s, name, routed, routed = true).also { noteStart(s, name, routed, it) }
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: CommandException) { throw e }
                catch (e: Exception) {
                    // Build 68 (diagnosis of 06/12): the exception that escaped the action, in the link's log.
                    if (link != null) runCatching { GadgetLink.log("link: $name action_exception threw ${ExceptionLine.of(e)}") }
                    GerIntentAttempt.Done(fail("phone_unavailable", "action_exception"))
                }
            } finally { lock.unlock() }
        }
        return when (outcome) {
            is GerIntentOutcome.Completed -> outcome.result
            is GerIntentOutcome.TimedOut -> buildJsonObject {
                put("ok", false); put("error", "wait_timeout"); put("cause", outcome.cause)
                put("executed", progress.index > 0)
                if (name == "phone_run") {
                    put("completed", progress.index)
                    put("results", buildJsonArray { progress.results.forEach { add(it) } })
                }
            }
            GerIntentOutcome.Cancelled -> buildJsonObject {
                put("ok", false); put("error", "cancelled"); put("executed", progress.index > 0)
                if (name == "phone_run") {
                    put("completed", progress.index)
                    put("results", buildJsonArray { progress.results.forEach { add(it) } })
                }
            }
            GerIntentOutcome.Duplicate -> fail("delivery_unknown")
            GerIntentOutcome.QueueFull -> fail("intent_queue_full")
        }
    }

    /**
     * GER PR-6: mint a signed, single-use chat approval token bound to the
     * owner + internal tool name + exact arguments (minus request_id and any
     * presented token). The issuance is audited digest-only; the token is
     * redeemed by the approval gate at execution time, never here.
     */
    /** GER PR-7: the scoped KEYCODE a volume/media tool executes as, or null when its argument is invalid. */
    private fun scopedKeyFor(external: String, args: JsonObject): String? = when (external) {
        "phone_volume" -> when ((args["direction"] as? JsonPrimitive)?.contentOrNull) {
            "up" -> "KEYCODE_VOLUME_UP"; "down" -> "KEYCODE_VOLUME_DOWN"
            "mute" -> "KEYCODE_VOLUME_MUTE"; else -> null
        }
        "phone_media" -> when ((args["action"] as? JsonPrimitive)?.contentOrNull) {
            "play_pause" -> "KEYCODE_MEDIA_PLAY_PAUSE"; "stop" -> "KEYCODE_MEDIA_STOP"
            "next" -> "KEYCODE_MEDIA_NEXT"; "previous" -> "KEYCODE_MEDIA_PREVIOUS"
            "play" -> "KEYCODE_MEDIA_PLAY"; "pause" -> "KEYCODE_MEDIA_PAUSE"; else -> null
        }
        else -> null
    }

    private fun issueApproval(owner: String, args: JsonObject): JsonObject {
        val external = (args["tool"] as? JsonPrimitive)?.contentOrNull
            ?: return fail("invalid_tool")
        val internal = ACTIONS[external] ?: return fail("invalid_tool")
        val raw = args["arguments"] as? JsonObject ?: return fail("invalid_arguments")
        // Volume/media bind the translated {key} object the executor will
        // actually judge, not the caller-facing direction/action arguments.
        val binding = if (external == "phone_volume" || external == "phone_media") {
            val keyName = scopedKeyFor(external, raw) ?: return fail("invalid_arguments")
            buildJsonObject { put("key", keyName) }
        } else JsonObject(raw.filterKeys { it != "request_id" && it != "approval_token" && it != SCREEN_ARG })
        val token = chatApprovalStore.tokens.issue(directOwner(owner), internal, binding, "direct")
        audit(digest("issue|" + owner + "|" + internal), "approval_issue", internal)
        return buildJsonObject {
            put("ok", true); put("token", token); put("tool", external)
            put("expiresInMs", ChatApprovalTokens.DEFAULT_TTL_MS)
        }
    }

    /**
     * Durable recovery lookup for the authenticated owner only. Every result
     * explicitly requires fresh observation; it NEVER authorizes automatic
     * replay or treats a missing journal entry as proof of no execution.
     */
    private fun reconcile(owner: String, args: JsonObject): JsonObject {
        val id = requestId(args) ?: return fail("request_id_required")
        val kind = (args["kind"] as? JsonPrimitive)?.contentOrNull ?: return fail("invalid_kind")
        if (kind == "action") {
            if ("commands" in args) return fail("invalid_commands")
            val status = DirectPhoneJournalInspection.lookup(journal, digest(owner + "|" + id))
            return buildJsonObject {
                put("ok", true); put("kind", "action")
                put("journalState", status.wire)
                put("executionUnknown", status != DirectPhoneJournalInspection.State.COMPLETED_OK)
                put("retryable", false); put("requiresFreshObservation", true)
            }
        }
        if (kind != "batch") return fail("invalid_kind")
        val commands = args["commands"] as? JsonArray ?: return fail("invalid_commands")
        if (commands.size !in 1..30) return fail("invalid_commands")
        val key = digest(owner + "|batch|" + id)
        return when (val saved = runCatching {
            checkpoints.inspect(key, digest(commands.toString()), commands.size)
        }.getOrDefault(DirectPhoneBatchCheckpoints.InspectResult.Corrupt)) {
            DirectPhoneBatchCheckpoints.InspectResult.Corrupt -> buildJsonObject {
                put("ok", false); put("error", "checkpoint_corrupt")
                put("executionUnknown", true); put("retryable", false)
                put("requiresFreshObservation", true)
            }
            DirectPhoneBatchCheckpoints.InspectResult.Conflict -> buildJsonObject {
                put("ok", false); put("error", "checkpoint_mismatch")
                put("executionUnknown", true); put("retryable", false)
                put("requiresFreshObservation", true)
            }
            DirectPhoneBatchCheckpoints.InspectResult.Missing -> buildJsonObject {
                put("ok", true); put("kind", "batch")
                put("checkpointState", "not_seen")
                put("executionUnknown", true); put("retryable", false)
                put("requiresFreshObservation", true)
            }
            is DirectPhoneBatchCheckpoints.InspectResult.Found -> {
                val completed = saved.snapshot.completed
                val stepState = if (completed == commands.size) null else {
                    val stepId = UUID.nameUUIDFromBytes((id + ":" + completed).toByteArray()).toString()
                    DirectPhoneJournalInspection.lookup(journal, digest(owner + "|" + stepId))
                }
                buildJsonObject {
                    put("ok", true); put("kind", "batch")
                    put("checkpointState", "found")
                    put("total", commands.size); put("completed", completed)
                    put("nextIndex", completed)
                    stepState?.let { put("nextJournalState", it.wire) }
                    put("executionUnknown", stepState != null)
                    put("retryable", false); put("requiresFreshObservation", true)
                }
            }
        }
    }

    /**
     * Pure pre-action check, not a launch or a reservation. ShellService's
     * displayOfPackage() ONLY searches our virtual displays, never display 0:
     * we must independently query the physical screen via the existing Binder
     * visibleOnMainScreen(), which matches startApp's actual ownership gate.
     */
    /**
     * Build 68 (pre-mortem of 05/12, item 1): the copy an opening in the agent's window uses, decided in code by
     * [DirectPhoneCopyRouting] (the owner's switch "o agente usa só a cópia"), never left to the Muse remembering `user`.
     * Returns the arguments to run with, or a refusal code. The link's openings are routed on both screens: the
     * agent's window by [DirectPhoneCopyRouting.route], the owner's screen by [DirectPhoneCopyRouting.routeMain]
     * (build 78: both versions work there, and no user means the agent's version, not always user 0).
     */
    private suspend fun routeCopy(s: Session, name: String, args: JsonObject): Pair<JsonObject?, JsonObject?> {
        if (name != "phone_launch_app" || s.link == null) return args to null
        val target = DirectPhoneMainLaunch.target(args) ?: return args to null
        // Build 78 (critic, hole B): the main-screen session routes a target-main opening too; unrouted, a
        // launch with no user there opened user 0 (the other Muse) in front of the owner.
        if (!DirectPhoneCopyRouting.routes(s.main, target == DirectPhoneMainLaunch.Target.Main)) return args to null
        val pkg = (args["package"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return args to null
        val user = (args["user"] as? JsonPrimitive)?.intOrNull
        val ownUser = android.os.Process.myUid() / 100_000
        // Build 68 (owner, 06/12): the owner chooses per app which version the agent uses.
        val version = GadgetPhoneAccess.agentVersion(context, pkg)
        if (target == DirectPhoneMainLaunch.Target.Virtual &&
            version == AgentAppVersion.Normal && (user == null || user == ownUser)) return JsonObject(args - "user") to null
        if (target == DirectPhoneMainLaunch.Target.Main &&
            version == AgentAppVersion.Normal && (user == null || user == ownUser)) return JsonObject(args - "user") to null
        // Without the helper the app cannot see other users: unknown, not "no copy". A reading that fails is unknown too
        // (review A, item 1): never an empty list.
        val helperUp = s.shell.helperUp()
        val copies = if (!helperUp) null
            else runCatching { readCopies(s) }.getOrNull()?.filter { it.packageName == pkg }?.map { it.userId }
        if (!copies.isNullOrEmpty()) GadgetPhoneAccess.rememberCopyPackages(context, listOf(pkg))
        val route = if (target == DirectPhoneMainLaunch.Target.Main)
            DirectPhoneCopyRouting.routeMain(version, pkg, user, ownUser, copies, GadgetPhoneAccess.knownCopyPackages(context), helperUp)
        else DirectPhoneCopyRouting.route(version, pkg, user, ownUser, copies, GadgetPhoneAccess.knownCopyPackages(context), helperUp)
        if (route is DirectPhoneCopyRouting.Route.Refuse) {
            val hint = DirectPhoneCopyRouting.hintUser(route.code, copies)
            runCatching {
                GadgetLink.log("link: open_app $pkg@u${user ?: ownUser} copy_refused=${route.code} version=${version.key} ${requestTag(args)} " +
                    "copies=${copies?.joinToString(",")?.ifEmpty { "none" } ?: "unknown"} helper=${if (helperUp) "up" else "down"}")
            }
            return null to buildJsonObject {
                put("ok", false); put("error", route.code); put("executed", false)
                if (hint != null) put("useUser", hint)
            }
        }
        val chosen = (route as DirectPhoneCopyRouting.Route.Open).user
        if (chosen != user) runCatching { GadgetLink.log("link: open_app $pkg routed_to=$pkg@u${chosen ?: ownUser} version=${version.key} ${requestTag(args)}") }
        return (if (chosen == null) JsonObject(args - "user") else JsonObject(args + ("user" to JsonPrimitive(chosen)))) to null
    }

    /**
     * The other copies the helper can open, or null when they cannot be read. The session's screen reads them (and keeps
     * which packages have one) once it is built; before the first opening it is not, so the helper is asked directly.
     */
    private suspend fun readCopies(s: Session): List<com.wangzan101.mika.core.uistate.AppCopy>? {
        s.androidScreen()?.let { return it.appCopiesOrNull() }
        return withContext(Dispatchers.IO) {
            runCatching {
                com.wangzan101.mika.cap.phone.a11y.AppCopyReader.read(s.shell, launchableApps(context.packageManager, context.packageName))
            }.getOrNull()
        }
    }

    /**
     * Build 68 (review A, item 5): what the helper did for this opening (background tasks closed or moved on the owner's
     * screen, which way a copy opened), in the link's log, where the owner can read it without a computer.
     */
    private fun noteStart(s: Session, name: String, args: JsonObject, outcome: GerIntentAttempt<JsonObject>? = null) {
        if (name != "phone_launch_app" || s.link == null) return // build95: main openings traced too
        val pkg = (args["package"] as? JsonPrimitive)?.contentOrNull ?: return
        val note = runCatching { s.shell.lastStartNote() }.getOrNull()?.takeIf { it.startsWith("$pkg ") }
        // Build 68 (diagnosis of 06/12): the note now carries every stage and exception of a copy's opening, so it is longer.
        if (note != null) runCatching { GadgetLink.log("link: open_app helper: ${note.take(NOTE_LOG_MAX)}") }
        // Build 68 (owner, 06/12): every opening in one line, with which version (package@user), on which screen, how that
        // screen was made, who answers on it and how it ended. Fixed words only: never screen content.
        runCatching {
            val user = (args["user"] as? JsonPrimitive)?.intOrNull ?: (android.os.Process.myUid() / 100_000)
            val display = s.display.current?.displayId
            val result = (outcome as? GerIntentAttempt.Done<*>)?.result as? JsonObject
            val ok = result?.get("ok") == JsonPrimitive(true)
            val error = (result?.get("error") as? JsonPrimitive)?.contentOrNull?.takeIf { Regex("[a-z_]{1,40}").matches(it) }
            GadgetLink.log("link: open_app done $pkg@u$user display=${display ?: "none"} " +
                "mode=${display?.let { s.shell.displayMode(it) } ?: "unknown"} " +
                "shell=${display?.let { if (s.shell.ownerOf(it) == ShellOwner.Helper) "helper" else "in_app" } ?: "unknown"} " +
                "ok=${if (result == null) "unknown" else ok}" + (error?.let { " error=$it" } ?: "") + " ${requestTag(args)}")
        }
    }

    private fun launchBlocker(s: Session, name: String, args: JsonObject): String? {
        if (name != "phone_launch_app") return null
        // On the phone's own screen an app already in front is the normal case, not "in use by the user".
        if (s.main) return null
        // An app held in one of the agent's own windows is not busy elsewhere: the opening brings its window forward.
        // Build 68: the windows know packages, not copies; an opening of another copy (user) is always checked below.
        val heldHere = (args["package"] as? JsonPrimitive)?.contentOrNull?.takeIf { "user" !in args }
            ?.let { pkg -> (s.display as? AgentWindows<*>)?.apps?.contains(pkg) }
        if (heldHere == true) return null
        // The user using the app on the main screen is no obstacle to opening it there.
        if (DirectPhoneMainLaunch.target(args) == DirectPhoneMainLaunch.Target.Main) return null
        val pkg = (args["package"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        // Build 89: owner using the app on main (or just handed it) never blocks the agent window.
        val shell = s.shell
        val userId = (args["user"] as? JsonPrimitive)?.intOrNull ?: (android.os.Process.myUid() / 100_000)
        val scheduler = app.resources
        val owner = directOwner(s.owner)
        val reserved = !scheduler.appFree(pkg, owner, scheduler.ger::isActiveOwner, { true })
        if (reserved) return "app_busy"
        val display = runCatching {
            if ("user" in args) shell.displayOfPackageInUser(pkg, userId) else shell.displayOfPackage(pkg)
        }.getOrNull() ?: return "app_presence_unknown"
        return DirectPhoneLaunchPreflight.blockedCause(
            reservedByOther = false,
            agentDisplay = display,
            ourDisplay = s.display.current?.displayId,
        )
    }

    private fun busy(): Boolean =
        app.resources.ger.hasRunningTasks() || app.taskState.busy.value || app.taskState.runs.value.isNotEmpty()

    /** A remote tool must not wake, unlock or take back a screen without user action. */
    private fun ready(s: Session): Boolean {
        // Build 92 (ordem do Darlison): acao na virtual nao exige tela fisica acesa/desbloqueada;
        // so a principal exige. Virtual precisa de acessibilidade + slot.
        if (!s.main) return ScreenAccessibility.instance.value != null &&
            app.resources.ger.canUseSlot(directOwner(s.owner))
        val lock = context.getSystemService(KeyguardManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        return lock?.isDeviceLocked != true && lock?.isKeyguardLocked != true &&
            power?.isInteractive != false &&
            ScreenAccessibility.instance.value != null &&
            app.resources.ger.canUseSlot(directOwner(s.owner))
    }

    /** The one word naming why the physical phone is not ready for an action, or null (see [PhoneState]). */
    private fun phoneStateCause(): String? {
        val lock = context.getSystemService(KeyguardManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        return PhoneState.cause(
            accessibilityUp = ScreenAccessibility.instance.value != null,
            deviceLocked = lock?.isDeviceLocked == true || lock?.isKeyguardLocked == true,
            screenInteractive = power?.isInteractive != false,
        )
    }

    private fun readyForGate(): Boolean {
        val lock = context.getSystemService(KeyguardManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        return lock?.isDeviceLocked != true && lock?.isKeyguardLocked != true &&
            power?.isInteractive != false &&
            ScreenAccessibility.instance.value != null
    }

    /** The phone screen's full size in pixels (status and navigation bars included), as the accessibility service sees it. */
    @Suppress("DEPRECATION")
    private fun realScreenSize(fallbackWidth: Int, fallbackHeight: Int): Pair<Int, Int> = runCatching {
        val point = android.graphics.Point()
        context.getSystemService(DisplayManager::class.java).getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealSize(point)
        point.takeIf { it.x > 0 && it.y > 0 }?.let { it.x to it.y }
    }.getOrNull() ?: (fallbackWidth to fallbackHeight)

    private suspend fun create(owner: String, now: Long, link: GadgetPhoneLease? = null, main: Boolean = false): Session {
        val services = PhoneServices.of(context)
        // Build 60: the agent works on its own virtual screens, invisible to the owner; the phone's own screen ([main],
        // the build-59 mode: accessibility only, no helper) is used only for a call that names it (screen=main).
        // Android reserves opening another app on a screen of ours for the shell, so on the agent's screens the helper
        // opens the apps (InAppShell.launch); the accessibility service reads, taps and types.
        // Holding the shared connection keeps asking the watchdog for the optional helper; nothing waits on it.
        // The phone's-own-screen hands never ask for it.
        if (!main) services.sharedShell.acquire()
        val surfaceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // The helper is only an accelerator (trusted display, real key injection): the session never waits for it.
            val inApp = InAppShell(context)
            // Build 68: the agent's window is the helper's trusted screen whenever the helper is up (the owner's choice);
            // the app's own screen only without a helper, with build 67's way back (WindowEscape) as its net.
            val shell = RoutedShell({ services.hub.shell.value }, inApp, preferTrusted = ALWAYS_TRUSTED_SCREEN)
            // The helper's screen is wanted now: a refusal or an escape on an app screen only needs the screen rebuilt.
            fun trustedWanted(cause: String) =
                shell.fallBackToHelperScreen(cause) || (shell.helperUp() && shell.wishMode() == DisplayMode.HelperOwned.word)
            val a11y = withTimeoutOrNull(12_000L) { ScreenAccessibility.instance.filterNotNull().first() }
                ?: throw IllegalStateException("accessibility unavailable")
            val metrics = context.resources.displayMetrics
            val scheduler = app.resources
            val sessionOwner = directOwner(owner)
            fun claimKey(pkg: String, user: Int?) = if (user == null) pkg else "$pkg@$user"
            // A display that died under the session (its helper is gone, the system dropped it, the shell no longer
            // holds it) is dropped and rebuilt on the next opening, instead of leaving the session stuck on it.
            // One exception (build 57, review M1): when the drop is the fallback switch — the app's screen replaced by
            // the helper's own — the app's screen is PARKED, not released: releasing it would close every app open on
            // it. It comes back as the session's screen when the helper's screen is lost and the wish returns to
            // app_owned; until then its apps read as in use by another screen, which they are.
            var parkedDisplay: AgentSurface? = null
            val helperLoss = HelperLoss()
            // One of the agent's windows: a virtual screen made on first use and rebuilt when it dies.
            fun window(): LazyAgentDisplay {
                // Build 68 (review B, item 1): with the trusted screen always wanted, an app screen made while the helper was
                // away is not parked when the helper comes back (its apps then read as busy on "another screen" for good):
                // the helper's screen is made at once, the app screen's apps are moved onto it, and the app screen goes.
                var moveFrom: AgentSurface? = null
                lateinit var slot: LazyAgentDisplay
                slot = LazyAgentDisplay(
                    metrics.widthPixels, metrics.heightPixels,
                    unhealthy = { shell.displayHealth(it.displayId) },
                    dispose = { dropped ->
                        val mode = shell.displayMode(dropped.displayId)
                        // Review B, item 5: the helper's screen died with its helper, and the apps on it closed with it.
                        if (mode == DisplayMode.HelperOwned.word && !shell.helperUp()) helperLoss.mark()
                        val toHelper = mode == DisplayMode.AppOwned.word && shell.wishMode() == DisplayMode.HelperOwned.word
                        val hasApps = toHelper && runCatching { shell.topTaskId(dropped.displayId) }.getOrDefault(-1) >= 0
                        val park = !ALWAYS_TRUSTED_SCREEN && parkedDisplay == null && toHelper
                        if (ALWAYS_TRUSTED_SCREEN && hasApps && moveFrom == null) {
                            moveFrom = dropped
                            runCatching { GadgetLink.log("link: app screen kept to move its apps display_mode=helper_owned") }
                            surfaceScope.launch { runCatching { slot.get() } }
                        } else if (park) {
                            parkedDisplay = dropped
                            runCatching { GadgetLink.log("link: app screen parked display_mode=helper_owned") }
                        } else {
                            runCatching { dropped.release() }
                        }
                    },
                ) {
                    val parked = parkedDisplay?.takeIf { shell.wishMode() == DisplayMode.AppOwned.word }
                    if (parked != null) {
                        parkedDisplay = null
                        runCatching { GadgetLink.log("link: app screen restored display_mode=app_owned") }
                        parked
                    } else {
                        val made = AgentDisplay(shell, metrics.widthPixels, metrics.heightPixels, metrics.densityDpi,
                            context.getSystemService(DisplayManager::class.java),
                            // A window behind loses its surface on a screen the app made (build 60): nothing composed.
                            surfaceSwitch = { id, surface -> inApp.setDisplaySurface(id, surface) })
                        moveFrom?.let { old ->
                            moveFrom = null
                            val moved = moveApps(shell, old.displayId, made.displayId)
                            runCatching { GadgetLink.log("link: app screen moved $moved apps to display_mode=${shell.displayMode(made.displayId) ?: "unknown"}") }
                            runCatching { old.release() }
                        }
                        made
                    }
                }
                return slot
            }
            val display: AgentScreenSlot = if (main) {
                val (w, h) = realScreenSize(metrics.widthPixels, metrics.heightPixels)
                LazyAgentDisplay(w, h) {
                    MainSurface({ a11y.takeMainScreenshot() }, { realScreenSize(metrics.widthPixels, metrics.heightPixels) }, surfaceScope)
                }.also { it.get() }
            } else if (link != null) {
                // Build 60: the Muse's own windows, a copy of the phone inside the agent; the principal one in front.
                AgentWindows(AGENT_WINDOWS, metrics.widthPixels, metrics.heightPixels, ::window,
                    release = { runCatching { it.release() } }, log = { runCatching { GadgetLink.log(it) } },
                    activate = { screen, on -> (screen as? AgentDisplay)?.setActive(on) },
                    rebuiltInPlace = { ALWAYS_TRUSTED_SCREEN && it == DisplayHealth.MODE_CHANGED })
            } else window() // MCP bridge sessions keep their single screen
            var physical: AndroidScreen? = null
            val lazy = LazyPhoneScreen(metrics.widthPixels, metrics.heightPixels,
                listApps = { withContext(Dispatchers.IO) { launchableApps(context.packageManager, context.packageName) } },
                // Build 69 (field, 06/12 08:42): before the session's first opening builds the screen, the copies are asked
                // of the helper directly. Without this the list was empty then, so the first opening of a copy in a session
                // failed as copy_not_found before any screen was made (display=none), and the first phone.list_apps showed
                // no copy; a later opening, once the screen existed, worked.
                appCopies = {
                    if (main) emptyList() else withContext(Dispatchers.IO) {
                        runCatching {
                            com.wangzan101.mika.cap.phone.a11y.AppCopyReader.read(shell, launchableApps(context.packageManager, context.packageName))
                        }.getOrNull().orEmpty()
                    }
                },
            ) {
                AndroidScreen(a11y, if (main) inApp else shell, display,
                    checkOtherTasks = true,
                    reserve = { pkg ->
                        !busy() && scheduler.ger.canUseSlot(sessionOwner) &&
                            scheduler.reserveApp(pkg, sessionOwner, scheduler.ger::isActiveOwner, { true })
                    },
                    reserveCopy = { pkg, user ->
                        !busy() && scheduler.ger.canUseSlot(sessionOwner) &&
                            scheduler.reserveApp(claimKey(pkg, user), sessionOwner, scheduler.ger::isActiveOwner, { true })
                    },
                    appFree = { pkg, user ->
                        !busy() && scheduler.ger.canUseSlot(sessionOwner) &&
                            scheduler.appFree(claimKey(pkg, user), sessionOwner, scheduler.ger::isActiveOwner, { true })
                    },
                    appAccess = app.appAccess,
                    // Refused on the app's own screen: the helper's trusted screen is the fallback (display_mode in the log).
                    launchRefused = { !main && trustedWanted("launch_refused") },
                    // Build 67: the app left the app's screen for the owner's by itself (its own next screen is refused on an
                    // untrusted display, see WindowEscape): the same fallback, named apart in the log.
                    appLeftScreen = { !main && trustedWanted(APP_LEFT_SCREEN_CAUSE) },
                    escapeNote = { line -> if (link != null) runCatching { GadgetLink.log("link: $line") } },
                    // Build 78 (velocidade): comando direto do dono (phone.*/macro) sem ritmo humano
                    // deliberado e com saída cedo da espera pós-toque; tarefa autônoma (TaskRun)
                    // mantém ritmo humano + espera quieta. Portões (gate/confirmação/tela
                    // protegida) ficam onde estavam: isto só tira espera, não prova.
                    pacing = GesturePacing.Instant,
                    fastDirect = true,
                    stepTiming = { line -> if (link != null) runCatching { GadgetLink.log("link: $line") } },
                    // Keys and the clipboard are the helper's route; without it text goes in by ACTION_SET_TEXT only.
                    entryByKeys = {
                        !main && (display.current?.displayId?.let { id -> shell.hands(id) == Hands.Complete } ?: shell.helperUp())
                    },
                ).also {
                    physical = it
                    // Build 64: in the Muse's session a login the app throws on the owner's screen is kept in the agent's
                    // window and reported, never left in front of the owner (see AndroidScreen.parkPopup).
                    if (link != null && !main) it.parkNeedsUser = true
                }
            }
            val safe = AppAccessScreenPort(lazy, app.appAccess,
                packages = { physical?.accessPackages().orEmpty() },
                protectedUi = { app.appAccess.sensitiveUi },
                ownPackage = context.packageName,
                windowToken = { ScreenAccessibility.windowGeneration() },
            )
            // Build 61, speed: the Gadget Link answers an action with `ok` only (screen content comes from the two checked
            // reads), so its session builds neither the inline screen (a settle and a full read after every action), nor
            // the frame, nor the judged effect (a look before and after, and a second look when nothing seemed to change).
            // The MCP bridge keeps them: its client reads the inline screen.
            val lean = link != null
            val tools = toolDispatcher(safe, stableRefs = true, inlineScreen = !lean, adaptiveVision = lean, reportEffects = !lean)
            val sink = object : RunSink {
                override fun event(e: RunEvent) {
                    // Only class name, not possibly sensitive event text/arguments.
                    runCatching { audit("event", e.javaClass.simpleName, "") }
                }
            }
            val executor = ActionExecutor(
                tools, OperationGuards(400), confirmations = null,
                gate = { check((link == null || allowed(link)) && writesEnabled(link) && remoteEnabled(link) && !busy() &&
                    scheduler.ger.canUseSlot(sessionOwner) && readyForGate()) },
                recorder = ActionRecorder(sink), approvals = ApprovalSettings.STRICT,
                // Bridge origin is STRICT in ApprovalPolicy; generic Mcp runs only use ASK.
                // Origin.McpTool never consumes a remote approval/grant.
                provenance = RunProvenance(RunOrigin.Bridge, Attendance.Unattended),
                // GER PR-6: gated steps may be satisfied by a presented chat
                // approval token (single-use, exact-action bound); payments
                // remain denied even with a token.
                chatApproval = ChatApprovalChannel(
                    chatApprovalStore.tokens, sessionOwner, "direct", chatApprovalSlot),
                selfPackage = context.packageName,
            )
            val captureVirtualPng: suspend () -> VirtualScreenshot = {
                safe.checkAppAccess()
                val result = physical?.captureVirtualPng() ?: VirtualScreenshot.Failed
                safe.checkAppAccess()
                result
            }
            // Build 78: the main-screen twin is born built or fails by name, never silently empty (see
            // LazyPhoneScreen.ensureBuilt). Its acquire only constructs the AndroidScreen over display 0 with
            // the in-app shell: no helper is woken and no virtual window is made.
            if (main && !lazy.ensureBuilt()) throw IllegalStateException("main screen unavailable")
            val releaseBinding: () -> Unit = if (main) { { surfaceScope.cancel() } } else services.sharedShell::release
            return Session(owner, shell, link, { ScreenAccessibility.instance.value === a11y }, { physical }, display, safe, tools, executor, captureVirtualPng, releaseBinding, now,
                releaseParked = { runCatching { parkedDisplay?.release() }; parkedDisplay = null }, main = main, helperLoss = helperLoss)
        } catch (e: Exception) {
            surfaceScope.cancel()
            if (!main) services.sharedShell.release()
            throw e
        }
    }

    /** Review B, item 5: the agent's window died with its helper; the next action that needs the app says so once. */
    private class HelperLoss {
        @Volatile private var lost = false
        fun mark() { lost = true }
        /** True once after [mark]. */
        fun take(): Boolean = lost.also { lost = false }
    }

    /** Moves the tasks of display [from] to [to], top first; how many moved. Bounded: a task that will not move ends it. */
    private fun moveApps(shell: RoutedShell, from: Int, to: Int): Int {
        var moved = 0
        var last = -1
        repeat(MOVE_APPS_MAX) {
            val task = runCatching { shell.topTaskId(from) }.getOrDefault(-1)
            if (task < 0 || task == last) return moved
            last = task
            if (!runCatching { shell.moveTask(task, to) }.getOrDefault(false)) return moved
            moved++
        }
        return moved
    }

    /**
     * Drops the session's virtual display when it is dead (see [LazyAgentDisplay.check]) and says so in the link log.
     * A screen nobody owns reads as an "unknown" window verdict, which used to turn every command into `needs_user`
     * until the session was torn down by hand; now the next opening builds a new one.
     */
    private fun replaceDeadDisplay(s: Session) {
        val cause = s.display.check() ?: return
        runCatching { GadgetLink.log("link: virtual screen replaced cause=$cause") }
    }

    /**
     * The hands as the link log names them: `principal` on the phone's own screen (build 58), otherwise the hands on
     * the agent's screen ([handsOf]).
     */
    private fun handsWord(s: Session): String = when {
        s.main -> MAIN_HANDS
        // Build 67: the agent's screen is made on first use; before that it is not "ausentes" (nothing is missing), only
        // not made yet. The log said `hands ausentes` at every session start on 05/12 while the calculator worked.
        s.display.current == null -> PENDING_HANDS
        else -> handsOf(s).word
    }

    /** The hands the session has on its screen: `completas`, `parciais`, or `ausentes` when there is no screen standing. */
    private fun handsOf(s: Session): Hands {
        val id = s.display.current?.displayId ?: return Hands.Absent
        return s.shell.hands(id)
    }

    /**
     * Writes the hands state to the link log when it changes (and when the helper took the screen over just now), with
     * the screen's `display_mode` (`app_owned` / `helper_owned`) so a try on a device reads without ambiguity, and the
     * debugging warning when USB debugging is off (the helper could not rise again; only the person can switch it on).
     */
    private fun noteHands(s: Session, reattached: Int) {
        noteDebugging(s)
        val hands = handsWord(s)
        val mode = if (s.main) "main" else s.display.current?.displayId?.let { s.shell.displayMode(it) }
        val now = if (mode == null) hands else "$hands display_mode=$mode"
        if (now == s.lastHands && reattached == 0) return
        s.lastHands = now
        runCatching { GadgetLink.log("link: hands $now" + if (reattached > 0) " reattached=$reattached" else "") }
    }

    /** Logs the debugging warning state once per change; read from the settings, before the helper needs to rise. */
    private fun noteDebugging(s: Session) {
        val state = DebuggingWarning.state(
            usbDebugging = runCatching { DeveloperSettings.usbDebugging(context.contentResolver) }.getOrNull(),
            developerOptions = runCatching { DeveloperSettings.developerOptions(context.contentResolver) }.getOrNull(),
        )
        if (state == s.lastDebugging) return
        s.lastDebugging = state
        runCatching { GadgetLink.log("link: debugging ${DebuggingWarning.line(state)}") }
    }

    /**
     * An opening on the agent screen needs the helper (the screen is not a trusted display, and Android only starts another
     * app's activity on such a screen with the helper's permissions). Without it the answer is immediate and by name:
     * `phone_unavailable` with cause `helper_absent` (or `display_not_adopted` while a returning helper is being
     * re-attached), `stage=helper`, `hands`, and `need=trusted_display`; tap, read and capture on apps already open keep
     * working. Nothing has been journaled yet, so the request id stays usable. Null when the opening can go ahead.
     */
    private fun openRefusal(s: Session): JsonObject? {
        // The phone's own screen opens apps through the accessibility service: no helper is needed for it.
        if (s.main) return null
        val id = s.display.current?.displayId
        if (id == null && !s.shell.helperUp()) return refusalOf(Hands.Absent, OpenGate.HELPER_ABSENT)
        if (id == null) return null
        val refusal = s.shell.openRefusal(id) ?: return null
        return refusalOf(s.shell.hands(id), refusal, s.shell.displayMode(id))
    }

    private fun refusalOf(hands: Hands, refusal: String, mode: String? = null): JsonObject = buildJsonObject {
        put("ok", false); put("error", "phone_unavailable"); put("executed", false)
        for ((key, value) in OpenGate.fields(hands, refusal, mode)) put(key, value)
    }

    /** Why the session's screen refuses a read or an action right now (see [DirectPhoneReads.refusal]), or null. */
    private suspend fun refusal(s: Session): String? {
        replaceDeadDisplay(s)
        val cause = DirectPhoneReads.refusalCause(s.screen) ?: return null
        noteScreenRefusal(s, cause)
        return DirectPhoneReads.wire(cause)
    }

    /** The answer for a [refusal]: `needs_user` as it always was, with a black frame named as its cause. */
    private fun refused(reason: String) = fail(DirectPhoneReads.NEEDS_USER, reason.takeUnless { it == DirectPhoneReads.NEEDS_USER })

    /**
     * One link line per refused screen, fixed vocabulary only. A black frame says how old the cached frame is and
     * whether the freshness guard was on (a frame minutes old on a screen that did not redraw is the stale-frame
     * lockout; a fresh one is a real black screen). Any other refusal names its signal (`password_field`,
     * `surface_protected`, `window_secure`). Both say where the keyboard is (`ime=agent|main|none`): the build-58 lock
     * after a focus tap. Behaviour does not change here. No screen content.
     */
    private fun noteScreenRefusal(s: Session, cause: String) {
        val screen = runCatching { s.androidScreen() }.getOrNull()
        val ime = runCatching { screen?.imeDiagnostics() }.getOrNull() ?: "ime=unknown"
        val hands = runCatching { handsWord(s) }.getOrDefault("unknown")
        // The link log keeps 14 events: a lock repeating the same refusal would push out what caused it.
        val key = "$cause $ime $hands"
        val now = SystemClock.elapsedRealtime()
        if (!DirectPhoneReads.refusalWorthLogging(s.lastRefusal, s.lastRefusalAt, key, now)) return
        s.lastRefusal = key
        s.lastRefusalAt = now
        val line = if (cause == ScreenDiagnosis.DISPLAY_CAPTURE_UNAVAILABLE) {
            val frame = runCatching { screen?.frameDiagnostics() }.getOrNull() ?: "screen=none"
            "link: capture refused $frame $ime hands=$hands"
        } else "link: screen refused cause=$cause $ime hands=$hands"
        runCatching { GadgetLink.log(line) }
    }

    private suspend fun screenshot(s: Session): JsonObject {
        refusal(s)?.let { return refused(it) }
        val png = s.screen.screenshotPng() ?: return fail("screenshot_unavailable")
        refusal(s)?.let { return refused(it) }
        return when (val encoded = compressPhoneScreenshot(png, DirectPhoneReads.MCP_SCREENSHOT_BYTES)) {
            null -> fail("screenshot_unavailable")
            EncodedPhoneScreenshot.TooLarge -> fail("payload_too_large")
            is EncodedPhoneScreenshot.Image -> encoded.json()
        }
    }

    /** Progress for this MCP call; durable success prefix lives in DirectPhoneBatchCheckpoints. */
    private class BatchProgress {
        var index = 0
        var initialized = false
        val results = mutableListOf<JsonObject>()
    }

    /**
     * Build 80 (crítico B1): o journal da ação que está repetindo por stale-de-prova. A chave
     * original (a do request_id do chamador, a que o reconcile lê) só recebe o `completed` no
     * desfecho final — uma vez só, como a inspeção do journal exige; cada tentativa de retry
     * tem chave própria derivada. [closed] marca que esse completed já saiu.
     */
    private class ProofJournal(val originalKey: String) {
        var closed = false
    }

    private suspend fun batch(
        s: Session, args: JsonObject, progress: BatchProgress, cancelled: () -> Boolean,
    ): GerIntentAttempt<JsonObject> {
        val outcome = batchInner(s, args, progress, cancelled)
        // Build 80 (FAILED nunca mudo): a failed batch leaves etapa/motivo in the log. On the gadget link
        // GadgetPhoneActions.failureLine already writes that line for phone.run_batch; here is the MCP path,
        // which had none. Blocked is not a failure (nothing ran, the caller retries).
        if (s.link == null && outcome is GerIntentAttempt.Done && outcome.result["ok"] != JsonPrimitive(true))
            runCatching { GadgetLink.log(DirectPhoneFailure.line("batch", outcome.result)) }
        return outcome
    }

    private suspend fun batchInner(
        s: Session, args: JsonObject, progress: BatchProgress, cancelled: () -> Boolean,
    ): GerIntentAttempt<JsonObject> {
        val id = requestId(args) ?: return GerIntentAttempt.Done(fail("request_id_required"))
        val commands = args["commands"] as? JsonArray ?: return GerIntentAttempt.Done(fail("invalid_commands"))
        if (commands.isEmpty() || commands.size > 30) return GerIntentAttempt.Done(fail("invalid_commands"))
        // Nothing runs unless every step is a known one: a bad name in the middle must not leave the steps before
        // it executed behind an "executed:false" answer.
        DirectPhoneBatchSteps.firstInvalid(commands, ACTIONS.keys)?.let { index ->
            return GerIntentAttempt.Done(buildJsonObject {
                put("ok", false); put("error", "invalid_commands"); put("executed", false); put("invalidStepIndex", index)
            })
        }
        val batchKey = digest(s.owner + "|batch|" + id)
        if (!progress.initialized) {
            // Reconnect/restart uses the same stable request_id and exact commands.
            // We can prove which earlier steps succeeded, but we CANNOT assume the
            // UI is still on the same screen. Muse must observe/reconcile before
            // issuing the remainder as a new batch. Never replay a tap or send.
            when (val saved = checkpoints.open(batchKey, digest(commands.toString()), commands.size)) {
                DirectPhoneBatchCheckpoints.OpenResult.Corrupt ->
                    return GerIntentAttempt.Done(buildJsonObject {
                        put("ok", false); put("error", "checkpoint_corrupt")
                        put("executionUnknown", true); put("requiresFreshObservation", true)
                    })
                DirectPhoneBatchCheckpoints.OpenResult.Conflict ->
                    return GerIntentAttempt.Done(buildJsonObject {
                        put("ok", false); put("error", "checkpoint_mismatch")
                        put("executionUnknown", true); put("requiresFreshObservation", true)
                    })
                is DirectPhoneBatchCheckpoints.OpenResult.Ready -> {
                    progress.initialized = true
                    if (!saved.snapshot.fresh && saved.snapshot.completed > 0) {
                        return GerIntentAttempt.Done(buildJsonObject {
                            put("ok", false); put("error", "reconciliation_required")
                            put("recovered", true); put("executed", true)
                            put("completed", saved.snapshot.completed)
                            put("total", commands.size)
                            put("nextIndex", saved.snapshot.completed)
                            put("requiresFreshObservation", true)
                            put("resultsUnavailable", true)
                        })
                    }
                }
            }
        }
        while (progress.index < commands.size) {
            if (cancelled()) return GerIntentAttempt.Done(fail("cancelled"))
            if (busy() || !app.resources.ger.canUseSlot(directOwner(s.owner)))
                return GerIntentAttempt.Blocked("task_running")
            val raw = commands[progress.index]
            val cmd = raw as? JsonObject ?: return GerIntentAttempt.Done(fail("invalid_commands"))
            val name = (cmd["name"] as? JsonPrimitive)?.contentOrNull ?: return GerIntentAttempt.Done(fail("invalid_commands"))
            if (name !in ACTIONS) return GerIntentAttempt.Done(fail("invalid_commands"))
            val params = cmd["arguments"] as? JsonObject ?: JsonObject(emptyMap())
            // Volume and media need no screen (build 61): the screen checks below would refuse them on a locked phone.
            if (name !in AUDIO_TOOLS) DirectPhonePreflight.first(
                opening = name == "phone_launch_app" && DirectPhoneMainLaunch.target(params) == DirectPhoneMainLaunch.Target.Virtual,
                notReady = { if (ready(s)) null else fail("needs_user") },
                openRefusal = { openRefusal(s) },
                screenRefusal = { refusal(s)?.let(::refused) },
            )?.let { return GerIntentAttempt.Done(it) }
            if (name !in AUDIO_TOOLS) launchBlocker(s, name, params)?.let { return GerIntentAttempt.Blocked(it) }
            // A deterministic ID per step makes a completed step non-replayable,
            // even if the MCP connection dies after step N and before the reply.
            val key = UUID.nameUUIDFromBytes((id + ":" + progress.index).toByteArray()).toString()
            // Only Blocked is guaranteed pre-PENDING; no step may be replayed
            // after an execution has reached the durable journal.
            val outcome = when (val step = action(s, name, JsonObject(params + ("request_id" to JsonPrimitive(key))))) {
                is GerIntentAttempt.Blocked -> return step
                is GerIntentAttempt.Done -> step.result
            }
            // The bounded launch correction (stacked separately after #15)
            // also reports uncertain delivery when Android Binder outlives the
            // MCP deadline. Neither case may advance a durable checkpoint.
            if (outcome["error"] == JsonPrimitive("delivery_unknown") ||
                outcome["error"] == JsonPrimitive("launch_timeout_unknown"))
                return GerIntentAttempt.Done(buildJsonObject {
                    put("ok", false); put("error", "reconciliation_required")
                    put("executionUnknown", true); put("completed", progress.index)
                    put("uncertainStepIndex", progress.index)
                    put("cause", (outcome["cause"] as? JsonPrimitive)?.contentOrNull
                        ?: (outcome["error"] as? JsonPrimitive)?.contentOrNull.orEmpty())
                    put("requiresFreshObservation", true)
                })
            if (outcome["ok"] == JsonPrimitive(true)) {
                // Persist only confirmed success, and only AFTER the action's
                // separate idempotency audit has been fsync'd by action().
                val stored = runCatching { checkpoints.completed(batchKey, progress.index) }.getOrDefault(false)
                if (!stored) return GerIntentAttempt.Done(buildJsonObject {
                    put("ok", false); put("error", "checkpoint_unavailable")
                    put("executed", true); put("completed", progress.index)
                    put("uncertainStepIndex", progress.index)
                    put("requiresFreshObservation", true)
                })
            }
            progress.results += outcome
            progress.index++
            if (outcome["ok"] != JsonPrimitive(true)) break
        }
        return GerIntentAttempt.Done(buildJsonObject {
            put("ok", progress.index == commands.size && progress.results.all { it["ok"] == JsonPrimitive(true) })
            put("results", buildJsonArray { progress.results.forEach { add(it) } })
            // Build 80: completed is successes only — progress.index also counts the failed step that
            // stopped the batch, and that inflated count forced a reconcile where nothing had run.
            put("completed", DirectPhoneFailure.batchCompleted(progress.results))
        })
    }

    /**
     * Blocked means no audit marker and NO action attempted. After markOnce's
     * fsync(PENDING), every result is terminal for this request_id, even when
     * Android reports no progress; repeating it could otherwise double-send.
     */
    /**
     * Keys on the agent display that only the helper can deliver. Volume and media have an app route (AudioManager);
     * BACK has one only while the accessibility service proves the agent display holds focus.
     */
    private fun keyNeedsMissingHelper(s: Session, external: String, args: JsonObject): Boolean {
        // No display yet: the normal path answers "no app open", which is the truthful reason.
        val displayId = s.display.current?.displayId ?: return false
        val code = when (external) {
            "phone_back" -> KEYCODE_BACK
            "phone_key" -> PressKeys.resolve((args["key"] as? JsonPrimitive)?.contentOrNull ?: return false, PressKeys.Scope.VirtualDisplay)
                ?: return false
            else -> return false
        }
        // The owner of THIS display answers the key, not "is a helper up now": a display the app made stays the app's
        // even after a helper appears, and the app has no route for most keys.
        // On the phone's own screen the app answers every key (accessibility global actions), helper or not.
        val owner = if (s.main) ShellOwner.InApp else s.shell.ownerOf(displayId)
        val sdk = android.os.Build.VERSION.SDK_INT
        if (HelperlessRouting.keyNeedsMissingHelper(owner, code, sdk)) return true
        return when (HelperlessRouting.keyPath(code, helperUp = owner == ShellOwner.Helper, sdk = sdk)) {
            HelperlessRouting.KeyPath.AppGlobalBack, HelperlessRouting.KeyPath.AppGlobalDpad ->
                !s.shell.canGoBackWithoutHelper(displayId)
            else -> false
        }
    }

    private suspend fun action(s: Session, external: String, rawArgs: JsonObject, routed: Boolean = false): GerIntentAttempt<JsonObject> {
        // Build 79: uma linha de tempos por passo no log do link (leitura + ação), drenada no fim
        // aconteça o que acontecer — sucesso, recusa ou exceção.
        try {
            val outcome = actionInner(s, external, rawArgs, routed)
            // Build 80 (FAILED nunca mudo): a failed tap/action on the MCP path leaves etapa/motivo too.
            // On the gadget link GadgetPhoneActions.failureLine writes it (tap, macro step and batch alike),
            // so logging here as well would only duplicate the line and push older events out of the log.
            if (s.link == null && outcome is GerIntentAttempt.Done && outcome.result["ok"] != JsonPrimitive(true))
                runCatching { GadgetLink.log(DirectPhoneFailure.line(external.removePrefix("phone_"), outcome.result)) }
            return outcome
        } finally {
            s.stepTiming?.drain(external)?.let { line -> runCatching { GadgetLink.log("link: $line") } }
        }
    }

    private suspend fun actionInner(
        s: Session, external: String, rawArgs: JsonObject, routed: Boolean = false,
        proofAttempt: Int = 0, proofJournal: ProofJournal? = null,
    ): GerIntentAttempt<JsonObject> {
        val tool = ACTIONS[external] ?: return GerIntentAttempt.Done(fail("unknown_tool"))
        // Build 68: a batch step opening an app reaches here without the single call's routing; a single call was routed
        // already and is not read twice (review A, item 8).
        val (routedArgs, copyRefusal) = if (routed) rawArgs to null else routeCopy(s, external, rawArgs)
        if (copyRefusal != null || routedArgs == null) return GerIntentAttempt.Done(copyRefusal ?: fail("copy_not_found"))
        val args = routedArgs
        // A batch step of volume or media (build 61): the phone's, like the single call, never a key on a screen.
        if (external in AUDIO_TOOLS) {
            if (!remoteEnabled(s.link) || !writesEnabled(s.link)) return GerIntentAttempt.Done(fail("write_disabled"))
            // Build 64: a play_search may open the player in the agent's window, which needs the host this batch holds.
            if (external == "phone_media" && PhoneAudio.media(args) is PhoneAudio.Plan.Search)
                return GerIntentAttempt.Done(fail("play_search_not_in_batch"))
            return GerIntentAttempt.Done(audio(s.owner, external, args, s.link))
        }
        // Build 89: an unknown/disallowed key is refused by name at entry, before preflight/journal.
        if (external == "phone_key" && PressKeys.resolve(
                (args["key"] as? JsonPrimitive)?.contentOrNull ?: "", PressKeys.Scope.VirtualDisplay) == null)
            return GerIntentAttempt.Done(fail("invalid_key"))
        val launchTarget = if (external == "phone_launch_app") DirectPhoneMainLaunch.target(args) ?: return GerIntentAttempt.Done(fail("invalid_target"))
            else DirectPhoneMainLaunch.Target.Virtual
        if (launchTarget == DirectPhoneMainLaunch.Target.Main) {
            // Only the Gadget Link owner opens on the main screen, never with a restart, and always past the same
            // local authorization (also checked when a batch step reaches it).
            if (s.link == null) return GerIntentAttempt.Done(fail("invalid_target"))
            if ((args["cold"] as? JsonPrimitive)?.contentOrNull == "true") return GerIntentAttempt.Done(fail("cold_on_main_unsupported"))
            // Build 78 (owner, 15/12): the owner's screen opens the copy asked for too (user) — "voltar pro nosso
            // chat" is the copy of Muse (u999), and refusing it opened the normal one, which is Sam's.
            mainLaunchDenial(external, args)?.let { return GerIntentAttempt.Done(gateDenied(it)) }
        }
        if (!remoteEnabled(s.link) || !writesEnabled(s.link))
            return GerIntentAttempt.Done(fail("write_disabled"))
        // No app-only route for this key and no helper: refuse now, before anything is journaled, and say what is missing.
        if (keyNeedsMissingHelper(s, external, args)) return GerIntentAttempt.Done(fail("helper_required"))
        // B1: um retry de stale-de-prova é a MESMA ação já comprometida no journal; bloquear
        // aqui a deixaria pendente sem gesto. As checagens de tela/portão abaixo refazem todas.
        if (proofAttempt == 0 && (busy() || !app.resources.ger.canUseSlot(directOwner(s.owner))))
            return GerIntentAttempt.Blocked("task_running")
        // Phone, then helper, then screen (see [DirectPhonePreflight]); the opening check is repeated below once
        // the screen exists.
        val preflight = if (s.stepTiming != null) s.stepTiming.measure("preflight") {
            DirectPhonePreflight.first(
                opening = external == "phone_launch_app" && launchTarget == DirectPhoneMainLaunch.Target.Virtual,
                notReady = { if (ready(s)) null else fail("needs_user", phoneStateCause()) },
                openRefusal = { openRefusal(s) },
                screenRefusal = { refusal(s)?.let(::refused) },
            )
        } else DirectPhonePreflight.first(
            opening = external == "phone_launch_app" && launchTarget == DirectPhoneMainLaunch.Target.Virtual,
            notReady = { if (ready(s)) null else fail("needs_user", phoneStateCause()) },
            openRefusal = { openRefusal(s) },
            screenRefusal = { refusal(s)?.let(::refused) },
        )
        preflight?.let { return GerIntentAttempt.Done(it) }
        val actionArgs = if (s.link != null) {
            if (!isLiveGadget(s)) return GerIntentAttempt.Done(fail("phone_unavailable", "session_replaced"))
            // Nothing has executed for this step yet: report the refusal as this step's result
            // (a batch then still says how many earlier steps ran) instead of throwing past it.
            // A busy screen gets a few settles before the caller hears about it. Nothing has executed yet at this
            // point (the PENDING marker comes later), so repeating the check is safe.
            try {
                DirectPhoneStaleRetry.run(settled = { retries, ok -> auditStaleRetry(external, retries, ok) }) {
                    // Build 89: only a virtual launch skips snapshot stability; secure/content gates still run.
                    val stabilityRequired = !(external == "phone_launch_app" && launchTarget == DirectPhoneMainLaunch.Target.Virtual)
                    if (s.stepTiming != null) {
                        s.stepTiming.measure("surface") { reader(s).checkActionSurface(stabilityRequired) }
                        s.stepTiming.measure("bind") {
                            bindGadgetTarget(s, args) ?: throw CommandException(ErrorCode.STALE_SNAPSHOT)
                        }
                    } else {
                        reader(s).checkActionSurface(stabilityRequired)
                        bindGadgetTarget(s, args) ?: throw CommandException(ErrorCode.STALE_SNAPSHOT)
                    }
                }
            } catch (e: CommandException) {
                return GerIntentAttempt.Done(surfaceRefusal(e))
            }
        } else args
        val request = requestId(args) ?: return GerIntentAttempt.Done(fail("request_id_required"))
        // The display is made BEFORE the journal marker for an opening on it: if the system refuses to create it, the
        // caller gets `unavailable` naming that, and the request_id stays usable (nothing has been committed).
        if (external == "phone_launch_app" && launchTarget == DirectPhoneMainLaunch.Target.Virtual) {
            // Build 60: pick the agent's window for this app first: the one already holding it comes to the front (no
            // second opening), else the empty principal one, else a new one in front, the oldest behind giving way
            // when all are taken (see [AgentWindows]).
            (args["package"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { pkg ->
                // A package nothing can open (a wrong name) is refused before any window moves or is made.
                // Build 94: no LAUNCHER is still openable when pkg owns ACTION_SETTINGS (Settings/HyperOS);
                // every other no-launcher package stays app_not_found here (no general preflight loosening).
                if ("user" !in args && runCatching { context.packageManager.getLaunchIntentForPackage(pkg) }.getOrNull() == null &&
                    runCatching { context.packageManager.resolveActivity(
                        android.content.Intent(android.provider.Settings.ACTION_SETTINGS), 0)?.activityInfo?.packageName }.getOrNull() != pkg)
                    return GerIntentAttempt.Done(fail("app_not_found"))
                (s.display as? AgentWindows<*>)?.prepareOpen(pkg, (args["user"] as? JsonPrimitive)?.intOrNull ?: (android.os.Process.myUid() / 100_000))
            }
            // No helper: refuse now and by name, before anything is built or journaled (see [openRefusal]).
            if (s.display.current == null) openRefusal(s)?.let { return GerIntentAttempt.Done(it) }
            try { s.display.get() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                runCatching { GadgetLink.log(DirectPhoneFailure.threwLine("create", external, e)) }
                return GerIntentAttempt.Done(displayCreateFailure(s))
            }
            openRefusal(s)?.let { return GerIntentAttempt.Done(it) }
        }
        // GER PR-6: a presented chat approval token is gate input, not an
        // action argument — strip it (and request_id) from what executes and
        // from the exact-args digest the token was bound to at issuance.
        val presentedToken = (args["approval_token"] as? JsonPrimitive)?.contentOrNull
        // `target` is this host's own routing argument for an opening; for phone_tap it is a real argument.
        // `screen` (build 60) only picks the session: a batch step may carry it too, and it never reaches the executor.
        val clean = JsonObject(actionArgs.filterKeys {
            it != "request_id" && it != "approval_token" && it != SCREEN_ARG && !(external == "phone_launch_app" && it == "target")
        })
        // GER PR-7: volume/media execute as one scoped phone_press_key whose
        // arguments are the translated {key} object — the same shape the
        // token issuer binds for those tools.
        val actualTool: String
        val executorTool: JsonObject
        if (external == "phone_volume" || external == "phone_media") {
            val keyName = scopedKeyFor(external, args)
                ?: return GerIntentAttempt.Done(fail(
                    if (external == "phone_volume") "invalid_volume_direction" else "invalid_media_action"))
            actualTool = "phone_press_key"
            executorTool = buildJsonObject { put("key", keyName) }
        } else {
            actualTool = tool
            executorTool = clean
        }
        // Recheck other-executor/agent-window ownership at the LAST pre-PENDING boundary,
        // so a Blocked answer never commits this request_id (build 89: main-screen use is free).
        launchBlocker(s, external, args)?.let { return GerIntentAttempt.Blocked(it) }
        // A still-running launch must not commit another request's PENDING.
        if (launchBoundary.isInFlight() || closeAfterLaunch)
            return GerIntentAttempt.Done(fail("launch_in_flight"))
        if (s.link != null && !isLiveGadget(s)) return GerIntentAttempt.Done(fail("phone_unavailable", "session_replaced"))
        // B1: tentativa inicial na chave do request_id; retry em chave derivada própria, pra
        // cada tentativa ter seu PENDING/completed sem duplicar marcador na chave original.
        val key = if (proofAttempt == 0) digest(s.owner + "|" + request)
            else digest(s.owner + "|" + request + "|proof-retry-" + proofAttempt)
        val originalKey = proofJournal?.originalKey ?: key
        // The PENDING marker records where an opening went, next to the argument names it always kept. (The
        // completion record keeps its fixed vocabulary: the journal inspection reads it strictly.)
        val audited = clean.keys.sorted().joinToString(",") +
            if (external == "phone_launch_app") ";target=${launchTarget.wire}" else ""
        // Build 79: o fsync do PENDING é trecho medido (ele fica; só passa a ser visível).
        val marked = if (s.stepTiming != null) s.stepTiming.measureSync("fsync") { markOnce(key, external, audited) }
            else markOnce(key, external, audited)
        if (!marked)
            return GerIntentAttempt.Done(fail("delivery_unknown"))
        val sequence = ++step
        if (external == "phone_launch_app") {
            val result = try {
                launchBoundary.execute {
                    // Detached only AFTER the fsync'd PENDING marker. Android
                    // Binder cannot be interrupted safely; the worker records
                    // its eventual outcome even when the MCP caller timed out.
                    val actual = if (launchTarget == DirectPhoneMainLaunch.Target.Main) {
                        try {
                            openOnMain(s, (args["package"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                                (args["user"] as? JsonPrimitive)?.intOrNull)
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { auditLaunchException("main_launch_exception", e); uncertain("main_launch_exception") }
                    } else try {
                        chatApprovalSlot.token = presentedToken
                        try {
                            // Build 60: the work after Android took the opening is bounded, so a launch can never hold the
                            // session for minutes (Gallery: ~2 min). A Binder call already under way still finishes.
                            withTimeoutOrNull(LAUNCH_WORK_CAP_MS) {
                                s.executor.run(Part.ToolCall(request, actualTool, executorTool.toString()), Origin.McpTool(sequence))
                                    .execution().content
                            } ?: uncertain("launch_work_timeout")
                        } finally { chatApprovalSlot.token = null }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        auditLaunchException("launch_executor_exception", e)
                        uncertain("launch_executor_exception")
                    }
                    audit(key, "completed", when {
                        actual["ok"] == JsonPrimitive(true) -> "ok"
                        actual["error"] == JsonPrimitive("delivery_unknown") -> "unknown"
                        else -> "not_applied"
                    })
                    // Build 60: the window chosen for this opening becomes final only now. An opening that may have
                    // happened (delivery unknown) counts as opened: never release an app, nor drop one, on a guess.
                    // An answer that says "not opened" is checked against the window itself first: an app that arrived late
                    // (after the wait gave up) is open there, and its window must stay.
                    if (launchTarget == DirectPhoneMainLaunch.Target.Virtual) {
                        val claimed = actual["ok"] == JsonPrimitive(true) || actual["error"] == JsonPrimitive("delivery_unknown") ||
                            actual["executionUnknown"] == JsonPrimitive(true)
                        (s.display as? AgentWindows<*>)?.settleOpen(
                            opened = claimed || appOnPrincipalConfirmed(s, (args["package"] as? JsonPrimitive)?.contentOrNull),
                        )
                    }
                    actual
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                runCatching { GadgetLink.log(DirectPhoneFailure.threwLine("launch", external, e)) }
                return GerIntentAttempt.Done(uncertain("launch_boundary_exception"))
            }
            return GerIntentAttempt.Done(when (result) {
                is DirectLaunchOutcome.Completed -> withLaunchDiagnostics(s, launchTarget, result.value)
                DirectLaunchOutcome.TimedOut -> uncertain("start_app_timeout")
                DirectLaunchOutcome.InFlight -> uncertain("launch_already_running")
            })
        }
        val result = try {
            chatApprovalSlot.token = presentedToken
            try {
                // Build 79: execução inteira (juiz + gesto + prova de mudança) como um trecho;
                // o detalhe interno dela vai na linha "step:" do AndroidScreen.
                val callId = if (proofAttempt == 0) request else "$request#proof$proofAttempt"
                if (s.stepTiming != null) s.stepTiming.measure("exec") {
                    s.executor.run(Part.ToolCall(callId, actualTool, executorTool.toString()), Origin.McpTool(sequence))
                        .execution().content
                } else s.executor.run(Part.ToolCall(callId, actualTool, executorTool.toString()), Origin.McpTool(sequence))
                    .execution().content
            } finally { chatApprovalSlot.token = null }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            // Build 80: delivery_unknown was mute — the exception that escaped the executor is named
            // (etapa + class only, B4) in the log before the answer goes out.
            runCatching { GadgetLink.log(DirectPhoneFailure.threwLine("executor", external, e)) }
            fail("delivery_unknown")
        }
        // Build 80 (crítico B1): stale-de-prova é não-executado distinguível (executed=false) —
        // numa tela volátil ele recusava sempre e ainda queimava o request_id no journal. Repete
        // por dentro, limitado, refazendo preflight + superfície + bind + juiz (a recursão é a
        // ação inteira) antes de qualquer gesto; tap_xy/key de macro e passo de batch passam
        // por aqui igual ao toque avulso. Token de aprovação apresentado não repete (uso único).
        if (DirectPhoneFailure.canRetryProofStale(result, proofAttempt, presentedToken != null)) {
            if (proofAttempt > 0) audit(key, "completed", "not_applied")
            val journal = proofJournal ?: ProofJournal(originalKey)
            runCatching { GadgetLink.log("link: $external proof_stale retry=${proofAttempt + 1}") }
            delay(DirectPhoneStaleRetry.SETTLE_MS)
            val outcome = actionInner(s, external, args, routed = true, proofAttempt + 1, journal)
            if (!journal.closed) {
                // O retry parou antes do journal dele (superfície/portão/preflight): nada
                // executou em tentativa nenhuma, e a chave original fecha uma vez só.
                val done = (outcome as? GerIntentAttempt.Done)?.result
                audit(originalKey, "completed", when {
                    done?.get("ok") == JsonPrimitive(true) -> "ok"
                    done?.get("error") == JsonPrimitive("delivery_unknown") ||
                        done?.get("executionUnknown") == JsonPrimitive(true) -> "unknown"
                    else -> "not_applied"
                })
                journal.closed = true
            }
            return outcome
        }
        val guardCauseDigest = directPhoneGuardCauseDigest(result, ::digest)
        val completion = buildString {
            append(if (result["ok"] == JsonPrimitive(true)) "ok" else "not_applied")
            guardCauseDigest?.let { append("|guardCauseSha256=").append(it) }
        }
        if (proofAttempt > 0) audit(key, "completed", completion)
        if (s.stepTiming != null) s.stepTiming.measureSync("fsync") { audit(originalKey, "completed", completion) }
        else audit(originalKey, "completed", completion)
        proofJournal?.closed = true
        // B1: stale que sobreviveu aos retries internos diz quantos foram (o Gadget lê staleRetries).
        val finalResult = if (proofAttempt > 0 && DirectPhoneFailure.isProofStale(result))
            JsonObject(result + ("staleRetries" to JsonPrimitive(proofAttempt))) else result
        return GerIntentAttempt.Done(finalResult)
    }

    /**
     * Build 69 (diagnosis of 06/12): the request_id of an opening, for the link's log. A valid one is written as it is (it is
     * the caller's own key: 8 to 64 of [A-Za-z0-9_-], never screen content); an invalid one only by its length and why, since
     * it may hold anything.
     */
    private fun requestTag(args: JsonObject): String {
        val raw = (args["request_id"] as? JsonPrimitive)?.contentOrNull ?: return "request_id=missing"
        requestId(args)?.let { return "request_id=$it" }
        return "request_id=invalid len=${raw.length}" + if (raw.matches(Regex("[A-Za-z0-9_-]*"))) "" else " chars=bad"
    }

    private fun requestId(args: JsonObject): String? =
        (args["request_id"] as? JsonPrimitive)?.contentOrNull?.takeIf {
            it.length in 8..64 && it.matches(Regex("[A-Za-z0-9_-]+"))
        }

    private fun markOnce(key: String, command: String, fields: String): Boolean = synchronized(seen) {
        // Synchronized on its own (build 61): volume and media mark outside the host lock.
        if (!loaded) {
            if (journal.isFile) journal.forEachLine { line ->
                line.substringBefore('|').takeIf { it.length == 64 }?.let(seen::add)
            }
            loaded = true
        }
        if (key in seen) return false
        // Durable PENDING before injecting a gesture; crashes return delivery_unknown.
        audit(key, command, fields)
        seen += key
        true
    }

    private val phoneAudio by lazy { AndroidPhoneAudio(context) { cmd ->
        // Build 88 fallback volume: helper (shell) roda cmd media volume; sem helper = false nomeado.
        runCatching { PhoneServices.of(context).hub.shell.value?.runCommand(cmd)?.getInt("exitCode", -1) == 0 }
            .getOrDefault(false)
    } }
    private val devicePortrait by lazy { AndroidDevicePortrait(context) }

    /**
     * Build 74 (phone.close_app, see [AgentAppClose]): closes [args]' app in the agent's windows of [owner]'s session and
     * nothing else. The PENDING mark first, like every write (a repeated request_id answers `delivery_unknown`). Under the
     * host lock: the helper closes the app's tasks on its own window (never on the owner's screen), the window is released
     * and the app is checked gone from every agent window. Outside the lock: whether it still plays, and if so its process
     * is stopped (that copy only, refused while it has a task on the owner's screen).
     */
    private suspend fun closeApp(owner: String, args: JsonObject, link: GadgetPhoneLease): JsonObject {
        val plan = AgentAppClose.parse(args) ?: return fail("invalid_arguments")
        val request = requestId(args) ?: return fail("request_id_required")
        val key = digest(owner + "|" + request)
        val target = plan.user?.let { "${plan.packageName}@u$it" } ?: plan.packageName
        if (!markOnce(key, AgentAppClose.TOOL, "app=$target;force=${plan.forceStop}")) return fail("delivery_unknown")
        val result = try {
            closeAppNow(owner, plan, link)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching { GadgetLink.log("link: close_app $target threw ${ExceptionLine.of(e)}") }
            fail("close_failed")
        }
        val outcome = if (result["ok"] == JsonPrimitive(true)) "ok;media=${(result["media"] as? JsonPrimitive)?.contentOrNull}"
            else (result["error"] as? JsonPrimitive)?.contentOrNull ?: "failed"
        runCatching { audit(key, "completed", outcome) }
        runCatching { GadgetLink.log("link: close_app $target -> $outcome" + ((result["tasksClosed"] as? JsonPrimitive)?.let { " tasks=$it" } ?: "") +
            ((result["forceStopRefused"] as? JsonPrimitive)?.contentOrNull?.let { " force_stop_refused=$it" } ?: "")) }
        return result
    }

    private data class CloseOutcome(val plan: AgentAppClose.Plan, val tasksClosed: Int?, val tasksFailed: Int?)

    private suspend fun closeAppNow(owner: String, plan: AgentAppClose.Plan, link: GadgetPhoneLease): JsonObject {
        val ownUser = android.os.Process.myUid() / 100_000
        val helper = { PhoneServices.of(context).hub.shell.value }
        fun mainTop(): Int? = helper()?.let { h -> runCatching { h.topTaskId(android.view.Display.DEFAULT_DISPLAY) }.getOrNull() }
        val closing: Pair<Triple<CloseOutcome, Int?, List<Pair<String, Int?>>>?, JsonObject?> = lock.withLock {
            if (!allowed(link)) return@withLock null to fail("phone_unavailable", "link_not_authorized")
            if (launchBoundary.isInFlight() || closeAfterLaunch) return@withLock null to fail("launch_in_flight")
            val s = sessions[owner]?.takeIf { it.link === link } ?: return@withLock null to fail("session_not_found")
            val windows = s.display as? AgentWindows<*>
            if (windows == null || !windows.holds(plan.packageName, plan.user)) return@withLock null to fail(AgentAppClose.NOT_IN_WINDOWS)
            // Build 89: close/check the copy the window actually holds (resolvedUser), not the
            // possibly-omitted user the caller sent — else helper/force-stop aim at the wrong copy.
            val resolvedUser = windows.resolvedUser(plan.packageName, plan.user)
            val effectivePlan = plan.copy(user = resolvedUser ?: plan.user)
            val effectiveShellUser = effectivePlan.user ?: -1
            val mainBefore = mainTop()
            val displayId = (windows.screenOf(plan.packageName, plan.user) as? AgentSurface)?.displayId
            // Only the app's own window: the helper removes its tasks there and counts (never touches) the rest.
            // Honour failed/error: retry once; FAILED keeps the window (never released as if closed).
            var bundle: android.os.Bundle? = null
            var verdict = AgentAppClose.HelperClose.NO_HELPER
            for (attempt in 0..1) {
                bundle = withContext(Dispatchers.IO) {
                    displayId?.let { id -> runCatching { s.shell.closeAppOnDisplay(id, plan.packageName, effectiveShellUser) }.getOrNull() }
                }
                verdict = AgentAppClose.helperClose(bundle != null,
                    bundle?.takeIf { !it.containsKey("error") }?.getInt("closed"),
                    bundle?.takeIf { !it.containsKey("error") }?.getInt("failed"),
                    bundle?.getString("error"), attempt)
                if (verdict != AgentAppClose.HelperClose.RETRY) break
            }
            if (verdict == AgentAppClose.HelperClose.FAILED) {
                val failed = bundle?.takeIf { !it.containsKey("error") }?.getInt("failed")?.takeIf { it > 0 }
                return@withLock null to AgentAppClose.answer(effectivePlan,
                    bundle?.takeIf { !it.containsKey("error") }?.getInt("closed"), true,
                    AgentAppClose.Media.UNKNOWN, null, agentApps(owner), null, tasksFailed = failed)
            }
            windows.close(plan.packageName, plan.user)
            app.resources.releaseApp(effectivePlan.user?.let { "${plan.packageName}@$it" } ?: plan.packageName, directOwner(owner))
            Triple(CloseOutcome(effectivePlan, bundle?.takeIf { !it.containsKey("error") }?.getInt("closed"),
                bundle?.takeIf { !it.containsKey("error") }?.getInt("failed")?.takeIf { it > 0 }), mainBefore, agentApps(owner)) to null
        }
        closing.second?.let { return it }
        val (outcome, mainBefore, remaining) = closing.first!!
        val effectivePlan = outcome.plan
        val effectiveShellUser = effectivePlan.user ?: -1
        return withContext(Dispatchers.IO) {
            val h = helper()
            // Gone from every window of the agent: poll briefly (a just-removed task can linger one read).
            val taskLeft = h?.let { helperShell ->
                AgentAppClose.pollTaskLeft(pause = { Thread.sleep(CLOSE_MEDIA_POLL_MS) }) {
                    runCatching { helperShell.displayOfPackageInUser(effectivePlan.packageName, effectivePlan.user ?: ownUser) >= 0 }.getOrNull()
                }
            }
            val afterClose = h?.let { waitNotPlaying(it, effectivePlan.packageName, effectiveShellUser) } ?: -1
            val stopCode = if (h != null && AgentAppClose.wantsForceStop(effectivePlan, afterClose))
                forceStopIfNotReopened(h, effectivePlan.packageName, effectivePlan.user) else null
            val afterStop = if (stopCode != null && afterClose == AgentAppClose.PLAYING) waitNotPlaying(h!!, effectivePlan.packageName, effectiveShellUser) else null
            val mainAfter = mainTop()
            AgentAppClose.answer(effectivePlan, outcome.tasksClosed, taskLeft, AgentAppClose.media(afterClose, stopCode, afterStop), stopCode, remaining,
                if (mainBefore != null && mainAfter != null) mainBefore == mainAfter else null, tasksFailed = outcome.tasksFailed)
        }
    }

    /**
     * Build 74 (Codex review, PR 64): the force-stop under the host lock, after its app was released. Between the release
     * and this call another command may open the same app in an agent window; stopping it then would kill what was just
     * opened. So it is not stopped while an open runs or while any session's windows hold it again ([AgentAppClose.FORCE_STOP_REOPENED]).
     */
    private suspend fun forceStopIfNotReopened(h: com.wangzan101.mika.shell.IMikaShell, pkg: String, user: Int?): Int = lock.withLock {
        val reopened = launchBoundary.isInFlight() || closeAfterLaunch ||
            sessions.values.any { (it.display as? AgentWindows<*>)?.holds(pkg, user) == true }
        if (reopened) AgentAppClose.FORCE_STOP_REOPENED
        else withContext(Dispatchers.IO) { runCatching { h.forceStopApp(pkg, user ?: -1) }.getOrDefault(ShellService.FORCE_STOP_ERROR) }
    }

    /** IMikaShell.appPlaying read until it says not playing, or [CLOSE_MEDIA_WAIT_MS] passed: its last answer. */
    private suspend fun waitNotPlaying(h: com.wangzan101.mika.shell.IMikaShell, pkg: String, user: Int): Int {
        val deadline = SystemClock.uptimeMillis() + CLOSE_MEDIA_WAIT_MS
        while (true) {
            val now = runCatching { h.appPlaying(pkg, user) }.getOrDefault(-1)
            if (now != AgentAppClose.PLAYING || SystemClock.uptimeMillis() >= deadline) return now
            delay(CLOSE_MEDIA_POLL_MS)
        }
    }

    /**
     * Build 74: after phone.cancel released the windows, which of their apps still play (their process outlived the window):
     * `stillPlaying`. With close_apps, those are stopped first (that copy only, refused on the owner's screen) and
     * `appsStopped` names them. Nothing without the helper (who plays cannot be read).
     */
    private suspend fun afterCancel(released: List<Pair<String, Int?>>, closeApps: Boolean): Map<String, JsonElement> {
        val h = PhoneServices.of(context).hub.shell.value ?: return mapOf("mediaChecked" to JsonPrimitive(false))
        fun playing(apps: List<Pair<String, Int?>>) =
            apps.filter { (pkg, user) -> runCatching { h.appPlaying(pkg, user ?: -1) }.getOrDefault(-1) == AgentAppClose.PLAYING }
        // One shared wait (a closed screen may take its player a moment to stop), not one per app: cancel answers in seconds.
        var loud = playing(released)
        if (loud.isNotEmpty()) { delay(CLOSE_MEDIA_WAIT_MS); loud = playing(loud) }
        if (!closeApps) return mapOf("stillPlaying" to AgentAppClose.windows(loud))
        val stopped = loud.filter { (pkg, user) ->
            forceStopIfNotReopened(h, pkg, user) == AgentAppClose.FORCE_STOP_DONE
        }
        if (stopped.isNotEmpty()) delay(CLOSE_MEDIA_POLL_MS)
        val still = playing(loud)
        runCatching { GadgetLink.log("link: cancel close_apps stopped=${stopped.size} still=${still.size}") }
        return mapOf("appsStopped" to AgentAppClose.windows(stopped - still.toSet()), "stillPlaying" to AgentAppClose.windows(still))
    }

    /** The apps held in the agent's windows for [owner]'s session, principal first. */
    private fun agentApps(owner: String): List<Pair<String, Int?>> =
        (sessions[owner]?.display as? AgentWindows<*>)?.held.orEmpty()

    /**
     * Build 61: volume and media through the AudioManager (see [PhoneAudio]). Same request_id contract as the actions: the
     * PENDING mark first (a repeated id answers `delivery_unknown`), the outcome after.
     */
    private suspend fun audio(owner: String, external: String, args: JsonObject, link: GadgetPhoneLease?): JsonObject {
        val plan = if (external == "phone_volume") PhoneAudio.volume(args) else PhoneAudio.media(args)
        if (plan is PhoneAudio.Plan.Invalid) return fail(plan.error)
        val request = requestId(args) ?: return fail("request_id_required")
        val key = digest(owner + "|" + request)
        if (!markOnce(key, external, PhoneAudio.audited(plan))) return fail("delivery_unknown")
        val result = if (plan is PhoneAudio.Plan.Search) playSearch(owner, plan, link) else withContext(Dispatchers.IO) {
            runCatching { phoneAudio.apply(plan) }.getOrElse { fail("audio_unavailable") }
        }
        runCatching { audit(key, "completed", if (result["ok"] == JsonPrimitive(true)) "ok" else "not_applied") }
        return result
    }

    /**
     * Build 64: plays what [PhoneAudio.Plan.Search.query] finds straight in the player's media session, through the helper
     * (shell may drive any app's session), with no screen at all: the owner's screen is never touched. The player is the app
     * asked for, else the one already in use ([PhoneMedia.target]), else the phone's default search player. A closed app
     * has no session yet: it is opened in the agent's own window (invisible to the owner), which makes one, and asked again.
     * Then the sessions are read until the player says what it plays, or that it refused (a logged-out app says so in its
     * own session): the answer names the app, the song and the artist, or the player's own error, never a bare "sent".
     */
    private suspend fun playSearch(owner: String, plan: PhoneAudio.Plan.Search, link: GadgetPhoneLease?): JsonObject {
        val helper = PhoneServices.of(context).hub.shell.value ?: return fail("helper_required")
        val before = withContext(Dispatchers.IO) { devicePortrait.sessions(helper) } ?: return fail("media_unavailable")
        val target = PhoneMedia.target(before, plan.packageName) ?: defaultSearchPlayer() ?: return fail("no_music_app")
        app.appAccess.current().denial(target)?.let { return gateDenied(it.code) }
        suspend fun send() = withContext(Dispatchers.IO) {
            runCatching { helper.mediaPlayFromSearch(target, plan.query) }.getOrDefault(PLAY_ERROR)
        }
        var sent = send()
        var opened = false
        if (sent == PLAY_NO_SESSION) {
            val open = call(owner, "phone_launch_app", buildJsonObject {
                put("package", target); put("request_id", UUID.randomUUID().toString())
            }, link)
            if (open["ok"] != JsonPrimitive(true)) return open
            opened = true
            val until = SystemClock.uptimeMillis() + MEDIA_SESSION_APPEAR_MS
            while (sent == PLAY_NO_SESSION && SystemClock.uptimeMillis() < until) {
                delay(MEDIA_POLL_MS)
                sent = send()
            }
        }
        when (sent) {
            PLAY_SENT -> Unit
            PLAY_NO_SESSION -> return fail("player_has_no_session", target)
            PLAY_NO_HELPER -> return fail("helper_required")
            else -> return fail("media_unavailable")
        }
        val previous = before.firstOrNull { it.packageName == target }
        val started = SystemClock.uptimeMillis()
        var outcome: PhoneMedia.Outcome
        while (true) {
            delay(MEDIA_POLL_MS)
            val elapsed = SystemClock.uptimeMillis() - started
            val after = withContext(Dispatchers.IO) { devicePortrait.sessions(helper) }.orEmpty()
            outcome = PhoneMedia.outcome(target, previous, after, settled = elapsed >= PLAY_SETTLE_MS)
            if (outcome !is PhoneMedia.Outcome.Pending || elapsed >= PLAY_CONFIRM_MS) break
        }
        val word = when (outcome) {
            is PhoneMedia.Outcome.Playing -> "playing"
            is PhoneMedia.Outcome.Failed -> outcome.code
            is PhoneMedia.Outcome.Pending -> "not_confirmed"
        }
        runCatching { GadgetLink.log("link: play_search $target -> $word" + if (opened) " (opened in agent window)" else "") }
        return buildJsonObject {
            put("ok", true); put("action", PhoneAudio.PLAY_SEARCH)
            put("package", target)
            devicePortrait.label(target)?.let { put("app", it) }
            put("playing", outcome is PhoneMedia.Outcome.Playing)
            when (outcome) {
                is PhoneMedia.Outcome.Playing -> {
                    put("state", outcome.session.state)
                    outcome.session.title?.let { put("title", it) }
                    outcome.session.artist?.let { put("artist", it) }
                }
                is PhoneMedia.Outcome.Failed -> {
                    put("state", "error")
                    outcome.message?.let { put("playerError", it) }
                }
                is PhoneMedia.Outcome.Pending -> put("state", outcome.state ?: "unknown")
            }
            if (opened) put("openedInAgentWindow", true)
        }
    }

    /** The phone's own player for a search, when no app has a media session yet: the first app that takes one. */
    private fun defaultSearchPlayer(): String? = runCatching {
        context.packageManager.queryIntentActivities(Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH), 0)
            .map { it.activityInfo.packageName }.firstOrNull { it != context.packageName }
    }.getOrNull()

    /**
     * Build 61: the two developer overlays through the helper's shell (see [TouchOverlays] for the fixed table). Without the
     * helper, or with a helper that died mid-call, nothing runs and the answer is `helper_required`. Audited and logged
     * with what was asked and the outcome only.
     */
    private suspend fun touchOverlays(owner: String, args: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        val helper = PhoneServices.of(context).hub.shell.value
        val result = TouchOverlays.run(args) { command ->
            val reply = helper?.let { runCatching { it.runCommand(command) }.getOrNull() }
            reply?.let { it.getInt("exitCode", -1) to it.getString("output").orEmpty() }
        }
        val asked = TouchOverlays.request(args)?.entries
            ?.joinToString(",") { "${it.key}=${if (it.value) 1 else 0}" }?.ifEmpty { "read" } ?: "invalid"
        val outcome = if (result["ok"] == JsonPrimitive(true)) "ok" else (result["error"] as? JsonPrimitive)?.contentOrNull ?: "failed"
        runCatching { audit(digest("overlays|$owner|${System.nanoTime()}"), "touch_overlays", "$asked;result=$outcome") }
        runCatching { GadgetLink.log("link: touch overlays $asked -> $outcome") }
        result
    }

    private fun audit(key: String, command: String, fields: String) {
        val line = key + "|" + System.currentTimeMillis() + "|" + command + "|" +
            fields.replace('\n', ' ').take(300) + "\n"
        journal.parentFile?.mkdirs()
        FileOutputStream(journal, true).use { stream ->
            stream.write(line.toByteArray(Charsets.UTF_8)); stream.fd.sync()
        }
    }

    private fun digest(s: String): String = MessageDigest.getInstance("SHA-256")
        .digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun uncertain(cause: String) = buildJsonObject {
        put("ok", false); put("error", "launch_timeout_unknown")
        put("cause", cause); put("executed", false)
        put("executionUnknown", true); put("retryable", false)
    }

    private fun surfaceRefusal(e: CommandException): JsonObject = DirectPhoneFailure.surfaceRefusal(e)

    private fun fail(code: String, cause: String? = null) = buildJsonObject {
        put("ok", false); put("error", code); put("executed", false)
        if (cause != null) put("cause", cause)
    }

    /**
     * A refused agent display, with the fixed-vocabulary facts the link's diagnostic line reads
     * (stage, which shell served, refusal kind, flag set tried). Extra fields only: the wire answer
     * stays `phone_unavailable` with the same cause word as before.
     */
    private fun displayCreateFailure(s: Session): JsonObject = buildJsonObject {
        put("ok", false); put("error", "phone_unavailable"); put("executed", false)
        put("cause", s.shell.createRefusal())
        put("stage", "create"); put("shell", "in_app")
        for ((key, value) in s.shell.createDiagnostics()) put(key, value)
    }

    /**
     * Names the stage of a failed opening on the agent screen (the helper launched it, so the shell is `helper` and the hands
     * are `completas`): `launch` when the start was refused, `arrive` when it never reached the screen.
     */
    private fun withLaunchDiagnostics(
        s: Session,
        target: DirectPhoneMainLaunch.Target,
        value: JsonObject,
    ): JsonObject {
        if (target != DirectPhoneMainLaunch.Target.Virtual) return value
        if (value["ok"] == JsonPrimitive(true)) return value
        val stage = when ((value["error"] as? JsonPrimitive)?.contentOrNull) {
            "launch_failed" -> "launch"
            "app_not_in_front" -> "arrive"
            else -> return value
        }
        return JsonObject(value + buildMap<String, JsonElement> {
            put("stage", JsonPrimitive(stage))
            put("shell", JsonPrimitive(if (s.main) "app" else "helper"))
            put("hands", JsonPrimitive(handsWord(s)))
            (if (s.main) "main" else s.display.current?.displayId?.let { s.shell.displayMode(it) })
                ?.let { put("display_mode", JsonPrimitive(it)) }
        })
    }

    /** A refusal of the local authorization, shaped like the ones the action executor reports for its own gates. */
    private fun gateDenied(code: String) = buildJsonObject {
        put("ok", false); put("error", code); put("gateDenied", true); put("executed", false)
    }

    /** The local authorization's verdict for an opening on the main screen; null for anything else or when allowed. */
    private fun mainLaunchDenial(name: String, args: JsonObject): String? {
        if (name != "phone_launch_app" || DirectPhoneMainLaunch.target(args) != DirectPhoneMainLaunch.Target.Main) return null
        return DirectPhoneMainLaunch.denial(
            stopped = FeatureFlags.get(context).quitRequested(),
            // Abertura na tela principal é feature só do gadget (os dois chamadores são do link):
            // quem manda é o GadgetPhoneAccess, nunca o McpSettings.
            remoteEnabled = true, // build 91
            writesEnabled = GadgetPhoneAccess.writesEnabled(context),
            access = app.appAccess.current(),
            packageName = (args["package"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
            ownPackage = context.packageName,
        )
    }

    /**
     * Build 64: moves [pkg]'s task from the agent's window it is held in to the phone's main screen (the same task, so a
     * login kept there is what the owner sees), and forgets it in the agent's windows. False when it is not the top task
     * of an agent window or the move is refused.
     */
    private fun handOverToMain(s: Session, pkg: String, userId: Int? = null, ownUser: Int = android.os.Process.myUid() / 100_000): Boolean {
        val shell = s.shell
        val display = runCatching { shell.displayOfPackage(pkg) }.getOrDefault(-1)
        if (display < 0 || display == android.view.Display.DEFAULT_DISPLAY) return false
        val task = runCatching { shell.topTaskId(display) }.getOrDefault(-1)
        if (task < 0 || runCatching { shell.packageOfTask(task) }.getOrNull() != pkg) return false
        // Build 88: só move a task da cópia pedida (aura u999), nunca a de outro user.
        if (!DirectPhoneMainLaunch.mayHandOver(userId,
                runCatching { shell.userOfTask(task) }.getOrDefault(-1), ownUser)) return false
        if (!runCatching { shell.moveTask(task, android.view.Display.DEFAULT_DISPLAY) }.getOrDefault(false)) return false
        (s.display as? AgentWindows<*>)?.forget(pkg)
        s.androidScreen()?.clearNeedsUser()
        handedOver.add(pkg)
        runCatching { GadgetLink.log("link: handed $pkg over to the main screen") }
        return true
    }

    /**
     * Opens [pkg] on the phone's main screen through the helper and only reports success once the app is really
     * visible there. A helper that predates this call answers with an error instead of the opening.
     */
    private suspend fun openOnMain(s: Session, pkg: String, userId: Int? = null): JsonObject = withContext(Dispatchers.IO) {
        val shell = s.shell
        val ownUser = android.os.Process.myUid() / 100_000
        val started = try {
            if (userId == null || userId == ownUser) shell.startAppOnMain(pkg) else shell.startAppOnMainInUser(pkg, userId)
        } catch (e: CancellationException) { throw e }
        catch (_: Throwable) { return@withContext fail("main_launch_unsupported") }
        // Build 64: the app is held in one of the agent's windows (a login kept there for the owner, see
        // AndroidScreen.parkPopup): the owner said yes, so that very task goes to their screen, as it is.
        // The hand-over moves the held task of the owner's own copy; another copy's task is never moved blind.
        val handedOver = started == ShellService.START_IN_USE_BY_OTHER && handOverToMain(s, pkg, userId, ownUser)
        if (started != ShellService.START_OK && !handedOver) return@withContext fail(DirectPhoneMainLaunch.startFailure(started))
        val user = userId ?: ownUser
        val deadline = SystemClock.uptimeMillis() + MAIN_VISIBLE_WAIT_MS
        while (!runCatching { shell.visibleOnMainScreen(pkg, user) }.getOrDefault(false)) {
            if (SystemClock.uptimeMillis() >= deadline) return@withContext fail("main_launch_not_visible",
                if (com.wangzan101.mika.cap.phone.shell.BackgroundLaunchTrace.suffix().isNotEmpty())
                    com.wangzan101.mika.core.shell.BackgroundSurvival.BACKGROUND_LAUNCH_TOKEN else null)
            delay(MAIN_VISIBLE_POLL_MS)
        }
        buildJsonObject { put("ok", true) }
    }

    companion object {
        /** Build 79: trechos de leitura mais velhos que isto não esperam a próxima ação pra virar linha. */
        const val STEP_TIMING_FRESH_MS = 5_000L
        /** The hands word of a session on the phone's own screen (build 58). */
        const val MAIN_HANDS = "principal"
        /** Build 67: the hands word before the agent's screen is made (it is made on first use). */
        const val PENDING_HANDS = "pendentes"
        /** The call argument naming the screen (build 60): absent or "agent" = the agent's window, "main" = the phone's. */
        const val SCREEN_ARG = "screen"
        const val SCREEN_MAIN = "main"
        /** Build 67: the fallback cause when an app left the app's own screen for the owner's by itself (see WindowEscape). */
        const val APP_LEFT_SCREEN_CAUSE = "app_left_screen"
        /**
         * Build 68 (the owner's choice, 05/12): the agent's window is the helper's trusted screen whenever the helper is up,
         * as in the old bridge. An app's own next screen is refused on the app's untrusted screen and lands on the owner's
         * (build 67); on the trusted one it stays. The cost: the trusted screen dies with its helper, and the apps on it close.
         */
        const val ALWAYS_TRUSTED_SCREEN = true
        /** Build 68: the helper's note of one opening, in the link's log (stages and exceptions of a copy's start). */
        const val NOTE_LOG_MAX = 2_000
        private const val MOVE_APPS_MAX = 8
        /** Review B, item 5: the app closed because the agent's window died with its helper; open it again. */
        const val APP_CLOSED_HELPER_LOST = "app_closed_helper_lost"
        /**
         * Build 60: how long an opening may take before its caller hears `start_app_timeout`. An opening in a new window
         * (make the screen, the helper takes it, the app starts, settles and draws) passed the old 10 s on the device;
         * 18 s still leaves the queue wait (8 s) inside the Muse's 30 s for phone.open_app.
         */
        const val LAUNCH_ANSWER_MS = 18_000L
        /** The longest the work of one opening may hold the session, past the answer (build 60). */
        const val LAUNCH_WORK_CAP_MS = 25_000L
        /** How many windows the agent keeps (build 60): the principal one in front and the rest held behind. */
        const val AGENT_WINDOWS = 5
        private const val TAG = "MikaDirectPhone"
        /** Longest a gadget command waits for the session or a free slot; shorter than every gadget command timeout. */
        internal const val GADGET_WAIT_MS = 8_000L

        /** How long a gadget call waits for the maintenance loop to build a session nothing is blocking. */
        private const val SESSION_BUILD_WAIT_MS = 1_200L
        /** The last blocker reported when a gadget command timed out waiting for its session. */
        const val SESSION_PENDING = "phone_session_pending"
        private const val KEYCODE_BACK = 4
        private const val MAIN_VISIBLE_WAIT_MS = 4_000L
        private const val MAIN_VISIBLE_POLL_MS = 250L
        private val READS = DirectPhoneScreenPolicy.reads
        /** Build 61: the phone's volume and media, never a key on a screen (see [PhoneAudio]). */
        private val AUDIO_TOOLS = setOf("phone_volume", "phone_media")

        /** Build 64: `stay` on an opening on the owner's screen (keep the app in front; see [MainScreenReturn]). */
        private const val STAY_ARG = "stay"
        /** The owner's previous app comes back this long after the Muse's last step on their screen. */
        private const val MAIN_RETURN_IDLE_MS = 25_000L

        /** Build 64: the app shows a screen only the owner handles, kept in the agent's window (AndroidScreen.parkPopup). */
        private const val APP_NEEDS_USER = "app_needs_user"

        /** How long a screen only the owner handles, kept in the agent's window, explains failed reads (build 64). */
        private const val NEEDS_USER_REPORT_MS = 120_000L

        /** IMikaShell.mediaPlayFromSearch answers (build 64). */
        private const val PLAY_SENT = 0
        private const val PLAY_NO_SESSION = 1
        private const val PLAY_NO_HELPER = 2
        private const val PLAY_ERROR = 3
        /** How often the sessions are read while waiting for a player (build 64). */
        private const val MEDIA_POLL_MS = 300L
        /** How long a player just opened in the agent's window gets to publish its session. */
        private const val MEDIA_SESSION_APPEAR_MS = 5_000L
        /** After this, the same song still playing counts as the answer (the app had time to switch). */
        private const val PLAY_SETTLE_MS = 3_000L
        /** The longest a play_search waits for the player to say what it plays. */
        private const val PLAY_CONFIRM_MS = 7_000L
        /** Build 74: how long a closed app gets to stop playing before it counts as still playing, and how often it is read. */
        private const val CLOSE_MEDIA_WAIT_MS = 1_500L
        private const val CLOSE_MEDIA_POLL_MS = 250L
        /** Build 74: phone.cancel's option to stop the apps of the released windows that still play. */
        const val CLOSE_APPS_ARG = "close_apps"
        private val ACTIONS = mapOf(
            "phone_launch_app" to "phone_launch_app",
            "phone_tap" to "phone_tap",
            "phone_type" to "phone_type_text",
            "phone_scroll" to "phone_scroll",
            "phone_swipe" to "phone_swipe",
            "phone_gesture" to "phone_gesture",
            "phone_key" to "phone_press_key",
            "phone_volume" to "phone_press_key",
            "phone_media" to "phone_press_key",
            "phone_back" to "phone_back",
        )
    }
}

/**
 * Build 80 (FAILED nunca mudo): as traduções e linhas de falha do host, puras e testáveis sem Android.
 * Motivo só de código fixo ou de tipo de exceção, sanitizado por [DelegationLog]; texto de tela,
 * argumento, token ou e-mail nunca entra — sem código utilizável, a linha diz `sem_motivo_registrado`.
 */
internal object DirectPhoneFailure {
    private val SAFE_CODE = Regex("[a-z][a-z0-9_]{0,39}")
    private val OPERATION_FAILED = Regex("operation_failed:[A-Z][A-Za-z0-9]{0,63}")

    /** Sucessos de um batch: o passo que falhou não conta como completed. */
    fun batchCompleted(results: List<JsonObject>): Int =
        results.count { it["ok"] == JsonPrimitive(true) }

    /** `link: etapa=<etapa> motivo=<código fixo ou sem_motivo_registrado>` (+ completed quando o resultado traz). */
    fun line(etapa: String, result: JsonObject): String {
        // Um batch que parou num passo traz o erro dentro de results, não no topo.
        val failedStep = ((result["results"] as? JsonArray)?.lastOrNull() as? JsonObject)
            ?.takeIf { it["ok"] != JsonPrimitive(true) }
        val source = failedStep ?: result
        val error = (source["error"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: (result["error"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val cause = (source["cause"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: (result["cause"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val motivo = (error?.takeIf { SAFE_CODE.matches(it) || OPERATION_FAILED.matches(it) }
            ?: cause?.takeIf { SAFE_CODE.matches(it) })
            ?.let { DelegationLog.safe(it) }?.takeIf { it.isNotBlank() } ?: "sem_motivo_registrado"
        val completed = (result["completed"] as? JsonPrimitive)?.content?.toIntOrNull()
        return "link: etapa=${etapa.takeIf { SAFE_CODE.matches(it) } ?: "desconhecida"} motivo=$motivo" +
            (completed?.let { " completed=$it" } ?: "")
    }

    /**
     * Exceção que escapou de uma etapa: etapa + classe, antes da resposta de falha.
     * Crítico B4: o motivo é SÓ a classe — exceptionSummary levaria a mensagem (que pode ecoar
     * tela, argumento ou token) pra linha nova, mesmo sanitizada.
     */
    fun threwLine(etapa: String, name: String, e: Throwable): String {
        val cls = e.javaClass.simpleName.ifBlank { "Throwable" }
        return "link: $name etapa=$etapa threw $cls motivo=$cls"
    }

    /** Retries internos do stale-de-prova (B1), além da tentativa inicial. */
    const val MAX_PROOF_RETRIES = 2

    /**
     * Build 80 (crítico B1): o stale da prova pré-gesto, distinguível e comprovadamente
     * não-executado (`error=stale_snapshot` + `executed=false`, ver ScreenContext). Qualquer
     * outro stale/falha — ou stale sem a prova de não-execução — não é isto.
     */
    fun isProofStale(result: JsonObject): Boolean =
        result["ok"] != JsonPrimitive(true) &&
            (result["error"] as? JsonPrimitive)?.takeIf { it.isString }?.content == "stale_snapshot" &&
            result["executed"] == JsonPrimitive(false)

    /**
     * Se o host pode repetir a ação por dentro depois de um stale-de-prova: limitado a
     * [MAX_PROOF_RETRIES] e nunca com token de aprovação apresentado — o token é de uso único
     * e a primeira tentativa já pode tê-lo consumido no juiz; repetir recusaria no gate ou,
     * pior, gastaria uma aprovação que não foi dada pra segunda tentativa. Sem token, cada
     * retry refaz superfície + bind + juiz antes do gesto, com journal próprio por tentativa.
     */
    fun canRetryProofStale(result: JsonObject, attempt: Int, approvalPresented: Boolean): Boolean =
        isProofStale(result) && attempt < MAX_PROOF_RETRIES && !approvalPresented

    /**
     * A recusa da checagem de superfície traduzida pro vocabulário do host. Build 80: `window_check_failed`
     * (a janela não pôde ser conferida) sobrevive com o próprio nome em vez de virar `surface_check_failed`.
     */
    fun surfaceRefusal(e: CommandException): JsonObject = when {
        e.detail == DirectPhoneReads.WINDOW_CHECK_FAILED -> fail(DirectPhoneReads.WINDOW_CHECK_FAILED)
        e.code == ErrorCode.APP_IN_USE_BY_USER -> fail("app_in_use_by_user")
        e.code == ErrorCode.STALE_SNAPSHOT -> buildJsonObject {
            put("ok", false); put("error", "stale_snapshot"); put("executed", false)
            e.detail?.removePrefix("retries_")?.toIntOrNull()?.takeIf { it > 0 }?.let { put("staleRetries", it) }
        }
        e.code == ErrorCode.LOCAL_GATE_DENIED -> buildJsonObject {
            put("ok", false); put("error", e.detail ?: "needs_user"); put("gateDenied", true)
        }
        e.code == ErrorCode.UNAVAILABLE -> fail("phone_unavailable")
        else -> fail("surface_check_failed")
    }

    private fun fail(code: String) = buildJsonObject {
        put("ok", false); put("error", code); put("executed", false)
    }
}

/** Build 90: screen=main OR target=main (open_app vocabulary) both mean the phone's own screen. */
internal fun mainScreenRequested(args: JsonObject): Boolean =
    (args[AndroidDirectPhoneHost.SCREEN_ARG] as? JsonPrimitive)?.contentOrNull?.lowercase() == AndroidDirectPhoneHost.SCREEN_MAIN ||
        (args["target"] as? JsonPrimitive)?.contentOrNull?.lowercase() == AndroidDirectPhoneHost.SCREEN_MAIN
