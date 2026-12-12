package com.rekanbridge.app

/**
 * Host test for the program parser + GuardedRunner (PROTOCOL-V3.md §3):
 * guard failure -> stops BEFORE the action (the action provably does not
 * execute), expect_after, loop detector, trajectory. Step texts simulate
 * an Indonesian app UI (fixture) and stay as-is.
 */
fun main() {
    var failures = 0
    fun check(name: String, cond: Boolean) {
        println((if (cond) "PASS" else "FAIL") + "  " + name)
        if (!cond) failures++
    }

    fun stepMap(vararg pairs: Pair<String, Any?>): Map<String, Any?> = mapOf(*pairs)

    // ---------- Parser ----------
    val parsed = ProgramParser.parse(
        listOf(
            stepMap("do" to "tap_text", "text" to "Simpan", "expect" to mapOf("text" to "Judul")),
            stepMap("do" to "input", "text" to "halo", "expect_after" to mapOf("absent_text" to "Simpan")),
            stepMap("do" to "shortcut", "name" to "alarm", "hour" to 7, "minute" to 30),
            stepMap("do" to "binder", "recipe" to "wifi", "on" to true),
            stepMap("do" to "act", "id" to "e7", "verb" to "tap"),
            stepMap("do" to "ocr_tap", "text" to "Masuk")
        ), null, null, null
    )
    check("parser: 6 steps", parsed.steps.size == 6)
    check("parser: expect read", parsed.steps[0].expect is GuardSpec.Text)
    check("parser: expect_after read", parsed.steps[1].expectAfter is GuardSpec.AbsentText)
    check("parser: record default true", parsed.record)
    check("parser: max_ms default", parsed.maxMs == BatchParser.DEFAULT_MAX_MS)

    fun parseFails(name: String, steps: List<Map<String, Any?>>) {
        val threw = try {
            ProgramParser.parse(steps, null, null, null)
            false
        } catch (e: BatchParseException) {
            true
        }
        check(name, threw)
    }
    parseFails("parser: on_fail other than stop rejected", listOf(stepMap("do" to "key", "key" to "back", "on_fail" to "skip")))
    parseFails("parser: guard two keys rejected", listOf(stepMap("do" to "key", "key" to "back", "expect" to mapOf("fp" to "a", "text" to "b"))))
    parseFails("parser: foreign guard rejected", listOf(stepMap("do" to "key", "key" to "back", "expect" to mapOf("xyz" to "a"))))
    parseFails("parser: foreign shortcut rejected", listOf(stepMap("do" to "shortcut", "name" to "paksa")))
    parseFails("parser: foreign binder rejected", listOf(stepMap("do" to "binder", "recipe" to "pm_clear", "pkg" to "com.x")))
    parseFails("parser: foreign act verb rejected", listOf(stepMap("do" to "act", "id" to "e1", "verb" to "terbang")))
    parseFails("parser: act set_text without text rejected", listOf(stepMap("do" to "act", "id" to "e1", "verb" to "set_text")))
    parseFails("parser: act set_range without value rejected", listOf(stepMap("do" to "act", "id" to "e1", "verb" to "set_range")))
    parseFails("parser: set_range without value rejected", listOf(stepMap("do" to "set_range", "ref" to "e1")))
    parseFails("parser: set_range non-numeric value rejected", listOf(stepMap("do" to "set_range", "ref" to "e1", "value" to "keras")))
    parseFails("parser: set_range without locator rejected", listOf(stepMap("do" to "set_range", "value" to 5)))

    // Valid set_range: direct step, act verb, act field alias, text locator.
    val parsedRange = ProgramParser.parse(
        listOf(
            stepMap("do" to "set_range", "ref" to "e3", "value" to 12.5),
            stepMap("do" to "act", "id" to "e4", "verb" to "set_range", "value" to -6),
            stepMap("do" to "act", "sid" to "abcd1234", "act" to "set_range", "value" to 0),
            stepMap("do" to "set_range", "text" to "Bass", "value" to 9.0)
        ), null, null, null
    )
    check("parser: set_range 4 steps", parsedRange.steps.size == 4)
    check("parser: set_range value read", parsedRange.steps[0].step.double("value") == 12.5)
    check("parser: act set_range value read", parsedRange.steps[1].step.double("value") == -6.0)
    parseFails("parser: foreign step rejected", listOf(stepMap("do" to "terbang")))
    parseFails("parser: invalid v2 step rejected", listOf(stepMap("do" to "tap_xy", "x" to 1)))

    // ---------- GuardedRunner: guard failure -> action not executed ----------
    class FakeHooks(var state: ScreenState) : GuardedRunner.Hooks {
        var actCount = 0
        var waitCount = 0
        val acted = ArrayList<Int>()
        var clock = 0L
        var afterAct: (() -> Unit)? = null
        override fun screen(): ScreenState = state
        override fun waitReady(step: StepSpec) { waitCount++ }
        override fun locatorOf(step: StepSpec): SkillLocator? =
            SkillLocator(sid = "abcd1234", resId = "com.x:id/b", text = "Simpan", b = listOf(0, 0, 10, 10))
        override fun act(step: StepSpec) {
            actCount++
            acted.add(step.index)
            afterAct?.invoke()
        }
        override fun settle() { clock += 10 }
        override fun nowMs(): Long = clock
    }

    fun stateWith(pkg: String, fp: String, texts: List<String>): ScreenState =
        ScreenState(pkg, fp, setOf("abcd1234"), setOf("e1"), texts)

    // Expect guard fails at step 1: step 0 runs, step 1 does NOT.
    val hooks1 = FakeHooks(stateWith("com.keep", "fp00000000000001", listOf("Judul")))
    val prog1 = ProgramParser.parse(
        listOf(
            stepMap("do" to "tap_text", "text" to "Simpan", "expect" to mapOf("text" to "Judul")),
            stepMap("do" to "tap_text", "text" to "Hapus", "expect" to mapOf("fp" to "ffffffffffffffff")),
            stepMap("do" to "tap_text", "text" to "Lanjut")
        ), null, null, null
    )
    val fail1 = try {
        GuardedRunner.run(prog1.steps, hooks1)
        null
    } catch (e: GuardedFailure) {
        e
    }
    check("guard_failed: code", fail1?.code == "guard_failed")
    check("guard_failed: failed_at 1", fail1?.failedAt == 1)
    check("guard_failed: guard reported", fail1?.guard is GuardSpec.Fp)
    check("guard_failed: failed step action NOT executed", hooks1.acted == listOf(0))
    check("guard_failed: stepsExecuted 1", fail1?.stepsExecuted == 1)

    // All guards pass: complete trajectory.
    val hooks2 = FakeHooks(stateWith("com.keep", "fp00000000000001", listOf("Judul")))
    hooks2.afterAct = { hooks2.state = stateWith("com.keep", "fp00000000000002", listOf("Selesai")) }
    val prog2 = ProgramParser.parse(
        listOf(
            stepMap("do" to "tap_text", "text" to "Simpan", "expect" to mapOf("text" to "Judul"), "expect_after" to mapOf("text" to "Selesai")),
            stepMap("do" to "input", "text" to "catatan")
        ), null, null, null
    )
    val out2 = GuardedRunner.run(prog2.steps, hooks2)
    check("success: 2 actions", hooks2.actCount == 2)
    check("success: trajectory 2 steps", out2.trajectory.size == 2)
    check("success: fp_start", out2.fpStart == "fp00000000000001")
    check("success: fp_before/after step 0", out2.trajectory[0].fpBefore == "fp00000000000001" && out2.trajectory[0].fpAfter == "fp00000000000002")
    check("success: locator recorded", out2.trajectory[0].locator?.sid == "abcd1234")
    check("success: input text recorded", out2.trajectory[1].text == "catatan")
    check("success: sids_before recorded", out2.trajectory[0].sidsBefore == listOf("abcd1234"))

    // expect_after fails: the action already ran, the program stops after it.
    val hooks3 = FakeHooks(stateWith("com.keep", "fp00000000000001", listOf("Judul")))
    val prog3 = ProgramParser.parse(
        listOf(
            stepMap("do" to "tap_text", "text" to "Simpan", "expect_after" to mapOf("text" to "TidakMuncul")),
            stepMap("do" to "tap_text", "text" to "Lanjut")
        ), null, null, null
    )
    val fail3 = try {
        GuardedRunner.run(prog3.steps, hooks3)
        null
    } catch (e: GuardedFailure) {
        e
    }
    check("expect_after fails: guard_failed", fail3?.code == "guard_failed")
    check("expect_after fails: that step action ran, the next did not", hooks3.acted == listOf(0))
    check("expect_after fails: stepsExecuted 1", fail3?.stepsExecuted == 1)

    // Loop detector: same fp + same action a second time -> stuck before the second action.
    val hooks4 = FakeHooks(stateWith("com.keep", "fpSAMA0000000001", listOf("Judul")))
    val prog4 = ProgramParser.parse(
        listOf(
            stepMap("do" to "tap_text", "text" to "Simpan"),
            stepMap("do" to "tap_text", "text" to "Simpan"),
            stepMap("do" to "tap_text", "text" to "Simpan")
        ), null, null, null
    )
    val fail4 = try {
        GuardedRunner.run(prog4.steps, hooks4)
        null
    } catch (e: GuardedFailure) {
        e
    }
    check("loop: stuck", fail4?.code == "stuck")
    check("loop: second action not executed", hooks4.actCount == 1)
    check("loop: history present", (fail4?.history?.size ?: 0) in 1..10)

    // fp changes after the action: the same action is allowed again (not a loop).
    val hooks5 = FakeHooks(stateWith("com.keep", "fp00000000000001", listOf("Judul")))
    var flip = false
    hooks5.afterAct = {
        flip = !flip
        hooks5.state = stateWith("com.keep", if (flip) "fp00000000000002" else "fp00000000000001", listOf("Judul"))
    }
    val prog5 = ProgramParser.parse(
        listOf(
            stepMap("do" to "tap_text", "text" to "Simpan"),
            stepMap("do" to "tap_text", "text" to "Simpan")
        ), null, null, null
    )
    val out5 = GuardedRunner.run(prog5.steps, hooks5)
    check("loop: changing fp is not stuck", out5.trajectory.size == 2)

    println(if (failures == 0) "ProgramParser: ALL PASS" else "ProgramParser: $failures FAIL")
    if (failures > 0) kotlin.system.exitProcess(1)
}
