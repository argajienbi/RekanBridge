package com.rekanbridge.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * RekanBridge accessibility service: reads the screen tree, runs gestures,
 * takes screenshots, shows the pill overlay while a session is active, and
 * ends the session when the screen turns off.
 */
class BridgeAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: BridgeAccessibilityService? = null
            private set
    }

    @Volatile private var lastFgPackage: String = ""
    private var overlayView: LinearLayout? = null
    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val sessionListener: (Boolean) -> Unit = { active ->
        mainHandler.post { if (active) showOverlay() else hideOverlay() }
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                Session.stop("screen off")
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // v3 §2.3: event-driven perception event subscription.
        try {
            val info = serviceInfo
            if (info != null) {
                info.eventTypes =
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                    AccessibilityEvent.TYPE_VIEW_CLICKED or
                    AccessibilityEvent.TYPE_VIEW_FOCUSED or
                    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
                    AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
                serviceInfo = info
            }
        } catch (e: Exception) { /* the XML config still applies */ }
        Session.addListener(sessionListener)
        try {
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        } catch (e: Exception) { /* ignore */ }
        if (Session.active) mainHandler.post { showOverlay() }
    }

    override fun onDestroy() {
        Session.removeListener(sessionListener)
        try { unregisterReceiver(screenOffReceiver) } catch (e: Exception) { /* ignore */ }
        hideOverlay()
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrEmpty()) lastFgPackage = pkg
        // v3 §2.3: events only set the perception cache dirty flag.
        PerceptionCache.onEvent(pkg ?: lastFgPackage)
    }

    override fun onInterrupt() { /* no spoken feedback to stop */ }

    fun foregroundPackage(): String {
        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString()
        return if (!pkg.isNullOrEmpty()) pkg else lastFgPackage
    }

    // ---------- Screen tree ----------

    /** Pre-order DFS from the active window root, capped at 2000 raw nodes. */
    fun collectNodes(): List<AccessibilityNodeInfo> {
        val root = rootInActiveWindow ?: return emptyList()
        val out = ArrayList<AccessibilityNodeInfo>()
        val stack = ArrayList<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty() && out.size < 2000) {
            val node = stack.removeAt(stack.size - 1)
            out.add(node)
            val children = ArrayList<AccessibilityNodeInfo>()
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { children.add(it) }
            }
            for (i in children.size - 1 downTo 0) stack.add(children[i])
        }
        return out
    }

    private fun isInteractive(n: AccessibilityNodeInfo): Boolean =
        n.isClickable || n.isEditable || n.isScrollable || n.isCheckable || n.isLongClickable

    private fun nodeText(n: AccessibilityNodeInfo): String = n.text?.toString() ?: ""
    private fun nodeDesc(n: AccessibilityNodeInfo): String = n.contentDescription?.toString() ?: ""
    private fun nodeId(n: AccessibilityNodeInfo): String = n.viewIdResourceName ?: ""

    fun nodeJson(n: AccessibilityNodeInfo, index: Int): JSONObject {
        val r = Rect()
        n.getBoundsInScreen(r)
        val o = JSONObject()
        o.put("i", index)
        val text = nodeText(n); if (text.isNotEmpty()) o.put("text", text)
        val desc = nodeDesc(n); if (desc.isNotEmpty()) o.put("desc", desc)
        val id = nodeId(n); if (id.isNotEmpty()) o.put("id", id)
        o.put("cls", n.className?.toString() ?: "")
        o.put("b", JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom))
        o.put("click", n.isClickable)
        o.put("edit", n.isEditable)
        o.put("pw", n.isPassword)
        o.put("scroll", n.isScrollable)
        o.put("checked", n.isChecked)
        o.put("enabled", n.isEnabled)
        o.put("focused", n.isFocused)
        rangeOf(n)?.let { o.put("rng", rngJson(it)) }
        return o
    }

    /** Node RangeInfo as RangeData, or null when not a range. */
    fun rangeOf(n: AccessibilityNodeInfo): RangeData? =
        n.rangeInfo?.let { RangeData(it.min.toDouble(), it.max.toDouble(), it.current.toDouble()) }

    private fun rngJson(rng: RangeData): JSONObject = JSONObject()
        .put("min", rng.min)
        .put("max", rng.max)
        .put("cur", rng.cur)

    /**
     * Range node for a set_range target: the node itself, the first
     * descendant with RangeInfo, or the nearest ancestor with RangeInfo.
     */
    fun findRangeNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.rangeInfo != null) return node
        val stack = ArrayList<AccessibilityNodeInfo>()
        stack.add(node)
        var visited = 0
        while (stack.isNotEmpty() && visited < 200) {
            val cur = stack.removeAt(stack.size - 1)
            visited++
            if (cur.rangeInfo != null) return cur
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let { stack.add(it) }
            }
        }
        var ancestor = node.parent
        var depth = 0
        while (ancestor != null && depth < 4) {
            if (ancestor.rangeInfo != null) return ancestor
            ancestor = ancestor.parent
            depth++
        }
        return null
    }

    /** ACTION_SET_PROGRESS with a clamped value; true when the node accepts the action. */
    fun setProgress(node: AccessibilityNodeInfo, value: Double): Boolean {
        val bundle = Bundle()
        bundle.putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value.toFloat())
        return node.performAction(
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, bundle
        )
    }

    /**
     * ACTION_SCROLL_FORWARD/BACKWARD directly on the range node (a slider
     * raises/lowers its value); no isScrollable requirement, so an ancestor
     * list is not scrolled instead. True when the action is accepted.
     */
    fun scrollRangeNode(node: AccessibilityNodeInfo, forward: Boolean): Boolean {
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        return node.performAction(action)
    }

    fun buildTree(maxNodes: Int): JSONObject {
        val cap = if (maxNodes in 1..400) maxNodes else 400
        val nodes = JSONArray()
        var idx = 0
        for (n in collectNodes()) {
            if (idx >= cap) break
            val keep = nodeText(n).isNotEmpty() || nodeDesc(n).isNotEmpty() ||
                nodeId(n).isNotEmpty() || isInteractive(n) || n.isFocused
            if (!keep) continue
            nodes.put(nodeJson(n, idx))
            idx++
        }
        val out = JSONObject()
        out.put("package", foregroundPackage())
        out.put("nodes", nodes)
        return out
    }

    // ---------- Refs + delta (v2 §2) ----------

    fun screenWidth(): Int = resources.displayMetrics.widthPixels
    fun screenHeight(): Int = resources.displayMetrics.heightPixels

    private fun kindOfInfo(n: AccessibilityNodeInfo): String =
        RefLogic.kindOf(
            NodeData(
                "", "", "", n.className?.toString() ?: "", "", 0, 0, 0, 0,
                false, n.isEditable, false, false, false, false, false, false,
                true, false, true
            )
        )

    /** Compact classes of the 3 nearest ancestors (for sid §2.1). */
    private fun ancestorsOf(n: AccessibilityNodeInfo): List<String> {
        val out = ArrayList<String>()
        var cur = n.parent
        var depth = 0
        while (cur != null && depth < 3) {
            out.add(kindOfInfo(cur))
            cur = cur.parent
            depth++
        }
        return out
    }

    private fun toNodeData(n: AccessibilityNodeInfo): NodeData {
        val r = Rect()
        n.getBoundsInScreen(r)
        return NodeData(
            text = nodeText(n),
            desc = nodeDesc(n),
            id = nodeId(n),
            cls = n.className?.toString() ?: "",
            hint = n.hintText?.toString() ?: "",
            l = r.left, t = r.top, r = r.right, b = r.bottom,
            clickable = n.isClickable,
            editable = n.isEditable,
            scrollable = n.isScrollable,
            checkable = n.isCheckable,
            longClickable = n.isLongClickable,
            password = n.isPassword,
            checked = n.isChecked,
            focused = n.isFocused,
            enabled = n.isEnabled,
            selected = n.isSelected,
            visible = n.isVisibleToUser,
            focusable = n.isFocusable,
            ancestors = ancestorsOf(n),
            range = rangeOf(n)
        )
    }

    /** Live nodes + NodeData mirrors, index-aligned (same DFS order). */
    fun snapshotNodes(): Pair<List<AccessibilityNodeInfo>, List<NodeData>> {
        val infos = collectNodes()
        return infos to infos.map { toNodeData(it) }
    }

    private fun refJson(e: RefEntry): JSONObject {
        val o = JSONObject()
            .put("r", e.ref)
            .put("k", e.k)
            .put("t", e.t)
            .put("d", e.d)
            .put("id", e.id)
            .put("b", JSONArray().put(e.l).put(e.top).put(e.r).put(e.b))
            .put("f", e.f)
        // v0.3.1: additive rng (refs + delta add/mod use this path).
        e.rng?.let { o.put("rng", rngJson(it)) }
        return o
    }

    fun deltaJson(delta: RefDelta): JSONObject {
        val add = JSONArray()
        delta.add.forEach { add.put(refJson(it)) }
        val del = JSONArray()
        delta.del.forEach { del.put(it) }
        val mod = JSONArray()
        delta.mod.forEach { mod.put(refJson(it)) }
        return JSONObject().put("add", add).put("del", del).put("mod", mod)
    }

    /** v2 snap: {package, seq, refs, delta} per the RefEngine baseline rules. */
    fun snapJson(full: Boolean): JSONObject {
        val (_, datas) = snapshotNodes()
        val snap = RefEngine.snap(datas, screenWidth(), screenHeight(), full)
        val refs = JSONArray()
        snap.refsToSend.forEach { refs.put(refJson(it)) }
        return JSONObject()
            .put("package", foregroundPackage())
            .put("seq", snap.seq)
            .put("refs", refs)
            .put("delta", deltaJson(snap.delta))
    }

    /** Re-resolve the live node for a ref (same fingerprint in the current tree). */
    fun resolveRefNode(ref: String): AccessibilityNodeInfo? {
        val fp = RefEngine.fingerprintOf(ref) ?: return null
        val (infos, datas) = snapshotNodes()
        val idx = RefEngine.indexOfFingerprint(datas, fp)
        return if (idx >= 0) infos.getOrNull(idx) else null
    }

    // ---------- v3: v3 snap shape, sid resolution, extra actuation ----------

    private fun refJsonV3(e: RefEntry): JSONObject = JsonMaps.of(SnapShape.refMapV3(e))

    fun deltaJsonV3(delta: RefDelta): JSONObject = JsonMaps.of(SnapShape.deltaMapV3(delta))

    /**
     * v3 snap (§2.3 + §5): answers from the perception cache when clean.
     * Prefetch (§6.5): instant from cache, full refs, delta baseline
     * not consumed.
     */
    fun snapJsonV3(full: Boolean, prefetch: Boolean = false): JSONObject {
        val (cached, fromCache) = if (prefetch) PerceptionCache.peek(this) else PerceptionCache.get(this)
        val ageMs = (System.currentTimeMillis() - cached.builtMs).coerceAtLeast(0)
        val out = JSONObject()
            .put("package", cached.pkg)
            .put("fp", cached.fp)
            .put("cached", fromCache)
            .put("cache_age_ms", ageMs)
            .put("actions", JsonMaps.arrayOf(ActionsTable.build(cached.entries)))
        if (prefetch) {
            val refs = JSONArray()
            cached.entries.forEach { refs.put(refJsonV3(it)) }
            out.put("seq", RefEngine.seq)
            out.put("refs", refs)
            out.put("delta", deltaJsonV3(RefDelta.EMPTY))
            out.put("prefetch", true)
            return out
        }
        val snap = RefEngine.snapFromEntries(cached.entries, full)
        val refs = JSONArray()
        snap.refsToSend.forEach { refs.put(refJsonV3(it)) }
        out.put("seq", snap.seq)
        out.put("refs", refs)
        out.put("delta", deltaJsonV3(snap.delta))
        return out
    }

    /** Resolve a live node by stable sid (§2.1 order: sid -> ref -> locator). */
    fun resolveSidNode(sid: String): AccessibilityNodeInfo? {
        val (infos, datas) = snapshotNodes()
        val w = screenWidth()
        val h = screenHeight()
        for (i in datas.indices) {
            if (SidLogic.sidOfNode(datas[i], w, h) == sid) return infos.getOrNull(i)
        }
        return null
    }

    /** Index of the node with sid [sid] in the given snapshot, or -1. */
    fun indexOfSid(datas: List<NodeData>, sid: String): Int {
        val w = screenWidth()
        val h = screenHeight()
        for (i in datas.indices) {
            if (SidLogic.sidOfNode(datas[i], w, h) == sid) return i
        }
        return -1
    }

    /** Long-press a node: ACTION_LONG_CLICK (climbing to parents), else a bounds-center gesture. */
    fun longClickNode(node: AccessibilityNodeInfo) {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur.isLongClickable && cur.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return
            cur = cur.parent
            depth++
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.isEmpty) throw CmdException("internal", "Node has no bounds to long-press")
        longPressAt(r.centerX(), r.centerY())
    }

    /** Focus a node: ACTION_FOCUS first, else tap the bounds center (§4). */
    fun focusNode(node: AccessibilityNodeInfo) {
        if (node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) return
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.isEmpty) throw CmdException("internal", "Node has no bounds to focus")
        tapAt(r.centerX(), r.centerY())
    }

    /** Scroll the largest scrollable node via ACTION_SCROLL_* (§4); true on success. */
    fun scrollLargest(forward: Boolean): Boolean {
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0L
        val r = Rect()
        for (n in collectNodes()) {
            if (!n.isScrollable) continue
            n.getBoundsInScreen(r)
            val area = r.width().toLong() * r.height().toLong()
            if (area > bestArea) {
                bestArea = area
                best = n
            }
        }
        val node = best ?: return false
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        return node.performAction(action)
    }

    /** Scroll on the node or its nearest scrollable ancestor; true on success. */
    fun scrollNode(node: AccessibilityNodeInfo, forward: Boolean): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        while (cur != null && depth < 8) {
            if (cur.isScrollable && cur.performAction(action)) return true
            cur = cur.parent
            depth++
        }
        return false
    }

    /**
     * Read back a field's content for the text verifier (§6.3): the node
     * with the same sid, or the focused editable node. pw fields are never
     * read (returns null).
     */
    fun readBackText(sid: String?): String? {
        val (infos, datas) = snapshotNodes()
        var node: AccessibilityNodeInfo? = null
        if (!sid.isNullOrEmpty()) {
            val idx = indexOfSid(datas, sid)
            if (idx >= 0) node = infos.getOrNull(idx)
        }
        if (node == null) {
            node = infos.firstOrNull { it.isEditable && it.isFocused }
        }
        val n = node ?: return null
        if (n.isPassword) return null
        return n.text?.toString() ?: ""
    }

    /** Screen bitmap cropped to a region (for OCR/template §7); caller recycles. */
    fun captureRegionBitmap(x: Int?, y: Int?, w: Int?, h: Int?): Bitmap {
        val bmp = captureBitmap()
        if (x == null || y == null || w == null || h == null) return bmp
        val rect = clampRect(Rect(x, y, x + w, y + h), bmp.width, bmp.height)
        val cropped = Bitmap.createBitmap(bmp, rect.left, rect.top, rect.width(), rect.height())
        bmp.recycle()
        return cropped
    }

    /** First editable node in [node]'s subtree (including itself), or null. */
    fun findEditableDescendant(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable) return node
        val stack = ArrayList<AccessibilityNodeInfo>()
        stack.add(node)
        var visited = 0
        while (stack.isNotEmpty() && visited < 200) {
            val cur = stack.removeAt(stack.size - 1)
            visited++
            if (cur.isEditable) return cur
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let { stack.add(it) }
            }
        }
        return null
    }

    /** Is the keyboard (input method window) showing? */
    fun keyboardVisible(): Boolean {
        return try {
            windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        } catch (e: Exception) {
            false
        }
    }

    /** Bounds of the largest scrollable area on screen, or null. */
    fun largestScrollableBounds(): Rect? {
        var best: Rect? = null
        var bestArea = 0L
        val r = Rect()
        for (n in collectNodes()) {
            if (!n.isScrollable) continue
            n.getBoundsInScreen(r)
            val area = r.width().toLong() * r.height().toLong()
            if (area > bestArea) {
                bestArea = area
                best = Rect(r)
            }
        }
        return best
    }

    // ---------- Node search ----------

    private fun matches(n: AccessibilityNodeInfo, text: String?, desc: String?, id: String?): Boolean {
        if (id != null) {
            val nid = nodeId(n)
            if (nid != id && !nid.endsWith("/$id")) return false
        }
        if (text != null && !nodeText(n).contains(text, ignoreCase = true)) return false
        if (desc != null && !nodeDesc(n).contains(desc, ignoreCase = true)) return false
        return true
    }

    fun findNode(text: String?, desc: String?, id: String?, nth: Int): AccessibilityNodeInfo {
        val found = collectNodes().filter { matches(it, text, desc, id) }
        if (nth < 0 || nth >= found.size) {
            throw CmdException("node_not_found", "Node not found (matches=${found.size}, nth=$nth)")
        }
        return found[nth]
    }

    /** Node with sensitive text/desc covering point (x,y), if any. */
    fun sensitiveAtPoint(x: Int, y: Int): Pair<String, String>? {
        val r = Rect()
        for (n in collectNodes()) {
            n.getBoundsInScreen(r)
            if (!r.contains(x, y)) continue
            val kw = Guard.sensitiveKeyword(nodeText(n)) ?: Guard.sensitiveKeyword(nodeDesc(n))
            if (kw != null) {
                val label = nodeText(n).ifEmpty { nodeDesc(n) }
                return kw to label
            }
        }
        return null
    }

    fun findEditable(textHint: String?, descHint: String?, idHint: String?): AccessibilityNodeInfo {
        val editables = collectNodes().filter { it.isEditable }
        if (editables.isEmpty()) throw CmdException("node_not_found", "No editable text field")
        if (textHint != null || descHint != null || idHint != null) {
            val hit = editables.firstOrNull { n ->
                val hintOk = textHint == null ||
                    (n.hintText?.toString()?.contains(textHint, ignoreCase = true) == true) ||
                    nodeText(n).contains(textHint, ignoreCase = true)
                val descOk = descHint == null || nodeDesc(n).contains(descHint, ignoreCase = true)
                val idOk = idHint == null || nodeId(n) == idHint || nodeId(n).endsWith("/$idHint")
                hintOk && descOk && idOk
            }
            return hit ?: throw CmdException("node_not_found", "Text field with that hint not found")
        }
        return editables.firstOrNull { it.isFocused }
            ?: editables.firstOrNull { it.isVisibleToUser }
            ?: editables[0]
    }

    // ---------- Gestures ----------

    fun gesture(points: List<Pair<Float, Float>>, durationMs: Long) {
        if (points.isEmpty()) throw CmdException("internal", "Gesture has no points")
        val path = Path()
        path.moveTo(points[0].first, points[0].second)
        for (i in 1 until points.size) path.lineTo(points[i].first, points[i].second)
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(1, 10_000))
        val desc = GestureDescription.Builder().addStroke(stroke).build()
        val latch = CountDownLatch(1)
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        val ok = dispatchGesture(desc, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                completed.set(true)
                latch.countDown()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                latch.countDown()
            }
        }, null)
        if (!ok) throw CmdException("internal", "dispatchGesture rejected by the system")
        latch.await(5, TimeUnit.SECONDS)
        if (!completed.get()) throw CmdException("internal", "Gesture cancelled by the system")
    }

    fun tapAt(x: Int, y: Int) = gesture(listOf(x.toFloat() to y.toFloat()), 80)

    fun longPressAt(x: Int, y: Int) = gesture(listOf(x.toFloat() to y.toFloat()), 650)

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durMs: Long) =
        gesture(listOf(x1.toFloat() to y1.toFloat(), x2.toFloat() to y2.toFloat()), durMs)

    /** Click a node: ACTION_CLICK when possible (climbing to a clickable parent), else tap the bounds center. */
    fun clickNode(node: AccessibilityNodeInfo) {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            cur = cur.parent
            depth++
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.isEmpty) throw CmdException("internal", "Node has no bounds to tap")
        tapAt(r.centerX(), r.centerY())
    }

    // ---------- Screenshot ----------

    /** Capture a raw screen bitmap (caller must recycle). */
    fun captureBitmap(): Bitmap {
        if (Build.VERSION.SDK_INT < 30) {
            throw CmdException("internal", "Screenshot needs Android 11+ (API 30), this device is API ${Build.VERSION.SDK_INT}")
        }
        val latch = CountDownLatch(1)
        val resultRef = java.util.concurrent.atomic.AtomicReference<Bitmap?>(null)
        val errorRef = java.util.concurrent.atomic.AtomicReference<String?>(null)
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            screenshotExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    try {
                        val buffer = result.hardwareBuffer
                        val colorSpace = result.colorSpace
                        val hw = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                            ?: throw IllegalStateException("wrapHardwareBuffer failed")
                        val bmp = hw.copy(Bitmap.Config.ARGB_8888, false)
                        hw.recycle()
                        buffer.close()
                        resultRef.set(bmp)
                    } catch (e: Exception) {
                        errorRef.set("Failed to process screenshot: ${e.message}")
                    } finally {
                        latch.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    errorRef.set("takeScreenshot failed, code $errorCode")
                    latch.countDown()
                }
            }
        )
        if (!latch.await(15, TimeUnit.SECONDS)) {
            throw CmdException("internal", "Screenshot timed out")
        }
        errorRef.get()?.let { throw CmdException("internal", it) }
        return resultRef.get() ?: throw CmdException("internal", "Screenshot produced no image")
    }

    private fun encodeJpeg(bmp: Bitmap, maxW: Int, quality: Int): JSONObject {
        val scaled = if (maxW > 0 && bmp.width > maxW) {
            val h = (bmp.height.toLong() * maxW / bmp.width).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bmp, maxW, h, true)
        } else bmp
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        val out = JSONObject()
            .put("w", scaled.width)
            .put("h", scaled.height)
            .put("fmt", "jpeg")
            .put("b64", Crypto.b64(baos.toByteArray()))
        if (scaled !== bmp) scaled.recycle()
        return out
    }

    /** v1 screenshot: max width 720, JPEG q70. */
    fun screenshot(maxW: Int): JSONObject {
        val bmp = captureBitmap()
        try {
            val capW = if (maxW in 1..720) maxW else 720
            return encodeJpeg(bmp, capW, 70)
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Economical v2 §5 screenshot: full = v1 (≤720 q70), small = ≤480 q60,
     * crop = [crop] region (clamped to screen) q60.
     */
    fun screenshotMode(mode: String, maxW: Int, crop: Rect?): JSONObject {
        val bmp = captureBitmap()
        try {
            return when (mode) {
                "small" -> encodeJpeg(bmp, if (maxW in 1..480) maxW else 480, 60)
                "crop" -> {
                    val rect = clampRect(crop ?: centerRect(bmp.width, bmp.height, 360), bmp.width, bmp.height)
                    val cropped = Bitmap.createBitmap(bmp, rect.left, rect.top, rect.width(), rect.height())
                    try {
                        encodeJpeg(cropped, 0, 60)
                    } finally {
                        cropped.recycle()
                    }
                }
                else -> encodeJpeg(bmp, if (maxW in 1..720) maxW else 720, 70)
            }
        } finally {
            bmp.recycle()
        }
    }

    /** [size]×[size] crop centered at (cx, cy), clamped to screen, JPEG q60. */
    fun cropAround(cx: Int, cy: Int, size: Int): JSONObject {
        val bmp = captureBitmap()
        try {
            val rect = clampRect(
                Rect(cx - size / 2, cy - size / 2, cx + size / 2, cy + size / 2),
                bmp.width, bmp.height
            )
            val cropped = Bitmap.createBitmap(bmp, rect.left, rect.top, rect.width(), rect.height())
            try {
                return encodeJpeg(cropped, 0, 60)
            } finally {
                cropped.recycle()
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun centerRect(w: Int, h: Int, size: Int): Rect =
        Rect(w / 2 - size / 2, h / 2 - size / 2, w / 2 + size / 2, h / 2 + size / 2)

    private fun clampRect(rect: Rect, w: Int, h: Int): Rect {
        val left = rect.left.coerceIn(0, maxOf(0, w - 1))
        val top = rect.top.coerceIn(0, maxOf(0, h - 1))
        val right = rect.right.coerceIn(left + 1, w)
        val bottom = rect.bottom.coerceIn(top + 1, h)
        return Rect(left, top, right, bottom)
    }

    // ---------- Overlay pill ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun showOverlay() {
        if (overlayView != null) return
        try {
            val layout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(6), dp(6), dp(6))
                background = GradientDrawable().apply {
                    cornerRadius = dp(24).toFloat()
                    setColor(Color.parseColor("#1C1F24"))
                    setStroke(dp(1), Color.parseColor("#2DBE9B"))
                }
            }
            val label = TextView(this).apply {
                text = "Muse is controlling"
                setTextColor(Color.parseColor("#ECEFF1"))
                textSize = 13f
                setPadding(0, 0, dp(10), 0)
            }
            val stop = Button(this).apply {
                text = "Stop"
                textSize = 13f
                setTextColor(Color.parseColor("#0B0D10"))
                background = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor(Color.parseColor("#2DBE9B"))
                }
                setOnClickListener {
                    Store.setControlDesired(this@BridgeAccessibilityService, false)
                    Session.stop("stopped from overlay")
                }
            }
            layout.addView(label)
            layout.addView(stop)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(36)
            }
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            wm.addView(layout, params)
            overlayView = layout
        } catch (e: Exception) {
            // A failed overlay must not take the service down; the notification still has a Stop button.
        }
    }

    private fun hideOverlay() {
        val view = overlayView ?: return
        overlayView = null
        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            wm.removeView(view)
        } catch (e: Exception) { /* ignore */ }
    }
}
