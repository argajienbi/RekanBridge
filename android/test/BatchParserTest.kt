package com.rekanbridge.app

/** Host test for the batch parser (PROTOCOL-V2 §3) + batch/batch_cancel dedup policy.
 * Step texts simulate driving an Indonesian Keep UI (fixture) and stay as-is. */
fun main() {
    var failures = 0
    fun check(name: String, cond: Boolean) {
        println((if (cond) "PASS" else "FAIL") + "  " + name)
        if (!cond) failures++
    }
    fun rejects(name: String, block: () -> Unit) {
        val ok = try {
            block(); false
        } catch (e: BatchParseException) {
            true
        }
        check(name, ok)
    }

    // Keep-style benchmark batch of 8 steps parses
    val keep = listOf(
        mapOf<String, Any?>("do" to "open", "pkg" to "com.google.android.keep"),
        mapOf<String, Any?>("do" to "tap_text", "text" to "Buat catatan"),
        mapOf<String, Any?>("do" to "input", "text" to "Perkenalan dari Muse", "id_hint" to "title"),
        mapOf<String, Any?>("do" to "tap_text", "text" to "Catatan"),
        mapOf<String, Any?>("do" to "input", "text" to "Halo, saya Muse."),
        mapOf<String, Any?>("do" to "key", "key" to "back"),
        mapOf<String, Any?>("do" to "assert_text", "text" to "Perkenalan dari Muse"),
        mapOf<String, Any?>("do" to "shot", "mode" to "small")
    )
    val parsed = BatchParser.parse(keep, null, null)
    check("Keep batch of 8 steps passes", parsed.steps.size == 8)
    check("max_ms default 120000", parsed.maxMs == 120_000L)
    check("shot_on_fail default crop", parsed.shotOnFail == "crop")

    // Unknown steps are rejected safely (nothing executes)
    rejects("unknown step rejected") {
        BatchParser.parse(listOf(mapOf<String, Any?>("do" to "rm_rf")), null, null)
    }
    rejects("step without do rejected") {
        BatchParser.parse(listOf(mapOf<String, Any?>("text" to "x")), null, null)
    }
    rejects("open without pkg rejected") {
        BatchParser.parse(listOf(mapOf<String, Any?>("do" to "open")), null, null)
    }
    rejects("tap_xy without y rejected") {
        BatchParser.parse(listOf(mapOf<String, Any?>("do" to "tap_xy", "x" to 10)), null, null)
    }
    rejects("unknown key rejected") {
        BatchParser.parse(listOf(mapOf<String, Any?>("do" to "key", "key" to "power")), null, null)
    }
    rejects("scroll_until without target rejected") {
        BatchParser.parse(listOf(mapOf<String, Any?>("do" to "scroll_until")), null, null)
    }
    rejects("unknown shot mode rejected") {
        BatchParser.parse(listOf(mapOf<String, Any?>("do" to "shot", "mode" to "huge")), null, null)
    }
    rejects("empty batch rejected") { BatchParser.parse(emptyList(), null, null) }
    rejects("unknown shot_on_fail rejected") {
        BatchParser.parse(keep, null, "everything")
    }

    // The bad step index is carried in the exception
    val idxOk = try {
        BatchParser.parse(
            listOf(
                mapOf<String, Any?>("do" to "open", "pkg" to "com.x"),
                mapOf<String, Any?>("do" to "terbang")
            ), null, null
        )
        false
    } catch (e: BatchParseException) {
        e.stepIndex == 1
    }
    check("bad step index correct", idxOk)

    // 40-step limit
    val forty = (1..40).map { mapOf<String, Any?>("do" to "sleep_ms", "ms" to 1) }
    check("40 steps pass", BatchParser.parse(forty, null, null).steps.size == 40)
    rejects("41 steps rejected") {
        BatchParser.parse((1..41).map { mapOf<String, Any?>("do" to "sleep_ms", "ms" to 1) }, null, null)
    }

    // max_ms capped at 300000
    check("max_ms clamped to 300000", BatchParser.parse(keep, 999_999, null).maxMs == 300_000L)
    check("explicit max_ms respected", BatchParser.parse(keep, 60_000, null).maxMs == 60_000L)
    check("max_ms 0 -> default", BatchParser.parse(keep, 0, null).maxMs == 120_000L)
    check("shot_on_fail none", BatchParser.parse(keep, null, "none").shotOnFail == "none")
    check("shot_on_fail full", BatchParser.parse(keep, null, "full").shotOnFail == "full")

    // Step timeout: default 5000, clamped
    val sDefault = BatchParser.parse(listOf(mapOf<String, Any?>("do" to "wait_text", "text" to "x")), null, null).steps[0]
    check("timeout default 5000", BatchParser.stepTimeoutMs(sDefault) == 5_000L)
    val sBig = BatchParser.parse(listOf(mapOf<String, Any?>("do" to "wait_text", "text" to "x", "timeout_ms" to 999_999)), null, null).steps[0]
    check("timeout clamped to 60000", BatchParser.stepTimeoutMs(sBig) == 60_000L)
    val sSmall = BatchParser.parse(listOf(mapOf<String, Any?>("do" to "wait_text", "text" to "x", "timeout_ms" to 5)), null, null).steps[0]
    check("timeout clamped to min 100", BatchParser.stepTimeoutMs(sSmall) == 100L)

    // sleep max 5000
    val slp = BatchParser.parse(listOf(mapOf<String, Any?>("do" to "sleep_ms", "ms" to 99_000)), null, null).steps[0]
    check("sleep clamped to 5000", BatchParser.sleepMs(slp) == 5_000L)

    // scroll_until: max_swipes default & clamp, dir
    val sc = BatchParser.parse(listOf(mapOf<String, Any?>("do" to "scroll_until", "text" to "x")), null, null).steps[0]
    check("max_swipes default 8", BatchParser.maxSwipes(sc) == 8)
    val sc2 = BatchParser.parse(listOf(mapOf<String, Any?>("do" to "scroll_until", "ref" to "e3", "max_swipes" to 99, "dir" to "up")), null, null).steps[0]
    check("max_swipes clamped to 20", BatchParser.maxSwipes(sc2) == 20)
    rejects("unknown dir rejected") {
        BatchParser.parse(listOf(mapOf<String, Any?>("do" to "scroll_until", "text" to "x", "dir" to "sideways")), null, null)
    }

    // key also accepts the action field (compatibility)
    check(
        "key via action passes",
        BatchParser.parse(listOf(mapOf<String, Any?>("do" to "key", "action" to "home")), null, null).steps.size == 1
    )

    // explicit empty input text passes (clears the field), missing field rejected
    check(
        "empty input text passes",
        BatchParser.parse(listOf(mapOf<String, Any?>("do" to "input", "text" to "")), null, null).steps.size == 1
    )
    rejects("input without text rejected") {
        BatchParser.parse(listOf(mapOf<String, Any?>("do" to "input")), null, null)
    }

    // v2 dedup policy
    check("batch participates in dedup", DedupPolicy.participates("batch"))
    check("batch_cancel not in dedup", !DedupPolicy.participates("batch_cancel"))
    check("snap participates in dedup", DedupPolicy.participates("snap"))
    check("tap_ref participates in dedup", DedupPolicy.participates("tap_ref"))
    check("batch ok cacheable", DedupPolicy.isCacheableBatch(8, true, null))
    check("batch failed after steps ran: cacheable (at-most-once)", DedupPolicy.isCacheableBatch(3, false, "session_inactive"))
    check("batch failed before any step: transient", !DedupPolicy.isCacheableBatch(0, false, "session_inactive"))
    check("batch cancelled after steps: cacheable", DedupPolicy.isCacheableBatch(2, false, "cancelled"))
    check("batch denied cacheable", DedupPolicy.isCacheableBatch(1, false, "denied_by_user"))
    check("batch node_not_found 0 steps cacheable", DedupPolicy.isCacheableBatch(0, false, "node_not_found"))

    println(if (failures == 0) "BatchParser: ALL PASS" else "BatchParser: $failures FAIL")
    if (failures > 0) kotlin.system.exitProcess(1)
}
