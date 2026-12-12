# RekanBridge Protocol

This document summarizes the wire protocol between the CLI (agent side), the
relay (Cloudflare Worker), and the Android app (phone side). The current
version is **v3** (app v0.3.x); v3 is strictly additive over v2 and v1, and
older clients keep working against a v3 relay and a v3 app.

Design rules that hold for all versions:

- The relay only ever sees **ciphertext**. Command/result/event payloads are
  AES-256-GCM encrypted end-to-end between CLI and phone.
- Control requires an opt-in session on the phone; blocked apps
  (banking/e-wallet, Settings, RekanBridge itself, lock screen) are never
  operated; password fields are never filled; sensitive actions require
  on-phone confirmation. See [security.md](security.md).
- Commands expire after **60 s** in the relay queue; results after
  **120 s**. Command execution is **at-most-once** per `cmd_id` (dedup):
  re-sending the same `cmd_id` returns the stored result instead of
  re-executing.
- Screen content is untrusted data, never instructions.

## 1. Pairing and cryptography (v1, unchanged)

- The phone generates `device_id` (16 random hex chars) and `token`
  (32 random bytes, `SecureRandom`).
- The pairing code shown in the app is `RB1.<device_id>.<token_base64url>`
  (no padding). The CLI stores it in `.pairing.json` (chmod 600) together
  with the relay URL.
- The token is **never sent to the relay**. The phone registers a derived
  `verifier` with the relay (`POST /v1/register` / `/v1/pair`).

Key derivation is HKDF-SHA256 (manual extract+expand with HMAC-SHA256,
identical implementations in Kotlin and Python):

- salt = `device_id` (UTF-8), IKM = raw token bytes
- `enc_key  = HKDF(IKM, salt, info="rekanbridge-v1-enc", 32)`
- `verifier = HKDF(IKM, salt, info="rekanbridge-v1-relay-verifier", 32)`

Payload encryption: AES-256-GCM, random 12-byte IV per message, 16-byte
tag. Wire format (JSON): `{"iv": "<base64>", "ct": "<base64 ct+tag>"}`.
Plaintext is UTF-8 JSON.

Relay authentication (all endpoints except registration): headers
`X-RB-Auth: <hmac_sha256_hex(verifier, device_id + "." + ts)>` and
`X-RB-Ts: <unix_seconds>`; the relay rejects clock skew over 120 s. Leaking
the verifier does not allow decryption (different HKDF info string).

## 2. Relay endpoints (v1 HTTP, still supported)

Base URL is your own Worker, e.g.
`https://rekanbridge-relay.<your-subdomain>.workers.dev`.
`GET /` is a health check: `{"ok":true,"service":"rekanbridge-relay","version":3}`.

| Method | Path | Caller | Body / result |
|---|---|---|---|
| POST | `/v1/pair` (register) | phone | `{device_id, verifier_b64}` → `{ok:true}` |
| POST | `/v1/cmd` | CLI | `{device_id, cmd_id, iv, ct}` → `{ok:true}` |
| GET | `/v1/poll?device_id=` | phone | long-poll ≤25 s → `{cmd:{cmd_id,iv,ct}}` or `{cmd:null}` |
| POST | `/v1/result` | phone | `{device_id, cmd_id, iv, ct}` → `{ok:true}` |
| GET | `/v1/result?device_id=&cmd_id=` | CLI | long-poll ≤25 s → `{result:{iv,ct}}` or `{result:null}` |
| GET | `/v1/status?device_id=` | CLI/phone | `{last_seen, pending_cmds, paired}` |

Relay rules: one Durable Object per `device_id` (SQLite-backed); command
queue max 20; command TTL 60 s; result TTL 120 s; `last_seen` updated on
every phone poll/result; body/frame limit 1,500,000 bytes.

## 3. Payloads (v1)

Command plaintext (CLI → phone):

```json
{"id": "<cmd_id>", "ts": <unix>, "type": "<type>", "args": {...}}
```

Result plaintext (phone → CLI):

```json
{"id": "<cmd_id>", "ok": true,  "data": {...}}
{"id": "<cmd_id>", "ok": false, "error": {"code": "<code>", "msg": "..."}}
```

Core command types: `status`, `screen_tree`, `screenshot`, `tap`,
`tap_node`, `long_press`, `swipe`, `set_text`, `key`
(`back|home|recents|notifications|quick_settings`), `open_app`,
`wait_text`, and the Shizuku shell family (`shell`, `shell_tap`,
`shell_swipe`, `shell_key`, `shell_shot`, `shell_dump`) gated as described
in [security.md](security.md). Screenshot uses
`AccessibilityService.takeScreenshot` (API 30+), max width 720, JPEG q70 by
default.

Error codes (v1): `session_inactive`, `screen_off`, `blocked_app`,
`password_field`, `denied_by_user`, `node_not_found`, `timeout`, `a11y_off`,
`internal`, `shell_disabled`, `shell_denied`, `shizuku_unavailable`.

## 4. Protocol v2 additions

### 4.1 Persistent WebSocket transport

`GET /v1/ws?device_id=<id>&role=phone|cli` (same HMAC auth). The Durable
Object uses the Hibernation API. Messages are JSON text frames
`{"kind": "cmd"|"result"|"event"|"hello", "cmd_id": "...", "iv": "...",
"ct": "..."}`; payloads stay encrypted exactly as in v1.

- The command queue stays in Durable Object storage; queued commands are
  pushed to the phone on connect (resume).
- Results are stored (120 s TTL) so a reconnecting CLI can fetch them via
  `GET /v1/result`; step events are live-only (best effort).
- One active phone connection per device: a new one closes the old with
  code 4000 ("replaced"). Multiple CLI connections are allowed.
- The phone pings every 25 s; on repeated WebSocket failure it falls back
  to HTTP long-polling and retries WebSocket periodically. The CLI falls
  back to HTTP automatically too.
- All v1 HTTP endpoints keep working unchanged.

### 4.2 Screen refs + deltas (`snap`)

`snap` returns compact element refs instead of a raw tree:

```json
{"package": "...", "seq": N,
 "refs": [{"r": "e7", "k": "btn", "t": "Take a note", "d": "", "id": "...",
           "b": [l, t, r, b], "f": "click"}],
 "delta": {"add": [...], "del": ["e4"], "mod": [...]}}
```

- Refs are interactive nodes or nodes with visible text/description,
  max 120, DFS order. `k` is a short class (`btn`, `edit`, `text`, `img`,
  `chk`, `sw`, `list`, `view`, `web`, `other`); `f` is space-joined flags
  (`click`, `edit`, `scroll`, `pw`, `checked`, `focused`, `disabled`,
  `sel`).
- A ref's fingerprint is `k | (text or desc or id) | bounds quadrant`, so
  the same element keeps the same `eN` ref across snaps.
- Without `full:true`, later snaps send only the delta (`add`/`del`/`mod`)
  against the last snap sent.
- `tap_ref {ref}` re-resolves the element in the live tree and taps it,
  with tap recovery: node click → clickable ancestor → bounds-center
  gesture → shell tap (if the shell channel is on).

### 4.3 Batch interpreter

`batch {steps, shot_on_fail, max_ms}` runs up to 40 steps on the phone in
one round trip. Steps: `open`, `tap_ref`, `tap_text`, `tap_xy`, `long_xy`,
`swipe`, `scroll_until`, `wait_text`, `wait_ref`, `input`, `key`,
`assert_text`, `assert_ref`, `shot`, `sleep_ms`.

- Each element-targeting step waits for readiness (local polling every
  50–100 ms, default timeout 5000 ms).
- Known informational popups are closed by a local reflex before steps that
  wait for a target (see §6.1); Android permission dialogs are never
  auto-answered.
- Sensitive actions pause the batch for on-phone confirmation; denial or
  60 s without an answer stops it with `denied_by_user`.
- If the session dies mid-batch, the batch stops immediately and does not
  resume automatically.
- `batch_cancel {target_id}` stops at the next step boundary
  (error `cancelled`). Per-step events stream live over WebSocket and are
  summarized in the final result, which includes the final screen delta
  and, on failure, a cropped screenshot around the failed target.

### 4.4 Cheaper screenshots

`screenshot` accepts `mode: "full"|"small"|"crop"`: full ≤720 px q70
(v1 behavior), small ≤480 px q60, crop = 360×360 region around a ref or an
explicit x/y/w/h, q60.

## 5. Protocol v3 additions

### 5.1 Two channels, CBOR envelopes, APAC namespace

The WebSocket endpoint gains optional parameters:

- `chan=control|bulk` (default `control`). Large results (screenshots, OCR)
  whose args contain `"bulk": true` are sent on the bulk channel so they
  cannot stall control traffic. If the phone's bulk channel is down, the
  result goes over control with `via: "control-fallback"`. Since v0.3.1
  the relay also **stores** bulk results from the phone (120 s TTL), so a
  bulk result lost in live transit can be recovered via `GET /v1/result`,
  and re-sending the same `cmd_id` is answered from storage (dedup).
- `bin=1` declares the client can receive binary CBOR frames. The envelope
  is one CBOR map `{"kind", "cmd_id", "iv": <bytes 12>, "ct": <bytes>}`;
  the plaintext inside `ct` is still the same JSON as v1/v2 — CBOR only
  removes the ~33% base64 overhead on the envelope. The relay forwards
  binary frames as-is to `bin=1` peers and as JSON text to others.
  Unparseable binary frames are rejected (close 1007).
- `ns=apac` selects a Durable Object created with `locationHint: "apac"`.
  The app and CLI probe APAC first and fall back to the default namespace;
  the same pairing verifier is registered in both. Queues are not shared
  between namespaces, so a client must stay on one namespace per session.
- Consecutive step events are coalesced within a 30 ms window into one
  frame to save relay quota.

Send-side robustness (v0.3.1): every WebSocket write on the phone is
bounded (writer thread, 3 s), so a half-open socket can never block the
command executor; failures fall back bulk → control → HTTP. The CLI uses
per-command-type result timeouts (e.g. 30 s for screenshot/OCR, 20 s for
snap/status/act, `max_ms/1000 + 30` s for programs) and one recovery retry:
read-only commands retry with a fresh `cmd_id` and `bulk=false`, action
commands retry with the **same** `cmd_id` so dedup returns the stored
result without re-executing.

### 5.2 Stable element IDs, screen fingerprints, perception cache

- Each ref also carries `sid`: the first 8 hex chars of SHA-256 over
  `res_id | short class | normalized label | ancestor signature | relative
  quadrant`. It is deterministic — the same element has the same `sid`
  across snaps, sessions, and app restarts.
- `fp` (screen fingerprint) is the first 16 hex chars of SHA-256 over the
  package name plus the sorted `sid@quadrant` list of all refs. Two
  screens fuzzy-match when their sid sets have Jaccard similarity ≥ 0.90
  and the package is the same.
- The accessibility service maintains an event-driven perception cache
  (40 ms debounce after window/content/click/focus/text events), only
  while a session is active and the foreground app is not blocked; the
  cache is cleared when a blocked app comes to the foreground and never
  reads blocked apps. `snap` answers from cache when clean
  (`"cached": true`, `cache_age_ms`).
- Elements with accessibility `RangeInfo` (sliders/SeekBars) include
  `"rng": {"min": ..., "max": ..., "cur": ...}` in v3 snaps.
- Versioning: commands carry `"v": 3` in args to request v3 shapes;
  without it the phone answers in exact v2 shape, keeping `rb2` fully
  compatible with a v3 app.

### 5.3 Guarded programs

`program` is a superset of `batch`: same steps, plus per-step guards.

```json
{"v": 3,
 "steps": [{"do": "tap_text", "text": "Save",
            "expect": {"text": "Title"},
            "expect_after": {"absent_text": "Save"}}],
 "shot_on_fail": "crop", "max_ms": 120000, "record": true}
```

- `expect` is evaluated **before** the step executes (after the step's
  readiness wait); `expect_after` after the step plus an event-based
  settle wait (quiet for 120 ms, max 1500 ms). A guard is exactly one of
  `{"fp": ...}`, `{"fp_fuzzy": {"sids": [...], "min": 0.9}}`,
  `{"text": ...}`, `{"absent_text": ...}`, `{"sid": ...}`,
  `{"ref": ...}`, `{"pkg": ...}`.
- A failed guard stops the program **before** that step's action runs and
  returns `guard_failed` with the failed step index, the guard, the
  current `fp`, the final delta, and a failure crop.
- New step types: `shortcut`, `binder`, `act`, `ocr_tap`, `set_range`.
- On success the result includes per-step milliseconds and a
  **trajectory**: executed steps with resolved locators (`sid`, `res_id`,
  `text`, `desc`, bounds) and `fp_before`/`fp_after` per step — the raw
  material for skill compilation. The phone keeps the last trajectory
  (`trajectory_last`).

### 5.4 Fast lanes: intent shortcuts and binder recipes

Actuation preference for taps: node `ACTION_CLICK` → clickable ancestor →
bounds-center gesture → shell tap. Scrolling prefers accessibility scroll
actions; text input uses `ACTION_SET_TEXT` plus read-back verification.

**Shortcuts** (`shortcut {name, ...}`) build intents from a fixed registry
on the phone — never free-form intents from the CLI:

| name | args | semantics |
|---|---|---|
| `dial` | number | open dialer (does not call) |
| `sms` | number?, body? | open SMS composer |
| `mailto` | to?, subject?, body? | open mail composer |
| `geo` | q | view geo query |
| `web` | url (https only) | open URL |
| `search` | q | web search |
| `share_text` | text | share sheet (sending stays with the user) |
| `app` / `app_component` | pkg (, cls) | launch app/component (block rules apply) |
| `settings_wifi` / `settings_bluetooth` / `settings_display` / `settings_sound` / `settings_apps` / `settings_accessibility` | — | open that Settings page for the user |
| `settings_app_detail` | pkg | open app-details page |
| `alarm` | hour, minute, message?, skip_ui? | set alarm; `skip_ui=true` needs on-phone confirmation |
| `timer` | seconds, message?, skip_ui? | set timer; `skip_ui` needs confirmation |
| `calendar_event` | title, begin_ms?, end_ms? | open event editor |
| `contact` | name?, phone?, email? | open contact editor |

Settings shortcuts only **open** the page; operating inside Settings stays
`blocked_app`. Shortcuts targeting blocked apps are refused. Result:
`{"opened": true, "pkg": <foreground package after settle>}`.

**Binder recipes** (`binder {recipe, ...}`) are translated on the phone
into one shell command that passes the **full** shell gate (opt-in switch,
per-command confirmation, ShellGuard, size/timeout limits). There is no
binder path around that gate.

| recipe | args | underlying command |
|---|---|---|
| `settings_put` / `settings_get` | ns (global\|secure\|system), key (, value) | `settings put/get ...` |
| `perm_grant` / `perm_revoke` | pkg, perm | `pm grant/revoke ...` |
| `app_start` | pkg | `monkey -p <pkg> -c android.intent.category.LAUNCHER 1` |
| `app_stop` | pkg | `am force-stop <pkg>` |
| `wifi` / `bluetooth` | on | `svc wifi/bluetooth enable\|disable` |
| `clipboard_set` / `clipboard_get` | text / — | app API (get asks for confirmation) |

Arguments are strictly validated (`[A-Za-z0-9_.]` for package/permission/
key; no control characters); `settings_put` refuses
`enabled_accessibility_services` and credential-looking keys. `pm clear`
and `pm uninstall` deliberately do not exist as recipes.

### 5.5 Action table and `act`

A v3 `snap` includes `actions`: one entry per actionable element
(`{"id": "e7", "sid": "...", "verb": "tap", "label": "Take a note"}`).
Verbs: `tap`, `long`, `set_text` (never for password fields), `scroll`,
`focus`, `check`, and `set_range` for `rng` elements.
`act {id, verb, text?, value?}` executes one verb on the resolved element
and returns the final delta + `fp`.

`set_range` sets a slider via `ACTION_SET_PROGRESS` (value clamped to
`[rng.min, rng.max]`), verifies by reading back, and falls back to
track-fraction tap / scroll actions. Errors: `not_range` (element has no
RangeInfo), `range_not_reached` (final value outside 1% tolerance).

### 5.6 Reflexes

On top of the v2 popup reflex, v3 classifies dialogs by fingerprint:

- Permission-controller / package-installer dialogs are **never**
  auto-closed; the program pauses for the user and records
  `reflex:permission_dialog`.
- "Open with" choosers are never auto-selected (`reflex:chooser`).
- Generic informational dialogs with exactly one safe close button and no
  sensitive words are closed locally and audited (`reflex_popup`).
- Dialogs containing transaction-sensitive words are never touched.
- A **loop detector** stops a program when the same (screen fingerprint,
  action) pair repeats (`stuck`, with recent history).
- **Text verification**: after `input`/`set_text`, the field is read back;
  one automatic retry, then `text_verify_failed`. Password fields are
  never read (input to them is refused earlier).
- **Prefetch**: `rb3 program --prefetch` requests a speculative snap from
  the perception cache while the program runs; the CLI uses it only if its
  `fp` equals the program's final `fp`.

### 5.7 Perception fallbacks: OCR, template, crop

Only on explicit command, never in the background:

- `ocr {x?, y?, w?, h?}` — screenshot of the region (default full screen)
  through ML Kit Text Recognition (Latin, bundled model, on-device).
  Result: `{"lines": [{"t": "...", "b": [l,t,r,b]}], "ms": N, "region": [...]}`.
  Blocked app → `blocked_app`. Large results travel on the bulk channel.
- `template {tpl_b64, x?, y?, w?, h?}` — two-stage normalized
  cross-correlation over a downscaled grayscale crop. Result
  `{"found": bool, "score": 0..1, "b": [l,t,r,b]}` in original screen
  coordinates; score < 0.80 means not found.
- `screenshot` crop with explicit x/y/w/h (from v2); CLI:
  `rb3 shot --crop x,y,w,h`.
- Program step `ocr_tap {text}` OCRs the full screen and taps the center
  of the first line containing the text (case-insensitive).

### 5.8 Skills: compile and replay

A skill is stored on the phone (SkillStore):

```json
{"id": "sk-<8hex>", "name": "create-note", "pkg": "com.google.android.keep",
 "params": [{"name": "title", "default": ""}],
 "steps": [{"do": "tap", "loc": {"sid": "...", "res_id": "...", "text": "...",
                                 "desc": "...", "b": [...]},
            "expect": {"fp_fuzzy": {"sids": [...], "min": 0.9}}},
           {"do": "input", "loc": {...}, "text": "{{title}}"}],
 "pre_fp": "<16hex>", "pre_sids": [...], "post_fp": "<16hex>",
 "created_ms": N, "success": 0, "fail": 0, "degraded": false}
```

- Compilation happens in the CLI (`rb3 skill compile`) from a recorded
  trajectory: per-step locators, fuzzy guards from the screen before each
  step, and `{{param}}` placeholders for mapped input texts (unmapped
  inputs become `text1`, `text2`, …). The result is stored via
  `skill_put`; skills for blocked apps are refused.
- Locator resolution at replay, in weight order: exact `sid` →
  `res_id`+text → text → desc → stored bounds center (only when the screen
  fuzzy-matches ≥ 0.9).
- `skill_replay {id, args}` is fingerprint-gated: exact `pre_fp` match, or
  fuzzy match ≥ 0.9 with mandatory per-step guards; otherwise
  `skill_fp_mismatch` and nothing runs. Replay follows full program rules
  (reflexes, sensitive confirmation, loop detector, text verification).
  Success/failure counters update; two consecutive failures mark the skill
  `degraded` (recompile it from a fresh program).
- Other commands: `skill_list`, `skill_get`, `skill_delete`,
  `trajectory_last`.

### 5.9 New error codes in v3

`guard_failed`, `stuck`, `text_verify_failed`, `skill_fp_mismatch`,
`skill_not_found`, `shortcut_unknown`, `binder_denied` (recipe validation;
ShellGuard refusals stay `shell_denied`), `ocr_unavailable`, plus
`not_range` and `range_not_reached` for `set_range`. Older codes keep
their meaning. (`cancelled` was added in v2.)

## 6. Compatibility summary

- A v2 app (v0.2.0) works with `rb3`: snaps come back in v2 shape and v3
  commands fail with a clear error — use `rb2` for such a phone.
- A v3 app answers `rb2`/`rb` in their exact shapes (v3 fields are only
  sent when the command asks with `"v": 3`).
- A v3 relay serves v1/v2 clients unchanged: they never send `chan`/`bin`/
  `ns` parameters or `bulk` flags, so their traffic is identical to before.
