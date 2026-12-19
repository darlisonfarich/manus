package com.wangzan101.mika.core.live

import kotlin.math.roundToInt

/** Maps points between streamed frame pixels and device/display pixels (same aspect, scaled). */
object StreamCoords {
    data class Point(val x: Int, val y: Int)
    data class Size(val width: Int, val height: Int) {
        init { require(width > 0 && height > 0) { "size must be > 0" } }
    }
    /** Stream size: short side capped at [shortSideCap], never upscale. */
    fun streamSize(src: Size, shortSideCap: Int = 540): Size {
        require(shortSideCap > 0)
        val short = minOf(src.width, src.height)
        if (short <= shortSideCap) return src
        val s = shortSideCap.toDouble() / short
        return Size(maxOf(1, (src.width * s).roundToInt()), maxOf(1, (src.height * s).roundToInt()))
    }
    fun toDevice(p: Point, stream: Size, device: Size): Point = Point(
        scale(p.x, stream.width, device.width), scale(p.y, stream.height, device.height))
    fun toStream(p: Point, device: Size, stream: Size): Point = Point(
        scale(p.x, device.width, stream.width), scale(p.y, device.height, stream.height))
    /** Normalized 0..999 (a11y bounds convention) to device pixels. */
    fun normalizedToDevice(nx: Int, ny: Int, device: Size): Point = Point(
        (nx.coerceIn(0, 999) / 999.0 * (device.width - 1)).roundToInt(),
        (ny.coerceIn(0, 999) / 999.0 * (device.height - 1)).roundToInt())
    private fun scale(v: Int, from: Int, to: Int): Int =
        if (from <= 1 || to <= 1) 0 else (v.coerceIn(0, from - 1).toDouble() / (from - 1) * (to - 1)).roundToInt()
}
