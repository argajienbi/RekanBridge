package com.rekanbridge.app

open class CmdException(val code: String, message: String) : Exception(message)

/**
 * Control session state. A session lives only in process memory: if the
 * process dies, the session is considered dead (safe by default).
 */
object Session {
    const val IDLE_TIMEOUT_MS: Long = 30L * 60L * 1000L

    @Volatile var active: Boolean = false
        private set
    @Volatile var lastActivityMs: Long = 0L
        private set
    @Volatile var stopReason: String = ""
        private set

    /** Sensitive-action patterns allowed during this session ("keyword|text"). */
    val allowedPatterns: MutableSet<String> = HashSet()

    /** "This session" shell permission from the native confirmation; reset on every session start/stop. */
    @Volatile var shellAllowed: Boolean = false

    private val listeners = ArrayList<(Boolean) -> Unit>()

    fun addListener(l: (Boolean) -> Unit) {
        synchronized(listeners) { if (!listeners.contains(l)) listeners.add(l) }
    }

    fun removeListener(l: (Boolean) -> Unit) {
        synchronized(listeners) { listeners.remove(l) }
    }

    fun start() {
        synchronized(allowedPatterns) { allowedPatterns.clear() }
        shellAllowed = false
        active = true
        lastActivityMs = System.currentTimeMillis()
        stopReason = ""
        notifyListeners()
    }

    fun stop(reason: String) {
        val wasActive = active
        active = false
        stopReason = reason
        shellAllowed = false
        synchronized(allowedPatterns) { allowedPatterns.clear() }
        if (wasActive) notifyListeners()
    }

    fun touch() {
        lastActivityMs = System.currentTimeMillis()
    }

    fun idleExpired(): Boolean =
        active && System.currentTimeMillis() - lastActivityMs > IDLE_TIMEOUT_MS

    fun isPatternAllowed(pattern: String): Boolean =
        synchronized(allowedPatterns) { allowedPatterns.contains(pattern) }

    fun allowPattern(pattern: String) {
        synchronized(allowedPatterns) { allowedPatterns.add(pattern) }
    }

    private fun notifyListeners() {
        val copy = synchronized(listeners) { ArrayList(listeners) }
        for (l in copy) {
            try { l(active) } catch (e: Exception) { /* a broken listener must not take the session down */ }
        }
    }
}

/** Package blocklist & sensitive-action keywords (PROTOCOL.md, security section). */
object Guard {
    private val BLOCK_SUBSTRINGS = listOf(
        "bca", "bri", "bsi", "bsm", "byond", "mandiri", "bni", "btn", "cimb", "danamon", "permata",
        "ovo", "dana", "gopay", "gojek", "shopeepay", "linkaja", "jenius",
        "blu", "seabank", "jago", "neo", "flip", "kredivo", "finaccel", "akulaku", "silvrr"
    )

    // Detection list matched against other apps' on-screen text, so it is
    // deliberately multilingual: Indonesian keywords are kept and English
    // equivalents added. These are not UI strings — do not "translate" them away.
    private val SENSITIVE_KEYWORDS = listOf(
        "kirim", "bayar", "transfer", "hapus", "konfirmasi", "setuju",
        "beli", "checkout", "tarik", "top up",
        "send", "pay", "delete", "confirm", "agree", "buy", "withdraw"
    )

    fun isBlocked(pkg: String?): Boolean {
        if (pkg.isNullOrEmpty()) return false
        val p = pkg.lowercase()
        if (p == "com.android.settings") return true
        if (p == "com.rekanbridge.app") return true
        if (p.contains("keyguard")) return true
        return BLOCK_SUBSTRINGS.any { p.contains(it) }
    }

    /** Return the first matching sensitive keyword, or null. */
    fun sensitiveKeyword(text: String?): String? {
        if (text.isNullOrEmpty()) return null
        val t = text.lowercase()
        return SENSITIVE_KEYWORDS.firstOrNull { t.contains(it) }
    }

    fun patternFor(keyword: String, nodeText: String?): String {
        val norm = (nodeText ?: "").lowercase().trim().replace(Regex("\\s+"), " ").take(48)
        return "$keyword|$norm"
    }
}
