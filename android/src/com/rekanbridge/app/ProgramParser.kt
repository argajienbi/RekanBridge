package com.rekanbridge.app

/**
 * Guarded program parser (PROTOCOL-V3.md §3), pure JVM over JSON Maps:
 * test/ProgramParserTest.kt.
 *
 * Program steps = v2 batch steps + expect/expect_after (guards) +
 * on_fail (only "stop") + the new shortcut/binder/act/ocr_tap steps.
 * An invalid guard / on_fail other than stop is rejected before any step
 * runs (BatchParseException, same as batch).
 */

data class ProgramStep(
    val step: StepSpec,
    val expect: GuardSpec?,
    val expectAfter: GuardSpec?
)

data class ParsedProgram(
    val steps: List<ProgramStep>,
    val maxMs: Long,
    val shotOnFail: String,
    val record: Boolean
)

object ProgramParser {

    val NEW_OPS = setOf("shortcut", "binder", "act", "ocr_tap", "set_range")
    val ACT_VERBS = setOf("tap", "long", "set_text", "scroll", "focus", "check", "set_range")

    fun parse(
        rawSteps: List<Map<String, Any?>>,
        maxMsRaw: Long?,
        shotOnFailRaw: String?,
        recordRaw: Boolean?
    ): ParsedProgram {
        if (rawSteps.isEmpty()) throw BatchParseException(-1, "Program has no steps")
        if (rawSteps.size > BatchParser.MAX_STEPS) {
            throw BatchParseException(-1, "Program exceeds ${BatchParser.MAX_STEPS} steps (${rawSteps.size})")
        }
        val shotOnFail = when (shotOnFailRaw) {
            null, "", "crop" -> "crop"
            "none", "full" -> shotOnFailRaw
            else -> throw BatchParseException(-1, "Unknown shot_on_fail: $shotOnFailRaw")
        }
        val maxMs = when {
            maxMsRaw == null || maxMsRaw <= 0 -> BatchParser.DEFAULT_MAX_MS
            maxMsRaw > BatchParser.MAX_MAX_MS -> BatchParser.MAX_MAX_MS
            else -> maxMsRaw
        }
        // v2 step validation uses BatchParser per step so the required-field
        // rules stay identical; new steps are validated here.
        val steps = rawSteps.mapIndexed { i, raw -> parseStep(i, raw) }
        return ParsedProgram(steps, maxMs, shotOnFail, recordRaw ?: true)
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseStep(index: Int, raw: Map<String, Any?>): ProgramStep {
        val op = (raw["do"] as? String)?.trim()?.lowercase()
            ?: throw BatchParseException(index, "Step $index has no do field")

        val onFail = raw["on_fail"] as? String
        if (onFail != null && onFail != "stop") {
            throw BatchParseException(index, "on_fail only \"stop\" is valid in v3: $onFail")
        }

        val expect = parseGuard(index, "expect", raw["expect"])
        val expectAfter = parseGuard(index, "expect_after", raw["expect_after"])

        val step = when {
            op in NEW_OPS -> {
                val s = StepSpec(index, op, raw)
                when (op) {
                    "shortcut" -> {
                        val name = s.str("name")
                            ?: throw BatchParseException(index, "shortcut needs a name field")
                        if (!ShortcutRegistry.isKnown(name)) {
                            throw BatchParseException(index, "Unknown shortcut: $name")
                        }
                        ShortcutRegistry.validate(name, raw)?.let {
                            throw BatchParseException(index, "shortcut $name: $it")
                        }
                    }
                    "binder" -> {
                        val recipe = s.str("recipe")
                            ?: throw BatchParseException(index, "binder needs a recipe field")
                        if (!BinderRecipes.isKnown(recipe)) {
                            throw BatchParseException(index, "Unknown binder recipe: $recipe")
                        }
                    }
                    "act" -> {
                        // Verb in the "verb" field (v3 pattern); "act" is accepted as an alias.
                        val verb = s.str("verb") ?: s.str("act") ?: "tap"
                        if (verb !in ACT_VERBS) {
                            throw BatchParseException(index, "Unknown act verb: $verb")
                        }
                        val hasLocator = s.str("id") != null || s.str("sid") != null || s.str("ref") != null ||
                            (verb == "set_range" && (s.str("text") != null || s.str("desc") != null))
                        if (!hasLocator) {
                            throw BatchParseException(index, "act needs an id/sid/ref field")
                        }
                        if (verb == "set_text" && !s.has("text")) {
                            throw BatchParseException(index, "act set_text needs a text field")
                        }
                        if (verb == "set_range" && s.double("value") == null) {
                            throw BatchParseException(index, "act set_range needs a value field (number)")
                        }
                    }
                    "set_range" -> {
                        if (s.str("ref") == null && s.str("sid") == null && s.str("id") == null &&
                            s.str("text") == null && s.str("desc") == null
                        ) {
                            throw BatchParseException(index, "set_range needs a ref/sid/id/text/desc locator")
                        }
                        if (s.double("value") == null) {
                            throw BatchParseException(index, "set_range needs a value field (number)")
                        }
                    }
                    "ocr_tap" -> {
                        if (s.str("text") == null) {
                            throw BatchParseException(index, "ocr_tap needs a text field")
                        }
                    }
                }
                s
            }
            op in BatchParser.KNOWN_OPS -> {
                // Delegate v2 validation: parse a one-step batch.
                BatchParser.parse(listOf(raw), null, null).steps[0].let {
                    StepSpec(index, it.op, it.fields)
                }
            }
            else -> throw BatchParseException(index, "Unknown step: $op")
        }
        return ProgramStep(step, expect, expectAfter)
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseGuard(index: Int, field: String, raw: Any?): GuardSpec? {
        if (raw == null) return null
        val m = raw as? Map<String, Any?>
            ?: throw BatchParseException(index, "$field must be a guard object")
        return GuardEval.parse(m)
            ?: throw BatchParseException(index, "$field is invalid (exactly one key: fp/fp_fuzzy/text/absent_text/sid/ref/pkg)")
    }
}

/** Guarded program runner failure (pure): code + failed step + guard/history. */
class GuardedFailure(
    val code: String,
    message: String,
    val failedAt: Int,
    val guard: GuardSpec? = null,
    val fp: String = "",
    val history: List<Map<String, Any?>> = emptyList(),
    val stepsExecuted: Int = 0
) : Exception(message)

/**
 * Guarded program runner core (pure JVM): per-step order =
 * loop detector -> wait-ready (callback) -> expect guard (failure =
 * stop BEFORE the action) -> action (callback) -> settle (callback) ->
 * expect_after guard -> record trajectory. The Android side supplies real
 * callbacks; host tests supply fake ones to prove the action is not
 * executed when a guard fails.
 */
object GuardedRunner {

    data class TrajectoryStep(
        val i: Int,
        val op: String,
        val locator: SkillLocator?,
        val fpBefore: String,
        val fpAfter: String,
        val ms: Long,
        val sidsBefore: List<String> = emptyList(),
        val text: String? = null,
        // v0.3.1: set_range value so skill compilation can replay it.
        val value: Double? = null
    ) {
        fun toMap(): Map<String, Any?> = mapOf(
            "i" to i, "do" to op,
            "loc" to locator?.toMap(),
            "fp_before" to fpBefore, "fp_after" to fpAfter, "ms" to ms,
            "sids_before" to sidsBefore, "text" to text, "value" to value
        )
    }

    data class Outcome(
        val trajectory: List<TrajectoryStep>,
        val fpStart: String,
        val fpEnd: String,
        val stepMs: List<Long>,
        val sidsStart: List<String> = emptyList(),
        val pkgStart: String = ""
    )

    interface Hooks {
        fun screen(): ScreenState
        /** Wait for the step target to be ready (polling + reflex). Throws GuardedFailure/CmdException. */
        fun waitReady(step: StepSpec)
        /** Resolved locator for the step (after waitReady), or null. */
        fun locatorOf(step: StepSpec): SkillLocator?
        /** Run the step action. Only called after the expect guard passes. */
        fun act(step: StepSpec)
        /** Wait for the screen to settle after the action. */
        fun settle()
        fun nowMs(): Long
    }

    fun actionSig(step: StepSpec): String {
        val target = step.str("ref") ?: step.str("sid") ?: step.str("id")
            ?: step.str("text") ?: step.str("name") ?: step.str("recipe")
            ?: step.str("pkg") ?: ""
        // set_range to a different value is not a loop even with the same
        // screen fp (the fp does not carry the slider value).
        val value = step.double("value")
        return if (value != null) "${step.op}:$target:$value" else "${step.op}:$target"
    }

    fun run(steps: List<ProgramStep>, hooks: Hooks): Outcome {
        val detector = LoopDetector()
        val trajectory = ArrayList<TrajectoryStep>()
        val stepMs = ArrayList<Long>()
        var executed = 0
        val startState = hooks.screen()
        val fpStart = startState.fp
        for (ps in steps) {
            val step = ps.step
            val t0 = hooks.nowMs()
            val before = hooks.screen()
            if (detector.record(before.fp, actionSig(step))) {
                throw GuardedFailure(
                    "stuck",
                    "Loop detected: the same (fp, action) pair appeared >= 2 times",
                    step.index, fp = before.fp, history = detector.historyMaps(),
                    stepsExecuted = executed
                )
            }
            hooks.waitReady(step)
            if (ps.expect != null) {
                val state = hooks.screen()
                if (!GuardEval.eval(ps.expect, state)) {
                    // Guard failed: this step's action is NEVER executed.
                    throw GuardedFailure(
                        "guard_failed",
                        "Expect guard failed at step ${step.index} (${step.op})",
                        step.index, guard = ps.expect, fp = state.fp,
                        stepsExecuted = executed
                    )
                }
            }
            val locator = hooks.locatorOf(step)
            hooks.act(step)
            executed++
            hooks.settle()
            val after = hooks.screen()
            val ms = hooks.nowMs() - t0
            stepMs.add(ms)
            trajectory.add(
                TrajectoryStep(
                    step.index, step.op, locator, before.fp, after.fp, ms,
                    sidsBefore = before.sids.toList(),
                    text = step.str("text"),
                    value = step.double("value")
                )
            )
            if (ps.expectAfter != null && !GuardEval.eval(ps.expectAfter, after)) {
                throw GuardedFailure(
                    "guard_failed",
                    "Expect_after guard failed at step ${step.index} (${step.op})",
                    step.index, guard = ps.expectAfter, fp = after.fp,
                    stepsExecuted = executed
                )
            }
        }
        return Outcome(trajectory, fpStart, hooks.screen().fp, stepMs, startState.sids.toList(), startState.pkg)
    }
}
