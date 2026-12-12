package com.rekanbridge.app

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.os.PowerManager
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/** Command error carrying partial data (fresh delta, partial batch result). */
open class CmdDataException(
    code: String,
    message: String,
    val data: JSONObject
) : CmdException(code, message)

/** Batch/program failure: error code + partial result data + executed step count. */
class BatchFailure(
    code: String,
    message: String,
    data: JSONObject,
    val stepsExecuted: Int
) : CmdDataException(code, message, data)

/** Batch/program step event sender (live via WS); implemented in BridgeService. */
fun interface BatchEventSink {
    fun stepEvent(cmdId: String, event: JSONObject)
}

/**
 * Batch/program cancellation flag. batch_cancel (priority, outside the
 * execution queue) sets the flag; the interpreter checks it at step
 * boundaries and during wait-ready polling. Applies to v2 batches, v3
 * programs, and skill replays (target_id = the cmd_id of all three).
 */
object BatchControl {
    @Volatile var activeBatchId: String? = null
        private set
    private val cancelRequested = HashSet<String>()

    @Synchronized
    fun begin(cmdId: String) {
        activeBatchId = cmdId
    }

    @Synchronized
    fun end(cmdId: String) {
        if (activeBatchId == cmdId) activeBatchId = null
        cancelRequested.remove(cmdId)
    }

    /** Returns true when that batch/program is currently running. */
    @Synchronized
    fun requestCancel(targetId: String): Boolean {
        cancelRequested.add(targetId)
        return activeBatchId == targetId
    }

    @Synchronized
    fun isCancelRequested(cmdId: String): Boolean = cancelRequested.contains(cmdId)
}

/**
 * PROTOCOL-V2 §3 batch interpreter. Runs on the BridgeService command
 * execution thread. v2 semantics are preserved; the v3 reflex layer (§6:
 * loop detector, text verifier, event-based settle, dialog classification)
 * applies in the same engine via [StepRunner].
 */
object BatchEngine {

    fun execute(ctx: Context, cmdId: String, args: JSONObject, events: BatchEventSink): JSONObject {
        val rawSteps = ArrayList<Map<String, Any?>>()
        val arr = args.optJSONArray("steps") ?: JSONArray()
        for (i in 0 until arr.length()) {
            rawSteps.add(jsonToMap(arr.optJSONObject(i) ?: JSONObject()))
        }
        val parsed = try {
            BatchParser.parse(
                rawSteps,
                if (args.has("max_ms")) args.optLong("max_ms") else null,
                args.optString("shot_on_fail").ifEmpty { null }
            )
        } catch (e: BatchParseException) {
            val data = JSONObject()
                .put("steps", JSONArray())
                .put("failed_at", if (e.stepIndex >= 0) e.stepIndex else JSONObject.NULL)
                .put("delta", emptyDelta())
                .put("package", currentPackage())
                .put("seq", RefEngine.seq)
            throw BatchFailure("internal", "Invalid batch: ${e.message}", data, 0)
        }

        val a11y = BridgeAccessibilityService.instance
            ?: throw CmdException("a11y_off", "RekanBridge accessibility service is not active yet")

        val runner = StepRunner(ctx, a11y, cmdId, parsed.maxMs, parsed.shotOnFail, events)
        BatchControl.begin(cmdId)
        try {
            return runner.runBatch(parsed.steps)
        } finally {
            BatchControl.end(cmdId)
        }
    }

    fun jsonToMap(obj: JSONObject): Map<String, Any?> {
        val out = HashMap<String, Any?>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = when (val v = obj.opt(k)) {
                is JSONObject -> jsonToMap(v)
                is JSONArray -> (0 until v.length()).map { i ->
                    val e = v.opt(i)
                    if (e is JSONObject) jsonToMap(e) else e
                }
                JSONObject.NULL -> null
                else -> v
            }
        }
        return out
    }

    fun emptyDelta(): JSONObject = JSONObject()
        .put("add", JSONArray())
        .put("del", JSONArray())
        .put("mod", JSONArray())

    private fun currentPackage(): String = BridgeAccessibilityService.instance?.foregroundPackage() ?: ""
}

/** PROTOCOL-V3.md §3 guarded program interpreter (batch superset). */
object ProgramEngine {

    fun execute(ctx: Context, cmdId: String, args: JSONObject, events: BatchEventSink): JSONObject {
        val rawSteps = ArrayList<Map<String, Any?>>()
        val arr = args.optJSONArray("steps") ?: JSONArray()
        for (i in 0 until arr.length()) {
            rawSteps.add(BatchEngine.jsonToMap(arr.optJSONObject(i) ?: JSONObject()))
        }
        val parsed = try {
            ProgramParser.parse(
                rawSteps,
                if (args.has("max_ms")) args.optLong("max_ms") else null,
                args.optString("shot_on_fail").ifEmpty { null },
                if (args.has("record")) args.optBoolean("record", true) else null
            )
        } catch (e: BatchParseException) {
            val data = JSONObject()
                .put("steps", JSONArray())
                .put("failed_at", if (e.stepIndex >= 0) e.stepIndex else JSONObject.NULL)
                .put("delta", BatchEngine.emptyDelta())
                .put("package", BridgeAccessibilityService.instance?.foregroundPackage() ?: "")
                .put("seq", RefEngine.seq)
            throw BatchFailure("internal", "Invalid program: ${e.message}", data, 0)
        }

        val a11y = BridgeAccessibilityService.instance
            ?: throw CmdException("a11y_off", "RekanBridge accessibility service is not active yet")

        val runner = StepRunner(ctx, a11y, cmdId, parsed.maxMs, parsed.shotOnFail, events)
        BatchControl.begin(cmdId)
        try {
            return runner.runProgram(parsed)
        } finally {
            BatchControl.end(cmdId)
        }
    }
}

/** PROTOCOL-V3.md §8.2 skill replay: fp gate, then locator steps. */
object SkillEngine {

    fun replay(ctx: Context, cmdId: String, args: JSONObject, events: BatchEventSink): JSONObject {
        val id = args.optString("id").ifEmpty { args.optString("name") }
        if (id.isEmpty()) throw CmdException("internal", "skill_replay needs id")
        val skill = SkillStore.find(ctx, id)
            ?: throw CmdException("skill_not_found", "Skill not found: $id")
        val skillId = skill.optString("id")
        val skillPkg = skill.optString("pkg")
        if (Guard.isBlocked(skillPkg)) {
            throw CmdException("blocked_app", "Skill for blocked app $skillPkg rejected")
        }

        val a11y = BridgeAccessibilityService.instance
            ?: throw CmdException("a11y_off", "RekanBridge accessibility service is not active yet")
        val fg = a11y.foregroundPackage()
        if (Guard.isBlocked(fg)) {
            throw CmdException("blocked_app", "App $fg is on the blocklist")
        }

        val replayArgs = HashMap<String, String>()
        args.optJSONObject("args")?.let { a ->
            val keys = a.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                replayArgs[k] = a.optString(k)
            }
        }

        val state = PerceptionCache.currentState(a11y)
        val preSids = ArrayList<String>()
        skill.optJSONArray("pre_sids")?.let { arr ->
            for (i in 0 until arr.length()) preSids.add(arr.optString(i))
        }
        val gate = SkillLogic.gate(skillPkg, skill.optString("pre_fp"), preSids, state)
        if (gate == SkillLogic.Gate.MISMATCH) {
            val data = JSONObject()
                .put("skill_id", skillId)
                .put("fp", state.fp)
                .put("package", fg)
                .put("delta", try {
                    a11y.snapJsonV3(full = false).optJSONObject("delta") ?: BatchEngine.emptyDelta()
                } catch (e: Exception) {
                    BatchEngine.emptyDelta()
                })
            throw CmdDataException(
                "skill_fp_mismatch",
                "Screen fingerprint does not match skill ${skill.optString("name")} (fp=${state.fp})",
                data
            )
        }

        val runner = StepRunner(ctx, a11y, cmdId, BatchParser.DEFAULT_MAX_MS, "crop", events)
        BatchControl.begin(cmdId)
        try {
            val data = runner.runSkillReplay(skill, replayArgs, fuzzy = gate == SkillLogic.Gate.FUZZY)
            val postFp = try { PerceptionCache.currentState(a11y).fp } catch (e: Exception) { null }
            SkillStore.recordReplay(ctx, skillId, ok = true, postFp = postFp)
            data.put("skill_id", skillId)
            data.put("gate", if (gate == SkillLogic.Gate.EXACT) "exact" else "fuzzy")
            return data
        } catch (e: BatchFailure) {
            SkillStore.recordReplay(ctx, skillId, ok = false, postFp = null)
            e.data.put("skill_id", skillId)
            throw e
        } catch (e: CmdException) {
            SkillStore.recordReplay(ctx, skillId, ok = false, postFp = null)
            throw e
        } finally {
            BatchControl.end(cmdId)
        }
    }
}

/**
 * Shared step engine for v2 batches, v3 programs, and skill replays.
 * Each step is split into prepare (wait-ready + target resolution, no
 * action) and act (the action), so program guards can be evaluated after
 * wait-ready and BEFORE the action (§3).
 */
class StepRunner(
    private val ctx: Context,
    private val a11y: BridgeAccessibilityService,
    private val cmdId: String,
    maxMs: Long,
    private val shotOnFail: String,
    private val events: BatchEventSink
) {
    private val startMs = System.currentTimeMillis()
    private val deadlineMs = startMs + maxMs
    private val stepResults = JSONArray()
    private val shots = JSONArray()
    private var stepsExecuted = 0
    private var lastTargetBounds: Rect? = null
    private var lastNote: String? = null
    // v0.3.1: last range data (success/failure) for the step result.
    private var lastRangeData: JSONObject? = null
    private val loopDetector = LoopDetector()

    private class Prepared(
        val node: AccessibilityNodeInfo? = null,
        val sid: String? = null,
        val locator: SkillLocator? = null,
        val boundsHint: Rect? = null
    )

    private val preparedByIndex = HashMap<Int, Prepared>()

    companion object {
        private const val POLL_MS = 75L
        private val ACTION_OPS = setOf(
            "tap_ref", "tap_text", "tap_xy", "long_xy", "swipe", "scroll_until",
            "input", "key", "open", "shortcut", "binder", "act", "ocr_tap", "set_range"
        )
    }

    // ---------- Batch v2 ----------

    fun runBatch(steps: List<StepSpec>): JSONObject {
        for (step in steps) {
            val stepStart = System.currentTimeMillis()
            lastTargetBounds = null
            lastNote = null
            var attempted = false
            try {
                checkAbort()
                checkLoop(step)
                attempted = true
                val prepared = prepare(step)
                act(step, prepared)
                settleAfter(step)
            } catch (e: CmdException) {
                if (attempted) {
                    val ms = System.currentTimeMillis() - stepStart
                    recordStep(step, ok = false, ms = ms, note = failNote(e))
                    stepsExecuted++
                }
                throw failure(e.code, e.message ?: e.code, step.index, v3Delta = false, extra = loopExtra(e))
            }
            val ms = System.currentTimeMillis() - stepStart
            recordStep(step, ok = true, ms = ms, note = lastNote)
            stepsExecuted++
        }
        val data = JSONObject()
            .put("steps", stepResults)
            .put("failed_at", JSONObject.NULL)
            .put("delta", finalDelta(v3 = false))
            .put("package", a11y.foregroundPackage())
            .put("seq", RefEngine.seq)
        if (shots.length() > 0) data.put("shots", shots)
        lastRangeData?.let { data.put("range", it) }
        return data
    }

    // ---------- Program v3 ----------

    fun runProgram(parsed: ParsedProgram): JSONObject {
        val hooks = object : GuardedRunner.Hooks {
            override fun screen(): ScreenState {
                checkAbort()
                return PerceptionCache.currentState(a11y)
            }

            override fun waitReady(step: StepSpec) {
                lastTargetBounds = null
                lastNote = null
                preparedByIndex[step.index] = prepare(step)
            }

            override fun locatorOf(step: StepSpec): SkillLocator? = preparedByIndex[step.index]?.locator

            override fun act(step: StepSpec) {
                val t0 = System.currentTimeMillis()
                try {
                    act(step, preparedByIndex[step.index] ?: Prepared())
                } catch (e: CmdException) {
                    recordStep(step, ok = false, ms = System.currentTimeMillis() - t0, note = failNote(e))
                    stepsExecuted++
                    throw e
                }
                recordStep(step, ok = true, ms = System.currentTimeMillis() - t0, note = lastNote)
                stepsExecuted++
            }

            override fun settle() {
                PerceptionCache.settleWait()
                checkAbort()
            }

            override fun nowMs(): Long = System.currentTimeMillis()
        }

        val outcome = try {
            GuardedRunner.run(parsed.steps, hooks)
        } catch (e: GuardedFailure) {
            val extra = JSONObject()
                .put("fp", e.fp)
            e.guard?.let { extra.put("guard", JsonMaps.of(it.toMap())) }
            if (e.history.isNotEmpty()) extra.put("history", JsonMaps.arrayOf(e.history))
            // The guard_failed step is not recorded yet (action never ran);
            // record it as a failed step without raising stepsExecuted.
            if (e.code == "guard_failed") {
                val failedStep = parsed.steps.firstOrNull { it.step.index == e.failedAt }?.step
                if (failedStep != null && !stepRecorded(e.failedAt)) {
                    recordStep(failedStep, ok = false, ms = 0, note = "guard_failed")
                }
            }
            throw failure(e.code, e.message ?: e.code, e.failedAt, v3Delta = true, extra = extra)
        } catch (e: CmdException) {
            val failedAt = currentStepIndex(parsed)
            throw failure(e.code, e.message ?: e.code, failedAt, v3Delta = true, extra = loopExtra(e))
        }

        val trajectory = buildTrajectory(outcome, parsed)
        SkillStore.saveTrajectory(ctx, trajectory)
        val data = JSONObject()
            .put("steps", stepResults)
            .put("failed_at", JSONObject.NULL)
            .put("delta", finalDelta(v3 = true))
            .put("package", a11y.foregroundPackage())
            .put("seq", RefEngine.seq)
            .put("fp", outcome.fpEnd)
            .put("fp_start", outcome.fpStart)
            .put("fp_end", outcome.fpEnd)
        if (parsed.record) data.put("trajectory", trajectory)
        if (shots.length() > 0) data.put("shots", shots)
        lastRangeData?.let { data.put("range", it) }
        return data
    }

    private fun stepRecorded(index: Int): Boolean {
        for (i in 0 until stepResults.length()) {
            if (stepResults.optJSONObject(i)?.optInt("i", -1) == index) return true
        }
        return false
    }

    private fun currentStepIndex(parsed: ParsedProgram): Int {
        // Failed step = first step not yet recorded as successful.
        for (ps in parsed.steps) {
            if (!stepRecorded(ps.step.index)) return ps.step.index
        }
        return parsed.steps.lastOrNull()?.step?.index ?: 0
    }

    private fun buildTrajectory(outcome: GuardedRunner.Outcome, parsed: ParsedProgram): JSONObject {
        val stepsArr = JSONArray()
        for (ts in outcome.trajectory) {
            stepsArr.put(JsonMaps.of(ts.toMap()))
        }
        val preSids = JSONArray()
        outcome.sidsStart.forEach { preSids.put(it) }
        return JSONObject()
            .put("pkg", outcome.pkgStart.ifEmpty { a11y.foregroundPackage() })
            .put("fp_start", outcome.fpStart)
            .put("fp_end", outcome.fpEnd)
            .put("pre_sids", preSids)
            .put("steps", stepsArr)
            .put("recorded_ms", System.currentTimeMillis())
    }

    // ---------- Skill replay ----------

    fun runSkillReplay(skill: JSONObject, replayArgs: Map<String, String>, fuzzy: Boolean): JSONObject {
        val skillSteps = skill.optJSONArray("steps") ?: JSONArray()
        val specs = ArrayList<Triple<StepSpec, GuardSpec?, SkillLocator?>>()
        for (i in 0 until skillSteps.length()) {
            val rawObj = skillSteps.optJSONObject(i) ?: JSONObject()
            val raw = BatchEngine.jsonToMap(rawObj)
            val op = (raw["do"] as? String)?.trim()?.lowercase()
                ?: throw BatchFailure("internal", "Skill step $i has no do", skillFailData(i), 0)
            val fields = HashMap<String, Any?>(raw)
            // {{param}} placeholder substitution in the step text.
            (fields["text"] as? String)?.let { fields["text"] = SkillLogic.substitute(it, replayArgs) }
            val expect = (raw["expect"] as? Map<*, *>)?.let {
                @Suppress("UNCHECKED_CAST")
                GuardEval.parse(SkillLogic.substituteGuard(it as Map<String, Any?>, replayArgs))
            }
            val loc = (raw["loc"] as? Map<*, *>)?.let {
                @Suppress("UNCHECKED_CAST")
                SkillLocator.fromMap(SkillLogic.substituteLocator(it as Map<String, Any?>, replayArgs))
            }
            specs.add(Triple(StepSpec(i, op, fields), expect, loc))
        }

        for ((step, expect, loc) in specs) {
            val stepStart = System.currentTimeMillis()
            lastTargetBounds = null
            lastNote = null
            try {
                checkAbort()
                checkLoop(step)
                val prepared = prepareSkillStep(step, loc, fuzzy)
                if (expect != null) {
                    val state = PerceptionCache.currentState(a11y)
                    if (!GuardEval.eval(expect, state)) {
                        recordStep(step, ok = false, ms = System.currentTimeMillis() - stepStart, note = "guard_failed")
                        val extra = JSONObject()
                            .put("guard", JsonMaps.of(expect.toMap()))
                            .put("fp", state.fp)
                        throw failure("guard_failed", "Skill guard failed at step ${step.index}", step.index, v3Delta = true, extra = extra)
                    }
                }
                actSkillStep(step, prepared, loc, replayArgs)
                settleAfter(step)
            } catch (e: BatchFailure) {
                throw e
            } catch (e: CmdException) {
                recordStep(step, ok = false, ms = System.currentTimeMillis() - stepStart, note = failNote(e))
                stepsExecuted++
                throw failure(e.code, e.message ?: e.code, step.index, v3Delta = true, extra = loopExtra(e))
            }
            recordStep(step, ok = true, ms = System.currentTimeMillis() - stepStart, note = lastNote)
            stepsExecuted++
        }

        val data = JSONObject()
            .put("steps", stepResults)
            .put("failed_at", JSONObject.NULL)
            .put("delta", finalDelta(v3 = true))
            .put("package", a11y.foregroundPackage())
            .put("seq", RefEngine.seq)
            .put("fp", try { PerceptionCache.currentState(a11y).fp } catch (e: Exception) { "" })
        if (shots.length() > 0) data.put("shots", shots)
        return data
    }

    private fun skillFailData(failedAt: Int): JSONObject = JSONObject()
        .put("steps", stepResults)
        .put("failed_at", failedAt)
        .put("delta", finalDelta(v3 = true))
        .put("package", a11y.foregroundPackage())
        .put("seq", RefEngine.seq)

    /** Skill step prepare: weighted locator resolution (or plain prepare without a locator). */
    private fun prepareSkillStep(step: StepSpec, loc: SkillLocator?, fuzzy: Boolean): Prepared {
        val locatorOps = setOf("tap", "tap_text", "tap_ref", "input", "act", "check", "long", "focus", "scroll", "set_range")
        if (loc == null || step.op !in locatorOps) {
            return prepare(normalizeSkillOp(step))
        }
        // Wait for the locator to resolve (polling like waitReady).
        val timeout = BatchParser.stepTimeoutMs(step)
        val stepDeadline = minOf(System.currentTimeMillis() + timeout, deadlineMs)
        reflexBeforeWait()
        var polls = 0
        while (true) {
            checkAbort()
            val (cached, _) = PerceptionCache.get(a11y)
            val resolution = SkillLogic.resolve(loc, cached.entries, fuzzyOk = fuzzy)
            val entry = resolution.entry
            if (entry != null) {
                val node = a11y.resolveSidNode(entry.sid)
                if (node != null) {
                    lastTargetBounds = boundsOf(node)
                    return Prepared(node, entry.sid, SkillLocator.ofEntry(entry))
                }
            } else if (resolution.boundsHint != null) {
                val b = resolution.boundsHint
                val rect = Rect(b[0], b[1], b[2], b[3])
                lastTargetBounds = rect
                return Prepared(null, null, loc, rect)
            }
            if (System.currentTimeMillis() >= stepDeadline) {
                throw CmdException("node_not_found", "Skill step ${step.index} locator did not resolve")
            }
            polls++
            if (polls % 7 == 0) handleReflex()
            Thread.sleep(POLL_MS)
        }
    }

    /** Skill vocabulary: tap/check/long/focus/scroll map to act. */
    private fun normalizeSkillOp(step: StepSpec): StepSpec = when (step.op) {
        "tap", "check", "long", "focus", "scroll" -> {
            val fields = HashMap<String, Any?>(step.fields)
            fields["do"] = "act"
            if (!fields.containsKey("verb")) fields["verb"] = step.op
            StepSpec(step.index, "act", fields)
        }
        else -> step
    }

    private fun actSkillStep(step: StepSpec, prepared: Prepared, loc: SkillLocator?, replayArgs: Map<String, String>) {
        val op = step.op
        if (loc != null && op in setOf("tap", "tap_text", "tap_ref", "input", "act", "check", "long", "focus", "scroll", "set_range")) {
            when (op) {
                "input" -> {
                    val node = prepared.node
                        ?: throw CmdException("node_not_found", "Input locator produced no node")
                    val editable = if (node.isEditable) node else a11y.findEditableDescendant(node)
                        ?: throw CmdException("node_not_found", "Input locator is not a text field")
                    lastTargetBounds = boundsOf(editable)
                    if (editable.isPassword) {
                        throw CmdException("password_field", "Password fields must not be filled automatically; hand over to the user")
                    }
                    val text = SkillLogic.substitute(step.strOrEmpty("text"), replayArgs)
                    Executor.setTextVerified(ctx, a11y, editable, prepared.sid, text)
                }
                "act" -> {
                    val verb = step.str("verb") ?: step.str("act") ?: "tap"
                    actOnPrepared(prepared, verb, SkillLogic.substitute(step.strOrEmpty("text"), replayArgs), step.double("value"))
                }
                "tap", "tap_text", "tap_ref" -> actOnPrepared(prepared, "tap", "")
                "check" -> actOnPrepared(prepared, "check", "")
                "long" -> actOnPrepared(prepared, "long", "")
                "focus" -> actOnPrepared(prepared, "focus", "")
                "scroll" -> actOnPrepared(prepared, "scroll", "")
                "set_range" -> actOnPrepared(prepared, "set_range", "", step.double("value"))
            }
            return
        }
        act(normalizeSkillOp(step), prepared)
    }

    private fun actOnPrepared(prepared: Prepared, verb: String, text: String, value: Double? = null) {
        val node = prepared.node
        if (node == null) {
            val hint = prepared.boundsHint
                ?: throw CmdException("node_not_found", "Target did not resolve")
            if (verb != "tap") throw CmdException("node_not_found", "bounds_hint is tap-only")
            val cx = hint.centerX()
            val cy = hint.centerY()
            a11y.sensitiveAtPoint(cx, cy)?.let { (kw, label) ->
                Executor.confirmSensitive(ctx, a11y, kw, label, "Tap \"$label\"")
            }
            Executor.tapXyWithRecovery(ctx, a11y, cx, cy)
            return
        }
        try {
            val data = Executor.executeVerb(ctx, a11y, node, verb, text, prepared.sid, value)
            if (data != null) {
                lastRangeData = data
                lastNote = "set_range:cur=${data.optDouble("cur")} target=${data.optDouble("target")}"
            }
        } catch (e: CmdDataException) {
            if (e.code == "range_not_reached" || e.code == "not_range") {
                lastRangeData = e.data
                lastNote = "set_range:cur=${e.data.optDouble("cur", Double.NaN)} target=${e.data.optDouble("target", Double.NaN)}"
            }
            throw e
        }
    }

    // ---------- Loop detector + settle ----------

    private fun checkLoop(step: StepSpec) {
        val fp = try {
            PerceptionCache.get(a11y).first.fp
        } catch (e: Exception) {
            return
        }
        if (loopDetector.record(fp, GuardedRunner.actionSig(step))) {
            throw CmdException("stuck", "Loop detected: the same (fp, action) pair appeared >= 2 times")
        }
    }

    private fun loopExtra(e: CmdException): JSONObject? {
        if (e.code != "stuck") return null
        return JSONObject().put("history", JsonMaps.arrayOf(loopDetector.historyMaps()))
    }

    private fun settleAfter(step: StepSpec) {
        if (step.op in ACTION_OPS) {
            PerceptionCache.settleWait()
            checkAbort()
        }
    }

    private fun failNote(e: CmdException): String {
        val note = lastNote
        return if (!note.isNullOrEmpty() && (note.startsWith("reflex:") || note.startsWith("set_range:"))) {
            "${e.code}/$note"
        } else e.code
    }

    // ---------- Results & failures ----------

    private fun recordStep(step: StepSpec, ok: Boolean, ms: Long, note: String?) {
        Session.touch()
        val entry = JSONObject()
            .put("i", step.index)
            .put("do", step.op)
            .put("ok", ok)
            .put("ms", ms)
        if (!note.isNullOrEmpty()) entry.put("note", note)
        stepResults.put(entry)
        try {
            val event = JSONObject()
                .put("id", cmdId)
                .put("event", "step")
                .put("i", step.index)
                .put("do", step.op)
                .put("ok", ok)
                .put("ms", ms)
            if (!note.isNullOrEmpty()) event.put("note", note)
            events.stepEvent(cmdId, event)
        } catch (e: Exception) {
            // Events are best-effort; a send failure does not fail the batch/program.
        }
    }

    private fun failure(
        code: String, msg: String, failedAt: Int, v3Delta: Boolean, extra: JSONObject?
    ): BatchFailure {
        val data = JSONObject()
            .put("steps", stepResults)
            .put("failed_at", failedAt)
            .put("delta", finalDelta(v3Delta))
            .put("package", a11y.foregroundPackage())
            .put("seq", RefEngine.seq)
        if (extra != null) {
            val keys = extra.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                data.put(k, extra.opt(k))
            }
        }
        lastRangeData?.let { data.put("range", it) }
        if (shots.length() > 0) data.put("shots", shots)
        captureFailureShot()?.let { data.put("crop", it) }
        return BatchFailure(code, msg, data, stepsExecuted)
    }

    /** Final delta against the last sent baseline; failure -> empty delta. */
    private fun finalDelta(v3: Boolean): JSONObject {
        return try {
            if (!Session.active) return BatchEngine.emptyDelta()
            // Never read a blocked app's tree (banking/Settings).
            if (Guard.isBlocked(a11y.foregroundPackage())) return BatchEngine.emptyDelta()
            if (v3) {
                a11y.snapJsonV3(full = false).optJSONObject("delta") ?: BatchEngine.emptyDelta()
            } else {
                a11y.snapJson(full = false).optJSONObject("delta") ?: BatchEngine.emptyDelta()
            }
        } catch (e: Exception) {
            BatchEngine.emptyDelta()
        }
    }

    private fun captureFailureShot(): JSONObject? {
        if (shotOnFail == "none") return null
        if (!Session.active) return null
        if (Guard.isBlocked(a11y.foregroundPackage())) return null
        return try {
            when (shotOnFail) {
                "full" -> a11y.screenshotMode("full", 720, null)
                else -> {
                    val b = lastTargetBounds
                    if (b != null && !b.isEmpty) {
                        a11y.cropAround(b.centerX(), b.centerY(), 360)
                    } else {
                        a11y.cropAround(a11y.screenWidth() / 2, a11y.screenHeight() / 2, 360)
                    }
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    // ---------- Stop checks ----------

    private fun checkAbort() {
        if (BatchControl.isCancelRequested(cmdId)) {
            throw CmdException("cancelled", "Batch/program cancelled")
        }
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!pm.isInteractive || km.isKeyguardLocked) {
            throw CmdException("screen_off", "Screen off or locked mid batch/program")
        }
        if (!Session.active) {
            throw CmdException("session_inactive", "Control session ended mid batch/program")
        }
        if (Session.idleExpired()) {
            Session.stop("idle 30 minutes")
            throw CmdException("session_inactive", "Session ended after 30 minutes idle")
        }
        if (System.currentTimeMillis() > deadlineMs) {
            throw CmdException("timeout", "Batch/program exceeded max_ms")
        }
        val fg = a11y.foregroundPackage()
        if (Guard.isBlocked(fg)) {
            throw CmdException("blocked_app", "App $fg is on the blocklist")
        }
    }

    private fun sleepChecked(ms: Long) {
        var slept = 0L
        while (slept < ms) {
            checkAbort()
            val slice = minOf(POLL_MS, ms - slept)
            Thread.sleep(slice)
            slept += slice
        }
    }

    // ---------- v3 reflex §6.1 ----------

    /** Handle a classified popup/dialog; true when a popup was closed locally. */
    private fun handleReflex(): Boolean {
        if (!Store.reflexEnabled(ctx)) return false
        val fg = a11y.foregroundPackage()
        val (infos, datas) = a11y.snapshotNodes()
        return when (val d = Reflex3.classify(datas, fg)) {
            is Reflex3.Decision.Close -> {
                val node = infos.getOrNull(d.nodeIndex) ?: return false
                val fp = try {
                    val entries = RefEngine.assign(datas, a11y.screenWidth(), a11y.screenHeight())
                    ScreenFp.exact(fg, entries)
                } catch (e: Exception) {
                    ""
                }
                Audit.add(ctx, "reflex_popup", "Popup closed: \"${d.buttonText}\" fp=$fp", "ok")
                try {
                    a11y.clickNode(node)
                } catch (e: Exception) {
                    return false
                }
                lastNote = "reflex:${d.buttonText}"
                Thread.sleep(250)
                true
            }
            is Reflex3.Decision.Permission -> {
                Audit.add(
                    ctx, "reflex_popup",
                    "Android permission dialog detected (${d.packageName}); pausing for the user",
                    "permission"
                )
                lastNote = "reflex:permission_dialog"
                false
            }
            Reflex3.Decision.Chooser -> {
                lastNote = "reflex:chooser"
                false
            }
            Reflex3.Decision.None -> false
        }
    }

    /** Reflex before a waiting step: close up to 2 stacked popups. */
    private fun reflexBeforeWait() {
        var rounds = 0
        while (rounds < 2 && handleReflex()) rounds++
    }

    // ---------- Wait-ready ----------

    /**
     * Poll the tree every 75 ms until [finder] finds the target or the
     * step timeout runs out. Popup reflex is handled each round.
     */
    private fun <T> waitReady(step: StepSpec, finder: (List<AccessibilityNodeInfo>, List<NodeData>) -> T?): T {
        val timeout = BatchParser.stepTimeoutMs(step)
        val stepDeadline = minOf(System.currentTimeMillis() + timeout, deadlineMs)
        reflexBeforeWait()
        var polls = 0
        while (true) {
            checkAbort()
            val (infos, datas) = a11y.snapshotNodes()
            val hit = finder(infos, datas)
            if (hit != null) return hit
            if (System.currentTimeMillis() >= stepDeadline) {
                throw CmdException("timeout", "Step ${step.op} timed out after ${timeout}ms waiting for the target")
            }
            // A popup can appear mid-wait; check the reflex about every 500 ms.
            polls++
            if (polls % 7 == 0) handleReflex()
            Thread.sleep(POLL_MS)
        }
    }

    private fun boundsOf(node: AccessibilityNodeInfo): Rect {
        val r = Rect()
        node.getBoundsInScreen(r)
        return r
    }

    private fun locatorOfData(d: NodeData): SkillLocator = SkillLocator(
        sid = SidLogic.sidOfNode(d, a11y.screenWidth(), a11y.screenHeight()),
        resId = d.id,
        text = d.text,
        desc = d.desc,
        b = listOf(d.l, d.t, d.r, d.b)
    )

    private fun matchTextStep(
        infos: List<AccessibilityNodeInfo>,
        text: String?, desc: String?, id: String?, nth: Int
    ): AccessibilityNodeInfo? {
        val found = infos.filter { n ->
            val tOk = text == null || (n.text?.toString()?.contains(text, ignoreCase = true) == true)
            val dOk = desc == null || (n.contentDescription?.toString()?.contains(desc, ignoreCase = true) == true)
            val nid = n.viewIdResourceName ?: ""
            val iOk = id == null || nid == id || nid.endsWith("/$id")
            tOk && dOk && iOk
        }
        return found.getOrNull(nth)
    }

    private fun refNode(
        infos: List<AccessibilityNodeInfo>,
        datas: List<NodeData>,
        ref: String
    ): AccessibilityNodeInfo? {
        val fp = RefEngine.fingerprintOf(ref) ?: return null
        val idx = RefEngine.indexOfFingerprint(datas, fp)
        return if (idx >= 0) infos.getOrNull(idx) else null
    }

    /** Sensitive confirmation for the target node; throws denied_by_user when declined. */
    private fun confirmIfSensitive(node: AccessibilityNodeInfo) {
        val label = node.text?.toString()?.ifEmpty { null }
            ?: node.contentDescription?.toString() ?: ""
        val kw = Guard.sensitiveKeyword(label) ?: return
        Executor.confirmSensitive(ctx, a11y, kw, label, "Tap \"$label\"")
    }

    // ---------- Prepare (wait-ready + resolution, no action) ----------

    private fun prepare(step: StepSpec): Prepared {
        return when (step.op) {
            "tap_ref" -> {
                val ref = step.str("ref")!!
                if (RefEngine.fingerprintOf(ref) == null) {
                    throw CmdException("node_not_found", "Ref $ref unknown")
                }
                val node = waitReady(step) { infos, datas ->
                    val n = refNode(infos, datas, ref)
                    if (n == null) null else n to datas[infos.indexOf(n)]
                }
                lastTargetBounds = boundsOf(node.first)
                Prepared(node.first, SidLogic.sidOfNode(node.second, a11y.screenWidth(), a11y.screenHeight()), locatorOfData(node.second))
            }
            "tap_text" -> {
                val text = step.str("text")
                val desc = step.str("desc")
                val id = step.str("id")
                val nth = step.int("nth") ?: 0
                val node = waitReady(step) { infos, datas ->
                    val n = matchTextStep(infos, text, desc, id, nth)
                    if (n == null) null else n to datas[infos.indexOf(n)]
                }
                lastTargetBounds = boundsOf(node.first)
                Prepared(node.first, SidLogic.sidOfNode(node.second, a11y.screenWidth(), a11y.screenHeight()), locatorOfData(node.second))
            }
            "wait_text" -> {
                val text = step.str("text")!!
                waitReady(step) { infos, _ ->
                    infos.firstOrNull { n ->
                        (n.text?.toString()?.contains(text, ignoreCase = true) == true) ||
                            (n.contentDescription?.toString()?.contains(text, ignoreCase = true) == true)
                    }
                }
                Prepared()
            }
            "wait_ref" -> {
                val ref = step.str("ref")!!
                if (RefEngine.fingerprintOf(ref) == null) {
                    throw CmdException("node_not_found", "Ref $ref unknown")
                }
                waitReady(step) { infos, datas -> refNode(infos, datas, ref) }
                Prepared()
            }
            "input" -> {
                val node = waitReady(step) { infos, datas ->
                    val n = findInputNode(step, infos, datas)
                    if (n == null) null else n to datas[infos.indexOf(n)]
                }
                lastTargetBounds = boundsOf(node.first)
                Prepared(node.first, SidLogic.sidOfNode(node.second, a11y.screenWidth(), a11y.screenHeight()), locatorOfData(node.second))
            }
            "act" -> prepareAct(step)
            "set_range" -> prepareAct(step)
            "tap_xy", "long_xy" -> {
                lastTargetBounds = Rect(step.int("x")!! - 1, step.int("y")!! - 1, step.int("x")!! + 1, step.int("y")!! + 1)
                Prepared()
            }
            else -> Prepared()
        }
    }

    private fun prepareAct(step: StepSpec): Prepared {
        val sidArg = step.str("sid")
        val idArg = step.str("id") ?: step.str("ref")
        val verb = step.str("verb") ?: step.str("act") ?: "tap"
        val isRange = step.op == "set_range" || verb == "set_range"
        val node = waitReady(step) { infos, datas ->
            when {
                sidArg != null -> {
                    val idx = a11y.indexOfSid(datas, sidArg)
                    if (idx >= 0) infos[idx] to datas[idx] else null
                }
                idArg != null && RefEngine.fingerprintOf(idArg) != null -> {
                    val n = refNode(infos, datas, idArg)
                    if (n == null) null else n to datas[infos.indexOf(n)]
                }
                idArg != null -> {
                    val idx = a11y.indexOfSid(datas, idArg)
                    if (idx >= 0) infos[idx] to datas[idx] else null
                }
                else -> null
            } ?: if (isRange) {
                // set_range fallback locator: text/desc, or id as resId.
                val n = matchTextStep(
                    infos, step.str("text"), step.str("desc"),
                    step.str("id"), step.int("nth") ?: 0
                )
                if (n == null) null else n to datas[infos.indexOf(n)]
            } else null
        }
        lastTargetBounds = boundsOf(node.first)
        return Prepared(node.first, SidLogic.sidOfNode(node.second, a11y.screenWidth(), a11y.screenHeight()), locatorOfData(node.second))
    }

    // ---------- Act (step action) ----------

    /** Run a step verb; set_range data is recorded for the step result/note. */
    private fun runVerb(step: StepSpec, node: AccessibilityNodeInfo, verb: String, sid: String?) {
        try {
            val data = Executor.executeVerb(
                ctx, a11y, node, verb, step.strOrEmpty("text"), sid, step.double("value")
            )
            if (data != null) {
                lastRangeData = data
                lastNote = "set_range:cur=${data.optDouble("cur")} target=${data.optDouble("target")}"
            }
        } catch (e: CmdDataException) {
            if (e.code == "range_not_reached" || e.code == "not_range") {
                lastRangeData = e.data
                lastNote = "set_range:cur=${e.data.optDouble("cur", Double.NaN)} target=${e.data.optDouble("target", Double.NaN)}"
            }
            throw e
        }
    }

    private fun act(step: StepSpec, prepared: Prepared) {
        when (step.op) {
            "open" -> {
                Executor.openApp(ctx, JSONObject().put("pkg", step.str("pkg")!!))
                sleepChecked(400)
                reflexBeforeWait()
            }
            "tap_ref" -> {
                val ref = step.str("ref")!!
                var node = prepared.node
                    ?: throw CmdException("node_not_found", "Ref $ref did not resolve")
                confirmIfSensitive(node)
                // The node can go stale after the confirmation dialog; re-resolve.
                val (infos, datas) = a11y.snapshotNodes()
                node = refNode(infos, datas, ref)
                    ?: throw CmdException("node_not_found", "Ref $ref gone after confirmation")
                lastTargetBounds = boundsOf(node)
                Executor.tapNodeWithRecovery(ctx, a11y, node)
            }
            "tap_text" -> {
                val text = step.str("text")
                val desc = step.str("desc")
                val id = step.str("id")
                val nth = step.int("nth") ?: 0
                var node = prepared.node
                    ?: throw CmdException("node_not_found", "Node did not resolve")
                confirmIfSensitive(node)
                val (infos, _) = a11y.snapshotNodes()
                node = matchTextStep(infos, text, desc, id, nth)
                    ?: throw CmdException("node_not_found", "Node gone after confirmation")
                lastTargetBounds = boundsOf(node)
                Executor.tapNodeWithRecovery(ctx, a11y, node)
            }
            "tap_xy" -> {
                val x = step.int("x")!!
                val y = step.int("y")!!
                lastTargetBounds = Rect(x - 1, y - 1, x + 1, y + 1)
                a11y.sensitiveAtPoint(x, y)?.let { (kw, label) ->
                    Executor.confirmSensitive(ctx, a11y, kw, label, "Tap \"$label\"")
                }
                Executor.tapXyWithRecovery(ctx, a11y, x, y)
            }
            "long_xy" -> {
                val x = step.int("x")!!
                val y = step.int("y")!!
                lastTargetBounds = Rect(x - 1, y - 1, x + 1, y + 1)
                a11y.sensitiveAtPoint(x, y)?.let { (kw, label) ->
                    Executor.confirmSensitive(ctx, a11y, kw, label, "Long-press \"$label\"")
                }
                a11y.longPressAt(x, y)
            }
            "swipe" -> {
                a11y.swipe(
                    step.int("x1")!!, step.int("y1")!!,
                    step.int("x2")!!, step.int("y2")!!,
                    BatchParser.swipeDurMs(step)
                )
            }
            "scroll_until" -> scrollUntil(step)
            "wait_text", "wait_ref" -> { /* wait-ready is the step */ }
            "input" -> {
                val node = prepared.node
                    ?: throw CmdException("node_not_found", "Text field did not resolve")
                lastTargetBounds = boundsOf(node)
                if (node.isPassword) {
                    throw CmdException(
                        "password_field",
                        "Password fields must not be filled automatically; hand over to the user"
                    )
                }
                Executor.setTextVerified(ctx, a11y, node, prepared.sid, step.strOrEmpty("text"))
            }
            "key" -> {
                val keyName = step.str("key") ?: step.str("action") ?: "back"
                if (keyName == "back" && a11y.keyboardVisible()) {
                    // One back = close the keyboard; the next step navigates.
                    lastNote = "keyboard_closed"
                }
                val action = when (keyName) {
                    "back" -> AccessibilityService.GLOBAL_ACTION_BACK
                    "home" -> AccessibilityService.GLOBAL_ACTION_HOME
                    "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
                    "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
                    "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
                    else -> throw CmdException("internal", "Unknown key: $keyName")
                }
                if (!a11y.performGlobalAction(action)) {
                    throw CmdException("internal", "performGlobalAction failed")
                }
                sleepChecked(200)
            }
            "assert_text" -> {
                val text = step.str("text")!!
                val (infos, _) = a11y.snapshotNodes()
                val hit = infos.any { n ->
                    (n.text?.toString()?.contains(text, ignoreCase = true) == true) ||
                        (n.contentDescription?.toString()?.contains(text, ignoreCase = true) == true)
                }
                if (!hit) throw CmdException("node_not_found", "assert_text failed: \"$text\" not in the tree")
            }
            "assert_ref" -> {
                val ref = step.str("ref")!!
                val (infos, datas) = a11y.snapshotNodes()
                if (refNode(infos, datas, ref) == null) {
                    throw CmdException("node_not_found", "assert_ref failed: $ref not present")
                }
            }
            "shot" -> {
                val mode = step.str("mode") ?: "small"
                val shot = Executor.captureShot(
                    a11y, mode, step.str("ref"),
                    step.int("x"), step.int("y"), step.int("w"), step.int("h")
                )
                shots.put(
                    JSONObject()
                        .put("i", step.index)
                        .put("mode", mode)
                        .put("w", shot.optInt("w"))
                        .put("h", shot.optInt("h"))
                        .put("fmt", "jpeg")
                        .put("b64", shot.optString("b64"))
                )
            }
            "sleep_ms" -> sleepChecked(BatchParser.sleepMs(step))
            "shortcut" -> {
                ShortcutEngine.execute(ctx, stepArgs(step))
            }
            "binder" -> {
                BinderEngine.execute(ctx, stepArgs(step))
            }
            "act" -> {
                val node = prepared.node
                    ?: throw CmdException("node_not_found", "act target did not resolve")
                val verb = step.str("verb") ?: step.str("act") ?: "tap"
                runVerb(step, node, verb, prepared.sid)
            }
            "set_range" -> {
                val node = prepared.node
                    ?: throw CmdException("node_not_found", "set_range target did not resolve")
                runVerb(step, node, "set_range", prepared.sid)
            }
            "ocr_tap" -> {
                val text = step.str("text")!!
                val (lines, _) = OcrEngine.ocrLines(a11y, null, null, null, null)
                val hit = lines.firstOrNull { it.text.contains(text, ignoreCase = true) }
                    ?: throw CmdException("node_not_found", "ocr_tap: text \"$text\" not found by OCR")
                val cx = (hit.l + hit.r) / 2
                val cy = (hit.t + hit.b) / 2
                lastTargetBounds = Rect(hit.l, hit.t, hit.r, hit.b)
                a11y.sensitiveAtPoint(cx, cy)?.let { (kw, label) ->
                    Executor.confirmSensitive(ctx, a11y, kw, label, "Tap \"$label\"")
                }
                Executor.tapXyWithRecovery(ctx, a11y, cx, cy)
            }
            else -> throw CmdException("internal", "Unknown step: ${step.op}")
        }
    }

    /** Step arguments as a JSONObject without program control fields. */
    private fun stepArgs(step: StepSpec): JSONObject {
        val filtered = step.fields.filterKeys {
            it !in setOf("do", "expect", "expect_after", "on_fail", "timeout_ms")
        }
        return JsonMaps.of(filtered)
    }

    private fun findInputNode(
        step: StepSpec,
        infos: List<AccessibilityNodeInfo>,
        datas: List<NodeData>
    ): AccessibilityNodeInfo? {
        val refHint = step.str("ref_hint")
        if (refHint != null) {
            val node = refNode(infos, datas, refHint) ?: return null
            return if (node.isEditable) node else a11y.findEditableDescendant(node)
        }
        val textHint = step.str("text_hint")
        val descHint = step.str("desc_hint")
        val idHint = step.str("id_hint")
        val editables = infos.filter { it.isEditable }
        if (editables.isEmpty()) return null
        if (textHint == null && descHint == null && idHint == null) {
            return editables.firstOrNull { it.isFocused }
                ?: editables.firstOrNull { it.isVisibleToUser }
                ?: editables[0]
        }
        return editables.firstOrNull { n ->
            val hintOk = textHint == null ||
                (n.hintText?.toString()?.contains(textHint, ignoreCase = true) == true) ||
                (n.text?.toString()?.contains(textHint, ignoreCase = true) == true)
            val descOk = descHint == null ||
                (n.contentDescription?.toString()?.contains(descHint, ignoreCase = true) == true)
            val nid = n.viewIdResourceName ?: ""
            val idOk = idHint == null || nid == idHint || nid.endsWith("/$idHint")
            hintOk && descOk && idOk
        }
    }

    private fun scrollUntil(step: StepSpec) {
        val text = step.str("text")
        val ref = step.str("ref")
        if (ref != null && RefEngine.fingerprintOf(ref) == null) {
            throw CmdException("node_not_found", "Ref $ref unknown")
        }
        val maxSwipes = BatchParser.maxSwipes(step)
        val dirDown = (step.str("dir") ?: "down") == "down"
        reflexBeforeWait()
        var swipes = 0
        while (true) {
            checkAbort()
            val (infos, datas) = a11y.snapshotNodes()
            val found = when {
                text != null -> infos.any { n ->
                    (n.text?.toString()?.contains(text, ignoreCase = true) == true) ||
                        (n.contentDescription?.toString()?.contains(text, ignoreCase = true) == true)
                }
                ref != null -> refNode(infos, datas, ref) != null
                else -> false
            }
            if (found) {
                lastNote = "swipes:$swipes"
                return
            }
            if (swipes >= maxSwipes) {
                throw CmdException(
                    "node_not_found",
                    "scroll_until: target not visible after $maxSwipes swipes"
                )
            }
            // §4: ACTION_SCROLL_* on the nearest scrollable node before a swipe gesture.
            if (!a11y.scrollLargest(forward = dirDown)) {
                val area = a11y.largestScrollableBounds()
                    ?: Rect(0, a11y.screenHeight() / 4, a11y.screenWidth(), a11y.screenHeight() * 3 / 4)
                lastTargetBounds = area
                val cx = area.centerX()
                val yTop = area.top + area.height() / 5
                val yBottom = area.bottom - area.height() / 5
                // dir down = toward the bottom of the list (finger moves up).
                if (dirDown) {
                    a11y.swipe(cx, yBottom, cx, yTop, 350)
                } else {
                    a11y.swipe(cx, yTop, cx, yBottom, 350)
                }
            }
            swipes++
            sleepChecked(350)
            handleReflex()
        }
    }
}
