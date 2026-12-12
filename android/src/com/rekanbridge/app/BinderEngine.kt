package com.rekanbridge.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import org.json.JSONObject

/**
 * Binder recipes (PROTOCOL-V3.md §4.2): translated into a single
 * shell command that passes the FULL v1 shell gate (opt-in switch,
 * per-command confirmation, ShellGuard, byte/timeout limits) via
 * [Executor.runShellCommand]. No binder path bypasses that gate.
 * clipboard_* uses app APIs (audit-logged; clipboard_get confirms
 * on the phone).
 */
object BinderEngine {

    fun execute(ctx: Context, args: JSONObject): JSONObject {
        val recipe = args.optString("recipe")
        val map = BatchEngine.jsonToMap(args)
        return when (val r = BinderRecipes.translate(recipe, map)) {
            is BinderRecipes.Result.Denied ->
                throw CmdException("binder_denied", r.reason)
            is BinderRecipes.Result.Shell -> {
                val timeout = ShellGuard.clampTimeout(
                    args.optInt("timeout_s", ShellGuard.DEFAULT_TIMEOUT_SEC)
                )
                val summary = "Binder $recipe as ${ShizukuBridge.uidLabel()}:\n\n${r.cmd}"
                val out = Executor.runShellCommand(ctx, r.cmd, summary, timeout)
                out.put("recipe", recipe)
                out
            }
            is BinderRecipes.Result.ClipboardSet -> {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("rekanbridge", r.text))
                Audit.add(ctx, "binder", "clipboard_set ${r.text.length} characters", "ok")
                JSONObject().put("recipe", recipe).put("uid", "app").put("set", true)
            }
            BinderRecipes.Result.ClipboardGet -> {
                val choice = ConfirmGate.request(
                    ctx,
                    "Muse wants to read the phone clipboard"
                )
                when (choice) {
                    ConfirmGate.ALLOW_ONCE, ConfirmGate.ALLOW_SESSION -> { /* proceed */ }
                    else -> throw CmdException("denied_by_user", "User declined clipboard read")
                }
                Thread.sleep(400)
                if (!Session.active) throw CmdException("session_inactive", "Session ended during confirmation")
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip
                val raw = if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0).coerceToText(ctx)?.toString() ?: ""
                } else ""
                val truncated = raw.length > 8192
                Audit.add(ctx, "binder", "clipboard_get ${raw.length} characters", "ok")
                JSONObject()
                    .put("recipe", recipe)
                    .put("uid", "app")
                    .put("text", if (truncated) raw.take(8192) else raw)
                    .put("truncated", truncated)
            }
        }
    }
}
