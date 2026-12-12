package com.rekanbridge.app

import java.io.EOFException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Base64

/**
 * Pure JVM RFC 6455 WebSocket framing (no Android APIs) so it can be
 * host-tested with byte vectors: test/WsFramesTest.kt.
 *
 * Client side (phone): outgoing frames must be masked; incoming frames
 * from the relay are unmasked (but incoming masking is still handled).
 * Incoming message fragmentation is reassembled; control frames
 * (ping/pong/close) may interleave mid-fragmentation and return at once.
 */
object WsFrames {

    const val OP_CONTINUATION = 0
    const val OP_TEXT = 1
    const val OP_BINARY = 2
    const val OP_CLOSE = 8
    const val OP_PING = 9
    const val OP_PONG = 10

    const val MAX_MESSAGE_BYTES = 1_500_000

    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    /** Expected Sec-WebSocket-Accept for a Sec-WebSocket-Key. */
    fun acceptKey(key: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
        val digest = sha1.digest((key + GUID).toByteArray(Charsets.US_ASCII))
        return Base64.getEncoder().encodeToString(digest)
    }

    /**
     * Encode one frame. [maskKey] is 4 bytes for client frames; null for
     * an unmasked frame (only used by host tests imitating a server).
     */
    fun encodeFrame(opcode: Int, payload: ByteArray, maskKey: ByteArray?, fin: Boolean = true): ByteArray {
        val len = payload.size
        val headerSize = when {
            len < 126 -> 2
            len <= 0xFFFF -> 4
            else -> 10
        } + if (maskKey != null) 4 else 0
        val out = ByteArray(headerSize + len)
        var p = 0
        out[p++] = ((if (fin) 0x80 else 0) or (opcode and 0x0F)).toByte()
        val maskBit = if (maskKey != null) 0x80 else 0
        when {
            len < 126 -> out[p++] = (maskBit or len).toByte()
            len <= 0xFFFF -> {
                out[p++] = (maskBit or 126).toByte()
                out[p++] = (len ushr 8).toByte()
                out[p++] = len.toByte()
            }
            else -> {
                out[p++] = (maskBit or 127).toByte()
                val l = len.toLong()
                for (i in 7 downTo 0) out[p++] = (l ushr (8 * i)).toByte()
            }
        }
        if (maskKey != null) {
            require(maskKey.size == 4) { "maskKey must be 4 bytes" }
            System.arraycopy(maskKey, 0, out, p, 4)
            p += 4
            for (i in payload.indices) {
                out[p + i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        } else {
            System.arraycopy(payload, 0, out, p, len)
        }
        return out
    }

    fun encodeText(text: String, maskKey: ByteArray): ByteArray =
        encodeFrame(OP_TEXT, text.toByteArray(Charsets.UTF_8), maskKey)

    fun encodePing(payload: ByteArray, maskKey: ByteArray): ByteArray =
        encodeFrame(OP_PING, payload, maskKey)

    fun encodePong(payload: ByteArray, maskKey: ByteArray): ByteArray =
        encodeFrame(OP_PONG, payload, maskKey)

    fun encodeClose(code: Int, reason: String, maskKey: ByteArray): ByteArray {
        val reasonBytes = reason.toByteArray(Charsets.UTF_8)
        val payload = ByteArray(2 + reasonBytes.size)
        payload[0] = (code ushr 8).toByte()
        payload[1] = code.toByte()
        System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
        return encodeFrame(OP_CLOSE, payload, maskKey)
    }
}

class WsProtocolException(message: String) : Exception(message)

/**
 * Incoming frame reader with an internal buffer: a read timeout
 * mid-frame does not corrupt state (already-read bytes stay buffered), so
 * the caller can do housekeeping (periodic ping) between timeouts.
 */
class WsFrameReader(
    private val input: InputStream,
    private val maxMessageBytes: Int = WsFrames.MAX_MESSAGE_BYTES
) {

    sealed class Incoming {
        data class Text(val text: String) : Incoming()
        data class Binary(val bytes: ByteArray) : Incoming()
        data class Ping(val payload: ByteArray) : Incoming()
        data class Pong(val payload: ByteArray) : Incoming()
        data class Close(val code: Int, val reason: String) : Incoming()
    }

    private var buf = ByteArray(8192)
    private var start = 0
    private var end = 0

    // State of the data-message fragmentation in progress.
    private var fragOpcode = -1
    private var fragData: ByteArray? = null

    /**
     * Read the next message. Throws [SocketTimeoutException] when no
     * complete frame arrives before the socket timeout (state is safe to
     * resume), [EOFException] when the stream ends, [WsProtocolException]
     * when a frame violates the protocol or a message exceeds the limit.
     */
    fun next(): Incoming {
        while (true) {
            val frame = readFrame()
            when (frame.opcode) {
                WsFrames.OP_PING -> return Incoming.Ping(frame.payload)
                WsFrames.OP_PONG -> return Incoming.Pong(frame.payload)
                WsFrames.OP_CLOSE -> {
                    val code = if (frame.payload.size >= 2) {
                        ((frame.payload[0].toInt() and 0xFF) shl 8) or (frame.payload[1].toInt() and 0xFF)
                    } else 1005
                    val reason = if (frame.payload.size > 2) {
                        String(frame.payload, 2, frame.payload.size - 2, Charsets.UTF_8)
                    } else ""
                    return Incoming.Close(code, reason)
                }
                WsFrames.OP_TEXT, WsFrames.OP_BINARY -> {
                    if (fragOpcode != -1) {
                        throw WsProtocolException("New data frame in the middle of fragmentation")
                    }
                    if (frame.fin) {
                        return dataMessage(frame.opcode, frame.payload)
                    }
                    fragOpcode = frame.opcode
                    fragData = frame.payload
                }
                WsFrames.OP_CONTINUATION -> {
                    if (fragOpcode == -1) {
                        throw WsProtocolException("Continuation frame without a starting frame")
                    }
                    val prev = fragData ?: ByteArray(0)
                    if (prev.size + frame.payload.size > maxMessageBytes) {
                        throw WsProtocolException("Message exceeds the $maxMessageBytes byte limit")
                    }
                    val merged = ByteArray(prev.size + frame.payload.size)
                    System.arraycopy(prev, 0, merged, 0, prev.size)
                    System.arraycopy(frame.payload, 0, merged, prev.size, frame.payload.size)
                    fragData = merged
                    if (frame.fin) {
                        val op = fragOpcode
                        fragOpcode = -1
                        fragData = null
                        return dataMessage(op, merged)
                    }
                }
                else -> throw WsProtocolException("Unknown opcode: ${frame.opcode}")
            }
        }
    }

    private fun dataMessage(opcode: Int, payload: ByteArray): Incoming {
        if (payload.size > maxMessageBytes) {
            throw WsProtocolException("Message exceeds the $maxMessageBytes byte limit")
        }
        return if (opcode == WsFrames.OP_TEXT) {
            Incoming.Text(String(payload, Charsets.UTF_8))
        } else {
            Incoming.Binary(payload)
        }
    }

    private class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    private fun readFrame(): Frame {
        ensure(2)
        val b0 = byteAt(0)
        val b1 = byteAt(1)
        consume(2)
        val fin = (b0 and 0x80) != 0
        val rsv = b0 and 0x70
        if (rsv != 0) throw WsProtocolException("RSV bits set without an extension")
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        when (len) {
            126L -> {
                ensure(2)
                len = ((byteAt(0) shl 8) or byteAt(1)).toLong()
                consume(2)
            }
            127L -> {
                ensure(8)
                var v = 0L
                for (i in 0 until 8) v = (v shl 8) or byteAt(i).toLong()
                consume(8)
                if (v < 0) throw WsProtocolException("Invalid 64-bit frame length")
                len = v
            }
        }
        val isControl = opcode >= 8
        if (isControl && len > 125) throw WsProtocolException("Control frame too long")
        if (!isControl && len > maxMessageBytes) {
            throw WsProtocolException("Frame exceeds the $maxMessageBytes byte limit")
        }
        var maskKey: ByteArray? = null
        if (masked) {
            ensure(4)
            maskKey = ByteArray(4) { byteAt(it).toByte() }
            consume(4)
        }
        val payload = ByteArray(len.toInt())
        readExact(payload)
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }
        return Frame(fin, opcode, payload)
    }

    private fun byteAt(offset: Int): Int = buf[start + offset].toInt() and 0xFF

    private fun consume(n: Int) {
        start += n
        if (start == end) {
            start = 0
            end = 0
        }
    }

    /** Ensure at least [n] bytes are buffered; timeouts pass through as-is. */
    private fun ensure(n: Int) {
        while (end - start < n) {
            if (end == buf.size) {
                if (start > 0) {
                    System.arraycopy(buf, start, buf, 0, end - start)
                    end -= start
                    start = 0
                } else {
                    val bigger = ByteArray(maxOf(buf.size * 2, n))
                    System.arraycopy(buf, 0, bigger, 0, end)
                    buf = bigger
                }
            }
            val read = input.read(buf, end, buf.size - end)
            if (read < 0) throw EOFException("WebSocket stream ended")
            if (read == 0) continue
            end += read
        }
    }

    private fun readExact(out: ByteArray) {
        var pos = 0
        while (pos < out.size) {
            val avail = end - start
            if (avail > 0) {
                val take = minOf(avail, out.size - pos)
                System.arraycopy(buf, start, out, pos, take)
                consume(take)
                pos += take
            } else {
                // Buffer empty: read straight into the destination when the remainder is large.
                if (out.size - pos >= buf.size) {
                    val read = input.read(out, pos, out.size - pos)
                    if (read < 0) throw EOFException("WebSocket stream ended")
                    pos += read
                } else {
                    ensure(1)
                }
            }
        }
    }
}
