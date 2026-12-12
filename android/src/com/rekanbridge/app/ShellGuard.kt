package com.rekanbridge.app

/**
 * Privileged shell channel guard (pure, host-JVM testable).
 * The main gate remains the per-command native confirmation on the phone;
 * this deny list is conservative: credentials, other apps' private data,
 * and destructive system commands never reach the confirmation.
 */
object ShellGuard {

    const val MAX_COMMAND_BYTES = 2048
    const val MAX_OUTPUT_BYTES = 64 * 1024
    const val DEFAULT_TIMEOUT_SEC = 30
    const val MAX_TIMEOUT_SEC = 60

    private val CREDENTIAL_PATTERNS = listOf(
        "keystore", ".jks", "keystore.properties", "shared_prefs",
        "rekanbridge_token", "rb1.", "pairing", "androidkeystore",
        "/data/data/com.rekanbridge.app", "token"
    )

    private val DESTRUCTIVE_PATTERNS = listOf(
        "rm -rf /", "rm -rf /*", "mkfs", "dd if=", "dd of=", ">/dev/",
        "reboot", "factory", "wipe", "pm uninstall", "pm clear",
        "enabled_accessibility_services", "su -c", "su root"
    )

    // /data/data/<other-package> or /data/user/<n>/<other-package>
    private val OTHER_PRIVATE_DATA = Regex("""/data/(?:data|user/\d+)/([a-zA-Z0-9_.]+)""")

    /** Return the denial reason, or null when the command may proceed to confirmation. */
    fun denyReason(cmd: String): String? {
        if (cmd.isBlank()) return "Empty command"
        if (cmd.toByteArray(Charsets.UTF_8).size > MAX_COMMAND_BYTES) {
            return "Command exceeds $MAX_COMMAND_BYTES bytes"
        }
        for (ch in cmd) {
            val c = ch.code
            if ((c < 0x20 && ch != '\t') || c in 0x202A..0x202E || c in 0x2066..0x2069) {
                return "Command contains forbidden control/bidi characters"
            }
        }
        val lower = cmd.lowercase()
        for (p in CREDENTIAL_PATTERNS) {
            if (lower.contains(p)) return "Command touches credentials (pattern: $p)"
        }
        for (p in DESTRUCTIVE_PATTERNS) {
            if (lower.contains(p)) return "Destructive/forbidden command (pattern: $p)"
        }
        for (m in OTHER_PRIVATE_DATA.findAll(lower)) {
            val pkg = m.groupValues[1]
            if (pkg != "com.rekanbridge.app") {
                return "Command touches another app's private data ($pkg)"
            }
        }
        return null
    }

    fun clampTimeout(sec: Int): Int =
        if (sec <= 0) DEFAULT_TIMEOUT_SEC else sec.coerceIn(1, MAX_TIMEOUT_SEC)

    /** Cut text to at most [maxBytes] UTF-8 bytes; return text + truncated flag. */
    fun truncateOutput(text: String, maxBytes: Int = MAX_OUTPUT_BYTES): Pair<String, Boolean> {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return text to false
        var end = maxBytes
        // Back up to a valid UTF-8 character boundary.
        while (end > 0 && (bytes[end - 1].toInt() and 0xC0) == 0x80) end--
        // Avoid cutting mid-multibyte-sequence: check the last lead byte.
        if (end > 0) {
            val lead = bytes[end - 1].toInt() and 0xFF
            val need = when {
                lead >= 0xF0 -> 4
                lead >= 0xE0 -> 3
                lead >= 0xC0 -> 2
                else -> 1
            }
            if (need > 1) end -= 1
        }
        return String(bytes, 0, end, Charsets.UTF_8) to true
    }
}
