#!/usr/bin/env python3
"""Fake RekanBridge phone for end-to-end simulation tests (exact PROTOCOL.md protocol).

Creates its own pairing, POSTs /v1/pair, poll loop, decrypts commands,
replies with encrypted results. Security behavior mirrors the phone rules:
- open_app of a bank/e-wallet package & settings -> blocked_app
- set_text to a pw=true node -> password_field
- tap_node text not found -> node_not_found
- wait_text not found -> timeout

Note: the simulated app UI strings below intentionally stay in Indonesian
(they mimic an Indonesian-locale app; tests match on that exact text).
"""

import argparse
import base64
import io
import json
import os
import secrets
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import rb  # noqa: E402

BLOCK_SUBSTRINGS = [
    "bca", "bri", "mandiri", "bni", "btn", "cimb", "danamon", "permata",
    "ovo", "dana", "gopay", "gojek", "shopeepay", "linkaja", "jenius",
    "blu", "seabank", "jago", "neo", "flip",
]
BLOCK_PACKAGES = {"com.android.settings", "com.rekanbridge.app"}


def sample_nodes():
    return [
        {"i": 0, "text": "", "desc": "", "id": "", "cls": "android.widget.FrameLayout",
         "b": [0, 0, 720, 1600], "click": False, "edit": False, "pw": False,
         "scroll": False, "checked": False, "enabled": True, "focused": False},
        {"i": 1, "text": "Selamat datang di FakeApp", "desc": "", "id": "com.example.fakeapp:id/title",
         "cls": "android.widget.TextView", "b": [48, 120, 672, 200], "click": False,
         "edit": False, "pw": False, "scroll": False, "checked": False,
         "enabled": True, "focused": False},
        {"i": 2, "text": "", "desc": "Email", "id": "com.example.fakeapp:id/email",
         "cls": "android.widget.EditText", "b": [48, 260, 672, 360], "click": True,
         "edit": True, "pw": False, "scroll": False, "checked": False,
         "enabled": True, "focused": True},
        {"i": 3, "text": "", "desc": "Kata sandi", "id": "com.example.fakeapp:id/password",
         "cls": "android.widget.EditText", "b": [48, 400, 672, 500], "click": True,
         "edit": True, "pw": True, "scroll": False, "checked": False,
         "enabled": True, "focused": False},
        {"i": 4, "text": "Masuk", "desc": "", "id": "com.example.fakeapp:id/login",
         "cls": "android.widget.Button", "b": [48, 560, 672, 660], "click": True,
         "edit": False, "pw": False, "scroll": False, "checked": False,
         "enabled": True, "focused": False},
        {"i": 5, "text": "Lupa kata sandi?", "desc": "", "id": "com.example.fakeapp:id/forgot",
         "cls": "android.widget.TextView", "b": [48, 700, 400, 760], "click": True,
         "edit": False, "pw": False, "scroll": False, "checked": False,
         "enabled": True, "focused": False},
        {"i": 6, "text": "Ingat saya", "desc": "", "id": "com.example.fakeapp:id/remember",
         "cls": "android.widget.CheckBox", "b": [48, 800, 360, 880], "click": True,
         "edit": False, "pw": False, "scroll": False, "checked": True,
         "enabled": True, "focused": False},
    ]


def make_jpeg():
    try:
        from PIL import Image, ImageDraw

        img = Image.new("RGB", (360, 640), (18, 24, 38))
        d = ImageDraw.Draw(img)
        d.rectangle([24, 60, 336, 120], fill=(30, 90, 70))
        d.text((36, 82), "FakeApp - layar simulasi", fill=(255, 255, 255))
        d.rectangle([24, 160, 336, 210], fill=(240, 240, 240))
        d.text((36, 178), "Email", fill=(40, 40, 40))
        d.rectangle([24, 230, 336, 280], fill=(240, 240, 240))
        d.text((36, 248), "Kata sandi", fill=(40, 40, 40))
        d.rectangle([24, 310, 336, 360], fill=(14, 124, 102))
        d.text((150, 328), "Masuk", fill=(255, 255, 255))
        buf = io.BytesIO()
        img.save(buf, "JPEG", quality=70)
        return 360, 640, buf.getvalue()
    except Exception:
        # Valid 1x1 JPEG (fallback when PIL is unavailable)
        raw = base64.b64decode(
            "/9j/4AAQSkZJRgABAQEAYABgAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0a"
            "HBwcJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIy"
            "MjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAABAAEDASIA"
            "AhEBAxEB/8QAFAABAAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/xAAUAQEA"
            "AAAAAAAAAAAAAAAAAAAAAP/EABQRAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AKp//2Q=="
        )
        return 1, 1, raw


def find_node(nodes, text=None, desc=None, node_id=None, nth=0):
    matches = []
    for n in nodes:
        if text and text.lower() not in (n.get("text") or "").lower():
            continue
        if desc and desc.lower() not in (n.get("desc") or "").lower():
            continue
        if node_id and node_id not in (n.get("id") or ""):
            continue
        matches.append(n)
    if not matches:
        return None
    return matches[min(nth or 0, len(matches) - 1)]


class FakePhone:
    def __init__(self, relay_url):
        self.relay = relay_url.rstrip("/")
        self.device_id = secrets.token_hex(8)  # 16 hex
        self.token = secrets.token_bytes(32)
        self.enc_key, self.verifier = rb.derive_keys(self.device_id, self.token)
        self.fg_package = "com.example.fakeapp"
        self.handled = 0
        self.reply_cache = {}  # cmd_id -> (ok, data, error) for dedup

    @property
    def pairing_code(self):
        tok = base64.urlsafe_b64encode(self.token).decode().rstrip("=")
        return f"RB1.{self.device_id}.{tok}"

    def pair(self):
        status, body = rb.http_json(
            "POST",
            f"{self.relay}/v1/pair",
            body={"device_id": self.device_id, "verifier_b64": rb.b64e(self.verifier)},
        )
        if status != 200 or not body.get("ok"):
            raise SystemExit(f"pair failed: HTTP {status} {body}")
        print(f"PAIRED device_id={self.device_id}", flush=True)
        print(f"CODE {self.pairing_code}", flush=True)

    def reply(self, cmd_id, ok, data=None, error=None):
        self.reply_cache[cmd_id] = (ok, data, error)
        payload = {"id": cmd_id, "ok": ok}
        if ok:
            payload["data"] = data or {}
        else:
            payload["error"] = error
        wire = rb.encrypt_payload(self.enc_key, payload)
        # The result must get through: the CLI waits 120 s and the relay stores results
        # for 120 s, so retry the result POST for up to ~60 s if transport wobbles.
        deadline = time.time() + 60
        while True:
            try:
                status, body = rb.http_json(
                    "POST",
                    f"{self.relay}/v1/result",
                    self.verifier,
                    self.device_id,
                    {"device_id": self.device_id, "cmd_id": cmd_id,
                     "iv": wire["iv"], "ct": wire["ct"]},
                    retries=5,
                )
                if status == 200:
                    return
                print(f"result POST HTTP {status}: {body}", flush=True)
            except Exception as e:
                print(f"result POST failed: {type(e).__name__} {e}", flush=True)
            if time.time() >= deadline:
                print("result POST gave up after 60 s", flush=True)
                return
            time.sleep(3)

    def handle(self, cmd):
        cmd_id = cmd["id"]
        if cmd_id in self.reply_cache:
            # Duplicate command (resend): do not execute twice,
            # resend the same result.
            print(f"duplicate CMD {cmd.get('type')} id={cmd_id} — replying from cache", flush=True)
            ok, data, error = self.reply_cache[cmd_id]
            self.reply(cmd_id, ok, data, error)
            return
        ctype = cmd.get("type")
        args = cmd.get("args") or {}
        nodes = sample_nodes()
        print(f"CMD {ctype} args={json.dumps(args, ensure_ascii=False)}", flush=True)

        if ctype == "status":
            self.reply(cmd_id, True, {
                "session_active": True, "screen_on": True, "battery": 87,
                "a11y_on": True, "fg_package": self.fg_package,
                "shizuku_state": "ready", "shizuku_uid": 2000,
                "secure_settings": True, "shell_enabled": True,
                "ts": int(time.time()),
            })
        elif ctype == "shell":
            cmd = args.get("cmd") or ""
            lower = cmd.lower()
            if "keystore" in lower or "shared_prefs" in lower or "/data/data/com.whatsapp" in lower:
                self.reply(cmd_id, False, error={
                    "code": "shell_denied",
                    "msg": "Command touches credentials/private data (simulation)",
                })
            else:
                self.reply(cmd_id, True, {
                    "exit": 0, "stdout": f"simulated shell: {cmd}\n",
                    "stderr": "", "truncated": False, "timedOut": False,
                    "uid": 2000,
                })
        elif ctype in ("shell_tap", "shell_swipe", "shell_key"):
            self.reply(cmd_id, True, {
                "exit": 0, "stdout": "", "stderr": "",
                "truncated": False, "timedOut": False, "uid": 2000,
            })
        elif ctype == "shell_shot":
            w, h, raw = make_jpeg()
            self.reply(cmd_id, True, {
                "w": w, "h": h, "fmt": "jpeg",
                "b64": base64.b64encode(raw).decode(),
            })
        elif ctype == "shell_dump":
            self.reply(cmd_id, True, {
                "xml": "<?xml version='1.0'?><hierarchy><node text='Simulasi' bounds='[0,0][720,1600]'/></hierarchy>",
            })
        elif ctype == "screen_tree":
            max_nodes = args.get("max_nodes") or 400
            self.reply(cmd_id, True, {
                "package": self.fg_package,
                "activity": "com.example.fakeapp.MainActivity",
                "nodes": nodes[:max_nodes],
            })
        elif ctype == "screenshot":
            w, h, raw = make_jpeg()
            self.reply(cmd_id, True, {
                "w": w, "h": h, "fmt": "jpeg",
                "b64": base64.b64encode(raw).decode(),
            })
        elif ctype in ("tap", "long_press", "swipe", "key"):
            self.reply(cmd_id, True, {})
        elif ctype == "tap_node":
            node = find_node(nodes, args.get("text"), args.get("desc"),
                             args.get("id"), args.get("nth"))
            if node is None:
                self.reply(cmd_id, False, error={
                    "code": "node_not_found",
                    "msg": "node not found on the simulated screen",
                })
            else:
                self.reply(cmd_id, True, {"node": node})
        elif ctype == "set_text":
            target = find_node(nodes, args.get("text_hint"), args.get("desc_hint"),
                               args.get("id_hint"))
            if target is None:
                target = next((n for n in nodes if n.get("focused")), None)
            if target is not None and target.get("pw"):
                self.reply(cmd_id, False, error={
                    "code": "password_field",
                    "msg": "password fields may only be filled by the user",
                })
            else:
                self.reply(cmd_id, True, {"mode": "set_text"})
        elif ctype == "open_app":
            pkg = (args.get("pkg") or "").lower()
            blocked = pkg in BLOCK_PACKAGES or any(s in pkg for s in BLOCK_SUBSTRINGS)
            if blocked:
                self.reply(cmd_id, False, error={
                    "code": "blocked_app",
                    "msg": f"package {pkg} is on the block list",
                })
            else:
                self.fg_package = pkg
                self.reply(cmd_id, True, {})
        elif ctype == "wait_text":
            node = find_node(nodes, text=args.get("text"))
            if node is None:
                self.reply(cmd_id, False, error={
                    "code": "timeout",
                    "msg": f"text {args.get('text')!r} did not appear",
                })
            else:
                self.reply(cmd_id, True, {"found": True, "node": node})
        else:
            self.reply(cmd_id, False, error={
                "code": "internal", "msg": f"unknown type: {ctype}",
            })
        self.handled += 1

    def run(self, max_cmds=0):
        self.pair()
        import urllib.parse

        q = urllib.parse.urlencode({"device_id": self.device_id})
        while True:
            try:
                # retries=1: the outer loop is the retry, so recovery is
                # fast and the auth ts always fresh.
                status, body = rb.http_json(
                    "GET", f"{self.relay}/v1/poll?{q}", self.verifier, self.device_id,
                    retries=1,
                )
            except Exception as e:
                print(f"poll failed: {type(e).__name__} {e}", flush=True)
                time.sleep(1)
                continue
            if status != 200:
                print(f"poll HTTP {status}: {body}", flush=True)
                time.sleep(2)
                continue
            cmd_wire = body.get("cmd")
            if not cmd_wire:
                continue
            try:
                cmd = rb.decrypt_payload(self.enc_key, cmd_wire)
            except Exception as e:
                print(f"command decryption failed: {e}", flush=True)
                continue
            try:
                self.handle(cmd)
            except Exception as e:
                # One transient failure must not kill the fake phone;
                # the CLI will time out on this command and the test marks it FAIL.
                print(f"handle {cmd.get('type')} failed: {type(e).__name__} {e}", flush=True)
                self.handled += 1
            if max_cmds and self.handled >= max_cmds:
                print(f"DONE handled={self.handled}", flush=True)
                return


def main():
    ap = argparse.ArgumentParser(description="Fake RekanBridge phone")
    ap.add_argument("--relay", required=True)
    ap.add_argument("--max-cmds", type=int, default=0,
                    help="stop after N commands (0 = forever)")
    a = ap.parse_args()
    FakePhone(a.relay).run(a.max_cmds)


if __name__ == "__main__":
    main()
