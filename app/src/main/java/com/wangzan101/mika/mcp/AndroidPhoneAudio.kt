package com.wangzan101.mika.mcp

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import com.wangzan101.mika.core.shell.PhoneAudio
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Volume and media of the phone itself (build 61, see [PhoneAudio]): the media stream through the AudioManager, the media
 * keys to the active player. No screen, no helper, no permission: works with no app open and the screen off.
 */
internal class AndroidPhoneAudio(context: Context) {
    private val audio = context.applicationContext.getSystemService(AudioManager::class.java)
    private val stream = AudioManager.STREAM_MUSIC

    fun apply(plan: PhoneAudio.Plan): JsonObject = when (plan) {
        is PhoneAudio.Plan.SetLevel -> {
            val (min, max) = range()
            val wanted = PhoneAudio.index(plan.percent, min, max)
            if (wanted > min && audio.isStreamMute(stream)) audio.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
            audio.setStreamVolume(stream, wanted, 0)
            // Read back: the system may hold it (do-not-disturb, fixed volume, the headphone safety limit).
            val now = audio.getStreamVolume(stream)
            if (now == wanted) state() else state(error = "volume_not_applied")
        }
        is PhoneAudio.Plan.Step -> {
            audio.adjustStreamVolume(stream, when (plan.direction) {
                PhoneAudio.Direction.UP -> AudioManager.ADJUST_RAISE
                PhoneAudio.Direction.DOWN -> AudioManager.ADJUST_LOWER
                PhoneAudio.Direction.MUTE -> AudioManager.ADJUST_TOGGLE_MUTE
            }, 0)
            state()
        }
        is PhoneAudio.Plan.Media -> {
            val at = SystemClock.uptimeMillis()
            audio.dispatchMediaKeyEvent(KeyEvent(at, at, KeyEvent.ACTION_DOWN, plan.keyCode, 0))
            audio.dispatchMediaKeyEvent(KeyEvent(at, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, plan.keyCode, 0))
            buildJsonObject { put("ok", true); put("action", plan.action) }
        }
        // Build 64: a play_search is the host's (it may open the player in the agent's window), never a key.
        is PhoneAudio.Plan.Search -> buildJsonObject { put("ok", false); put("error", "invalid_media_action") }
        is PhoneAudio.Plan.Invalid -> buildJsonObject { put("ok", false); put("error", plan.error) }
    }

    private fun range(): Pair<Int, Int> =
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) audio.getStreamMinVolume(stream) else 0) to audio.getStreamMaxVolume(stream)

    private fun state(error: String? = null): JsonObject {
        val (min, max) = range()
        val index = audio.getStreamVolume(stream)
        return buildJsonObject {
            put("ok", error == null)
            error?.let { put("error", it) }
            put("level", PhoneAudio.percent(index, min, max))
            put("index", index)
            put("max", max)
            put("muted", audio.isStreamMute(stream))
        }
    }
}
