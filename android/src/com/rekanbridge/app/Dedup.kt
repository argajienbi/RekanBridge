package com.rekanbridge.app

import java.io.File
import java.util.Base64

/**
 * Per-cmd_id execution dedup (at-least-once relay since v0.1.1).
 *
 * The relay does not delete a command when a poll takes it, but when the
 * result arrives. If a poll response or result POST is lost on the network,
 * the same command arrives again. This cache makes sure an already-executed
 * command is not executed again (important for the non-idempotent
 * tap/set_text/open_app): the same result is resent.
 *
 * The cache persists in a private app file, so dedup survives process
 * restarts. File format: one line per entry,
 *   <cmd_id>\t<base64 result JSON>   (finished result)
 *   <cmd_id>\t-                       (executing / in-progress marker)
 * The in-progress marker is written BEFORE execution. If the process dies
 * mid-execution, a redelivery finds this marker: the command is NOT
 * executed again (at-most-once guarantee) and is answered with an internal
 * "may already have executed" error.
 *
 * Pure JVM (no Android) so it can be host-tested: test/DedupTest.kt.
 */
class DedupCache(
    private val file: File,
    private val maxEntries: Int = 50,
    private val maxBytes: Long = 4_000_000L
) {

    sealed class Lookup {
        object Miss : Lookup()
        object InProgress : Lookup()
        data class Hit(val resultJson: String) : Lookup()
    }

    // cmd_id -> result JSON, null = in-progress marker. Insertion order = eviction order.
    private val entries = LinkedHashMap<String, String?>()

    init {
        load()
    }

    @Synchronized
    fun lookup(cmdId: String): Lookup {
        if (!entries.containsKey(cmdId)) return Lookup.Miss
        val v = entries[cmdId]
        return if (v == null) Lookup.InProgress else Lookup.Hit(v)
    }

    /** Write the in-progress marker before execution starts. */
    @Synchronized
    fun markInProgress(cmdId: String) {
        entries.remove(cmdId)
        entries[cmdId] = null
        evict()
        persist()
    }

    /** Store a real execution result; called before the result is sent to the relay. */
    @Synchronized
    fun storeResult(cmdId: String, resultJson: String) {
        entries.remove(cmdId)
        entries[cmdId] = resultJson
        evict()
        persist()
    }

    /** Remove the marker (result not worth caching: transient rejection). */
    @Synchronized
    fun remove(cmdId: String) {
        if (entries.containsKey(cmdId)) {
            entries.remove(cmdId)
            persist()
        }
    }

    @Synchronized
    fun size(): Int = entries.size

    private fun totalBytes(): Long =
        entries.values.sumOf { (it?.length ?: 0).toLong() }

    private fun evict() {
        while (entries.size > maxEntries || totalBytes() > maxBytes) {
            // Evict the oldest finished entry; in-progress markers are never evicted.
            val victim = entries.entries.firstOrNull { it.value != null }?.key ?: return
            entries.remove(victim)
        }
    }

    private fun load() {
        try {
            if (!file.exists()) return
            val dec = Base64.getDecoder()
            file.readLines(Charsets.UTF_8).forEach { line ->
                val tab = line.indexOf('\t')
                if (tab <= 0) return@forEach
                val id = line.substring(0, tab)
                val rest = line.substring(tab + 1)
                entries[id] = if (rest == "-") null
                    else String(dec.decode(rest), Charsets.UTF_8)
            }
            evict()
        } catch (e: Exception) {
            // Corrupt file: start empty rather than fail entirely. Dedup is
            // only lost for commands whose result has not reached the relay.
            entries.clear()
        }
    }

    private fun persist() {
        try {
            val enc = Base64.getEncoder()
            val sb = StringBuilder()
            for ((id, result) in entries) {
                sb.append(id).append('\t')
                sb.append(if (result == null) "-" else enc.encodeToString(result.toByteArray(Charsets.UTF_8)))
                sb.append('\n')
            }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(sb.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                // Cross-file rename failed (rare): write directly.
                file.writeText(sb.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (e: Exception) {
            // A save failure must not take execution down; in-memory dedup
            // still applies for as long as the process lives.
        }
    }
}

/**
 * Policy for which results get cached.
 *
 * Cached (real execution results — the action already ran or a final
 * decision was made on that command): ok=true, and the errors blocked_app,
 * password_field, denied_by_user, node_not_found, timeout, internal.
 * denied_by_user must be cached so a redelivery does not pop the
 * confirmation dialog again.
 *
 * NOT cached (transient state rejections before execution, no side
 * effects; a redelivery is evaluated fresh because state can change
 * within the 60-second command expiry window): session_inactive,
 * screen_off, a11y_off.
 *
 * Status commands are never cached: their result (session_active, ts,
 * battery) only means anything when fresh, and status has no side effects.
 */
object DedupPolicy {

    private val TRANSIENT_CODES = setOf("session_inactive", "screen_off", "a11y_off")

    fun isCacheable(type: String, ok: Boolean, errorCode: String?): Boolean {
        if (type == "status") return false
        if (type == "batch_cancel") return false
        if (ok) return true
        return errorCode !in TRANSIENT_CODES
    }

    /**
     * Batch: strict at-most-once (PROTOCOL-V2 §3). Once at least one step
     * has executed, the result is ALWAYS stored — including stops due to
     * session/screen dying mid-way — so a redelivery does not repeat steps
     * that already happened. Rejections before any step
     * (session_inactive/screen_off/a11y_off) stay transient: evaluated
     * fresh if state changes within the command expiry window.
     */
    fun isCacheableBatch(stepsExecuted: Int, ok: Boolean, errorCode: String?): Boolean {
        if (ok) return true
        if (stepsExecuted > 0) return true
        return errorCode !in TRANSIENT_CODES
    }

    /**
     * Commands that take part in dedup (in-progress marker + result cache).
     * status is always fresh; batch_cancel is idempotent (sets a cancel
     * flag) and must be able to arrive any time without cache blocking.
     */
    fun participates(type: String): Boolean = type != "status" && type != "batch_cancel"
}
