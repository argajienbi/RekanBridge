package com.rekanbridge.app

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.CountDownLatch

/**
 * Host test for the time-bounded WS writer (v0.3.1): an output stream that
 * accepts then goes silent (half-open socket) must not block sendBinary
 * longer than the send bound — it must return false and the connection is
 * marked closed. A normal stream still sends, and close() does not hang.
 */
fun main() {
    var failures = 0
    fun check(name: String, cond: Boolean) {
        println((if (cond) "PASS" else "FAIL") + "  " + name)
        if (!cond) failures++
    }

    fun fakeConnection(out: OutputStream): WsConnection = WsConnection(
        Socket(),
        BufferedInputStream(ByteArrayInputStream(ByteArray(0))),
        out
    )

    // Normal stream: send succeeds, frame bytes written, close is fast.
    val sink = ByteArrayOutputStream()
    val okConn = fakeConnection(sink)
    val t0 = System.currentTimeMillis()
    val sent = okConn.sendBinary(byteArrayOf(1, 2, 3))
    check("normal: sendBinary true", sent)
    check("normal: frame written", sink.size() > 3)
    check("normal: not closed yet", !okConn.closed)
    val sentText = okConn.sendText("hello")
    check("normal: sendText true", sentText)
    okConn.close()
    val closeMs = System.currentTimeMillis() - t0
    check("normal: closed after close()", okConn.closed)
    check("normal: close does not hang (<2 s)", closeMs < 2_000)
    check("normal: send after close is false", !okConn.sendText("again"))

    // Stuck stream: write hangs forever (until interrupted).
    val never = CountDownLatch(1)
    val stuckOut = object : OutputStream() {
        override fun write(b: Int) {
            try {
                never.await()
            } catch (e: InterruptedException) {
                throw IOException("interrupted")
            }
        }

        override fun write(b: ByteArray) {
            try {
                never.await()
            } catch (e: InterruptedException) {
                throw IOException("interrupted")
            }
        }
    }
    val stuckConn = fakeConnection(stuckOut)
    val t1 = System.currentTimeMillis()
    val sentStuck = stuckConn.sendBinary(byteArrayOf(9, 9, 9, 9))
    val stuckMs = System.currentTimeMillis() - t1
    check("stuck: sendBinary returns false", !sentStuck)
    check("stuck: returns within <5 s (3 s bound)", stuckMs < 5_000)
    check("stuck: connection marked closed", stuckConn.closed)
    val t2 = System.currentTimeMillis()
    val sentAfter = stuckConn.sendText("after stuck")
    check("stuck: next send is false immediately", !sentAfter && System.currentTimeMillis() - t2 < 1_000)
    val t3 = System.currentTimeMillis()
    stuckConn.close()
    check("stuck: close() does not hang", System.currentTimeMillis() - t3 < 2_000)

    println(if (failures == 0) "WsWriter: ALL PASS" else "WsWriter: $failures FAIL")
    if (failures > 0) kotlin.system.exitProcess(1)
}
