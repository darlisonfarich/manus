package com.wangzan101.mika.core.adb

import java.nio.ByteBuffer

/**
 * Build 66: the copy of the app's adb key (PKCS#8) and its wireless-paired flag that the helper keeps as shell under
 * /data/local/tmp, where uninstalling the app does not reach. adbd's keystore keeps the public keys it authorized (on
 * the POCO X8 Pro several "mika@<model>" entries survive a reinstall), so a reinstall that imports this key is accepted
 * without the "Allow USB debugging?" dialog.
 *
 * Security: the key grants an adb shell, and the file is readable by shell only (dir 0700, file 0600), so whoever can
 * read it already has that shell.
 *
 * Format: "MKAK", version 1, flags (bit 0 = paired), u32 big-endian key length, key bytes. Anything else decodes to null.
 */
class AdbKeyCopy(val pkcs8: ByteArray, val paired: Boolean) {
    fun encode(): ByteArray = ByteBuffer.allocate(HEADER + pkcs8.size)
        .put(MAGIC).put(VERSION).put(if (paired) FLAG_PAIRED else 0.toByte()).putInt(pkcs8.size).put(pkcs8).array()

    companion object {
        /** An RSA-2048 PKCS#8 key is about 1.2 KiB; this bounds what the helper stores or hands back. */
        const val MAX_BYTES = 16 * 1024
        private val MAGIC = "MKAK".toByteArray(Charsets.US_ASCII)
        private const val VERSION: Byte = 1
        private const val FLAG_PAIRED: Byte = 1
        private const val HEADER = 4 + 1 + 1 + 4

        fun decode(bytes: ByteArray?): AdbKeyCopy? {
            if (bytes == null || bytes.size <= HEADER || bytes.size > MAX_BYTES) return null
            val b = ByteBuffer.wrap(bytes)
            val magic = ByteArray(MAGIC.size).also { b.get(it) }
            if (!magic.contentEquals(MAGIC) || b.get() != VERSION) return null
            val flags = b.get()
            val len = b.getInt()
            if (len <= 0 || len != b.remaining()) return null
            return AdbKeyCopy(ByteArray(len).also { b.get(it) }, flags.toInt() and FLAG_PAIRED.toInt() != 0)
        }
    }
}
