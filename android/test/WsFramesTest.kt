package com.rekanbridge.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** Host test for RFC 6455 WS framing: §5.7 vectors, masking, fragmentation, ping/pong, limits. */
fun main() {
    var failures = 0
    fun check(name: String, cond: Boolean) {
        println((if (cond) "PASS" else "FAIL") + "  " + name)
        if (!cond) failures++
    }

    // Sec-WebSocket-Accept: RFC 6455 §1.3 vector
    check(
        "acceptKey RFC6455 vector",
        WsFrames.acceptKey("dGhlIHNhbXBsZSBub25jZQ==") == "s3pPLMBiTxaQ9kYGzzhZRbK+xOo="
    )

    // Unmasked text frame "Hello": 81 05 48 65 6c 6c 6f (RFC 6455 §5.7)
    val plain = WsFrames.encodeFrame(WsFrames.OP_TEXT, "Hello".toByteArray(), null)
    check(
        "encode plain text RFC6455 vector",
        plain.contentEquals(byteArrayOf(0x81.toByte(), 0x05, 0x48, 0x65, 0x6c, 0x6c, 0x6f))
    )

    // Masked text frame "Hello" mask 37 fa 21 3d:
    // 81 85 37 fa 21 3d 7f 9f 4d 51 58 (RFC 6455 §5.7)
    val mask = byteArrayOf(0x37, 0xfa.toByte(), 0x21, 0x3d)
    val masked = WsFrames.encodeText("Hello", mask)
    check(
        "encode masked text RFC6455 vector",
        masked.contentEquals(
            byteArrayOf(
                0x81.toByte(), 0x85.toByte(), 0x37, 0xfa.toByte(), 0x21, 0x3d,
                0x7f, 0x9f.toByte(), 0x4d, 0x51, 0x58
            )
        )
    )

    // Decode a masked frame (a masking server is handled too)
    val r1 = WsFrameReader(ByteArrayInputStream(masked))
    val m1 = r1.next()
    check("decode masked -> Hello", m1 is WsFrameReader.Incoming.Text && m1.text == "Hello")

    // Fragmentation: "Hel" (FIN=0) + continuation "lo" (FIN=1) -> "Hello"
    val frag = ByteArrayOutputStream()
    frag.write(WsFrames.encodeFrame(WsFrames.OP_TEXT, "Hel".toByteArray(), null, fin = false))
    frag.write(WsFrames.encodeFrame(WsFrames.OP_CONTINUATION, "lo".toByteArray(), null, fin = true))
    val r2 = WsFrameReader(ByteArrayInputStream(frag.toByteArray()))
    val m2 = r2.next()
    check("fragmentation joined -> Hello", m2 is WsFrameReader.Incoming.Text && m2.text == "Hello")

    // Ping interrupts fragmentation: returned first, fragmentation continues after
    val interleave = ByteArrayOutputStream()
    interleave.write(WsFrames.encodeFrame(WsFrames.OP_TEXT, "Hel".toByteArray(), null, fin = false))
    interleave.write(WsFrames.encodeFrame(WsFrames.OP_PING, "p".toByteArray(), null))
    interleave.write(WsFrames.encodeFrame(WsFrames.OP_CONTINUATION, "lo".toByteArray(), null, fin = true))
    val r3 = WsFrameReader(ByteArrayInputStream(interleave.toByteArray()))
    val first = r3.next()
    check("ping interrupts fragmentation", first is WsFrameReader.Incoming.Ping && first.payload.contentEquals("p".toByteArray()))
    val second = r3.next()
    check("fragmentation continues after ping", second is WsFrameReader.Incoming.Text && second.text == "Hello")

    // Pong encode/decode
    val pong = WsFrames.encodePong("rb".toByteArray(), mask)
    val r4 = WsFrameReader(ByteArrayInputStream(pong))
    val m4 = r4.next()
    check("pong round-trip", m4 is WsFrameReader.Incoming.Pong && m4.payload.contentEquals("rb".toByteArray()))

    // Close: code 4000 "replaced" (relay closes the old phone connection, §1)
    val close = WsFrames.encodeClose(4000, "replaced", mask)
    val r5 = WsFrameReader(ByteArrayInputStream(close))
    val m5 = r5.next()
    check(
        "close 4000 replaced",
        m5 is WsFrameReader.Incoming.Close && m5.code == 4000 && m5.reason == "replaced"
    )

    // Lengths 126 (2 bytes) and 127 (8 bytes)
    val mid = "x".repeat(300)
    val r6 = WsFrameReader(ByteArrayInputStream(WsFrames.encodeText(mid, mask)))
    val m6 = r6.next()
    check("payload 300 bytes (len 126)", m6 is WsFrameReader.Incoming.Text && m6.text == mid)

    val big = "y".repeat(70_000)
    val r7 = WsFrameReader(ByteArrayInputStream(WsFrames.encodeText(big, mask)))
    val m7 = r7.next()
    check("payload 70000 bytes (len 127)", m7 is WsFrameReader.Incoming.Text && m7.text == big)

    // 1.5 MB message limit: a giant frame is rejected by the protocol
    val hugeHeader = WsFrames.encodeFrame(WsFrames.OP_TEXT, ByteArray(1_500_001), null)
    val r8 = WsFrameReader(ByteArrayInputStream(hugeHeader))
    val rejected = try {
        r8.next(); false
    } catch (e: WsProtocolException) {
        true
    }
    check("message >1.5MB rejected", rejected)

    // Fragmentation whose total exceeds the limit is rejected
    val fragHuge = ByteArrayOutputStream()
    fragHuge.write(WsFrames.encodeFrame(WsFrames.OP_TEXT, ByteArray(900_000), null, fin = false))
    fragHuge.write(WsFrames.encodeFrame(WsFrames.OP_CONTINUATION, ByteArray(900_000), null, fin = true))
    val r9 = WsFrameReader(ByteArrayInputStream(fragHuge.toByteArray()))
    val rejected2 = try {
        r9.next(); false
    } catch (e: WsProtocolException) {
        true
    }
    check("fragmentation total >1.5MB rejected", rejected2)

    // Backoff 1→2→5→10→30 + jitter
    check("backoff fail1 ~1s", WsBackoff.delayMs(1, 0.5) == 1000L)
    check("backoff fail2 ~2s", WsBackoff.delayMs(2, 0.5) == 2000L)
    check("backoff fail3 ~5s", WsBackoff.delayMs(3, 0.5) == 5000L)
    check("backoff fail4 ~10s", WsBackoff.delayMs(4, 0.5) == 10000L)
    check("backoff fail5 ~30s", WsBackoff.delayMs(5, 0.5) == 30000L)
    check("backoff fail9 stays 30s", WsBackoff.delayMs(9, 0.5) == 30000L)
    check("backoff jitter low 0.8x", WsBackoff.delayMs(1, 0.0) == 800L)
    check("backoff jitter high <1.2x", WsBackoff.delayMs(1, 0.999) in 1199..1200)

    println(if (failures == 0) "WsFrames: ALL PASS" else "WsFrames: $failures FAIL")
    if (failures > 0) kotlin.system.exitProcess(1)
}
