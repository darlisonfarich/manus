package com.wangzan101.mika.cap.phone.display

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.wangzan101.mika.core.shell.DisplayGeometry
import com.wangzan101.mika.shell.IMikaShell
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Agent 专用的虚拟屏。画面输出到本进程的 ImageReader,截图不依赖无障碍截图接口。
 * 帧处理限速到 ≤10 帧/秒:来帧时若离上次处理不足 100ms 就延后到期再取最新一帧,
 * 期间旧帧由 acquireLatestImage 丢弃。
 */
class AgentDisplay(
    private val shell: IMikaShell,
    private val bufferWidth: Int,
    private val bufferHeight: Int,
    dpi: Int,
    private val displayManager: DisplayManager,
    /**
     * Build 60: gives the display its surface back (true) or takes it away (false) while it is a window behind;
     * false when the shell that made the display cannot (the helper's own screens): then the frames are only drained.
     */
    private val surfaceSwitch: ((displayId: Int, surface: Surface?) -> Boolean)? = null,
) : AgentSurface {
    private val thread = HandlerThread("agent-display").apply { start() }
    private val handler = Handler(thread.looper)
    private val reader = ImageReader.newInstance(bufferWidth, bufferHeight, PixelFormat.RGBA_8888, 2)

    override val displayId: Int

    // ImageReader 始终是建屏时的物理尺寸;应用的逻辑坐标随虚拟屏旋转,与主屏的方向无关。
    // Frames are always the reader's (requested) size: the surface is created before the
    // display, so a smaller winning rung renders scaled into it.
    private val bufferGeometry get() = DisplayFrameGeometry(bufferWidth, bufferHeight,
        displayManager.getDisplay(displayId)?.rotation ?: Surface.ROTATION_0)

    /**
     * The size the screen layer uses (accessibility bounds, gestures): the size of the
     * display that actually exists, in natural orientation, resolved at creation. The ladder
     * may create the display smaller than requested (the half rung) while the frame surface
     * keeps the requested size; using the requested size for the screen layer would aim every
     * tap and swipe 2x off on such a display. Equal to the buffer size whenever the display
     * was created at the requested size. Rotation is read live, like the frame geometry, so
     * the logical size keeps following the display's orientation.
     */
    private lateinit var screenNaturalSize: Pair<Int, Int>
    private val screenGeometry get() = DisplayFrameGeometry(
        screenNaturalSize.first, screenNaturalSize.second,
        displayManager.getDisplay(displayId)?.rotation ?: Surface.ROTATION_0,
    )
    override val width: Int get() = screenGeometry.width
    override val height: Int get() = screenGeometry.height

    private val _frames = MutableStateFlow<Bitmap?>(null)
    /** 实时画面:限速 ≤10 帧/秒,缩到短边 ≤360。 */
    override val frames: StateFlow<Bitmap?> = _frames.asStateFlow()

    private val frameLock = Any()
    private var fullFrame: Bitmap? = null // 带行填充的整帧,宽 = rowStride / pixelStride
    private var hasFrame = false
    private var frameGeometry = DisplayFrameGeometry(bufferWidth, bufferHeight, Surface.ROTATION_0)
    private var lastProcessedAt = 0L
    private var pending = false
    /** 虚拟屏生产者的单调时钟纳秒时间戳，与整帧和缩略帧一起在 frameLock 下发布。 */
    private var frameTimestampNanos = 0L
    @Volatile private var released = false
    /** False while this is a window behind (see [setActive]): no frame is copied, nobody reads it. */
    @Volatile private var active = true
    /** The surface was taken away while behind (the system stopped composing it): the last frame is stale. */
    @Volatile private var surfaceDetached = false

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val process = Runnable {
        pending = false
        lastProcessedAt = SystemClock.uptimeMillis()
        processLatest()
    }

    init {
        val id = try {
            shell.createDisplay(reader.surface, bufferWidth, bufferHeight, dpi)
        } catch (t: Throwable) {
            closeLocal()
            throw t
        }
        if (id < 0) {
            closeLocal()
            throw IllegalStateException("createDisplay failed")
        }
        displayId = id
        // The winning ladder rung may be smaller than requested: measure the display that
        // exists (getRealSize reports the current orientation; DisplayGeometry swaps a
        // sideways rotation back to natural orientation) instead of trusting the request.
        // When the platform will not say, the requested size stands (the pre-ladder answer).
        val created = displayManager.getDisplay(id)
        val rotation = created?.rotation ?: Surface.ROTATION_0
        val real = runCatching {
            Point().also { created?.getRealSize(it) }
                .takeIf { it.x > 0 && it.y > 0 }
        }.getOrNull()
        val (screenWidth, screenHeight) = DisplayGeometry.resolve(
            bufferWidth, bufferHeight, real?.x, real?.y, rotation,
        )
        screenNaturalSize = screenWidth to screenHeight
        Log.i(TAG, "agent display $id: requested ${bufferWidth}x$bufferHeight, " +
            "screen ${screenWidth}x$screenHeight (rotation=$rotation)")
        reader.setOnImageAvailableListener({ schedule() }, handler)
        // 建屏期间可能已经有帧排进来;先有正确的屏号,再处理这些帧。
        handler.post { schedule() }
    }

    private fun schedule() {
        if (pending || released) return
        pending = true
        val wait = lastProcessedAt + FRAME_INTERVAL_MS - SystemClock.uptimeMillis()
        if (wait > 0) handler.postDelayed(process, wait) else handler.post(process)
    }

    private fun processLatest() {
        if (released) return
        if (!active) {
            // A window behind: drain the frame without copying it (an undrained queue would hold up the compositor).
            runCatching { reader.acquireLatestImage()?.close() }
            return
        }
        val image = try {
            reader.acquireLatestImage()
        } catch (t: Throwable) {
            // 没拿到新帧时沿用现有null/新鲜度保护;留下取帧失败证据,不把旧帧当新帧。
            Log.w(TAG, "acquireLatestImage failed: ${t.javaClass.simpleName}", t)
            null
        } ?: return
        try {
            val plane = image.planes[0]
            val strideWidth = plane.rowStride / plane.pixelStride
            val capturedGeometry = bufferGeometry
            synchronized(frameLock) {
                var bmp = fullFrame
                if (bmp == null || bmp.width != strideWidth) {
                    bmp?.recycle()
                    bmp = Bitmap.createBitmap(strideWidth, bufferHeight, Bitmap.Config.ARGB_8888)
                    fullFrame = bmp
                }
                bmp!!.copyPixelsFromBuffer(plane.buffer.rewind())
                hasFrame = true
                // 限速或线程调度会延后消费，不能把复制位图的时刻记成帧时刻。
                frameTimestampNanos = image.timestamp
                frameGeometry = capturedGeometry
                _frames.value = uprightDisplayFrame(bmp, capturedGeometry, capturedGeometry.previewWidth(PREVIEW_SHORT_SIDE), paint)
            }
        } finally {
            image.close()
        }
    }

    /**
     * Build 60: a window behind stops costing ([on] false): no frame is copied, and where the shell can, the system stops
     * composing it at all (no surface). The apps on it stay open. Back in front ([on] true) the surface returns and the
     * old frame is forgotten, so nothing reads a picture from before it went behind.
     */
    fun setActive(on: Boolean) {
        if (released || active == on) return
        active = on
        if (!on) {
            surfaceDetached = runCatching { surfaceSwitch?.invoke(displayId, null) }.getOrNull() == true
            return
        }
        if (surfaceDetached) {
            // Nothing was composed while behind: the picture from before is stale. Reattaching makes a new frame.
            synchronized(frameLock) {
                hasFrame = false
                frameTimestampNanos = 0L
            }
            _frames.value = null
            runCatching { surfaceSwitch?.invoke(displayId, reader.surface) }
            surfaceDetached = false
        }
        handler.post { schedule() }
    }

    /**
     * Frames stream in, so any frame is current, but a window just back in front (or just made) has none yet: wait up to
     * [timeoutMs] for the first one instead of answering "no picture".
     */
    override suspend fun awaitFrameSince(sinceNanos: Long, timeoutMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (lastFrameAt() == null) {
            if (released || SystemClock.uptimeMillis() >= deadline) return false
            kotlinx.coroutines.delay(FIRST_FRAME_POLL_MS)
        }
        return true
    }

    /** 最新已发布帧的单调时钟纳秒时间戳。 */
    override fun lastFrameAt(): Long? = synchronized(frameLock) {
        frameTimestampNanos.takeIf { !released && it > 0 }
    }

    /** OCR 使用原始尺寸的画面副本，避免 PNG 编码和解码；调用方负责 recycle。 */
    override fun latestFrameBitmap(): Bitmap? = synchronized(frameLock) {
        val bmp = fullFrame
        if (!hasFrame || bmp == null) null else uprightDisplayFrame(bmp, frameGeometry, paint = paint)
    }

    override fun release() {
        if (released) return
        released = true
        runCatching { shell.releaseDisplay(displayId) }
        closeLocal()
        _frames.value = null
    }

    private fun closeLocal() {
        released = true
        handler.removeCallbacksAndMessages(null)
        // 在帧线程上收尾,避免与正在处理的帧并发
        handler.post {
            reader.close()
            synchronized(frameLock) {
                fullFrame?.recycle()
                fullFrame = null
                hasFrame = false
            }
        }
        thread.quitSafely()
    }

    private companion object {
        const val TAG = "AgentDisplay"
        const val PREVIEW_SHORT_SIDE = 360
        const val FRAME_INTERVAL_MS = 100L
        const val FIRST_FRAME_POLL_MS = 40L
    }
}
