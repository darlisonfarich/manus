package com.wangzan101.mika.cap.phone.display

import kotlin.math.abs

/**
 * 画面粗判,只用像素读取函数,不依赖安卓类(可在 JVM 上测)。
 * [pixel] 返回 (x, y) 处的 ARGB 颜色值。
 */
object FrameMath {
    const val GRID_W = 12
    const val GRID_H = 24
    private const val CELL_SAMPLES = 4
    private const val CELL_DELTA = 16
    private const val MIN_CELLS = 3
    private const val PAGE_SHARE = 0.25
    /** 全黑帧里容许的零星有色点,万分之几(360×800 的预览约 57 个点)。 */
    private const val STRAY_PER_10K = 2L
    private const val BLACK_LEVEL = 8

    /** 把画面切成 [GRID_W]×[GRID_H] 格,每格取 4×4 个点的平均亮度。 */
    fun lumaGrid(width: Int, height: Int, pixel: (Int, Int) -> Int): IntArray {
        val out = IntArray(GRID_W * GRID_H)
        val cw = width / GRID_W
        val ch = height / GRID_H
        if (cw == 0 || ch == 0) return out
        for (gy in 0 until GRID_H) for (gx in 0 until GRID_W) {
            var sum = 0L
            for (sy in 0 until CELL_SAMPLES) for (sx in 0 until CELL_SAMPLES) {
                sum += luma(pixel(gx * cw + sx * cw / CELL_SAMPLES, gy * ch + sy * ch / CELL_SAMPLES))
            }
            out[gy * GRID_W + gx] = (sum / (CELL_SAMPLES * CELL_SAMPLES)).toInt()
        }
        return out
    }

    /** 有足够多的格子明显变亮或变暗才算画面变了,光标闪烁这类小变化不算。 */
    fun differs(a: IntArray?, b: IntArray?): Boolean {
        if (a == null || b == null || a.size != b.size) return false
        return a.indices.count { abs(a[it] - b[it]) > CELL_DELTA } >= MIN_CELLS
    }

    /** 至少 [PAGE_SHARE] 的格子变了:换了一整页(或整屏在动),不是头像动图、光标、进度圈这类局部变化。 */
    fun pageChanged(a: IntArray?, b: IntArray?): Boolean {
        if (a == null || b == null || a.size != b.size) return false
        return a.indices.count { abs(a[it] - b[it]) > CELL_DELTA } >= a.size * PAGE_SHARE
    }

    /**
     * 整帧每个像素都看:每个通道都 > [BLACK_LEVEL] 的点不超过万分之 [STRAY_PER_10K] 才算全黑。
     * 防截屏的层在 Mika 的屏上被画成纯黑,一个有字的点都没有;深色主题(HyperOS 是纯黑底)总有成百上千个字和图标的点。
     * 以前只取 24×24 个点,细笔画的字正好落在点和点之间,一页能读的深色页面被当成黑帧,读和点全被拒(build 58)。
     * 找到足够多有颜色的点就提前结束,常见的非黑帧很快。
     */
    fun isBlack(width: Int, height: Int, pixel: (Int, Int) -> Int): Boolean {
        if (width <= 1 || height <= 1) return false
        val allowed = width.toLong() * height * STRAY_PER_10K / 10_000
        var lit = 0L
        for (y in 0 until height) for (x in 0 until width) {
            val p = pixel(x, y)
            if ((p shr 16 and 0xff) > BLACK_LEVEL || (p shr 8 and 0xff) > BLACK_LEVEL || (p and 0xff) > BLACK_LEVEL) {
                if (++lit > allowed) return false
            }
        }
        return true
    }

    private fun luma(p: Int) = ((p shr 16 and 0xff) * 3 + (p shr 8 and 0xff) * 6 + (p and 0xff)) / 10
}
