package com.rekanbridge.app

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Cloudflare Worker relay client (PROTOCOL.md, relay endpoints section). */
object RelayClient {

    @Volatile var currentConn: HttpURLConnection? = null
        private set

    private fun authHeaders(ctx: Context, conn: HttpURLConnection) {
        val (auth, ts) = authValues(ctx)
        conn.setRequestProperty("X-RB-Auth", auth)
        conn.setRequestProperty("X-RB-Ts", ts)
    }

    /** Relay auth header values (used by HTTP v1 and the WS v2 handshake). */
    fun authValues(ctx: Context): Pair<String, String> {
        val deviceId = Store.deviceId(ctx)
        val verifier = Crypto.verifier(Store.token(ctx), deviceId)
        val ts = (System.currentTimeMillis() / 1000).toString()
        return Crypto.hmacHex(verifier, "$deviceId.$ts") to ts
    }

    private fun base(ctx: Context): String {
        val url = Store.getRelayUrl(ctx)
        if (url.isEmpty()) throw IOException("Relay URL is not set yet")
        return url
    }

    private fun request(
        ctx: Context,
        method: String,
        path: String,
        body: JSONObject?,
        readTimeoutMs: Int,
        withAuth: Boolean
    ): JSONObject {
        val conn = URL(base(ctx) + path).openConnection() as HttpURLConnection
        currentConn = conn
        try {
            conn.requestMethod = method
            conn.connectTimeout = 10_000
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("Accept", "application/json")
            if (withAuth) authHeaders(ctx, conn)
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) throw IOException("Relay HTTP $code: ${text.take(200)}")
            if (text.isBlank()) return JSONObject()
            return JSONObject(text)
        } finally {
            if (currentConn === conn) currentConn = null
            conn.disconnect()
        }
    }

    fun disconnectCurrent() {
        try { currentConn?.disconnect() } catch (e: Exception) { /* ignore */ }
    }

    /** POST /v1/pair — register the verifier with the relay. The token is never sent. */
    fun pair(ctx: Context): Boolean {
        val deviceId = Store.deviceId(ctx)
        val verifier = Crypto.verifier(Store.token(ctx), deviceId)
        val body = JSONObject()
            .put("device_id", deviceId)
            .put("verifier_b64", Crypto.b64(verifier))
        val resp = request(ctx, "POST", "/v1/pair", body, 15_000, withAuth = false)
        val ok = resp.optBoolean("ok", false)
        if (ok) Store.setPaired(ctx, true)
        return ok
    }

    /** v3 namespace query (§1.3): ?ns=apac when the APAC namespace is active. */
    private fun nsSuffix(separator: String): String =
        if (TransportState.nsApac) "${separator}ns=apac" else ""

    /**
     * POST /v1/register?ns=apac — register the same verifier with the
     * APAC DO (§1.3). Returns true when the relay accepts it.
     */
    fun registerApac(ctx: Context): Boolean {
        val deviceId = Store.deviceId(ctx)
        val verifier = Crypto.verifier(Store.token(ctx), deviceId)
        val body = JSONObject()
            .put("device_id", deviceId)
            .put("verifier_b64", Crypto.b64(verifier))
        val resp = request(ctx, "POST", "/v1/register?ns=apac", body, 15_000, withAuth = true)
        return resp.optBoolean("ok", false)
    }

    /** GET /v1/poll — long-poll for the next command (relay holds ≤25 s). */
    fun poll(ctx: Context): JSONObject {
        val deviceId = URLEncoder.encode(Store.deviceId(ctx), "UTF-8")
        return request(ctx, "GET", "/v1/poll?device_id=$deviceId${nsSuffix("&")}", null, 35_000, withAuth = true)
    }

    /** POST /v1/result — send the encrypted result. */
    fun postResult(ctx: Context, cmdId: String, iv: ByteArray, ct: ByteArray) {
        val body = JSONObject()
            .put("device_id", Store.deviceId(ctx))
            .put("cmd_id", cmdId)
            .put("iv", Crypto.b64(iv))
            .put("ct", Crypto.b64(ct))
        request(ctx, "POST", "/v1/result${nsSuffix("?")}", body, 20_000, withAuth = true)
    }
}
