package com.rekanbridge.app

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** RekanBridge Protocol v1 crypto. Pure JVM (no Android APIs) so it can be host-tested. */
object Crypto {

    fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /** Manual HKDF-SHA256 (RFC 5869 extract+expand), exactly as in PROTOCOL.md. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmac(actualSalt, ikm)
        val out = ByteArray(length)
        var t = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val n = minOf(t.size, length - pos)
            System.arraycopy(t, 0, out, pos, n)
            pos += n
            counter++
        }
        return out
    }

    fun encKey(token: ByteArray, deviceId: String): ByteArray =
        hkdf(token, deviceId.toByteArray(Charsets.UTF_8), "rekanbridge-v1-enc".toByteArray(Charsets.UTF_8), 32)

    fun verifier(token: ByteArray, deviceId: String): ByteArray =
        hkdf(token, deviceId.toByteArray(Charsets.UTF_8), "rekanbridge-v1-relay-verifier".toByteArray(Charsets.UTF_8), 32)

    /** AES-256-GCM, random 12-byte IV. Returns (iv, ct+tag). */
    fun encrypt(key: ByteArray, plaintext: ByteArray): Pair<ByteArray, ByteArray> {
        val iv = ByteArray(12)
        SecureRandom().nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return iv to cipher.doFinal(plaintext)
    }

    fun decrypt(key: ByteArray, iv: ByteArray, ct: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(ct)
    }

    fun hmacHex(key: ByteArray, msg: String): String =
        hmac(key, msg.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun b64d(s: String): ByteArray {
        val t = s.trim()
        return try {
            Base64.getDecoder().decode(t)
        } catch (e: IllegalArgumentException) {
            Base64.getUrlDecoder().decode(t)
        }
    }

    fun b64urlNoPad(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
