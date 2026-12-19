package com.darlisonfarich.gadgetlink.commands

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** phone.stream_start/stop — modelo NowPlaying: spec leve em extraCommands, handler no app. */
object StreamControl {
    const val START = "phone.stream_start"
    const val STOP = "phone.stream_stop"
    data class StartArgs(val url: String, val secretB64: String?, val fps: Int, val quality: Int, val leaseMs: Long)

    fun startSpec(
        start: (StartArgs) -> JsonObject,
        replayScope: (() -> String?)? = null,
        note: (String) -> Unit = {},
    ) = CommandSpec(
        name = START,
        description = "Start streaming the agent display (JPEG/WebSocket, <=10fps, short side 540) to a receiver URL " +
            "(wss:// anywhere; ws:// only loopback/private LAN until the rendezvous provides TLS). " +
            "Params: url (required), secret_b64 (base64url HMAC secret >=16 bytes; required unless loopback), " +
            "fps 1..10, quality 1..85, lease_ms (watchdog: stream stops when lease expires; call again to renew). " +
            "Returns {ok,state,url_host,fps,quality,lease_ms}. Secret is never logged or echoed.",
        required = mapOf("url" to ParamSpec(ParamType.STRING, "Receiver WebSocket URL (wss://, or ws:// loopback/private).")),
        optional = mapOf(
            "secret_b64" to ParamSpec(ParamType.STRING, "Base64url HMAC pairing secret (>=16 bytes)."),
            "fps" to ParamSpec(ParamType.INTEGER, "Frames per second, 1..10 (default 5)."),
            "quality" to ParamSpec(ParamType.INTEGER, "JPEG quality 1..85 (default 70)."),
            "lease_ms" to ParamSpec(ParamType.INTEGER, "Watchdog lease ms, 5000..3600000 (default 120000)."),
        ),
        timeoutMs = 10_000, writes = true, implemented = true, replayScope = replayScope, immediate = true,
    ) { params ->
        try {
            val url = (params["url"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: throw CommandException(ErrorCode.EXECUTOR_ERROR, "url_required")
            val args = StartArgs(
                url = url.take(512),
                secretB64 = (params["secret_b64"] as? JsonPrimitive)?.contentOrNull?.take(256),
                fps = ((params["fps"] as? JsonPrimitive)?.longOrNull ?: 5).toInt().coerceIn(1, 10),
                quality = ((params["quality"] as? JsonPrimitive)?.longOrNull ?: 70).toInt().coerceIn(1, 85),
                leaseMs = ((params["lease_ms"] as? JsonPrimitive)?.longOrNull ?: 120_000).coerceIn(5_000, 3_600_000),
            )
            val out = start(args)
            runCatching { note("phone: $START ok fps=${args.fps} lease_ms=${args.leaseMs}") }
            CommandResult.Ok(out)
        } catch (e: CommandException) { CommandResult.Err(e.code, e.detail) }
        catch (e: Exception) { CommandResult.Err(ErrorCode.EXECUTOR_ERROR, "stream_start_failed") }
    }

    fun stopSpec(
        stop: () -> JsonObject,
        replayScope: (() -> String?)? = null,
        note: (String) -> Unit = {},
    ) = CommandSpec(
        name = STOP,
        description = "Stop the screen stream started by phone.stream_start. Idempotent. Returns {ok,state,sent,dropped}.",
        timeoutMs = 10_000, writes = false, implemented = true, replayScope = replayScope, immediate = true,
    ) {
        try {
            val out = stop(); runCatching { note("phone: $STOP ok") }; CommandResult.Ok(out)
        } catch (e: CommandException) { CommandResult.Err(e.code, e.detail) }
        catch (e: Exception) { CommandResult.Err(ErrorCode.EXECUTOR_ERROR, "stream_stop_failed") }
    }
}
