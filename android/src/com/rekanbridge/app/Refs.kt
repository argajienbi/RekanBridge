package com.rekanbridge.app

/**
 * Screen refs + delta (PROTOCOL-V2 §2). Pure JVM logic: input is
 * [NodeData] (an AccessibilityNodeInfo mirror built on the Android side),
 * so pruning/fingerprints/delta can be host-tested:
 * test/RefsTest.kt.
 */
/** Mirror of Android RangeInfo (v0.3.1): slider/range values in their native units. */
data class RangeData(val min: Double, val max: Double, val cur: Double)

data class NodeData(
    val text: String,
    val desc: String,
    val id: String,
    val cls: String,
    val hint: String,
    val l: Int,
    val t: Int,
    val r: Int,
    val b: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checkable: Boolean,
    val longClickable: Boolean,
    val password: Boolean,
    val checked: Boolean,
    val focused: Boolean,
    val enabled: Boolean,
    val selected: Boolean,
    val visible: Boolean,
    // v3: focusable (focus verb §5) + compact classes of the 3 nearest ancestors (sid §2.1).
    val focusable: Boolean = false,
    val ancestors: List<String> = emptyList(),
    // v0.3.1: node RangeInfo (slider), null when not a range.
    val range: RangeData? = null
) {
    val interactive: Boolean get() = clickable || editable || scrollable || checkable || longClickable || range != null
    val width: Int get() = r - l
    val height: Int get() = b - t
    val centerX: Int get() = (l + r) / 2
    val centerY: Int get() = (t + b) / 2
    val label: String get() = text.ifEmpty { desc }
}

data class RefEntry(
    val ref: String,
    val k: String,
    val t: String,
    val d: String,
    val id: String,
    val l: Int,
    val top: Int,
    val r: Int,
    val b: Int,
    val f: String,
    val fingerprint: String,
    // v3 (§2.1/§5): stable sid, relative quadrant, element action verbs.
    val sid: String = "",
    val quad: String = "",
    val verbs: List<String> = emptyList(),
    // v0.3.1: slider range {"min","max","cur"} in refs; null when not a range.
    val rng: RangeData? = null
) {
    val centerX: Int get() = (l + r) / 2
    val centerY: Int get() = (top + b) / 2
}

data class RefDelta(
    val add: List<RefEntry>,
    val del: List<String>,
    val mod: List<RefEntry>,
    // v3: full deleted entries (v3 delta del has shape {r,sid}).
    val delEntries: List<RefEntry> = emptyList()
) {
    companion object {
        val EMPTY = RefDelta(emptyList(), emptyList(), emptyList())
    }
}

data class SnapResult(
    val seq: Long,
    val refsToSend: List<RefEntry>,
    val delta: RefDelta,
    val all: List<RefEntry>
)

object RefLogic {

    const val MAX_REFS = 120

    /** §2 compact kind from the Android class name. */
    fun kindOf(n: NodeData): String {
        if (n.editable) return "edit"
        if (n.range != null) return "seek"
        val c = n.cls
        return when {
            c.contains("SeekBar") -> "seek"
            c.contains("Button") && !c.contains("Image") -> "btn"
            c.contains("ImageButton") || c.contains("ImageView") -> "img"
            c.contains("CheckBox") -> "chk"
            c.contains("Switch") -> "sw"
            c.contains("EditText") -> "edit"
            c.contains("RecyclerView") || c.contains("ListView") || c.contains("ScrollView") -> "list"
            c.contains("WebView") -> "web"
            c.contains("TextView") -> "text"
            c.contains("ViewGroup") || c.endsWith(".View") || c == "android.view.View" -> "view"
            else -> "other"
        }
    }

    /** §2 space-joined flags: click, edit, scroll, pw, checked, focused, disabled, sel. */
    fun flagsOf(n: NodeData): String {
        val flags = ArrayList<String>()
        if (n.clickable) flags.add("click")
        if (n.editable) flags.add("edit")
        if (n.scrollable) flags.add("scroll")
        if (n.password) flags.add("pw")
        if (n.checked) flags.add("checked")
        if (n.range != null) flags.add("range")
        if (n.focused) flags.add("focused")
        if (!n.enabled) flags.add("disabled")
        if (n.selected) flags.add("sel")
        return flags.joinToString(" ")
    }

    /** §2 fingerprint: k + "|" + (t or d or id) + "|" + bounds quadrant (l/80, t/80 rounded). */
    fun fingerprintOf(n: NodeData): String {
        val label = when {
            n.text.isNotEmpty() -> n.text
            n.desc.isNotEmpty() -> n.desc
            else -> n.id
        }
        val qx = Math.round(n.l / 80f)
        val qy = Math.round(n.t / 80f)
        return "${kindOf(n)}|$label|$qx,$qy"
    }

    /**
     * §2 pruning: interactive nodes OR visible text/desc nodes (bounds
     * on screen, width&height > 0). Max 120, DFS order preserved.
     */
    fun prune(nodes: List<NodeData>, screenW: Int, screenH: Int): List<NodeData> {
        val out = ArrayList<NodeData>()
        for (n in nodes) {
            if (out.size >= MAX_REFS) break
            val keep = if (n.interactive) {
                true
            } else {
                val hasLabel = n.text.isNotEmpty() || n.desc.isNotEmpty()
                val inScreen = n.width > 0 && n.height > 0 &&
                    n.r > 0 && n.b > 0 && n.l < screenW && n.t < screenH
                hasLabel && inScreen
            }
            if (keep) out.add(n)
        }
        return out
    }

    /** mod = same ref but t/d/b/f changed (§2); v0.3.1: range value also triggers mod. */
    fun changed(a: RefEntry, b: RefEntry): Boolean =
        a.t != b.t || a.d != b.d || a.l != b.l || a.top != b.top || a.r != b.r || a.b != b.b || a.f != b.f ||
            a.rng != b.rng

    fun computeDelta(prev: List<RefEntry>, cur: List<RefEntry>): RefDelta {
        val prevByRef = prev.associateBy { it.ref }
        val curByRef = cur.associateBy { it.ref }
        val add = cur.filter { it.ref !in prevByRef }
        val delEntries = prev.filter { it.ref !in curByRef }
        val del = delEntries.map { it.ref }
        val mod = cur.filter { c ->
            val p = prevByRef[c.ref]
            p != null && changed(p, c)
        }
        return RefDelta(add, del, mod, delEntries)
    }
}

/**
 * Fingerprint -> eN ref map (N rises monotonically while the app session
 * runs; a ref is never reused for another fingerprint) + the delta
 * baseline of the last snap sent to the CLI.
 */
object RefEngine {

    private var nextN = 1
    private val fpToRef = HashMap<String, String>()
    private val refToFp = HashMap<String, String>()

    /** Last assigned entries by ref (for tap_ref/crop resolution). */
    private var lastAssigned: Map<String, RefEntry> = emptyMap()

    /** Last sent snap (delta baseline); null = none since connect. */
    private var lastSent: List<RefEntry>? = null

    var seq: Long = 0
        private set

    @Synchronized
    fun resetBaseline() {
        lastSent = null
    }

    @Synchronized
    fun fingerprintOf(ref: String): String? = refToFp[ref]

    @Synchronized
    fun entryOf(ref: String): RefEntry? = lastAssigned[ref]

    /** v3: last entry by stable sid. */
    @Synchronized
    fun entryBySid(sid: String): RefEntry? = lastAssigned.values.firstOrNull { it.sid == sid }

    /** v3: all entries from the last assign. */
    @Synchronized
    fun allLast(): List<RefEntry> = ArrayList(lastAssigned.values)

    private fun refFor(fp: String): String {
        fpToRef[fp]?.let { return it }
        val ref = "e${nextN++}"
        fpToRef[fp] = ref
        refToFp[ref] = fp
        return ref
    }

    /**
     * Prune + assign refs without changing the delta baseline (used by
     * batch internal polling). Duplicate-fingerprint entries in one snap:
     * the first wins (same fingerprint = same ref, §2).
     */
    @Synchronized
    fun assign(nodes: List<NodeData>, screenW: Int, screenH: Int): List<RefEntry> {
        val pruned = RefLogic.prune(nodes, screenW, screenH)
        val seen = HashSet<String>()
        val out = ArrayList<RefEntry>()
        for (n in pruned) {
            val fp = RefLogic.fingerprintOf(n)
            if (!seen.add(fp)) continue
            out.add(
                RefEntry(
                    ref = refFor(fp),
                    k = RefLogic.kindOf(n),
                    t = n.text,
                    d = n.desc,
                    id = n.id,
                    l = n.l,
                    top = n.t,
                    r = n.r,
                    b = n.b,
                    f = RefLogic.flagsOf(n),
                    fingerprint = fp,
                    sid = SidLogic.sidOfNode(n, screenW, screenH),
                    quad = SidLogic.quadrantRel(n.l, n.t, screenW, screenH),
                    verbs = ActionsTable.verbsFor(n),
                    rng = n.range
                )
            )
        }
        lastAssigned = out.associateBy { it.ref }
        return out
    }

    /**
     * Snap to send to the CLI. full=true or the first snap since connect
     * -> send all refs, empty delta. Otherwise send the delta against the
     * last sent snap and empty refs. seq rises on every snap.
     */
    @Synchronized
    fun snap(nodes: List<NodeData>, screenW: Int, screenH: Int, full: Boolean): SnapResult {
        val cur = assign(nodes, screenW, screenH)
        seq++
        val prev = lastSent
        val result = if (full || prev == null) {
            SnapResult(seq, cur, RefDelta.EMPTY, cur)
        } else {
            SnapResult(seq, emptyList(), RefLogic.computeDelta(prev, cur), cur)
        }
        lastSent = cur
        return result
    }

    /**
     * v3: snap from already-assigned entries (perception cache §2.3)
     * without re-assigning. Same delta/baseline rules as [snap].
     */
    @Synchronized
    fun snapFromEntries(cur: List<RefEntry>, full: Boolean): SnapResult {
        lastAssigned = cur.associateBy { it.ref }
        seq++
        val prev = lastSent
        val result = if (full || prev == null) {
            SnapResult(seq, cur, RefDelta.EMPTY, cur)
        } else {
            SnapResult(seq, emptyList(), RefLogic.computeDelta(prev, cur), cur)
        }
        lastSent = cur
        return result
    }

    /** Index of the first node with fingerprint [fp] in the current node list, or -1. */
    fun indexOfFingerprint(nodes: List<NodeData>, fp: String): Int {
        for (i in nodes.indices) {
            if (RefLogic.fingerprintOf(nodes[i]) == fp) return i
        }
        return -1
    }
}
