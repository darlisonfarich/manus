package com.wangzan101.mika.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Build 74 (owner, 09/12): `phone.close_app` closes ONE app of the agent's windows and leaves the session and the other
 * windows as they were. Until now the only way out was `phone.cancel`, which ends the whole session; and releasing a window
 * destroys the app's screen but not its process, so a player kept playing (YT Music, 06/12) while the Muse said it closed it.
 *
 * The steps (the host's, see AndroidDirectPhoneHost.closeApp): the app's tasks on ITS window only are closed by the helper
 * (like swiping them away in recents), the window is released, and then the app is checked: no task left on the agent's
 * windows, and whether it still plays. A player whose media service outlives its task is stopped (`am force-stop` of that
 * copy only, refused while the copy has a task on the owner's main screen). The owner's main screen is never acted on, and
 * the answer says whether its top task stayed the same.
 *
 * This object holds the decisions and the answer, so they are tested without a phone.
 */
internal object AgentAppClose {
    const val TOOL = "phone_close_app"

    /** The app to close: [user] null = the version opened without a user (the owner's normal one). */
    data class Plan(val packageName: String, val user: Int?, val forceStop: Boolean)

    /** What became of the app's sound. */
    enum class Media(val wire: String) {
        /** It was not playing after its task closed. */
        NOT_PLAYING("not_playing"),
        /** It played after its task closed and stopped once its process was stopped. */
        STOPPED("stopped"),
        /** It still plays: force-stop was refused (it has a task on the owner's screen, it was opened again, or it is not an app to stop) or failed. */
        STILL_PLAYING("still_playing"),
        /** Who plays could not be read (no helper): nothing is claimed. */
        UNKNOWN("unknown"),
    }

    /** IMikaShell.appPlaying answers. */
    const val PLAYING = 1
    const val NOT_PLAYING_NOW = 0

    /** Parses the arguments: null when the package is missing or not a package name, or the user is not a user number. */
    fun parse(args: JsonObject): Plan? {
        val pkg = (args["package"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: return null
        if (!PACKAGE.matches(pkg)) return null
        val userEl = args["user"]
        val user = if (userEl == null) null else (userEl as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull?.takeIf { it in 0..USER_MAX } ?: return null
        val force = when (val f = args["force_stop"]) {
            null -> true // build92 fechar=no aparelho (force-stop padrao)
            is JsonPrimitive -> if (f.isString) return null else f.contentOrNull?.toBooleanStrictOrNull() ?: return null
            else -> return null
        }
        return Plan(pkg, user, force)
    }

    /** Stop the app's process now: it still plays after its task closed, or the Muse asked for it ([Plan.forceStop]). */
    fun wantsForceStop(plan: Plan, playingAfterClose: Int): Boolean = plan.forceStop || playingAfterClose == PLAYING

    /**
     * The sound's fate from the reads: after the task closed ([afterClose]), whether force-stop was asked and what it answered
     * ([forceStopCode], IMikaShell.forceStopApp; null when not asked), and the read after it ([afterStop]).
     */
    fun media(afterClose: Int, forceStopCode: Int?, afterStop: Int?): Media = when {
        afterClose == NOT_PLAYING_NOW -> Media.NOT_PLAYING
        afterClose != PLAYING -> Media.UNKNOWN
        forceStopCode == null -> Media.STILL_PLAYING
        afterStop == NOT_PLAYING_NOW -> Media.STOPPED
        afterStop == PLAYING -> Media.STILL_PLAYING
        // Stopped by the system's own word, and nothing could read it after.
        forceStopCode == FORCE_STOP_DONE -> Media.STOPPED
        else -> Media.STILL_PLAYING
    }

    /** Why a force-stop did not happen, as a fixed word (null when it happened or was not asked). */
    fun forceStopRefusal(code: Int?): String? = when (code) {
        null, FORCE_STOP_DONE -> null
        FORCE_STOP_ON_MAIN -> "app_on_main_screen"
        FORCE_STOP_NOT_ALLOWED -> "not_an_app_to_stop"
        FORCE_STOP_REOPENED -> "app_reopened"
        else -> "force_stop_failed"
    }

    /**
     * The answer. [tasksClosed] null = the helper did not close tasks (no helper: the released window destroyed them);
     * [taskLeft] true = the app still has a task on one of the agent's windows after its window was released (an error),
     * null = could not check; [mainUnchanged] null = the owner's screen could not be read before and after.
     */
    fun answer(
        plan: Plan, tasksClosed: Int?, taskLeft: Boolean?, media: Media, forceStopCode: Int?,
        remaining: List<Pair<String, Int?>>, mainUnchanged: Boolean?, tasksFailed: Int? = null,
    ): JsonObject {
        // Build 89: the helper said a task would not close (failed>0): never answer closed, even if the
        // released window later hid the task. Named app_not_closed with the count.
        if (taskLeft == true || (tasksFailed ?: 0) > 0) return buildJsonObject {
            put("ok", false); put("error", APP_NOT_CLOSED)
            put("package", plan.packageName); plan.user?.let { put("user", it) }
            tasksClosed?.let { put("tasksClosed", it) }
            tasksFailed?.takeIf { it > 0 }?.let { put("tasksFailed", it) }
            put("agentWindows", windows(remaining))
        }
        return buildJsonObject {
            put("ok", true)
            put("closed", true)
            put("package", plan.packageName)
            plan.user?.let { put("user", it) }
            tasksClosed?.let { put("tasksClosed", it) }
            put("verified", taskLeft == false)
            put("media", media.wire)
            put("forceStopped", forceStopCode == FORCE_STOP_DONE)
            forceStopRefusal(forceStopCode)?.let { put("forceStopRefused", it) }
            put("active", true)
            put("agentWindows", windows(remaining))
            mainUnchanged?.let { put("mainScreenUnchanged", it) }
        }
    }

    fun windows(apps: List<Pair<String, Int?>>): JsonArray = buildJsonArray {
        apps.forEach { (pkg, user) -> add(buildJsonObject { put("package", pkg); user?.let { put("user", it) } }) }
    }

    /** The app is not in any of the agent's windows: nothing was closed. */
    const val NOT_IN_WINDOWS = "app_not_in_agent_windows"
    /** The window was released and the app still has a task on one of the agent's windows. */
    const val APP_NOT_CLOSED = "app_not_closed"
    /** Closing threw before an answer (host catch); named, never a bare executor_error. */
    const val CLOSE_FAILED = "close_failed"

    /**
     * Build 89: what the helper's closeAppOnDisplay bundle means. [error] non-null or [failed]>0 = the helper
     * did NOT close everything: the host must not release the window as if closed; retry the helper once, then
     * answer [APP_NOT_CLOSED]/[CLOSE_FAILED] keeping the window. Null bundle = no helper (window release only).
     */
    enum class HelperClose { NO_HELPER, CLOSED, RETRY, FAILED }
    fun helperClose(bundlePresent: Boolean, closed: Int?, failed: Int?, error: String?, attempt: Int): HelperClose = when {
        !bundlePresent -> HelperClose.NO_HELPER
        error == null && (failed ?: 0) == 0 -> HelperClose.CLOSED
        attempt < 1 -> HelperClose.RETRY
        else -> HelperClose.FAILED
    }

    /**
     * Build 89: taskLeft with a short poll — a just-removed task can linger one read. [read] true=task present,
     * false=gone, null=unreadable. Stops at first false; unreadable stays null (nothing claimed).
     */
    fun pollTaskLeft(attempts: Int = 4, pause: () -> Unit = {}, read: () -> Boolean?): Boolean? {
        var last: Boolean? = null
        repeat(attempts.coerceAtLeast(1)) { i ->
            last = read()
            if (last == false) return false
            if (i < attempts - 1) pause()
        }
        return last
    }

    // IMikaShell.forceStopApp answers (ShellService.FORCE_STOP_*), repeated here so the decisions stay plain Kotlin.
    const val FORCE_STOP_DONE = 0
    const val FORCE_STOP_ON_MAIN = 1
    const val FORCE_STOP_NOT_ALLOWED = 2
    /** Host-side, never the helper's: the app was opened again in an agent window (or an open was running) when it was to be stopped. */
    const val FORCE_STOP_REOPENED = 4

    private const val USER_MAX = 100_000
    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
}
