package com.darlisonfarich.gadgetlink.commands

/** phone.stream_start só declara ok depois que o WebSocket está em streaming. */
object StreamConnect {
    const val WAIT_MS = 8_000L

    fun ready(state: String): Boolean = state == "streaming"

    fun failed(state: String): Boolean = state == "failed" || state == "closed" || state == "stopped"
}
