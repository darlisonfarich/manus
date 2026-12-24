package com.wangzan101.mika.gadget

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Path
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import com.darlisonfarich.gadgetlink.commands.CommandException
import com.darlisonfarich.gadgetlink.commands.CommandResult
import com.darlisonfarich.gadgetlink.commands.ErrorCode
import com.darlisonfarich.gadgetlink.commands.MacroDevice
import com.darlisonfarich.gadgetlink.commands.NowPlaying
import com.darlisonfarich.gadgetlink.commands.PhoneGroupA
import com.wangzan101.mika.cap.phone.a11y.launchableApps
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.PhoneServices
import com.wangzan101.mika.cap.phone.a11y.AndroidScreen
import com.wangzan101.mika.cap.phone.a11y.MainScreenCapture
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.a11y.ScreenReader
import com.wangzan101.mika.core.device.toJson
import com.wangzan101.mika.core.safety.gate.ChatApprovalTokens
import com.darlisonfarich.gadgetlink.commands.GadgetVirtualLeak
import com.darlisonfarich.gadgetlink.commands.PhoneCatalog
import com.wangzan101.mika.cap.phone.display.AgentDisplay
import com.wangzan101.mika.cap.phone.display.LazyAgentDisplay
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import com.wangzan101.mika.shell.IMikaShell
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Adaptador phone fino do Gadget Link sobre as APIs do candidato (migração 2026-12-22).
 *
 * Uma instância por processo ([of]): guarda UMA tela virtual do link (AndroidScreen +
 * LazyAgentDisplay criados na primeira abertura de app, como nas tarefas) e serializa
 * as operações de tela com um mutex — dois comandos nunca tocam na mesma tela ao mesmo
 * tempo. Volume/status/now_playing não passam pelo mutex (imediatos, sem tela).
 *
 * Superfície fechada de propósito: status/árvore/print/abrir/tocar/volume/mídia, o grupo A
 * (cancel/close_app/list_apps/press_back/press_key/print_app/type_text/scroll/swipe/gesture) e o
 * [MacroDevice] interno da phone.macro. Nada de SMS, contatos, saúde ou chamadas —
 * nem aqui nem no catálogo. Toda operação reconfere o portão local ([checkAccess]):
 * quitRequested, link desligado, controle/escrita desligados = recusa fail-closed,
 * inclusive a cada passo da macro.
 */
class GadgetPhoneHost private constructor(private val app: Context) {

    private val screenMutex = Mutex()
    @Volatile private var virtual: AndroidScreen? = null
    @Volatile private var virtualShell: IMikaShell? = null
    @Volatile private var virtualA11y: ScreenAccessibility? = null

    // ------------------------------------------------------------------ portão

    /** Recusa fail-closed; chamada na entrada de cada operação e a cada passo da macro. */
    fun checkAccess(writes: Boolean) {
        if (GadgetPhoneAccess.quitRequested(app)) deny("app stopped (quit requested)")
        if (!GadgetLink.linkEnabled(app)) deny("link disabled")
        if (!GadgetPhoneAccess.controlEnabled(app)) deny("phone control disabled")
        if (writes && !GadgetPhoneAccess.writesEnabled(app)) deny("phone writes disabled")
    }

    private fun deny(detail: String): Nothing = throw CommandException(ErrorCode.LOCAL_GATE_DENIED, detail)
    private fun unavailable(detail: String): Nothing = throw CommandException(ErrorCode.UNAVAILABLE, detail)
    private fun bad(detail: String): Nothing = throw CommandException(ErrorCode.EXECUTOR_ERROR, detail)

    // ------------------------------------------------------------------ estado

    fun status(): JsonObject {
        checkAccess(writes = false)
        val phone = PhoneServices.of(app)
        val a11y = ScreenAccessibility.instance.value
        val screen = virtual
        val main = a11y?.let { runCatching { MainScreenCapture.read(it) }.getOrNull() }
        val power = app.getSystemService(PowerManager::class.java)
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        return buildJsonObject {
            put("ok", true)
            put("linkEnabled", GadgetLink.linkEnabled(app))
            put("controlEnabled", GadgetPhoneAccess.controlEnabled(app))
            put("writesEnabled", GadgetPhoneAccess.writesEnabled(app))
            put("quitRequested", GadgetPhoneAccess.quitRequested(app))
            put("accessibility", a11y != null)
            put("helper", phone.hub.shell.value != null)
            put("screenOn", power?.isInteractive ?: false)
            put("locked", keyguard?.isKeyguardLocked ?: false)
            put("virtualDisplay", screen?.hasDisplay ?: false)
            screen?.takeIf { it.hasDisplay }?.let { put("virtualDisplayId", it.displayId) }
            screen?.targetPackage?.let { put("virtualApp", it) }
            main?.topPackage?.let { put("mainApp", it) }
            put("volume", volumeLevel().second)
            val busy = taskBusy()
            put("busy", busy)
            put("launchInFlight", screenMutex.isLocked)
            putJsonObject("contention") {
                put("busy", busy)
                put("launchInFlight", screenMutex.isLocked)
                put("virtualDisplay", screen?.hasDisplay ?: false)
            }
            putJsonObject("device") {
                put("interactive", power?.isInteractive ?: false)
                put("keyguard_showing", keyguard?.isKeyguardLocked ?: false)
                put("device_locked", keyguard?.isDeviceLocked ?: false)
                put("helper_available", phone.hub.shell.value != null)
                put("screenOn", power?.isInteractive ?: false)
                put("locked", keyguard?.isKeyguardLocked ?: false)
                main?.topPackage?.let { put("mainApp", it) }
                screen?.targetPackage?.let { put("virtualApp", it) }
            }
        }
    }

    fun deviceState(): JsonObject {
        checkAccess(writes = false)
        val mika = app as? MikaApp ?: unavailable("device_unavailable")
        val result = runBlocking { mika.deviceAccess.access.state() }
        return buildJsonObject {
            put("ok", result.status == "state")
            result.toJson().forEach { (k, v) -> put(k, v) }
        }
    }

    fun issueApproval(params: JsonObject): JsonObject {
        checkAccess(writes = true)
        val external = str(params, "tool") ?: bad("invalid_tool")
        val internal = PhoneCatalog.MIKA[external] ?: PhoneCatalog.MIKA.entries.firstOrNull { it.value == external }?.value
            ?: bad("invalid_tool")
        if (internal.contains("pay", ignoreCase = true) || external.contains("pay", ignoreCase = true)) {
            deny("payment_never_approved")
        }
        val raw = params["arguments"] as? JsonObject ?: bad("invalid_arguments")
        val binding = JsonObject(raw.filterKeys { it != "request_id" && it != "approval_token" && it != "screen" && it != "target" })
        val token = approvalStore.tokens.issue("gadgetlink", internal, binding, "direct")
        return buildJsonObject {
            put("ok", true); put("token", token); put("tool", external)
            put("expiresInMs", ChatApprovalTokens.DEFAULT_TTL_MS)
        }
    }

    private val approvalStore by lazy { ChatApprovalTokenStore(File(app.filesDir, "gadgetlink")) }

    private fun consumeApprovalIfPresent(command: String, params: JsonObject) {
        val token = str(params, "approval_token") ?: return
        val internal = PhoneCatalog.MIKA[command] ?: command
        val binding = JsonObject(params.filterKeys { it != "request_id" && it != "approval_token" && it != "screen" && it != "target" })
        when (approvalStore.tokens.consume(token, "gadgetlink", internal, binding, "direct")) {
            ChatApprovalTokens.Result.Approved -> Unit
            ChatApprovalTokens.Result.Expired -> deny("approval_expired")
            ChatApprovalTokens.Result.Replay -> deny("approval_replay")
            ChatApprovalTokens.Result.Mismatch -> deny("approval_mismatch")
            ChatApprovalTokens.Result.Invalid -> deny("approval_invalid")
        }
    }

    private fun taskBusy(): Boolean {
        val mika = app as? MikaApp ?: return false
        return runCatching {
            mika.remoteTasks.list(50).any { task ->
                val state = task.state
                state != null && state !is com.wangzan101.mika.core.agent.TaskState.Terminal &&
                    state !is com.wangzan101.mika.core.agent.TaskState.Idle
            }
        }.getOrDefault(false)
    }

    // ------------------------------------------------------------------ leitura

    /** Árvore da tela pedida ("virtual"/"agent" ou "main"), no formato que a macro lê. */
    suspend fun tree(screenName: String, full: Boolean): JsonObject = screenMutex.withLock {
        checkAccess(writes = false)
        when (screenName) {
            "main" -> mainTree(full)
            "virtual", "agent" -> virtualTree(full)
            else -> bad("screen must be virtual or main")
        }
    }

    private suspend fun virtualTree(full: Boolean): JsonObject {
        val screen = virtual?.takeIf { it.hasDisplay } ?: unavailable("no_virtual_display")
        val snap = screen.snapshot()
        if (snap.protected) deny("protected_screen")
        return snapshotJson("virtual", snap, full)
    }

    private fun mainTree(full: Boolean): JsonObject {
        val a11y = ScreenAccessibility.instance.value ?: unavailable("accessibility_off")
        val read = MainScreenCapture.read(a11y) ?: unavailable("main_tree_unavailable")
        if (read.passwordField) deny("protected_screen")
        val m = app.resources.displayMetrics
        val snap = MainScreenCapture.snapshot(read, m.widthPixels, m.heightPixels)
        return snapshotJson("main", snap, full)
    }

    private fun snapshotJson(screenName: String, snap: ScreenSnapshot, full: Boolean): JsonObject = buildJsonObject {
        put("ok", true)
        put("screen", screenName)
        put("snapshotId", snap.snapshotId)
        snap.packageName?.let { put("currentApp", it); put("package", it) }
        put("hasWindow", snap.hasWindow)
        put("screenChangedDuringRead", snap.changedDuringRead)
        snap.captureError?.let { put("captureError", it) }
        snap.opened?.let { put("opened", it.toJson()) }
        putJsonObject("viewport") { put("width", snap.width); put("height", snap.height) }
        putJsonArray("elements") {
            for (e in snap.elements.take(MAX_ELEMENTS)) add(elementJson(e, full))
        }
        if (snap.elements.size > MAX_ELEMENTS) put("elementsTruncated", snap.elements.size)
    }

    private fun elementJson(e: UiElement, full: Boolean): JsonObject = buildJsonObject {
        put("ref", e.ref)
        put("role", e.role)
        // Campo secreto nunca entrega o conteúdo; o nome vira vazio e secret=true avisa.
        put("name", if (e.secret) "" else e.name.take(MAX_NAME))
        e.resourceId?.let { put("resourceId", it) }
        putJsonArray("bounds") { e.bounds.forEach { add(JsonPrimitive(it)) } }
        putJsonObject("center") {
            put("x", e.bounds.getOrNull(0)?.let { l -> e.bounds.getOrNull(2)?.let { r -> (l + r) / 2 } } ?: 0)
            put("y", e.bounds.getOrNull(1)?.let { t -> e.bounds.getOrNull(3)?.let { b -> (t + b) / 2 } } ?: 0)
        }
        put("clickable", e.clickable); put("editable", e.editable); put("scrollable", e.scrollable)
        put("focused", e.focused); put("secret", e.secret)
        put("actionable", (e.clickable || e.editable) && "disabled" !in e.states)
        if (e.states.isNotEmpty()) putJsonArray("states") { e.states.forEach { add(JsonPrimitive(it)) } }
        if (full) {
            e.placeholder?.let { put("placeholder", it.take(MAX_NAME)) }
            put("hint", e.hint); put("searchField", e.searchField); put("longClickable", e.longClickable)
        }
    }

    /** Print JPEG (base64) da tela pedida, sempre abaixo do teto do fio. */
    suspend fun screenshot(screenName: String): JsonObject = screenMutex.withLock {
        checkAccess(writes = false)
        val (jpeg, pkg) = when (screenName) {
            "main" -> mainShot()
            "virtual", "agent" -> virtualShot()
            else -> bad("screen must be virtual or main")
        }
        buildJsonObject {
            put("ok", true); put("screen", screenName)
            pkg?.let { put("package", it) }
            put("mimeType", "image/jpeg")
            put("data", Base64.getEncoder().encodeToString(jpeg))
            put("sizeBytes", jpeg.size)
        }
    }

    private suspend fun virtualShot(): Pair<ByteArray, String?> {
        val screen = virtual?.takeIf { it.hasDisplay } ?: unavailable("no_virtual_display")
        val snap = screen.peek()
        if (snap.protected) deny("protected_screen")
        val png = screen.screenshotPng() ?: unavailable("screenshot_unavailable")
        val bmp = BitmapFactory.decodeByteArray(png, 0, png.size) ?: unavailable("screenshot_decode_failed")
        try {
            return jpegUnder(bmp) to snap.packageName
        } finally {
            bmp.recycle()
        }
    }

    private suspend fun mainShot(): Pair<ByteArray, String?> {
        val a11y = ScreenAccessibility.instance.value ?: unavailable("accessibility_off")
        val (shot, read) = MainScreenCapture.shoot(a11y)
        if (read?.passwordField == true) {
            (shot as? ScreenAccessibility.MainShot.Ok)?.bitmap?.recycle()
            deny("protected_screen")
        }
        return when (shot) {
            is ScreenAccessibility.MainShot.Ok -> try {
                jpegUnder(shot.bitmap) to read?.topPackage
            } finally {
                shot.bitmap.recycle()
            }
            ScreenAccessibility.MainShot.Secure -> deny("protected_screen")
            is ScreenAccessibility.MainShot.Failed -> unavailable("screenshot_unavailable")
        }
    }

    /** JPEG com qualidade/escala decrescentes até caber em [MAX_JPEG_BYTES]. */
    private fun jpegUnder(source: Bitmap): ByteArray {
        var bmp = source
        var owned: Bitmap? = null
        try {
            repeat(6) {
                for (quality in intArrayOf(82, 68, 54, 40)) {
                    val out = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    if (out.size() <= MAX_JPEG_BYTES) return out.toByteArray()
                }
                val scaled = Bitmap.createScaledBitmap(bmp, (bmp.width * 3 / 4).coerceAtLeast(1),
                    (bmp.height * 3 / 4).coerceAtLeast(1), true)
                owned?.recycle(); owned = scaled; bmp = scaled
            }
            unavailable("screenshot_too_large")
        } finally {
            owned?.recycle()
        }
    }

    // ------------------------------------------------------------------ ações

    suspend fun openApp(pkg: String, cold: Boolean, target: String): JsonObject = screenMutex.withLock {
        checkAccess(writes = true)
        if (!PACKAGE.matches(pkg)) bad("invalid_package")
        when (target) {
            "main" -> {
                val intent = app.packageManager.getLaunchIntentForPackage(pkg)
                    ?: unavailable("app_not_launchable")
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { app.startActivity(intent) }.getOrElse { unavailable("open_failed") }
                buildJsonObject { put("ok", true); put("package", pkg); put("target", "main"); put("launched", true) }
            }
            "virtual", "agent" -> {
                val recentsBefore = recentsHas(pkg)
                val result = virtualScreen().openApp(pkg, cold)
                if (result is ActionResult.Ok && leakedToOwner(pkg, recentsBefore)) {
                    unavailable("virtual_launch_leaked_to_main")
                }
                actionJson(result, pkg, "virtual")
            }
            else -> bad("target must be virtual or main")
        }
    }

    suspend fun tap(params: JsonObject): JsonObject = screenMutex.withLock {
        checkAccess(writes = true)
        val screenName = PhoneGroupA.screenOf(params) ?: bad("screen must be virtual or main")
        val clicks = (int(params, "clicks") ?: 1).coerceIn(1, 2)
        val ref = str(params, "ref"); val snapshotId = str(params, "snapshotId")
        val x = int(params, "x"); val y = int(params, "y")
        when (screenName) {
            "main" -> {
                if (ref != null) bad("ref_main_unsupported")
                if (x == null || y == null) bad("x and y are required")
                val a11y = ScreenAccessibility.instance.value ?: unavailable("accessibility_off")
                val m = app.resources.displayMetrics
                val ok = a11y.taps(Display.DEFAULT_DISPLAY, px(x, m.widthPixels).toFloat(),
                    px(y, m.heightPixels).toFloat(), clicks, TAP_HOLD_MS, TAP_GAP_MS)
                if (!ok) unavailable("tap_failed")
                buildJsonObject { put("ok", true); put("screen", "main"); put("x", x); put("y", y); put("clicks", clicks) }
            }
            "virtual", "agent" -> {
                val screen = virtual?.takeIf { it.hasDisplay } ?: unavailable("no_virtual_display")
                val result = when {
                    ref != null && snapshotId != null ->
                        if (clicks == 2) screen.doubleTapRef(ref, snapshotId) else screen.tapRef(ref, snapshotId)
                    x != null && y != null -> {
                        val snap = screen.peek()
                        val pxX = px(x.coerceIn(0, 999), snap.width); val pxY = px(y.coerceIn(0, 999), snap.height)
                        if (clicks == 2) screen.doubleTapXY(pxX, pxY) else screen.tapXY(pxX, pxY)
                    }
                    else -> bad("ref+snapshotId or x+y are required")
                }
                actionJson(result, null, "virtual")
            }
            else -> bad("screen must be virtual or main")
        }
    }

    /** Volume de mídia: nível 0–100 direto, ou um passo (up/down/mute); sempre com read-back. */
    fun volume(level: Int?, direction: String?): JsonObject {
        checkAccess(writes = level != null || direction != null)
        val audio = app.getSystemService(AudioManager::class.java) ?: unavailable("audio_unavailable")
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        when {
            level != null && direction != null -> bad("give exactly one of level or direction")
            level != null -> audio.setStreamVolume(AudioManager.STREAM_MUSIC,
                (level.coerceIn(0, 100) * max / 100.0).roundToInt().coerceIn(0, max), 0)
            direction == "up" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
            direction == "down" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
            direction == "mute" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
            direction != null -> bad("direction must be up, down or mute")
        }
        val (raw, percent) = volumeLevel()
        return buildJsonObject {
            put("ok", true); put("level", percent); put("rawLevel", raw); put("maxLevel", max)
            put("muted", audio.isStreamMute(AudioManager.STREAM_MUSIC))
        }
    }

    private fun volumeLevel(): Pair<Int, Int> {
        val audio = app.getSystemService(AudioManager::class.java) ?: return 0 to 0
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val raw = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        return raw to (raw * 100.0 / max).roundToInt().coerceIn(0, 100)
    }

    /** Tecla de mídia no player ativo (AudioManager, sem abrir app nenhum). */
    fun media(action: String): JsonObject {
        checkAccess(writes = true)
        val key = when (action) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> bad("unknown media action")
        }
        val audio = app.getSystemService(AudioManager::class.java) ?: unavailable("audio_unavailable")
        val now = SystemClock.uptimeMillis()
        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, key, 0))
        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, key, 0))
        return buildJsonObject { put("ok", true); put("action", action) }
    }

    /**
     * O que está tocando: sessões de mídia do sistema quando acessíveis; sem acesso
     * (SecurityException sem listener de notificações), o player visível na tela
     * virtual pela árvore. Sem fonte nenhuma, recusa — nunca inventa state=none.
     */
    fun nowPlaying(): NowPlaying.Reading {
        checkAccess(writes = false)
        var sessionsReadable = false
        val sessions = runCatching {
            val manager = app.getSystemService(MediaSessionManager::class.java)
            val list = manager?.getActiveSessions(null).orEmpty()
            sessionsReadable = true
            list.mapIndexed { index, controller ->
                val state = controller.playbackState
                val meta = controller.metadata
                NowPlaying.Session(
                    pkg = controller.packageName,
                    state = NowPlaying.stateOf(state?.state ?: PlaybackState.STATE_NONE),
                    positionMs = state?.position?.takeIf { it >= 0 },
                    durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 },
                    updatedAtMs = state?.lastPositionUpdateTime ?: 0L,
                    speed = state?.playbackSpeed ?: 1f,
                    title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE),
                    artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                        ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                    appLabel = appLabel(controller.packageName),
                    index = index,
                )
            }
        }.getOrDefault(emptyList())
        val agentPackages = setOfNotNull(virtual?.targetPackage)
        NowPlaying.select(sessions, agentPackages)?.let {
            return NowPlaying.Reading.fromSession(it, SystemClock.elapsedRealtime())
        }
        // Fallback: player visível na janela do agente, lido da árvore já checada.
        val tree = runCatching { runBlocking { tree("virtual", full = false) } }.getOrNull()
        if (tree != null) {
            val elements = (tree["elements"] as? JsonArray).orEmpty().mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                val bounds = (o["bounds"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
                NowPlaying.A11yElement(
                    role = str(o, "role").orEmpty(), name = str(o, "name").orEmpty(),
                    left = bounds?.getOrNull(0) ?: 0, top = bounds?.getOrNull(1) ?: 0,
                    right = bounds?.getOrNull(2) ?: 0, bottom = bounds?.getOrNull(3) ?: 0,
                    clickable = (o["clickable"] as? JsonPrimitive)?.booleanOrNull == true,
                )
            }
            val pkg = str(tree, "currentApp")
            NowPlaying.parseAccessibility(elements, pkg, pkg?.let(::appLabel))?.let { return it }
        }
        if (sessionsReadable) return NowPlaying.Reading.none("no_media_session")
        unavailable("now_playing_unavailable")
    }

    private fun appLabel(pkg: String): String? = runCatching {
        val pm = app.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrNull()?.takeIf { it.isNotBlank() }

    // ------------------------------------------------------------------ grupo A (sessão/apps)

    /** Ação avulsa do grupo A pelo mesmo caminho interno da macro (gate reconferido). */
    suspend fun act(command: String, params: JsonObject): JsonObject {
        checkAccess(writes = command != "phone.list_apps" && command != "phone.cancel")
        consumeApprovalIfPresent(command, params)
        return macroAct(command, params)
    }

    /** Encerra a sessão do link: libera o display virtual e esquece a tela. Idempotente. */
    suspend fun cancel(): JsonObject = screenMutex.withLock {
        checkAccess(writes = false)
        val screen = virtual
        val had = screen?.hasDisplay == true
        val pkg = screen?.targetPackage
        runCatching { screen?.display?.current?.release() }
        virtual = null; virtualShell = null; virtualA11y = null
        buildJsonObject {
            put("ok", true); put("cancelled", true); put("hadVirtualDisplay", had)
            pkg?.let { put("package", it) }
        }
    }

    /** Apps lançáveis (pacote+rótulo), filtro opcional; só leitura, sem helper/a11y. */
    fun listApps(params: JsonObject): JsonObject {
        checkAccess(writes = false)
        val query = str(params, "query")
        if (query != null && query.length > 100) bad("query_too_long")
        val limit = (int(params, "limit") ?: 500).also { if (it !in 1..1000) bad("limit_out_of_range") }
        val all = launchableApps(app.packageManager, app.packageName)
            .filter { (pkg, label) -> PhoneGroupA.appMatches(pkg, label, query) }
        return buildJsonObject {
            put("ok", true); put("count", minOf(all.size, limit)); put("total", all.size)
            putJsonArray("apps") {
                all.take(limit).forEach { (pkg, label) ->
                    add(buildJsonObject { put("package", pkg); put("label", label.take(MAX_NAME)) })
                }
            }
        }
    }

    // ------------------------------------------------- grupo B: sistema/mídia

    /**
     * Print de um app: com package, abre na virtual (user=999 = clone declarado, via
     * openAppCopy) e fotografa; sem package, fotografa a virtual atual. target=main
     * abre/fotografa a tela do dono só quando pedido explicitamente.
     */
    suspend fun printApp(params: JsonObject): JsonObject {
        checkAccess(writes = true)
        val target = PhoneGroupA.screenOf(params) ?: bad("screen must be virtual or main")
        val pkg = str(params, "package")
        val user = int(params, "user")
        if (!PhoneGroupA.validUser(user)) bad("user_out_of_range")
        if (pkg != null) {
            if (!PhoneGroupA.validPackage(pkg)) bad("invalid_package")
            val cold = (params["cold"] as? JsonPrimitive)?.booleanOrNull ?: false
            if (target == "main") {
                if (user != null) bad("user_main_unsupported")
                openApp(pkg, cold, "main")
            } else if (user != null) {
                screenMutex.withLock {
                    checkAccess(writes = true)
                    val recentsBefore = recentsHas(pkg, user)
                    val result = virtualScreen().openAppCopy(pkg, user, cold)
                    if (result is ActionResult.Ok && leakedToOwner(pkg, recentsBefore, user)) {
                        unavailable("virtual_launch_leaked_to_main")
                    }
                    actionJson(result, pkg, "virtual")
                }
            } else openApp(pkg, cold, "virtual")
        } else if (user != null) bad("user_requires_package")
        val shot = screenshot(target)
        return buildJsonObject {
            shot.forEach { (k, v) -> put(k, v) }
            pkg?.let { put("requestedPackage", it) }
            user?.let { put("user", it); put("clone", it == 999) }
        }
    }

    /** Gesto multiponto (1–2 dedos) validado pelo PhoneGroupA; virtual padrão. */
    private suspend fun multipointGesture(params: JsonObject): JsonObject = screenMutex.withLock {
        val target = PhoneGroupA.screenOf(params) ?: bad("screen must be virtual or main")
        val paths = PhoneGroupA.gesturePaths(params) ?: bad("invalid_gesture_paths")
        val duration = PhoneGroupA.durationMs(params) ?: bad("duration_out_of_range")
        when (target) {
            "main" -> {
                val a11y = ScreenAccessibility.instance.value ?: unavailable("accessibility_off")
                val m = app.resources.displayMetrics
                val androidPaths = paths.map { points ->
                    Path().apply {
                        points.forEachIndexed { i, (x, y) ->
                            val fx = px(x, m.widthPixels).toFloat(); val fy = px(y, m.heightPixels).toFloat()
                            if (i == 0) moveTo(fx, fy) else lineTo(fx, fy)
                        }
                    }
                }
                if (!a11y.gesture(Display.DEFAULT_DISPLAY, androidPaths, duration)) unavailable("gesture_failed")
                buildJsonObject { put("ok", true); put("screen", "main"); put("fingers", paths.size) }
            }
            else -> {
                val screen = virtual?.takeIf { it.hasDisplay } ?: unavailable("no_virtual_display")
                val snap = screen.peek()
                if (snap.protected) deny("protected_screen")
                val pxPaths = paths.map { points -> points.map { (x, y) -> px(x, snap.width) to px(y, snap.height) } }
                actionJson(screen.gesture(pxPaths, duration), null, "virtual")
            }
        }
    }

    /**
     * phone.touch_overlays: só show_touches/pointer_location (settings system), via ajudante,
     * com read-back. Nenhuma outra setting é alcançável — nomes são constantes, nunca entrada.
     */
    fun touchOverlays(showTouches: Boolean?, pointerLocation: Boolean?): JsonObject {
        checkAccess(writes = showTouches != null || pointerLocation != null)
        val shell = PhoneServices.of(app).hub.shell.value ?: unavailable("helper_required")
        fun setting(name: String, value: Boolean?): Boolean {
            if (value != null) {
                val r = runCatching { shell.runCommand("settings put system $name ${if (value) 1 else 0}") }
                    .getOrElse { unavailable("touch_overlays_failed") }
                if (r.getInt("exitCode", -1) != 0) unavailable("touch_overlays_failed")
            }
            val r = runCatching { shell.runCommand("settings get system $name") }
                .getOrElse { unavailable("touch_overlays_failed") }
            if (r.getInt("exitCode", -1) != 0) unavailable("touch_overlays_failed")
            return r.getString("output")?.trim() == "1"
        }
        return buildJsonObject {
            put("ok", true)
            put("show_touches", setting("show_touches", showTouches))
            put("pointer_location", setting("pointer_location", pointerLocation))
        }
    }

    /**
     * Um frame JPEG da tela virtual p/ o stream (lado curto <=540). Null = pular frame
     * (sem display, tela protegida ou mutex ocupado por comando — stream nunca bloqueia toque).
     * Reconfere o portão a cada frame: gate fechou, lança e o stream para.
     */
    suspend fun streamFrameJpeg(quality: Int): ByteArray? {
        checkAccess(writes = true)
        if (!screenMutex.tryLock()) return null
        try {
            val screen = virtual?.takeIf { it.hasDisplay } ?: return null
            if (screen.peek().protected) return null
            val png = screen.screenshotPng() ?: return null
            val bmp = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return null
            try {
                val short = minOf(bmp.width, bmp.height)
                val scaled = if (short > 540) {
                    val f = 540f / short
                    Bitmap.createScaledBitmap(bmp, (bmp.width * f).toInt().coerceAtLeast(1),
                        (bmp.height * f).toInt().coerceAtLeast(1), true)
                } else bmp
                try {
                    val out = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 85), out)
                    return out.toByteArray()
                } finally { if (scaled !== bmp) scaled.recycle() }
            } finally { bmp.recycle() }
        } finally { screenMutex.unlock() }
    }

    // ------------------------------------------------------------------ macro

    /**
     * As duas portas da phone.macro: a mesma leitura checada do get_tree e ações
     * internas equivalentes aos comandos avulsos (open_app/tap/volume/media) mais as
     * que só a macro usa (type_text, press_back/key, swipe/scroll, close_app) — estas
     * NÃO entram no catálogo anunciado. Cada passo reconfere o portão.
     */
    fun macroDevice(): MacroDevice = object : MacroDevice {
        override fun readTree(): JsonObject = runBlocking { tree("virtual", full = false) }

        override fun act(command: String, args: JsonObject): CommandResult = try {
            checkAccess(writes = true)
            CommandResult.Ok(runBlocking { macroAct(command, args) })
        } catch (e: CommandException) {
            CommandResult.Err(e.code, e.detail)
        } catch (e: Exception) {
            CommandResult.Err(ErrorCode.EXECUTOR_ERROR, "macro_step_failed")
        }
    }

    private suspend fun macroAct(command: String, args: JsonObject): JsonObject = when (command) {
        "phone.open_app" -> openApp(str(args, "package") ?: bad("package is required"),
            (args["cold"] as? JsonPrimitive)?.booleanOrNull ?: false,
            PhoneGroupA.screenOf(args) ?: bad("target must be virtual or main"))
        "phone.tap" -> tap(args)
        "phone.volume" -> volume(int(args, "level"), str(args, "direction"))
        "phone.media" -> media(str(args, "action") ?: bad("action is required"))
        "phone.cancel" -> cancel()
        "phone.list_apps" -> listApps(args)
        "phone.print_app" -> printApp(args)
        "phone.gesture" -> multipointGesture(args)
        "phone.type_text" -> screenMutex.withLock {
            val textScreen = PhoneGroupA.screenOf(args) ?: bad("screen must be virtual or main")
            if (textScreen == "main") return@withLock typeTextOnMain(args)
            val screen = virtual?.takeIf { it.hasDisplay } ?: unavailable("no_virtual_display")
            val text = str(args, "text") ?: bad("text is required")
            if (text.length > 10_000) bad("text_too_long")
            val x = int(args, "x"); val y = int(args, "y")
            val result = when {
                str(args, "ref") != null -> screen.typeText(str(args, "ref"), str(args, "snapshotId"), text)
                x != null && y != null -> {
                    if (x !in 0..999 || y !in 0..999) bad("coordinate_out_of_range")
                    val snap = screen.peek()
                    screen.typeAt(px(x, snap.width), px(y, snap.height), text)
                }
                x != null || y != null -> bad("x and y are both required")
                else -> screen.typeText(null, null, text)
            }
            if (result is ActionResult.Ok && (args["pressEnter"] as? JsonPrimitive)?.booleanOrNull == true) {
                screen.pressKey(KeyEvent.KEYCODE_ENTER)
            }
            actionJson(result, null, "virtual")
        }
        "phone.press_back" -> keyAction(KeyEvent.KEYCODE_BACK, PhoneGroupA.screenOf(args) ?: bad("target must be virtual or main"))
        "phone.press_key" -> {
            val key = str(args, "key") ?: bad("key is required")
            val target = PhoneGroupA.screenOf(args) ?: bad("target must be virtual or main")
            if (target == "main" && key !in PhoneGroupA.MAIN_KEYS) bad("key_main_unsupported")
            keyAction(keyCode(key), target)
        }
        "phone.swipe", "phone.scroll" -> gesture(command, args)
        "phone.close_app" -> closeApp(str(args, "package") ?: bad("package is required"), int(args, "user"),
            (args["force_stop"] as? JsonPrimitive)?.booleanOrNull ?: (args["forceStop"] as? JsonPrimitive)?.booleanOrNull ?: true)
        else -> bad("unknown macro action")
    }

    private suspend fun keyAction(code: Int, target: String): JsonObject = screenMutex.withLock {
        when (target) {
            "main" -> {
                val a11y = ScreenAccessibility.instance.value ?: unavailable("accessibility_off")
                val global = when (code) {
                    KeyEvent.KEYCODE_BACK -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
                    KeyEvent.KEYCODE_HOME -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
                    KeyEvent.KEYCODE_APP_SWITCH -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
                    else -> bad("key_main_unsupported")
                }
                if (!a11y.performGlobalAction(global)) unavailable("key_failed")
                buildJsonObject { put("ok", true); put("screen", "main") }
            }
            "virtual", "agent" -> {
                val screen = virtual?.takeIf { it.hasDisplay } ?: unavailable("no_virtual_display")
                actionJson(screen.pressKey(code), null, "virtual")
            }
            else -> bad("target must be virtual or main")
        }
    }

    private fun keyCode(name: String): Int {
        if (name !in PhoneGroupA.VIRTUAL_KEYS) bad("key_not_allowed")
        return when (name) {
            "KEYCODE_BACK" -> KeyEvent.KEYCODE_BACK
            "KEYCODE_HOME" -> KeyEvent.KEYCODE_HOME
            "KEYCODE_APP_SWITCH" -> KeyEvent.KEYCODE_APP_SWITCH
            "KEYCODE_ENTER" -> KeyEvent.KEYCODE_ENTER
            "KEYCODE_DEL" -> KeyEvent.KEYCODE_DEL
            "KEYCODE_FORWARD_DEL" -> KeyEvent.KEYCODE_FORWARD_DEL
            "KEYCODE_TAB" -> KeyEvent.KEYCODE_TAB
            "KEYCODE_ESCAPE" -> KeyEvent.KEYCODE_ESCAPE
            "KEYCODE_DPAD_UP" -> KeyEvent.KEYCODE_DPAD_UP
            "KEYCODE_DPAD_DOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
            "KEYCODE_DPAD_LEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
            "KEYCODE_DPAD_RIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "KEYCODE_DPAD_CENTER" -> KeyEvent.KEYCODE_DPAD_CENTER
            "KEYCODE_PAGE_UP" -> KeyEvent.KEYCODE_PAGE_UP
            "KEYCODE_PAGE_DOWN" -> KeyEvent.KEYCODE_PAGE_DOWN
            "KEYCODE_MOVE_HOME" -> KeyEvent.KEYCODE_MOVE_HOME
            "KEYCODE_MOVE_END" -> KeyEvent.KEYCODE_MOVE_END
            else -> bad("key_not_allowed")
        }
    }

    private suspend fun gesture(command: String, args: JsonObject): JsonObject = screenMutex.withLock {
        val target = PhoneGroupA.screenOf(args) ?: bad("screen must be virtual or main")
        val duration = PhoneGroupA.durationMs(args) ?: bad("duration_out_of_range")
        val endKeys = listOf("startX", "startY", "endX", "endY")
        val ends = endKeys.map { PhoneGroupA.coord(args, it) }
        if (endKeys.any { PhoneGroupA.hasCoord(args, it) } && ends.any { it == null }) bad("coordinate_out_of_range")
        val (sx, sy, ex, ey) = if (ends.all { it != null }) {
            ends.map { it!! }
        } else {
            val direction = str(args, "direction") ?: bad("direction is required")
            val distance = (int(args, "distance") ?: (int(args, "amount")?.times(90)) ?: 450).coerceIn(1, 900)
            val cx = (int(args, "x") ?: 500).coerceIn(0, 999)
            val cy = (int(args, "y") ?: 500).coerceIn(0, 999)
            // scroll: o conteúdo vai na direção; swipe: o dedo vai na direção.
            val finger = if (command == "phone.scroll") opposite(direction) else direction
            val half = distance / 2
            when (finger) {
                "up" -> listOf(cx, (cy + half).coerceAtMost(999), cx, (cy - half).coerceAtLeast(0))
                "down" -> listOf(cx, (cy - half).coerceAtLeast(0), cx, (cy + half).coerceAtMost(999))
                "left" -> listOf((cx + half).coerceAtMost(999), cy, (cx - half).coerceAtLeast(0), cy)
                "right" -> listOf((cx - half).coerceAtLeast(0), cy, (cx + half).coerceAtMost(999), cy)
                else -> bad("direction must be up, down, left or right")
            }
        }
        when (target) {
            "main" -> {
                val a11y = ScreenAccessibility.instance.value ?: unavailable("accessibility_off")
                val m = app.resources.displayMetrics
                val path = Path().apply {
                    moveTo(px(sx, m.widthPixels).toFloat(), px(sy, m.heightPixels).toFloat())
                    lineTo(px(ex, m.widthPixels).toFloat(), px(ey, m.heightPixels).toFloat())
                }
                if (!a11y.gesture(Display.DEFAULT_DISPLAY, path, duration)) unavailable("gesture_failed")
                buildJsonObject { put("ok", true); put("screen", "main") }
            }
            "virtual", "agent" -> {
                val screen = virtual?.takeIf { it.hasDisplay } ?: unavailable("no_virtual_display")
                val snap = screen.peek()
                actionJson(screen.swipe(px(sx, snap.width), px(sy, snap.height),
                    px(ex, snap.width), px(ey, snap.height), duration), null, "virtual")
            }
            else -> bad("screen must be virtual or main")
        }
    }

    private fun recentsHas(pkg: String, user: Int? = null): Boolean? {
        val shell = PhoneServices.of(app).hub.shell.value ?: return null
        return runCatching { shell.inspectVirtualLeak(pkg, user ?: -1).getBoolean("inRecents") }.getOrNull()
    }

    /** Vazamento: pacote na principal (visível ou atrás), janela a11y, ou cartão novo nos recentes. */
    private fun leakedToOwner(pkg: String, recentsBefore: Boolean?, user: Int? = null): Boolean {
        val a11y = ScreenAccessibility.instance.value
        val onMainA11y = a11y?.let { svc ->
            runCatching {
                ScreenReader.contentWindows(svc.windowsOn(Display.DEFAULT_DISPLAY))
                    .any { it.root?.packageName?.toString() == pkg }
            }.getOrDefault(false)
        } == true
        val shell = PhoneServices.of(app).hub.shell.value
        val leak = if (shell == null) null else runCatching { shell.inspectVirtualLeak(pkg, user ?: -1) }.getOrElse { return true }
        val onMain = leak?.getBoolean("onMain") == true
        val inRecents = leak?.getBoolean("inRecents") == true
        return GadgetVirtualLeak.leaked(onMain, onMainA11y, inRecents, recentsBefore)
    }

    private fun typeTextOnMain(args: JsonObject): JsonObject {
        val a11y = ScreenAccessibility.instance.value ?: unavailable("accessibility_off")
        val text = str(args, "text") ?: bad("text is required")
        if (text.length > 10_000) bad("text_too_long")
        val windows = ScreenReader.contentWindows(a11y.windowsOn(Display.DEFAULT_DISPLAY))
        val focused = windows.firstNotNullOfOrNull { window ->
            window.root?.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
        } ?: bad("no_focused_field")
        if (focused.isPassword) deny("protected_screen")
        val argsBundle = android.os.Bundle().apply {
            putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (!focused.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, argsBundle)) {
            unavailable("type_failed")
        }
        if ((args["pressEnter"] as? JsonPrimitive)?.booleanOrNull == true) {
            val shell = PhoneServices.of(app).hub.shell.value ?: unavailable("helper_required")
            if (!shell.injectKey(Display.DEFAULT_DISPLAY, KeyEvent.KEYCODE_ENTER)) unavailable("enter_failed")
        }
        return buildJsonObject { put("ok", true); put("screen", "main") }
    }

    private fun opposite(direction: String): String = when (direction) {
        "up" -> "down"; "down" -> "up"; "left" -> "right"; "right" -> "left"
        else -> bad("direction must be up, down, left or right")
    }

    /** Fecha um app de verdade pelo ajudante: force-stop (padrão) ou am kill; user=999 é o clone. */
    private fun closeApp(pkg: String, user: Int?, forceStop: Boolean = true): JsonObject {
        if (!PhoneGroupA.validPackage(pkg)) bad("invalid_package")
        if (!PhoneGroupA.validUser(user)) bad("user_out_of_range")
        val shell = PhoneServices.of(app).hub.shell.value ?: unavailable("helper_required")
        // Fechamento provado no helper: taskIds/recents antes-depois; recusa
        // se alvo na principal. Sem fallback force-stop cego (Dev2 103).
        val r = runCatching { shell.closeAppVerified(pkg, user ?: -1, forceStop) }
            .getOrElse { unavailable("close_failed") }
        if (!r.getBoolean("closed")) unavailable("close_not_verified:" + (r.getString("note") ?: "unknown"))
        return buildJsonObject {
            put("ok", true); put("package", pkg); put("closed", true); put("forceStop", forceStop)
            put("verified", true); put("note", r.getString("note") ?: "")
            putJsonArray("taskIds") { r.getIntArray("taskIds")?.forEach { add(it) } }
            putJsonArray("recentsBefore") { r.getIntArray("recentsBefore")?.forEach { add(it) } }
            putJsonArray("recentsAfter") { r.getIntArray("recentsAfter")?.forEach { add(it) } }
            put("t0", r.getLong("t0")); put("t1", r.getLong("t1"))
            user?.let { put("user", it); put("clone", it == 999) }
        }
    }

    // ------------------------------------------------------------------ tela virtual

    /**
     * A tela virtual do link, criada na primeira abertura. Exige ajudante (shell) e
     * acessibilidade vivos; se um dos dois trocou (ajudante reiniciou), a tela velha é
     * descartada e uma nova nasce — nunca opera sobre binder morto.
     */
    private fun virtualScreen(): AndroidScreen {
        val shell = PhoneServices.of(app).hub.shell.value ?: unavailable("helper_required")
        val a11y = ScreenAccessibility.instance.value ?: unavailable("accessibility_off")
        virtual?.takeIf { virtualShell === shell && virtualA11y === a11y }?.let { return it }
        val m = app.resources.displayMetrics
        val display = LazyAgentDisplay(m.widthPixels, m.heightPixels, sizeOf = { it.width to it.height }) {
            AgentDisplay(shell, m.widthPixels, m.heightPixels, m.densityDpi,
                app.getSystemService(DisplayManager::class.java))
        }
        return AndroidScreen(a11y, shell, display).also {
            virtual = it; virtualShell = shell; virtualA11y = a11y
        }
    }

    private fun actionJson(result: ActionResult, pkg: String?, screenName: String): JsonObject = when (result) {
        is ActionResult.Ok -> buildJsonObject {
            put("ok", true); put("screen", screenName)
            pkg?.let { put("package", it) }
            result.changed?.let { put("changed", it) }
            result.appSwitched?.let { put("appSwitched", it) }
            if (result.relocated) put("relocated", true)
            result.coveredBy?.let { put("coveredBy", it) }
            result.opened?.let { put("opened", it.toJson()) }
            result.hint?.let { put("hint", it.take(MAX_NAME)) }
        }
        is ActionResult.Failed -> when (result.reason) {
            "ref_expired" -> throw CommandException(ErrorCode.STALE_SNAPSHOT, result.reason)
            "no_app_open", "phone_unavailable" -> unavailable(result.reason)
            else -> throw CommandException(ErrorCode.EXECUTOR_ERROR,
                result.reason.takeIf { SAFE_DETAIL.matches(it) } ?: "action_failed")
        }
    }

    private fun px(normalized: Int, size: Int): Int =
        if (size <= 1) 0 else (normalized.coerceIn(0, 999) * (size - 1) / 999.0).roundToInt()

    private fun str(params: JsonObject, key: String): String? =
        (params[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun int(params: JsonObject, key: String): Int? =
        (params[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

    companion object {
        private const val MAX_ELEMENTS = 400
        private const val MAX_NAME = 300
        private const val MAX_JPEG_BYTES = 170_000
        private const val TAP_HOLD_MS = 60L
        private const val TAP_GAP_MS = 90L
        private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
        private val SAFE_DETAIL = Regex("[a-z0-9_]{1,40}")

        @Volatile private var instance: GadgetPhoneHost? = null

        /** A instância do processo (a tela virtual do link é uma só). */
        fun of(context: Context): GadgetPhoneHost {
            val app = context.applicationContext
            // MikaApp é o dono dos PhoneServices; sem ele não há rota de aparelho.
            check(app is MikaApp) { "GadgetPhoneHost requires MikaApp" }
            return instance?.takeIf { it.app === app } ?: synchronized(this) {
                instance?.takeIf { it.app === app } ?: GadgetPhoneHost(app).also { instance = it }
            }
        }
    }
}
