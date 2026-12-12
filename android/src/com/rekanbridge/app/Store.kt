package com.rekanbridge.app

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Identity & settings storage.
 * The pairing token is encrypted with an AES-GCM key in the Android
 * Keystore (alias "rekanbridge_token"); ciphertext + IV live in
 * MODE_PRIVATE SharedPreferences. If the Keystore fails, it falls back to
 * a plain token in the same prefs (tokenKeystore=false flag) so the app
 * keeps working.
 */
object Store {
    private const val PREFS = "rekanbridge"
    private const val KEYSTORE_ALIAS = "rekanbridge_token"

    @Volatile var tokenKeystore: Boolean = false
        private set

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun ensureIdentity(ctx: Context) {
        val p = prefs(ctx)
        if (p.getString("device_id", null).isNullOrEmpty() || loadToken(ctx) == null) {
            regenerate(ctx)
        }
    }

    @Synchronized
    fun regenerate(ctx: Context) {
        val rnd = SecureRandom()
        val idBytes = ByteArray(8); rnd.nextBytes(idBytes)
        val token = ByteArray(32); rnd.nextBytes(token)
        prefs(ctx).edit()
            .putString("device_id", Crypto.hex(idBytes))
            .putBoolean("paired", false)
            .apply()
        saveToken(ctx, token)
    }

    fun deviceId(ctx: Context): String {
        ensureIdentity(ctx)
        return prefs(ctx).getString("device_id", "") ?: ""
    }

    fun token(ctx: Context): ByteArray {
        ensureIdentity(ctx)
        return loadToken(ctx) ?: ByteArray(32)
    }

    fun pairingCode(ctx: Context): String =
        "RB1.${deviceId(ctx)}.${Crypto.b64urlNoPad(token(ctx))}"

    fun getRelayUrl(ctx: Context): String =
        (prefs(ctx).getString("relay_url", "") ?: "").trim().trimEnd('/')

    fun setRelayUrl(ctx: Context, url: String) {
        prefs(ctx).edit()
            .putString("relay_url", url.trim().trimEnd('/'))
            .putBoolean("paired", false)
            .apply()
    }

    fun isPaired(ctx: Context): Boolean = prefs(ctx).getBoolean("paired", false)

    fun setPaired(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean("paired", v).apply()
    }

    /**
     * The user's last control desire (session switch). Used by A11yKeeper:
     * while true, a dead accessibility service is restored automatically.
     * An explicit stop (switch off / Stop button) clears it; an automatic
     * stop (screen off / idle) does not.
     */
    fun controlDesired(ctx: Context): Boolean = prefs(ctx).getBoolean("control_desired", false)

    fun setControlDesired(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean("control_desired", v).apply()
    }

    /** Privileged shell channel opt-in (default off; separate from the session switch). */
    fun shellEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean("shell_enabled", false)

    fun setShellEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean("shell_enabled", v).apply()
    }

    /** Automatic known-popup reflex (PROTOCOL-V2 §4; default ON). */
    fun reflexEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean("reflex_enabled", true)

    fun setReflexEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean("reflex_enabled", v).apply()
    }

    /**
     * Standby desired by the user: BridgeService keeps slow-polling while
     * the control session is off so the CLI can tell an offline phone from
     * a dead session. Default true; turned off only via the "Turn off
     * standby" notification action, turned back on when a session starts
     * or the relay URL is saved.
     */
    fun standbyDesired(ctx: Context): Boolean = prefs(ctx).getBoolean("standby_desired", true)

    fun setStandbyDesired(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean("standby_desired", v).apply()
    }

    fun lastPollOkMs(ctx: Context): Long = prefs(ctx).getLong("last_poll_ok", 0L)

    fun setLastPollOk(ctx: Context, ms: Long) {
        prefs(ctx).edit().putLong("last_poll_ok", ms).apply()
    }

    // ---- Token vault (Android Keystore) ----

    private fun keystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        (ks.getEntry(KEYSTORE_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun saveToken(ctx: Context, token: ByteArray) {
        val p = prefs(ctx)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
            val ct = cipher.doFinal(token)
            p.edit()
                .putString("token_iv", Crypto.b64(cipher.iv))
                .putString("token_ct", Crypto.b64(ct))
                .remove("token_plain")
                .apply()
            tokenKeystore = true
        } catch (e: Exception) {
            p.edit().putString("token_plain", Crypto.b64(token)).apply()
            tokenKeystore = false
        }
    }

    private fun loadToken(ctx: Context): ByteArray? {
        val p = prefs(ctx)
        val iv = p.getString("token_iv", null)
        val ct = p.getString("token_ct", null)
        if (iv != null && ct != null) {
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, Crypto.b64d(iv)))
                val plain = cipher.doFinal(Crypto.b64d(ct))
                tokenKeystore = true
                return plain
            } catch (e: Exception) {
                // fall through to the fallback below
            }
        }
        val plain = p.getString("token_plain", null) ?: return null
        tokenKeystore = false
        return try { Crypto.b64d(plain) } catch (e: Exception) { null }
    }
}

/** In-app audit log: last 200 entries in SharedPreferences. */
object Audit {
    private const val KEY = "audit_log"
    private const val MAX = 200

    @Synchronized
    fun add(ctx: Context, type: String, summary: String, result: String) {
        val p = ctx.getSharedPreferences("rekanbridge", Context.MODE_PRIVATE)
        val arr = try {
            JSONArray(p.getString(KEY, "[]") ?: "[]")
        } catch (e: Exception) {
            JSONArray()
        }
        val entry = JSONObject()
            .put("ts", System.currentTimeMillis() / 1000)
            .put("type", type)
            .put("summary", summary)
            .put("result", result)
        arr.put(entry)
        while (arr.length() > MAX) arr.remove(0)
        p.edit().putString(KEY, arr.toString()).apply()
    }

    fun entries(ctx: Context): List<JSONObject> {
        val p = ctx.getSharedPreferences("rekanbridge", Context.MODE_PRIVATE)
        val arr = try {
            JSONArray(p.getString(KEY, "[]") ?: "[]")
        } catch (e: Exception) {
            JSONArray()
        }
        val out = ArrayList<JSONObject>()
        for (i in 0 until arr.length()) out.add(arr.optJSONObject(i) ?: JSONObject())
        return out
    }
}
