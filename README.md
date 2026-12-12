# RekanBridge

RekanBridge lets an AI agent (or any program you run) operate **your own
Android phone** from another machine — reading the screen, tapping, typing,
opening apps, and running multi-step tasks — while you stay in control.
Control only works during a session **you** switch on in the app, sensitive
actions ask for your confirmation on the phone, and banking/e-wallet apps,
Settings, and the lock screen are never operated.

Everything travels through a small relay that **you deploy yourself** on
Cloudflare Workers (free tier). Commands and results are encrypted
end-to-end with AES-256-GCM between the CLI and the phone, so the relay only
ever sees ciphertext.

<p align="center">
  <img src="docs/images/app-status.jpg" alt="RekanBridge app status screen" width="300">
  <img src="docs/images/control-pill.jpg" alt="Muse is controlling pill with Stop button" width="300">
</p>

```
+-------------------+        +-------------------------+        +-------------------+
|  Agent / CLI      |        |  Relay (your Cloudflare |        |  Android app      |
|  (rb3, Python)    | <----> |  Worker + Durable       | <----> |  (Accessibility   |
|                   |  WSS / |  Object, free tier)     |  WSS / |  Service)         |
|  holds pairing    |  HTTPS |                         |  HTTPS |                   |
|  token            |        |  sees ciphertext only   |        |  holds pairing    |
+-------------------+        +-------------------------+        |  token            |
        ^                                                         +-------------------+
        |                                                                 ^
        +--------- AES-256-GCM end-to-end (key from pairing token) -------+
```

The relay stores a queue of encrypted commands (60 s TTL) and encrypted
results (120 s TTL) per device, and authenticates both sides with an HMAC
derived from the pairing token. The token itself is never sent to the relay.
See [docs/protocol.md](docs/protocol.md) for the wire protocol and
[docs/security.md](docs/security.md) for the security model.

## Features (v0.3.2)

- **Screen refs + deltas** — `snap` returns a compact list of screen elements
  (`e7 btn 'Take a note' ...`) with stable element IDs (`sid`) and a screen
  fingerprint (`fp`); later snaps send only what changed. An enumerated
  action table (`e7 tap 'Take a note'`) makes single-step decisions cheap.
- **Guarded programs** — a JSON list of steps runs on the phone in one round
  trip. Each step can carry `expect` / `expect_after` guards (text present,
  package, fingerprint, …) that are checked **before** the step's action
  runs; a failed guard stops the program before anything wrong is tapped.
- **Skills: compile & replay** — a successful guarded program can be compiled
  into a named, parameterized skill stored on the phone. Replaying it later
  takes one network command and no agent reasoning; the phone refuses to
  replay when the screen no longer matches the skill's fingerprint.
- **Intent shortcuts** — 20 fixed shortcuts (dial, SMS, mail, geo, web,
  search, share text, open app, Settings pages, alarm, timer, calendar event,
  contact) built from a registry on the phone, not free-form intents.
- **Shizuku binder recipes** — a small set of privileged operations
  (settings put/get, permission grant/revoke, app start/stop, Wi-Fi/Bluetooth,
  clipboard) that go through the full shell gate (opt-in switch, per-command
  confirmation, deny-list). See [docs/security.md](docs/security.md).
- **On-device OCR** — ML Kit Text Recognition (Latin, bundled model) reads
  text from the screen or a cropped region, for canvas/WebView screens the
  accessibility tree cannot describe. Template matching (normalized
  cross-correlation) can locate a known image on screen.
- **Two WebSocket channels + CBOR** — a control channel and a bulk channel
  (screenshots, OCR results) with compact binary CBOR envelopes, automatic
  fallback to text frames and then to plain HTTPS long-polling.
- **Reflexes** — known informational popups ("Skip", "Later", …) are closed
  locally on the phone; Android permission dialogs are never auto-answered;
  a loop detector stops programs that repeat the same action on the same
  screen; typed text is read back and verified.
- **Sliders** — elements with accessibility range info expose `rng[min max
  cur]` and can be set precisely with the `set_range` verb.
- **Backward compatible** — protocol v3 is additive over v2/v1; the older
  `rb2`/`rb` CLIs and older app versions keep working against the same relay.

## Security and limits (summary)

- Control requires an **active session** you switched on in the app. The
  session ends when the screen turns off or locks, after 30 minutes without
  commands, or when you tap **Stop** on the "Muse is controlling" overlay
  pill (also in the persistent notification).
- **Blocked apps are never operated**: banking/e-wallet packages (matched by
  package-name substrings), Android Settings (`com.android.settings`),
  RekanBridge itself, and the lock screen/keyguard. Attempts return
  `blocked_app`. Shortcuts may *open* a Settings page for you, but nothing
  inside Settings is operated.
- **Password/PIN/OTP fields are never filled** by the agent
  (`password_field` error). You type those yourself.
- **Sensitive actions ask first**: tapping a button whose label contains a
  sensitive keyword (send, pay, transfer, delete, confirm, buy, checkout,
  withdraw, top up, and the Indonesian equivalents — detection is bilingual)
  pops a confirmation dialog on the phone: allow once / allow for this
  session / deny. No answer within 60 s counts as denial.
- Every action is written to an **in-app audit log** you can review.
- The optional **shell channel** (via Shizuku) is off by default, asks for
  confirmation per command showing the full command and UID, and is filtered
  by a deny-list (ShellGuard: credentials, other apps' private data,
  destructive commands). It runs as the Android shell user (UID 2000, or
  root if your Shizuku is rooted) — that still cannot read other apps'
  private data or see through the lock screen or `FLAG_SECURE` windows.
- The pairing code is a secret equivalent to a password for the phone while
  a session is active. Anyone holding it can control the phone during a
  session. Regenerate it in the app if it leaks.

Full details: [docs/security.md](docs/security.md).

## Prerequisites

- An Android phone, **Android 11 (API 30) or newer** recommended (the
  accessibility screenshot API needs API 30+; the app itself installs on
  API 26+ but screenshots will fail on older versions).
- A free **Cloudflare account** for your own relay.
- A computer (or VM/server) with **Python 3** for the CLI.
- Optional: **Shizuku** on the phone — makes enabling the accessibility
  service much easier (see below) and enables the binder recipes / shell
  channel. No root required.

## Step 1 — Deploy your own relay

The relay is a single Cloudflare Worker with one SQLite-backed Durable
Object per device. The free Workers plan is enough.

1. Create a free account at <https://dash.cloudflare.com/sign-up>.
2. Install Wrangler (Cloudflare's CLI), e.g. `npm install -g wrangler`
   (or use `npx wrangler` in the commands below).
3. From this repository:

   ```bash
   cd relay
   wrangler login     # opens a browser to authorize Wrangler
   wrangler deploy
   ```

   `relay/wrangler.toml` already declares the Durable Object binding and
   migration. Wrangler prints your relay URL, which looks like
   `https://rekanbridge-relay.<your-subdomain>.workers.dev`. **Write it
   down** — you will enter it in the app and pass it to the CLI.
4. Verify: open the URL in a browser or `curl` it. A healthy relay answers
   `{"ok":true,"service":"rekanbridge-relay","version":3}`.

Alternative: `relay/deploy.py` deploys the same Worker through the
Cloudflare API directly, using an API token from the environment:

```bash
export CLOUDFLARE_API_TOKEN=<your token with Workers edit permission>
export CLOUDFLARE_ACCOUNT_ID=<your account id>
python3 relay/deploy.py
```

> Use **your own** relay. Do not point the app at someone else's relay URL:
> whoever runs the relay cannot read your commands (they are encrypted), but
> they can see connection metadata and could deny service.

## Step 2 — Install the Android app

- If a release APK is published under this repository's **GitHub Releases**,
  download `RekanBridge-v0.3.2.apk` (or newer) and install it. Android will
  warn about installing from outside the Play Store; allow it for your
  browser/file manager.
- Or build it yourself from source — see
  [Building from source](#building-from-source).

Open the app once. It generates a device identity and shows a **pairing
code** of the form `RB1.<device_id>.<token>`, plus a field for your relay
URL.

## Step 3 — Enable the accessibility service

RekanBridge reads the screen and performs taps through an Android
Accessibility Service. Android restricts enabling accessibility for
sideloaded apps ("restricted settings"), so there are two paths:

### Path A — via Shizuku (recommended)

1. Install **Shizuku** (Play Store or its GitHub releases) and start it.
   Without root, start it via **Wireless debugging**: enable Developer
   options → Wireless debugging → "Pair device with pairing code", enter the
   6-digit code in Shizuku's notification, then tap **Start** in Shizuku.
   Wi-Fi must be on. You repeat this start step after every phone reboot;
   the accessibility activation itself persists.
2. In RekanBridge, tap **1. Open Shizuku app** if needed, then
   **2. Request Shizuku permission** and approve the dialog.
3. Tap **3. Set up everything via Shizuku**. Through Shizuku's privileged
   service the app grants itself `WRITE_SECURE_SETTINGS`, enables its own
   accessibility service, and requests battery-optimization exemption.
   A small keeper component (A11yKeeper) then re-enables the accessibility
   service automatically if the system turns it off, as long as you want it
   enabled.

### Path B — manual

1. In RekanBridge tap **Open accessibility settings**, choose RekanBridge,
   and turn it on.
2. If Android shows **"Restricted setting"** and refuses, go to
   Settings → Apps → RekanBridge → ⋮ (top right) → **Allow restricted
   settings**, then repeat step 1.

Also recommended on aggressive OEM battery managers (Realme, Xiaomi, Oppo,
Vivo, Samsung, …): allow **autostart** for RekanBridge, set its battery
usage to **Unrestricted / No restrictions**, and allow background popups if
the option exists, so confirmation dialogs can appear and the relay
connection is not killed. The app's main screen has shortcut buttons for
these settings pages.

## Step 4 — Pair the CLI with the phone

1. In the app, paste **your relay URL** into the relay field and tap
   **Save URL & register with relay**. The app registers a verifier derived
   from its token (the token itself never leaves the phone/CLI).
2. Copy the pairing code shown in the app (`RB1.<device_id>.<token>`).
   Treat it like a password; transfer it to your computer through a channel
   you trust.
3. Install the CLI dependencies and pair:

   ```bash
   cd RekanBridge            # this repository
   python3 -m venv cli/.venv
   cli/.venv/bin/pip install cryptography websockets
   ./rb3 pair "RB1.<device_id>.<token>" --relay https://rekanbridge-relay.<your-subdomain>.workers.dev
   ```

   Pairing is stored in `.pairing.json` next to the `rb3` wrapper
   (chmod 600). `rb`, `rb2`, and `rb3` share the same pairing file.
4. On the phone, turn on the **control session** switch ("Allow Muse to
   control"). The overlay pill **"Muse is controlling"** with a **Stop**
   button appears.
5. Check the connection:

   ```bash
   ./rb3 status    # relay + phone status: session, battery, foreground app
   ./rb3 snap      # what is on the screen right now
   ```

If pairing ever leaks, tap **Generate new code** in the app (new device ID
and token), save/register again, and re-pair the CLI. The old code stops
working.

## Using the CLI (`rb3`)

`rb3` is the current CLI (protocol v3). `rb2` (v2) and `rb` (v1) remain as
fallbacks/diagnostics and share the pairing. Exit codes: `0` success, `2`
the phone refused or the program failed, `1` transport/local error.

```bash
./rb3 status                      # relay + phone status
./rb3 snap [--full]               # screen refs + stable IDs + fingerprint + action table
./rb3 act e7                      # tap element e7 from the last snap
./rb3 act e7 long                 # long-press
./rb3 act e9 set_text --text "Hello"
./rb3 act e12 set_range 50        # set a slider (element shows rng[min max cur])
./rb3 program examples/guarded-program.json --prefetch --save-trajectory traj.json
./rb3 skill list                  # skills stored on the phone
./rb3 skill compile --name create-note --last --param 3:title --param 4:body
./rb3 skill replay create-note --arg title=Shopping --arg body="Milk, eggs"
./rb3 skill show <id>             # full skill definition
./rb3 skill delete <id>
./rb3 shortcut alarm hour=7 minute=30 message=Wake-up skip_ui=true
./rb3 shortcut web url=https://example.com
./rb3 binder settings_get ns=global key=screen_brightness   # needs shell channel on
./rb3 ocr                         # OCR the whole screen (ML Kit, on-device)
./rb3 ocr --crop 0,400,1080,600   # OCR a region (x,y,w,h in screen pixels)
./rb3 template button.jpg         # find a known image on screen
./rb3 shot --small                # screenshot (also: --crop x,y,w,h / --crop-ref e7)
./rb3 plan batch.json             # v2 batch (compatibility)
./rb3 watch                       # debug: print raw WebSocket events
# v1 verbs also work through rb3: screen, tap, tap-text, long, swipe, text,
# key, open, wait-text, shell, shell-shot, shell-dump, shell-tap, ...
```

Notes:

- Always `snap` before acting; element refs (`e7`) come from the latest
  snap. A stale ref fails with `node_not_found` — take a fresh snap.
- `shortcut alarm/timer ... skip_ui=true` changes device state, so the phone
  asks for confirmation. Other shortcuts only open a composer/page; sending
  remains your action. Settings shortcuts only open the page.
- `binder` recipes and `shell` require the optional shell channel to be
  switched on in the app and Shizuku running; each command asks for
  confirmation on the phone unless you chose "allow for this session".
- Ctrl-C during `program`/`plan`/`skill replay` sends a cancel; the phone
  stops at the next step boundary.

### Guarded programs

A guarded program is JSON: a list of steps, each optionally guarded. This
example creates a Google Keep note (see
[examples/guarded-program.json](examples/guarded-program.json)):

```json
{
  "steps": [
    { "do": "open", "pkg": "com.google.android.keep" },
    { "do": "wait_text", "text": "Search your notes", "timeout_ms": 8000,
      "expect_after": { "pkg": "com.google.android.keep" } },
    { "do": "tap_text", "desc": "Take a note",
      "expect": { "pkg": "com.google.android.keep" } },
    { "do": "input", "text": "Hello from RekanBridge", "desc_hint": "Title",
      "expect": { "text": "Title" } },
    { "do": "input", "text": "This note was created by a guarded program.",
      "desc_hint": "Note" },
    { "do": "assert_text", "text": "Hello from RekanBridge" },
    { "do": "key", "key": "back" },
    { "do": "key", "key": "back" }
  ],
  "shot_on_fail": "crop",
  "max_ms": 60000
}
```

Run it, then compile the successful run into a reusable skill:

```bash
./rb3 program examples/guarded-program.json --save-trajectory traj.json
./rb3 skill compile --name create-keep-note --from traj.json --param 3:title --param 4:body
./rb3 skill replay create-keep-note --arg title=Shopping --arg body="Milk, eggs"
```

Step vocabulary (from protocol v2/v3): `open`, `tap_ref`, `tap_text`,
`tap_xy`, `long_xy`, `swipe`, `scroll_until`, `wait_text`, `wait_ref`,
`input`, `key`, `assert_text`, `assert_ref`, `shot`, `sleep_ms`, plus v3
steps `shortcut`, `binder`, `act`, `ocr_tap`, and `set_range`. Guards
(`expect` / `expect_after`) accept exactly one of `{"text": ...}`,
`{"absent_text": ...}`, `{"pkg": ...}`, `{"sid": ...}`, `{"ref": ...}`,
`{"fp": ...}`, or `{"fp_fuzzy": {"sids": [...], "min": 0.9}}`. Maximum 40
steps per program. On failure the result includes the failed step, the
screen delta, and a cropped screenshot around the target
(`shot_on_fail: "crop"`).

Label text in steps (`"Take a note"`, `"Title"`, …) must match the language
your phone's apps display. Run `./rb3 snap` inside the target app to see the
exact labels.

## Troubleshooting (short version)

Full guide: [docs/troubleshooting.md](docs/troubleshooting.md).

- **`session_inactive`** — the session is off (switch off, screen
  locked/off, 30 min idle, or Stop pressed). Turn the session on in the app.
- **Phone never appears / stale `last_seen`** — check the phone's internet
  (airplane mode on?), open the app, check the relay URL saved in the app
  matches the CLI's, and exempt the app from battery optimization.
- **`blocked_app`** — banking/e-wallet/Settings/lock screen. By design; do
  that step yourself on the phone.
- **`password_field`** — the agent may not type passwords/PINs/OTPs. Type it
  yourself, then continue.
- **`denied_by_user`** — you denied (or didn't answer within 60 s) the
  on-phone confirmation. Re-run only with your agreement.
- **`guard_failed` / `skill_fp_mismatch`** — the screen is not what the
  program/skill expected. `snap` to see the current screen; fix the program
  or recompile the skill. Don't just loosen guards to force it through.
- **Shizuku stopped after reboot** — start Shizuku again via Wireless
  debugging (Path A above). Accessibility activation persists; the shell
  channel and binder recipes need Shizuku running.

## Building from source

The Android app is plain Kotlin with **no Gradle**: a shell script drives
`kotlinc` → `d8` → `aapt2` → `zipalign` → `apksigner` directly.

Requirements:

- **JDK 17**
- **Android SDK** with build-tools 34.0.0 and platform android-34
- **kotlinc** (Kotlin compiler) on disk
- Network access on first build (binary dependencies are downloaded, see
  below)

Steps:

1. Create **your own** signing key. Never use anyone else's keystore, and
   never commit yours:

   ```bash
   keytool -genkeypair -v -keystore android/rekanbridge-release.jks \
     -alias rekanbridge -keyalg RSA -keysize 2048 -validity 10000
   ```

   Then create `android/keystore.properties` (the build script sources it
   as shell variables):

   ```properties
   storeFile=rekanbridge-release.jks
   storePassword=<your store password>
   keyAlias=rekanbridge
   keyPassword=<your key password>
   ```

   Keep both files private and backed up: if you lose the key, you can
   never update your installed app again (Android requires the same
   signature for updates; you'd have to uninstall first).

2. Check the toolchain paths at the top of
   `android/build-release-v032.sh` (`JAVA_HOME`, `ANDROID_HOME`, build-tools
   and `kotlinc` locations) and adjust them to your machine.
3. Run it:

   ```bash
   bash android/build-release-v032.sh
   ```

   The script fails hard if any step fails, audits the dex for required
   entry classes, and verifies the signed APK.

Binary dependencies are **not** in this repository: `android/libs/` is
downloaded by the build script on first run — Shizuku 13.1.5 AARs
(`api`, `provider`, `aidl`) from Maven Central, and ML Kit Text Recognition
16.0.0 (bundled Latin model) plus its transitive AARs/JARs from Google Maven
(with Maven Central fallback). The ML Kit native libraries
(`libmlkit_google_ocr_pipeline.so`, arm64-v8a + armeabi-v7a) and OCR model
assets are packaged from those AARs.

The relay is a single file, `relay/src/index.js` (no build step). The CLI is
plain Python in `cli/` (`rb.py`, `rb2.py`, `rb3.py`, `cbor_min.py`) with
`cryptography` and `websockets` as the only third-party dependencies;
`fake_phone*.py` + `run_simulation*.py` are protocol simulators for testing
without a phone (they must use an isolated pairing file via
`RB_PAIRING_FILE=.pairing-sim.json` — never the real pairing).

## Repository structure

```
RekanBridge/
├── README.md                  this file
├── rb / rb2 / rb3             CLI entry wrappers (v1 / v2 / v3)
├── android/                   Android app (Kotlin, no Gradle)
│   ├── AndroidManifest.xml
│   ├── src/com/rekanbridge/app/   app source
│   ├── aidl/                  Shizuku privileged-service interface
│   ├── res/                   resources
│   └── build-release-v032.sh  release build script
├── cli/                       Python CLI + protocol simulators/tests
├── relay/                     Cloudflare Worker relay
│   ├── src/index.js
│   ├── wrangler.toml
│   └── deploy.py              alternative API-based deploy
├── examples/                  example guarded programs
├── programs/                  ready-made guarded programs
└── docs/
    ├── protocol.md            wire protocol (v3, with v2/v1 compatibility)
    ├── security.md            security model and limits
    └── troubleshooting.md     troubleshooting guide
```

## FAQ

**Can the relay read my commands or screen?**
No. Commands and results are AES-256-GCM encrypted with a key derived from
the pairing token, which only the phone and your CLI hold. The relay stores
and forwards ciphertext and authenticates requests with a separate HMAC
verifier that cannot decrypt anything. The relay operator can see metadata
(device ID, timing, sizes) and can refuse service — which is why you deploy
your own.

**Can it operate my banking or e-wallet app?**
No. Banking/e-wallet packages, Settings, RekanBridge itself, and the lock
screen are hard-blocked in the app (`blocked_app`), including screenshots
and OCR of those apps. There is no setting to turn this off.

**Does it need root?**
No. The accessibility service does the UI work. Shizuku (which itself runs
without root via Wireless debugging) is optional: it makes accessibility
activation easier and enables the opt-in shell channel/binder recipes at
shell UID 2000.

**What if I press Stop / lock the phone mid-task?**
The session ends immediately, running programs stop, and nothing resumes
automatically when you unlock. The agent must start again from a fresh
`snap` after you turn the session back on.

**The app UI is in English — will sensitive-action detection work on my
non-English phone?**
The app UI is English, but sensitive-keyword detection is bilingual
(Indonesian + English): buttons labeled e.g. "Kirim", "Bayar", "Hapus" or
"Send", "Pay", "Delete" all trigger the on-phone confirmation. Screen
labels in your own programs/skills still need to match your apps' display
language.

**Can I use it with an agent other than Muse?**
Yes. The CLI is a normal command-line program with JSON programs and clear
exit codes; any agent or script that can run shell commands can drive it.
The overlay pill reads "Muse is controlling" because that is who it was
built for, but nothing in the protocol is Claude-specific.

**What does it cost to run?**
The relay fits in Cloudflare's free Workers tier for personal use. There is
no other server. OCR runs on-device with a bundled model (no per-call API).

## License

[MIT](LICENSE)
