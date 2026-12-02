package com.wangzan101.mika.cap.phone.display

import android.graphics.Bitmap
import kotlinx.coroutines.flow.StateFlow

/**
 * The screen a phone session works on, as the reader sees it: its id, its size and its latest frames.
 * Either the agent's virtual display ([AgentDisplay]) or, without the helper, the phone's own screen
 * ([com.wangzan101.mika.cap.phone.a11y.MainSurface], build 58).
 */
interface AgentSurface {
    val displayId: Int
    val width: Int
    val height: Int
    /** The latest frame, scaled down for quick checks (black, page change). */
    val frames: StateFlow<Bitmap?>
    /** Monotonic nanoseconds of the latest frame (same clock as System.nanoTime); null before the first one. */
    fun lastFrameAt(): Long?
    /** A full-size copy of the latest frame; the caller recycles it. */
    fun latestFrameBitmap(): Bitmap?
    fun release()
    /** The latest look found a window that forbids capture (FLAG_SECURE), as the system itself said. */
    val secureWindow: Boolean get() = false

    /**
     * Waits up to [timeoutMs] for a frame newer than [sinceNanos] (System.nanoTime clock). A screen whose frames
     * stream in (the agent's virtual display) answers at once; one looked at on demand asks for a new look.
     */
    suspend fun awaitFrameSince(sinceNanos: Long, timeoutMs: Long): Boolean = true
}
