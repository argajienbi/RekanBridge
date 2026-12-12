package com.rekanbridge.app

import java.io.ByteArrayOutputStream

/**
 * Subset CBOR codec (RFC 8949) for the v3 binary frame envelope
 * (PROTOCOL-V3.md §1.2): text-keyed maps, text, byte strings, integers,
 * booleans, null, arrays. Hand-written, pure JVM: test/V3LogicTest.kt.
 *
 * The plaintext payload inside ct stays v1/v2 JSON; CBOR is only the
 * envelope layer {kind, cmd_id, iv<bytes>, ct<bytes>}.
 */
object Cbor {

    class CborException(message: String) : Exception(message)

    // ---------- Encode ----------

    fun encode(value: Any?): ByteArray {
        val out = ByteArrayOutputStream()
        writeValue(out, value)
        return out.toByteArray()
    }

    private fun writeHead(out: ByteArrayOutputStream, major: Int, arg: Long) {
        val mt = major shl 5
        when {
            arg < 24 -> out.write(mt or arg.toInt())
            arg <= 0xFF -> {
                out.write(mt or 24); out.write(arg.toInt())
            }
            arg <= 0xFFFF -> {
                out.write(mt or 25); out.write((arg ushr 8).toInt()); out.write(arg.toInt())
            }
            arg <= 0xFFFFFFFFL -> {
                out.write(mt or 26)
                for (i in 3 downTo 0) out.write((arg ushr (8 * i)).toInt())
            }
            else -> {
                out.write(mt or 27)
                for (i in 7 downTo 0) out.write((arg ushr (8 * i)).toInt())
            }
        }
    }

    private fun writeValue(out: ByteArrayOutputStream, value: Any?) {
        when (value) {
            null -> out.write(0xF6)
            is Boolean -> out.write(if (value) 0xF5 else 0xF4)
            is ByteArray -> {
                writeHead(out, 2, value.size.toLong())
                out.write(value)
            }
            is String -> {
                val bytes = value.toByteArray(Charsets.UTF_8)
                writeHead(out, 3, bytes.size.toLong())
                out.write(bytes)
            }
            is Int -> writeInt(out, value.toLong())
            is Long -> writeInt(out, value)
            is Number -> writeInt(out, value.toLong())
            is List<*> -> {
                writeHead(out, 4, value.size.toLong())
                for (e in value) writeValue(out, e)
            }
            is Map<*, *> -> {
                writeHead(out, 5, value.size.toLong())
                for ((k, v) in value) {
                    writeValue(out, k.toString())
                    writeValue(out, v)
                }
            }
            else -> throw CborException("Type not supported by CBOR subset: ${value.javaClass}")
        }
    }

    private fun writeInt(out: ByteArrayOutputStream, v: Long) {
        if (v >= 0) writeHead(out, 0, v) else writeHead(out, 1, -1 - v)
    }

    // ---------- Decode ----------

    fun decode(bytes: ByteArray): Any? {
        val reader = Reader(bytes)
        val v = reader.readValue()
        if (reader.remaining() != 0) throw CborException("Trailing bytes after CBOR value")
        return v
    }

    private class Reader(private val bytes: ByteArray) {
        private var pos = 0

        fun remaining(): Int = bytes.size - pos

        private fun nextByte(): Int {
            if (pos >= bytes.size) throw CborException("Truncated CBOR")
            return bytes[pos++].toInt() and 0xFF
        }

        private fun readBytes(n: Int): ByteArray {
            if (n < 0 || pos + n > bytes.size) throw CborException("Truncated CBOR")
            val out = bytes.copyOfRange(pos, pos + n)
            pos += n
            return out
        }

        private fun readHeadArg(info: Int): Long = when {
            info < 24 -> info.toLong()
            info == 24 -> nextByte().toLong()
            info == 25 -> {
                var v = 0L
                repeat(2) { v = (v shl 8) or nextByte().toLong() }
                v
            }
            info == 26 -> {
                var v = 0L
                repeat(4) { v = (v shl 8) or nextByte().toLong() }
                v
            }
            info == 27 -> {
                var v = 0L
                repeat(8) { v = (v shl 8) or nextByte().toLong() }
                v
            }
            else -> throw CborException("Unsupported CBOR additional info: $info")
        }

        fun readValue(): Any? {
            val ib = nextByte()
            val major = ib ushr 5
            val info = ib and 0x1F
            return when (major) {
                0 -> readHeadArg(info)
                1 -> -1 - readHeadArg(info)
                2 -> {
                    val len = readHeadArg(info)
                    if (len > Int.MAX_VALUE) throw CborException("Byte string too large")
                    readBytes(len.toInt())
                }
                3 -> {
                    val len = readHeadArg(info)
                    if (len > Int.MAX_VALUE) throw CborException("Text too large")
                    String(readBytes(len.toInt()), Charsets.UTF_8)
                }
                4 -> {
                    val len = readHeadArg(info)
                    if (len > 1_000_000) throw CborException("Array too large")
                    val out = ArrayList<Any?>()
                    repeat(len.toInt()) { out.add(readValue()) }
                    out
                }
                5 -> {
                    val len = readHeadArg(info)
                    if (len > 1_000_000) throw CborException("Map too large")
                    val out = LinkedHashMap<String, Any?>()
                    repeat(len.toInt()) {
                        val k = readValue() as? String
                            ?: throw CborException("CBOR map key is not text")
                        out[k] = readValue()
                    }
                    out
                }
                7 -> when (info) {
                    20 -> false
                    21 -> true
                    22 -> null
                    else -> throw CborException("Unsupported CBOR simple value: $info")
                }
                else -> throw CborException("Unsupported CBOR major type: $major")
            }
        }
    }
}

/** v3 binary frame envelope: {kind, cmd_id, iv, ct}. */
object CborEnvelope {

    val KINDS = setOf("cmd", "result", "event", "bulk")

    data class Envelope(val kind: String, val cmdId: String, val iv: ByteArray, val ct: ByteArray)

    fun encode(kind: String, cmdId: String, iv: ByteArray, ct: ByteArray): ByteArray =
        Cbor.encode(
            linkedMapOf<String, Any?>(
                "kind" to kind, "cmd_id" to cmdId, "iv" to iv, "ct" to ct
            )
        )

    /** Parse + validate the envelope shape; null when invalid (frame rejected). */
    fun decode(bytes: ByteArray): Envelope? {
        val v = try {
            Cbor.decode(bytes)
        } catch (e: Exception) {
            return null
        }
        val m = v as? Map<*, *> ?: return null
        @Suppress("UNCHECKED_CAST")
        val map = m as Map<String, Any?>
        val kind = map["kind"] as? String ?: return null
        if (kind !in KINDS) return null
        val cmdId = map["cmd_id"] as? String ?: return null
        if (cmdId.isEmpty()) return null
        val iv = map["iv"] as? ByteArray ?: return null
        if (iv.size != 12) return null
        val ct = map["ct"] as? ByteArray ?: return null
        if (ct.isEmpty()) return null
        return Envelope(kind, cmdId, iv, ct)
    }
}
