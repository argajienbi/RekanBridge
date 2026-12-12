package com.rekanbridge.app

import java.io.File

/**
 * Host test for the dedup logic (Dedup.kt is pure JVM).
 * Simulation: the same command arrives twice -> executed once, same result.
 * Run: kotlinc Dedup.kt DedupTest.kt -include-runtime -d dedup-test.jar
 *      java -jar dedup-test.jar
 */
object DedupTest {

    private var failures = 0

    private fun check(name: String, cond: Boolean) {
        println((if (cond) "PASS" else "FAIL") + "  " + name)
        if (!cond) failures++
    }

    /** Mock of the BridgeService.handleCommand flow for one command. */
    private class FakePhone(val cache: DedupCache) {
        var executions = 0
        var sessionActive = true

        fun handle(cmdId: String, type: String): String {
            if (DedupPolicy.participates(type)) {
                when (val hit = cache.lookup(cmdId)) {
                    is DedupCache.Lookup.Hit -> return hit.resultJson
                    DedupCache.Lookup.InProgress -> {
                        val r = """{"id":"$cmdId","ok":false,"error":{"code":"internal","msg":"may already have executed"}}"""
                        cache.storeResult(cmdId, r)
                        return r
                    }
                    DedupCache.Lookup.Miss -> { }
                }
                cache.markInProgress(cmdId)
            }
            // Real execution (here a non-idempotent tap).
            executions++
            val ok: Boolean
            val code: String?
            val result: String
            if (!sessionActive && type != "status") {
                ok = false; code = "session_inactive"
                result = """{"id":"$cmdId","ok":false,"error":{"code":"session_inactive","msg":"session dead"}}"""
            } else {
                ok = true; code = null
                result = """{"id":"$cmdId","ok":true,"data":{"n":$executions}}"""
            }
            if (DedupPolicy.participates(type)) {
                if (DedupPolicy.isCacheable(type, ok, code)) cache.storeResult(cmdId, result)
                else cache.remove(cmdId)
            }
            return result
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val dir = File(System.getProperty("java.io.tmpdir"), "rekanbridge-dedup-test")
        dir.mkdirs()
        val file = File(dir, "dedup.tsv")
        file.delete()

        // 1. Same command twice -> executed once, identical result.
        val phone = FakePhone(DedupCache(file))
        val r1 = phone.handle("cmd-1", "tap")
        val r2 = phone.handle("cmd-1", "tap")
        check("same tap twice: executed once", phone.executions == 1)
        check("same tap twice: identical result", r1 == r2)
        check("tap result ok", r1.contains("\"ok\":true"))

        // 2. Different command -> executes again.
        phone.handle("cmd-2", "tap")
        check("different cmd_id: second execution", phone.executions == 2)

        // 3. Process restart (new cache from the same file) -> still deduped.
        val phone2 = FakePhone(DedupCache(file))
        val r3 = phone2.handle("cmd-1", "tap")
        check("after restart: not re-executed", phone2.executions == 0)
        check("after restart: result same as before restart", r3 == r1)

        // 4. session_inactive is not cached: session on -> re-evaluated.
        val phone3 = FakePhone(DedupCache(file))
        phone3.sessionActive = false
        val rOff = phone3.handle("cmd-3", "tap")
        check("session dead: session_inactive", rOff.contains("session_inactive"))
        phone3.sessionActive = true
        val before = phone3.executions
        val rOn = phone3.handle("cmd-3", "tap")
        check("session on: same command re-executed", phone3.executions == before + 1)
        check("session on: result ok", rOn.contains("\"ok\":true"))

        // 5. status is never cached (always fresh).
        check("policy: status not cacheable", !DedupPolicy.isCacheable("status", true, null))
        check("policy: status not in dedup", !DedupPolicy.participates("status"))
        val phone4 = FakePhone(DedupCache(file))
        phone4.handle("cmd-s", "status")
        phone4.handle("cmd-s", "status")
        check("status twice: executed twice (fresh)", phone4.executions == 2)

        // 6. Error classification.
        check("policy: ok tap cacheable", DedupPolicy.isCacheable("tap", true, null))
        check("policy: denied_by_user cacheable", DedupPolicy.isCacheable("tap_node", false, "denied_by_user"))
        check("policy: blocked_app cacheable", DedupPolicy.isCacheable("open_app", false, "blocked_app"))
        check("policy: session_inactive not cacheable", !DedupPolicy.isCacheable("tap", false, "session_inactive"))
        check("policy: screen_off not cacheable", !DedupPolicy.isCacheable("tap", false, "screen_off"))
        check("policy: a11y_off not cacheable", !DedupPolicy.isCacheable("tap", false, "a11y_off"))

        // 7. Orphaned in-progress marker (process died mid-execution):
        //    not re-executed, answered with an internal error.
        val cache5 = DedupCache(file)
        cache5.markInProgress("cmd-crash")
        val phone5 = FakePhone(DedupCache(file)) // new process reads the marker
        val rCrash = phone5.handle("cmd-crash", "set_text")
        check("orphaned in-progress: not re-executed", phone5.executions == 0)
        check("orphaned in-progress: internal error", rCrash.contains("\"internal\""))
        val rCrash2 = phone5.handle("cmd-crash", "set_text")
        check("orphaned in-progress: next delivery same result", rCrash2 == rCrash && phone5.executions == 0)

        // 8. Eviction: max 50 entries, oldest ones leave.
        val file2 = File(dir, "dedup-evict.tsv"); file2.delete()
        val cache6 = DedupCache(file2)
        for (i in 1..55) cache6.storeResult("e-$i", """{"id":"e-$i","ok":true,"data":{}}""")
        check("eviction: max size 50", cache6.size() == 50)
        check("eviction: oldest entry leaves", cache6.lookup("e-1") is DedupCache.Lookup.Miss)
        check("eviction: newest entry survives", cache6.lookup("e-55") is DedupCache.Lookup.Hit)

        // 9. Broken file -> empty cache, no crash.
        val file3 = File(dir, "dedup-broken.tsv")
        file3.writeText("not\taformat@@@\nbroken line without tab\n")
        val cache7 = DedupCache(file3)
        check("broken file: lookup Miss without crash", cache7.lookup("x") is DedupCache.Lookup.Miss)

        println(if (failures == 0) "ALL DEDUP TESTS PASS" else "$failures TESTS FAIL")
        if (failures > 0) kotlin.system.exitProcess(1)
    }
}
