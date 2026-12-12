package com.rekanbridge.app

/** Host test for refs + delta (PROTOCOL-V2 §2): fingerprints, pruning, add/del/mod delta, stable refs.
 * Node texts simulate an Indonesian app screen (fixture) and stay as-is. */
fun main() {
    var failures = 0
    fun check(name: String, cond: Boolean) {
        println((if (cond) "PASS" else "FAIL") + "  " + name)
        if (!cond) failures++
    }

    fun node(
        text: String = "", desc: String = "", id: String = "",
        cls: String = "android.widget.Button",
        l: Int = 0, t: Int = 0, r: Int = 200, b: Int = 80,
        clickable: Boolean = true, editable: Boolean = false, scrollable: Boolean = false,
        checkable: Boolean = false, longClickable: Boolean = false, password: Boolean = false,
        checked: Boolean = false, focused: Boolean = false, enabled: Boolean = true,
        selected: Boolean = false, visible: Boolean = true, hint: String = ""
    ) = NodeData(text, desc, id, cls, hint, l, t, r, b, clickable, editable, scrollable,
        checkable, longClickable, password, checked, focused, enabled, selected, visible)

    val W = 720
    val H = 1280

    // kindOf
    check("kind Button->btn", RefLogic.kindOf(node(cls = "android.widget.Button")) == "btn")
    check("kind EditText->edit", RefLogic.kindOf(node(cls = "android.widget.EditText")) == "edit")
    check("kind editable->edit", RefLogic.kindOf(node(cls = "android.view.View", editable = true)) == "edit")
    check("kind ImageView->img", RefLogic.kindOf(node(cls = "android.widget.ImageView")) == "img")
    check("kind CheckBox->chk", RefLogic.kindOf(node(cls = "android.widget.CheckBox")) == "chk")
    check("kind Switch->sw", RefLogic.kindOf(node(cls = "android.widget.Switch")) == "sw")
    check("kind RecyclerView->list", RefLogic.kindOf(node(cls = "androidx.recyclerview.widget.RecyclerView")) == "list")
    check("kind WebView->web", RefLogic.kindOf(node(cls = "android.webkit.WebView")) == "web")
    check("kind TextView->text", RefLogic.kindOf(node(cls = "android.widget.TextView")) == "text")
    check("kind View->view", RefLogic.kindOf(node(cls = "android.view.View")) == "view")
    check("kind foreign->other", RefLogic.kindOf(node(cls = "com.example.Widget")) == "other")

    // flagsOf
    check(
        "flags combined",
        RefLogic.flagsOf(node(clickable = true, password = true, checked = true, enabled = false)) == "click pw checked disabled"
    )
    check("flags empty", RefLogic.flagsOf(node(clickable = false)) == "")

    // Fingerprint: k|label|quadrant; small move within the same quadrant -> same
    val fp1 = RefLogic.fingerprintOf(node(text = "Buat catatan", l = 10, t = 100))
    val fp2 = RefLogic.fingerprintOf(node(text = "Buat catatan", l = 30, t = 110))
    check("fingerprint stable within quadrant", fp1 == fp2)
    val fp3 = RefLogic.fingerprintOf(node(text = "Buat catatan", l = 400, t = 100))
    check("fingerprint different quadrant", fp1 != fp3)
    val fpDesc = RefLogic.fingerprintOf(node(desc = "Cari", l = 10, t = 100))
    check("fingerprint uses desc when text empty", fpDesc.contains("|Cari|"))
    val fpId = RefLogic.fingerprintOf(node(id = "com.x:id/btn", l = 10, t = 100))
    check("fingerprint uses id when text/desc empty", fpId.contains("|com.x:id/btn|"))

    // Pruning
    val nodes = listOf(
        node(text = "Judul", cls = "android.widget.TextView", clickable = false, l = 0, t = 0, r = 720, b = 60),
        node(cls = "android.view.ViewGroup", clickable = false, l = 0, t = 0, r = 720, b = 1280), // no label, not interactive -> dropped
        node(text = "Di luar layar", cls = "android.widget.TextView", clickable = false, l = 0, t = 2000, r = 720, b = 2060), // dropped
        node(text = "Nol ukuran", cls = "android.widget.TextView", clickable = false, l = 10, t = 10, r = 10, b = 10), // dropped
        node(text = "Tombol", l = 0, t = 100, r = 200, b = 180),
        node(cls = "android.widget.EditText", editable = true, clickable = false, l = 0, t = 200, r = 720, b = 280)
    )
    val pruned = RefLogic.prune(nodes, W, H)
    check("prune: 3 of 6 survive", pruned.size == 3)
    check("prune: DFS order", pruned.map { it.text } == listOf("Judul", "Tombol", ""))
    val many = (1..200).map { node(text = "N$it", t = it * 5, b = it * 5 + 4) }
    check("prune: max 120", RefLogic.prune(many, W, H).size == 120)

    // First snap: full refs, empty delta, seq increases
    val s1 = RefEngine.snap(nodes, W, H, full = false)
    check("snap1: full refs", s1.refsToSend.size == 3 && s1.delta.add.isEmpty() && s1.delta.del.isEmpty())
    check("snap1: seq 1", s1.seq == 1L)
    val refButton = s1.all.first { it.t == "Tombol" }.ref
    val refTitle = s1.all.first { it.t == "Judul" }.ref

    // Second identical snap: empty delta, empty refs, stable refs
    val s2 = RefEngine.snap(nodes, W, H, full = false)
    check("snap2 identical: empty delta", s2.refsToSend.isEmpty() && s2.delta.add.isEmpty() && s2.delta.del.isEmpty() && s2.delta.mod.isEmpty())
    check("snap2: seq increases", s2.seq == 2L)

    // Third snap: button text changes (new fingerprint -> add+del), title bounds shift (mod),
    // EditText disappears (del), a new button appears (add)
    val nodes3 = listOf(
        node(text = "Judul", cls = "android.widget.TextView", clickable = false, l = 0, t = 4, r = 720, b = 64),
        node(text = "Tombol Baru", l = 0, t = 100, r = 200, b = 180),
        node(text = "Simpan", l = 0, t = 300, r = 200, b = 380)
    )
    val s3 = RefEngine.snap(nodes3, W, H, full = false)
    check("snap3: empty refs (delta mode)", s3.refsToSend.isEmpty())
    check("snap3: add 2", s3.delta.add.size == 2)
    check("snap3: del 2 (old button + edit)", s3.delta.del.size == 2 && refButton in s3.delta.del)
    check("snap3: mod 1 (title shifted)", s3.delta.mod.size == 1 && s3.delta.mod[0].ref == refTitle)
    val refSave = s3.all.first { it.t == "Simpan" }.ref
    check("new ref monotonically larger", refSave.removePrefix("e").toInt() > refButton.removePrefix("e").toInt())

    // full=true: all refs, empty delta, old refs not reused for other fingerprints
    val s4 = RefEngine.snap(nodes, W, H, full = true)
    check("snap full: full refs", s4.refsToSend.size == 3)
    check("snap full: empty delta", s4.delta.add.isEmpty() && s4.delta.del.isEmpty() && s4.delta.mod.isEmpty())
    check("old button ref returns (same fingerprint)", s4.all.first { it.t == "Tombol" }.ref == refButton)

    // resetBaseline (new connect): next snap has full refs again
    RefEngine.resetBaseline()
    val s5 = RefEngine.snap(nodes, W, H, full = false)
    check("after baseline reset: full refs", s5.refsToSend.size == 3)

    // Fingerprint resolution in the current tree
    val fpButton = RefEngine.fingerprintOf(refButton)!!
    check("resolution: found in same tree", RefEngine.indexOfFingerprint(nodes, fpButton) == 4)
    check("resolution: not found in other tree", RefEngine.indexOfFingerprint(nodes3, fpButton) == -1)
    check("entryOf known", RefEngine.entryOf(refButton)?.t == "Tombol")
    check("fingerprintOf foreign ref is null", RefEngine.fingerprintOf("e9999") == null)

    // mod because a flag changed (checked)
    val a = listOf(node(text = "Setuju", cls = "android.widget.CheckBox", checkable = true, checked = false))
    val sa = RefEngine.snap(a, W, H, full = true)
    val b = listOf(node(text = "Setuju", cls = "android.widget.CheckBox", checkable = true, checked = true))
    val sb = RefEngine.snap(b, W, H, full = false)
    check("mod because checked flag changed", sb.delta.mod.size == 1 && sb.delta.mod[0].ref == sa.all[0].ref)

    // Duplicate fingerprint in one snap: only one ref
    val dup = listOf(
        node(text = "OK", l = 10, t = 10, r = 100, b = 60),
        node(text = "OK", l = 20, t = 20, r = 110, b = 70)
    )
    val sd = RefEngine.snap(dup, W, H, full = true)
    check("duplicate fingerprint -> 1 ref", sd.all.size == 1)

    // v0.3.1: range node (slider) survives pruning, kind seek, rng carried, mod when value changes
    val slider = NodeData(
        text = "", desc = "Bass", id = "com.x:id/bass", cls = "android.widget.SeekBar",
        hint = "", l = 40, t = 300, r = 680, b = 360,
        clickable = false, editable = false, scrollable = false,
        checkable = false, longClickable = false, password = false,
        checked = false, focused = false, enabled = true, selected = false, visible = true,
        range = RangeData(-15.0, 15.0, 3.0)
    )
    check("seek: kind seek", RefLogic.kindOf(slider) == "seek")
    check("seek: range flag", RefLogic.flagsOf(slider).contains("range"))
    check("seek: survives pruning even when not clickable", RefLogic.prune(listOf(slider), W, H).size == 1)
    check("seek: set_range verb", "set_range" in ActionsTable.verbsFor(slider))
    val sliderMoved = slider.copy(range = RangeData(-15.0, 15.0, 9.0))
    val seekSnap1 = RefEngine.snap(listOf(slider), W, H, full = true)
    check("seek: rng on ref", seekSnap1.all[0].rng == RangeData(-15.0, 15.0, 3.0))
    check("seek: rng in v3 map", (SnapShape.refMapV3(seekSnap1.all[0])["rng"] as? Map<*, *>)?.get("cur") == 3.0)
    check("seek: rng in v2 map", SnapShape.refMapV2(seekSnap1.all[0]).containsKey("rng"))
    check("seek: no rng when not a range", !SnapShape.refMapV3(seekSnap1.all[0].copy(rng = null)).containsKey("rng"))
    val seekSnap2 = RefEngine.snap(listOf(sliderMoved), W, H, full = false)
    check("seek: value changes -> mod", seekSnap2.delta.mod.size == 1 && seekSnap2.delta.mod[0].rng?.cur == 9.0)
    RefEngine.resetBaseline()

    println(if (failures == 0) "Refs: ALL PASS" else "Refs: $failures FAIL")
    if (failures > 0) kotlin.system.exitProcess(1)
}
