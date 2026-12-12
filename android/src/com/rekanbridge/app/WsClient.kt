package com.rekanbridge.app

import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * RFC 6455 WebSocket client over SSLSocket (wss) or a plain Socket (ws,
 * test-local relay only). Pure JVM so it can be host-tested against a
 * local WS server: test/WsClientHostTest.kt.
 *
 * The upgrade handshake carries the same auth headers as HTTP v1
 * (X-RB-Auth/X-RB-Ts from Crypto.verifier). Outgoing text frames are
 * masked, protocol pings are auto-answered with pong, close with close.
 */
class WsConnection internal constructor(
    private val socket: Socket,
    private val input: BufferedInputStream,
    private val output: OutputStream
) {

    companion object {
        /** Total limit for one send (queue + write) before the connection is declared dead. */
        const val SEND_TIMEOUT_MS = 3_000L
        /** Writer queue capacity; full = stuck connection, closed. */
        const val WRITE_QUEUE_CAPACITY = 8
        /** Limit for waiting on the close frame to flush before force-closing the socket. */
        const val CLOSE_FLUSH_MS = 500L
    }

    private val reader = WsFrameReader(input)
    private val random = SecureRandom()

    @Volatile var closed: Boolean = false
        private set

    /** Time (ms) of the last incoming message (text/pong/ping) — for half-open detection. */
    @Volatile var lastRxMs: Long = System.currentTimeMillis()
        private set

    /**
     * Single writer thread per connection (v0.3.1): every outgoing frame
     * (text/binary/ping/pong/close) goes through this bounded queue so
     * ordering holds and calling threads (including the command executor)
     * never block on a half-open socket. soTimeout only bounds reads; a
     * stuck write is now bounded by SEND_TIMEOUT_MS — past that limit the
     * connection is marked closed and the socket is closed (closing the
     * socket wakes a writer held in write).
     */
    private class WriteJob(val bytes: ByteArray) {
        val done = CountDownLatch(1)
        val success = AtomicBoolean(false)
        fun finish(ok: Boolean) {
            success.set(ok)
            done.countDown()
        }
    }

    private val writeQueue = ArrayBlockingQueue<WriteJob>(WRITE_QUEUE_CAPACITY)

    private val writerThread = Thread({ writerLoop() }, "rekanbridge-ws-writer").apply {
        isDaemon = true
        start()
    }

    private fun writerLoop() {
        while (true) {
            val job = try {
                writeQueue.poll(100, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                if (closed) break else continue
            }
            if (job == null) {
                if (closed) break
                continue
            }
            try {
                output.write(job.bytes)
                output.flush()
                job.finish(true)
            } catch (e: Exception) {
                job.finish(false)
                closeSocket()
                break
            }
        }
        failPendingJobs()
    }

    /** Fail every still-queued job (the connection is already dead). */
    private fun failPendingJobs() {
        while (true) {
            val job = writeQueue.poll() ?: return
            job.finish(false)
        }
    }

    fun setSoTimeout(ms: Int) {
        try { socket.soTimeout = ms } catch (e: Exception) { /* socket already closed */ }
    }

    private fun maskKey(): ByteArray = ByteArray(4).also { random.nextBytes(it) }

    /**
     * Queue one frame and wait for it to be written, [timeoutMs] total max.
     * Full queue / timeout / write failure -> connection closed, false.
     */
    private fun writeFrame(bytes: ByteArray, timeoutMs: Long = SEND_TIMEOUT_MS): Boolean {
        if (closed) return false
        val job = WriteJob(bytes)
        val deadline = System.currentTimeMillis() + timeoutMs
        val offered = try {
            writeQueue.offer(job, timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!offered) {
            closeSocket()
            return false
        }
        val remaining = deadline - System.currentTimeMillis()
        val completed = try {
            remaining > 0 && job.done.await(remaining, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!completed) {
            // Stuck write (half-open socket): close the socket so the
            // writer wakes and the reconnect loop takes over.
            closeSocket()
            return false
        }
        return job.success.get()
    }

    fun sendText(text: String): Boolean = writeFrame(WsFrames.encodeText(text, maskKey()))

    /** v3 §1.2: CBOR binary frame (masked like other client frames). */
    fun sendBinary(bytes: ByteArray): Boolean =
        writeFrame(WsFrames.encodeFrame(WsFrames.OP_BINARY, bytes, maskKey()))

    sealed class WsMessage {
        data class TextMsg(val text: String) : WsMessage()
        data class BinaryMsg(val bytes: ByteArray) : WsMessage()
    }

    /**
     * Read the next message (text or binary); ping is answered with pong,
     * pong is recorded. Null when the server closes the connection.
     * [SocketTimeoutException] propagates so the caller can housekeep.
     */
    fun readMessage(): WsMessage? {
        while (true) {
            when (val msg = reader.next()) {
                is WsFrameReader.Incoming.Text -> {
                    lastRxMs = System.currentTimeMillis()
                    return WsMessage.TextMsg(msg.text)
                }
                is WsFrameReader.Incoming.Binary -> {
                    lastRxMs = System.currentTimeMillis()
                    return WsMessage.BinaryMsg(msg.bytes)
                }
                is WsFrameReader.Incoming.Ping -> {
                    lastRxMs = System.currentTimeMillis()
                    sendPong(msg.payload)
                }
                is WsFrameReader.Incoming.Pong -> {
                    lastRxMs = System.currentTimeMillis()
                }
                is WsFrameReader.Incoming.Close -> {
                    writeFrame(WsFrames.encodeClose(1000, "", maskKey()), CLOSE_FLUSH_MS)
                    closeSocket()
                    return null
                }
            }
        }
    }

    fun sendPing(): Boolean = writeFrame(WsFrames.encodePing("rb".toByteArray(Charsets.US_ASCII), maskKey()))

    fun sendPong(payload: ByteArray): Boolean = writeFrame(WsFrames.encodePong(payload, maskKey()))

    /**
     * Read the next text message; ping is answered with pong, pong is
     * recorded, binary is ignored. Returns null when the server closes
     * the connection. [SocketTimeoutException] propagates so the caller
     * can housekeep.
     */
    fun readText(): String? {
        while (true) {
            when (val msg = reader.next()) {
                is WsFrameReader.Incoming.Text -> {
                    lastRxMs = System.currentTimeMillis()
                    return msg.text
                }
                is WsFrameReader.Incoming.Ping -> {
                    lastRxMs = System.currentTimeMillis()
                    sendPong(msg.payload)
                }
                is WsFrameReader.Incoming.Pong -> {
                    lastRxMs = System.currentTimeMillis()
                }
                is WsFrameReader.Incoming.Binary -> {
                    lastRxMs = System.currentTimeMillis()
                    // The v2 protocol is text-only; binary is ignored.
                }
                is WsFrameReader.Incoming.Close -> {
                    writeFrame(WsFrames.encodeClose(1000, "", maskKey()), CLOSE_FLUSH_MS)
                    closeSocket()
                    return null
                }
            }
        }
    }

    /**
     * Clean close: send close (waited on for at most CLOSE_FLUSH_MS) then
     * close the socket. Never hangs; safe to call repeatedly.
     */
    fun close(code: Int = 1000, reason: String = "") {
        if (closed) return
        writeFrame(WsFrames.encodeClose(code, reason, maskKey()), CLOSE_FLUSH_MS)
        closeSocket()
    }

    fun closeSocket() {
        closed = true
        // Closing the socket wakes a writer held in write;
        // interrupt wakes a writer waiting on the queue.
        try { socket.close() } catch (e: Exception) { /* ignore */ }
        try { writerThread.interrupt() } catch (e: Exception) { /* ignore */ }
        failPendingJobs()
    }
}

object WsClient {

    /**
     * Connect and perform the upgrade handshake. [path] includes the
     * query, e.g. "/v1/ws?device_id=..&role=phone". [headers] are extra
     * headers (auth). Throws IOException when the handshake fails/is rejected.
     */
    fun connect(
        host: String,
        port: Int,
        useTls: Boolean,
        path: String,
        headers: Map<String, String>,
        timeoutMs: Int = 10_000
    ): WsConnection {
        val socket: Socket = if (useTls) {
            val ssl = SSLSocketFactory.getDefault().createSocket() as SSLSocket
            // Hostname verification + SNI on par with v1 HttpsURLConnection:
            // a raw SSLSocket does not verify the hostname automatically.
            val params = ssl.sslParameters
            params.serverNames = listOf(javax.net.ssl.SNIHostName(host))
            params.endpointIdentificationAlgorithm = "HTTPS"
            ssl.sslParameters = params
            ssl.connect(InetSocketAddress(host, port), timeoutMs)
            ssl.soTimeout = timeoutMs
            ssl.startHandshake()
            ssl
        } else {
            val plain = Socket()
            plain.connect(InetSocketAddress(host, port), timeoutMs)
            plain
        }
        socket.soTimeout = timeoutMs
        try {
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val output = socket.getOutputStream()

            val keyBytes = ByteArray(16)
            SecureRandom().nextBytes(keyBytes)
            val key = Base64.getEncoder().encodeToString(keyBytes)

            val hostHeader = if ((useTls && port == 443) || (!useTls && port == 80)) host else "$host:$port"
            val req = StringBuilder()
            req.append("GET ").append(path).append(" HTTP/1.1\r\n")
            req.append("Host: ").append(hostHeader).append("\r\n")
            req.append("Upgrade: websocket\r\n")
            req.append("Connection: Upgrade\r\n")
            req.append("Sec-WebSocket-Key: ").append(key).append("\r\n")
            req.append("Sec-WebSocket-Version: 13\r\n")
            for ((k, v) in headers) {
                req.append(k).append(": ").append(v).append("\r\n")
            }
            req.append("\r\n")
            output.write(req.toString().toByteArray(Charsets.US_ASCII))
            output.flush()

            val headerText = readHeaders(input)
            val lines = headerText.split("\r\n")
            val statusLine = lines.firstOrNull() ?: ""
            if (!statusLine.contains(" 101")) {
                throw IOException("WebSocket handshake rejected: $statusLine")
            }
            var accept: String? = null
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                val name = line.substring(0, idx).trim()
                val value = line.substring(idx + 1).trim()
                if (name.equals("Sec-WebSocket-Accept", ignoreCase = true)) accept = value
            }
            val expected = WsFrames.acceptKey(key)
            if (accept == null || accept != expected) {
                throw IOException("Sec-WebSocket-Accept mismatch")
            }
            return WsConnection(socket, input, output)
        } catch (e: Exception) {
            try { socket.close() } catch (ignored: Exception) { /* ignore */ }
            throw e
        }
    }

    /** Read HTTP headers up to \r\n\r\n from the same stream as the frames. */
    private fun readHeaders(input: BufferedInputStream): String {
        val sb = StringBuilder()
        var state = 0 // bytes of the \r\n\r\n pattern matched so far
        val pattern = charArrayOf('\r', '\n', '\r', '\n')
        var total = 0
        while (true) {
            val b = input.read()
            if (b < 0) throw IOException("Connection closed during handshake")
            total++
            if (total > 16_384) throw IOException("Handshake headers too large")
            sb.append(b.toChar())
            state = if (b.toChar() == pattern[state]) state + 1 else if (b.toChar() == '\r') 1 else 0
            if (state == 4) break
        }
        return sb.toString()
    }
}

/** WS reconnect backoff: 1→2→5→10→30 s + ±20% jitter. */
object WsBackoff {

    private val BASE_MS = longArrayOf(1_000, 2_000, 5_000, 10_000, 30_000)

    /** [failures] = consecutive failure count (>=1). [rand] in [0,1). */
    fun delayMs(failures: Int, rand: Double): Long {
        val idx = (failures - 1).coerceIn(0, BASE_MS.size - 1)
        val base = BASE_MS[idx]
        val factor = 0.8 + 0.4 * rand.coerceIn(0.0, 0.999999)
        return (base * factor).toLong().coerceAtLeast(100)
    }
}
