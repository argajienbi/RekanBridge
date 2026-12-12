package com.rekanbridge.app

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import rikka.shizuku.Shizuku
import rikka.sui.Sui
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Bridge to Shizuku (including the Shizuku-Next fork, which keeps the
 * moe.shizuku.* package & API). This path frees accessibility activation
 * from the sideloaded-app "Restricted settings" block (shown as "Setelan
 * terbatas" in the Indonesian locale): the privileged UserService grants
 * WRITE_SECURE_SETTINGS, then writes enabled_accessibility_services
 * directly, like the dsh-go mechanism.
 *
 * The privileged shell channel also goes through here: the UserService is
 * bound once and reused while the app process lives; the shell verb is
 * only called by the Executor after opt-in + native confirmation + deny list.
 */
object ShizukuBridge {

    const val MANAGER_PACKAGE = "moe.shizuku.privileged.api"
    const val REQUEST_CODE = 4601

    enum class State { NOT_INSTALLED, NOT_RUNNING, NO_PERMISSION, READY }

    data class ActivationResult(
        val ok: Boolean,
        val message: String,
        val uid: Int = -1,
        val secureSettings: Boolean = false,
        val accessibility: Boolean = false,
        val battery: Boolean = false,
        val runtimePerms: Boolean = false,
        val autostartOk: Boolean = false
    )

    fun managerInstalled(ctx: Context): Boolean {
        if (Sui.isSui()) return true
        return try {
            ctx.packageManager.getPackageInfo(MANAGER_PACKAGE, 0)
            true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun state(ctx: Context): State {
        val running = try { Shizuku.pingBinder() } catch (e: Exception) { false }
        if (!running) {
            return if (managerInstalled(ctx)) State.NOT_RUNNING else State.NOT_INSTALLED
        }
        val granted = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            false
        }
        return if (granted) State.READY else State.NO_PERMISSION
    }

    fun uid(): Int = try { Shizuku.getUid() } catch (e: Exception) { -1 }

    fun uidLabel(): String = when (uid()) {
        0 -> "root (UID 0)"
        2000 -> "shell (UID 2000)"
        -1 -> "unknown"
        else -> "UID ${uid()}"
    }

    fun requestPermission() {
        try {
            Shizuku.requestPermission(REQUEST_CODE)
        } catch (e: Exception) { /* the state will show on the card */ }
    }

    // ---------- UserService binding (reused) ----------

    @Volatile private var service: IPrivileged? = null
    private var connection: ServiceConnection? = null
    private var args: Shizuku.UserServiceArgs? = null

    @Synchronized
    private fun bindBlocking(ctx: Context): IPrivileged? {
        service?.let { svc ->
            try {
                svc.probe()
                return svc
            } catch (e: Exception) {
                service = null
            }
        }
        if (state(ctx) != State.READY) return null
        val a = Shizuku.UserServiceArgs(
            ComponentName(ctx.packageName, PrivilegedService::class.java.name)
        ).daemon(false).tag("rekanbridge-priv").processNameSuffix("privileged").version(1)
        args = a
        val latch = CountDownLatch(1)
        var binder: IBinder? = null
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, svc: IBinder?) {
                binder = svc
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                synchronized(this@ShizukuBridge) { service = null }
                latch.countDown()
            }
        }
        connection = conn
        Shizuku.bindUserService(a, conn)
        if (!latch.await(20, TimeUnit.SECONDS) || binder == null) return null
        val svc = IPrivileged.Stub.asInterface(binder)
        val uid = try { svc.probe() } catch (e: Exception) { -1 }
        if (uid != 0 && uid != 2000) return null
        service = svc
        return svc
    }

    /** Run a privileged shell command. Returns the result JSON or throws CmdException. */
    fun shell(ctx: Context, cmd: String, timeoutSec: Int): JSONObject {
        val svc = bindBlocking(ctx)
            ?: throw CmdException("shizuku_unavailable", "Shizuku channel unavailable (state: ${state(ctx)})")
        val raw = try {
            svc.shell(cmd, ShellGuard.clampTimeout(timeoutSec))
        } catch (e: Exception) {
            synchronized(this) { service = null }
            throw CmdException("shizuku_unavailable", "Shell call failed: ${e.message}")
        }
        return try {
            JSONObject(raw)
        } catch (e: Exception) {
            throw CmdException("internal", "Shell result unreadable")
        }
    }

    fun screencapJpeg(ctx: Context, maxWidth: Int, quality: Int): ByteArray {
        val svc = bindBlocking(ctx)
            ?: throw CmdException("shizuku_unavailable", "Shizuku channel unavailable (state: ${state(ctx)})")
        val bytes = try {
            svc.screencapJpeg(maxWidth, quality)
        } catch (e: Exception) {
            synchronized(this) { service = null }
            throw CmdException("shizuku_unavailable", "screencap failed: ${e.message}")
        }
        if (bytes.isEmpty()) {
            throw CmdException("internal", "screencap returned empty (secure windows / lock screen cannot be captured)")
        }
        return bytes
    }

    fun uiDump(ctx: Context): String {
        val svc = bindBlocking(ctx)
            ?: throw CmdException("shizuku_unavailable", "Shizuku channel unavailable (state: ${state(ctx)})")
        return try {
            svc.uiDump()
        } catch (e: Exception) {
            synchronized(this) { service = null }
            throw CmdException("shizuku_unavailable", "uiautomator dump failed: ${e.message}")
        }
    }

    // ---------- "Set everything up" activation ----------

    fun activate(ctx: Context, callback: (ActivationResult) -> Unit) {
        val mainHandler = Handler(Looper.getMainLooper())
        Thread {
            val result = try {
                activateBlocking(ctx)
            } catch (e: Exception) {
                ActivationResult(false, "Failed: ${e.message}")
            }
            Audit.add(
                ctx, "shizuku",
                "Set everything up: grant=${result.secureSettings} a11y=${result.accessibility} battery=${result.battery} notif=${result.runtimePerms} autostart=${result.autostartOk} uid=${result.uid}",
                if (result.ok) "ok" else "failed"
            )
            mainHandler.post { callback(result) }
        }.start()
    }

    private fun activateBlocking(ctx: Context): ActivationResult {
        val svc = bindBlocking(ctx)
            ?: return ActivationResult(false, "Shizuku is not ready yet (state: ${state(ctx)})")
        val uid = svc.probe()
        val grant = svc.grantSecureSettings()
        val a11y = svc.enableAccessibility()
        val battery = svc.whitelistBattery()
        val runtimePerms = svc.grantRuntimePermissions()
        val autostart = try {
            JSONObject(svc.autostartAppops()).optBoolean("ok")
        } catch (e: Exception) {
            false
        }
        val ok = a11y
        val msg = buildString {
            append(if (ok) "Accessibility active via Shizuku." else "Writing accessibility failed.")
            append(" Recovery permission: ${if (grant) "installed" else "failed"}.")
            append(" Battery whitelist: ${if (battery) "installed" else "failed"}.")
            append(" Notifications: ${if (runtimePerms) "allowed" else "needs manual setup"}.")
            append(" Autostart: ${if (autostart) "allowed via appops" else "set it manually in guide step 2"}.")
        }
        return ActivationResult(ok, msg, uid, grant, a11y, battery, runtimePerms, autostart)
    }
}
