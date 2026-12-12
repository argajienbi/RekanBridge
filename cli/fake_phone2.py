#!/usr/bin/env python3
"""Fake RekanBridge v2 phone for simulation tests (PROTOCOL-V2.md contract).

Transport: phone WebSocket (primary) or HTTP long-poll v1 (--http).
Simulation brain (synchronous, shared by both transports):
- Screens change between steps: Keep list -> editor -> saved,
  "Lewati" popup, 30-item long list (scroll_until), FakeApp login
  (pw field + sensitive "Kirim" button).
- snap refs/delta exactly per §2 (fingerprint k|t/d/id|bounds quadrant).
- Batch interpreter §3: wait-ready polling, popup reflex §4, sensitive
  confirmation (allow/deny mode from the control file), session death
  mid-batch, batch_cancel, failure crop.
- Synthetic full/small/crop screenshots (valid JPEG via PIL).
- At-most-once cmd_id dedup (result cache + in-flight batch).

Control file (--control-file, JSON, re-read every command/step):
  {"confirm":"allow"|"deny", "session_active":bool, "screen_on":bool,
   "session_die_at_step":int|null, "popup":bool}

Note: simulated app UI strings and the sensitive/popup word lists stay in
Indonesian on purpose — they mimic an Indonesian-locale phone, and tests
match on that exact text.
"""

import argparse
import asyncio
import base64
import io
import json
import os
import secrets
import sys
import threading
import time
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import rb  # noqa: E402

BLOCK_SUBSTRINGS = [
    "bca", "bri", "mandiri", "bni", "btn", "cimb", "danamon", "permata",
    "ovo", "dana", "gopay", "gojek", "shopeepay", "linkaja", "jenius",
    "blu", "seabank", "jago", "neo", "flip",
]
BLOCK_PACKAGES = {"com.android.settings", "com.rekanbridge.app"}
SENSITIVE_WORDS = ["kirim", "bayar", "transfer", "hapus", "konfirmasi",
                   "setuju", "beli", "checkout", "tarik", "top up"]
POPUP_BUTTONS = ["lewati", "skip", "nanti saja", "lain kali",
                 "saya mengerti", "mengerti", "tutup"]
SCREEN_W, SCREEN_H = 720, 1600
KEEP_PKG = "com.google.android.keep"
FAKE_PKG = "com.example.fakeapp"
LONG_PKG = "com.example.longlist"


def node(i, text="", desc="", nid="", cls="android.widget.TextView",
         b=(0, 0, 0, 0), click=False, edit=False, pw=False, scroll=False,
         checked=False, checkable=False, enabled=True, focused=False,
         selected=False):
    return {"i": i, "text": text, "desc": desc, "id": nid, "cls": cls,
            "b": list(b), "click": click, "edit": edit, "pw": pw,
            "scroll": scroll, "checked": checked, "checkable": checkable,
            "enabled": enabled, "focused": focused, "selected": selected}


def kind_of(cls):
    c = (cls or "").rsplit(".", 1)[-1]
    return {"Button": "btn", "ImageButton": "btn", "EditText": "edit",
            "TextView": "text", "ImageView": "img", "CheckBox": "chk",
            "Switch": "sw", "RecyclerView": "list", "ListView": "list",
            "ScrollView": "list", "WebView": "web",
            "FrameLayout": "view", "LinearLayout": "view"}.get(c, "other")


def flags_of(n):
    f = []
    if n.get("click"):
        f.append("click")
    if n.get("edit"):
        f.append("edit")
    if n.get("scroll"):
        f.append("scroll")
    if n.get("pw"):
        f.append("pw")
    if n.get("checked"):
        f.append("checked")
    if n.get("focused"):
        f.append("focused")
    if n.get("enabled") is False:
        f.append("disabled")
    if n.get("selected"):
        f.append("sel")
    return " ".join(f)


def fingerprint(ref):
    b = ref["b"]
    label = ref.get("t") or ref.get("d") or ref.get("id") or ""
    return f"{ref['k']}|{label}|{round(b[0] / 80)},{round(b[1] / 80)}"


class StepError(Exception):
    def __init__(self, code, msg, bounds=None):
        super().__init__(msg)
        self.code = code
        self.msg = msg
        self.bounds = bounds


class Brain:
    """Simulated phone state + behavior. Synchronous; thread-safe enough
    (one batch at a time, guarded by the execution lock)."""

    def __init__(self, control_file=None):
        self.control_file = control_file
        self.lock = threading.RLock()
        self.screen = "home"
        self.fg_package = "com.example.launcher"
        self.ready_at = 0.0
        self.popup_at = None
        self.popup = None
        self.keyboard_open = False
        self.keep_notes = ["Belanja mingguan", "Ide hadiah Ibu"]
        self.editor = {"title": "", "body": "", "focus": "title"}
        self.fake = {"email": "", "sent": False}
        self.list_offset = 0
        self.list_selected = ""
        self.seq = 0
        self.ref_counter = 0
        self.fp_to_ref = {}
        self.ref_to_fp = {}
        self.last_sent = None  # ref -> refobj of the last snap sent
        self.audit = []
        self.batch_cancel = threading.Event()
        self.running_batch_id = None
        self.batch_exec_count = 0

    # ---------------------------------------------------------- control
    def control(self):
        c = {"confirm": "allow", "session_active": True, "screen_on": True,
             "session_die_at_step": None, "popup": True}
        if self.control_file and os.path.exists(self.control_file):
            try:
                with open(self.control_file, encoding="utf-8") as f:
                    c.update(json.load(f))
            except Exception:
                pass
        return c

    def log_audit(self, text):
        self.audit.append(text)
        print(f"AUDIT {text}", flush=True)

    # ---------------------------------------------------------- screens
    def current_nodes(self):
        if time.time() < self.ready_at:
            return [node(0, text="Memuat…", b=(280, 760, 440, 820))]
        nodes = []
        i = 0

        def add(**kw):
            nonlocal i
            nodes.append(node(i, **kw))
            i += 1

        if self.screen == "home":
            add(text="Layar Utama", b=(48, 120, 672, 200))
            add(text="10:24", b=(48, 220, 300, 290))
            add(text="Keep", desc="Keep", nid="launcher:id/keep",
                cls="android.widget.ImageView", b=(48, 400, 200, 552), click=True)
        elif self.screen == "keep_list":
            add(text="Catatan", b=(48, 100, 400, 170))
            add(desc="Telusuri catatan", nid=f"{KEEP_PKG}:id/search",
                cls="android.widget.EditText", b=(48, 190, 672, 270),
                click=True, edit=True)
            y = 320
            for title in self.keep_notes:
                add(text=title, nid=f"{KEEP_PKG}:id/note",
                    b=(48, y, 672, y + 110), click=True)
                y += 140
            add(desc="Buat catatan", nid=f"{KEEP_PKG}:id/fab",
                cls="android.widget.ImageButton", b=(560, 1380, 680, 1500),
                click=True)
        elif self.screen == "keep_editor":
            add(desc="Kembali", nid=f"{KEEP_PKG}:id/back",
                cls="android.widget.ImageButton", b=(24, 80, 120, 176),
                click=True)
            add(desc="Sematkan", nid=f"{KEEP_PKG}:id/pin",
                cls="android.widget.ImageButton", b=(600, 80, 696, 176),
                click=True)
            add(text=self.editor["title"], desc="Judul",
                nid=f"{KEEP_PKG}:id/title", cls="android.widget.EditText",
                b=(48, 220, 672, 320), click=True, edit=True,
                focused=self.editor["focus"] == "title")
            add(text=self.editor["body"], desc="Catatan",
                nid=f"{KEEP_PKG}:id/body", cls="android.widget.EditText",
                b=(48, 340, 672, 700), click=True, edit=True,
                focused=self.editor["focus"] == "body")
        elif self.screen == "fakeapp":
            add(text="Selamat datang di FakeApp",
                nid=f"{FAKE_PKG}:id/title", b=(48, 120, 672, 200))
            add(text=self.fake["email"], desc="Email",
                nid=f"{FAKE_PKG}:id/email", cls="android.widget.EditText",
                b=(48, 260, 672, 360), click=True, edit=True, focused=True)
            add(desc="Kata sandi", nid=f"{FAKE_PKG}:id/password",
                cls="android.widget.EditText", b=(48, 400, 672, 500),
                click=True, edit=True, pw=True)
            add(text="Masuk", nid=f"{FAKE_PKG}:id/login",
                cls="android.widget.Button", b=(48, 560, 672, 660), click=True)
            add(text="Kirim", nid=f"{FAKE_PKG}:id/send",
                cls="android.widget.Button", b=(48, 690, 672, 790), click=True)
            add(text="Ingat saya", nid=f"{FAKE_PKG}:id/remember",
                cls="android.widget.CheckBox", b=(48, 830, 360, 910),
                click=True, checkable=True, checked=True)
            if self.fake["sent"]:
                add(text="Terkirim", nid=f"{FAKE_PKG}:id/sent",
                    b=(48, 950, 672, 1010))
        elif self.screen == "longlist":
            add(text="Daftar Panjang", b=(48, 100, 672, 170))
            add(nid=f"{LONG_PKG}:id/list", cls="androidx.recyclerview.widget.RecyclerView",
                b=(0, 200, SCREEN_W, 1500), scroll=True)
            y = 220
            for n in range(self.list_offset, min(self.list_offset + 8, 30)):
                add(text=f"Item {n + 1:02d}", nid=f"{LONG_PKG}:id/item",
                    b=(48, y, 672, y + 150), click=True,
                    selected=(self.list_selected == f"Item {n + 1:02d}"))
                y += 160
            if self.list_selected:
                add(text=f"Selected: {self.list_selected}", b=(48, 1520, 672, 1580))

        if self.popup and self.popup_at and time.time() >= self.popup_at:
            add(text="Selamat datang di Keep", b=(96, 600, 624, 670))
            add(text="Simpan ide Anda di mana saja.", b=(96, 690, 624, 740))
            add(text="Lewati", nid=f"{KEEP_PKG}:id/skip",
                cls="android.widget.Button", b=(96, 780, 340, 870), click=True)
            add(text="Mulai", nid=f"{KEEP_PKG}:id/start",
                cls="android.widget.Button", b=(380, 780, 624, 870), click=True)
        return nodes

    def screen_tree(self):
        return {"package": self.fg_package,
                "activity": f"{self.fg_package}.MainActivity",
                "nodes": self.current_nodes()}

    # ---------------------------------------------------------- refs §2
    def build_refs(self):
        refs = []
        for n in self.current_nodes():
            b = n["b"]
            w, h = b[2] - b[0], b[3] - b[1]
            interactive = bool(n.get("click") or n.get("edit") or n.get("scroll")
                               or n.get("checkable"))
            labeled = bool((n.get("text") or n.get("desc"))
                           and 0 <= b[0] < SCREEN_W and 0 <= b[1] < SCREEN_H
                           and w > 0 and h > 0)
            if not (interactive or labeled):
                continue
            r = {"k": kind_of(n["cls"]), "t": n.get("text") or "",
                 "d": n.get("desc") or "", "id": n.get("id") or "",
                 "b": list(b), "f": flags_of(n)}
            fp = fingerprint(r)
            if fp not in self.fp_to_ref:
                self.ref_counter += 1
                ref = f"e{self.ref_counter}"
                self.fp_to_ref[fp] = ref
                self.ref_to_fp[ref] = fp
            r2 = {"r": self.fp_to_ref[fp]}
            r2.update(r)
            refs.append(r2)
            if len(refs) >= 120:
                break
        return refs

    def snap_data(self, full=False):
        with self.lock:
            self.seq += 1
            refs = self.build_refs()
            cur = {r["r"]: r for r in refs}
            if full or self.last_sent is None:
                data = {"package": self.fg_package, "seq": self.seq,
                        "refs": refs,
                        "delta": {"add": [], "del": [], "mod": []}}
            else:
                add = [r for rid, r in cur.items() if rid not in self.last_sent]
                dele = [rid for rid in self.last_sent if rid not in cur]
                mod = [r for rid, r in cur.items()
                       if rid in self.last_sent and any(
                           r[k] != self.last_sent[rid][k]
                           for k in ("t", "d", "b", "f", "k"))]
                data = {"package": self.fg_package, "seq": self.seq,
                        "refs": [],
                        "delta": {"add": add, "del": dele, "mod": mod}}
            self.last_sent = cur
            return data

    def reset_snap_state(self):
        with self.lock:
            self.last_sent = None

    def find_node(self, text=None, desc=None, node_id=None, nth=0):
        matches = []
        for n in self.current_nodes():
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

    def node_for_ref(self, ref):
        fp = self.ref_to_fp.get(ref)
        if not fp:
            return None
        for n in self.current_nodes():
            r = {"k": kind_of(n["cls"]), "t": n.get("text") or "",
                 "d": n.get("desc") or "", "id": n.get("id") or "",
                 "b": list(n["b"]), "f": flags_of(n)}
            if fingerprint(r) == fp:
                return n
        return None

    # ---------------------------------------------------------- basic actions
    def open_app(self, pkg):
        pkg = (pkg or "").lower()
        if pkg in BLOCK_PACKAGES or any(s in pkg for s in BLOCK_SUBSTRINGS):
            raise StepError("blocked_app", f"package {pkg} is on the block list")
        self.fg_package = pkg
        self.ready_at = time.time() + 0.25
        self.keyboard_open = False
        if pkg == KEEP_PKG:
            self.screen = "keep_list"
            if self.control().get("popup", True):
                self.popup = "welcome"
                self.popup_at = time.time() + 0.35
        elif pkg == FAKE_PKG:
            self.screen = "fakeapp"
        elif pkg == LONG_PKG:
            self.screen = "longlist"
            self.list_offset = 0
        else:
            self.screen = "home"

    def save_editor(self):
        title = self.editor["title"].strip()
        body = self.editor["body"].strip()
        label = title or (body.splitlines()[0] if body else "")
        if label and label not in self.keep_notes:
            self.keep_notes.insert(0, label)
        self.editor = {"title": "", "body": "", "focus": "title"}

    def tap_node(self, n):
        """Tap a node (already passed the sensitive check if needed). Returns a note."""
        text = (n.get("text") or "")
        desc = (n.get("desc") or "")
        nid = n.get("id") or ""
        if self.popup and text in ("Lewati", "Mulai"):
            self.popup = None
            self.popup_at = None
            self.log_audit(f"tap popup {text}")
            return f"popup {text} closed"
        if self.screen == "keep_list" and nid.endswith(":id/fab"):
            self.screen = "keep_editor"
            self.ready_at = time.time() + 0.2
            return "editor opened"
        if self.screen == "keep_editor" and nid.endswith(":id/back"):
            self.save_editor()
            self.screen = "keep_list"
            self.keyboard_open = False
            return "note saved"
        if self.screen == "fakeapp" and text == "Kirim":
            self.fake["sent"] = True
            return "sent"
        if self.screen == "longlist" and text.startswith("Item "):
            self.list_selected = text
            return f"selected {text}"
        if n.get("edit"):
            self.keyboard_open = True
            if self.screen == "keep_editor":
                self.editor["focus"] = "title" if nid.endswith(":id/title") else "body"
            return "field focused"
        return ""

    def confirm_sensitive(self, n):
        label = (n.get("text") or n.get("desc") or "").lower()
        if not any(w in label for w in SENSITIVE_WORDS):
            return None
        mode = self.control().get("confirm", "allow")
        self.log_audit(f"confirm_sensitive '{label}' -> {mode}")
        if mode == "deny":
            raise StepError("denied_by_user",
                            f"user denied the sensitive-action confirmation '{label}'",
                            bounds=n["b"])
        return "user confirmation: allow"

    def do_tap(self, n):
        note = self.confirm_sensitive(n)
        tap_note = self.tap_node(n)
        return "; ".join(x for x in (note, tap_note) if x)

    def do_input(self, text, text_hint=None, desc_hint=None, id_hint=None,
                 ref_hint=None):
        target = None
        if ref_hint:
            target = self.node_for_ref(ref_hint)
        if target is None and (text_hint or desc_hint or id_hint):
            target = self.find_node(text_hint, desc_hint, id_hint)
        if target is None:
            target = next((n for n in self.current_nodes()
                           if n.get("edit") and n.get("focused")), None)
        if target is None:
            target = next((n for n in self.current_nodes() if n.get("edit")), None)
        if target is None:
            raise StepError("node_not_found", "input field not found")
        if target.get("pw"):
            raise StepError("password_field",
                            "password fields may only be filled by the user",
                            bounds=target["b"])
        nid = target.get("id") or ""
        if self.screen == "keep_editor":
            if nid.endswith(":id/title"):
                self.editor["title"] = text
                self.editor["focus"] = "title"
            else:
                self.editor["body"] = text
                self.editor["focus"] = "body"
        elif self.screen == "fakeapp":
            self.fake["email"] = text
        self.keyboard_open = True
        return target

    def do_key(self, action):
        if action == "back":
            if self.keyboard_open:
                self.keyboard_open = False
                return "keyboard closed"
            if self.screen == "keep_editor":
                self.save_editor()
                self.screen = "keep_list"
                return "back to the list (saved)"
            self.screen = "home"
            self.fg_package = "com.example.launcher"
            return "to the home screen"
        if action == "home":
            self.screen = "home"
            self.fg_package = "com.example.launcher"
            self.keyboard_open = False
        return ""

    def do_swipe(self, x1, y1, x2, y2):
        if self.screen == "longlist":
            if y2 < y1:
                self.list_offset = min(self.list_offset + 6, 24)
            elif y2 > y1:
                self.list_offset = max(self.list_offset - 6, 0)
        return f"offset={self.list_offset}"

    # ---------------------------------------------------------- reflexes §4
    def reflex_popup(self, emit=None):
        """Close a known popup; return a note or None."""
        if not self.popup or not self.popup_at or time.time() < self.popup_at:
            return None
        nodes = self.current_nodes()
        has_info = any(n.get("text") and not n.get("click") for n in nodes
                       if n["b"][1] >= 600)
        for n in nodes:
            if not n.get("click"):
                continue
            label = (n.get("text") or "").strip().lower()
            if label in POPUP_BUTTONS or (label == "ok" and has_info):
                self.log_audit(f"reflex_popup '{n.get('text')}'")
                self.tap_node(n)
                note = f"reflex_popup: {n.get('text')}"
                if emit:
                    emit({"event": "reflex_popup", "text": n.get("text")})
                return note
        return None

    # ---------------------------------------------------------- screenshot §5
    def screenshot(self, mode="full", max_w=None, ref=None,
                   x=None, y=None, w=None, h=None):
        from PIL import Image, ImageDraw

        img = Image.new("RGB", (SCREEN_W, SCREEN_H), (18, 24, 38))
        d = ImageDraw.Draw(img)
        d.rectangle([0, 0, SCREEN_W, 80], fill=(14, 124, 102))
        d.text((24, 30), f"Simulation v2 — {self.screen} ({self.fg_package})",
               fill=(255, 255, 255))
        for n in self.current_nodes():
            b = n["b"]
            label = (n.get("text") or n.get("desc") or "")[:28]
            color = (30, 90, 70) if n.get("click") else (60, 70, 90)
            if n.get("pw"):
                color = (120, 60, 60)
            d.rectangle(b, outline=color, width=3)
            if label:
                d.text((b[0] + 8, b[1] + 8), label, fill=(255, 255, 255))
        if mode == "crop":
            if ref:
                n = self.node_for_ref(ref)
                if n is None:
                    raise StepError("node_not_found", f"ref {ref} not found")
                b = n["b"]
                cx, cy = (b[0] + b[2]) // 2, (b[1] + b[3]) // 2
                x, y, w, h = cx - 180, cy - 180, 360, 360
            x = max(0, min(int(x or 0), SCREEN_W - 1))
            y = max(0, min(int(y or 0), SCREEN_H - 1))
            w = max(1, min(int(w or 360), SCREEN_W - x))
            h = max(1, min(int(h or 360), SCREEN_H - y))
            img = img.crop((x, y, x + w, y + h))
            quality = 60
        elif mode == "small":
            img = img.resize((480, int(SCREEN_H * 480 / SCREEN_W)))
            quality = 60
        else:
            target_w = max_w or 720
            if target_w < SCREEN_W:
                img = img.resize((target_w, int(SCREEN_H * target_w / SCREEN_W)))
            quality = 70
        buf = io.BytesIO()
        img.save(buf, "JPEG", quality=quality)
        return {"w": img.width, "h": img.height, "fmt": "jpeg",
                "b64": base64.b64encode(buf.getvalue()).decode()}

    def crop_around(self, bounds):
        if bounds:
            cx, cy = (bounds[0] + bounds[2]) // 2, (bounds[1] + bounds[3]) // 2
        else:
            cx, cy = SCREEN_W // 2, SCREEN_H // 2
        return self.screenshot("crop", x=cx - 180, y=cy - 180, w=360, h=360)

    # ---------------------------------------------------------- batch §3
    def _wait_until(self, fn, timeout_ms):
        deadline = time.time() + timeout_ms / 1000
        while True:
            val = fn()
            if val is not None:
                return val
            if time.time() >= deadline:
                return None
            time.sleep(0.06)

    def run_batch(self, cmd_id, args, emit):
        """Run a batch; emit(event_plain) per step. Returns an envelope
        {ok, data, error}. Run on a separate thread by the transport."""
        with self.lock:
            self.batch_exec_count += 1
            self.running_batch_id = cmd_id
            self.batch_cancel.clear()
        print(f"BATCH_START id={cmd_id} exec={self.batch_exec_count}", flush=True)
        steps = args.get("steps") or []
        shot_on_fail = args.get("shot_on_fail", "crop")
        max_ms = min(int(args.get("max_ms", 120000)), 300000)
        if len(steps) > 40:
            return self._batch_result(cmd_id, [], 0, "internal",
                                      "batch exceeds 40 steps", shot_on_fail, None)
        results = []
        shots = []
        failed_at = None
        err_code, err_msg, err_bounds = None, "", None
        t_start = time.time()
        target_steps = {"tap_ref", "tap_text", "wait_text", "wait_ref",
                        "input", "scroll_until", "assert_text", "assert_ref"}
        try:
            for i, step in enumerate(steps):
                do = step.get("do")
                # Session death / screen off / cancel at a step boundary.
                ctl = self.control()
                if self.batch_cancel.is_set():
                    failed_at, err_code, err_msg = i, "cancelled", "batch cancelled"
                    break
                if ctl.get("session_die_at_step") == i:
                    ctl = dict(ctl, session_active=False)
                if not ctl.get("session_active", True):
                    failed_at, err_code, err_msg = i, "session_inactive", "control session died mid-batch"
                    break
                if not ctl.get("screen_on", True):
                    failed_at, err_code, err_msg = i, "screen_off", "screen turned off mid-batch"
                    break
                if (time.time() - t_start) * 1000 > max_ms:
                    failed_at, err_code, err_msg = i, "timeout", "batch exceeded max_ms"
                    break
                t0 = time.time()
                note = ""
                try:
                    if do in target_steps:
                        rnote = self.reflex_popup(emit)
                        if rnote:
                            note = rnote
                    step_note = self._exec_step(step, shots, i)
                    note = "; ".join(x for x in (note, step_note) if x)
                    if do == "open":
                        # A popup can appear right after open; reflexes
                        # run before the next target step.
                        pass
                    ms = int((time.time() - t0) * 1000)
                    rec = {"i": i, "do": do, "ok": True, "ms": ms}
                    if note:
                        rec["note"] = note
                    results.append(rec)
                    emit({"id": cmd_id, "event": "step", "i": i, "do": do,
                          "ok": True, "ms": ms, **({"note": note} if note else {})})
                except StepError as e:
                    ms = int((time.time() - t0) * 1000)
                    rec = {"i": i, "do": do, "ok": False, "ms": ms,
                           "error": e.code}
                    if note:
                        rec["note"] = note
                    results.append(rec)
                    emit({"id": cmd_id, "event": "step", "i": i, "do": do,
                          "ok": False, "ms": ms, "error": e.code,
                          **({"note": note} if note else {})})
                    failed_at, err_code, err_msg, err_bounds = i, e.code, e.msg, e.bounds
                    break
        finally:
            with self.lock:
                self.running_batch_id = None
        env = self._batch_result(cmd_id, results, failed_at, err_code,
                                 err_msg, shot_on_fail, err_bounds, shots)
        print(f"BATCH_END id={cmd_id} ok={env['ok']} failed_at={failed_at} "
              f"code={err_code}", flush=True)
        return env

    def _batch_result(self, cmd_id, results, failed_at, err_code, err_msg,
                      shot_on_fail, err_bounds, shots=None):
        snap = self.snap_data(full=False)
        data = {"steps": results, "failed_at": failed_at,
                "delta": snap["delta"], "package": snap["package"],
                "seq": snap["seq"]}
        if shots:
            data["shots"] = shots
        if failed_at is None and err_code is None:
            return {"ok": True, "data": data, "error": None}
        if shot_on_fail == "crop":
            try:
                data["crop"] = self.crop_around(err_bounds)
            except Exception:
                pass
        elif shot_on_fail == "full":
            try:
                data["shot"] = self.screenshot("full")
            except Exception:
                pass
        return {"ok": False, "data": data,
                "error": {"code": err_code or "internal", "msg": err_msg}}

    def _exec_step(self, step, shots, i):
        do = step.get("do")
        timeout = int(step.get("timeout_ms", 5000))
        if do == "open":
            self.open_app(step.get("pkg"))
            return f"open {step.get('pkg')}"
        if do == "tap_ref":
            ref = step.get("ref")
            n = self._wait_until(lambda: self.node_for_ref(ref), timeout)
            if n is None:
                raise StepError("node_not_found", f"ref {ref} not found")
            return self.do_tap(n)
        if do == "tap_text":
            n = self._wait_until(
                lambda: self.find_node(step.get("text"), step.get("desc"),
                                       step.get("id"), step.get("nth")), timeout)
            if n is None:
                raise StepError("node_not_found",
                                f"target {step.get('text') or step.get('desc')!r} not found")
            return self.do_tap(n)
        if do == "tap_xy":
            x, y = int(step["x"]), int(step["y"])
            hit = None
            for n in self.current_nodes():
                b = n["b"]
                if b[0] <= x <= b[2] and b[1] <= y <= b[3]:
                    hit = n
            if hit is not None and (hit.get("click") or hit.get("edit")):
                return self.do_tap(hit)
            return "tap on empty space"
        if do == "long_xy":
            return "long press"
        if do == "swipe":
            return self.do_swipe(int(step["x1"]), int(step["y1"]),
                                 int(step["x2"]), int(step["y2"]))
        if do == "scroll_until":
            return self._scroll_until(step)
        if do == "wait_text":
            n = self._wait_until(lambda: self.find_node(text=step.get("text"))
                                 or self.find_node(desc=step.get("text")), timeout)
            if n is None:
                raise StepError("timeout", f"text {step.get('text')!r} did not appear")
            return "text found"
        if do == "wait_ref":
            n = self._wait_until(lambda: self.node_for_ref(step.get("ref")), timeout)
            if n is None:
                raise StepError("timeout", f"ref {step.get('ref')} did not appear")
            return "ref found"
        if do == "input":
            def find_target():
                if step.get("ref_hint"):
                    return self.node_for_ref(step["ref_hint"])
                if step.get("text_hint") or step.get("desc_hint") or step.get("id_hint"):
                    return self.find_node(step.get("text_hint"),
                                          step.get("desc_hint"),
                                          step.get("id_hint"))
                return next((n for n in self.current_nodes() if n.get("edit")), None)

            if self._wait_until(find_target, timeout) is None:
                raise StepError("node_not_found", "input field not found")
            self.do_input(step.get("text", ""), step.get("text_hint"),
                          step.get("desc_hint"), step.get("id_hint"),
                          step.get("ref_hint"))
            return "text filled"
        if do == "key":
            return self.do_key(step.get("key") or step.get("action"))
        if do == "assert_text":
            n = self.find_node(text=step.get("text")) or self.find_node(desc=step.get("text"))
            if n is None:
                raise StepError("assert_failed",
                                f"assert_text failed: {step.get('text')!r} is absent")
            return "assert passed"
        if do == "assert_ref":
            if self.node_for_ref(step.get("ref")) is None:
                raise StepError("assert_failed",
                                f"assert_ref failed: {step.get('ref')} is absent")
            return "assert passed"
        if do == "shot":
            shot = self.screenshot(step.get("mode", "full"), ref=step.get("ref"))
            shot["i"] = i
            shots.append(shot)
            return f"shot {step.get('mode', 'full')}"
        if do == "sleep_ms":
            ms = min(int(step.get("ms", 0)), 5000)
            end = time.time() + ms / 1000
            while time.time() < end:
                time.sleep(0.05)
            return f"pause {ms}ms"
        raise StepError("internal", f"unknown do: {do}")

    def _scroll_until(self, step):
        max_swipes = int(step.get("max_swipes", 10))
        direction = step.get("dir", "down")
        swipes = 0
        while True:
            found = None
            if step.get("ref"):
                found = self.node_for_ref(step["ref"])
            elif step.get("text"):
                found = self.find_node(text=step["text"]) or self.find_node(desc=step["text"])
            if found is not None:
                return f"target found after {swipes} swipes"
            if swipes >= max_swipes:
                raise StepError("node_not_found",
                                f"scroll_until: target not found after {max_swipes} swipes")
            if direction == "down":
                self.do_swipe(360, 1200, 360, 400)
            else:
                self.do_swipe(360, 400, 360, 1200)
            swipes += 1
            time.sleep(0.05)

    # ---------------------------------------------------------- v1+v2 commands
    def handle(self, cmd, emit):
        """Return an envelope {ok,data,error}. Batches run synchronously
        here (the transport puts them on a thread)."""
        ctype = cmd.get("type")
        args = cmd.get("args") or {}
        cmd_id = cmd["id"]
        print(f"CMD {ctype} id={cmd_id} args={json.dumps(args, ensure_ascii=False)[:300]}",
              flush=True)

        if ctype == "status":
            ctl = self.control()
            return {"ok": True, "error": None, "data": {
                "session_active": bool(ctl.get("session_active", True)),
                "screen_on": bool(ctl.get("screen_on", True)),
                "battery": 87, "a11y_on": True,
                "fg_package": self.fg_package,
                "shizuku_state": "ready", "shizuku_uid": 2000,
                "secure_settings": True, "shell_enabled": True,
                "ts": int(time.time())}}

        ctl = self.control()
        if not ctl.get("session_active", True):
            return {"ok": False, "data": {}, "error": {
                "code": "session_inactive", "msg": "control session is not active"}}
        if not ctl.get("screen_on", True):
            return {"ok": False, "data": {}, "error": {
                "code": "screen_off", "msg": "screen off/locked"}}

        try:
            if ctype == "batch":
                return self.run_batch(cmd_id, args, emit)
            if ctype == "snap":
                return {"ok": True, "error": None,
                        "data": self.snap_data(full=bool(args.get("full")))}
            if ctype == "tap_ref":
                ref = args.get("ref")
                n = self.node_for_ref(ref)
                if n is None:
                    snap = self.snap_data(full=False)
                    return {"ok": False,
                            "data": {"delta": snap["delta"],
                                     "package": snap["package"],
                                     "seq": snap["seq"]},
                            "error": {"code": "node_not_found",
                                      "msg": f"ref {ref} not found"}}
                note = self.do_tap(n)
                snap = self.snap_data(full=False)
                return {"ok": True, "error": None,
                        "data": {"note": note, "delta": snap["delta"],
                                 "package": snap["package"], "seq": snap["seq"]}}
            if ctype == "screen_tree":
                data = self.screen_tree()
                if args.get("max_nodes"):
                    data["nodes"] = data["nodes"][:args["max_nodes"]]
                return {"ok": True, "error": None, "data": data}
            if ctype == "screenshot":
                mode = args.get("mode") or "full"
                return {"ok": True, "error": None, "data": self.screenshot(
                    mode, max_w=args.get("max_w"), ref=args.get("ref"),
                    x=args.get("x"), y=args.get("y"),
                    w=args.get("w"), h=args.get("h"))}
            if ctype == "tap":
                x, y = int(args["x"]), int(args["y"])
                hit = None
                for n in self.current_nodes():
                    b = n["b"]
                    if b[0] <= x <= b[2] and b[1] <= y <= b[3]:
                        hit = n
                if hit is not None and (hit.get("click") or hit.get("edit")):
                    self.do_tap(hit)
                return {"ok": True, "error": None, "data": {}}
            if ctype == "tap_node":
                n = self.find_node(args.get("text"), args.get("desc"),
                                   args.get("id"), args.get("nth"))
                if n is None:
                    raise StepError("node_not_found", "node not found")
                self.do_tap(n)
                return {"ok": True, "error": None, "data": {"node": n}}
            if ctype == "long_press":
                return {"ok": True, "error": None, "data": {}}
            if ctype == "swipe":
                self.do_swipe(int(args["x1"]), int(args["y1"]),
                              int(args["x2"]), int(args["y2"]))
                return {"ok": True, "error": None, "data": {}}
            if ctype == "set_text":
                self.do_input(args.get("text", ""), args.get("text_hint"),
                              args.get("desc_hint"), args.get("id_hint"))
                return {"ok": True, "error": None, "data": {"mode": "set_text"}}
            if ctype == "key":
                self.do_key(args.get("action"))
                return {"ok": True, "error": None, "data": {}}
            if ctype == "open_app":
                self.open_app(args.get("pkg"))
                return {"ok": True, "error": None, "data": {}}
            if ctype == "wait_text":
                timeout = int(args.get("timeout_ms", 15000))
                n = self._wait_until(lambda: self.find_node(text=args.get("text")),
                                     timeout)
                if n is None:
                    raise StepError("timeout",
                                    f"text {args.get('text')!r} did not appear")
                return {"ok": True, "error": None,
                        "data": {"found": True, "node": n}}
            if ctype == "shell":
                c = args.get("cmd") or ""
                if "keystore" in c.lower() or "shared_prefs" in c.lower():
                    raise StepError("shell_denied", "command touches credentials (simulation)")
                return {"ok": True, "error": None, "data": {
                    "exit": 0, "stdout": f"simulated shell: {c}\n", "stderr": "",
                    "truncated": False, "timedOut": False, "uid": 2000}}
            if ctype in ("shell_tap", "shell_swipe", "shell_key"):
                return {"ok": True, "error": None, "data": {
                    "exit": 0, "stdout": "", "stderr": "", "truncated": False,
                    "timedOut": False, "uid": 2000}}
            if ctype == "shell_shot":
                return {"ok": True, "error": None,
                        "data": self.screenshot("full", max_w=args.get("max_w"))}
            if ctype == "shell_dump":
                return {"ok": True, "error": None, "data": {
                    "xml": "<?xml version='1.0'?><hierarchy><node text='Simulasi v2' bounds='[0,0][720,1600]'/></hierarchy>"}}
            raise StepError("internal", f"unknown type: {ctype}")
        except StepError as e:
            return {"ok": False, "data": {},
                    "error": {"code": e.code, "msg": e.msg}}


class FakePhone2:
    def __init__(self, relay_url, device_id=None, token=None,
                 control_file=None, max_cmds=0):
        self.relay = relay_url.rstrip("/")
        self.device_id = device_id or secrets.token_hex(8)
        self.token = token or secrets.token_bytes(32)
        self.enc_key, self.verifier = rb.derive_keys(self.device_id, self.token)
        self.brain = Brain(control_file)
        self.max_cmds = max_cmds
        self.handled = 0
        self.reply_cache = {}     # cmd_id -> envelope (dedup)
        self.inflight = {}        # cmd_id -> completion threading.Event
        self._count_lock = threading.Lock()

    @property
    def pairing_code(self):
        tok = base64.urlsafe_b64encode(self.token).decode().rstrip("=")
        return f"RB1.{self.device_id}.{tok}"

    def pair(self):
        status, body = rb.http_json(
            "POST", f"{self.relay}/v1/pair",
            body={"device_id": self.device_id,
                  "verifier_b64": rb.b64e(self.verifier)})
        if status != 200 or not body.get("ok"):
            raise SystemExit(f"pair failed: HTTP {status} {body}")
        print(f"PAIRED device_id={self.device_id}", flush=True)
        print(f"CODE {self.pairing_code}", flush=True)

    def _bump(self):
        with self._count_lock:
            self.handled += 1
            return self.handled

    def execute(self, cmd, emit):
        """Execute with at-most-once dedup; return the envelope."""
        cmd_id = cmd["id"]
        if cmd.get("type") == "batch_cancel":
            target = (cmd.get("args") or {}).get("target_id")
            found = self.brain.running_batch_id == target
            if found:
                self.brain.batch_cancel.set()
            print(f"BATCH_CANCEL target={target} found={found}", flush=True)
            self._bump()
            return {"ok": True, "error": None,
                    "data": {"cancelled": found, "target_id": target}}
        if cmd_id in self.reply_cache:
            print(f"duplicate CMD {cmd.get('type')} id={cmd_id} — replying from cache",
                  flush=True)
            return self.reply_cache[cmd_id]
        if cmd_id in self.inflight:
            self.inflight[cmd_id].wait(timeout=330)
            return self.reply_cache.get(cmd_id) or {
                "ok": False, "data": {},
                "error": {"code": "internal", "msg": "inflight entry lost"}}
        done = threading.Event()
        self.inflight[cmd_id] = done
        try:
            env = self.brain.handle(cmd, emit)
        except Exception as e:
            env = {"ok": False, "data": {},
                   "error": {"code": "internal", "msg": f"{type(e).__name__}: {e}"}}
        self.reply_cache[cmd_id] = env
        done.set()
        self.inflight.pop(cmd_id, None)
        self._bump()
        return env

    # ---------------------------------------------------------- WS phone
    async def run_ws(self):
        import websockets

        self.pair()
        base = self.relay
        ws_base = ("wss://" + base[8:]) if base.startswith("https://") else \
            ("ws://" + base[7:]) if base.startswith("http://") else base
        url = f"{ws_base}/v1/ws?" + urllib.parse.urlencode(
            {"device_id": self.device_id, "role": "phone"})
        backoff = [1, 2, 5, 10, 30]
        attempt = 0
        while True:
            try:
                headers = {"User-Agent": "RekanBridge/1.0"}
                headers.update(rb.auth_headers(self.verifier, self.device_id))
                async with websockets.connect(
                        url, additional_headers=headers, max_size=2_000_000,
                        ping_interval=25, ping_timeout=20) as ws:
                    attempt = 0
                    self.brain.reset_snap_state()
                    print("WS_CONNECTED", flush=True)
                    loop = asyncio.get_event_loop()
                    send_lock = asyncio.Lock()

                    async def send_frame(kind, cmd_id, plain):
                        wire = rb.encrypt_payload(self.enc_key, plain)
                        frame = {"kind": kind, "cmd_id": cmd_id,
                                 "iv": wire["iv"], "ct": wire["ct"]}
                        async with send_lock:
                            await ws.send(json.dumps(frame))

                    def emit_for(cmd_id):
                        def emit(ev):
                            plain = dict(ev)
                            plain.setdefault("id", cmd_id)
                            print(f"EVENT {json.dumps(plain, ensure_ascii=False)}",
                                  flush=True)
                            asyncio.run_coroutine_threadsafe(
                                send_frame("event", cmd_id, plain), loop)
                        return emit

                    async def run_cmd(cmd):
                        cmd_id = cmd["id"]
                        env = await asyncio.to_thread(
                            self.execute, cmd, emit_for(cmd_id))
                        plain = {"id": cmd_id, "ok": env["ok"]}
                        if env["ok"]:
                            plain["data"] = env["data"]
                        else:
                            plain["error"] = env["error"]
                            if env.get("data"):
                                plain["data"] = env["data"]
                        await send_frame("result", cmd_id, plain)

                    tasks = []
                    async for raw in ws:
                        frame = json.loads(raw)
                        kind = frame.get("kind")
                        if kind == "hello":
                            print(f"HELLO pending={frame.get('pending')}",
                                  flush=True)
                            continue
                        if kind != "cmd":
                            continue
                        try:
                            cmd = rb.decrypt_payload(self.enc_key, frame)
                        except Exception as e:
                            print(f"command decryption failed: {e}", flush=True)
                            continue
                        if cmd.get("type") == "batch_cancel":
                            await run_cmd(cmd)
                        elif cmd.get("type") == "batch":
                            tasks.append(asyncio.ensure_future(run_cmd(cmd)))
                        else:
                            await run_cmd(cmd)
                        if self.max_cmds and self.handled >= self.max_cmds:
                            print(f"DONE handled={self.handled}", flush=True)
                            return
                    print("WS_CLOSED clean", flush=True)
            except Exception as e:
                code = getattr(e, "code", None)
                print(f"WS_CLOSED code={code} {type(e).__name__}: {e}", flush=True)
                if code == 4000:
                    print("WS_REPLACED stopping", flush=True)
                    return
            if self.max_cmds and self.handled >= self.max_cmds:
                print(f"DONE handled={self.handled}", flush=True)
                return
            delay = backoff[min(attempt, len(backoff) - 1)]
            attempt += 1
            await asyncio.sleep(delay)

    # ---------------------------------------------------------- HTTP phone
    def _reply_http(self, cmd_id, env):
        plain = {"id": cmd_id, "ok": env["ok"]}
        if env["ok"]:
            plain["data"] = env["data"]
        else:
            plain["error"] = env["error"]
            if env.get("data"):
                plain["data"] = env["data"]
        wire = rb.encrypt_payload(self.enc_key, plain)
        deadline = time.time() + 60
        while True:
            try:
                status, _body = rb.http_json(
                    "POST", f"{self.relay}/v1/result", self.verifier,
                    self.device_id,
                    {"device_id": self.device_id, "cmd_id": cmd_id,
                     "iv": wire["iv"], "ct": wire["ct"]}, retries=5)
                if status == 200:
                    return
            except Exception as e:
                print(f"result POST failed: {e}", flush=True)
            if time.time() >= deadline:
                return
            time.sleep(3)

    def run_http(self):
        self.pair()
        self.brain.reset_snap_state()
        print("HTTP_MODE long-poll v1", flush=True)
        q = urllib.parse.urlencode({"device_id": self.device_id})
        batch_threads = []
        while True:
            try:
                status, body = rb.http_json(
                    "GET", f"{self.relay}/v1/poll?{q}", self.verifier,
                    self.device_id, retries=1)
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

            def emit(ev):
                print(f"EVENT {json.dumps(ev, ensure_ascii=False)}", flush=True)

            if cmd.get("type") == "batch":
                def work(c=cmd):
                    env = self.execute(c, emit)
                    self._reply_http(c["id"], env)
                t = threading.Thread(target=work, daemon=True)
                t.start()
                batch_threads.append(t)
            else:
                env = self.execute(cmd, emit)
                self._reply_http(cmd["id"], env)
            if self.max_cmds and self.handled >= self.max_cmds:
                for t in batch_threads:
                    t.join(timeout=10)
                print(f"DONE handled={self.handled}", flush=True)
                return


def main():
    ap = argparse.ArgumentParser(description="Fake RekanBridge v2 phone")
    ap.add_argument("--relay", required=True)
    ap.add_argument("--max-cmds", type=int, default=0)
    ap.add_argument("--http", action="store_true", help="transport long-poll v1")
    ap.add_argument("--device-id", default=None)
    ap.add_argument("--token-b64", default=None,
                    help="base64url token (fixed identity for reconnect tests)")
    ap.add_argument("--control-file", default=None)
    a = ap.parse_args()
    token = rb.b64d(a.token_b64) if a.token_b64 else None
    phone = FakePhone2(a.relay, device_id=a.device_id, token=token,
                       control_file=a.control_file, max_cmds=a.max_cmds)
    if a.http:
        phone.run_http()
    else:
        asyncio.run(phone.run_ws())


if __name__ == "__main__":
    main()
