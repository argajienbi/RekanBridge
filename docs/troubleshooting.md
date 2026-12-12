# RekanBridge Troubleshooting

Start with `./rb3 status`: it shows relay reachability, when the phone was
last seen, whether a session is active, battery, accessibility state, and
the foreground package. Most problems are one of: session off, phone
offline/asleep, relay URL mismatch, or OEM battery killing.

## Connection problems

### `session_inactive`

The control session is off: the switch in the app is off, the screen is
off/locked, 30 minutes passed without commands, or Stop was pressed. This
is a hard stop by design — turn the session on in the app (screen on and
unlocked) and retry. If it happens mid-program, the program has already
stopped and will not resume; take a fresh `./rb3 snap` and start again.

### Phone never appears, `last_seen` is old, commands time out

- Is the phone online? Check **airplane mode** (easy to leave on with
  Wi-Fi toggled separately), Wi-Fi/mobile data, and that the relay URL
  opens in the phone's browser.
- Open the RekanBridge app once and check the status card: relay,
  transport, and pairing lines should look healthy. A stuck "last poll"
  time means the app cannot reach the relay.
- Make sure the **relay URL saved in the app** is exactly your relay's URL
  and matches the CLI's (`./rb3 pair ... --relay <url>` or `--relay`
  override). A typo'd subdomain pairs against a relay the phone never
  polls.
- **OEM battery savers** kill background apps aggressively (Realme/ColorOS,
  Xiaomi/MIUI, Oppo, Vivo, Samsung, …). Set RekanBridge battery usage to
  **Unrestricted / No restrictions**, allow **autostart**, and allow
  background popups. The app's main screen has buttons opening these
  settings pages. If the app keeps dying, also lock it in the recents
  screen if your OEM supports that.
- Clock skew: relay auth tolerates 120 s. If the computer's or phone's
  clock is off by more, you get auth errors (`bad_auth` / `stale_ts`).
  Fix the clock (automatic time) and retry; re-pair if it persists.
- Relay health: `curl https://rekanbridge-relay.<your-subdomain>.workers.dev/`
  should return `{"ok":true,"service":"rekanbridge-relay","version":3}`.
  If not, redeploy (`cd relay && wrangler deploy`).

### Everything works but only via `(via http)` / HTTP fallback

WebSocket is failing but HTTPS long-polling works, so commands still run,
just without live step events. Check `./rb3 watch` to see whether frames
arrive. Causes: an old relay deployment (redeploy the current
`relay/src/index.js`), a proxy/firewall blocking WebSocket upgrades, or an
old app version. `--no-ws` forces HTTP; `--no-bin` forces text frames if
you suspect CBOR issues.

### Screenshot/OCR result seems lost, then arrives late

Bulk results (screenshots, OCR) travel on a separate channel and are also
stored by the relay for HTTP recovery; the CLI retries once automatically
(read-only commands with a fresh command ID, actions with the same ID so
dedup prevents double execution). A single slow result on a flaky mobile
connection is normal; repeated stalls usually mean the phone's connection
is half-open (NAT timeout) — toggling Wi-Fi/airplane mode or reopening the
app forces a reconnect.

## Accessibility and Shizuku

### "Restricted setting" when enabling accessibility

Android blocks accessibility for sideloaded apps. Either:

- **Shizuku path (recommended):** start Shizuku, then in RekanBridge tap
  **2. Request Shizuku permission** and **3. Set up everything via
  Shizuku**. This enables accessibility without the blocked toggle and
  installs auto-recovery (`WRITE_SECURE_SETTINGS` + keeper).
- **Manual path:** Settings → Apps → RekanBridge → ⋮ → **Allow restricted
  settings**, then enable RekanBridge under Accessibility settings.

### `a11y_off` / accessibility keeps turning itself off

Some OEMs disable accessibility services for "unused" or battery-managed
apps. Re-enable it (Shizuku setup also restores it automatically via the
keeper), exempt RekanBridge from battery optimization, and allow
autostart. After an app update, check the accessibility toggle again.

### Shizuku unavailable (`shizuku_unavailable`) after reboot

Shizuku started via Wireless debugging does not survive a reboot. Start
it again: Wi-Fi on → Shizuku → **Start via Wireless debugging** → pair with
the 6-digit code if asked → **Start**. Accessibility activation persists
across reboots; only the shell channel and binder recipes need Shizuku
running. Also confirm RekanBridge still has Shizuku permission granted
inside the Shizuku app.

### `shell_disabled` / `shell_denied`

`shell_disabled`: the optional shell channel switch is off in the app —
turn it on there if you want binder recipes/shell commands; the agent
cannot turn it on remotely. `shell_denied`: ShellGuard rejected the
command (credentials, other apps' private data, destructive operations).
That is intentional; do not try to rephrase around it. `binder_denied`
means recipe argument validation failed (bad package/key/value).

## Refusals from the phone (by design)

### `blocked_app`

The foreground/target app is a banking/e-wallet app, Settings,
RekanBridge itself, or the lock screen. These are never operated —
including screenshots and OCR. Do that step yourself on the phone.
Settings shortcuts only open the page for you.

### `password_field`

The target field is a password/PIN/OTP field. The agent may never fill
those. Type it yourself on the phone, then let the agent continue.

### `denied_by_user`

You tapped Deny on the confirmation dialog, or didn't answer within
60 seconds. The action did not run. If a dialog is expected (sensitive
button, shell command, alarm with `skip_ui=true`), watch the phone and
answer; background-popup permission may be needed for the dialog to
appear over other apps.

### `screen_off`

Screen is off or locked. Wake and unlock the phone; sessions do not
survive screen-off.

## Program and skill failures

### `guard_failed`

A step's `expect`/`expect_after` guard did not match the actual screen,
so the step's action was **not** executed. Read the result (failed step,
guard, current fingerprint, screen delta, failure crop), run
`./rb3 snap --full` to see the real screen, and fix the program — usually
a label changed language, a popup intervened, or the app updated. Do not
just delete guards to force it through; they are what stops wrong taps.

### `skill_fp_mismatch`

The current screen does not match the skill's starting fingerprint, so
replay refused to run. Navigate to the screen the skill expects, or if
the app's UI changed permanently, run a fresh guarded program and
recompile the skill. `skill_not_found`: check `./rb3 skill list`.
A skill marked `degraded` failed replay twice in a row — recompile it
instead of retrying.

### `node_not_found` / stale refs

The element is not on the current screen, or the `eN` ref is from an older
snap. Take a fresh `./rb3 snap` (use `--full` after reconnects or
confusing deltas) and target elements from that. In programs, prefer
`tap_text` with stable labels and `wait_text`/`scroll_until` over fixed
coordinates.

### `stuck`

The loop detector saw the same action repeated on the same screen
fingerprint and stopped the program. Read the `history` in the result,
change approach (different target, scroll first, use a shortcut), and do
not re-run the identical program.

### `text_verify_failed`

After typing, the field content did not match what was requested, even
after one automatic retry — often the app auto-formats input (phone
numbers, dates, currency). `snap` to inspect the field and adjust the
input text to the app's format.

### `assert_failed` / program stops halfway

Steps before the failure **did** happen on the phone (a note may be half
written, a field filled). Read the step list and final delta to see where
things stand, then run a narrow follow-up program instead of restarting
from zero. Remember the first `key back` after typing only closes the
keyboard; exiting an editor usually needs two.

### `ocr_unavailable`

ML Kit failed to initialize on the phone. Fall back to
`./rb3 shot --crop x,y,w,h` and read the image. OCR is Latin-script only;
other scripts will not be recognized.

### `not_range` / `range_not_reached`

`set_range` targeted an element without range info, or the slider could
not be set within 1% tolerance. `snap` and look for elements showing
`rng[min max cur]`; use values in the element's own units (they are not
always 0–100).

## Pairing problems

- **"Not paired" in the CLI** — run `./rb3 pair "RB1...." --relay <your
  relay URL>` with the code from the app.
- **Relay says not paired / phone never registers** — in the app, save the
  relay URL and tap **Save URL & register with relay**; check the phone's
  internet.
- **Pairing leaked or phone replaced** — tap **Generate new code** in the
  app, save/register, and pair the CLI again. Old codes stop working.
- **Simulators** (`cli/run_simulation*.py`) must always run with
  `RB_PAIRING_FILE=.pairing-sim.json` so they never touch your real
  pairing.

## Still stuck?

Check the in-app audit log (what the phone actually executed and refused),
`./rb3 watch` for live transport frames, and the relay health endpoint.
When reporting a problem, include the app version, `./rb3 status` output,
and the exact error code — but never your pairing code.
