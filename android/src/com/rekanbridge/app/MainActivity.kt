package com.rekanbridge.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private val bg = Color.parseColor("#121417")
    private val surface = Color.parseColor("#1C1F24")
    private val textMain = Color.parseColor("#ECEFF1")
    private val textMuted = Color.parseColor("#9AA3AB")
    private val accent = Color.parseColor("#2DBE9B")
    private val danger = Color.parseColor("#E5534B")

    private lateinit var statusA11y: TextView
    private lateinit var statusShizuku: TextView
    private lateinit var statusSecure: TextView
    private lateinit var shellSwitch: Switch
    private lateinit var reflexSwitch: Switch
    private lateinit var statusTransport: TextView
    private lateinit var statusSession: TextView
    private lateinit var statusRelay: TextView
    private lateinit var statusPairing: TextView
    private lateinit var sessionSwitch: Switch
    private lateinit var pairingCodeView: TextView
    private lateinit var relayUrlField: EditText
    private lateinit var auditView: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val refresher = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 2000)
        }
    }
    private val sessionListener: (Boolean) -> Unit = { handler.post { refresh() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.ensureIdentity(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        }
        buildUi()
        Session.addListener(sessionListener)
        ensureServiceRunning()
        showCrashIfAny()
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresher)
    }

    override fun onPause() {
        handler.removeCallbacks(refresher)
        super.onPause()
    }

    override fun onDestroy() {
        Session.removeListener(sessionListener)
        super.onDestroy()
    }

    // ---------- UI ----------

    private fun buildUi() {
        val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(24))
        }
        scroll.addView(root)

        root.addView(title("RekanBridge", 24f))
        root.addView(subtitle("A bridge that lets Muse control this phone with your permission. Every command is end-to-end encrypted; the relay only ever sees ciphertext."))

        // Status
        root.addView(section("Status"))
        val statusCard = card()
        statusA11y = statusLine(statusCard, "Accessibility")
        statusShizuku = statusLine(statusCard, "Shizuku")
        statusSecure = statusLine(statusCard, "Recovery permission (WRITE_SECURE_SETTINGS)")
        statusSession = statusLine(statusCard, "Control session")
        statusRelay = statusLine(statusCard, "Relay")
        statusTransport = statusLine(statusCard, "Transport")
        statusPairing = statusLine(statusCard, "Pairing")
        root.addView(statusCard)

        // Session switch
        root.addView(section("Control session"))
        val sessionCard = card()
        val switchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        switchRow.addView(TextView(this).apply {
            text = "Allow Muse to control"
            setTextColor(textMain)
            textSize = 17f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        sessionSwitch = Switch(this).apply {
            setOnCheckedChangeListener { _, checked -> onSessionSwitch(checked) }
        }
        switchRow.addView(sessionSwitch)
        sessionCard.addView(switchRow)
        sessionCard.addView(bodyText("The session ends automatically when the screen turns off, after 30 minutes without a command, or when you tap Stop. Banking/e-wallet apps, Settings, and the lock screen are never operated. Sensitive actions (send, pay, delete, and the like) always ask your permission first on this phone. While the session is off, the app stays on standby: it checks the relay every ±75 seconds only to answer status (no control at all), so Muse can tell an offline phone from a dead session. Standby can be turned off from the notification."))
        root.addView(sessionCard)

        // Pairing
        root.addView(section("Pairing"))
        val pairCard = card()
        pairCard.addView(bodyText("Give this code to Muse once. Do not share it with anyone else: whoever holds this code can control the phone while a session is active."))
        pairingCodeView = TextView(this).apply {
            text = Store.pairingCode(this@MainActivity)
            setTextColor(accent)
            textSize = 15f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(0, dp(8), 0, dp(8))
        }
        pairCard.addView(pairingCodeView)
        pairCard.addView(button("Copy pairing code", accent = true) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("pairing", Store.pairingCode(this)))
            toast("Pairing code copied")
        })
        pairCard.addView(button("Create new code", accent = false) { confirmRegenerate() })
        pairCard.addView(bodyText("Relay URL (from Muse):"))
        relayUrlField = EditText(this).apply {
            hint = "https://rekanbridge-relay.example.workers.dev"
            setText(Store.getRelayUrl(this@MainActivity))
            setTextColor(textMain)
            setHintTextColor(textMuted)
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            background = fieldBg()
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        pairCard.addView(relayUrlField)
        pairCard.addView(button("Save URL & register with relay", accent = false) { saveRelayUrl() })
        root.addView(pairCard)

        // Shizuku: main accessibility activation path (free of "Restricted settings")
        root.addView(section("Enable accessibility via Shizuku"))
        val shizukuCard = card()
        shizukuCard.addView(bodyText("Android blocks accessibility activation for sideloaded apps with a \"Restricted settings\" dialog (\"Setelan terbatas\" in the Indonesian locale). Via Shizuku, RekanBridge enables its own accessibility through the official path — no blocked toggle — and also installs the automatic recovery permission and the battery whitelist."))
        shizukuCard.addView(button("1. Open the Shizuku app", accent = false) { openShizukuApp() })
        shizukuCard.addView(stepText("Start Shizuku (once per reboot)",
            "Wi-Fi must be on. In Shizuku tap \"Start via Wireless debugging\" (\"Mulai lewat Debugging nirkabel\"), then follow its guide: enable Developer options → Wireless debugging → \"Pair device with pairing code\", enter the 6-digit code in the Shizuku notification, then tap Start. After the phone restarts, repeat this step; the accessibility activation itself stays saved."))
        shizukuCard.addView(button("2. Request Shizuku permission", accent = false) {
            ShizukuBridge.requestPermission()
            toast("Approve the permission request in the Shizuku dialog")
        })
        shizukuCard.addView(button("3. Set everything up via Shizuku", accent = true) { activateViaShizuku() })
        root.addView(shizukuCard)

        // Privileged shell channel (separate opt-in, default off)
        root.addView(section("Shell channel via Shizuku (optional)"))
        val shellCard = card()
        val shellRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        shellRow.addView(TextView(this).apply {
            text = "Allow Muse to run shell commands via Shizuku"
            setTextColor(textMain)
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        shellSwitch = Switch(this).apply {
            isChecked = Store.shellEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                Store.setShellEnabled(this@MainActivity, checked)
                Audit.add(
                    this@MainActivity, "shell",
                    "Shell channel ${if (checked) "allowed" else "turned off"} by user", "ok"
                )
                toast(if (checked) "Shell channel allowed (still confirms per command)" else "Shell channel turned off")
            }
        }
        shellRow.addView(shellSwitch)
        shellCard.addView(shellRow)
        shellCard.addView(bodyText("Commands run as the Android shell (UID 2000, or root if your Shizuku is root) — the same power as the dsh-go app. Every command still shows a confirmation dialog on this phone (Allow once / Allow for this session / Deny) unless you choose this session; commands touching credentials or another app's private data are denied automatically. This channel is also a fallback when accessibility is blocked (tap/swipe/screenshot via shell). The lock screen and secure windows (e.g. banking apps) still cannot be breached."))
        root.addView(shellCard)

        // Known-popup reflex (v2 §4, default ON)
        root.addView(section("Known popups"))
        val reflexCard = card()
        val reflexRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        reflexRow.addView(TextView(this).apply {
            text = "Close known popups automatically"
            setTextColor(textMain)
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        reflexSwitch = Switch(this).apply {
            isChecked = Store.reflexEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                Store.setReflexEnabled(this@MainActivity, checked)
                Audit.add(
                    this@MainActivity, "reflex_popup",
                    "Popup reflex ${if (checked) "turned on" else "turned off"} by user", "ok"
                )
            }
        }
        reflexRow.addView(reflexSwitch)
        reflexCard.addView(reflexRow)
        reflexCard.addView(bodyText("While Muse runs a sequence of steps, common popups such as \"Skip\", \"Not now\", \"I understand\" (and Indonesian equivalents like \"Lewati\" / \"Nanti saja\") are closed automatically and recorded in the audit log. Android permission dialogs (camera, microphone, and the like) are never closed automatically — they are always handed to you."))
        root.addView(reflexCard)

        // Realme guide
        root.addView(section("Permission guide for Realme C33"))
        val guide = card()
        guide.addView(stepText("1. Enable RekanBridge accessibility (manual fallback)",
            "Use the Shizuku path above if you can. Manual way: in the Accessibility list, pick RekanBridge and enable it. If \"Restricted settings\" appears, open RekanBridge App info, tap the three-dot menu at the top right, choose \"Allow restricted settings\" (\"Izinkan setelan terbatas\"), then repeat this step."))
        guide.addView(button("Open accessibility settings", accent = true) { openAccessibilitySettings() })
        guide.addView(stepText("2. Allow autostart",
            "So the system does not kill the service, allow RekanBridge to start automatically."))
        guide.addView(button("Open autostart settings", accent = false) { openAutostart() })
        guide.addView(stepText("3. Battery: Unrestricted",
            "Set RekanBridge battery usage to \"Unrestricted\" (\"Tanpa batasan\") so relay polling is not stopped."))
        guide.addView(button("Open battery settings", accent = false) { openBatterySettings() })
        guide.addView(stepText("4. Allow background popups",
            "In RekanBridge App info, allow \"Background popups\" (\"Popup latar\") / display over other apps if available, so confirmation dialogs can appear."))
        guide.addView(button("Open app info", accent = false) { openAppDetails() })
        guide.addView(stepText("5. Lock the app in Recents",
            "Open the Recents screen (square button), tap the icon/menu on the RekanBridge card, then choose \"Lock\" (\"Kunci\"). This keeps the app from being cleared from memory."))
        guide.addView(button("Open app info", accent = false) { openAppDetails() })
        root.addView(guide)

        // Audit log
        root.addView(section("Audit log"))
        val auditCard = card()
        auditView = TextView(this).apply {
            setTextColor(Color.parseColor("#C7CDD3"))
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
        }
        auditCard.addView(auditView)
        auditCard.addView(button("Reload log", accent = false) { refreshAudit() })
        root.addView(auditCard)

        root.addView(bodyText("RekanBridge v0.3.2 • The pairing token is stored encrypted in the Android Keystore. Crash report (if any): Android/data/com.rekanbridge.app/files/rekanbridge-crash.log"))

        setContentView(scroll)
    }

    private fun onSessionSwitch(checked: Boolean) {
        if (checked) {
            if (Store.getRelayUrl(this).isEmpty()) {
                toast("Fill in the Relay URL first, in the Pairing section")
                sessionSwitch.isChecked = false
                return
            }
            Store.setControlDesired(this, true)
            if (BridgeAccessibilityService.instance == null) {
                // Try to recover via the WRITE_SECURE_SETTINGS permission (Shizuku path).
                if (A11yKeeper.ensureEnabledNow(this)) {
                    toast("Accessibility restored; waiting for the service to bind...")
                    handler.postDelayed({ startSessionIfReady() }, 1500)
                } else {
                    toast("Enable accessibility first — use the Shizuku button below")
                    sessionSwitch.isChecked = false
                    Store.setControlDesired(this, false)
                }
                refresh()
                return
            }
            startSessionIfReady()
        } else {
            Store.setControlDesired(this, false)
            if (Session.active) {
                Session.stop("turned off by user")
                Audit.add(this, "session", "Control session turned off by user", "ok")
            }
            ensureServiceRunning()
        }
        refresh()
    }

    private fun startSessionIfReady() {
        if (!Store.controlDesired(this)) return
        if (BridgeAccessibilityService.instance == null) {
            toast("Accessibility service not bound yet; try again in a moment")
            sessionSwitch.isChecked = false
            return
        }
        Store.setStandbyDesired(this, true)
        Session.start()
        startForegroundService(Intent(this, BridgeService::class.java))
        Audit.add(this, "session", "Control session turned on by user", "ok")
        toast("Control session active")
        refresh()
    }

    private fun activateViaShizuku() {
        when (ShizukuBridge.state(this)) {
            ShizukuBridge.State.NOT_INSTALLED ->
                toast("Shizuku app not found. Install Shizuku/Shizuku-Next first.")
            ShizukuBridge.State.NOT_RUNNING ->
                toast("Shizuku is not running yet. Open Shizuku and tap Start (Wireless debugging).")
            ShizukuBridge.State.NO_PERMISSION -> {
                ShizukuBridge.requestPermission()
                toast("Approve the permission in the Shizuku dialog, then tap this button again")
            }
            ShizukuBridge.State.READY -> {
                toast("Enabling via Shizuku...")
                ShizukuBridge.activate(this) { result ->
                    toast(result.message)
                    if (result.ok) {
                        handler.postDelayed({ refresh() }, 1200)
                    }
                    refresh()
                }
            }
        }
    }

    private fun openShizukuApp() {
        val intent = packageManager.getLaunchIntentForPackage(ShizukuBridge.MANAGER_PACKAGE)
        if (intent != null) {
            try {
                startActivity(intent)
                return
            } catch (e: Exception) { /* fall through to the toast */ }
        }
        toast("Shizuku app not found on this phone")
    }

    private fun confirmRegenerate() {
        AlertDialog.Builder(this)
            .setTitle("Create a new pairing code?")
            .setMessage("The old code stops working immediately. Muse must be re-paired with the new code.")
            .setPositiveButton("Create new") { _, _ ->
                if (Session.active) Session.stop("pairing code replaced")
                Store.regenerate(this)
                pairingCodeView.text = Store.pairingCode(this)
                Audit.add(this, "pairing", "Pairing code regenerated", "ok")
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun saveRelayUrl() {
        val url = relayUrlField.text.toString().trim()
        if (url.isEmpty()) {
            toast("Relay URL is still empty")
            return
        }
        Store.setRelayUrl(this, url)
        toast("Registering with the relay...")
        Thread {
            val msg = try {
                if (RelayClient.pair(this)) "Registered with the relay" else "Relay rejected registration"
            } catch (e: Exception) {
                "Failed: ${e.message}"
            }
            handler.post {
                toast(msg)
                Store.setStandbyDesired(this, true)
                ensureServiceRunning()
                refresh()
            }
        }.start()
    }

    /**
     * Make sure BridgeService is running (standby mode when the session is
     * off) while the relay URL is set and standby is desired. Safe to call
     * repeatedly: an already-running service just gets a new onStartCommand.
     */
    private fun ensureServiceRunning() {
        if (Store.getRelayUrl(this).isEmpty()) return
        if (!Store.standbyDesired(this)) return
        try {
            startForegroundService(Intent(this, BridgeService::class.java))
        } catch (e: Exception) { /* retried next time the UI opens */ }
    }

    // ---------- Refresh ----------

    private fun refresh() {
        if (!::statusA11y.isInitialized) return
        val a11yOn = BridgeAccessibilityService.instance != null
        statusA11y.text = if (a11yOn) "ACTIVE" else "INACTIVE"
        statusA11y.setTextColor(if (a11yOn) accent else danger)

        if (::statusShizuku.isInitialized) {
            val (label, color) = when (ShizukuBridge.state(this)) {
                ShizukuBridge.State.NOT_INSTALLED -> "not installed" to danger
                ShizukuBridge.State.NOT_RUNNING -> "not running" to danger
                ShizukuBridge.State.NO_PERMISSION -> "no permission yet" to Color.parseColor("#F2A33A")
                ShizukuBridge.State.READY -> "ready (${ShizukuBridge.uidLabel()})" to accent
            }
            statusShizuku.text = label
            statusShizuku.setTextColor(color)
        }
        if (::statusSecure.isInitialized) {
            val secure = A11yKeeper.hasSecureSettings(this)
            statusSecure.text = if (secure) "INSTALLED" else "not yet"
            statusSecure.setTextColor(if (secure) accent else textMuted)
        }
        if (::shellSwitch.isInitialized && shellSwitch.isChecked != Store.shellEnabled(this)) {
            shellSwitch.isChecked = Store.shellEnabled(this)
        }
        A11yKeeper.tick(this)

        statusSession.text = when {
            Session.active -> "ACTIVE"
            Store.getRelayUrl(this).isNotEmpty() && Store.standbyDesired(this) -> "INACTIVE (standby)"
            else -> "INACTIVE"
        }
        statusSession.setTextColor(if (Session.active) accent else textMuted)
        if (sessionSwitch.isChecked != Session.active) {
            sessionSwitch.setOnCheckedChangeListener(null)
            sessionSwitch.isChecked = Session.active
            sessionSwitch.setOnCheckedChangeListener { _, checked -> onSessionSwitch(checked) }
        }

        val lastPoll = Store.lastPollOkMs(this)
        statusRelay.text = when {
            Store.getRelayUrl(this).isEmpty() -> "URL not set yet"
            lastPoll == 0L -> "never polled yet"
            else -> "last poll " + SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(lastPoll))
        }
        statusRelay.setTextColor(if (lastPoll > 0) accent else textMuted)

        if (::statusTransport.isInitialized) {
            statusTransport.text = when {
                TransportState.wsConnected -> "WebSocket"
                TransportState.wsFallback -> "long-poll (fallback)"
                Session.active -> "connecting WS..."
                else -> "standby (poll)"
            }
            statusTransport.setTextColor(if (TransportState.wsConnected) accent else textMuted)
        }
        if (::reflexSwitch.isInitialized && reflexSwitch.isChecked != Store.reflexEnabled(this)) {
            reflexSwitch.setOnCheckedChangeListener(null)
            reflexSwitch.isChecked = Store.reflexEnabled(this)
            reflexSwitch.setOnCheckedChangeListener { _, checked ->
                Store.setReflexEnabled(this@MainActivity, checked)
                Audit.add(
                    this@MainActivity, "reflex_popup",
                    "Popup reflex ${if (checked) "turned on" else "turned off"} by user", "ok"
                )
            }
        }

        statusPairing.text = if (Store.isPaired(this)) "registered with relay" else "not registered yet"
        statusPairing.setTextColor(if (Store.isPaired(this)) accent else textMuted)

        refreshAudit()
    }

    private fun refreshAudit() {
        if (!::auditView.isInitialized) return
        val entries = Audit.entries(this).takeLast(30).reversed()
        if (entries.isEmpty()) {
            auditView.text = "No actions recorded yet."
            return
        }
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        auditView.text = entries.joinToString("\n") { e ->
            val time = fmt.format(Date(e.optLong("ts") * 1000))
            "$time  ${e.optString("type")}  ${e.optString("summary")}  [${e.optString("result")}]"
        }
    }

    // ---------- Settings deep links ----------

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: Exception) {
            openAppDetails()
        }
    }

    private fun openAutostart() {
        val candidates = listOf(
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
            ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startupapp.StartupAppListActivity")
        )
        for (c in candidates) {
            try {
                startActivity(Intent().setComponent(c))
                return
            } catch (e: Exception) { /* try the next candidate */ }
        }
        toast("Autostart page not found; look for \"Autostart\" (\"Mulai otomatis\") in App info")
        openAppDetails()
    }

    private fun openBatterySettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e2: Exception) {
                openAppDetails()
            }
        }
    }

    private fun openAppDetails() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            toast("Could not open app info")
        }
    }

    // ---------- Crash ----------

    private fun showCrashIfAny() {
        val file = Crash.crashFile(this)
        if (!file.exists() || file.length() == 0L) return
        val text = try { file.readText(Charsets.UTF_8) } catch (e: Exception) { return }
        val view = TextView(this).apply {
            this.text = text.take(6000)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        AlertDialog.Builder(this)
            .setTitle("Last crash report")
            .setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton("Close", null)
            .setNegativeButton("Delete report") { _, _ -> file.delete() }
            .show()
    }

    // ---------- View helpers ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun title(text: String, size: Float): TextView = TextView(this).apply {
        this.text = text
        setTextColor(textMain)
        textSize = size
        setTypeface(typeface, Typeface.BOLD)
    }

    private fun subtitle(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(textMuted)
        textSize = 13.5f
        setPadding(0, dp(6), 0, dp(4))
    }

    private fun section(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(textMain)
        textSize = 16f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(20), 0, dp(8))
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(surface)
        }
    }

    private fun statusLine(parent: LinearLayout, label: String): TextView {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(4))
        }
        row.addView(TextView(this).apply {
            text = label
            setTextColor(textMuted)
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val value = TextView(this).apply {
            text = "-"
            setTextColor(textMain)
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
        }
        row.addView(value)
        parent.addView(row)
        return value
    }

    private fun bodyText(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(textMuted)
        textSize = 13.5f
        setPadding(0, dp(8), 0, dp(4))
    }

    private fun stepText(title: String, body: String): View {
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        layout.addView(TextView(this).apply {
            text = title
            setTextColor(textMain)
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(14), 0, dp(2))
        })
        layout.addView(TextView(this).apply {
            text = body
            setTextColor(textMuted)
            textSize = 13.5f
            setPadding(0, 0, 0, dp(6))
        })
        return layout
    }

    private fun fieldBg(): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(10).toFloat()
        setColor(Color.parseColor("#262A31"))
    }

    private fun button(label: String, accent: Boolean, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 14.5f
            isAllCaps = false
            setTextColor(if (accent) Color.parseColor("#0B0D10") else textMain)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(if (accent) this@MainActivity.accent else Color.parseColor("#2A2E35"))
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(8)
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }
}
