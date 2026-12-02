package com.wangzan101.mika.cap.phone.a11y

import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.Display
import com.wangzan101.mika.cap.phone.display.AgentSurface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * When the next look at the phone's own screen may be taken (build 58). The system refuses accessibility screenshots
 * closer than its interval (333 ms from Android 14, 1 s before): asking sooner only earns an error.
 */
internal object MainSurfacePace {
    fun intervalMs(sdk: Int): Long = if (sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) 350L else 1_050L

    /** A new look is due when none is running and the last request is at least [intervalMs] old. */
    fun due(nowMs: Long, lastRequestMs: Long?, inFlight: Boolean, intervalMs: Long): Boolean =
        !inFlight && (lastRequestMs == null || nowMs - lastRequestMs >= intervalMs)
}

/**
 * The phone's own screen (display 0) as a session's screen, seen through the accessibility service: the hands without
 * the helper (build 58). Android only lets the shell open another app on a screen of ours (see `InAppShell.launch`);
 * on the phone's own screen the accessibility service reads, taps, types and opens apps by itself, with no cable and
 * no debugging.
 *
 * Frames are not a stream here: each read that wants a frame ([lastFrameAt], [secureWindow]) asks for a new look when
 * the last one is older than the system's interval ([MainSurfacePace]), so a still screen never keeps an old frame
 * (the 165 s black frame of the agent's display). A window that forbids capture is reported by the system itself
 * (Android 14+): [secureWindow] says so and no picture of it is kept. Never released: it is the phone's screen.
 */
internal class MainSurface(
    private val shoot: suspend () -> ScreenAccessibility.MainShot,
    private val realSize: () -> Pair<Int, Int>,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long = SystemClock::uptimeMillis,
    private val intervalMs: Long = MainSurfacePace.intervalMs(Build.VERSION.SDK_INT),
) : AgentSurface {
    override val displayId: Int = Display.DEFAULT_DISPLAY
    override val width: Int get() = realSize().first
    override val height: Int get() = realSize().second

    private val _frames = MutableStateFlow<Bitmap?>(null)
    override val frames: StateFlow<Bitmap?> = _frames.asStateFlow()

    private val lock = Any()
    private var full: Bitmap? = null
    private var frameAtNanos = 0L
    @Volatile private var lastRequestMs: Long? = null
    private val inFlight = AtomicBoolean(false)
    @Volatile private var secure = false

    override val secureWindow: Boolean
        get() {
            request()
            return secure
        }

    override fun lastFrameAt(): Long? {
        request()
        return synchronized(lock) { frameAtNanos.takeIf { it > 0 } }
    }

    override fun latestFrameBitmap(): Bitmap? = synchronized(lock) {
        full?.takeUnless { it.isRecycled }?.copy(Bitmap.Config.ARGB_8888, false)
    }

    override fun release() = Unit

    override suspend fun awaitFrameSince(sinceNanos: Long, timeoutMs: Long): Boolean {
        val deadline = nowMs() + timeoutMs
        while (true) {
            if ((lastFrameAt() ?: 0L) > sinceNanos) return true
            if (nowMs() >= deadline) return false
            kotlinx.coroutines.delay(POLL_MS)
        }
    }

    /** Starts a new look at the screen when one is due (see [MainSurfacePace]); never waits for it. */
    fun request() {
        if (!MainSurfacePace.due(nowMs(), lastRequestMs, inFlight.get(), intervalMs)) return
        if (!inFlight.compareAndSet(false, true)) return
        lastRequestMs = nowMs()
        scope.launch {
            try {
                when (val shot = shoot()) {
                    is ScreenAccessibility.MainShot.Ok -> {
                        secure = false
                        publish(shot.bitmap)
                    }
                    // The system said a protected window is on screen: keep no picture of it, and say so.
                    ScreenAccessibility.MainShot.Secure -> {
                        secure = true
                        publish(null)
                    }
                    is ScreenAccessibility.MainShot.Failed -> Unit
                }
            } finally {
                inFlight.set(false)
            }
        }
    }

    private fun publish(bitmap: Bitmap?) {
        val preview = bitmap?.let { preview(it) }
        synchronized(lock) {
            full = bitmap
            frameAtNanos = System.nanoTime()
            _frames.value = preview
        }
    }

    /** The quick-check frame, short side at most [PREVIEW_SHORT_SIDE] like the agent display's. */
    private fun preview(bitmap: Bitmap): Bitmap {
        val short = minOf(bitmap.width, bitmap.height)
        if (short <= PREVIEW_SHORT_SIDE) return bitmap
        val scale = PREVIEW_SHORT_SIDE.toFloat() / short
        return Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1), true)
    }

    private companion object {
        const val PREVIEW_SHORT_SIDE = 360
        const val POLL_MS = 40L
    }
}
