package com.rekanbridge.app

/** Host HKDF test: RFC 5869 case 1 vector + RekanBridge protocol vectors. */
fun hexToBytes(s: String): ByteArray =
    s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

fun main() {
    // RFC 5869 Test Case 1 (SHA-256)
    val ikm = ByteArray(22) { 0x0b }
    val salt = hexToBytes("000102030405060708090a0b0c")
    val info = hexToBytes("f0f1f2f3f4f5f6f7f8f9")
    val okm = Crypto.hkdf(ikm, salt, info, 42)
    val expected = "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"
    val got = Crypto.hex(okm)
    println("RFC5869 case1 OKM: $got")
    check(got == expected) { "RFC 5869 case 1 FAIL" }
    println("RFC5869 case1: PASS")

    // Protocol vectors: fixed device_id, token 0..31
    val deviceId = "0123456789abcdef"
    val token = ByteArray(32) { it.toByte() }
    println("enc_key : ${Crypto.hex(Crypto.encKey(token, deviceId))}")
    println("verifier: ${Crypto.hex(Crypto.verifier(token, deviceId))}")

    // AES-GCM round-trip
    val key = Crypto.encKey(token, deviceId)
    val plain = "{\"id\":\"x\",\"type\":\"status\"}".toByteArray(Charsets.UTF_8)
    val (iv, ct) = Crypto.encrypt(key, plain)
    val back = Crypto.decrypt(key, iv, ct)
    check(back.contentEquals(plain)) { "AES-GCM round-trip FAIL" }
    println("AES-GCM round-trip: PASS (iv=${Crypto.b64(iv)}, ct=${Crypto.b64(ct)})")
    println("X-RB-Auth example: ${Crypto.hmacHex(Crypto.verifier(token, deviceId), "$deviceId.1700000000")}")
}
