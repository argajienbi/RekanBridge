package com.rekanbridge.app

import java.security.MessageDigest

/**
 * Pure JVM Protocol v3 logic (PROTOCOL-V3.md): stable sid, exact/fuzzy
 * screen fingerprints, program guard evaluation, loop detector, text
 * verifier, skill gate + resolution, shortcut registry, binder translator,
 * template matching, v2/v3 snap shapes, and the guarded program runner
 * core. No Android APIs, so it can be host-tested: test/V3LogicTest.kt
 * and test/ProgramParserTest.kt.
 */

// ---------- §2.1 Stable ID (sid) ----------

object SidLogic {

    /** label_norm: lowercase, whitespace collapsed, max 48 characters. */
    fun labelNorm(label: String): String =
        label.lowercase().trim().replace(Regex("\\s+"), " ").take(48)

    /** quadrant_rel: (l*8/width, t*8/height) rounded, screen-relative. */
    fun quadrantRel(l: Int, t: Int, screenW: Int, screenH: Int): String {
        val w = if (screenW > 0) screenW else 1
        val h = if (screenH > 0) screenH else 1
        val qx = Math.round(l * 8f / w)
        val qy = Math.round(t * 8f / h)
        return "$qx,$qy"
    }

    /** ancestor_sig: joined compact classes of the 3 nearest ancestors (or "-"). */
    fun ancestorSig(ancestors: List<String>): String {
        val sig = ancestors.take(3).filter { it.isNotEmpty() }.joinToString("/")
        return if (sig.isEmpty()) "-" else sig
    }

    fun sidSource(resId: String, kind: String, label: String, ancestorSig: String, quad: String): String =
        "$resId|$kind|${labelNorm(label)}|$ancestorSig|$quad"

    /** sid = first 8 hex of the element fingerprint's SHA-256. */
    fun sidOf(resId: String, kind: String, label: String, ancestorSig: String, quad: String): String =
        sha256Hex(sidSource(resId, kind, label, ancestorSig, quad)).take(8)

    fun sidOfNode(n: NodeData, screenW: Int, screenH: Int): String =
        sidOf(
            n.id, RefLogic.kindOf(n), n.label,
            ancestorSig(n.ancestors), quadrantRel(n.l, n.t, screenW, screenH)
        )

    fun sha256Hex(s: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

// ---------- §2.2 Screen fingerprint (fp) ----------

object ScreenFp {

    /** exact fp: first 16 hex of SHA-256 over package + sorted join of "sid@quadrant_rel". */
    fun exact(pkg: String, entries: List<RefEntry>): String {
        val joined = entries.map { "${it.sid}@${it.quad}" }.sorted().joinToString(",")
        return SidLogic.sha256Hex("$pkg|$joined").take(16)
    }

    fun exactFromSids(pkg: String, sidQuads: List<String>): String =
        SidLogic.sha256Hex("$pkg|${sidQuads.sorted().joinToString(",")}").take(16)

    fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() && b.isEmpty()) return 1.0
        val union = a.union(b).size
        if (union == 0) return 1.0
        return a.intersect(b).size.toDouble() / union.toDouble()
    }

    /** Fuzzy match: sid-set Jaccard >= min AND same package. */
    fun fuzzyMatch(pkgA: String, sidsA: Set<String>, pkgB: String, sidsB: Set<String>, min: Double = 0.90): Boolean =
        pkgA == pkgB && jaccard(sidsA, sidsB) >= min
}

// ---------- Screen state for guards/skills ----------

/** Normalized screen snapshot for guard evaluation & the skill gate. */
data class ScreenState(
    val pkg: String,
    val fp: String,
    val sids: Set<String>,
    val refs: Set<String>,
    val texts: List<String> // labels (text/desc) of all refs
) {
    companion object {
        fun of(pkg: String, entries: List<RefEntry>): ScreenState = ScreenState(
            pkg = pkg,
            fp = ScreenFp.exact(pkg, entries),
            sids = entries.map { it.sid }.toSet(),
            refs = entries.map { it.ref }.toSet(),
            texts = entries.flatMap { listOf(it.t, it.d) }.filter { it.isNotEmpty() }
        )

        val EMPTY = ScreenState("", ScreenFp.exact("", emptyList()), emptySet(), emptySet(), emptyList())
    }
}

// ---------- §3 Program guards ----------

sealed class GuardSpec {
    data class Fp(val hex: String) : GuardSpec()
    data class FpFuzzy(val sids: List<String>, val min: Double) : GuardSpec()
    data class Text(val text: String) : GuardSpec()
    data class AbsentText(val text: String) : GuardSpec()
    data class Sid(val sid: String) : GuardSpec()
    data class Ref(val ref: String) : GuardSpec()
    data class Pkg(val pkg: String) : GuardSpec()

    /** Map shape for JSON results (a failed guard is reported as-is). */
    fun toMap(): Map<String, Any?> = when (this) {
        is Fp -> mapOf("fp" to hex)
        is FpFuzzy -> mapOf("fp_fuzzy" to mapOf("sids" to sids, "min" to min))
        is Text -> mapOf("text" to text)
        is AbsentText -> mapOf("absent_text" to text)
        is Sid -> mapOf("sid" to sid)
        is Ref -> mapOf("ref" to ref)
        is Pkg -> mapOf("pkg" to pkg)
    }
}

object GuardEval {

    fun eval(guard: GuardSpec, state: ScreenState): Boolean = when (guard) {
        is GuardSpec.Fp -> state.fp == guard.hex
        is GuardSpec.FpFuzzy -> ScreenFp.jaccard(state.sids, guard.sids.toSet()) >= guard.min
        is GuardSpec.Text -> state.texts.any { it.contains(guard.text, ignoreCase = true) }
        is GuardSpec.AbsentText -> state.texts.none { it.contains(guard.text, ignoreCase = true) }
        is GuardSpec.Sid -> guard.sid in state.sids
        is GuardSpec.Ref -> guard.ref in state.refs
        is GuardSpec.Pkg -> state.pkg == guard.pkg
    }

    /** Parse a guard from a JSON Map; exactly one key. Null when the shape is invalid. */
    fun parse(raw: Map<String, Any?>): GuardSpec? {
        if (raw.size != 1) return null
        val (k, v) = raw.entries.first()
        return when (k) {
            "fp" -> (v as? String)?.takeIf { it.isNotEmpty() }?.let { GuardSpec.Fp(it) }
            "fp_fuzzy" -> {
                val m = v as? Map<*, *> ?: return null
                @Suppress("UNCHECKED_CAST")
                val mm = m as Map<String, Any?>
                val sidsRaw = mm["sids"] as? List<*> ?: return null
                val sids = sidsRaw.map { it as? String ?: return null }
                val min = (mm["min"] as? Number)?.toDouble() ?: 0.9
                if (min !in 0.0..1.0) return null
                GuardSpec.FpFuzzy(sids, min)
            }
            "text" -> (v as? String)?.takeIf { it.isNotEmpty() }?.let { GuardSpec.Text(it) }
            "absent_text" -> (v as? String)?.takeIf { it.isNotEmpty() }?.let { GuardSpec.AbsentText(it) }
            "sid" -> (v as? String)?.takeIf { it.isNotEmpty() }?.let { GuardSpec.Sid(it) }
            "ref" -> (v as? String)?.takeIf { it.isNotEmpty() }?.let { GuardSpec.Ref(it) }
            "pkg" -> (v as? String)?.takeIf { it.isNotEmpty() }?.let { GuardSpec.Pkg(it) }
            else -> null
        }
    }
}

// ---------- §6.2 Loop detector ----------

class LoopDetector {

    data class Entry(val fpShort: String, val action: String, val ok: Boolean)

    private val counts = HashMap<String, Int>()
    private val history = ArrayList<Entry>()

    /**
     * Record an (fp, action-sig) pair. Returns true when the same pair
     * has already appeared >= 2 times (loop/stuck) — the caller stops
     * BEFORE running that action again.
     */
    fun record(fp: String, actionSig: String, ok: Boolean = true): Boolean {
        val key = "$fp|$actionSig"
        val n = (counts[key] ?: 0) + 1
        counts[key] = n
        history.add(Entry(fp.take(8), actionSig, ok))
        while (history.size > 10) history.removeAt(0)
        return n >= 2
    }

    fun history(): List<Entry> = ArrayList(history)

    fun historyMaps(): List<Map<String, Any?>> =
        history.map { mapOf("fp" to it.fpShort, "action" to it.action, "ok" to it.ok) }
}

// ---------- §6.3 Text input verifier ----------

object TextVerify {

    fun normalize(s: String): String = s.trim().replace(Regex("\\s+"), " ")

    /**
     * Passes when the normalized read-back content contains the requested
     * text (or equals it when the field was empty before — covered by contains).
     */
    fun verify(expected: String, actual: String, wasEmpty: Boolean): Boolean {
        val e = normalize(expected)
        val a = normalize(actual)
        if (e.isEmpty()) return a.isEmpty()
        if (wasEmpty && a == e) return true
        return a.contains(e)
    }
}

// ---------- §5 Action table ----------

object ActionsTable {

    val VERBS = listOf("tap", "long", "set_text", "scroll", "focus", "check", "set_range")

    /** Valid verbs for one node; pw elements never get set_text. */
    fun verbsFor(n: NodeData): List<String> {
        val out = ArrayList<String>()
        if (n.clickable) out.add("tap")
        if (n.longClickable) out.add("long")
        if (n.editable && !n.password) out.add("set_text")
        if (n.scrollable) out.add("scroll")
        if (n.focusable) out.add("focus")
        if (n.checkable) out.add("check")
        if (n.range != null && !n.password) out.add("set_range")
        return out
    }

    fun labelOf(e: RefEntry): String = e.t.ifEmpty { e.d }.ifEmpty { e.id }

    /** One entry per (element, verb), in the same order as refs. */
    fun build(entries: List<RefEntry>): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>()
        for (e in entries) {
            for (verb in e.verbs) {
                out.add(
                    mapOf(
                        "id" to e.ref, "sid" to e.sid, "verb" to verb,
                        "label" to labelOf(e)
                    )
                )
            }
        }
        return out
    }
}

// ---------- §2.3 v2/v3 snap shapes (pure, Map) ----------

object SnapShape {

    /** v0.3.1: additive rng field, only when the node has RangeInfo. */
    private fun rngMap(e: RefEntry): Map<String, Any?>? =
        e.rng?.let { mapOf("min" to it.min, "max" to it.max, "cur" to it.cur) }

    fun refMapV2(e: RefEntry): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>(
            mapOf(
                "r" to e.ref, "k" to e.k, "t" to e.t, "d" to e.d, "id" to e.id,
                "b" to listOf(e.l, e.top, e.r, e.b), "f" to e.f
            )
        )
        rngMap(e)?.let { m["rng"] = it }
        return m
    }

    fun refMapV3(e: RefEntry): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>(
            mapOf(
                "r" to e.ref, "sid" to e.sid, "k" to e.k, "t" to e.t, "d" to e.d, "id" to e.id,
                "b" to listOf(e.l, e.top, e.r, e.b), "f" to e.f
            )
        )
        rngMap(e)?.let { m["rng"] = it }
        return m
    }

    /** v2 delta: del holds ref strings (exactly v2, rb2 compatible). */
    fun deltaMapV2(delta: RefDelta): Map<String, Any?> = mapOf(
        "add" to delta.add.map { refMapV2(it) },
        "del" to delta.del,
        "mod" to delta.mod.map { refMapV2(it) }
    )

    /** v3 delta: del holds {r, sid} objects. */
    fun deltaMapV3(delta: RefDelta): Map<String, Any?> = mapOf(
        "add" to delta.add.map { refMapV3(it) },
        "del" to delta.delEntries.map { mapOf("r" to it.ref, "sid" to it.sid) },
        "mod" to delta.mod.map { refMapV3(it) }
    )
}

// ---------- §8 Skills: fp gate + locator resolution ----------

data class SkillLocator(
    val sid: String = "",
    val resId: String = "",
    val text: String = "",
    val desc: String = "",
    val b: List<Int> = emptyList()
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "sid" to sid, "res_id" to resId, "text" to text, "desc" to desc, "b" to b
    )

    companion object {
        fun fromMap(m: Map<String, Any?>): SkillLocator = SkillLocator(
            sid = m["sid"] as? String ?: "",
            resId = (m["res_id"] as? String) ?: (m["id"] as? String) ?: "",
            text = m["text"] as? String ?: "",
            desc = m["desc"] as? String ?: "",
            b = (m["b"] as? List<*>)?.mapNotNull { (it as? Number)?.toInt() } ?: emptyList()
        )

        fun ofEntry(e: RefEntry): SkillLocator =
            SkillLocator(e.sid, e.id, e.t, e.d, listOf(e.l, e.top, e.r, e.b))
    }
}

object SkillLogic {

    enum class Gate { EXACT, FUZZY, MISMATCH }

    /** Replay fingerprint gate: exact runs; fuzzy>=0.9 runs; otherwise mismatch. */
    fun gate(skillPkg: String, preFp: String, preSids: List<String>, state: ScreenState): Gate {
        if (state.pkg != skillPkg) return Gate.MISMATCH
        if (state.fp == preFp) return Gate.EXACT
        return if (ScreenFp.jaccard(state.sids, preSids.toSet()) >= 0.90) Gate.FUZZY else Gate.MISMATCH
    }

    data class Resolution(val entry: RefEntry?, val via: String, val boundsHint: List<Int>? = null)

    /**
     * Weighted locator resolution: exact sid -> res_id+text -> text -> desc
     * -> bounds_hint (tap the stored bounds center, only when fuzzy >= 0.9).
     */
    fun resolve(loc: SkillLocator, entries: List<RefEntry>, fuzzyOk: Boolean): Resolution {
        if (loc.sid.isNotEmpty()) {
            entries.firstOrNull { it.sid == loc.sid }?.let { return Resolution(it, "sid") }
        }
        if (loc.resId.isNotEmpty() && loc.text.isNotEmpty()) {
            entries.firstOrNull {
                it.id == loc.resId && it.t.contains(loc.text, ignoreCase = true)
            }?.let { return Resolution(it, "res_id+text") }
        }
        if (loc.text.isNotEmpty()) {
            entries.firstOrNull { it.t.contains(loc.text, ignoreCase = true) }
                ?.let { return Resolution(it, "text") }
        }
        if (loc.desc.isNotEmpty()) {
            entries.firstOrNull { it.d.contains(loc.desc, ignoreCase = true) }
                ?.let { return Resolution(it, "desc") }
        }
        if (fuzzyOk && loc.b.size == 4) {
            return Resolution(null, "bounds_hint", loc.b)
        }
        return Resolution(null, "none")
    }

    /** Replace {{param}} placeholders from replay args. */
    fun substitute(text: String, args: Map<String, String>): String {
        var out = text
        for ((k, v) in args) out = out.replace("{{$k}}", v)
        return out
    }

    /** Param names still unfilled after substitution. */
    fun missingParams(text: String): List<String> =
        Regex("\\{\\{([A-Za-z0-9_]+)\\}\\}").findAll(text).map { it.groupValues[1] }.toList()

    /**
     * Placeholder substitution in the skill locator map (text/desc) before
     * weighted resolution: CLI compilation replaces a loc.text equal to the
     * param's original value with {{param}}, so replay must substitute it
     * back in the locator, not only in the step text.
     */
    fun substituteLocator(loc: Map<String, Any?>, args: Map<String, String>): Map<String, Any?> {
        if (args.isEmpty()) return loc
        val out = HashMap<String, Any?>(loc)
        for (k in listOf("text", "desc")) {
            (out[k] as? String)?.let { out[k] = substitute(it, args) }
        }
        return out
    }

    /** Placeholder substitution in the guard map (text/absent_text). */
    fun substituteGuard(guard: Map<String, Any?>, args: Map<String, String>): Map<String, Any?> {
        if (args.isEmpty()) return guard
        val out = HashMap<String, Any?>(guard)
        for (k in listOf("text", "absent_text")) {
            (out[k] as? String)?.let { out[k] = substitute(it, args) }
        }
        return out
    }
}

// ---------- §4.1 Shortcut registry ----------

object ShortcutRegistry {

    val NAMES = listOf(
        "dial", "sms", "mailto", "geo", "web", "search", "share_text",
        "app", "app_component", "settings_wifi", "settings_bluetooth",
        "settings_display", "settings_sound", "settings_apps",
        "settings_app_detail", "settings_accessibility", "alarm", "timer",
        "calendar_event", "contact"
    )

    fun isKnown(name: String): Boolean = name in NAMES

    /** Target package known from the arguments (for the block check), or null. */
    fun targetPkg(name: String, args: Map<String, Any?>): String? = when (name) {
        "app", "app_component", "settings_app_detail" -> args["pkg"] as? String
        else -> null
    }

    /** skip_ui changes state -> sensitive confirmation on the phone. */
    fun needsConfirm(name: String, args: Map<String, Any?>): Boolean =
        (name == "alarm" || name == "timer") && (args["skip_ui"] as? Boolean == true)

    /** Argument validation; returns an error message or null when valid. */
    fun validate(name: String, args: Map<String, Any?>): String? {
        fun str(k: String): String? = (args[k] as? String)?.ifEmpty { null }
        fun num(k: String): Long? = when (val v = args[k]) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull()
            else -> null
        }
        return when (name) {
            "dial" -> if (str("number") == null) "dial needs number" else null
            "geo" -> if (str("q") == null) "geo needs q" else null
            "search" -> if (str("q") == null) "search needs q" else null
            "web" -> {
                val u = str("url") ?: return "web needs url"
                if (!u.startsWith("https://")) "web only accepts https urls" else null
            }
            "share_text" -> if (str("text") == null) "share_text needs text" else null
            "app" -> if (str("pkg") == null) "app needs pkg" else null
            "app_component" ->
                if (str("pkg") == null || str("cls") == null) "app_component needs pkg and cls" else null
            "settings_app_detail" -> if (str("pkg") == null) "settings_app_detail needs pkg" else null
            "alarm" -> {
                val h = num("hour") ?: return "alarm needs hour"
                val m = num("minute") ?: return "alarm needs minute"
                if (h !in 0..23) "hour outside 0..23" else if (m !in 0..59) "minute outside 0..59" else null
            }
            "timer" -> {
                val s = num("seconds") ?: return "timer needs seconds"
                if (s <= 0) "seconds must be > 0" else null
            }
            else -> null // sms/mailto/calendar_event/contact/settings_*: optional arguments
        }
    }
}

// ---------- §4.2 Binder recipes ----------

object BinderRecipes {

    val RECIPES = listOf(
        "settings_put", "settings_get", "perm_grant", "perm_revoke",
        "app_start", "app_stop", "wifi", "bluetooth",
        "clipboard_set", "clipboard_get"
    )

    sealed class Result {
        data class Shell(val cmd: String) : Result()
        data class ClipboardSet(val text: String) : Result()
        object ClipboardGet : Result()
        data class Denied(val reason: String) : Result()
    }

    private val TOKEN = Regex("^[A-Za-z0-9_.]+$")
    private val SAFE_VALUE = Regex("^[A-Za-z0-9_.:/@%+=,-]+$")

    private val CREDENTIAL_KEY_PARTS = listOf(
        "token", "password", "passwd", "secret", "credential", "keystore",
        "pairing", "private_key", "api_key", "auth"
    )

    fun isKnown(recipe: String): Boolean = recipe in RECIPES

    /** Safe quoting of one shell token: safe tokens as-is, otherwise single-quoted. */
    fun quoteValue(value: String): String {
        if (value.isEmpty()) return "''"
        if (SAFE_VALUE.matches(value)) return value
        return "'" + value.replace("'", "'\\''") + "'"
    }

    private fun validToken(v: String?): Boolean = v != null && TOKEN.matches(v)

    /** Translate a recipe into a shell command / clipboard action, with strict validation. */
    fun translate(recipe: String, args: Map<String, Any?>): Result {
        fun str(k: String): String? = (args[k] as? String)?.ifEmpty { null }
        return when (recipe) {
            "settings_put", "settings_get" -> {
                val ns = str("ns")
                if (ns !in setOf("global", "secure", "system")) {
                    return Result.Denied("ns must be global|secure|system")
                }
                val key = str("key")
                if (!validToken(key)) return Result.Denied("invalid key (only [A-Za-z0-9_.])")
                if (recipe == "settings_put") {
                    if (key == "enabled_accessibility_services") {
                        return Result.Denied("key enabled_accessibility_services denied")
                    }
                    val lk = key!!.lowercase()
                    if (CREDENTIAL_KEY_PARTS.any { lk.contains(it) }) {
                        return Result.Denied("credential-like key denied")
                    }
                    val value = args["value"] as? String
                        ?: return Result.Denied("settings_put needs value")
                    if (value.any { it.code < 0x20 || it.code == 0x7F }) {
                        return Result.Denied("value contains control characters")
                    }
                    Result.Shell("settings put $ns $key ${quoteValue(value)}")
                } else {
                    Result.Shell("settings get $ns $key")
                }
            }
            "perm_grant", "perm_revoke" -> {
                val pkg = str("pkg")
                val perm = str("perm")
                if (!validToken(pkg)) return Result.Denied("invalid pkg (only [A-Za-z0-9_.])")
                if (!validToken(perm)) return Result.Denied("invalid perm (only [A-Za-z0-9_.])")
                Result.Shell("pm ${if (recipe == "perm_grant") "grant" else "revoke"} $pkg $perm")
            }
            "app_start" -> {
                val pkg = str("pkg")
                if (!validToken(pkg)) return Result.Denied("invalid pkg (only [A-Za-z0-9_.])")
                Result.Shell("monkey -p $pkg -c android.intent.category.LAUNCHER 1")
            }
            "app_stop" -> {
                val pkg = str("pkg")
                if (!validToken(pkg)) return Result.Denied("invalid pkg (only [A-Za-z0-9_.])")
                Result.Shell("am force-stop $pkg")
            }
            "wifi" -> {
                val on = args["on"] as? Boolean ?: return Result.Denied("wifi needs on:bool")
                Result.Shell("svc wifi ${if (on) "enable" else "disable"}")
            }
            "bluetooth" -> {
                val on = args["on"] as? Boolean ?: return Result.Denied("bluetooth needs on:bool")
                Result.Shell("svc bluetooth ${if (on) "enable" else "disable"}")
            }
            "clipboard_set" -> {
                val text = args["text"] as? String ?: return Result.Denied("clipboard_set needs text")
                Result.ClipboardSet(text)
            }
            "clipboard_get" -> Result.ClipboardGet
            else -> Result.Denied("unknown recipe: $recipe")
        }
    }
}

// ---------- §7 Template matching (two-stage NCC) ----------

object TemplateMatch {

    data class Result(val found: Boolean, val score: Double, val l: Int, val t: Int, val r: Int, val b: Int)

    const val THRESHOLD = 0.80
    const val COARSE_W = 180
    const val FINE_W = 360

    /** Downscale grayscale (box average) to the target width; proportional height. */
    fun downscale(gray: IntArray, w: Int, h: Int, targetW: Int): Triple<IntArray, Int, Int> {
        if (w <= targetW) return Triple(gray.copyOf(), w, h)
        val targetH = maxOf(1, (h.toLong() * targetW / w).toInt())
        val out = IntArray(targetW * targetH)
        for (y in 0 until targetH) {
            val y0 = y * h / targetH
            val y1 = maxOf(y0 + 1, (y + 1) * h / targetH)
            for (x in 0 until targetW) {
                val x0 = x * w / targetW
                val x1 = maxOf(x0 + 1, (x + 1) * w / targetW)
                var sum = 0L
                var cnt = 0
                for (yy in y0 until minOf(y1, h)) {
                    for (xx in x0 until minOf(x1, w)) {
                        sum += gray[yy * w + xx]
                        cnt++
                    }
                }
                out[y * targetW + x] = if (cnt > 0) (sum / cnt).toInt() else 0
            }
        }
        return Triple(out, targetW, targetH)
    }

    /** Normalized cross-correlation (NCC) of the template at (ox,oy) in the image. */
    fun nccAt(img: IntArray, iw: Int, ih: Int, tpl: IntArray, tw: Int, th: Int, ox: Int, oy: Int): Double {
        if (ox < 0 || oy < 0 || ox + tw > iw || oy + th > ih) return -1.0
        val n = tw * th
        var sumT = 0.0
        var sumI = 0.0
        for (y in 0 until th) {
            for (x in 0 until tw) {
                sumT += tpl[y * tw + x]
                sumI += img[(oy + y) * iw + (ox + x)]
            }
        }
        val meanT = sumT / n
        val meanI = sumI / n
        var num = 0.0
        var denT = 0.0
        var denI = 0.0
        for (y in 0 until th) {
            for (x in 0 until tw) {
                val dt = tpl[y * tw + x] - meanT
                val di = img[(oy + y) * iw + (ox + x)] - meanI
                num += dt * di
                denT += dt * dt
                denI += di * di
            }
        }
        val den = Math.sqrt(denT * denI)
        if (den == 0.0) return 0.0
        return num / den
    }

    private fun search(img: IntArray, iw: Int, ih: Int, tpl: IntArray, tw: Int, th: Int): Triple<Double, Int, Int> {
        var best = -2.0
        var bx = 0
        var by = 0
        if (tw > iw || th > ih) return Triple(-1.0, 0, 0)
        for (oy in 0..(ih - th)) {
            for (ox in 0..(iw - tw)) {
                val s = nccAt(img, iw, ih, tpl, tw, th, ox, oy)
                if (s > best) {
                    best = s
                    bx = ox
                    by = oy
                }
            }
        }
        return Triple(best, bx, by)
    }

    /**
     * Two stages: coarse at width 180, fine ±4px at width 360.
     * Result bounds in original image coordinates.
     */
    fun find(img: IntArray, iw: Int, ih: Int, tpl: IntArray, tw: Int, th: Int): Result {
        if (tw <= 0 || th <= 0 || iw <= 0 || ih <= 0 || tw > iw || th > ih) {
            return Result(false, 0.0, 0, 0, 0, 0)
        }
        // Coarse stage.
        val (cImg, cw, ch) = downscale(img, iw, ih, COARSE_W)
        val cScale = cw.toDouble() / iw
        val cTw = maxOf(1, Math.round(tw * cScale).toInt())
        val cTh = maxOf(1, Math.round(th * cScale).toInt())
        val (cTpl, ctw, cth) = downscale(tpl, tw, th, cTw)
        val (cScore, cx, cy) = search(cImg, cw, ch, cTpl, ctw, cth)
        if (cScore < 0) return Result(false, 0.0, 0, 0, 0, 0)

        // Fine stage at width 360, ±4px window around the coarse guess.
        val (fImg, fw, fh) = downscale(img, iw, ih, FINE_W)
        val fScale = fw.toDouble() / iw
        val fTw = maxOf(1, Math.round(tw * fScale).toInt())
        val (fTpl, ftw, fth) = downscale(tpl, tw, th, fTw)
        val guessX = Math.round(cx / cScale * fScale).toInt()
        val guessY = Math.round(cy / cScale * fScale).toInt()
        var best = -2.0
        var bx = guessX
        var by = guessY
        for (oy in (guessY - 4)..(guessY + 4)) {
            for (ox in (guessX - 4)..(guessX + 4)) {
                val s = nccAt(fImg, fw, fh, fTpl, ftw, fth, ox, oy)
                if (s > best) {
                    best = s
                    bx = ox
                    by = oy
                }
            }
        }
        val score = if (best == -2.0) cScore else best
        val l = Math.round(bx / fScale).toInt().coerceIn(0, iw - 1)
        val t = Math.round(by / fScale).toInt().coerceIn(0, ih - 1)
        val r = (l + tw).coerceAtMost(iw)
        val b = (t + th).coerceAtMost(ih)
        return Result(score >= THRESHOLD, score, l, t, r, b)
    }
}
