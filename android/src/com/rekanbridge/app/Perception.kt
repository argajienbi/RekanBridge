package com.rekanbridge.app

import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/**
 * Event-driven perception cache (PROTOCOL-V3.md §2.3).
 *
 * Accessibility events only set a dirty flag; after a 40 ms debounce
 * (last window wins) the element + fp cache is rebuilt in the background —
 * only while a control session is active and the foreground app is not
 * blocked. The cache is cleared when the foreground switches to a blocked
 * app; the cache never reads a blocked app.
 *
 * Event-based settle (§6.4): wait for 120 ms of quiet with no new event,
 * 1500 ms timeout; with no events (cache dead) fall back to polling.
 */
object PerceptionCache {

    const val DEBOUNCE_MS = 40L
    const val SETTLE_QUIET_MS = 120L
    const val SETTLE_TIMEOUT_MS = 1500L

    data class Cached(
        val pkg: String,
        val entries: List<RefEntry>,
        val fp: String,
        val builtMs: Long
    ) {
        fun state(): ScreenState = ScreenState.of(pkg, entries)
    }

    @Volatile private var dirty: Boolean = true
    @Volatile private var cache: Cached? = null
    @Volatile var lastEventMs: Long = 0L
        private set
    @Volatile private var everEvent: Boolean = false

    private val handler = Handler(Looper.getMainLooper())
    private val builder = Executors.newSingleThreadExecutor { r ->
        Thread(r, "rekanbridge-perception").apply { isDaemon = true }
    }
    private var pendingRebuild: Runnable? = null

    /** Called by BridgeAccessibilityService on every subscribed event. */
    fun onEvent(pkg: String) {
        lastEventMs = System.currentTimeMillis()
        everEvent = true
        if (!Session.active) {
            clear()
            return
        }
        if (Guard.isBlocked(pkg)) {
            clear()
            return
        }
        dirty = true
        scheduleRebuild()
    }

    private fun scheduleRebuild() {
        synchronized(this) {
            pendingRebuild?.let { handler.removeCallbacks(it) }
            val r = Runnable {
                synchronized(this) { pendingRebuild = null }
                builder.execute { rebuildInBackground() }
            }
            pendingRebuild = r
            handler.postDelayed(r, DEBOUNCE_MS)
        }
    }

    private fun rebuildInBackground() {
        if (!Session.active) {
            clear()
            return
        }
        val a11y = BridgeAccessibilityService.instance ?: return
        val fg = a11y.foregroundPackage()
        if (Guard.isBlocked(fg)) {
            clear()
            return
        }
        try {
            buildFresh(a11y)
        } catch (e: Exception) {
            // Rebuild failed: cache stays dirty; the next snap is fresh.
        }
    }

    @Synchronized
    fun clear() {
        cache = null
        dirty = true
    }

    /** Build a fresh cache now (snapshot + assign + fp). */
    fun buildFresh(a11y: BridgeAccessibilityService): Cached {
        val fg = a11y.foregroundPackage()
        val (_, datas) = a11y.snapshotNodes()
        val entries = RefEngine.assign(datas, a11y.screenWidth(), a11y.screenHeight())
        val built = Cached(fg, entries, ScreenFp.exact(fg, entries), System.currentTimeMillis())
        synchronized(this) {
            cache = built
            dirty = false
        }
        return built
    }

    /**
     * Take a screen snapshot: from cache when clean (cached=true + age),
     * otherwise build fresh. A blocked app is never read (the caller
     * checks the blocklist before this).
     */
    fun get(a11y: BridgeAccessibilityService): Pair<Cached, Boolean> {
        val c = synchronized(this) { cache }
        if (!dirty && c != null && c.pkg == a11y.foregroundPackage()) {
            return c to true
        }
        return buildFresh(a11y) to false
    }

    /** Snapshot for prefetch (§6.5): instant from cache; build fresh when empty. */
    fun peek(a11y: BridgeAccessibilityService): Pair<Cached, Boolean> {
        val c = synchronized(this) { cache }
        if (c != null && c.pkg == a11y.foregroundPackage()) return c to !dirty
        return buildFresh(a11y) to false
    }

    fun currentState(a11y: BridgeAccessibilityService): ScreenState = get(a11y).first.state()

    /**
     * Event-based settle: true when >= 120 ms of quiet is reached before
     * the 1500 ms timeout. With no events at all (cache dead): short
     * polling fallback (sleep 250 ms) and return false.
     */
    fun settleWait(): Boolean {
        if (!everEvent) {
            Thread.sleep(250)
            return false
        }
        val deadline = System.currentTimeMillis() + SETTLE_TIMEOUT_MS
        while (true) {
            val now = System.currentTimeMillis()
            if (now - lastEventMs >= SETTLE_QUIET_MS) return true
            if (now >= deadline) return false
            Thread.sleep(20)
        }
    }
}
