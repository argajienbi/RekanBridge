package com.rekanbridge.app

/** Host test for the shell deny list, timeout bounds, and output truncation. */
fun main() {
    // Reasonable commands pass through to confirmation
    check(ShellGuard.denyReason("dumpsys battery") == null) { "dumpsys battery must pass" }
    check(ShellGuard.denyReason("input tap 100 200") == null) { "input tap must pass" }
    check(ShellGuard.denyReason("pm list packages | grep whatsapp") == null) { "pm list must pass" }
    check(ShellGuard.denyReason("settings get secure android_id") == null) { "settings get must pass" }
    check(ShellGuard.denyReason("ls /sdcard/Download") == null) { "ls sdcard must pass" }

    // Credentials are denied
    check(ShellGuard.denyReason("cat /data/data/com.rekanbridge.app/shared_prefs/rekanbridge.xml") != null) { "shared_prefs must be denied" }
    check(ShellGuard.denyReason("cat keystore.properties") != null) { "keystore must be denied" }
    check(ShellGuard.denyReason("ls /sdcard/backup.jks") != null) { ".jks must be denied" }
    check(ShellGuard.denyReason("dumpsys activity | grep token") != null) { "token must be denied" }

    // Other apps' private data is denied
    check(ShellGuard.denyReason("ls /data/data/com.whatsapp/databases") != null) { "other app data must be denied" }
    check(ShellGuard.denyReason("cat /data/user/0/com.bca/files/x") != null) { "other app user data must be denied" }

    // Destructive commands are denied
    check(ShellGuard.denyReason("rm -rf /") != null) { "rm -rf / must be denied" }
    check(ShellGuard.denyReason("reboot") != null) { "reboot must be denied" }
    check(ShellGuard.denyReason("pm uninstall com.example") != null) { "pm uninstall must be denied" }
    check(ShellGuard.denyReason("settings put secure enabled_accessibility_services x") != null) { "tampering with the a11y list must be denied" }

    // Bidi/control characters are denied
    check(ShellGuard.denyReason("echo hi\u202Erm") != null) { "bidi must be denied" }
    check(ShellGuard.denyReason("echo a\nrm x") != null) { "control newline must be denied" }

    // Empty & too long
    check(ShellGuard.denyReason("   ") != null) { "empty must be denied" }
    check(ShellGuard.denyReason("echo " + "a".repeat(3000)) != null) { "too long must be denied" }

    // Timeout
    check(ShellGuard.clampTimeout(0) == 30) { "timeout default failed" }
    check(ShellGuard.clampTimeout(-5) == 30) { "timeout negative failed" }
    check(ShellGuard.clampTimeout(10) == 10) { "timeout 10 failed" }
    check(ShellGuard.clampTimeout(999) == 60) { "timeout max failed" }

    // Output truncation
    val short = "hello world"
    val (t1, f1) = ShellGuard.truncateOutput(short, 1024)
    check(t1 == short && !f1) { "short output must not be truncated" }
    val long = "a".repeat(5000)
    val (t2, f2) = ShellGuard.truncateOutput(long, 1024)
    check(f2 && t2.toByteArray(Charsets.UTF_8).size <= 1024) { "long output must be truncated to <=1024 bytes" }
    // Multibyte at the boundary does not produce badly broken characters (stays valid UTF-8)
    val multi = "é".repeat(2000) // 2 bytes per character
    val (t3, f3) = ShellGuard.truncateOutput(multi, 1023)
    check(f3 && t3.toByteArray(Charsets.UTF_8).size <= 1023) { "multibyte must be truncated cleanly" }
    check(t3.all { it == 'é' }) { "multibyte must not produce replacement characters" }

    println("ShellGuard: ALL PASS")
}
