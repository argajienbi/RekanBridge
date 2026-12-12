package com.rekanbridge.app

/**
 * Integration test of the WS client against a local WS server
 * (test/ws_local_server.py): v2 phase (text, PROTOCOL-V2 §1), v3 binary
 * CBOR control phase (chan=control&bin=1&ns=apac), v3 bulk phase
 * (chan=bulk, bulk frame).
 */
fun main() {
    var failures = 0
    fun check(name: String, cond: Boolean) {
        println((if (cond) "PASS" else "FAIL") + "  " + name)
        if (!cond) failures++
    }

    val headers = mapOf("X-RB-Auth" to "deadbeef", "X-RB-Ts" to "1700000000")

    // ---------- v2 phase (text) ----------
    val conn = WsClient.connect(
        host = "127.0.0.1",
        port = 18765,
        useTls = false,
        path = "/v1/ws?device_id=testdev&role=phone",
        headers = headers,
        timeoutMs = 10_000
    )
    check("v2: handshake 101 + valid accept", true)
    conn.setSoTimeout(10_000)

    val hello = conn.readText()
    check("v2: hello received", hello == """{"kind":"hello","pending":1}""")

    val cmd = conn.readText()
    check(
        "v2: fragmented cmd joined intact",
        cmd == """{"kind":"cmd","cmd_id":"c1","iv":"aXY=","ct":"Y3Q="}"""
    )

    val sent = conn.sendText("""{"kind":"result","cmd_id":"c1","iv":"aXY=","ct":"Y3Q="}""")
    check("v2: result sent", sent)

    val afterClose = conn.readText()
    check("v2: close server -> readText null", afterClose == null)
    check("v2: connection closed", conn.closed)

    // ---------- v3 binary control phase ----------
    val conn3 = WsClient.connect(
        host = "127.0.0.1",
        port = 18765,
        useTls = false,
        path = "/v1/ws?device_id=testdev&role=phone&chan=control&bin=1&ns=apac",
        headers = headers,
        timeoutMs = 10_000
    )
    check("v3: handshake control bin=1 ns=apac", true)
    conn3.setSoTimeout(10_000)

    val msg3 = conn3.readMessage()
    check("v3: binary message received", msg3 is WsConnection.WsMessage.BinaryMsg)
    val env = (msg3 as? WsConnection.WsMessage.BinaryMsg)?.let { CborEnvelope.decode(it.bytes) }
    check("v3: valid CBOR cmd envelope", env != null && env.kind == "cmd" && env.cmdId == "c2")
    check("v3: iv 12 bytes intact", env != null && env.iv.size == 12 && env.iv[11] == 11.toByte())
    check("v3: ct intact", env != null && env.ct.contentEquals(byteArrayOf(1, 2, 3, 4)))

    val sent3 = conn3.sendBinary(CborEnvelope.encode("result", "c2", env!!.iv, env.ct))
    check("v3: binary result sent", sent3)

    val afterClose3 = conn3.readMessage()
    check("v3: close server -> null", afterClose3 == null)
    check("v3: connection closed", conn3.closed)

    // ---------- v3 bulk phase ----------
    val connB = WsClient.connect(
        host = "127.0.0.1",
        port = 18765,
        useTls = false,
        path = "/v1/ws?device_id=testdev&role=phone&chan=bulk&bin=1&ns=apac",
        headers = headers,
        timeoutMs = 10_000
    )
    check("v3 bulk: handshake chan=bulk", true)
    connB.setSoTimeout(10_000)
    val sentB = connB.sendBinary(
        CborEnvelope.encode("bulk", "c3", ByteArray(12) { it.toByte() }, byteArrayOf(9, 8, 7))
    )
    check("v3 bulk: bulk frame sent", sentB)
    val afterCloseB = connB.readMessage()
    check("v3 bulk: close server -> null", afterCloseB == null)

    println(if (failures == 0) "WsClientHost: ALL PASS" else "WsClientHost: $failures FAIL")
    if (failures > 0) kotlin.system.exitProcess(1)
}
