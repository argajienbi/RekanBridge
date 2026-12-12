# RekanBridge Security Model

RekanBridge gives a program on another machine the ability to see and
operate your phone's screen. That is powerful, so the design assumes the
agent, the network, and the relay may all misbehave, and puts the hard
limits **on the phone**, where the agent cannot override them.

## Trust boundaries

| Component | Trusted with | Not trusted with |
|---|---|---|
| Android app | Everything; enforces all limits below | — |
| CLI / agent machine | Pairing token; can request any action | Bypassing phone-side limits (it cannot) |
| Relay (your Cloudflare Worker) | Availability, connection metadata | Content: it only sees AES-256-GCM ciphertext |
| Network | Nothing | — (TLS to the relay + end-to-end encryption inside) |

## End-to-end encryption

- The phone generates a random 32-byte pairing token. The encryption key
  and the relay verifier are derived from it with HKDF-SHA256 using
  different info strings (`rekanbridge-v1-enc` vs
  `rekanbridge-v1-relay-verifier`), so the verifier the relay holds cannot
  decrypt payloads.
- Every command, result, and event payload is AES-256-GCM encrypted
  (random 12-byte IV per message) between CLI and phone. The relay stores
  and forwards ciphertext only, with short TTLs (commands 60 s, results
  120 s).
- Relay requests are authenticated with an HMAC of the verifier plus a
  timestamp (120 s tolerance), which prevents unauthenticated parties from
  injecting commands or reading queued ciphertext for your device ID.
- The pairing code (`RB1.<device_id>.<token>`) is therefore a secret
  equivalent to a password: anyone holding it can control the phone while
  a session is active. Keep `.pairing.json` private (the CLI writes it
  chmod 600), never commit it, and regenerate the code in the app if it
  leaks — the old code stops working immediately.
- Deploy **your own** relay. A third-party relay cannot read content, but
  it sees metadata (device ID, timing, message sizes, IP addresses) and
  can deny service.

## The session gate

Nothing is operated unless **all** of these hold:

- You switched the control session **on** in the app.
- The screen is on and unlocked.
- Fewer than 30 minutes have passed since the last command (idle timeout).
- You have not pressed **Stop**.

While a session is active the phone shows an overlay pill
("Muse is controlling") with a **Stop** button, plus a persistent
notification with a Stop action. Pressing Stop, turning the screen off, or
locking the phone ends the session immediately; running programs stop and
never resume automatically. Commands received while no session is active
are refused with `session_inactive` (a lightweight status answer is still
possible so the CLI can tell "phone offline" from "session off"; that
standby check can be turned off in the notification).

## Hard blocks (cannot be configured away)

These are enforced in the app for every command type — taps, typing,
screenshots, OCR, template matching, shortcuts, programs, and skill
replays alike:

- **Banking and e-wallet apps** are never operated. Detection is by
  package-name substring (a list of common Indonesian banks/e-wallets:
  bca, bri, mandiri, bni, btn, cimb, danamon, permata, ovo, dana, gopay,
  gojek, shopeepay, linkaja, jenius, blu, seabank, jago, neo, flip).
  Note this is a substring heuristic: it can over-block an unrelated app
  whose package happens to contain one of those strings, and a banking app
  whose package contains none of them would not be caught by this list
  alone — the sensitive-action confirmation below is the second line of
  defense. Attempts return `blocked_app`.
- **Android Settings** (`com.android.settings`) is never operated.
  Shortcuts may *open* a Settings page for you; nothing inside is tapped,
  read, or screenshotted by the agent.
- **RekanBridge itself** and the **lock screen / keyguard** are blocked.
- **Password, PIN, and OTP fields are never filled** (`password_field`),
  and their contents are never read back. Password elements get no
  `set_text` verb in the action table. You type secrets yourself; the
  agent continues afterwards.
- The perception cache never reads blocked apps and is cleared when a
  blocked app comes to the foreground.

## Sensitive-action confirmation

Tapping (or long-pressing) an element whose label contains a sensitive
keyword requires your confirmation in a dialog on the phone:
**allow once / allow for this session / deny**. "Allow for this session"
applies only to the same action pattern and only until the session ends.
No answer within 60 seconds counts as denial (`denied_by_user`), and the
running program/batch stops.

Keyword detection is **bilingual** (Indonesian + English), case-insensitive,
substring-based — e.g. *kirim, bayar, transfer, hapus, konfirmasi, setuju,
beli, tarik* and *send, pay, delete, confirm, agree, buy, checkout,
withdraw, top up*. The app UI itself is in English. Substring matching can
occasionally ask about a harmless button whose label merely contains a
keyword; that is deliberate (fail toward asking).

The same confirmation applies to state-changing shortcuts
(`alarm`/`timer` with `skip_ui=true`), clipboard reads via binder, and
every shell command (below). Android permission dialogs and "open with"
choosers are never answered automatically by reflexes.

## Audit log

Every executed action — commands, program steps, reflex popup closures,
confirmations and their outcomes, shell commands, session start/stop — is
recorded in an in-app audit log with time, type, summary, and result. You
can review exactly what was done on the phone.

## Optional shell channel (Shizuku) and its limits

The shell channel is **off by default** and separate from the session
switch. When you enable it, commands run through Shizuku's privileged
service as the Android shell user (**UID 2000**, or root 0 only if your
Shizuku itself runs as root). Binder recipes go through exactly the same
gate; there is no side channel around it.

Gate order for every shell/binder command:

1. Opt-in switch must be on (`shell_disabled` otherwise).
2. **ShellGuard** deny-list (`shell_denied`): credential access, other
   apps' private data, destructive commands (e.g. wiping, uninstalling,
   rebooting), and similar. The guard is a deny-list, not a sandbox —
   treat enabling the channel as granting shell-level power to whoever
   holds the pairing code during a session.
3. Blocked-foreground-app check where the accessibility service can see
   the foreground app.
4. **Per-command confirmation dialog** on the phone showing the full
   command and the UID it will run as (allow once / allow for this
   session / deny), unless you previously chose "allow for this session".

Limits: command ≤ 2048 bytes, timeout 30 s default (max 60 s), output
≤ 64 KiB (truncated flag set beyond that). Even with the shell channel,
UID 2000 cannot read other apps' private data, cannot see through the
lock screen or `FLAG_SECURE` windows (most banking apps), and cannot
change your lock-screen password. Do not expect "access to everything".

Shizuku itself must be started by you (via Wireless debugging, no root)
and re-started after each reboot. RekanBridge also uses Shizuku, with your
permission, to enable its own accessibility service and grant itself
`WRITE_SECURE_SETTINGS` so a keeper component can restore accessibility
if the system disables it. That permission is powerful; it is used only
to maintain the accessibility service's enabled state.

## What the agent can still do (know the blast radius)

Within an active session and outside the hard blocks, the agent can read
the screen (accessibility tree, screenshots, OCR), tap, type into
non-password fields, open apps, and run multi-step programs. That includes
reading messages and other on-screen content in apps you open. Only turn
the session on when you want that, watch the pill, and press Stop when
done. Programs carry guards and skills are fingerprint-gated so a stale
automation fails instead of tapping blindly, but guards are only as good
as the program author wrote them.

## Reporting issues

If you find a way to bypass the session gate, the hard blocks, the
password-field rule, or the confirmation dialogs, please report it to the
repository owner privately rather than publishing exploit details first.
