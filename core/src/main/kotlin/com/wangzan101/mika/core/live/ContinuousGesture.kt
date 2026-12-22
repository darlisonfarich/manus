package com.wangzan101.mika.core.live

/**
 * Pure (Android-free) state machine for one continuous Joyride gesture.
 *
 * The platform layer translates each [Segment] into e.g. a StrokeDescription
 * and reports the dispatch result through the supplied callback exactly once.
 * A segment is *pending* from dispatch until that callback runs; while pending,
 * concurrent down/move/up calls are rejected (cancel/watchdog are latched and
 * take effect as soon as the pending segment completes).
 *
 * Rules:
 * - down: id must be > every id seen before; 16 ms, willContinue=true.
 * - move: 32 ms, willContinue=true; moving to the current point is a no-op
 *   that returns true and dispatches nothing.
 * - up: released at the last known coordinate (caller coordinates are ignored),
 *   1 ms, willContinue=false.
 * - cancel: tombstones the id (it can never be reused), is idempotent, and
 *   releases an active/pending gesture of that id. Cancelling an old id never
 *   disturbs a newer active gesture.
 * - watchdog: absolute 10 s from the accepted down; moves never renew it. On
 *   expiry the gesture is released like an up.
 * - a failed release is never retried and never replaced by a new tap; the
 *   machine is poisoned ([State.FAILED]) because the finger may still be down
 *   on the platform side, so no further gesture may start on this instance.
 * - a failed move also poisons (the finger's real position is unknown);
 *   a failed down ends the gesture (id tombstoned), with no retry.
 * - non-finite coordinates are rejected without dispatching or tombstoning.
 * - an exception from dispatch or the scheduler poisons ([State.FAILED])
 *   instead of propagating/trapping the machine mid-segment.
 * - if a dispatch callback never comes, a per-segment timeout
 *   ([CALLBACK_TIMEOUT_MS], armed via the scheduler, after the watchdog so
 *   a latched release gets its chance first) poisons the machine; a late
 *   callback after that is ignored.
 */
class ContinuousGesture(
    private val dispatch: (Segment, (Boolean) -> Unit) -> Unit,
    private val scheduler: Scheduler,
) {
    data class Point(val x: Float, val y: Float)

    data class Segment(
        val points: List<Point>,
        val durationMs: Long,
        val willContinue: Boolean,
    )

    fun interface Cancellable {
        fun cancel()
    }

    /** Minimal clock seam so tests can drive the watchdog deterministically. */
    fun interface Scheduler {
        fun schedule(delayMs: Long, task: () -> Unit): Cancellable
    }

    enum class State { IDLE, PENDING_DOWN, ACTIVE, PENDING_MOVE, PENDING_RELEASE, FAILED }

    private enum class PendingKind { DOWN, MOVE, RELEASE }

    private val lock = Any()
    private var state: State = State.IDLE
    private var lastId: Long = Long.MIN_VALUE
    private var activeId: Long? = null
    private var lastPoint: Point? = null
    private var pendingTarget: Point? = null
    private var releaseRequested: Boolean = false
    private var watchdog: Cancellable? = null
    private var callbackTimeout: Cancellable? = null
    private var generation: Long = 0

    val currentState: State get() = synchronized(lock) { state }
    val isPending: Boolean
        get() = synchronized(lock) {
            state == State.PENDING_DOWN || state == State.PENDING_MOVE ||
                state == State.PENDING_RELEASE
        }

    fun down(id: Long, x: Float, y: Float): Boolean = synchronized(lock) {
        if (!x.isFinite() || !y.isFinite()) return false
        if (state != State.IDLE || id <= lastId) return false
        lastId = id
        activeId = id
        lastPoint = Point(x, y)
        releaseRequested = false
        // Absolute watchdog: armed once here, never renewed by moves.
        try {
            watchdog = scheduler.schedule(WATCHDOG_MS) { onWatchdog(id) }
        } catch (e: Exception) {
            finishLocked(poisoned = true)
            return false
        }
        dispatchLocked(PendingKind.DOWN, Segment(listOf(Point(x, y)), DOWN_MS, true))
    }

    fun move(id: Long, x: Float, y: Float): Boolean = synchronized(lock) {
        if (!x.isFinite() || !y.isFinite()) return false
        if (state != State.ACTIVE || id != activeId) return false
        val from = lastPoint ?: return false
        val to = Point(x, y)
        if (to == from) return true // no-op, dispatches nothing
        pendingTarget = to
        dispatchLocked(PendingKind.MOVE, Segment(listOf(from, to), MOVE_MS, true))
    }

    fun up(id: Long): Boolean = synchronized(lock) {
        if (state != State.ACTIVE || id != activeId) return false
        dispatchReleaseLocked()
    }

    /**
     * Idempotent. Tombstones [id]: a future down with this (or any older) id is
     * rejected. Releasing happens immediately when active, or is latched while
     * a segment for this id is pending.
     */
    fun cancel(id: Long): Boolean = synchronized(lock) {
        if (state == State.FAILED) return true
        if (id > lastId) lastId = id // tombstone a not-yet-started id
        if (id != activeId) return true // old/unknown id: never disturb current
        when (state) {
            State.ACTIVE -> dispatchReleaseLocked()
            State.PENDING_DOWN, State.PENDING_MOVE -> releaseRequested = true
            else -> Unit // PENDING_RELEASE / IDLE: already ending/ended
        }
        true
    }

    private fun onWatchdog(id: Long) {
        synchronized(lock) {
            if (id != activeId) return
            when (state) {
                State.ACTIVE -> dispatchReleaseLocked()
                State.PENDING_DOWN, State.PENDING_MOVE -> releaseRequested = true
                else -> Unit
            }
        }
    }

    private fun dispatchReleaseLocked(): Boolean {
        val at = lastPoint ?: return false
        // Same coordinate for both points: a stationary 1 ms final segment.
        return dispatchLocked(PendingKind.RELEASE, Segment(listOf(at, at), UP_MS, false))
    }

    /**
     * Caller must hold [lock]. The callback may run synchronously or later.
     * Returns false (and poisons) if dispatch/scheduler throws; true if the
     * segment was handed off, whatever the eventual callback says.
     */
    private fun dispatchLocked(kind: PendingKind, segment: Segment): Boolean {
        state = when (kind) {
            PendingKind.DOWN -> State.PENDING_DOWN
            PendingKind.MOVE -> State.PENDING_MOVE
            PendingKind.RELEASE -> State.PENDING_RELEASE
        }
        val gen = ++generation
        var completed = false
        try {
            callbackTimeout?.cancel()
            callbackTimeout = scheduler.schedule(CALLBACK_TIMEOUT_MS) {
                synchronized(lock) {
                    // Callback never came: finger state unknown, poison.
                    if (!completed && gen == generation) {
                        completed = true
                        finishLocked(poisoned = true)
                    }
                }
            }
            dispatch(segment) { success ->
                synchronized(lock) {
                    if (completed || gen != generation) return@synchronized
                    completed = true
                    try { callbackTimeout?.cancel() } catch (e: Exception) { /* timeout is gen-guarded */ }
                    callbackTimeout = null
                    onDispatchCompleteLocked(kind, success)
                }
            }
        } catch (e: Exception) {
            // Even if the callback already ran, a throw leaves platform state
            // ambiguous: poison rather than trap or pretend success.
            if (state != State.FAILED) finishLocked(poisoned = true)
            return false
        }
        return true
    }

    private fun onDispatchCompleteLocked(kind: PendingKind, success: Boolean) {
        when (kind) {
            PendingKind.DOWN -> {
                if (!success) return finishLocked(poisoned = false)
                if (releaseRequested) dispatchReleaseLocked() else state = State.ACTIVE
            }
            PendingKind.MOVE -> {
                if (!success) return finishLocked(poisoned = true)
                lastPoint = pendingTarget ?: lastPoint
                pendingTarget = null
                if (releaseRequested) dispatchReleaseLocked() else state = State.ACTIVE
            }
            PendingKind.RELEASE -> {
                // Never retry a failed release, never synthesize a new tap.
                finishLocked(poisoned = !success)
            }
        }
    }

    private fun finishLocked(poisoned: Boolean) {
        generation++ // any late callback/timeout for the old segment is ignored
        try { watchdog?.cancel() } catch (e: Exception) { /* already finishing */ }
        watchdog = null
        try { callbackTimeout?.cancel() } catch (e: Exception) { /* already finishing */ }
        callbackTimeout = null
        activeId = null
        lastPoint = null
        pendingTarget = null
        releaseRequested = false
        state = if (poisoned) State.FAILED else State.IDLE
    }

    companion object {
        const val DOWN_MS = 16L
        const val MOVE_MS = 32L
        const val UP_MS = 1L
        const val WATCHDOG_MS = 10_000L
        /** No callback within this after a dispatch: poison. After the watchdog. */
        const val CALLBACK_TIMEOUT_MS = 15_000L
    }
}
