package com.wangzan101.mika.mcp

import com.darlisonfarich.gadgetlink.commands.CommandException
import com.darlisonfarich.gadgetlink.commands.ErrorCode
import com.wangzan101.mika.cap.phone.a11y.VirtualScreenshot
import com.wangzan101.mika.cap.phone.shell.VirtualWindowProtection
import com.wangzan101.mika.core.access.AppAccessDenied
import com.wangzan101.mika.core.uistate.OtpRedaction
import com.wangzan101.mika.core.uistate.ScreenDiagnosis
import com.wangzan101.mika.core.uistate.ScreenJson
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64

/** Same passive surface and sensitive-screen policy for the direct host and Gadget Link. */
internal class DirectPhoneReads(
    private val screen: ScreenPort,
    private val generation: () -> Long,
    private val windowProtection: suspend () -> VirtualWindowProtection,
    private val capture: suspend () -> VirtualScreenshot,
    private val compress: (ByteArray, Int) -> EncodedPhoneScreenshot?,
    /** Told the internal cause word of each refusal (see [refusalCause]) before it is thrown; for the link log only. */
    private val onRefusal: (String) -> Unit = {},
    /**
     * Build 79: the session's checked-verdict cache (see [CheckedVerdictCache]). Null keeps the
     * old behaviour — every peek pays its own dumpsys. The host passes one only
     * for link sessions, where a macro step reads and acts on the same screen back to back.
     */
    private val verdictCache: CheckedVerdictCache? = null,
    /** Build 79: per-segment timings of this step, for the one link-log line the host drains. */
    private val timing: StepTiming? = null,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Build 89: which display the verdict cache entry belongs to (per-display cache). */
    private val displayId: () -> Int = { -1 },
) {
    suspend fun tree(full: Boolean): JsonObject = guarded { snapshot, protection ->
        requireReadable(snapshot, protection)
        ScreenJson.passivePhoneTree(snapshot, full)
    }

    suspend fun screenshot(): JsonObject = guarded { snapshot, protection ->
        requireReadable(snapshot, protection)
        if (!snapshot.hasWindow && snapshot.packageName == null && snapshot.unreadableApp == null)
            throw CommandException(ErrorCode.UNAVAILABLE)
        when (val image = capture()) {
            VirtualScreenshot.Stale -> throw CommandException(ErrorCode.STALE_SNAPSHOT)
            VirtualScreenshot.Failed -> throw CommandException(ErrorCode.EXECUTOR_ERROR)
            is VirtualScreenshot.Png -> when (val encoded = compress(image.bytes, GADGET_SCREENSHOT_BYTES)) {
                null -> throw CommandException(ErrorCode.EXECUTOR_ERROR)
                EncodedPhoneScreenshot.TooLarge -> throw CommandException(ErrorCode.TOO_LARGE)
                is EncodedPhoneScreenshot.Image -> encoded.json()
            }
        }
    }

    private suspend fun guarded(
        stabilityRequired: Boolean = true,
        payload: suspend (ScreenSnapshot, VirtualWindowProtection) -> JsonObject,
    ): JsonObject = try {
        val revision = generation()
        val (first, protection) = checkedPeek(stabilityRequired)
        // Hold the outcome locally until the final checks, even for capture/size failures.
        val result = try {
            Result.success(payload(first, protection))
        } catch (e: CommandException) {
            Result.failure(e)
        }
        // Build 89: a virtual launch does not require a stable snapshot (playing video / ticking
        // seek bar must not stale the opening); secure/content gates in first checkedPeek still ran.
        val (last, _) = if (stabilityRequired) checkedPeek() else first to protection
        // Build 79: stability is generation + fingerprint, not whole-snapshot equality. The
        // fingerprint covers everything the payload could hand out (elements, windows, refusal
        // flags); what it leaves out (snapshotId, the one-time `opened` report) is not screen
        // content. A screen that moved during the payload still answers stale, as before.
        if (stabilityRequired && (generation() != revision ||
            CheckedVerdictCache.fingerprint(first) != CheckedVerdictCache.fingerprint(last))
        ) throw CommandException(ErrorCode.STALE_SNAPSHOT)
        result.getOrThrow()
    } catch (e: AppAccessDenied) {
        throw CommandException(ErrorCode.LOCAL_GATE_DENIED, e.code)
    }

    suspend fun checkActionSurface(stabilityRequired: Boolean = true) {
        guarded(stabilityRequired) { _, _ -> buildJsonObject {} }
    }

    /**
     * Build 70 (phone.now_playing fallback): extract a small answer from ONE checked peek, on the phone.
     * Same gates as [tree] (window protection, protected/password/black frame, app blocked,
     * changed during read) but a single peek and no snapshot leaves: only [extract]'s result does.
     * The double-peek stability proof of [guarded] is for handing out a tree/screenshot that later steps
     * act on; a now-playing title is read-only and stale-tolerant, so one peek is the light contract.
     */
    suspend fun <T> peekOnce(extract: (ScreenSnapshot) -> T): T = try {
        val (snapshot, protection) = checkedPeek()
        requireReadable(snapshot, protection)
        extract(snapshot)
    } catch (e: AppAccessDenied) {
        throw CommandException(ErrorCode.LOCAL_GATE_DENIED, e.code)
    }

    /**
     * A passive read of a window that exists but cannot be read is not an answer: the window manager shows an app
     * there, accessibility gives no content. Reported as unstable first, so the executor's bounded retry can give a
     * window that is only still opening time to settle; the caller turns the leftover into a specific error. Actions
     * are not held to this: a coordinate tap does not need to read the screen.
     */
    private fun requireReadable(snapshot: ScreenSnapshot, protection: VirtualWindowProtection) {
        if (unreadableWindow(snapshot, protection)) throw CommandException(ErrorCode.STALE_SNAPSHOT, WINDOW_UNREADABLE)
    }

    private suspend fun checkedPeek(stabilityRequired: Boolean = true): Pair<ScreenSnapshot, VirtualWindowProtection> {
        // Build 79: reuse this step's checked verdict when the screen it approved is still the
        // screen in front of us — same window generation, identical fingerprint, verdict fresh.
        // The peek itself is never skipped and the content refusals below always run on it; what
        // a hit skips is only the dumpsys process. Any mismatch falls
        // through to the full check, which re-runs both before the snapshot is used.
        val cache = verdictCache
        val revision = generation()
        val cached = cache?.lookup(revision, nowMs(), displayId())
        if (cache != null && cached != null) {
            val snapshot = peekTimed()
            if (CheckedVerdictCache.fingerprint(snapshot) == cached.fingerprint) {
                timing?.add("verdict_cache_hit", 0)
                refuseContent(snapshot)
                if (stabilityRequired && (snapshot.changedDuringRead || cached.protection == VirtualWindowProtection.Empty &&
                    (snapshot.hasWindow || snapshot.unreadableApp != null || snapshot.windows.isNotEmpty()))
                ) throw CommandException(ErrorCode.STALE_SNAPSHOT)
                return snapshot to cached.protection
            }
            timing?.add("verdict_cache_miss", 0)
        }
        val protection = if (timing != null) timing.measure("protection") { windowProtection() }
            else windowProtection()
        when (protection) {
            VirtualWindowProtection.Secure -> {
                runCatching { onRefusal(CAUSE_WINDOW_SECURE) }
                throw CommandException(ErrorCode.LOCAL_GATE_DENIED, NEEDS_USER)
            }
            // Fail closed, but named (build 61): a bare executor_error could not be told apart from an unreadable window.
            VirtualWindowProtection.Unknown -> throw CommandException(ErrorCode.EXECUTOR_ERROR, WINDOW_CHECK_FAILED)
            else -> Unit
        }
        val snapshot = peekTimed()
        refuseContent(snapshot)
        // Build 89: app in use on the owner's main screen never refuses a read/action here.
        if (stabilityRequired && (snapshot.changedDuringRead || protection == VirtualWindowProtection.Empty &&
            (snapshot.hasWindow || snapshot.unreadableApp != null || snapshot.windows.isNotEmpty()))
        ) throw CommandException(ErrorCode.STALE_SNAPSHOT)
        // Only a permissive verdict is stored; every refusal above leaves the cache untouched,
        // so a refusal is always rechecked fresh and never sticks. Build 80 (TOCTOU, same shape
        // as the capture store): the verdict is stored under the generation from BEFORE the
        // dumpsys/peek only if it is still the generation after them — a window change during
        // the check means protection and snapshot may describe different screens, and that
        // composition must not be cached as one checked verdict.
        if (generation() == revision) {
            cache?.store(revision, CheckedVerdictCache.fingerprint(snapshot), protection, nowMs(), displayId())
        }
        return snapshot to protection
    }

    private suspend fun peekTimed(): ScreenSnapshot =
        if (timing != null) timing.measure("peek") { screen.peek() } else screen.peek()

    /** The content refusals (protected surface, password field, black frame) on a fresh peek. */
    private suspend fun refuseContent(snapshot: ScreenSnapshot) {
        refusalCause(screen, snapshot)?.let {
            runCatching { onRefusal(it) }
            throw CommandException(ErrorCode.LOCAL_GATE_DENIED, wire(it))
        }
    }

    companion object {
        const val GADGET_SCREENSHOT_BYTES = 170 * 1024
        const val MCP_SCREENSHOT_BYTES = 600_000

        const val NEEDS_USER = "needs_user"

        /**
         * Why the screen cannot be read or acted on now, or null: [NEEDS_USER] for a protected surface or a password
         * field, [ScreenDiagnosis.DISPLAY_CAPTURE_UNAVAILABLE] for a black frame with no other sign. Without the helper
         * the black frame is the only signal left of a secure window, so it still refuses; it is only named apart,
         * because it may also be a frame left over from the screen's last redraw (see `AndroidScreen` captureError).
         */
        suspend fun refusal(screen: ScreenPort): String? = refusalCause(screen)?.let(::wire)

        /**
         * Which signal refused, for the link log: [CAUSE_PROTECTED], [CAUSE_PASSWORD] or
         * [ScreenDiagnosis.DISPLAY_CAPTURE_UNAVAILABLE] ([CAUSE_WINDOW_SECURE] comes from the helper's window verdict).
         * On the wire the first two are both [NEEDS_USER] ([wire]); the split only says which one fired.
         */
        suspend fun refusalCause(screen: ScreenPort): String? = refusalCause(screen, screen.peek())

        const val CAUSE_PROTECTED = "surface_protected"
        const val CAUSE_PASSWORD = "password_field"
        const val CAUSE_WINDOW_SECURE = "window_secure"

        /** A repeated refusal (same cause, keyboard and hands) is logged again only after this long. */
        const val REFUSAL_REPEAT_MS = 60_000L

        /**
         * Whether a refusal goes to the link log: a new combination always, the same one at most once a
         * [REFUSAL_REPEAT_MS]. The log keeps few events, and a lock repeating one refusal must not push out its cause.
         */
        fun refusalWorthLogging(lastKey: String?, lastAtMs: Long, key: String, nowMs: Long): Boolean =
            key != lastKey || nowMs - lastAtMs >= REFUSAL_REPEAT_MS

        /** The wire word of a cause: everything but the black frame stays the old `needs_user`. */
        fun wire(cause: String): String =
            if (cause == ScreenDiagnosis.DISPLAY_CAPTURE_UNAVAILABLE) cause else NEEDS_USER

        /** Detail of the `stale_snapshot` raised for, and of the final error about, a window that cannot be read. */
        const val WINDOW_UNREADABLE = "window_unreadable"

        /**
         * Detail of the `executor_error` when the window manager's verdict on the agent's window could not be had (the
         * helper's dump timed out, failed or had a shape the reader does not know): the read is refused, since a secure
         * window cannot be ruled out, and says why, apart from [WINDOW_UNREADABLE].
         */
        const val WINDOW_CHECK_FAILED = "window_check_failed"

        /**
         * True when the window manager shows windows on the display (a clear verdict), accessibility enumerates an
         * app window, and no readable content of it came back. A readable window with no labelled node (a game
         * canvas) is still an answer and stays one.
         */
        fun unreadableWindow(snapshot: ScreenSnapshot, protection: VirtualWindowProtection): Boolean =
            protection == VirtualWindowProtection.Clear && snapshot.hasWindow &&
                snapshot.packageName == null && snapshot.elements.isEmpty()

        // Password/protected surfaces are readable and actionable on the
        // owner's order; only a black frame (platform secure window, no
        // pixels to read) still refuses.
        private suspend fun refusalCause(screen: ScreenPort, snapshot: ScreenSnapshot): String? = when {
            snapshot.captureError != null -> ScreenDiagnosis.DISPLAY_CAPTURE_UNAVAILABLE
            else -> null
        }
    }
}

internal sealed interface EncodedPhoneScreenshot {
    data object TooLarge : EncodedPhoneScreenshot
    class Image(val bytes: ByteArray, private val mime: String) : EncodedPhoneScreenshot {
        fun json(): JsonObject = buildJsonObject {
            put("ok", true)
            put("mimeType", mime)
            put("data", Base64.getEncoder().encodeToString(bytes))
            put("sizeBytes", bytes.size)
        }
    }
}

/** Pure policy shared by MCP and Gadget Link. Android owns decoding, scaling and bitmap lifetimes. */
internal inline fun encodePhoneScreenshot(
    png: ByteArray,
    maxBytes: Int,
    jpeg: (quality: Int, maxBytes: Int) -> ByteArray?,
): EncodedPhoneScreenshot {
    if (png.size <= maxBytes) return EncodedPhoneScreenshot.Image(png, "image/png")
    var quality = 78
    repeat(9) {
        jpeg(quality, maxBytes)?.takeIf { it.size <= maxBytes }?.let { return EncodedPhoneScreenshot.Image(it, "image/jpeg") }
        quality = (quality - 8).coerceAtLeast(30)
    }
    return EncodedPhoneScreenshot.TooLarge
}
