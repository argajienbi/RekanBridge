package com.rekanbridge.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Settings
import org.json.JSONObject

/**
 * Intent shortcuts (PROTOCOL-V3.md §4.1): the phone builds intents from
 * the fixed [ShortcutRegistry], never free-form intents from the CLI.
 * Settings shortcuts only OPEN a page for the user; operating inside
 * Settings stays blocked_app. Shortcuts to blocked apps are rejected.
 * alarm/timer with skip_ui=true changes state -> sensitive confirmation.
 */
object ShortcutEngine {

    fun execute(ctx: Context, args: JSONObject): JSONObject {
        val name = args.optString("name")
        if (!ShortcutRegistry.isKnown(name)) {
            throw CmdException("shortcut_unknown", "Unknown shortcut: $name")
        }
        val map = BatchEngine.jsonToMap(args)
        ShortcutRegistry.validate(name, map)?.let {
            throw CmdException("internal", "Shortcut $name: $it")
        }

        val a11y = BridgeAccessibilityService.instance
        val fg = a11y?.foregroundPackage() ?: ""
        // Operating in a blocked app is rejected; exception: opening
        // another Settings page while already in Settings (that is a
        // page-open, not operating Settings).
        if (Guard.isBlocked(fg) && !(fg == "com.android.settings" && name.startsWith("settings_"))) {
            throw CmdException("blocked_app", "App $fg is on the blocklist")
        }

        val targetPkg = ShortcutRegistry.targetPkg(name, map)
        if (targetPkg != null && Guard.isBlocked(targetPkg)) {
            throw CmdException("blocked_app", "App $targetPkg is on the blocklist")
        }

        if (ShortcutRegistry.needsConfirm(name, map)) {
            val summary = when (name) {
                "alarm" -> "Set an alarm for ${args.optInt("hour")}:${"%02d".format(args.optInt("minute"))} without opening the clock UI"
                else -> "Set a ${args.optLong("seconds")}-second timer without opening the clock UI"
            }
            val choice = ConfirmGate.request(ctx, "Muse wants to perform a sensitive action:\n$summary")
            when (choice) {
                ConfirmGate.ALLOW_ONCE, ConfirmGate.ALLOW_SESSION -> { /* proceed */ }
                else -> throw CmdException("denied_by_user", "User declined shortcut $name")
            }
            Thread.sleep(400)
            if (!Session.active) throw CmdException("session_inactive", "Session ended during confirmation")
        }

        val intent = buildIntent(ctx, name, args)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(intent)
        } catch (e: Exception) {
            throw CmdException("internal", "Shortcut $name failed to open: ${e.message}")
        }
        Thread.sleep(500)
        PerceptionCache.settleWait()
        if (!Session.active) throw CmdException("session_inactive", "Session ended after the shortcut")
        val fgAfter = a11y?.foregroundPackage() ?: ""
        if (!name.startsWith("settings_") && Guard.isBlocked(fgAfter)) {
            throw CmdException("blocked_app", "Shortcut opened a blocked app $fgAfter")
        }
        Audit.add(ctx, "shortcut", "shortcut $name -> $fgAfter", "ok")
        return JSONObject().put("opened", true).put("pkg", fgAfter)
    }

    private fun buildIntent(ctx: Context, name: String, args: JSONObject): Intent {
        fun s(k: String): String = args.optString(k)
        return when (name) {
            "dial" -> Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(s("number"))}"))
            "sms" -> Intent(Intent.ACTION_SENDTO, Uri.parse("sms:${Uri.encode(s("number"))}")).apply {
                if (s("body").isNotEmpty()) putExtra("sms_body", s("body"))
            }
            "mailto" -> Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${Uri.encode(s("to"))}")).apply {
                if (s("subject").isNotEmpty()) putExtra(Intent.EXTRA_SUBJECT, s("subject"))
                if (s("body").isNotEmpty()) putExtra(Intent.EXTRA_TEXT, s("body"))
            }
            "geo" -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(s("q"))}"))
            "web" -> Intent(Intent.ACTION_VIEW, Uri.parse(s("url")))
            "search" -> Intent(Intent.ACTION_WEB_SEARCH).apply {
                putExtra("query", s("q"))
            }
            "share_text" -> {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, s("text"))
                }
                Intent.createChooser(send, null)
            }
            "app" -> ctx.packageManager.getLaunchIntentForPackage(s("pkg"))
                ?: throw CmdException("internal", "Package ${s("pkg")} not found or has no main screen")
            "app_component" -> Intent().apply {
                component = ComponentName(s("pkg"), s("cls"))
            }
            "settings_wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
            "settings_bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "settings_display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            "settings_sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
            "settings_apps" -> Intent(Settings.ACTION_APPLICATION_SETTINGS)
            "settings_app_detail" -> Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${s("pkg")}")
            )
            "settings_accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "alarm" -> Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, args.optInt("hour"))
                putExtra(AlarmClock.EXTRA_MINUTES, args.optInt("minute"))
                if (s("message").isNotEmpty()) putExtra(AlarmClock.EXTRA_MESSAGE, s("message"))
                putExtra(AlarmClock.EXTRA_SKIP_UI, args.optBoolean("skip_ui", false))
            }
            "timer" -> Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, args.optInt("seconds"))
                if (s("message").isNotEmpty()) putExtra(AlarmClock.EXTRA_MESSAGE, s("message"))
                putExtra(AlarmClock.EXTRA_SKIP_UI, args.optBoolean("skip_ui", false))
            }
            "calendar_event" -> Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI).apply {
                if (s("title").isNotEmpty()) putExtra(CalendarContract.Events.TITLE, s("title"))
                if (args.has("begin_ms")) putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, args.optLong("begin_ms"))
                if (args.has("end_ms")) putExtra(CalendarContract.EXTRA_EVENT_END_TIME, args.optLong("end_ms"))
            }
            "contact" -> Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI).apply {
                type = ContactsContract.Contacts.CONTENT_TYPE
                if (s("name").isNotEmpty()) putExtra(ContactsContract.Intents.Insert.NAME, s("name"))
                if (s("phone").isNotEmpty()) putExtra(ContactsContract.Intents.Insert.PHONE, s("phone"))
                if (s("email").isNotEmpty()) putExtra(ContactsContract.Intents.Insert.EMAIL, s("email"))
            }
            else -> throw CmdException("shortcut_unknown", "Unknown shortcut: $name")
        }
    }
}
