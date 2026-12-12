package com.rekanbridge.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Binder
import android.os.Process
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Shizuku UserService: runs as shell (UID 2000) or root (UID 0) in a
 * separate app_process.
 *
 * Activation verbs run fixed system commands from this code. The shell
 * verb runs commands from the RekanBridge app itself — the app only calls
 * it after user opt-in + per-command native confirmation + the ShellGuard
 * deny list (enforced app-side before the binder).
 *
 * The caller is verified: the calling UID must include the
 * com.rekanbridge.app package (checked reflectively via
 * IPackageManager.getPackagesForUid). Shizuku itself only loads this class
 * from a caller APK the user already permitted, so this is a second layer.
 */
class PrivilegedService : IPrivileged.Stub {

    constructor() : super()
    constructor(@Suppress("UNUSED_PARAMETER") context: Context?) : super()

    override fun probe(): Int {
        requireOwnCaller()
        return Process.myUid()
    }

    override fun grantSecureSettings(): Boolean {
        requireOwnCaller()
        runCmd("pm grant ${A11yList.OWN_PACKAGE} android.permission.WRITE_SECURE_SETTINGS")
        return secureSettingsGranted()
    }

    override fun enableAccessibility(): Boolean {
        requireOwnCaller()
        val current = runCmd("settings get secure enabled_accessibility_services").trim()
        val merged = A11yList.withOwn(current)
        runCmd("settings put secure enabled_accessibility_services $merged")
        runCmd("settings put secure accessibility_enabled 1")
        val after = runCmd("settings get secure enabled_accessibility_services").trim()
        val enabled = runCmd("settings get secure accessibility_enabled").trim()
        return A11yList.containsOwn(after) && enabled == "1"
    }

    override fun whitelistBattery(): Boolean {
        requireOwnCaller()
        runCmd("dumpsys deviceidle whitelist +${A11yList.OWN_PACKAGE}")
        return batteryWhitelisted()
    }

    override fun grantRuntimePermissions(): Boolean {
        requireOwnCaller()
        // POST_NOTIFICATIONS is a runtime permission since API 33; below
        // that, pm grant fails silently and that is fine.
        runCmd("pm grant ${A11yList.OWN_PACKAGE} android.permission.POST_NOTIFICATIONS")
        val out = runCmd("dumpsys package ${A11yList.OWN_PACKAGE}")
        return out.lineSequence().any {
            it.contains("POST_NOTIFICATIONS") && it.contains("granted=true")
        }
    }

    override fun autostartAppops(): String {
        requireOwnCaller()
        val attempts = StringBuilder()
        var ok = false
        // ColorOS/Realme & MIUI use the AUTO_START appop (op 10008 on some
        // ROMs). Best-effort: try the name, then the number, verify result.
        for (op in listOf("AUTO_START", "10008")) {
            val out = runCmd("cmd appops set ${A11yList.OWN_PACKAGE} $op allow")
            attempts.append("$op:set;")
            val check = runCmd("cmd appops get ${A11yList.OWN_PACKAGE} $op")
            if (check.contains("allow", ignoreCase = true)) {
                ok = true
                attempts.append("$op:allow;")
                break
            }
            if (out.isNotBlank()) attempts.append("$op:${out.trim().take(60)};")
        }
        // Background popup: the SYSTEM_ALERT_WINDOW appop as an approximation.
        runCmd("cmd appops set ${A11yList.OWN_PACKAGE} SYSTEM_ALERT_WINDOW allow")
        return JSONObject()
            .put("ok", ok)
            .put("detail", attempts.toString())
            .toString()
    }

    override fun status(): String {
        requireOwnCaller()
        val current = runCmd("settings get secure enabled_accessibility_services").trim()
        return JSONObject()
            .put("uid", Process.myUid())
            .put("secureSettings", secureSettingsGranted())
            .put("a11yListed", A11yList.containsOwn(current))
            .put("batteryWhitelisted", batteryWhitelisted())
            .toString()
    }

    override fun shell(cmd: String, timeoutSec: Int): String {
        requireOwnCaller()
        val timeout = ShellGuard.clampTimeout(timeoutSec)
        val result = runShell(cmd, timeout)
        val (stdout, outTrunc) = ShellGuard.truncateOutput(result.stdout)
        val (stderr, errTrunc) = ShellGuard.truncateOutput(result.stderr)
        return JSONObject()
            .put("exit", result.exit)
            .put("stdout", stdout)
            .put("stderr", stderr)
            .put("truncated", outTrunc || errTrunc)
            .put("timedOut", result.timedOut)
            .put("uid", Process.myUid())
            .toString()
    }

    override fun screencapJpeg(maxWidth: Int, quality: Int): ByteArray {
        requireOwnCaller()
        return try {
            val png = runBinary("screencap -p", 15)
            if (png.isEmpty()) return ByteArray(0)
            val bmp = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return ByteArray(0)
            val capW = if (maxWidth in 1..1080) maxWidth else 720
            val scaled = if (bmp.width > capW) {
                val h = (bmp.height.toLong() * capW / bmp.width).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bmp, capW, h, true)
            } else bmp
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 95), baos)
            baos.toByteArray()
        } catch (e: Exception) {
            ByteArray(0)
        }
    }

    override fun uiDump(): String {
        requireOwnCaller()
        val xml = runCmd(
            "uiautomator dump /data/local/tmp/rekanbridge_dump.xml >/dev/null 2>&1; " +
                "cat /data/local/tmp/rekanbridge_dump.xml"
        )
        val (cut, _) = ShellGuard.truncateOutput(xml, 128 * 1024)
        return cut
    }

    // ---------- Helpers ----------

    private data class ShellResult(
        val exit: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean
    )

    private fun runShell(cmd: String, timeoutSec: Int): ShellResult {
        return try {
            val proc = ProcessBuilder("sh", "-c", cmd).start()
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            val tOut = Thread { readInto(proc.inputStream, outBuf) }.apply { isDaemon = true; start() }
            val tErr = Thread { readInto(proc.errorStream, errBuf) }.apply { isDaemon = true; start() }
            val finished = proc.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                tOut.join(1000); tErr.join(1000)
                return ShellResult(-1, outBuf.toString(), errBuf.toString(), true)
            }
            tOut.join(2000); tErr.join(2000)
            ShellResult(proc.exitValue(), outBuf.toString(), errBuf.toString(), false)
        } catch (e: Exception) {
            ShellResult(-1, "", "failed to run: ${e.message}", false)
        }
    }

    private fun readInto(stream: java.io.InputStream, buf: StringBuilder) {
        try {
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                val chunk = CharArray(4096)
                while (true) {
                    val n = reader.read(chunk)
                    if (n < 0) break
                    synchronized(buf) {
                        if (buf.length < ShellGuard.MAX_OUTPUT_BYTES * 2) buf.append(chunk, 0, n)
                    }
                }
            }
        } catch (e: Exception) { /* stream force-closed on timeout */ }
    }

    private fun runBinary(cmd: String, timeoutSec: Int): ByteArray {
        return try {
            val proc = ProcessBuilder("sh", "-c", cmd).start()
            val baos = ByteArrayOutputStream()
            val t = Thread {
                try { proc.inputStream.copyTo(baos) } catch (e: Exception) { /* ignore */ }
            }.apply { isDaemon = true; start() }
            val finished = proc.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)
            if (!finished) proc.destroyForcibly()
            t.join(2000)
            baos.toByteArray()
        } catch (e: Exception) {
            ByteArray(0)
        }
    }

    private fun secureSettingsGranted(): Boolean {
        val out = runCmd("dumpsys package ${A11yList.OWN_PACKAGE}")
        // The permission line shows as
        // "android.permission.WRITE_SECURE_SETTINGS: granted=true".
        return out.lineSequence().any {
            it.contains("WRITE_SECURE_SETTINGS") && it.contains("granted=true")
        }
    }

    private fun batteryWhitelisted(): Boolean {
        val out = runCmd("dumpsys deviceidle whitelist")
        return out.lineSequence().any { it.contains(A11yList.OWN_PACKAGE) }
    }

    private fun requireOwnCaller() {
        val callingUid = Binder.getCallingUid()
        if (callingUid == Process.myUid()) return // internal call
        val packages = packagesForUid(callingUid)
        if (packages != null && !packages.contains(A11yList.OWN_PACKAGE)) {
            throw SecurityException("Caller is not ${A11yList.OWN_PACKAGE}")
        }
        // If IPackageManager reflection is unavailable, the Shizuku
        // permission gate (user permitted this app only) remains the guard.
    }

    private fun packagesForUid(uid: Int): List<String>? {
        return try {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "package")
                as? android.os.IBinder ?: return null
            val stub = Class.forName("android.content.pm.IPackageManager\$Stub")
            val pm = stub.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
                ?: return null
            val result = pm.javaClass.getMethod("getPackagesForUid", Int::class.javaPrimitiveType)
                .invoke(pm, uid) as? Array<*> ?: return null
            result.map { it.toString() }
        } catch (e: Exception) {
            null
        }
    }

    private fun runCmd(cmd: String): String {
        val r = runShell(cmd, 15)
        return r.stdout + r.stderr
    }
}
