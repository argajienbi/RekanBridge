package com.rekanbridge.app

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings

/**
 * Accessibility recovery (the dsh-go A11yKeeper pattern): when the app holds
 * WRITE_SECURE_SETTINGS (granted via Shizuku) and the user wants control
 * active, a dead accessibility service is written back into
 * Settings.Secure with backoff. Only RekanBridge's own entry is touched;
 * other services are kept as-is.
 */
object A11yKeeper {

    @Volatile private var nextAttemptMs: Long = 0L
    @Volatile private var delayMs: Long = 5_000L

    fun hasSecureSettings(ctx: Context): Boolean =
        ctx.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    fun isListed(ctx: Context): Boolean {
        val current = Settings.Secure.getString(
            ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        )
        return A11yList.containsOwn(current)
    }

    /**
     * Rewrite the service registration right now. Returns true when,
     * after the write, the component is present in the list.
     */
    fun ensureEnabledNow(ctx: Context): Boolean {
        if (!hasSecureSettings(ctx)) return false
        return try {
            val current = Settings.Secure.getString(
                ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
            Settings.Secure.putString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                A11yList.withOwn(current)
            )
            Settings.Secure.putInt(
                ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1
            )
            val ok = isListed(ctx)
            if (ok) Audit.add(ctx, "keeper", "Accessibility rewritten into Settings.Secure", "ok")
            ok
        } catch (e: Exception) {
            Audit.add(ctx, "keeper", "Failed to write accessibility: ${e.message}", "failed")
            false
        }
    }

    /**
     * Periodic tick (from the BridgeService loop & UI refresh): when the
     * user wants control, the permission is held, but the service is not
     * bound yet, try to recover with backoff from 5 s up to 10 minutes.
     */
    fun tick(ctx: Context) {
        if (!Store.controlDesired(ctx)) return
        if (!hasSecureSettings(ctx)) return
        if (BridgeAccessibilityService.instance != null) {
            delayMs = 5_000L
            nextAttemptMs = 0L
            return
        }
        val now = System.currentTimeMillis()
        if (now < nextAttemptMs) return
        // Registered but not bound for more than a moment: rewrite it
        // (leaving/rejoining the list triggers a system rebind). Not
        // registered yet: write it in.
        ensureEnabledNow(ctx)
        nextAttemptMs = now + delayMs
        delayMs = minOf(delayMs * 2, 600_000L)
    }
}
