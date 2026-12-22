package com.wangzan101.mika.mcp

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream

internal fun compressPhoneScreenshot(png: ByteArray, maxBytes: Int): EncodedPhoneScreenshot? {
    if (png.size <= maxBytes) return EncodedPhoneScreenshot.Image(png, "image/png")
    val original = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return null
    var scaled = original
    try {
        return encodePhoneScreenshot(png, maxBytes) { quality, target ->
            val out = ByteArrayOutputStream()
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null
            if (out.size() <= target) out.toByteArray() else {
                val next = Bitmap.createScaledBitmap(scaled,
                    (scaled.width * 0.75).toInt().coerceAtLeast(1),
                    (scaled.height * 0.75).toInt().coerceAtLeast(1), true)
                if (scaled !== original && scaled !== next) scaled.recycle()
                scaled = next
                null
            }
        }
    } finally {
        if (scaled !== original) scaled.recycle()
        original.recycle()
    }
}

/** Build 88 print rápido: JPEG menor que o teto (base64 no JSON é o limite do Gadget Link —
 * CommandResult.Ok só carrega JsonElement, binário puro exigiria mudar o protocolo/servidor). */
internal fun shrinkJpeg(bytes: ByteArray, maxBytes: Int): ByteArray? {
    if (bytes.size <= maxBytes && bytes.size > 2 && bytes[0] == 0xFF.toByte()) return bytes
    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
    var scaled = bmp
    try {
        for (quality in intArrayOf(72, 60, 48, 36)) {
            val out = ByteArrayOutputStream()
            if (scaled.compress(Bitmap.CompressFormat.JPEG, quality, out) && out.size() <= maxBytes)
                return out.toByteArray()
            val next = Bitmap.createScaledBitmap(scaled,
                (scaled.width * 0.8).toInt().coerceAtLeast(1),
                (scaled.height * 0.8).toInt().coerceAtLeast(1), true)
            if (scaled !== bmp) scaled.recycle()
            scaled = next
        }
        val out = ByteArrayOutputStream()
        return if (scaled.compress(Bitmap.CompressFormat.JPEG, 30, out) && out.size() <= maxBytes) out.toByteArray() else null // teto é contrato, nunca estourar
    } finally { if (scaled !== bmp) scaled.recycle(); bmp.recycle() }
}
