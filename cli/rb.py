#!/usr/bin/env python3
"""RekanBridge CLI — Muse side (VM). Contract: ../docs/PROTOCOL.md

Manual HKDF-SHA256 (HMAC) to stay identical to the Android implementation.
Command/result payload: AES-256-GCM, wire format {"iv": b64, "ct": b64}.
Relay auth: X-RB-Auth = hmac_sha256_hex(verifier, device_id + "." + ts).
"""

import argparse
import base64
import hashlib
import http.client
import hmac
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

BASE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
# Production pairing file. Simulations MUST override it via the RB_PAIRING_FILE env var
# (e.g. .pairing-sim.json) so they never touch the real phone pairing.
PAIRING_PATH = os.environ.get(
    "RB_PAIRING_FILE", os.path.join(BASE_DIR, ".pairing.json")
)
SHOTS_DIR = os.path.join(BASE_DIR, "shots")
RESULT_WAIT_S = 120
HTTP_TIMEOUT_S = 35


# ---------------------------------------------------------------- crypto

def hkdf_sha256(salt: bytes, ikm: bytes, info: bytes, length: int) -> bytes:
    """Manual HKDF-SHA256 (RFC 5869): extract then expand with HMAC-SHA256."""
    hash_len = 32
    if not salt:
        salt = b"\x00" * hash_len
    prk = hmac.new(salt, ikm, hashlib.sha256).digest()
    okm = b""
    t = b""
    counter = 1
    while len(okm) < length:
        t = hmac.new(prk, t + info + bytes([counter]), hashlib.sha256).digest()
        okm += t
        counter += 1
    return okm[:length]


def derive_keys(device_id: str, token: bytes):
    salt = device_id.encode("utf-8")
    enc_key = hkdf_sha256(salt, token, b"rekanbridge-v1-enc", 32)
    verifier = hkdf_sha256(salt, token, b"rekanbridge-v1-relay-verifier", 32)
    return enc_key, verifier


def b64e(data: bytes) -> str:
    return base64.b64encode(data).decode("ascii")


def b64d(s: str) -> bytes:
    """Accept standard base64 and base64url, with or without padding."""
    t = s.strip().replace("-", "+").replace("_", "/")
    t += "=" * (-len(t) % 4)
    return base64.b64decode(t, validate=False)


def encrypt_payload(enc_key: bytes, obj: dict) -> dict:
    iv = os.urandom(12)
    pt = json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    ct = AESGCM(enc_key).encrypt(iv, pt, None)
    return {"iv": b64e(iv), "ct": b64e(ct)}


def decrypt_payload(enc_key: bytes, wire: dict) -> dict:
    iv = b64d(wire["iv"])
    ct = b64d(wire["ct"])
    pt = AESGCM(enc_key).decrypt(iv, ct, None)
    return json.loads(pt.decode("utf-8"))


def auth_headers(verifier: bytes, device_id: str, ts: int = None) -> dict:
    if ts is None:
        ts = int(time.time())
    mac = hmac.new(
        verifier, f"{device_id}.{ts}".encode("utf-8"), hashlib.sha256
    ).hexdigest()
    return {"X-RB-Auth": mac, "X-RB-Ts": str(ts)}


# ---------------------------------------------------------------- pairing

class RBError(Exception):
    def __init__(self, msg, code=None, exit_code=1):
        super().__init__(msg)
        self.code = code
        self.exit_code = exit_code


def parse_pairing_code(code: str):
    parts = code.strip().split(".")
    if len(parts) != 3 or parts[0] != "RB1":
        raise RBError("invalid pairing code (format RB1.<device_id>.<token>)")
    device_id = parts[1].lower()
    if len(device_id) != 16 or any(c not in "0123456789abcdef" for c in device_id):
        raise RBError("invalid device_id in pairing code (must be 16 hex chars)")
    token_b64url = parts[2]
    try:
        token = b64d(token_b64url)
    except Exception:
        raise RBError("pairing-code token is not valid base64url")
    if len(token) != 32:
        raise RBError(f"token must be 32 bytes, got {len(token)} byte")
    return device_id, token_b64url, token


def save_pairing(device_id: str, token_b64url: str, relay_url: str):
    data = {
        "device_id": device_id,
        "token_b64url": token_b64url,
        "relay_url": relay_url.rstrip("/"),
    }
    fd = os.open(PAIRING_PATH, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(data, f, indent=2)
        f.write("\n")
    os.chmod(PAIRING_PATH, 0o600)
    return data


def load_pairing(relay_override=None):
    if not os.path.exists(PAIRING_PATH):
        raise RBError(
            f"not paired yet: {PAIRING_PATH} does not exist. "
            'Run: rb pair "<RB1 code...>" --relay <url>'
        )
    with open(PAIRING_PATH, encoding="utf-8") as f:
        data = json.load(f)
    relay_url = (relay_override or os.environ.get("RB_RELAY") or data["relay_url"]).rstrip("/")
    token = b64d(data["token_b64url"])
    enc_key, verifier = derive_keys(data["device_id"], token)
    return {
        "device_id": data["device_id"],
        "token": token,
        "relay_url": relay_url,
        "enc_key": enc_key,
        "verifier": verifier,
    }


# ---------------------------------------------------------------- HTTP relay

def _fresh_headers(verifier, device_id, extra=None):
    headers = {
        "Content-Type": "application/json",
        # The default urllib UA is rejected by the Cloudflare edge (403); an explicit UA is required.
        "User-Agent": "RekanBridge/1.0",
    }
    if verifier is not None and device_id is not None:
        headers.update(auth_headers(verifier, device_id))
    if extra:
        headers.update(extra)
    return headers


def _read_resumable(method, url, verifier, device_id, data):
    """One request attempt; a truncated GET is resumed via Range.

    The VM network path has been observed truncating large responses
    (screenshot results) mid-stream (IncompleteRead). The relay supports
    Range, so the remaining bytes are fetched without restarting from zero.
    Auth headers are made fresh for every chunk (120 s ts window).
    """
    req = urllib.request.Request(
        url, data=data, headers=_fresh_headers(verifier, device_id), method=method
    )
    with urllib.request.urlopen(req, timeout=HTTP_TIMEOUT_S) as resp:
        status = resp.status
        try:
            return status, resp.read()
        except http.client.IncompleteRead as e:
            if method != "GET":
                raise
            buf = bytearray(e.partial or b"")
            total = len(buf) + (e.expected or 0)
    # Resume the download from the last position.
    for _ in range(30):
        if total and len(buf) >= total:
            break
        headers = _fresh_headers(
            verifier, device_id, {"Range": f"bytes={len(buf)}-"}
        )
        req = urllib.request.Request(url, headers=headers, method="GET")
        with urllib.request.urlopen(req, timeout=HTTP_TIMEOUT_S) as resp:
            st = resp.status
            crange = resp.headers.get("Content-Range", "")
            if "/" in crange:
                try:
                    total = int(crange.rsplit("/", 1)[1])
                except ValueError:
                    pass
            try:
                chunk = resp.read()
                complete = True
            except http.client.IncompleteRead as e2:
                chunk = e2.partial or b""
                complete = False
            if st == 200:
                # Server ignored Range: this is the full body from the start.
                buf = bytearray(chunk)
                if complete:
                    total = len(buf)
            elif st == 206:
                buf += chunk
            else:
                raise RBError(f"Range resume failed: HTTP {st}")
            if complete and st == 206 and total and len(buf) >= total:
                break
    return status, bytes(buf[:total] if total else buf)


def http_json(method, url, verifier=None, device_id=None, body=None, retries=3):
    """HTTP JSON to the relay with retries for transient connection errors.

    Safe to retry: GETs are idempotent; POST /v1/cmd and /v1/result are
    idempotent per cmd_id (relay upsert/dedup), POST /v1/pair is idempotent
    for the same verifier. Auth headers are rebuilt per attempt so ts stays fresh.
    """
    data = None
    if body is not None:
        data = json.dumps(body).encode("utf-8")
    last_err = None
    for attempt in range(retries):
        try:
            status, raw = _read_resumable(method, url, verifier, device_id, data)
            return status, json.loads(raw.decode("utf-8"))
        except urllib.error.HTTPError as e:
            try:
                raw = e.read().decode("utf-8", errors="replace")
            except Exception:
                raw = ""
            try:
                parsed = json.loads(raw)
            except Exception:
                parsed = {"error": raw[:200]}
            return e.code, parsed
        except (
            urllib.error.URLError,
            TimeoutError,
            ConnectionError,
            OSError,
            http.client.HTTPException,  # including IncompleteRead & RemoteDisconnected
        ) as e:
            last_err = e
            if attempt + 1 < retries:
                time.sleep(1.5 * (attempt + 1))
    raise RBError(f"cannot reach relay {url}: {last_err}")


def relay_status(p):
    q = urllib.parse.urlencode({"device_id": p["device_id"]})
    status, body = http_json(
        "GET", f"{p['relay_url']}/v1/status?{q}", p["verifier"], p["device_id"]
    )
    if status != 200:
        raise RBError(f"relay /v1/status HTTP {status}: {body.get('error', body)}")
    return body


def _post_cmd(p, cmd_id, payload):
    wire = encrypt_payload(p["enc_key"], payload)
    status, body = http_json(
        "POST",
        f"{p['relay_url']}/v1/cmd",
        p["verifier"],
        p["device_id"],
        {"device_id": p["device_id"], "cmd_id": cmd_id, "iv": wire["iv"], "ct": wire["ct"]},
    )
    if status != 200:
        raise RBError(f"relay rejected the command (HTTP {status}): {body.get('error', body)}")


def send_command(p, cmd_type: str, args: dict) -> dict:
    cmd_id = uuid.uuid4().hex
    payload = {"id": cmd_id, "ts": int(time.time()), "type": cmd_type, "args": args}
    _post_cmd(p, cmd_id, payload)

    deadline = time.time() + RESULT_WAIT_S
    next_repost = time.time() + 20
    q = urllib.parse.urlencode({"device_id": p["device_id"], "cmd_id": cmd_id})
    while time.time() < deadline:
        if time.time() >= next_repost:
            # Commands expire at the relay after 60 s; if the phone has not picked it up
            # (e.g. the phone poll failed for a while), re-queue the same cmd_id.
            # The relay dedups: a cmd_id still queued / already having a result
            # is not duplicated; the phone dedups execution by cmd_id.
            try:
                _post_cmd(p, cmd_id, payload)
                next_repost = time.time() + 20
            except RBError:
                next_repost = time.time() + 5
        try:
            # retries=1: this outer loop is the retry, so repost checks stay frequent.
            status, body = http_json(
                "GET", f"{p['relay_url']}/v1/result?{q}", p["verifier"], p["device_id"],
                retries=1,
            )
        except RBError:
            # A transient transport hiccup is not a phone error; the result stays stored
            # at the relay (120 s TTL), so keep waiting until the deadline.
            time.sleep(2)
            continue
        if status != 200:
            raise RBError(f"relay /v1/result HTTP {status}: {body.get('error', body)}")
        result = body.get("result")
        if result:
            try:
                plain = decrypt_payload(p["enc_key"], result)
            except Exception as e:
                raise RBError(f"cannot decrypt the result from the phone: {e}")
            if plain.get("id") != cmd_id:
                raise RBError("result id does not match command id")
            if plain.get("ok"):
                return plain.get("data") or {}
            err = plain.get("error") or {}
            code = err.get("code", "internal")
            msg = err.get("msg", "")
            raise RBError(f"{code}: {msg}".strip(": "), code=code, exit_code=2)
    raise RBError(
        f"timeout {RESULT_WAIT_S} s waiting for a result from the phone "
        "(phone may be offline, session inactive, or a confirmation unanswered)",
        code="timeout",
        exit_code=2,
    )


# ---------------------------------------------------------------- display

def fmt_node(n):
    flags = []
    if n.get("click"):
        flags.append("click")
    if n.get("edit"):
        flags.append("edit")
    if n.get("pw"):
        flags.append("PW")
    if n.get("scroll"):
        flags.append("scroll")
    if n.get("checked"):
        flags.append("checked")
    if n.get("focused"):
        flags.append("focused")
    if n.get("enabled") is False:
        flags.append("disabled")
    label = n.get("text") or n.get("desc") or ""
    extra = ""
    if n.get("text") and n.get("desc"):
        extra = f" desc={n['desc']!r}"
    b = n.get("b") or [0, 0, 0, 0]
    cls = (n.get("cls") or "").rsplit(".", 1)[-1]
    return (
        f"[{n.get('i')}] {cls} {label!r}{extra} id={n.get('id') or '-'} "
        f"b={b} {' '.join(flags)}"
    ).rstrip()


def node_visible(n):
    return bool(
        n.get("text")
        or n.get("desc")
        or n.get("id")
        or n.get("click")
        or n.get("edit")
        or n.get("scroll")
    )


# ---------------------------------------------------------------- commands

def cmd_pair(a):
    device_id, token_b64url, _token = parse_pairing_code(a.code)
    relay = a.relay or os.environ.get("RB_RELAY")
    if not relay:
        raise RBError("relay URL required: rb pair \"<code>\" --relay https://...")
    save_pairing(device_id, token_b64url, relay)
    print(f"pairing saved: device_id={device_id} relay={relay.rstrip('/')}")
    print(f"file: {PAIRING_PATH} (chmod 600)")
    p = load_pairing()
    try:
        st = relay_status(p)
        print(f"relay status: paired={st.get('paired')} last_seen={st.get('last_seen')} "
              f"pending_cmds={st.get('pending_cmds')}")
        if not st.get("paired"):
            print("note: the relay has not seen a pairing from the phone yet — make sure the "
                  "RekanBridge app on the phone has registered (POST /v1/pair) and is online.")
    except RBError as e:
        print(f"note: pairing saved, but the relay check failed: {e}")


def cmd_status(a):
    p = load_pairing(a.relay)
    relay = relay_status(p)
    print(f"relay: paired={relay.get('paired')} last_seen={relay.get('last_seen')} "
          f"pending_cmds={relay.get('pending_cmds')}")
    data = send_command(p, "status", {})
    print(json.dumps(data, indent=2, ensure_ascii=False))
    return data


def cmd_screen(a):
    p = load_pairing(a.relay)
    args = {}
    if a.max_nodes:
        args["max_nodes"] = a.max_nodes
    data = send_command(p, "screen_tree", args)
    print(f"package={data.get('package')} activity={data.get('activity')}")
    nodes = data.get("nodes") or []
    shown = 0
    for n in nodes:
        if node_visible(n):
            print(fmt_node(n))
            shown += 1
    print(f"({shown} nodes shown of {len(nodes)} node)")
    return data


def cmd_shot(a):
    p = load_pairing(a.relay)
    data = send_command(p, "screenshot", {"max_w": a.max_w})
    raw = b64d(data["b64"])
    os.makedirs(SHOTS_DIR, exist_ok=True)
    if a.file:
        path = a.file
    else:
        path = os.path.join(SHOTS_DIR, time.strftime("%Y%m%d-%H%M%S") + ".jpg")
    with open(path, "wb") as f:
        f.write(raw)
    print(path)
    print(f"({data.get('w')}x{data.get('h')} {data.get('fmt')}, {len(raw)} byte)")
    return data


def cmd_tap(a):
    p = load_pairing(a.relay)
    send_command(p, "tap", {"x": a.x, "y": a.y})
    print(f"tap ({a.x},{a.y}) ok")


def cmd_tap_text(a):
    p = load_pairing(a.relay)
    args = {}
    if a.text:
        args["text"] = a.text
    if a.desc:
        args["desc"] = a.desc
    if a.id:
        args["id"] = a.id
    if a.nth is not None:
        args["nth"] = a.nth
    if not args:
        raise RBError("tap-text needs text or --desc/--id")
    data = send_command(p, "tap_node", args)
    node = data.get("node")
    print("tap_node ok" + (f": {fmt_node(node)}" if node else ""))


def cmd_long(a):
    p = load_pairing(a.relay)
    send_command(p, "long_press", {"x": a.x, "y": a.y})
    print(f"long_press ({a.x},{a.y}) ok")


def cmd_swipe(a):
    p = load_pairing(a.relay)
    args = {"x1": a.x1, "y1": a.y1, "x2": a.x2, "y2": a.y2}
    if a.dur:
        args["dur_ms"] = a.dur
    send_command(p, "swipe", args)
    print("swipe ok")


def cmd_text(a):
    p = load_pairing(a.relay)
    args = {"text": a.text}
    if a.text_hint:
        args["text_hint"] = a.text_hint
    if a.desc_hint:
        args["desc_hint"] = a.desc_hint
    if a.id_hint:
        args["id_hint"] = a.id_hint
    data = send_command(p, "set_text", args)
    print(f"set_text ok (mode={data.get('mode')})")


def cmd_key(a):
    p = load_pairing(a.relay)
    send_command(p, "key", {"action": a.action})
    print(f"key {a.action} ok")


def cmd_open(a):
    p = load_pairing(a.relay)
    send_command(p, "open_app", {"pkg": a.pkg})
    print(f"open_app {a.pkg} ok")


def cmd_wait_text(a):
    p = load_pairing(a.relay)
    data = send_command(
        p, "wait_text", {"text": a.text, "timeout_ms": int(a.timeout * 1000)}
    )
    node = data.get("node")
    print(f"found: {fmt_node(node) if node else a.text}")


def cmd_shell(a):
    p = load_pairing(a.relay)
    data = send_command(p, "shell", {"cmd": a.command, "timeout_s": a.timeout})
    print(f"uid={data.get('uid')} exit={data.get('exit')} "
          f"timedOut={data.get('timedOut')} truncated={data.get('truncated')}")
    if data.get("stdout"):
        print(data["stdout"], end="" if data["stdout"].endswith("\n") else "\n")
    if data.get("stderr"):
        print("--- stderr ---", file=sys.stderr)
        print(data["stderr"], file=sys.stderr, end="" if data["stderr"].endswith("\n") else "\n")
    return data


def cmd_shell_shot(a):
    p = load_pairing(a.relay)
    data = send_command(p, "shell_shot", {"max_w": a.max_w})
    raw = b64d(data["b64"])
    os.makedirs(SHOTS_DIR, exist_ok=True)
    path = a.file or os.path.join(
        SHOTS_DIR, time.strftime("%Y%m%d-%H%M%S") + "-shell.jpg")
    with open(path, "wb") as f:
        f.write(raw)
    print(path)
    print(f"({data.get('w')}x{data.get('h')} {data.get('fmt')}, {len(raw)} byte, via screencap shell)")
    return data


def cmd_shell_dump(a):
    p = load_pairing(a.relay)
    data = send_command(p, "shell_dump", {})
    xml = data.get("xml") or ""
    print(xml[:20000])
    print(f"({len(xml)} chars of uiautomator XML)")
    return data


def cmd_shell_tap(a):
    p = load_pairing(a.relay)
    send_command(p, "shell_tap", {"x": a.x, "y": a.y})
    print(f"shell_tap ({a.x},{a.y}) ok")


def cmd_shell_swipe(a):
    p = load_pairing(a.relay)
    args = {"x1": a.x1, "y1": a.y1, "x2": a.x2, "y2": a.y2}
    if a.dur:
        args["dur_ms"] = a.dur
    send_command(p, "shell_swipe", args)
    print("shell_swipe ok")


def cmd_shell_key(a):
    p = load_pairing(a.relay)
    send_command(p, "shell_key", {"action": a.action})
    print(f"shell_key {a.action} ok")


def main(argv=None):
    ap = argparse.ArgumentParser(prog="rb", description="RekanBridge CLI (Muse -> phone)")
    ap.add_argument("--relay", default=None, help="override relay URL")
    sub = ap.add_subparsers(dest="cmd", required=True)

    s = sub.add_parser("pair", help="save the RB1 pairing code from the phone")
    s.add_argument("code")
    s.add_argument("--relay", default=None)
    s.set_defaults(fn=cmd_pair)

    s = sub.add_parser("status", help="relay status + phone status")
    s.set_defaults(fn=cmd_status)

    s = sub.add_parser("screen", help="compact screen tree")
    s.add_argument("--max-nodes", type=int, default=None)
    s.set_defaults(fn=cmd_screen)

    s = sub.add_parser("shot", help="screenshot JPEG")
    s.add_argument("file", nargs="?", default=None)
    s.add_argument("--max-w", type=int, default=720)
    s.set_defaults(fn=cmd_shot)

    s = sub.add_parser("tap", help="tap coordinates")
    s.add_argument("x", type=int)
    s.add_argument("y", type=int)
    s.set_defaults(fn=cmd_tap)

    s = sub.add_parser("tap-text", help="tap a node by text/desc/id")
    s.add_argument("text", nargs="?", default=None)
    s.add_argument("--desc", default=None)
    s.add_argument("--id", default=None)
    s.add_argument("--nth", type=int, default=None)
    s.set_defaults(fn=cmd_tap_text)

    s = sub.add_parser("long", help="long-press coordinates")
    s.add_argument("x", type=int)
    s.add_argument("y", type=int)
    s.set_defaults(fn=cmd_long)

    s = sub.add_parser("swipe", help="swipe")
    s.add_argument("x1", type=int)
    s.add_argument("y1", type=int)
    s.add_argument("x2", type=int)
    s.add_argument("y2", type=int)
    s.add_argument("--dur", type=int, default=None)
    s.set_defaults(fn=cmd_swipe)

    s = sub.add_parser("text", help="type text into a field")
    s.add_argument("text")
    s.add_argument("--text-hint", default=None)
    s.add_argument("--desc-hint", default=None)
    s.add_argument("--id-hint", default=None)
    s.set_defaults(fn=cmd_text)

    s = sub.add_parser("key", help="system button")
    s.add_argument(
        "action",
        choices=["back", "home", "recents", "notifications", "quick_settings"],
    )
    s.set_defaults(fn=cmd_key)

    s = sub.add_parser("open", help="open an app by package")
    s.add_argument("pkg")
    s.set_defaults(fn=cmd_open)

    s = sub.add_parser("wait-text", help="wait for text to appear on screen")
    s.add_argument("text")
    s.add_argument("--timeout", type=float, default=15)
    s.set_defaults(fn=cmd_wait_text)

    s = sub.add_parser("shell", help="run a privileged shell command via Shizuku (confirmed on the phone)")
    s.add_argument("command")
    s.add_argument("--timeout", type=int, default=30)
    s.set_defaults(fn=cmd_shell)

    s = sub.add_parser("shell-shot", help="screenshot via shell screencap (fallback)")
    s.add_argument("file", nargs="?", default=None)
    s.add_argument("--max-w", type=int, default=720)
    s.set_defaults(fn=cmd_shell_shot)

    s = sub.add_parser("shell-dump", help="UI hierarchy via uiautomator dump (fallback)")
    s.set_defaults(fn=cmd_shell_dump)

    s = sub.add_parser("shell-tap", help="tap via shell input (fallback)")
    s.add_argument("x", type=int)
    s.add_argument("y", type=int)
    s.set_defaults(fn=cmd_shell_tap)

    s = sub.add_parser("shell-swipe", help="swipe via shell input (fallback)")
    s.add_argument("x1", type=int)
    s.add_argument("y1", type=int)
    s.add_argument("x2", type=int)
    s.add_argument("y2", type=int)
    s.add_argument("--dur", type=int, default=None)
    s.set_defaults(fn=cmd_shell_swipe)

    s = sub.add_parser("shell-key", help="button via shell input keyevent (fallback)")
    s.add_argument("action", choices=["back", "home", "recents", "enter", "delete", "power"])
    s.set_defaults(fn=cmd_shell_key)

    a = ap.parse_args(argv)
    # The global --relay is forwarded to subcommands without their own --relay
    if not hasattr(a, "relay") or a.relay is None:
        a.relay = getattr(a, "relay", None)
    try:
        a.fn(a)
    except RBError as e:
        print(f"ERROR {e}", file=sys.stderr)
        sys.exit(e.exit_code)
    except KeyboardInterrupt:
        sys.exit(130)


if __name__ == "__main__":
    main()
