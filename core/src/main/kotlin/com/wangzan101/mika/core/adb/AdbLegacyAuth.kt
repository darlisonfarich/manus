package com.wangzan101.mika.core.adb

import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature

/**
 * adbd's RSA authentication, used on the `adb tcpip` port (and over USB): the device sends AUTH(TOKEN) with 20 random
 * bytes; the client answers AUTH(SIGNATURE) with an RSA PKCS#1 v1.5 signature of the token treated as a SHA-1 digest
 * (what adb's `RSA_sign(NID_sha1, …)` produces). A key the device does not know gets a new TOKEN; the client may then
 * send AUTH(RSAPUBLICKEY), which shows the "Allow debugging?" dialog on the phone.
 *
 * Same key as wireless debugging ([AdbIdentity]): one identity, whichever port adbd offers.
 */
object AdbLegacyAuth {
    const val TOKEN = 1
    const val SIGNATURE = 2
    const val RSAPUBLICKEY = 3
    const val TOKEN_SIZE = 20

    /** DER prefix of a SHA-1 DigestInfo: the token goes where the 20-byte digest would. */
    private val SHA1_DIGEST_INFO = byteArrayOf(
        0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
    )

    fun sign(key: PrivateKey, token: ByteArray): ByteArray {
        require(token.size == TOKEN_SIZE) { "adb auth token must be $TOKEN_SIZE bytes, got ${token.size}" }
        return Signature.getInstance("NONEwithRSA").run {
            initSign(key)
            update(SHA1_DIGEST_INFO)
            update(token)
            sign()
        }
    }

    fun verify(key: PublicKey, token: ByteArray, signature: ByteArray): Boolean = runCatching {
        Signature.getInstance("NONEwithRSA").run {
            initVerify(key)
            update(SHA1_DIGEST_INFO)
            update(token)
            verify(signature)
        }
    }.getOrDefault(false)
}
