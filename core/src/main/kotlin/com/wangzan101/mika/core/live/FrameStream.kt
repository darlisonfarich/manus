package com.wangzan101.mika.core.live

/**
 * Pure latest-wins frame queue of capacity 1 for live streaming.
 *
 * Semantics:
 * - [offer] stamps each accepted frame with a strictly increasing [StreamFrame.seq]
 *   (starting at 1) and a non-decreasing [StreamFrame.stampMs] taken from the injected
 *   [clockMs]; a clock that moves backwards is clamped to the last stamp, never rewound.
 * - At most one frame is pending: offering a new frame replaces (drops) the pending one.
 * - A pending frame older than [ttlMs] (age > ttl) is stale: [poll]/[peek] drop it
 *   instead of delivering it. Age exactly == ttl is still fresh.
 * - [resize] changes the expected dimensions and invalidates any pending frame
 *   (it was captured at the old size). Frames offered at non-current dimensions are
 *   dropped on arrival and do not consume a sequence number.
 * - Every frame that is accepted but never delivered, plus every frame rejected for
 *   stale dimensions, increments [droppedCount] exactly once.
 *
 * Thread-safe: all state is guarded by one lock; [clockMs] is invoked under the lock,
 * so it must be cheap and must not call back into this stream.
 */
class FrameStream<T>(
    private val clockMs: () -> Long,
    private val ttlMs: Long,
    width: Int,
    height: Int,
) {
    init {
        require(ttlMs >= 0) { "ttlMs must be >= 0, was $ttlMs" }
        require(width > 0 && height > 0) { "dimensions must be > 0, was ${width}x$height" }
    }

    /** One accepted frame. [seq] is strictly increasing; [stampMs] never decreases. */
    data class StreamFrame<T>(
        val seq: Long,
        val stampMs: Long,
        val width: Int,
        val height: Int,
        val payload: T,
    )

    private val lock = Any()
    private var pending: StreamFrame<T>? = null
    private var nextSeq = 1L
    private var lastStampMs = Long.MIN_VALUE
    private var currentWidth = width
    private var currentHeight = height
    private var dropped = 0L
    private var delivered = 0L

    val width: Int get() = synchronized(lock) { currentWidth }
    val height: Int get() = synchronized(lock) { currentHeight }

    /** Frames dropped (replaced, stale, invalidated by resize, or wrong dimensions). */
    val droppedCount: Long get() = synchronized(lock) { dropped }

    /** Frames handed out by [poll]. */
    val deliveredCount: Long get() = synchronized(lock) { delivered }

    /** Seq of the most recently accepted frame, or 0 if none was accepted yet. */
    val lastSeq: Long get() = synchronized(lock) { nextSeq - 1 }

    val hasPending: Boolean get() = synchronized(lock) { pending != null }

    /**
     * Offers a frame captured at [width]x[height]. Returns the stamped frame if accepted,
     * or null if dropped because its dimensions are not the current ones (e.g. it was
     * captured before a [resize] and arrived late). An accepted frame replaces any
     * pending frame, which is counted as dropped (latest wins).
     */
    fun offer(payload: T, width: Int, height: Int): StreamFrame<T>? = synchronized(lock) {
        if (width != currentWidth || height != currentHeight) {
            dropped++
            return null
        }
        val stamp = maxOf(clockMs(), lastStampMs)
        lastStampMs = stamp
        val frame = StreamFrame(nextSeq++, stamp, width, height, payload)
        if (pending != null) dropped++
        pending = frame
        frame
    }

    /**
     * Takes the pending frame if it is still fresh (age <= [ttlMs]); returns null when
     * there is none or it went stale (stale frames are dropped and counted).
     */
    fun poll(): StreamFrame<T>? = synchronized(lock) {
        val frame = freshPendingLocked() ?: return null
        pending = null
        delivered++
        frame
    }

    /** Like [poll] but leaves a fresh frame pending. A stale frame is still dropped. */
    fun peek(): StreamFrame<T>? = synchronized(lock) { freshPendingLocked() }

    /**
     * Changes the expected dimensions. Any pending frame was captured at the old size,
     * so it is invalidated (dropped and counted). Resizing to the current size is a no-op
     * and keeps the pending frame.
     */
    fun resize(width: Int, height: Int) {
        require(width > 0 && height > 0) { "dimensions must be > 0, was ${width}x$height" }
        synchronized(lock) {
            if (width == currentWidth && height == currentHeight) return
            currentWidth = width
            currentHeight = height
            if (pending != null) {
                pending = null
                dropped++
            }
        }
    }

    /** Drops the pending frame, if any (counted as dropped). */
    fun clear() {
        synchronized(lock) {
            if (pending != null) {
                pending = null
                dropped++
            }
        }
    }

    /** Pending frame if fresh; drops and counts it if stale. Caller holds [lock]. */
    private fun freshPendingLocked(): StreamFrame<T>? {
        val frame = pending ?: return null
        // Stamp is clamped monotonic, but the raw clock may still read behind it;
        // a negative age means "not stale", never an instant expiry.
        val age = clockMs() - frame.stampMs
        if (age > ttlMs) {
            pending = null
            dropped++
            return null
        }
        return frame
    }
}
