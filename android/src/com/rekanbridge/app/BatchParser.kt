package com.rekanbridge.app

/**
 * Batch parser + validator (PROTOCOL-V2 §3), pure JVM: works on Maps
 * converted from JSON (the Android side converts JSONObject -> Map),
 * so it can be host-tested: test/BatchParserTest.kt.
 *
 * Unknown steps / missing required fields are rejected safely with
 * [BatchParseException] (the batch runs no step at all).
 * Limits enforced here: max 40 steps, max_ms max 300000,
 * sleep_ms max 5000, step timeout clamped.
 */
class BatchParseException(val stepIndex: Int, message: String) : Exception(message)

data class StepSpec(val index: Int, val op: String, val fields: Map<String, Any?>) {

    fun str(key: String): String? = (fields[key] as? String)?.ifEmpty { null }

    fun strOrEmpty(key: String): String = fields[key] as? String ?: ""

    fun has(key: String): Boolean = fields.containsKey(key) && fields[key] != null

    fun int(key: String): Int? = when (val v = fields[key]) {
        is Number -> v.toInt()
        is String -> v.toIntOrNull()
        else -> null
    }

    fun long(key: String): Long? = when (val v = fields[key]) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull()
        else -> null
    }

    fun bool(key: String): Boolean = fields[key] as? Boolean ?: false

    /** Decimal number (v0.3.1: set_range value); accepts a Number or numeric string. */
    fun double(key: String): Double? = when (val v = fields[key]) {
        is Number -> v.toDouble()
        is String -> v.toDoubleOrNull()
        else -> null
    }
}

data class ParsedBatch(
    val steps: List<StepSpec>,
    val maxMs: Long,
    val shotOnFail: String
)

object BatchParser {

    const val MAX_STEPS = 40
    const val MAX_MAX_MS = 300_000L
    const val DEFAULT_MAX_MS = 120_000L
    const val MAX_SLEEP_MS = 5_000L
    const val DEFAULT_STEP_TIMEOUT_MS = 5_000L
    const val MIN_STEP_TIMEOUT_MS = 100L
    const val MAX_STEP_TIMEOUT_MS = 60_000L
    const val MAX_SWIPES_CAP = 20

    val KNOWN_OPS = setOf(
        "open", "tap_ref", "tap_text", "tap_xy", "long_xy", "swipe",
        "scroll_until", "wait_text", "wait_ref", "input", "key",
        "assert_text", "assert_ref", "shot", "sleep_ms", "set_range"
    )

    val KEY_ACTIONS = setOf("back", "home", "recents", "notifications", "quick_settings")

    fun parse(rawSteps: List<Map<String, Any?>>, maxMsRaw: Long?, shotOnFailRaw: String?): ParsedBatch {
        if (rawSteps.isEmpty()) {
            throw BatchParseException(-1, "Batch has no steps")
        }
        if (rawSteps.size > MAX_STEPS) {
            throw BatchParseException(-1, "Batch exceeds $MAX_STEPS steps (${rawSteps.size})")
        }
        val shotOnFail = when (shotOnFailRaw) {
            null, "", "crop" -> "crop"
            "none", "full" -> shotOnFailRaw
            else -> throw BatchParseException(-1, "Unknown shot_on_fail: $shotOnFailRaw")
        }
        val maxMs = when {
            maxMsRaw == null || maxMsRaw <= 0 -> DEFAULT_MAX_MS
            maxMsRaw > MAX_MAX_MS -> MAX_MAX_MS
            else -> maxMsRaw
        }
        val steps = rawSteps.mapIndexed { i, raw -> parseStep(i, raw) }
        return ParsedBatch(steps, maxMs, shotOnFail)
    }

    private fun parseStep(index: Int, raw: Map<String, Any?>): StepSpec {
        val op = (raw["do"] as? String)?.trim()?.lowercase()
            ?: throw BatchParseException(index, "Step $index has no do field")
        if (op !in KNOWN_OPS) {
            throw BatchParseException(index, "Unknown step: $op")
        }
        val step = StepSpec(index, op, raw)
        when (op) {
            "open" -> requireField(step, "pkg") { step.str("pkg") != null }
            "tap_ref", "wait_ref", "assert_ref" -> requireField(step, "ref") { step.str("ref") != null }
            "tap_text" -> {
                if (step.str("text") == null && step.str("desc") == null && step.str("id") == null) {
                    throw BatchParseException(index, "tap_text needs text/desc/id")
                }
            }
            "tap_xy", "long_xy" -> {
                requireField(step, "x") { step.int("x") != null }
                requireField(step, "y") { step.int("y") != null }
            }
            "swipe" -> {
                for (k in listOf("x1", "y1", "x2", "y2")) {
                    requireField(step, k) { step.int(k) != null }
                }
            }
            "scroll_until" -> {
                if (step.str("text") == null && step.str("ref") == null) {
                    throw BatchParseException(index, "scroll_until needs text or ref")
                }
                val dir = step.str("dir")
                if (dir != null && dir != "up" && dir != "down") {
                    throw BatchParseException(index, "Unknown scroll_until dir: $dir")
                }
            }
            "wait_text", "assert_text" -> requireField(step, "text") { step.str("text") != null }
            "input" -> {
                if (!step.has("text")) {
                    throw BatchParseException(index, "input needs a text field")
                }
            }
            "key" -> {
                val k = step.str("key") ?: step.str("action")
                if (k == null || k !in KEY_ACTIONS) {
                    throw BatchParseException(index, "Unknown key: $k")
                }
            }
            "shot" -> {
                val mode = step.str("mode") ?: "small"
                if (mode !in setOf("crop", "small", "full")) {
                    throw BatchParseException(index, "Unknown shot mode: $mode")
                }
            }
            "sleep_ms" -> requireField(step, "ms") { step.long("ms") != null }
            "set_range" -> {
                if (step.str("ref") == null && step.str("sid") == null && step.str("id") == null &&
                    step.str("text") == null && step.str("desc") == null
                ) {
                    throw BatchParseException(index, "set_range needs a ref/sid/id/text/desc locator")
                }
                if (step.double("value") == null) {
                    throw BatchParseException(index, "set_range needs a value field (number)")
                }
            }
        }
        return step
    }

    private fun requireField(step: StepSpec, name: String, ok: () -> Boolean) {
        if (!ok()) {
            throw BatchParseException(step.index, "Step ${step.op} needs field $name")
        }
    }

    /** Step timeout (ms), default 5000, clamped 100..60000. */
    fun stepTimeoutMs(step: StepSpec): Long {
        val raw = step.long("timeout_ms") ?: return DEFAULT_STEP_TIMEOUT_MS
        return raw.coerceIn(MIN_STEP_TIMEOUT_MS, MAX_STEP_TIMEOUT_MS)
    }

    /** Step sleep duration (ms), clamped 0..5000. */
    fun sleepMs(step: StepSpec): Long = (step.long("ms") ?: 0).coerceIn(0, MAX_SLEEP_MS)

    /** Max scroll_until swipes, default 8, clamped 1..20. */
    fun maxSwipes(step: StepSpec): Int = (step.int("max_swipes") ?: 8).coerceIn(1, MAX_SWIPES_CAP)

    /** Swipe duration (ms), default 300, clamped 50..5000. */
    fun swipeDurMs(step: StepSpec): Long = (step.long("dur_ms") ?: 300).coerceIn(50, 5000)
}
