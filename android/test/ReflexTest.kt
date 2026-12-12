package com.rekanbridge.app

/** Host test for the popup reflex (PROTOCOL-V2 §4). Fixture labels/texts
 * simulate Indonesian app popups on purpose: they test the multilingual
 * detection lists, so they stay Indonesian; English labels are covered too. */
fun main() {
    var failures = 0
    fun check(name: String, cond: Boolean) {
        println((if (cond) "PASS" else "FAIL") + "  " + name)
        if (!cond) failures++
    }

    fun node(
        text: String = "", desc: String = "", clickable: Boolean = true,
        enabled: Boolean = true, cls: String = "android.widget.Button"
    ) = NodeData(text, desc, "", cls, "", 0, 0, 200, 80, clickable, false, false,
        false, false, false, false, false, enabled, false, true)

    fun textNode(text: String) = node(text = text, clickable = false, cls = "android.widget.TextView")

    // Direct patterns (Indonesian + English labels)
    for (label in listOf("Lewati", "Skip", "Nanti saja", "Lain kali", "Saya mengerti", "Mengerti", "Tutup", "skip", "  Lewati  ", "Not now", "Later", "Maybe later", "No thanks", "I understand", "Got it", "Close", "Dismiss")) {
        val d = Reflex.decide(listOf(textNode("Selamat datang di aplikasi"), node(text = label)), "com.example.app")
        check("pattern '$label' closed", d is Reflex.Decision.Close)
    }

    // A non-clickable button is not closed
    val dNotClickable = Reflex.decide(listOf(node(text = "Lewati", clickable = false)), "com.example.app")
    check("Lewati not clickable: not closed", dNotClickable is Reflex.Decision.None)

    // A disabled button is not closed
    val dDisabled = Reflex.decide(listOf(node(text = "Skip", enabled = false)), "com.example.app")
    check("Skip disabled: not closed", dDisabled is Reflex.Decision.None)

    // Similar but not exact text is not closed (no guessing)
    val dSimilar = Reflex.decide(listOf(node(text = "Lewati semua iklan")), "com.example.app")
    check("'Lewati semua iklan' is not an exact pattern: not closed", dSimilar is Reflex.Decision.None)

    // OK with informational text -> close
    val dOk = Reflex.decide(
        listOf(
            textNode("Aplikasi telah diperbarui ke versi terbaru dengan perbaikan stabilitas."),
            node(text = "OK")
        ), "com.example.app"
    )
    check("OK + informational text: closed", dOk is Reflex.Decision.Close)

    // OK without informational text -> not closed
    val dOkBare = Reflex.decide(listOf(node(text = "OK")), "com.example.app")
    check("bare OK: not closed", dOkBare is Reflex.Decision.None)

    // OK on a transaction dialog (sensitive text) -> not closed
    val dOkTx = Reflex.decide(
        listOf(
            textNode("Konfirmasi pembayaran sebesar Rp50.000 ke merchant ini?"),
            node(text = "OK"),
            node(text = "Batal")
        ), "com.example.app"
    )
    check("OK transaction dialog: not closed", dOkTx is Reflex.Decision.None)

    // Android permission dialog: never auto-closed
    val dPerm = Reflex.decide(
        listOf(
            textNode("Izinkan aplikasi mengakses kamera?"),
            node(text = "Izinkan"),
            node(text = "Jangan izinkan"),
            node(text = "Tutup")
        ), "com.android.permissioncontroller"
    )
    check("permission dialog: Permission, not closed", dPerm is Reflex.Decision.Permission)
    check(
        "Google permission controller package",
        Reflex.isPermissionPackage("com.google.android.permissioncontroller")
    )
    check("ordinary package is not permission", !Reflex.isPermissionPackage("com.google.android.keep"))

    // Unknown popup: None (the waiting step continues, no guessing)
    val dUnknown = Reflex.decide(
        listOf(textNode("Diskon 50% hari ini saja!"), node(text = "Beli sekarang"), node(text = "Lihat")),
        "com.example.shop"
    )
    check("unknown popup: None", dUnknown is Reflex.Decision.None)

    // desc is used when text is empty
    val dDesc = Reflex.decide(listOf(node(desc = "Skip")), "com.example.app")
    check("pattern via desc closed", dDesc is Reflex.Decision.Close)

    println(if (failures == 0) "Reflex: ALL PASS" else "Reflex: $failures FAIL")
    if (failures > 0) kotlin.system.exitProcess(1)
}
