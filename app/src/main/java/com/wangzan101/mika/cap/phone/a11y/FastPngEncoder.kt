package com.wangzan101.mika.cap.phone.a11y

import android.graphics.Bitmap
import android.util.Log
import java.io.ByteArrayOutputStream

/**
 * Build 75: encoder PNG nativo (C++/zlib rápido, filtro None) para a foto da tela
 * virtual. Qualquer falha do caminho nativo (lib ausente, Bitmap HARDWARE/RGB_565,
 * alocação) cai no Bitmap.compress de sempre — comportamento idêntico ao anterior.
 */
internal object FastPngEncoder {
    private const val TAG = "FastPngEncoder"

    // Nível 3 usa deflate_fast no zlib (mesma família rápida do nível 1, arquivo menor).
    private const val DEFAULT_COMPRESSION_LEVEL = 3

    private val nativeLoaded: Boolean = try {
        System.loadLibrary("mika_screen_encoder")
        true
    } catch (e: UnsatisfiedLinkError) {
        Log.w(TAG, "Native PNG encoder unavailable; falling back to Bitmap.compress", e)
        false
    }

    fun encode(bitmap: Bitmap): ByteArray? {
        if (bitmap.isRecycled) return null

        if (nativeLoaded && bitmap.config == Bitmap.Config.ARGB_8888) {
            nativeEncodeBitmap(
                bitmap = bitmap,
                isPremultiplied = bitmap.isPremultiplied,
                compressionLevel = DEFAULT_COMPRESSION_LEVEL
            )?.let { return it }
        }

        if (bitmap.isRecycled) return null

        return try {
            val out = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                out.toByteArray()
            } else {
                null
            }
        } catch (_: IllegalStateException) {
            null
        }
    }

    @JvmStatic
    private external fun nativeEncodeBitmap(
        bitmap: Bitmap,
        isPremultiplied: Boolean,
        compressionLevel: Int
    ): ByteArray?
}
