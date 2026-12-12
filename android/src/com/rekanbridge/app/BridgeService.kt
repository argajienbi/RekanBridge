package com.rekanbridge.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject
import java.io.File
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import kotlin.random.Random

/** WS transport state for status/notification. */
object TransportState {
    @Volatile var wsConnected: Boolean = false
    @Volatile var wsFallback: Boolean = false
    // v3 §1.1/§1.3: bulk channel connected + APAC namespace active.
    @Volatile var bulkConnected: Boolean = false
    @Volatile var nsApac: Boolean = false

    fun label(): String = when {
        wsConnected -> "ws"
        wsFallback -> "fallback"
        Session.active -> "ws_connecting"
        else -> "off"
    }

    fun nsLabel(): String = if (nsApac) "apac" else "default"
}

/**
 * Foreground service (dataSync type): relay transport, command
 * decryption, execution, result encryption, result sending.
 *
 * v2 transport (PROTOCOL-V2 §1): while a control session is on, a
 * persistent WebSocket to the relay is the main path (commands are pushed
 * by the relay, results & batch step events are sent via WS). Reconnect
 * backoff 1→2→5→10→30 s + jitter; after 3 consecutive failures it falls
 * back to v1 long-poll and WS is retried every 60 s. While the session is
 * off, the v0.1.2 standby behavior is kept exactly (WS is not opened):
 * slow polling only to answer status/session_inactive.
 *
 * Commands from WS and long-poll enter the same execution queue (one
 * execution thread, cmd_id dedup stays at-most-once). batch_cancel is the
 * priority exception: handled instantly outside the queue so it can stop
 * a running batch.
 *
 * Poll modes (standby & fallback):
 * - ACTIVE (fallback while the session is on): back-to-back long-polls.
 * - STANDBY (session off): after an empty poll, a 60-second gap. Commands
 *   that arrive are still answered (status as-is, others
 *   session_inactive) so the CLI can tell an offline phone from a dead
 *   session. 24/7 standby use ≈ 48 polls/hour — far below free-tier quota.
 *
 * Execution dedup: the relay is at-least-once, so the same command can
 * arrive again when a poll response / result POST is lost. See
 * DedupCache: real execution results are stored persistently per cmd_id
 * before sending; a redelivery gets the same result with no re-execution.
 */
class BridgeService : Service() {

    companion object {
        // batch/program/skill_replay: strict at-most-once per executed step.
        private val BATCH_LIKE_TYPES = setOf("batch", "program", "skill_replay")
        const val ACTION_STOP_SESSION = "com.rekanbridge.app.ACTION_STOP_SESSION"
        const val ACTION_STOP_STANDBY = "com.rekanbridge.app.ACTION_STOP_STANDBY"
        // Old name kept as a stop-session alias.
        const val ACTION_STOP = ACTION_STOP_SESSION
        private const val CHANNEL_ID = "rekanbridge"
        private const val NOTIF_ID = 1001
        private const val STANDBY_GAP_MS = 60_000L
    }

    @Volatile private var running = false
    private var worker: Thread? = null
    private var wsWorker: Thread? = null
    private var bulkWorker: Thread? = null
    private var execWorker: Thread? = null
    @Volatile private var lastNotifUpdateMs = 0L
    private lateinit var dedup: DedupCache

    private data class QueuedCommand(val cmdId: String, val plain: JSONObject)
    private val execQueue = LinkedBlockingQueue<QueuedCommand>(32)

    @Volatile private var wsConn: WsConnection? = null
    @Volatile private var wsBulkConn: WsConnection? = null

    // v3: per-command tracking for the bulk channel + program event coalescing.
    private val bulkFlags = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val programCmdIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val eventBuffers = java.util.concurrent.ConcurrentHashMap<String, ArrayList<JSONObject>>()
    private val eventFlushScheduled = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var apacAttemptedForSession: Boolean = false
    @Volatile private var apacFailed: Boolean = false

    private val sessionListener: (Boolean) -> Unit = { active ->
        // Mode changed: update the notification; loops wake from the
        // standby gap via periodic checks in sleepInterruptibly. Session
        // off -> WS closed at once (WS only lives during a control session).
        if (!active) {
            wsConn?.close()
            wsBulkConn?.close()
            TransportState.wsConnected = false
            TransportState.bulkConnected = false
            apacAttemptedForSession = false
            apacFailed = false
            TransportState.nsApac = false
            PerceptionCache.clear()
        }
        updateNotification(force = true)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        dedup = DedupCache(File(filesDir, "dedup-results.tsv"))
        createChannel()
        startForegroundCompat(buildNotification())
        Session.addListener(sessionListener)
        running = true
        execWorker = Thread({ execLoop() }, "rekanbridge-exec").apply { isDaemon = true; start() }
        wsWorker = Thread({ wsLoop() }, "rekanbridge-ws").apply { isDaemon = true; start() }
        bulkWorker = Thread({ bulkLoop() }, "rekanbridge-ws-bulk").apply { isDaemon = true; start() }
        worker = Thread({ loop() }, "rekanbridge-poll").apply { isDaemon = true; start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SESSION -> {
                Store.setControlDesired(this, false)
                Session.stop("stopped from notification")
                Audit.add(this, "session", "Session stopped from notification; entering standby", "ok")
            }
            ACTION_STOP_STANDBY -> {
                Store.setStandbyDesired(this, false)
                Store.setControlDesired(this, false)
                if (Session.active) Session.stop("standby turned off by user")
                Audit.add(this, "session", "Standby turned off by user from notification", "ok")
                running = false
                wsConn?.close()
                wsBulkConn?.close()
                RelayClient.disconnectCurrent()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        // START_STICKY: if the system kills the process, the service comes
        // back in standby mode (empty in-memory Session = dead session, safe).
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        Session.removeListener(sessionListener)
        wsConn?.close()
        wsBulkConn?.close()
        TransportState.wsConnected = false
        TransportState.bulkConnected = false
        RelayClient.disconnectCurrent()
        super.onDestroy()
    }

    private fun loop() {
        var backoffMs = 2_000L
        // Register the verifier with the relay if not yet.
        if (!Store.isPaired(this)) {
            try { RelayClient.pair(this) } catch (e: Exception) { /* retried when a poll fails */ }
        }
        while (running) {
            A11yKeeper.tick(this)
            if (Session.idleExpired()) {
                Session.stop("idle 30 minutes")
                Audit.add(this, "session", "Session ended after 30 minutes idle; entering standby", "ok")
            }
            // WS is the main path while the session is on; polling only
            // runs while the session is off (standby) or WS is in fallback.
            if (Session.active && !TransportState.wsFallback) {
                sleepInterruptibly(1_000)
                continue
            }
            var gotCommand = false
            try {
                val resp = RelayClient.poll(this)
                val now = System.currentTimeMillis()
                Store.setLastPollOk(this, now)
                maybeUpdateNotification(now)
                backoffMs = 2_000L
                val cmd = resp.optJSONObject("cmd")
                if (cmd != null) {
                    gotCommand = true
                    decryptAndRoute(cmd)
                }
            } catch (e: Exception) {
                if (!running) break
                // The relay may not know the verifier yet (e.g. new URL): try pairing once.
                if (!Store.isPaired(this)) {
                    try { RelayClient.pair(this) } catch (ignored: Exception) { /* keep backing off */ }
                }
                sleepInterruptibly(backoffMs)
                backoffMs = minOf(backoffMs * 2, 30_000L)
                continue
            }
            // Standby gap only after an empty poll while the session is off.
            if (running && !Session.active && !gotCommand) {
                sleepInterruptibly(STANDBY_GAP_MS)
            }
        }
        running = false
        stopSelf()
    }

    /** Sleep in slices; wake early when the session mode changes. */
    private fun sleepInterruptibly(ms: Long) {
        val wasActive = Session.active
        var slept = 0L
        while (running && slept < ms) {
            if (Session.active != wasActive) return
            val slice = minOf(500L, ms - slept)
            try { Thread.sleep(slice) } catch (ie: InterruptedException) { return }
            slept += slice
        }
    }

    // ---------- Command intake (WS & long-poll -> same queue) ----------

    private fun decryptAndRoute(envelope: JSONObject) {
        val cmdId = envelope.optString("cmd_id")
        val ivB64 = envelope.optString("iv")
        val ctB64 = envelope.optString("ct")
        if (cmdId.isEmpty() || ivB64.isEmpty() || ctB64.isEmpty()) {
            Audit.add(this, "?", "Incomplete command envelope", "dropped")
            return
        }
        val iv: ByteArray
        val ct: ByteArray
        try {
            iv = Crypto.b64d(ivB64)
            ct = Crypto.b64d(ctB64)
        } catch (e: Exception) {
            Audit.add(this, "?", "Invalid command envelope: ${e.message}", "dropped")
            return
        }
        decryptAndRouteBytes(cmdId, iv, ct)
    }

    /** Decrypt an envelope (JSON text or CBOR binary §1.2), then route the command. */
    private fun decryptAndRouteBytes(cmdId: String, iv: ByteArray, ct: ByteArray) {
        val plain: JSONObject = try {
            val key = Crypto.encKey(Store.token(this), Store.deviceId(this))
            val bytes = Crypto.decrypt(key, iv, ct)
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            Audit.add(this, "?", "Command decryption failed: ${e.message}", "internal")
            postResult(cmdId, errorJson(cmdId, "internal", "Command decryption failed"))
            return
        }
        routeCommand(cmdId, plain)
    }

    private fun routeCommand(cmdId: String, plain: JSONObject) {
        val type = plain.optString("type")
        val args = plain.optJSONObject("args") ?: JSONObject()
        // v3: record bulk + program flags for result/event sending.
        bulkFlags[cmdId] = args.optBoolean("bulk", false)
        if (type == "program") programCmdIds.add(cmdId)
        if (type == "batch_cancel") {
            handleBatchCancel(cmdId, plain)
            return
        }
        // v3 §6.5: prefetch snaps are answered instantly from the
        // perception cache, without queueing behind the program executor.
        if (type == "snap" && args.optBoolean("prefetch", false)) {
            handlePrefetchSnap(cmdId, plain)
            return
        }
        if (!execQueue.offer(QueuedCommand(cmdId, plain))) {
            // Queue full: the command stays queued at the relay and will
            // be redelivered; dedup keeps at-most-once.
            Audit.add(this, type, "Execution queue full; waiting for relay redelivery", "dropped")
        }
    }

    /** Prefetch snap (§6.5): from cache, triggers no action, dedup still applies. */
    private fun handlePrefetchSnap(cmdId: String, plain: JSONObject) {
        when (val hit = dedup.lookup(cmdId)) {
            is DedupCache.Lookup.Hit -> {
                postResult(cmdId, JSONObject(hit.resultJson))
                return
            }
            DedupCache.Lookup.InProgress -> return
            DedupCache.Lookup.Miss -> { /* proceed */ }
        }
        val ts = plain.optLong("ts", 0)
        val nowSec = System.currentTimeMillis() / 1000
        if (ts > 0 && nowSec - ts > 60) return
        Session.touch()
        val result = try {
            val data = Executor.execute(this, plain) { _, _ -> }
            JSONObject().put("id", cmdId).put("ok", true).put("data", data)
        } catch (e: CmdException) {
            val r = errorJson(cmdId, e.code, e.message ?: e.code)
            if (e is CmdDataException) r.put("data", e.data)
            r
        } catch (e: Exception) {
            errorJson(cmdId, "internal", "Internal error: ${e.message}")
        }
        val ok = result.optBoolean("ok", false)
        val errCode = result.optJSONObject("error")?.optString("code")
        if (DedupPolicy.isCacheable("snap", ok, errCode)) {
            dedup.storeResult(cmdId, result.toString())
        }
        postResult(cmdId, result)
    }

    /** Priority batch_cancel: sets the cancel flag instantly, outside the execution queue. */
    private fun handleBatchCancel(cmdId: String, plain: JSONObject) {
        val ts = plain.optLong("ts", 0)
        val nowSec = System.currentTimeMillis() / 1000
        if (ts > 0 && nowSec - ts > 60) {
            Audit.add(this, "batch_cancel", "Command expired (${nowSec - ts} s)", "dropped")
            return
        }
        val targetId = plain.optJSONObject("args")?.optString("target_id") ?: ""
        val wasActive = BatchControl.requestCancel(targetId)
        Audit.add(this, "batch_cancel", "Cancel batch $targetId (running=$wasActive)", "ok")
        Session.touch()
        postResult(
            cmdId,
            JSONObject().put("id", cmdId).put("ok", true)
                .put("data", JSONObject().put("cancelled", wasActive).put("target_id", targetId))
        )
    }

    private fun execLoop() {
        while (running) {
            val item = try {
                execQueue.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                break
            } ?: continue
            try {
                handleCommand(item.cmdId, item.plain)
            } catch (e: Exception) {
                Audit.add(this, "?", "Execution queue error: ${e.message}", "internal")
            }
        }
    }

    private fun handleCommand(cmdId: String, plain: JSONObject) {
        val type = plain.optString("type")
        val args = plain.optJSONObject("args") ?: JSONObject()
        val summary = Executor.summaryOf(type, args)

        // Dedup before the expiry check: an already-executed command is
        // always answered with the same result, whatever its ts age.
        if (DedupPolicy.participates(type)) {
            when (val hit = dedup.lookup(cmdId)) {
                is DedupCache.Lookup.Hit -> {
                    Audit.add(this, type, "$summary (redelivery)", "dedup")
                    postResult(cmdId, JSONObject(hit.resultJson))
                    return
                }
                DedupCache.Lookup.InProgress -> {
                    // Process died mid previous execution: do not re-execute
                    // an action that may already have happened.
                    val result = errorJson(
                        cmdId, "internal",
                        "Command may already have executed before the process died; not re-executed, for safety"
                    )
                    dedup.storeResult(cmdId, result.toString())
                    Audit.add(this, type, "$summary (orphan in-progress marker)", "dedup")
                    postResult(cmdId, result)
                    return
                }
                DedupCache.Lookup.Miss -> { /* proceed to execute */ }
            }
        }

        val ts = plain.optLong("ts", 0)
        val nowSec = System.currentTimeMillis() / 1000
        if (ts > 0 && nowSec - ts > 60) {
            Audit.add(this, type, "Command expired (${nowSec - ts} s)", "dropped")
            return
        }

        Session.touch()

        // In-progress marker before any action runs.
        if (DedupPolicy.participates(type)) dedup.markInProgress(cmdId)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rekanbridge:exec")
        wakeLock.setReferenceCounted(false)
        val wakeMs = if (type in BATCH_LIKE_TYPES) {
            val maxMs = args.optLong("max_ms", BatchParser.DEFAULT_MAX_MS)
                .coerceIn(1_000, BatchParser.MAX_MAX_MS)
            maxMs + 120_000L
        } else 180_000L
        wakeLock.acquire(wakeMs)
        var result: JSONObject
        var ok = false
        var errorCode: String? = null
        var batchStepsExecuted = 0
        try {
            val data = Executor.execute(this, plain) { eventCmdId, event -> sendEvent(eventCmdId, event) }
            ok = true
            Audit.add(this, type, summary, "ok")
            result = JSONObject().put("id", cmdId).put("ok", true).put("data", data)
        } catch (e: CmdException) {
            errorCode = e.code
            Audit.add(this, type, summary, e.code)
            result = errorJson(cmdId, e.code, e.message ?: e.code)
            if (e is CmdDataException) result.put("data", e.data)
            if (e is BatchFailure) batchStepsExecuted = e.stepsExecuted
        } catch (e: Exception) {
            errorCode = "internal"
            Audit.add(this, type, summary, "internal")
            result = errorJson(cmdId, "internal", "Internal error: ${e.message}")
        } finally {
            try { if (wakeLock.isHeld) wakeLock.release() } catch (ignored: Exception) { /* ignore */ }
        }

        // Store the result BEFORE sending: if result delivery is lost or
        // the process dies after this, redelivery is answered from cache.
        if (DedupPolicy.participates(type)) {
            val cacheable = if (type in BATCH_LIKE_TYPES) {
                DedupPolicy.isCacheableBatch(batchStepsExecuted, ok, errorCode)
            } else {
                DedupPolicy.isCacheable(type, ok, errorCode)
            }
            if (cacheable) {
                dedup.storeResult(cmdId, result.toString())
            } else {
                dedup.remove(cmdId)
            }
        }
        postResult(cmdId, result)
    }

    private fun errorJson(cmdId: String, code: String, msg: String): JSONObject =
        JSONObject()
            .put("id", cmdId)
            .put("ok", false)
            .put("error", JSONObject().put("code", code).put("msg", msg))

    private fun postResult(cmdId: String, result: JSONObject) {
        val bulk = bulkFlags.remove(cmdId) == true
        programCmdIds.remove(cmdId)
        flushEvents(cmdId)
        try {
            // v3 §1.1: bulk results go over the bulk channel; bulk not
            // connected -> control with via:"control-fallback".
            // v0.3.1: all WS sends are time-bounded (3 s writer thread);
            // a bulk/control failure marks the transport dead at once
            // (no waiting for the 75 s half-open detection) and the same
            // result is forwarded to the next path.
            if (bulk) {
                val bulkConn = wsBulkConn
                if (bulkConn != null && TransportState.bulkConnected) {
                    val key = Crypto.encKey(Store.token(this), Store.deviceId(this))
                    val (iv, ct) = Crypto.encrypt(key, result.toString().toByteArray(Charsets.UTF_8))
                    if (bulkConn.sendBinary(CborEnvelope.encode("bulk", cmdId, iv, ct))) return
                    // Bulk send failed/timed out: mark dead + close socket;
                    // bulkLoop reconnects with backoff.
                    TransportState.bulkConnected = false
                    bulkConn.closeSocket()
                    if (wsBulkConn === bulkConn) wsBulkConn = null
                    Audit.add(this, "result", "Bulk send failed; result $cmdId diverted to control", "internal")
                }
                val data = result.optJSONObject("data") ?: JSONObject()
                data.put("via", "control-fallback")
                result.put("data", data)
            }
            // Re-encrypt the result plaintext (already carries via when bulk).
            val key = Crypto.encKey(Store.token(this), Store.deviceId(this))
            val (iv, ct) = Crypto.encrypt(key, result.toString().toByteArray(Charsets.UTF_8))
            // Main WS path when connected; otherwise HTTP v1.
            val conn = wsConn
            if (conn != null && TransportState.wsConnected) {
                // v3 §1.2: CBOR binary frame; the relay forwards the text
                // JSON equivalent to non-bin peers (rb2 keeps working).
                // A failed binary send = dead connection (the writer
                // closes the socket), so trying a text frame on the same
                // connection is pointless — straight to HTTP fallback.
                if (conn.sendBinary(CborEnvelope.encode("result", cmdId, iv, ct))) return
                TransportState.wsConnected = false
                conn.closeSocket()
                if (wsConn === conn) wsConn = null
                Audit.add(this, "result", "Control send failed; result $cmdId diverted to HTTP", "internal")
            }
            RelayClient.postResult(this, cmdId, iv, ct)
        } catch (e: Exception) {
            // The result is already in the dedup cache (when cacheable);
            // the relay will redeliver the command and the result resent.
            Audit.add(this, "result", "Failed to send result $cmdId: ${e.message}", "internal")
        }
    }

    /**
     * Step events: encrypted like results, best-effort via WS only.
     * Program events are coalesced in a 30 ms window (§1.4); v2 batch
     * events stay one by one.
     */
    private fun sendEvent(cmdId: String, event: JSONObject) {
        if (cmdId in programCmdIds) {
            val buffer = eventBuffers.getOrPut(cmdId) { ArrayList() }
            synchronized(buffer) { buffer.add(event) }
            if (eventFlushScheduled.add(cmdId)) {
                Thread {
                    try { Thread.sleep(30) } catch (ie: InterruptedException) { /* flush anyway */ }
                    flushEvents(cmdId)
                }.apply { isDaemon = true; start() }
            }
            return
        }
        sendEventNow(cmdId, event)
    }

    private fun flushEvents(cmdId: String) {
        eventFlushScheduled.remove(cmdId)
        val buffer = eventBuffers.remove(cmdId) ?: return
        val events: List<JSONObject> = synchronized(buffer) { ArrayList(buffer) }
        if (events.isEmpty()) return
        if (events.size == 1) {
            sendEventNow(cmdId, events[0])
            return
        }
        val combined = JSONObject()
            .put("id", cmdId)
            .put("event", "steps")
            .put("events", org.json.JSONArray().apply { events.forEach { put(it) } })
        sendEventNow(cmdId, combined)
    }

    private fun sendEventNow(cmdId: String, event: JSONObject) {
        val conn = wsConn ?: return
        if (!TransportState.wsConnected) return
        try {
            val key = Crypto.encKey(Store.token(this), Store.deviceId(this))
            val (iv, ct) = Crypto.encrypt(key, event.toString().toByteArray(Charsets.UTF_8))
            // v0.3.1: time-bounded send via the writer thread; failure =
            // dead connection, marked at once (best-effort event, not
            // retried via a text frame on the same socket).
            if (!conn.sendBinary(CborEnvelope.encode("event", cmdId, iv, ct))) {
                TransportState.wsConnected = false
                conn.closeSocket()
                if (wsConn === conn) wsConn = null
            }
        } catch (e: Exception) {
            // Events are not stored by the relay (best-effort live, §1).
        }
    }

    // ---------- WebSocket (v2 §1) ----------

    /**
     * v3 §1.3: when a control session starts, try registering ns=apac,
     * then use the APAC namespace; failure -> fall back to the old namespace.
     */
    private fun attemptApac() {
        if (apacAttemptedForSession) return
        apacAttemptedForSession = true
        TransportState.nsApac = try {
            val ok = RelayClient.registerApac(this)
            Audit.add(this, "ws", "Register APAC namespace: ${if (ok) "ok" else "rejected"}", if (ok) "ok" else "internal")
            ok
        } catch (e: Exception) {
            Audit.add(this, "ws", "Register APAC namespace failed: ${e.message}; falling back to old namespace", "internal")
            false
        }
        if (!TransportState.nsApac) apacFailed = true
    }

    private fun wsLoop() {
        var failures = 0
        var nextRetryAt = 0L
        while (running) {
            if (!Session.active) {
                failures = 0
                TransportState.wsFallback = false
                sleepInterruptibly(500)
                continue
            }
            if (TransportState.wsFallback && System.currentTimeMillis() < nextRetryAt) {
                sleepInterruptibly(500)
                continue
            }
            var conn: WsConnection? = null
            try {
                attemptApac()
                conn = connectWs("control")
                wsConn = conn
                failures = 0
                TransportState.wsFallback = false
                TransportState.wsConnected = true
                RefEngine.resetBaseline()
                Store.setLastPollOk(this, System.currentTimeMillis())
                Audit.add(this, "ws", "WebSocket connected to relay (ns=${TransportState.nsLabel()})", "ok")
                updateNotification(force = true)
                conn.setSoTimeout(1_000)
                var lastPingMs = System.currentTimeMillis()
                while (running && Session.active && !conn.closed) {
                    val msg = try {
                        conn.readMessage()
                    } catch (e: SocketTimeoutException) {
                        val now = System.currentTimeMillis()
                        if (now - lastPingMs >= 25_000) {
                            if (!conn.sendPing()) break
                            lastPingMs = now
                        }
                        // Half-open: no message/pong for 75 s -> reconnect.
                        if (now - conn.lastRxMs > 75_000) break
                        continue
                    }
                    if (msg == null) break
                    when (msg) {
                        is WsConnection.WsMessage.TextMsg -> handleWsMessage(msg.text)
                        is WsConnection.WsMessage.BinaryMsg -> handleWsBinary(msg.bytes)
                    }
                }
            } catch (e: Exception) {
                if (running && Session.active) {
                    Audit.add(this, "ws", "WebSocket failed: ${e.message}", "internal")
                }
                // APAC WS failed: fall back to the old namespace for this session.
                if (TransportState.nsApac && failures >= 1) {
                    TransportState.nsApac = false
                    apacFailed = true
                    Audit.add(this, "ws", "APAC WS failed; falling back to old namespace", "internal")
                }
            } finally {
                TransportState.wsConnected = false
                if (wsConn === conn) wsConn = null
                try { conn?.closeSocket() } catch (e: Exception) { /* ignore */ }
                updateNotification(force = true)
            }
            if (!running || !Session.active) continue
            failures++
            if (failures >= 3) {
                // Long-poll fallback; WS retried every 60 s (§1).
                TransportState.wsFallback = true
                nextRetryAt = System.currentTimeMillis() + 60_000
                Audit.add(this, "ws", "WS failed $failures× in a row; long-poll fallback", "internal")
                updateNotification(force = true)
            } else {
                sleepInterruptibly(WsBackoff.delayMs(failures, Random.nextDouble()))
            }
        }
    }

    /** Bulk channel (§1.1): second connection for bulk frames only; arriving commands are still routed. */
    private fun bulkLoop() {
        var failures = 0
        while (running) {
            if (!Session.active) {
                failures = 0
                sleepInterruptibly(500)
                continue
            }
            var conn: WsConnection? = null
            try {
                attemptApac()
                conn = connectWs("bulk")
                wsBulkConn = conn
                failures = 0
                TransportState.bulkConnected = true
                Audit.add(this, "ws", "Bulk channel connected (ns=${TransportState.nsLabel()})", "ok")
                conn.setSoTimeout(1_000)
                var lastPingMs = System.currentTimeMillis()
                while (running && Session.active && !conn.closed) {
                    val msg = try {
                        conn.readMessage()
                    } catch (e: SocketTimeoutException) {
                        val now = System.currentTimeMillis()
                        if (now - lastPingMs >= 25_000) {
                            if (!conn.sendPing()) break
                            lastPingMs = now
                        }
                        if (now - conn.lastRxMs > 75_000) break
                        continue
                    }
                    if (msg == null) break
                    when (msg) {
                        is WsConnection.WsMessage.TextMsg -> handleWsMessage(msg.text)
                        is WsConnection.WsMessage.BinaryMsg -> handleWsBinary(msg.bytes)
                    }
                }
            } catch (e: Exception) {
                if (running && Session.active) {
                    Audit.add(this, "ws", "Bulk channel failed: ${e.message}", "internal")
                }
            } finally {
                TransportState.bulkConnected = false
                if (wsBulkConn === conn) wsBulkConn = null
                try { conn?.closeSocket() } catch (e: Exception) { /* ignore */ }
            }
            if (!running || !Session.active) continue
            failures++
            sleepInterruptibly(WsBackoff.delayMs(failures, Random.nextDouble()))
        }
    }

    private fun connectWs(chan: String): WsConnection {
        val base = Store.getRelayUrl(this)
        if (base.isEmpty()) throw java.io.IOException("Relay URL is not set yet")
        val url = URL(base)
        val useTls = url.protocol.equals("https", ignoreCase = true)
        val port = when {
            url.port > 0 -> url.port
            useTls -> 443
            else -> 80
        }
        val deviceId = URLEncoder.encode(Store.deviceId(this), "UTF-8")
        val (auth, ts) = RelayClient.authValues(this)
        val nsParam = if (TransportState.nsApac) "&ns=apac" else ""
        return WsClient.connect(
            host = url.host,
            port = port,
            useTls = useTls,
            path = "/v1/ws?device_id=$deviceId&role=phone&chan=$chan&bin=1$nsParam",
            headers = mapOf("X-RB-Auth" to auth, "X-RB-Ts" to ts),
            timeoutMs = 10_000
        )
    }

    private fun handleWsMessage(text: String) {
        val msg = try {
            JSONObject(text)
        } catch (e: Exception) {
            return
        }
        Store.setLastPollOk(this, System.currentTimeMillis())
        when (msg.optString("kind")) {
            "cmd" -> decryptAndRoute(msg)
            "hello" -> {
                val pending = msg.optInt("pending", 0)
                if (pending > 0) {
                    Audit.add(this, "ws", "Relay pushed $pending queued commands (resume)", "ok")
                }
            }
            else -> { /* other kinds ignored */ }
        }
    }

    /** CBOR binary frame (§1.2): validate the envelope; invalid -> dropped + audit. */
    private fun handleWsBinary(bytes: ByteArray) {
        val env = CborEnvelope.decode(bytes)
        if (env == null) {
            Audit.add(this, "ws", "Binary frame is not a valid CBOR envelope; dropped", "internal")
            return
        }
        Store.setLastPollOk(this, System.currentTimeMillis())
        when (env.kind) {
            "cmd" -> decryptAndRouteBytes(env.cmdId, env.iv, env.ct)
            else -> { /* result/event/bulk from relay to phone is not expected */ }
        }
    }

    // ---------- Notification ----------

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "RekanBridge", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "RekanBridge control session status"
                }
            )
        }
    }

    private fun buildNotification(): Notification {
        val active = Session.active
        val lastPoll = Store.lastPollOkMs(this)
        val timeSuffix = if (lastPoll > 0) {
            " • last poll " + SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(lastPoll))
        } else ""
        val transportSuffix = when {
            active && TransportState.wsConnected -> " • WS"
            active && TransportState.wsFallback -> " • fallback poll"
            else -> ""
        }
        val text = if (active) "Control session active$transportSuffix$timeSuffix"
            else "Standby — control session off$timeSuffix"
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val actionIntent = PendingIntent.getService(
            this, 1,
            Intent(this, BridgeService::class.java)
                .setAction(if (active) ACTION_STOP_SESSION else ACTION_STOP_STANDBY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val actionLabel = if (active) "Stop" else "Turn off standby"
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("RekanBridge")
            .setContentText(text)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, actionLabel, actionIntent).build())
            .setOngoing(true)
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateNotification(force: Boolean) {
        val nowMs = System.currentTimeMillis()
        if (!force && nowMs - lastNotifUpdateMs < 15_000) return
        lastNotifUpdateMs = nowMs
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun maybeUpdateNotification(nowMs: Long) {
        if (nowMs - lastNotifUpdateMs < 15_000) return
        lastNotifUpdateMs = nowMs
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification())
    }
}
