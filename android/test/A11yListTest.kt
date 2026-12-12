package com.rekanbridge.app

/** Host test for the enabled_accessibility_services list merge logic. */
fun main() {
    val other1 = "com.example.talkback/com.example.talkback.TalkBackService"
    val other2Short = "com.other.app/.OtherService"

    // Empty/null list -> only our own component
    check(A11yList.withOwn(null) == A11yList.OWN_FULL) { "null failed" }
    check(A11yList.withOwn("") == A11yList.OWN_FULL) { "empty failed" }
    check(A11yList.withOwn("null") == A11yList.OWN_FULL) { "string null failed" }

    // Other services are kept, our own component is appended at the end
    val merged = A11yList.withOwn("$other1:$other2Short")
    check(merged == "$other1:$other2Short:${A11yList.OWN_FULL}") { "merge failed: $merged" }
    check(A11yList.containsOwn(merged)) { "containsOwn after merge failed" }

    // Idempotent: full form already present -> not duplicated
    check(A11yList.withOwn(merged) == merged) { "idempotent full form failed" }

    // Idempotent: short form already present -> not duplicated, form preserved
    val withShort = "$other1:${A11yList.OWN_SHORT}"
    check(A11yList.withOwn(withShort) == withShort) { "idempotent short form failed" }
    check(A11yList.containsOwn(withShort)) { "containsOwn short form failed" }

    // Spaces & empty entries are cleaned up
    val messy = "  $other1 : : ${A11yList.OWN_SHORT} "
    check(A11yList.containsOwn(messy)) { "containsOwn messy failed" }
    check(A11yList.withOwn(messy) == "$other1:${A11yList.OWN_SHORT}") { "cleanup failed" }

    // withoutOwn removes only our own component
    check(A11yList.withoutOwn(merged) == "$other1:$other2Short") { "withoutOwn failed" }
    check(A11yList.withoutOwn(A11yList.OWN_FULL) == "") { "withoutOwn single failed" }

    // normalize
    check(A11yList.normalize(A11yList.OWN_SHORT) == A11yList.OWN_FULL) { "normalize failed" }
    check(A11yList.normalize(other1) == other1) { "normalize full failed" }

    println("A11yList: ALL PASS")
}
