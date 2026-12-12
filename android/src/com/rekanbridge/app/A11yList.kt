package com.rekanbridge.app

/**
 * Pure logic for the `enabled_accessibility_services` list (Settings.Secure).
 * Android format: components separated by ':', each component "package/class"
 * or the short form "package/.Class". Nothing here touches Android APIs,
 * so it can be tested on the host JVM.
 */
object A11yList {

    const val OWN_PACKAGE = "com.rekanbridge.app"
    const val OWN_CLASS = "com.rekanbridge.app.BridgeAccessibilityService"

    /** Full form: com.rekanbridge.app/com.rekanbridge.app.BridgeAccessibilityService */
    const val OWN_FULL = "$OWN_PACKAGE/$OWN_CLASS"

    /** Short form: com.rekanbridge.app/.BridgeAccessibilityService */
    const val OWN_SHORT = "$OWN_PACKAGE/.BridgeAccessibilityService"

    fun parse(raw: String?): List<String> {
        if (raw.isNullOrBlank() || raw.trim() == "null") return emptyList()
        return raw.split(':').map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** Normalize one entry to the full "package/full.class" form. */
    fun normalize(entry: String): String {
        val e = entry.trim()
        val slash = e.indexOf('/')
        if (slash <= 0) return e
        val pkg = e.substring(0, slash)
        val cls = e.substring(slash + 1)
        val fullCls = if (cls.startsWith(".")) pkg + cls else cls
        return "$pkg/$fullCls"
    }

    fun containsOwn(raw: String?): Boolean =
        parse(raw).any { normalize(it) == OWN_FULL }

    /**
     * Return a new list containing the RekanBridge component, keeping
     * every other already-active service. Idempotent: if our own component
     * is already present (full or short form), the list is returned as-is
     * (only its separators are tidied).
     */
    fun withOwn(raw: String?): String {
        val entries = parse(raw)
        if (entries.any { normalize(it) == OWN_FULL }) {
            return entries.joinToString(":")
        }
        return (entries + OWN_FULL).joinToString(":")
    }

    /** Return the list without the RekanBridge component (other services kept). */
    fun withoutOwn(raw: String?): String =
        parse(raw).filter { normalize(it) != OWN_FULL }.joinToString(":")
}
