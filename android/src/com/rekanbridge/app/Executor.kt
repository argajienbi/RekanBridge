package com.rekanbridge.app

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Bundle
import android.os.PowerManager
import android.app.KeyguardManager
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

/**
 * Execution of one command from the relay. Every PROTOCOL.md security
 * check happens here before any action runs.
 */
object Executor {

    fun summaryOf(type: String, args: JSONObject): String = when (type) {
        "tap" -> "tap (${args.optInt("x")},${args.optInt("y")})"
        "long_press" -> "long_press (${args.optInt("x")},${args.optInt("y")})"
        "swipe" -> "swipe (${args.optInt("x1")},${args.optInt("y1")})->(${args.optInt("x2")},${args.optInt("y2")})"
        "tap_node" -> "tap_node text='${args.optString("text")}' desc='${args.optString("desc")}' id='${args.optString("id")}'"
        "set_text" -> "set_text ${args.optString("text").length} characters"
        "key" -> "key ${args.optString("action")}"
        "open_app" -> "open_app ${args.optString("pkg")}"
        "wait_text" -> "wait_text '${args.optString("text")}'"
        "shell" -> "shell: ${args.optString("cmd").take(120)}"
        "shell_tap" -> "shell_tap (${args.optInt("x")},${args.optInt("y")})"
        "shell_swipe" -> "shell_swipe (${args.optInt("x1")},${args.optInt("y1")})->(${args.optInt("x2")},${args.optInt("y2")})"
        "shell_key" -> "shell_key ${args.optString("action")}"
        "shell_shot" -> "shell_shot (screencap)"
        "shell_dump" -> "shell_dump (uiautomator)"
        "snap" -> "snap (refs+delta)"
        "tap_ref" -> "tap_ref ${args.optString("ref")}"
        "batch" -> "batch ${(args.optJSONArray("steps")?.length() ?: 0)} steps"
        "batch_cancel" -> "batch_cancel ${args.optString("target_id")}"
        "program" -> "program ${(args.optJSONArray("steps")?.length() ?: 0)} steps"
        "act" -> "act ${args.optString("id")} ${args.optString("verb", "tap")}"
        "set_range" -> "set_range ${args.optString("id").ifEmpty { args.optString("ref") }}=${args.optDouble("value", Double.NaN)}"
        "shortcut" -> "shortcut ${args.optString("name")}"
        "binder" -> "binder ${args.optString("recipe")}"
        "ocr" -> "ocr"
        "template" -> "template"
        "skill_list" -> "skill_list"
        "skill_put" -> "skill_put ${args.optJSONObject("skill")?.optString("name") ?: ""}"
        "skill_get" -> "skill_get ${args.optString("id")}"
        "skill_delete" -> "skill_delete ${args.optString("id")}"
        "skill_replay" -> "skill_replay ${args.optString("id")}"
        "trajectory_last" -> "trajectory_last"
        else -> type
    }

    fun execute(ctx: Context, cmd: JSONObject): JSONObject =
        execute(ctx, cmd, BatchEventSink { _, _ -> })

    fun execute(ctx: Context, cmd: JSONObject, events: BatchEventSink): JSONObject {
        val type = cmd.optString("type")
        val args = cmd.optJSONObject("args") ?: JSONObject()

        if (type == "status") return status(ctx)

        // Screen off/locked -> screen_off (checked before the session so the code is clear).
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!pm.isInteractive || km.isKeyguardLocked) {
            throw CmdException("screen_off", "Screen is off or locked")
        }
        if (!Session.active) {
            throw CmdException("session_inactive", "Control session is not active")
        }
        if (Session.idleExpired()) {
            Session.stop("idle 30 minutes")
            throw CmdException("session_inactive", "Session ended after 30 minutes idle")
        }

        if (type == "open_app") return openApp(ctx, args)

        if (type == "batch_cancel") {
            val targetId = args.optString("target_id")
            val wasActive = BatchControl.requestCancel(targetId)
            return JSONObject().put("cancelled", wasActive).put("target_id", targetId)
        }

        if (type == "batch") {
            return BatchEngine.execute(ctx, cmd.optString("id"), args, events)
        }

        // v3 §3: guarded program (batch_cancel cancels it too).
        if (type == "program") {
            return ProgramEngine.execute(ctx, cmd.optString("id"), args, events)
        }

        // v3 §8: skill.
        when (type) {
            "skill_list" -> return SkillStore.list(ctx)
            "skill_put" -> {
                val skill = args.optJSONObject("skill")
                    ?: throw CmdException("internal", "skill_put needs a skill field")
                return SkillStore.put(ctx, skill)
            }
            "skill_get" -> return SkillStore.get(ctx, args.optString("id").ifEmpty { args.optString("name") })
            "skill_delete" -> return SkillStore.delete(ctx, args.optString("id").ifEmpty { args.optString("name") })
            "trajectory_last" -> return SkillStore.lastTrajectory(ctx)
            "skill_replay" -> return SkillEngine.replay(ctx, cmd.optString("id"), args, events)
        }

        // v3 §4.1: shortcut (foreground block rules inside the engine).
        if (type == "shortcut") return ShortcutEngine.execute(ctx, args)

        // v3 §4.2: binder (full shell gate inside the engine).
        if (type == "binder") return BinderEngine.execute(ctx, args)

        // Privileged shell channel: needs no accessibility (that is its
        // point as a fallback), but stays behind opt-in + confirmation.
        if (type in SHELL_TYPES) return executeShell(ctx, type, args)

        val a11y = BridgeAccessibilityService.instance
            ?: throw CmdException("a11y_off", "RekanBridge accessibility service is not active yet")

        val fg = a11y.foregroundPackage()
        if (Guard.isBlocked(fg)) {
            throw CmdException("blocked_app", "App $fg is on the blocklist")
        }

        return when (type) {
            "screen_tree" -> a11y.buildTree(args.optInt("max_nodes", 400))
            // v3 §2.3: "v":3 asks for the v3 shape; without it, the exact v2 shape (rb2 compatible).
            "snap" -> if (args.optInt("v", 0) == 3) {
                a11y.snapJsonV3(args.optBoolean("full", false), args.optBoolean("prefetch", false))
            } else {
                a11y.snapJson(args.optBoolean("full", false))
            }
            "act" -> actCommand(ctx, a11y, args)
            // v0.3.1: a direct set_range command = act verb set_range.
            "set_range" -> actCommand(ctx, a11y, JSONObject(args.toString()).put("verb", "set_range"))
            "ocr" -> OcrEngine.ocrCommand(a11y, args)
            "template" -> OcrEngine.templateCommand(a11y, args)
            "tap_ref" -> tapRef(ctx, a11y, args)
            "screenshot" -> screenshotCmd(a11y, args)
            "tap" -> {
                val x = args.getInt("x"); val y = args.getInt("y")
                a11y.sensitiveAtPoint(x, y)?.let { (kw, label) ->
                    confirmSensitive(ctx, a11y, kw, label, "Tap \"$label\"")
                }
                a11y.tapAt(x, y)
                JSONObject()
            }
            "tap_node" -> {
                val textArg = args.optString("text").ifEmpty { null }
                val descArg = args.optString("desc").ifEmpty { null }
                val idArg = args.optString("id").ifEmpty { null }
                val nth = args.optInt("nth", 0)
                var node = a11y.findNode(textArg, descArg, idArg, nth)
                val label = node.text?.toString()?.ifEmpty { null }
                    ?: node.contentDescription?.toString() ?: ""
                val kw = Guard.sensitiveKeyword(label)
                if (kw != null) {
                    confirmSensitive(ctx, a11y, kw, label, "Tap \"$label\"")
                    // The node reference can go stale after the confirmation dialog; search again.
                    node = a11y.findNode(textArg, descArg, idArg, nth)
                }
                tapNodeWithRecovery(ctx, a11y, node)
                JSONObject().put("node", a11y.nodeJson(node, 0))
            }
            "long_press" -> {
                a11y.longPressAt(args.getInt("x"), args.getInt("y"))
                JSONObject()
            }
            "swipe" -> {
                a11y.swipe(
                    args.getInt("x1"), args.getInt("y1"),
                    args.getInt("x2"), args.getInt("y2"),
                    args.optLong("dur_ms", 300)
                )
                JSONObject()
            }
            "set_text" -> setText(ctx, a11y, args)
            "key" -> {
                val action = when (args.optString("action")) {
                    "back" -> AccessibilityService.GLOBAL_ACTION_BACK
                    "home" -> AccessibilityService.GLOBAL_ACTION_HOME
                    "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
                    "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
                    "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
                    else -> throw CmdException("internal", "Unknown key action: ${args.optString("action")}")
                }
                if (!a11y.performGlobalAction(action)) {
                    throw CmdException("internal", "performGlobalAction failed")
                }
                JSONObject()
            }
            "wait_text" -> waitText(a11y, args)
            else -> throw CmdException("internal", "Unknown command type: $type")
        }
    }

    private val SHELL_TYPES = setOf(
        "shell", "shell_tap", "shell_swipe", "shell_key", "shell_shot", "shell_dump"
    )

    /**
     * Privileged shell channel (shell UID 2000 / root 0 via Shizuku).
     * Gates in order: shell switch opt-in → deny list → app block (when
     * accessibility can see the foreground) → per-command native
     * confirmation (unless "this session" was already allowed).
     */
    private fun executeShell(ctx: Context, type: String, args: JSONObject): JSONObject {
        if (!Store.shellEnabled(ctx)) {
            throw CmdException(
                "shell_disabled",
                "Shell channel not allowed by the user yet (the \"Allow Muse to run shell commands via Shizuku\" switch is off)"
            )
        }
        val a11y = BridgeAccessibilityService.instance
        if (a11y != null && Guard.isBlocked(a11y.foregroundPackage())) {
            throw CmdException("blocked_app", "Foreground app is on the blocklist")
        }

        val (cmd, summary) = when (type) {
            "shell" -> {
                val c = args.optString("cmd")
                c to "Run a shell command as ${ShizukuBridge.uidLabel()}:\n\n$c"
            }
            "shell_tap" -> {
                val c = "input tap ${args.getInt("x")} ${args.getInt("y")}"
                c to "Tap via shell (${ShizukuBridge.uidLabel()}):\n\n$c"
            }
            "shell_swipe" -> {
                val dur = args.optLong("dur_ms", 300).coerceIn(50, 5000)
                val c = "input swipe ${args.getInt("x1")} ${args.getInt("y1")} ${args.getInt("x2")} ${args.getInt("y2")} $dur"
                c to "Swipe via shell (${ShizukuBridge.uidLabel()}):\n\n$c"
            }
            "shell_key" -> {
                val code = when (args.optString("action")) {
                    "back" -> 4
                    "home" -> 3
                    "recents" -> 187
                    "enter" -> 66
                    "delete" -> 67
                    "power" -> 26
                    else -> throw CmdException("internal", "Unknown shell_key action: ${args.optString("action")}")
                }
                val c = "input keyevent $code"
                c to "Key via shell (${ShizukuBridge.uidLabel()}):\n\n$c (${args.optString("action")})"
            }
            "shell_shot" -> "" to "Take a screenshot via shell screencap (${ShizukuBridge.uidLabel()})"
            "shell_dump" -> "" to "Read the UI hierarchy via uiautomator dump (${ShizukuBridge.uidLabel()})"
            else -> throw CmdException("internal", "Unknown shell type: $type")
        }

        if (type == "shell") {
            val timeout = ShellGuard.clampTimeout(args.optInt("timeout_s", ShellGuard.DEFAULT_TIMEOUT_SEC))
            return runShellCommand(ctx, cmd, summary, timeout)
        }
        shellGate(ctx, summary)
        if (!Session.active) throw CmdException("session_inactive", "Session ended during confirmation")

        return when (type) {
            "shell_shot" -> {
                val bytes = ShizukuBridge.screencapJpeg(ctx, args.optInt("max_w", 720), 70)
                val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                JSONObject()
                    .put("w", bmp?.width ?: 0)
                    .put("h", bmp?.height ?: 0)
                    .put("fmt", "jpeg")
                    .put("b64", Crypto.b64(bytes))
            }
            "shell_dump" -> {
                val xml = ShizukuBridge.uiDump(ctx)
                if (xml.isBlank()) {
                    throw CmdException("internal", "uiautomator dump empty (may fail while the accessibility service is active)")
                }
                JSONObject().put("xml", xml)
            }
            else -> {
                val timeout = ShellGuard.clampTimeout(args.optInt("timeout_s", ShellGuard.DEFAULT_TIMEOUT_SEC))
                ShizukuBridge.shell(ctx, cmd, timeout)
            }
        }
    }

    /**
     * Run one shell command through the FULL v1 gate: opt-in switch
     * -> foreground app block -> ShellGuard -> per-command native
     * confirmation. Used by v1 shell commands and v3 binder recipes
     * (§4.2); no path bypasses this gate.
     */
    internal fun runShellCommand(ctx: Context, cmd: String, summary: String, timeoutSec: Int): JSONObject {
        if (!Store.shellEnabled(ctx)) {
            throw CmdException(
                "shell_disabled",
                "Shell channel not allowed by the user yet (the \"Allow Muse to run shell commands via Shizuku\" switch is off)"
            )
        }
        val a11y = BridgeAccessibilityService.instance
        if (a11y != null && Guard.isBlocked(a11y.foregroundPackage())) {
            throw CmdException("blocked_app", "Foreground app is on the blocklist")
        }
        ShellGuard.denyReason(cmd)?.let { reason ->
            throw CmdException("shell_denied", reason)
        }
        shellGate(ctx, summary)
        if (!Session.active) throw CmdException("session_inactive", "Session ended during confirmation")
        return ShizukuBridge.shell(ctx, cmd, ShellGuard.clampTimeout(timeoutSec))
    }

    private fun shellGate(ctx: Context, summary: String) {
        if (Session.shellAllowed) return
        val choice = ConfirmGate.request(
            ctx,
            "Muse wants to use the privileged shell channel:\n$summary"
        )
        when (choice) {
            ConfirmGate.ALLOW_ONCE -> { /* proceed this once */ }
            ConfirmGate.ALLOW_SESSION -> Session.shellAllowed = true
            else -> throw CmdException("denied_by_user", "User declined the shell command")
        }
        Thread.sleep(400)
    }

    private fun status(ctx: Context): JSONObject {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val battery = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val a11y = BridgeAccessibilityService.instance
        return JSONObject()
            .put("session_active", Session.active)
            .put("screen_on", pm.isInteractive && !km.isKeyguardLocked)
            .put("battery", battery)
            .put("a11y_on", a11y != null)
            .put("fg_package", a11y?.foregroundPackage() ?: "")
            .put("shizuku_state", ShizukuBridge.state(ctx).name.lowercase())
            .put("shizuku_uid", ShizukuBridge.uid())
            .put("secure_settings", A11yKeeper.hasSecureSettings(ctx))
            .put("shell_enabled", Store.shellEnabled(ctx))
            .put("ws_state", TransportState.label())
            .put("reflex_enabled", Store.reflexEnabled(ctx))
            // v3 §1.3/§1.1: active namespace + bulk channel are reported in status.
            .put("ns", TransportState.nsLabel())
            .put("bulk_connected", TransportState.bulkConnected)
            .put("version", "0.3.2")
            .put("ts", System.currentTimeMillis() / 1000)
    }

    internal fun openApp(ctx: Context, args: JSONObject): JSONObject {
        val pkg = args.optString("pkg")
        if (pkg.isEmpty()) throw CmdException("internal", "Empty pkg argument")
        if (Guard.isBlocked(pkg)) {
            throw CmdException("blocked_app", "App $pkg is on the blocklist")
        }
        val intent = ctx.packageManager.getLaunchIntentForPackage(pkg)
            ?: throw CmdException("internal", "Package $pkg not found or has no main screen")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
        return JSONObject()
    }

    private fun setText(ctx: Context, a11y: BridgeAccessibilityService, args: JSONObject): JSONObject {
        val text = args.optString("text")
        val node = a11y.findEditable(
            args.optString("text_hint").ifEmpty { null },
            args.optString("desc_hint").ifEmpty { null },
            args.optString("id_hint").ifEmpty { null }
        )
        if (node.isPassword) {
            throw CmdException("password_field", "Password fields must not be filled automatically; hand over to the user")
        }
        return setTextNode(ctx, node, text)
    }

    /** Focus + set_text (clipboard+paste fallback) on an already-found node. */
    internal fun setTextNode(ctx: Context, node: AccessibilityNodeInfo, text: String): JSONObject {
        if (node.isPassword) {
            throw CmdException("password_field", "Password fields must not be filled automatically; hand over to the user")
        }
        if (!node.isFocused) {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            Thread.sleep(150)
        }
        val bundle = Bundle()
        bundle.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)) {
            return JSONObject().put("mode", "set_text")
        }
        // Fallback: clipboard + paste.
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("rekanbridge", text))
        val clear = Bundle()
        clear.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clear)
        if (node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
            return JSONObject().put("mode", "paste")
        }
        throw CmdException("internal", "set_text and paste both failed")
    }

    /**
     * set_text + read-back verification (§6.3): read the field content
     * after input (same-sid / focused node; pw never read), one retry,
     * fail again -> text_verify_failed.
     */
    internal fun setTextVerified(
        ctx: Context,
        a11y: BridgeAccessibilityService,
        node: AccessibilityNodeInfo,
        sid: String?,
        text: String
    ): JSONObject {
        if (node.isPassword) {
            throw CmdException("password_field", "Password fields must not be filled automatically; hand over to the user")
        }
        val wasEmpty = (node.text?.toString() ?: "").isEmpty()
        val result = setTextNode(ctx, node, text)
        Thread.sleep(150)
        var readBack = a11y.readBackText(sid)
        if (readBack != null && TextVerify.verify(text, readBack, wasEmpty)) return result
        // One ACTION_SET_TEXT retry on the re-resolved node.
        val retryNode = (if (!sid.isNullOrEmpty()) a11y.resolveSidNode(sid) else null) ?: node
        if (retryNode.isPassword) {
            throw CmdException("password_field", "Password fields must not be filled automatically; hand over to the user")
        }
        setTextNode(ctx, retryNode, text)
        Thread.sleep(150)
        readBack = a11y.readBackText(sid)
        if (readBack != null && TextVerify.verify(text, readBack, wasEmpty)) return result
        throw CmdException(
            "text_verify_failed",
            "Text verification failed; read-back content: \"${(readBack ?: "").take(80)}\""
        )
    }

    /**
     * Execute one action-table verb (§5) on a resolved node, with the
     * same sensitive rules & tap recovery as tap_ref.
     * §4 actuation order: node ACTION_CLICK -> ancestor -> bounds gesture
     * re-resolved at dispatch -> shell_tap (in tapNodeWithRecovery).
     */
    /**
     * Run a verb on a node. Returns extra verb data
     * (set_range: {min,max,cur,target,method}), null for other verbs.
     */
    internal fun executeVerb(
        ctx: Context,
        a11y: BridgeAccessibilityService,
        node: AccessibilityNodeInfo,
        verb: String,
        text: String,
        sid: String?,
        value: Double? = null
    ): JSONObject? {
        when (verb) {
            "tap", "check" -> {
                if (verb == "check" && !node.isCheckable) {
                    throw CmdException("internal", "Element cannot be checked (check)")
                }
                val label = node.text?.toString()?.ifEmpty { null }
                    ?: node.contentDescription?.toString() ?: ""
                val kw = Guard.sensitiveKeyword(label)
                var target = node
                if (kw != null) {
                    confirmSensitive(ctx, a11y, kw, label, "Tap \"$label\"")
                    // Re-resolve after the dialog: fresh bounds at dispatch.
                    target = (if (!sid.isNullOrEmpty()) a11y.resolveSidNode(sid) else null) ?: node
                }
                tapNodeWithRecovery(ctx, a11y, target)
            }
            "long" -> {
                val label = node.text?.toString()?.ifEmpty { null }
                    ?: node.contentDescription?.toString() ?: ""
                val kw = Guard.sensitiveKeyword(label)
                var target = node
                if (kw != null) {
                    confirmSensitive(ctx, a11y, kw, label, "Long-press \"$label\"")
                    target = (if (!sid.isNullOrEmpty()) a11y.resolveSidNode(sid) else null) ?: node
                }
                a11y.longClickNode(target)
            }
            "set_text" -> {
                val editable = if (node.isEditable) node else a11y.findEditableDescendant(node)
                    ?: throw CmdException("node_not_found", "Element is not a text field")
                if (editable.isPassword) {
                    throw CmdException("password_field", "Password fields must not be filled automatically; hand over to the user")
                }
                setTextVerified(ctx, a11y, editable, sid, text)
            }
            "scroll" -> {
                if (!a11y.scrollNode(node, forward = true)) {
                    val r = android.graphics.Rect()
                    node.getBoundsInScreen(r)
                    if (r.isEmpty) throw CmdException("internal", "Element cannot be scrolled")
                    a11y.swipe(r.centerX(), r.bottom - r.height() / 5, r.centerX(), r.top + r.height() / 5, 350)
                }
            }
            "focus" -> a11y.focusNode(node)
            "set_range" -> {
                val target = value
                    ?: throw CmdException("internal", "act set_range needs a value field (number)")
                return setRangeNode(ctx, a11y, node, sid, target)
            }
            else -> throw CmdException("internal", "Unknown act verb: $verb")
        }
        return null
    }

    /**
     * set_range (v0.3.1): set a slider/range to [targetRaw] (RangeInfo
     * units). Order: ACTION_SET_PROGRESS -> track-fraction tap ->
     * repeated ACTION_SCROLL_FORWARD/BACKWARD (max
     * [RangeLogic.MAX_SCROLL_STEPS]), each stage verified by re-reading
     * the node. Success returns {min,max,cur,target,method}; failure
     * throws CmdDataException "range_not_reached" with the same data.
     * Same security gates as other verbs: blocked apps already rejected
     * by the caller, sensitive labels ask confirmation, password fields
     * are not touched.
     */
    internal fun setRangeNode(
        ctx: Context,
        a11y: BridgeAccessibilityService,
        node: AccessibilityNodeInfo,
        sid: String?,
        targetRaw: Double
    ): JSONObject {
        var rangeNode = a11y.findRangeNode(node)
            ?: throw CmdDataException(
                "not_range",
                "node is not a range (RangeInfo empty)",
                JSONObject().put("target", targetRaw)
            )
        if (rangeNode.isPassword) {
            throw CmdException("password_field", "Password fields must not be changed automatically; hand over to the user")
        }
        val label = rangeNode.text?.toString()?.ifEmpty { null }
            ?: rangeNode.contentDescription?.toString() ?: ""
        val kw = Guard.sensitiveKeyword(label)
        if (kw != null) {
            confirmSensitive(ctx, a11y, kw, label, "Adjust \"$label\"")
            rangeNode = freshRangeNode(a11y, rangeNode, sid)
                ?: throw CmdException("node_not_found", "Range node gone after confirmation")
        }

        val initial = a11y.rangeOf(rangeNode)
            ?: throw CmdDataException(
                "not_range",
                "node is not a range (RangeInfo empty)",
                JSONObject().put("target", targetRaw)
            )
        val min = initial.min
        val max = initial.max
        val target = RangeLogic.clampValue(targetRaw, min, max)

        fun result(cur: Double, method: String): JSONObject = JSONObject()
            .put("min", min)
            .put("max", max)
            .put("cur", cur)
            .put("target", target)
            .put("method", method)

        fun current(): Pair<AccessibilityNodeInfo, Double>? {
            val fresh = freshRangeNode(a11y, rangeNode, sid) ?: return null
            val rng = a11y.rangeOf(fresh) ?: return null
            rangeNode = fresh
            return fresh to rng.cur
        }

        if (RangeLogic.isWithinTolerance(initial.cur, target, min, max)) {
            return result(initial.cur, "already")
        }

        // Stage 1: ACTION_SET_PROGRESS.
        if (a11y.setProgress(rangeNode, target)) {
            settleRange()
            current()?.let { (_, cur) ->
                if (RangeLogic.isWithinTolerance(cur, target, min, max)) {
                    return result(cur, "set_progress")
                }
            }
        }

        // Stage 2: tap at the track position fraction.
        val bounds = android.graphics.Rect()
        rangeNode.getBoundsInScreen(bounds)
        if (!bounds.isEmpty) {
            val vertical = RangeLogic.isVertical(bounds.width(), bounds.height())
            val point = RangeLogic.tapPoint(
                bounds.left, bounds.top, bounds.right, bounds.bottom,
                target, min, max, vertical
            )
            tapXyWithRecovery(ctx, a11y, point.x, point.y)
            settleRange()
            current()?.let { (_, cur) ->
                if (RangeLogic.isWithinTolerance(cur, target, min, max)) {
                    return result(cur, "tap")
                }
            }
        }

        // Stage 3: repeated scroll toward the target until tolerance /
        // the value stops changing / the iteration limit.
        var cur = current()?.second ?: initial.cur
        // The plan gives the iteration limit; direction is recomputed
        // each round so an overshoot can reverse.
        val maxSteps = RangeLogic.planScrollSteps(cur, target, min, max).size
        var steps = 0
        while (steps < maxSteps) {
            val dir = RangeLogic.nextScrollDir(cur, target, min, max) ?: break
            val prev = cur
            if (!a11y.scrollRangeNode(rangeNode, forward = dir == RangeLogic.ScrollDir.FORWARD)) break
            steps++
            Thread.sleep(120)
            cur = current()?.second ?: break
            if (RangeLogic.isWithinTolerance(cur, target, min, max)) {
                return result(cur, "scroll")
            }
            if (cur == prev) break
        }

        val finalCur = current()?.second ?: cur
        if (RangeLogic.isWithinTolerance(finalCur, target, min, max)) {
            return result(finalCur, "scroll")
        }
        throw CmdDataException(
            "range_not_reached",
            "set_range failed to reach target $target (cur=$finalCur, range $min..$max)",
            result(finalCur, "failed")
        )
    }

    /** Short wait after a range action so the value reads stably. */
    private fun settleRange() {
        Thread.sleep(200)
        PerceptionCache.settleWait()
    }

    /** Re-resolve the range node after an action (sid -> refresh -> old node). */
    private fun freshRangeNode(
        a11y: BridgeAccessibilityService,
        node: AccessibilityNodeInfo,
        sid: String?
    ): AccessibilityNodeInfo? {
        if (!sid.isNullOrEmpty()) {
            a11y.resolveSidNode(sid)?.let { resolved ->
                a11y.findRangeNode(resolved)?.let { return it }
            }
        }
        try {
            node.refresh()
        } catch (e: Exception) { /* stale node; use as-is */ }
        return a11y.findRangeNode(node) ?: node
    }

    /**
     * act command (§5): {id, verb, text?} -> final delta + fp.
     * v0.3.1: the set_range verb accepts {value} and extra text/desc/resId
     * locators (an "id" field that is not a ref/sid is tried as a
     * viewIdResourceName); a successful result carries "range"
     * {min,max,cur,target}. The "act" field is accepted as a "verb" alias.
     */
    private fun actCommand(ctx: Context, a11y: BridgeAccessibilityService, args: JSONObject): JSONObject {
        val idArg = args.optString("id").ifEmpty { args.optString("ref") }
        val sidArg = args.optString("sid").ifEmpty { null }
        val verb = args.optString("verb").ifEmpty { args.optString("act") }.ifEmpty { "tap" }
        if (verb !in ProgramParser.ACT_VERBS) {
            throw CmdException("internal", "Unknown act verb: $verb")
        }
        val text = args.optString("text")
        if (verb == "set_text" && !args.has("text")) {
            throw CmdException("internal", "act set_text needs a text field")
        }
        val value: Double? = if (verb == "set_range") {
            when (val v = args.opt("value")) {
                is Number -> v.toDouble()
                is String -> v.toDoubleOrNull()
                else -> null
            } ?: throw CmdException("internal", "act set_range needs a value field (number)")
        } else null

        var node: AccessibilityNodeInfo? = null
        var sid: String? = sidArg
        when {
            sidArg != null -> node = a11y.resolveSidNode(sidArg)
            idArg.isNotEmpty() && RefEngine.fingerprintOf(idArg) != null -> {
                node = a11y.resolveRefNode(idArg)
                sid = RefEngine.entryOf(idArg)?.sid
            }
            idArg.isNotEmpty() -> {
                node = a11y.resolveSidNode(idArg)
                sid = idArg
            }
            verb != "set_range" -> throw CmdException("internal", "act needs id/sid/ref")
            else -> { /* set_range: text/desc locator below */ }
        }
        if (node == null && verb == "set_range") {
            // set_range fallback locator: text/desc, or id as resId.
            val textLoc = text.ifEmpty { null }
            val descLoc = args.optString("desc").ifEmpty { null }
            val resLoc = idArg.ifEmpty { null }
            if (textLoc != null || descLoc != null || resLoc != null) {
                val nth = args.optInt("nth", 0)
                val (infos, datas) = a11y.snapshotNodes()
                val matches = datas.indices.filter { i ->
                    val d = datas[i]
                    val tOk = textLoc == null || d.text.contains(textLoc, ignoreCase = true)
                    val dOk = descLoc == null || d.desc.contains(descLoc, ignoreCase = true)
                    val iOk = resLoc == null || d.id == resLoc || d.id.endsWith("/$resLoc")
                    tOk && dOk && iOk
                }
                val idx = matches.getOrNull(nth)
                if (idx != null) {
                    node = infos.getOrNull(idx)
                    sid = SidLogic.sidOfNode(datas[idx], a11y.screenWidth(), a11y.screenHeight())
                }
            }
        }
        if (node == null) {
            val snap = try { a11y.snapJsonV3(full = false) } catch (e: Exception) { null }
            val data = JSONObject()
                .put("id", idArg)
                .put("delta", snap?.optJSONObject("delta") ?: BatchEngine.emptyDelta())
                .put("fp", snap?.optString("fp") ?: "")
                .put("package", a11y.foregroundPackage())
                .put("seq", RefEngine.seq)
            throw CmdDataException("node_not_found", "act element not found in the current tree", data)
        }
        val verbData = executeVerb(ctx, a11y, node, verb, text, sid, value)
        PerceptionCache.settleWait()
        val snap = a11y.snapJsonV3(full = false)
        val out = JSONObject()
            .put("id", idArg)
            .put("verb", verb)
            .put("delta", snap.optJSONObject("delta") ?: BatchEngine.emptyDelta())
            .put("fp", snap.optString("fp"))
            .put("package", a11y.foregroundPackage())
            .put("seq", RefEngine.seq)
        if (verbData != null) out.put("range", verbData)
        return out
    }

    private fun waitText(a11y: BridgeAccessibilityService, args: JSONObject): JSONObject {
        val text = args.optString("text")
        if (text.isEmpty()) throw CmdException("internal", "Empty text argument")
        val timeoutMs = args.optLong("timeout_ms", 10_000).coerceIn(300, 60_000)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val nodes = a11y.collectNodes()
            val hit = nodes.firstOrNull { n ->
                (n.text?.toString()?.contains(text, ignoreCase = true) == true) ||
                    (n.contentDescription?.toString()?.contains(text, ignoreCase = true) == true)
            }
            if (hit != null) {
                return JSONObject()
                    .put("found", true)
                    .put("node", a11y.nodeJson(hit, 0))
            }
            if (System.currentTimeMillis() >= deadline) {
                throw CmdException("timeout", "Text \"$text\" did not appear within ${timeoutMs}ms")
            }
            Thread.sleep(300)
        }
    }

    // ---------- v2: tap_ref, tap recovery, economical screenshot ----------

    private fun tapRef(ctx: Context, a11y: BridgeAccessibilityService, args: JSONObject): JSONObject {
        val ref = args.optString("ref")
        if (ref.isEmpty()) throw CmdException("internal", "Empty ref argument")
        var node = a11y.resolveRefNode(ref)
        if (node == null) {
            // Failure -> node_not_found + fresh delta in the error result (§2).
            val snap = try { a11y.snapJson(full = false) } catch (e: Exception) { null }
            val data = JSONObject()
                .put("ref", ref)
                .put("delta", snap?.optJSONObject("delta") ?: BatchEngine.emptyDelta())
                .put("package", a11y.foregroundPackage())
                .put("seq", RefEngine.seq)
            throw CmdDataException("node_not_found", "Ref $ref not found in the current tree", data)
        }
        val label = node.text?.toString()?.ifEmpty { null }
            ?: node.contentDescription?.toString() ?: ""
        val kw = Guard.sensitiveKeyword(label)
        if (kw != null) {
            confirmSensitive(ctx, a11y, kw, label, "Tap \"$label\"")
            node = a11y.resolveRefNode(ref)
                ?: throw CmdException("node_not_found", "Ref $ref gone after confirmation")
        }
        tapNodeWithRecovery(ctx, a11y, node)
        val snap = a11y.snapJson(full = false)
        return JSONObject()
            .put("ref", ref)
            .put("delta", snap.optJSONObject("delta") ?: BatchEngine.emptyDelta())
            .put("package", a11y.foregroundPackage())
            .put("seq", RefEngine.seq)
    }

    /**
     * Tap recovery §2/§3: node -> clickable ancestor -> center coordinates
     * (clickNode) -> shell_tap when the gesture is cancelled by the system
     * and the shell channel is active (opt-in + the same shell
     * confirmation gate as v1).
     */
    internal fun tapNodeWithRecovery(ctx: Context, a11y: BridgeAccessibilityService, node: AccessibilityNodeInfo) {
        try {
            a11y.clickNode(node)
        } catch (e: CmdException) {
            val r = android.graphics.Rect()
            node.getBoundsInScreen(r)
            if (r.isEmpty || !shellTapRecovery(ctx, r.centerX(), r.centerY())) throw e
        }
    }

    internal fun tapXyWithRecovery(ctx: Context, a11y: BridgeAccessibilityService, x: Int, y: Int) {
        try {
            a11y.tapAt(x, y)
        } catch (e: CmdException) {
            if (!shellTapRecovery(ctx, x, y)) throw e
        }
    }

    /** Recovery shell_tap; true on success. Channel off -> false (original error propagates). */
    private fun shellTapRecovery(ctx: Context, x: Int, y: Int): Boolean {
        if (!Store.shellEnabled(ctx)) return false
        shellGate(ctx, "Tap via shell as gesture recovery (${ShizukuBridge.uidLabel()}):\n\ninput tap $x $y")
        if (!Session.active) throw CmdException("session_inactive", "Session ended during confirmation")
        ShizukuBridge.shell(ctx, "input tap $x $y", ShellGuard.DEFAULT_TIMEOUT_SEC)
        return true
    }

    private fun screenshotCmd(a11y: BridgeAccessibilityService, args: JSONObject): JSONObject {
        val mode = args.optString("mode", "full")
        return captureShot(
            a11y, mode,
            args.optString("ref").ifEmpty { null },
            if (args.has("x")) args.optInt("x") else null,
            if (args.has("y")) args.optInt("y") else null,
            if (args.has("w")) args.optInt("w") else null,
            if (args.has("h")) args.optInt("h") else null,
            args.optInt("max_w", 0)
        )
    }

    /**
     * §5 screenshot: full (≤720 q70), small (≤480 q60), crop of a ref
     * region (360×360 centered on the ref bounds) or explicit x/y/w/h (q60).
     */
    internal fun captureShot(
        a11y: BridgeAccessibilityService,
        mode: String,
        ref: String?,
        x: Int?, y: Int?, w: Int?, h: Int?,
        maxW: Int = 0
    ): JSONObject {
        return when (mode) {
            "small" -> a11y.screenshotMode("small", maxW, null)
            "crop" -> {
                val rect = when {
                    ref != null -> {
                        val entry = RefEngine.entryOf(ref)
                            ?: throw CmdException("node_not_found", "Ref $ref unknown for crop")
                        android.graphics.Rect(
                            entry.centerX - 180, entry.centerY - 180,
                            entry.centerX + 180, entry.centerY + 180
                        )
                    }
                    x != null && y != null && w != null && h != null ->
                        android.graphics.Rect(x, y, x + w, y + h)
                    else -> null // screen center in screenshotMode
                }
                a11y.screenshotMode("crop", 0, rect)
            }
            else -> a11y.screenshotMode("full", maxW, null)
        }
    }

    /**
     * Sensitive action: ask confirmation on the phone unless the same
     * pattern was already allowed for this session. After the dialog
     * closes, re-check the foreground package (the dialog itself is a
     * blocked package, so the re-check happens after it disappears).
     */
    internal fun confirmSensitive(
        ctx: Context,
        a11y: BridgeAccessibilityService,
        keyword: String,
        label: String,
        summary: String
    ) {
        val pattern = Guard.patternFor(keyword, label)
        if (Session.isPatternAllowed(pattern)) return
        val choice = ConfirmGate.request(
            ctx,
            "Muse wants to perform a sensitive action:\n$summary\n\nDetected keyword: \"$keyword\""
        )
        when (choice) {
            ConfirmGate.ALLOW_ONCE -> { /* proceed this once */ }
            ConfirmGate.ALLOW_SESSION -> Session.allowPattern(pattern)
            else -> throw CmdException("denied_by_user", "User declined sensitive action \"$label\"")
        }
        Thread.sleep(400)
        if (!Session.active) throw CmdException("session_inactive", "Session ended during confirmation")
        val fg = a11y.foregroundPackage()
        if (Guard.isBlocked(fg)) {
            throw CmdException("blocked_app", "App $fg is on the blocklist")
        }
    }
}
