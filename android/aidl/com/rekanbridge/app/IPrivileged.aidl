package com.rekanbridge.app;

/**
 * RekanBridge privileged UserService interface (runs as shell/root
 * via Shizuku). The activation verbs are fixed; the shell verb can only
 * be called by the RekanBridge app itself after opt-in + native
 * confirmation on the phone (enforced app-side, before the binder call).
 */
interface IPrivileged {
    /** UID of the privileged process (2000 = shell, 0 = root). */
    int probe();

    /** Grant WRITE_SECURE_SETTINGS to com.rekanbridge.app itself. */
    boolean grantSecureSettings();

    /**
     * Write Settings.Secure enabled_accessibility_services (adding the
     * RekanBridge component, keeping other services) + accessibility_enabled=1.
     */
    boolean enableAccessibility();

    /** Add com.rekanbridge.app to the deviceidle (battery) whitelist. */
    boolean whitelistBattery();

    /** Grant RekanBridge's own runtime permissions (POST_NOTIFICATIONS) via pm grant. */
    boolean grantRuntimePermissions();

    /**
     * Best-effort ColorOS/Realme autostart/popup appops.
     * Returns JSON {ok, detail} — honest when a verb is unavailable.
     */
    String autostartAppops();

    /** Compact status as JSON: uid, secureSettings, a11yListed, batteryWhitelisted. */
    String status();

    /**
     * Run a shell command as the privileged UID.
     * Returns JSON {exit, stdout, stderr, truncated, timedOut, uid}.
     * Output is capped at 64 KiB; timeout is clamped to 1..60 seconds.
     */
    String shell(String cmd, int timeoutSec);

    /** Screenshot via screencap, returned as JPEG (empty on failure). */
    byte[] screencapJpeg(int maxWidth, int quality);

    /** Dump the UI hierarchy via uiautomator (XML, capped at 128 KiB). */
    String uiDump();
}
