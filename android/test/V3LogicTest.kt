package com.rekanbridge.app

/**
 * Host test for the v3 logic (PROTOCOL-V3.md): stable sids, exact/fuzzy fp,
 * guards, loop detector, text verifier, skills (gate + locator),
 * shortcut registry, binder translator, template matching, CBOR codec,
 * v2 vs v3 snap shapes, v3 reflex. Fixture texts simulate Indonesian app
 * screens/dialogs and stay as-is.
 */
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
        selected: Boolean = false, visible: Boolean = true, hint: String = "",
        focusable: Boolean = false, ancestors: List<String> = emptyList()
    ) = NodeData(text, desc, id, cls, hint, l, t, r, b, clickable, editable, scrollable,
        checkable, longClickable, password, checked, focused, enabled, selected, visible,
        focusable, ancestors)

    // ---------- stable sid across frames & resolutions ----------
    val W = 720
    val H = 1280
    val n1 = node(text = "Buat catatan", id = "com.keep:id/fab", l = 540, t = 1100, r = 680, b = 1240, ancestors = listOf("view", "view"))
    val n2 = node(text = "Buat catatan", id = "com.keep:id/fab", l = 545, t = 1105, r = 685, b = 1245, ancestors = listOf("view", "view"))
    check("sid stable under small move", SidLogic.sidOfNode(n1, W, H) == SidLogic.sidOfNode(n2, W, H))
    check("sid 8 hex", SidLogic.sidOfNode(n1, W, H).matches(Regex("^[0-9a-f]{8}$")))
    // Different resolution, same relative position -> same quadrant -> same sid.
    val n3 = node(text = "Buat catatan", id = "com.keep:id/fab", l = 810, t = 1650, r = 1020, b = 1860, ancestors = listOf("view", "view"))
    check("sid stable across resolutions (same relative)", SidLogic.sidOfNode(n1, W, H) == SidLogic.sidOfNode(n3, 1080, 1920))
    val n4 = node(text = "Hapus catatan", id = "com.keep:id/fab", l = 540, t = 1100, r = 680, b = 1240, ancestors = listOf("view", "view"))
    check("sid differs by label", SidLogic.sidOfNode(n1, W, H) != SidLogic.sidOfNode(n4, W, H))
    check("label_norm compact", SidLogic.labelNorm("  Buat   CATATAN  ") == "buat catatan")
    check("ancestor_sig empty -> -", SidLogic.ancestorSig(emptyList()) == "-")
    check("ancestor_sig 3 ancestors", SidLogic.ancestorSig(listOf("a", "b", "c", "d")) == "a/b/c")

    // ---------- fp exact/fuzzy ----------
    val entries1 = RefEngine.assign(listOf(n1, node(text = "Judul", cls = "android.widget.TextView", clickable = false, l = 0, t = 0, r = 720, b = 60)), W, H)
    val fp1 = ScreenFp.exact("com.keep", entries1)
    check("fp 16 hex", fp1.matches(Regex("^[0-9a-f]{16}$")))
    val entries2 = RefEngine.assign(listOf(n2, node(text = "Judul", cls = "android.widget.TextView", clickable = false, l = 0, t = 0, r = 720, b = 60)), W, H)
    check("fp exact stable for same frame", ScreenFp.exact("com.keep", entries2) == fp1)
    check("fp exact differs by package", ScreenFp.exact("com.lain", entries1) != fp1)
    val sids10 = (1..10).map { "sid$it" }.toSet()
    val sids9 = (1..9).map { "sid$it" }.toSet()
    check("jaccard 9/10 = 0.9", Math.abs(ScreenFp.jaccard(sids10, sids9) - 0.9) < 1e-9)
    check("fuzzy >=0.9 matches", ScreenFp.fuzzyMatch("com.keep", sids10, "com.keep", sids9))
    check("fuzzy different package does not match", !ScreenFp.fuzzyMatch("com.keep", sids10, "com.lain", sids10))
    val sids5 = (1..5).map { "sid$it" }.toSet()
    check("fuzzy <0.9 does not match", !ScreenFp.fuzzyMatch("com.keep", sids10, "com.keep", sids5))

    // ---------- Guard ----------
    val state = ScreenState.of("com.keep", entries1)
    check("guard fp passes", GuardEval.eval(GuardSpec.Fp(state.fp), state))
    check("guard fp fails", !GuardEval.eval(GuardSpec.Fp("0000000000000000"), state))
    check("guard fp_fuzzy passes", GuardEval.eval(GuardSpec.FpFuzzy(state.sids.toList(), 0.9), state))
    check("guard text passes", GuardEval.eval(GuardSpec.Text("catatan"), state))
    check("guard text fails", !GuardEval.eval(GuardSpec.Text("tidak ada"), state))
    check("guard absent_text passes", GuardEval.eval(GuardSpec.AbsentText("tidak ada"), state))
    check("guard absent_text fails", !GuardEval.eval(GuardSpec.AbsentText("Judul"), state))
    check("guard sid passes", GuardEval.eval(GuardSpec.Sid(entries1[0].sid), state))
    check("guard sid fails", !GuardEval.eval(GuardSpec.Sid("deadbeef"), state))
    check("guard ref passes", GuardEval.eval(GuardSpec.Ref(entries1[0].ref), state))
    check("guard pkg passes", GuardEval.eval(GuardSpec.Pkg("com.keep"), state))
    check("guard pkg fails", !GuardEval.eval(GuardSpec.Pkg("com.lain"), state))
    check("guard parse fp", GuardEval.parse(mapOf("fp" to "abc")) is GuardSpec.Fp)
    check("guard parse two keys rejected", GuardEval.parse(mapOf("fp" to "a", "text" to "b")) == null)
    check("guard parse foreign key rejected", GuardEval.parse(mapOf("xyz" to "a")) == null)
    check(
        "guard parse fp_fuzzy",
        GuardEval.parse(mapOf("fp_fuzzy" to mapOf("sids" to listOf("a", "b"), "min" to 0.9))) is GuardSpec.FpFuzzy
    )

    // ---------- Loop detector ----------
    val det = LoopDetector()
    check("loop: first is not stuck", !det.record("fpAAAA", "tap_text:Simpan"))
    check("loop: same pair second time is stuck", det.record("fpAAAA", "tap_text:Simpan"))
    check("loop: different action is not stuck", !det.record("fpAAAA", "tap_text:Batal"))
    check("loop: history <=10", det.history().size <= 10)
    val det2 = LoopDetector()
    repeat(15) { det2.record("fp$it", "act:$it") }
    check("loop: history trimmed to 10", det2.history().size == 10)

    // ---------- Text verifier ----------
    check("verify: contains passes", TextVerify.verify("halo", "halo dunia", false))
    check("verify: exact match empty field passes", TextVerify.verify("halo", "halo", true))
    check("verify: empty fails", !TextVerify.verify("halo", "", true))
    check("verify: different fails", !TextVerify.verify("halo", "selamat pagi", false))
    check("verify: whitespace collapsed", TextVerify.verify("halo dunia", "halo   dunia", false))

    // ---------- Skill: gate + locator ----------
    val skillState = ScreenState.of("com.keep", entries1)
    check(
        "skill gate exact",
        SkillLogic.gate("com.keep", skillState.fp, skillState.sids.toList(), skillState) == SkillLogic.Gate.EXACT
    )
    val manyEntries = RefEngine.assign((1..20).map { node(text = "Item $it", t = it * 50, b = it * 50 + 40) }, W, H)
    val manyState = ScreenState.of("com.keep", manyEntries)
    val preSids19 = manyState.sids.toList().drop(1) // 19/20 = 0.95
    check(
        "skill gate fuzzy",
        SkillLogic.gate("com.keep", "0000000000000000", preSids19, manyState) == SkillLogic.Gate.FUZZY
    )
    check(
        "skill gate mismatch fp",
        SkillLogic.gate("com.keep", "0000000000000000", listOf("zzzz"), manyState) == SkillLogic.Gate.MISMATCH
    )
    check(
        "skill gate mismatch package",
        SkillLogic.gate("com.lain", manyState.fp, manyState.sids.toList(), manyState) == SkillLogic.Gate.MISMATCH
    )

    val target = manyEntries[5]
    val locSid = SkillLocator(sid = target.sid, resId = "salah", text = "salah")
    check("locator: sid wins", SkillLogic.resolve(locSid, manyEntries, false).entry?.sid == target.sid)
    check("locator: via sid", SkillLogic.resolve(locSid, manyEntries, false).via == "sid")
    val locText = SkillLocator(text = "Item 7")
    check("locator: text", SkillLogic.resolve(locText, manyEntries, false).entry?.t == "Item 7")
    val locDesc = SkillLocator(desc = "tidak ada")
    check("locator: desc not found", SkillLogic.resolve(locDesc, manyEntries, false).entry == null)
    val locBounds = SkillLocator(b = listOf(10, 20, 110, 60))
    check("locator: bounds_hint fuzzy only", SkillLogic.resolve(locBounds, manyEntries, false).boundsHint == null)
    check("locator: bounds_hint fuzzy ok", SkillLogic.resolve(locBounds, manyEntries, true).boundsHint == listOf(10, 20, 110, 60))
    val locResText = SkillLocator(resId = "com.x:id/a", text = "Item 3")
    val withId = RefEngine.assign(listOf(node(text = "Item 3", id = "com.x:id/a", t = 100, b = 140), node(text = "Item 3", id = "com.x:id/b", t = 200, b = 240)), W, H)
    check("locator: res_id+text", SkillLogic.resolve(locResText, withId, false).entry?.id == "com.x:id/a")
    check("placeholder substitution", SkillLogic.substitute("Halo {{nama}}", mapOf("nama" to "Budi")) == "Halo Budi")
    check("placeholder unfilled", SkillLogic.missingParams("{{a}} {{b}}") == listOf("a", "b"))

    // ---------- Shortcut registry ----------
    check("shortcut: 20 names", ShortcutRegistry.NAMES.size == 20)
    for (n in ShortcutRegistry.NAMES) check("shortcut known: $n", ShortcutRegistry.isKnown(n))
    check("unknown shortcut rejected", !ShortcutRegistry.isKnown("telepon_paksa"))
    check("shortcut dial needs number", ShortcutRegistry.validate("dial", emptyMap()) != null)
    check("shortcut dial ok", ShortcutRegistry.validate("dial", mapOf("number" to "0812")) == null)
    check("shortcut web http rejected", ShortcutRegistry.validate("web", mapOf("url" to "http://x.id")) != null)
    check("shortcut web https ok", ShortcutRegistry.validate("web", mapOf("url" to "https://x.id")) == null)
    check("shortcut alarm valid hour", ShortcutRegistry.validate("alarm", mapOf("hour" to 7, "minute" to 30)) == null)
    check("shortcut alarm hour 25 rejected", ShortcutRegistry.validate("alarm", mapOf("hour" to 25, "minute" to 0)) != null)
    check("shortcut alarm skip_ui needs confirmation", ShortcutRegistry.needsConfirm("alarm", mapOf("skip_ui" to true)))
    check("shortcut alarm without skip_ui is free", !ShortcutRegistry.needsConfirm("alarm", emptyMap()))
    check("shortcut timer 0 rejected", ShortcutRegistry.validate("timer", mapOf("seconds" to 0)) != null)

    // ---------- Binder ----------
    check("binder: 10 recipes", BinderRecipes.RECIPES.size == 10)
    val put = BinderRecipes.translate("settings_put", mapOf("ns" to "global", "key" to "animator_duration_scale", "value" to "0.5"))
    check("binder settings_put", put is BinderRecipes.Result.Shell && put.cmd == "settings put global animator_duration_scale 0.5")
    val putQuote = BinderRecipes.translate("settings_put", mapOf("ns" to "system", "key" to "k", "value" to "a b'c"))
    check("binder value quoted safely", putQuote is BinderRecipes.Result.Shell && putQuote.cmd == "settings put system k 'a b'\\''c'")
    check(
        "binder enabled_accessibility_services rejected",
        BinderRecipes.translate("settings_put", mapOf("ns" to "secure", "key" to "enabled_accessibility_services", "value" to "x")) is BinderRecipes.Result.Denied
    )
    check(
        "binder credential key rejected",
        BinderRecipes.translate("settings_put", mapOf("ns" to "global", "key" to "api_token", "value" to "x")) is BinderRecipes.Result.Denied
    )
    check(
        "binder foreign ns rejected",
        BinderRecipes.translate("settings_put", mapOf("ns" to "lain", "key" to "k", "value" to "v")) is BinderRecipes.Result.Denied
    )
    check(
        "binder malicious key characters rejected",
        BinderRecipes.translate("settings_put", mapOf("ns" to "global", "key" to "k;rm", "value" to "v")) is BinderRecipes.Result.Denied
    )
    check(
        "binder control value rejected",
        BinderRecipes.translate("settings_put", mapOf("ns" to "global", "key" to "k", "value" to "a\nb")) is BinderRecipes.Result.Denied
    )
    val grant = BinderRecipes.translate("perm_grant", mapOf("pkg" to "com.example.app", "perm" to "android.permission.CAMERA"))
    check("binder perm_grant", grant is BinderRecipes.Result.Shell && grant.cmd == "pm grant com.example.app android.permission.CAMERA")
    check(
        "binder malicious pkg rejected",
        BinderRecipes.translate("app_stop", mapOf("pkg" to "com.x; reboot")) is BinderRecipes.Result.Denied
    )
    val wifi = BinderRecipes.translate("wifi", mapOf("on" to true))
    check("binder wifi on", wifi is BinderRecipes.Result.Shell && wifi.cmd == "svc wifi enable")
    check("binder pm clear is not a recipe", BinderRecipes.translate("pm_clear", mapOf("pkg" to "com.x")) is BinderRecipes.Result.Denied)
    check("binder pm uninstall is not a recipe", !BinderRecipes.isKnown("pm_uninstall"))
    check("binder clipboard_set", BinderRecipes.translate("clipboard_set", mapOf("text" to "halo")) is BinderRecipes.Result.ClipboardSet)
    check("binder clipboard_get", BinderRecipes.translate("clipboard_get", emptyMap()) is BinderRecipes.Result.ClipboardGet)
    // ShellGuard still denies destructive translation results (second layer).
    check("shellguard denies pm clear", ShellGuard.denyReason("pm clear com.x") != null)

    // ---------- Template matching ----------
    val imgW = 360
    val imgH = 640
    val img = IntArray(imgW * imgH) { 30 }
    val tplW = 40
    val tplH = 40
    val tpl = IntArray(tplW * tplH) { i -> ((i % tplW) * 5 + (i / tplW) * 3) % 256 }
    val px = 120
    val py = 300
    for (y in 0 until tplH) for (x in 0 until tplW) img[(py + y) * imgW + (px + x)] = tpl[y * tplW + x]
    val found = TemplateMatch.find(img, imgW, imgH, tpl, tplW, tplH)
    check("template found", found.found && found.score >= 0.80)
    check("template position correct", Math.abs(found.l - px) <= 4 && Math.abs(found.t - py) <= 4)
    val imgBlank = IntArray(imgW * imgH) { 200 }
    val notFound = TemplateMatch.find(imgBlank, imgW, imgH, tpl, tplW, tplH)
    check("template not found on plain screen", !notFound.found)
    val (ds, dw, dh) = TemplateMatch.downscale(img, imgW, imgH, 180)
    check("downscale 180", dw == 180 && dh == 320 && ds.size == 180 * 320)

    // ---------- CBOR ----------
    val iv = ByteArray(12) { it.toByte() }
    val ct = ByteArray(64) { (it * 7 % 256).toByte() }
    val envBytes = CborEnvelope.encode("result", "cmd-123", iv, ct)
    val env = CborEnvelope.decode(envBytes)
    check("cbor envelope round-trip", env != null && env.kind == "result" && env.cmdId == "cmd-123" && env.iv.contentEquals(iv) && env.ct.contentEquals(ct))
    val nested = mapOf<String, Any?>(
        "kind" to "event", "n" to 42L, "neg" to -7L, "ok" to true, "no" to false, "nil" to null,
        "arr" to listOf("a", 1L, ByteArray(3) { 9 }),
        "obj" to mapOf("x" to "y")
    )
    val decoded = Cbor.decode(Cbor.encode(nested)) as Map<*, *>
    check("cbor int", decoded["n"] == 42L && decoded["neg"] == -7L)
    check("cbor bool/null", decoded["ok"] == true && decoded["no"] == false && decoded["nil"] == null)
    check("cbor array+bytes", (decoded["arr"] as List<*>)[2] is ByteArray)
    check("cbor nested map", (decoded["obj"] as Map<*, *>)["x"] == "y")
    check("cbor envelope foreign kind rejected", CborEnvelope.decode(Cbor.encode(mapOf("kind" to "jahat", "cmd_id" to "c", "iv" to iv, "ct" to ct))) == null)
    check("cbor envelope wrong iv size rejected", CborEnvelope.decode(Cbor.encode(mapOf("kind" to "cmd", "cmd_id" to "c", "iv" to ByteArray(3), "ct" to ct))) == null)
    check("cbor garbage rejected", CborEnvelope.decode(byteArrayOf(0xFF.toByte(), 0x01)) == null)
    check("cbor bytes smaller than JSON b64", envBytes.size < (ct.size * 4 / 3 + 60))

    // ---------- v2 vs v3 snap shapes ----------
    val snapNodes = listOf(
        node(text = "Satu", t = 0, b = 50),
        node(text = "Dua", t = 100, b = 150),
        node(text = "Sandi", cls = "android.widget.EditText", editable = true, password = true, clickable = false, t = 200, b = 250)
    )
    RefEngine.resetBaseline()
    val sv1 = RefEngine.snap(snapNodes, W, H, full = true)
    val v2refs = sv1.refsToSend.map { SnapShape.refMapV2(it) }
    check("snap v2: no sid", v2refs.none { it.containsKey("sid") })
    val v3refs = sv1.refsToSend.map { SnapShape.refMapV3(it) }
    check("snap v3: has sid", v3refs.all { (it["sid"] as String).matches(Regex("^[0-9a-f]{8}$")) })
    val snapNodes2 = listOf(node(text = "Satu", t = 0, b = 50), node(text = "Tiga", t = 300, b = 350))
    val sv2 = RefEngine.snap(snapNodes2, W, H, full = false)
    val dV2 = SnapShape.deltaMapV2(sv2.delta)
    val delV2 = dV2["del"] as List<*>
    check("delta v2: del strings", delV2.isNotEmpty() && delV2.all { it is String })
    val dV3 = SnapShape.deltaMapV3(sv2.delta)
    val delV3 = dV3["del"] as List<*>
    check("delta v3: del objects {r,sid}", delV3.isNotEmpty() && delV3.all { (it as Map<*, *>).containsKey("sid") })
    check("delta v2 add without sid", (dV2["add"] as List<*>).none { (it as Map<*, *>).containsKey("sid") })

    // ---------- Actions table ----------
    val actions = ActionsTable.build(sv1.all)
    val pwEntry = sv1.all.first { it.t == "Sandi" }
    check("actions: pw without set_text", actions.none { it["id"] == pwEntry.ref && it["verb"] == "set_text" })
    check("actions: tap present", actions.any { it["verb"] == "tap" })
    val editNode = node(cls = "android.widget.EditText", editable = true, clickable = false, focusable = true, longClickable = true, checkable = false)
    check("verbs edit: set_text+focus+long", ActionsTable.verbsFor(editNode) == listOf("long", "set_text", "focus"))
    val pwNode = node(cls = "android.widget.EditText", editable = true, password = true, clickable = false)
    check("verbs pw: without set_text", "set_text" !in ActionsTable.verbsFor(pwNode))

    // ---------- v3 reflex ----------
    fun textNode(t: String) = node(text = t, cls = "android.widget.TextView", clickable = false)
    val perm = Reflex3.classify(listOf(textNode("Izinkan kamera?"), node(text = "Izinkan")), "com.android.permissioncontroller")
    check("reflex3 permission", perm is Reflex3.Decision.Permission)
    val chooser = Reflex3.classify(listOf(textNode("Buka dengan"), node(text = "Chrome")), "android")
    check("reflex3 chooser android package", chooser is Reflex3.Decision.Chooser)
    val chooser2 = Reflex3.classify(listOf(textNode("Open with"), node(text = "Chrome")), "com.example")
    check("reflex3 chooser label", chooser2 is Reflex3.Decision.Chooser)
    val info = Reflex3.classify(listOf(textNode("Pembaruan selesai dipasang."), node(text = "Oke")), "com.example")
    check("reflex3 informative Oke dialog closed", info is Reflex3.Decision.Close)
    val tx = Reflex3.classify(listOf(textNode("Konfirmasi pembayaran Rp50.000?"), node(text = "Oke")), "com.example")
    check("reflex3 transaction dialog untouched", tx is Reflex3.Decision.None)
    val twoSafe = Reflex3.classify(listOf(textNode("Info"), node(text = "Oke"), node(text = "Baik")), "com.example")
    check("reflex3 two safe buttons: does not guess Oke/Baik", twoSafe is Reflex3.Decision.None)

    // ---------- Skill locator/guard substitution (CLI cross-fix) ----------
    val locSub = SkillLogic.substituteLocator(
        mapOf("sid" to "abcd1234", "text" to "{{judul}}", "desc" to "Catatan {{judul}}", "res_id" to "x:id/a"),
        mapOf("judul" to "Belanja")
    )
    check("locator substitution text", locSub["text"] == "Belanja")
    check("locator substitution desc", locSub["desc"] == "Catatan Belanja")
    check("locator sid unchanged", locSub["sid"] == "abcd1234")
    val locNoArgs = SkillLogic.substituteLocator(mapOf("text" to "{{judul}}"), emptyMap())
    check("locator without args unchanged", locNoArgs["text"] == "{{judul}}")
    val guardSub = SkillLogic.substituteGuard(mapOf("text" to "{{judul}}"), mapOf("judul" to "Belanja"))
    check("guard substitution text", guardSub["text"] == "Belanja")
    val guardFp = SkillLogic.substituteGuard(mapOf("fp" to "0123456789abcdef"), mapOf("judul" to "Belanja"))
    check("guard fp unchanged", guardFp["fp"] == "0123456789abcdef")

    println(if (failures == 0) "V3Logic: ALL PASS" else "V3Logic: $failures FAIL")
    if (failures > 0) kotlin.system.exitProcess(1)
}
