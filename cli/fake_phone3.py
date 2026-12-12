#!/usr/bin/env python3
"""Fake RekanBridge v3 phone for simulation tests (PROTOCOL-V3.md contract).

Imitates the v3 phone-side contract on top of the v2 brain (fake_phone2.Brain):
- v3 snap: stable SHA-256 8hex sid, exact 16hex fp + fuzzy Jaccard, actions,
  v3 delta (del objects) vs v2 (del strings), dirty-flag perception cache +
  simulated 40ms debounce, prefetch snap from cache.
- guarded program §3: guard before the action (failure -> guard_failed,
  action not executed), expect_after after settle, recorded trajectory,
  v2 batches still run through the same engine.
- act §5, shortcut §4.1 (20-name registry), binder §4.2 through the full
  shell gate (sim switch + sim confirmation + same-pattern ShellGuard).
- skill §8: in-memory store, exact/fuzzy/mismatch fp gate, weighted
  locator, degraded after 2 consecutive failures.
- reflexes §6: informative popups closed locally, permission dialog pauses
  -> fails with a reflex:permission_dialog note (not closed), chooser does
  not choose, stuck-loop detector, text verifier (a sim field can reject
  the first set_text to test retry), event settle.
- Honest OCR MOCK: text lines come from known sim screen nodes (not ML Kit;
  real ML Kit exists only in the Android APK). Results carry mock:true.
- template: two-stage NCC over a generated sim bitmap.
- Transport: dual-channel WS (control+bulk) ns=apac + legacy control
  (simulated dual-homing so rb2 can still be tested against a v3 phone),
  CBOR binary frames bin=1 (text also accepted), bulk results on the bulk
  channel, dedup.

Control file (--control-file, JSON, re-read every command/step):
  {"confirm":"allow"|"deny", "session_active":bool, "screen_on":bool,
   "session_die_at_step":int|null, "popup":bool, "shell_enabled":bool,
   "permission":bool, "chooser":bool, "sticky_field":bool,
   "sticky_always":bool, "extra_note":bool, "seed_notes":int,
   "reset_token":int, "bulk_delay_ms":int}
reset_token change -> Keep state resets to seed_notes (for skill tests).

Note: simulated app UI strings (permission dialog, Settings labels, etc.)
stay in Indonesian on purpose — they mimic an Indonesian-locale phone.
"""

import argparse
import asyncio
import base64
import hashlib
import io
import json
import os
import re
import secrets
import sys
import threading
import time
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import rb  # noqa: E402
import cbor_min  # noqa: E402
import fake_phone2  # noqa: E402
from fake_phone2 import (  # noqa: E402
    Brain, StepError, node, kind_of, flags_of, fingerprint,
    BLOCK_PACKAGES, BLOCK_SUBSTRINGS, SENSITIVE_WORDS,
    SCREEN_W, SCREEN_H, KEEP_PKG, FAKE_PKG, LONG_PKG,
)

SETTINGS_PKG = "com.android.settings"
PERMISSION_PKG = "com.android.permissioncontroller"
POPUP_BUTTONS3 = ["lewati", "skip", "nanti saja", "lain kali",
                  "saya mengerti", "mengerti", "tutup", "oke", "baik"]
SHELL_DENY_PATTERNS = ["pm clear", "pm uninstall", "rm -rf /", "reboot",
                       "keystore", "shared_prefs", "credential", "shutdown"]
BINDER_FORBIDDEN_KEYS = {"enabled_accessibility_services"}
ARG_RE = re.compile(r"^[A-Za-z0-9_.]+$")
VALUE_RE = re.compile(r"^[A-Za-z0-9_.\-:/]+$")

SHORTCUTS = {
    "dial": ["number"], "sms": [], "mailto": [], "geo": ["q"],
    "web": ["url"], "search": ["q"], "share_text": ["text"],
    "app": ["pkg"], "app_component": ["pkg", "cls"],
    "settings_wifi": [], "settings_bluetooth": [], "settings_display": [],
    "settings_sound": [], "settings_apps": [], "settings_app_detail": ["pkg"],
    "settings_accessibility": [], "alarm": ["hour", "minute"],
    "timer": ["seconds"], "calendar_event": ["title"], "contact": [],
}
BINDER_RECIPES = ["settings_put", "settings_get", "perm_grant", "perm_revoke",
                  "app_start", "app_stop", "wifi", "bluetooth",
                  "clipboard_set", "clipboard_get"]


# --------------------------------------------------------------- sid/fp §2

def label_norm(n):
    # Stable label: edit fields use desc (hint) so the sid does not change
    # when field content changes; other elements use visible text or desc.
    if n.get("edit") and n.get("desc"):
        src = n["desc"]
    else:
        src = n.get("text") or n.get("desc") or ""
    return " ".join(src.lower().split())[:48]


def quad_rel(b):
    return f"{round(b[0] * 8 / SCREEN_W)},{round(b[1] * 8 / SCREEN_H)}"


def sid_of(n):
    # ancestor_sig "-": flat sim tree (no ancestors), deterministic.
    src = "|".join([n.get("id") or "", kind_of(n["cls"]), label_norm(n),
                    "-", quad_rel(n["b"])])
    return hashlib.sha256(src.encode("utf-8")).hexdigest()[:8]


def fp_of(pkg, refs):
    joined = ",".join(sorted(f"{r['sid']}@{r['quad']}" for r in refs))
    return hashlib.sha256(f"{pkg}|{joined}".encode("utf-8")).hexdigest()[:16]


def jaccard(a, b):
    sa, sb = set(a or []), set(b or [])
    if not sa and not sb:
        return 1.0
    union = sa | sb
    return len(sa & sb) / len(union) if union else 1.0


class Brain3(Brain):
    def __init__(self, control_file=None):
        super().__init__(control_file)
        self.skills = {}
        self.skill_consec_fail = {}
        self.last_trajectory = None
        self.clipboard = ""
        self.alarm = None
        self.timer = None
        self.settings_store = {}
        self.granted_perms = set()
        self.external = {}
        self.chooser = False
        self.checked_overrides = {}
        self.current_ns = "apac"
        self.program_exec_count = 0
        self._cache = None
        self._dirty = True
        self._dirty_at = time.time()
        self._sticky_attempts = {}
        self._reset_token_seen = 0
        self._last_input_note = ""
        self.range_overrides = {}
        self._last_range = None

    # ---------------------------------------------------------- control
    def control(self):
        c = {"confirm": "allow", "session_active": True, "screen_on": True,
             "session_die_at_step": None, "popup": True,
             "shell_enabled": True, "permission": False, "chooser": False,
             "sticky_field": False, "sticky_always": False,
             "extra_note": False, "seed_notes": 0, "reset_token": 0,
             "bulk_delay_ms": 0, "bulk_stall": False,
             "bulk_absent": False}
        if self.control_file and os.path.exists(self.control_file):
            try:
                with open(self.control_file, encoding="utf-8") as f:
                    c.update(json.load(f))
            except Exception:
                pass
        token = c.get("reset_token", 0)
        if token != self._reset_token_seen:
            self._reset_token_seen = token
            seed = int(c.get("seed_notes") or 0)
            if seed > 0:
                self.keep_notes = [f"Seed note {i:02d}" for i in range(1, seed + 1)]
            else:
                self.keep_notes = ["Belanja mingguan", "Ide hadiah Ibu"]
            self.editor = {"title": "", "body": "", "focus": "title"}
            self.screen = "keep_list"
            self.fg_package = KEEP_PKG
            self.ready_at = 0
            self.popup = None
            self.popup_at = None
            self.keyboard_open = False
            self.chooser = False
            self._sticky_attempts = {}
            self._mark_dirty()
        return c

    def _mark_dirty(self):
        self._dirty = True
        self._dirty_at = time.time()

    # ---------------------------------------------------------- screens
    def _permission_active(self):
        return bool(self.control().get("permission")) and self.screen != "settings"

    def _chooser_active(self):
        return self.chooser or bool(self.control().get("chooser"))

    def current_nodes(self):
        if time.time() < self.ready_at:
            return [node(0, text="Memuat…", b=(280, 760, 440, 820))]
        nodes = []
        i = 0

        def add(**kw):
            nonlocal i
            nodes.append(node(i, **kw))
            i += 1

        if self._permission_active():
            add(text="Izinkan aplikasi mengakses kamera?", b=(96, 600, 624, 700))
            add(text="Tolak", nid=f"{PERMISSION_PKG}:id/deny",
                cls="android.widget.Button", b=(96, 720, 340, 810), click=True)
            add(text="Izinkan", nid=f"{PERMISSION_PKG}:id/allow",
                cls="android.widget.Button", b=(380, 720, 624, 810), click=True)
            return nodes
        if self._chooser_active():
            add(text="Buka dengan", b=(96, 600, 624, 670))
            add(text="Keep", nid="android:id/chooser_keep",
                cls="android.widget.Button", b=(96, 690, 624, 780), click=True)
            add(text="FakeApp", nid="android:id/chooser_fake",
                cls="android.widget.Button", b=(96, 790, 624, 880), click=True)
            return nodes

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
                    b=(48, y, 672, y + 60), click=True)
                y += 65
            if self.control().get("extra_note"):
                add(text="Catatan ekstra", nid=f"{KEEP_PKG}:id/note",
                    b=(48, 1520, 672, 1590), click=True)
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
                click=True, checkable=True,
                checked=self.checked_overrides.get(f"{FAKE_PKG}:id/remember", True))
            if self.fake["sent"]:
                add(text="Terkirim", nid=f"{FAKE_PKG}:id/sent",
                    b=(48, 950, 672, 1010))
            add(text="Volume", nid=f"{FAKE_PKG}:id/volume",
                cls="android.widget.SeekBar", b=(48, 1040, 672, 1120),
                click=True)
            nodes[-1]["rng"] = {"min": -15.0, "max": 15.0,
                                "cur": self.range_overrides.get(
                                    f"{FAKE_PKG}:id/volume", 0.0)}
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
        elif self.screen == "settings":
            add(text="Setelan", b=(48, 100, 672, 170))
            y = 220
            for label in ("Wi-Fi", "Bluetooth", "Tampilan", "Suara", "Aplikasi"):
                add(text=label, nid=f"{SETTINGS_PKG}:id/item",
                    b=(48, y, 672, y + 110), click=True)
                y += 130
        elif self.screen == "clock":
            add(text="Jam", b=(48, 100, 672, 170))
            if self.alarm:
                add(text=f"Alarm {self.alarm['hour']:02d}:{self.alarm['minute']:02d}",
                    b=(48, 220, 672, 300))
                if self.alarm.get("message"):
                    add(text=self.alarm["message"], b=(48, 310, 672, 380))
            if self.timer:
                add(text=f"Timer {self.timer['seconds']} dtk", b=(48, 400, 672, 480))
        elif self.screen == "external":
            add(text=self.external.get("title", "Aplikasi eksternal"),
                b=(48, 100, 672, 170))
            if self.external.get("detail"):
                add(text=str(self.external["detail"])[:60], b=(48, 220, 672, 300))

        if self.popup and self.popup_at and time.time() >= self.popup_at \
                and self.screen not in ("settings",):
            add(text="Selamat datang di Keep", b=(96, 600, 624, 670))
            add(text="Simpan ide Anda di mana saja.", b=(96, 690, 624, 740))
            add(text="Lewati", nid=f"{KEEP_PKG}:id/skip",
                cls="android.widget.Button", b=(96, 780, 340, 870), click=True)
            add(text="Mulai", nid=f"{KEEP_PKG}:id/start",
                cls="android.widget.Button", b=(380, 780, 624, 870), click=True)
        return nodes

    def is_blocked_fg(self):
        pkg = (self.fg_package or "").lower()
        return pkg in BLOCK_PACKAGES or any(s in pkg for s in BLOCK_SUBSTRINGS)

    # ---------------------------------------------------------- refs/cache §2
    def build_refs3(self):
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
            fp2 = fingerprint(r)
            if fp2 not in self.fp_to_ref:
                self.ref_counter += 1
                ref = f"e{self.ref_counter}"
                self.fp_to_ref[fp2] = ref
                self.ref_to_fp[ref] = fp2
            r2 = {"r": self.fp_to_ref[fp2], "sid": sid_of(n), "quad": quad_rel(b),
                  "_edit": bool(n.get("edit")), "_pw": bool(n.get("pw")),
                  "_click": bool(n.get("click")), "_scroll": bool(n.get("scroll")),
                  "_checkable": bool(n.get("checkable"))}
            r2.update(r)
            if n.get("rng"):
                r2["rng"] = dict(n["rng"])
                r2["k"] = "seek"
                r2["f"] = (r2["f"] + " range").strip()
                r2["_range"] = True
            refs.append(r2)
            if len(refs) >= 120:
                break
        return refs

    def _volatile_state(self):
        popup_visible = bool(self.popup and self.popup_at
                             and time.time() >= self.popup_at)
        return (time.time() < self.ready_at, popup_visible,
                self._permission_active(), self._chooser_active(),
                bool(self.control().get("extra_note")))

    def _rebuild_cache(self):
        refs = self.build_refs3()
        self._cache = {"refs": refs, "fp": fp_of(self.fg_package, refs),
                       "sids": [r["sid"] for r in refs],
                       "pkg": self.fg_package, "at": time.time(),
                       "volatile": self._volatile_state()}
        self._dirty = False
        return self._cache

    def _ensure_cache(self):
        with self.lock:
            if self._cache is not None and not self._dirty \
                    and self._cache["volatile"] == self._volatile_state():
                return self._cache, True
            if self._dirty:
                wait = self._dirty_at + 0.04 - time.time()
                if wait > 0:
                    time.sleep(wait)  # simulated 40ms debounce
            return self._rebuild_cache(), False

    def _public_ref(self, r, v3):
        if v3:
            out = {"r": r["r"], "sid": r["sid"], "k": r["k"], "t": r["t"],
                   "d": r["d"], "id": r["id"], "b": r["b"], "f": r["f"]}
            if r.get("rng"):
                out["rng"] = dict(r["rng"])
            return out
        return {"r": r["r"], "k": r["k"], "t": r["t"], "d": r["d"],
                "id": r["id"], "b": r["b"], "f": r["f"]}

    def actions_of(self, refs):
        actions = []
        for r in refs:
            if r.get("_range"):
                verb = "set_range"
            elif r["_edit"] and not r["_pw"]:
                verb = "set_text"
            elif r["_checkable"]:
                verb = "check"
            elif r["_scroll"]:
                verb = "scroll"
            elif r["_click"]:
                verb = "tap"
            else:
                continue
            actions.append({"id": r["r"], "sid": r["sid"], "verb": verb,
                            "label": r["t"] or r["d"]})
        return actions

    def snap_data(self, full=False, v3=False, prefetch=False):
        with self.lock:
            cache, cached = self._ensure_cache()
            refs = cache["refs"]
            if prefetch:
                return {"package": cache["pkg"], "seq": self.seq,
                        "fp": cache["fp"], "cached": True,
                        "cache_age_ms": int((time.time() - cache["at"]) * 1000),
                        "refs": [self._public_ref(r, True) for r in refs],
                        "delta": {"add": [], "del": [], "mod": []},
                        "actions": self.actions_of(refs), "prefetch": True}
            self.seq += 1
            cur = {r["r"]: r for r in refs}
            if full or self.last_sent is None:
                data = {"package": cache["pkg"], "seq": self.seq,
                        "refs": [self._public_ref(r, v3) for r in refs],
                        "delta": {"add": [], "del": [], "mod": []}}
            else:
                add = [self._public_ref(r, v3) for rid, r in cur.items()
                       if rid not in self.last_sent]
                if v3:
                    dele = [{"r": rid, "sid": self.last_sent[rid]["sid"]}
                            for rid in self.last_sent if rid not in cur]
                else:
                    dele = [rid for rid in self.last_sent if rid not in cur]
                mod = [self._public_ref(r, v3) for rid, r in cur.items()
                       if rid in self.last_sent and any(
                           r[k] != self.last_sent[rid][k]
                           for k in ("t", "d", "b", "f", "k"))]
                data = {"package": cache["pkg"], "seq": self.seq, "refs": [],
                        "delta": {"add": add, "del": dele, "mod": mod}}
            self.last_sent = cur
            if v3:
                data["fp"] = cache["fp"]
                data["cached"] = cached
                data["cache_age_ms"] = int((time.time() - cache["at"]) * 1000)
                data["actions"] = self.actions_of(refs)
            return data

    def reset_snap_state(self):
        with self.lock:
            self.last_sent = None
            self._mark_dirty()

    def current_fp_sids(self):
        cache, _c = self._ensure_cache()
        return cache["fp"], list(cache["sids"]), cache["pkg"]

    def node_for_sid(self, sid):
        cache, _c = self._ensure_cache()
        for r in cache["refs"]:
            if r["sid"] == sid:
                return self.node_for_ref(r["r"])
        return None

    def resolve_id(self, id_str):
        n = self.node_for_ref(id_str)
        if n is not None:
            return n
        return self.node_for_sid(id_str)

    def resolve_loc(self, loc, fuzzy_ok=False):
        """Weighted locator §8.1. Returns a node, ('bounds',x,y), or None."""
        if not loc:
            return None
        cache, _c = self._ensure_cache()
        refs = cache["refs"]

        def node_of(r):
            return self.node_for_ref(r["r"])

        if loc.get("sid"):
            for r in refs:
                if r["sid"] == loc["sid"]:
                    return node_of(r)
        if loc.get("res_id") and loc.get("text"):
            for r in refs:
                if r["id"] == loc["res_id"] and r["t"] == loc["text"]:
                    return node_of(r)
        if loc.get("text"):
            for r in refs:
                if r["t"] == loc["text"] or (not r["t"] and r["d"] == loc["text"]):
                    return node_of(r)
        if loc.get("desc"):
            for r in refs:
                if r["d"] == loc["desc"]:
                    return node_of(r)
        if loc.get("res_id"):
            for r in refs:
                if r["id"] == loc["res_id"]:
                    return node_of(r)
        if fuzzy_ok and loc.get("b"):
            b = loc["b"]
            cx, cy = (b[0] + b[2]) // 2, (b[1] + b[3]) // 2
            hit = None
            for n in self.current_nodes():
                nb = n["b"]
                if nb[0] <= cx <= nb[2] and nb[1] <= cy <= nb[3] \
                        and (n.get("click") or n.get("edit")):
                    hit = n
            return hit if hit is not None else ("bounds", cx, cy)
        return None

    def loc_of_node(self, n):
        if n is None or isinstance(n, tuple):
            return {}
        return {"sid": sid_of(n), "res_id": n.get("id") or "",
                "text": n.get("text") or "", "desc": n.get("desc") or "",
                "b": list(n["b"])}

    # ---------------------------------------------------------- guard §3
    def eval_guard(self, guard):
        if not guard:
            return True, "ok"
        if len(guard) != 1:
            return False, f"guard must have exactly one key: {list(guard)}"
        key, val = next(iter(guard.items()))
        fp, sids, pkg = self.current_fp_sids()
        if key == "fp":
            return fp == val, f"fp {fp} vs {val}"
        if key == "fp_fuzzy":
            score = jaccard(sids, val.get("sids") or [])
            return score >= float(val.get("min", 0.9)), f"jaccard={score:.3f}"
        if key == "text":
            ok = self.find_node(text=val) is not None or \
                self.find_node(desc=val) is not None
            return ok, f"text {val!r}"
        if key == "absent_text":
            ok = self.find_node(text=val) is None and \
                self.find_node(desc=val) is None
            return ok, f"absent_text {val!r}"
        if key == "sid":
            return val in sids, f"sid {val}"
        if key == "ref":
            return self.node_for_ref(val) is not None, f"ref {val}"
        if key == "pkg":
            return pkg == val, f"pkg {pkg} vs {val}"
        return False, f"unknown guard: {key}"

    # ---------------------------------------------------------- basic actions (dirty)
    def open_app(self, pkg):
        super().open_app(pkg)
        self.chooser = False
        self._mark_dirty()

    def tap_node(self, n):
        text = (n.get("text") or "")
        nid = n.get("id") or ""
        if self._chooser_active() and nid.startswith("android:id/chooser"):
            self.chooser = False
            self._mark_dirty()
            if text == "Keep":
                self.open_app(KEEP_PKG)
                return "chooser: Keep chosen by the program"
            self.open_app(FAKE_PKG)
            return "chooser: FakeApp chosen by the program"
        if self.screen == "keep_list" and nid.endswith(":id/note") and text:
            self.editor = {"title": text, "body": "", "focus": "title"}
            self.screen = "keep_editor"
            self.ready_at = time.time() + 0.2
            self._mark_dirty()
            return f"note opened: {text}"
        if n.get("checkable"):
            cur = self.checked_overrides.get(nid, bool(n.get("checked")))
            self.checked_overrides[nid] = not cur
            self._mark_dirty()
            return f"check -> {not cur}"
        note = super().tap_node(n)
        self._mark_dirty()
        return note

    def do_key(self, action):
        if self.screen == "settings" and action in ("back", "home"):
            self.screen = "home"
            self.fg_package = "com.example.launcher"
            self.keyboard_open = False
            self._mark_dirty()
            return "left Settings to the home screen"
        note = super().do_key(action)
        self._mark_dirty()
        return note

    def do_swipe(self, x1, y1, x2, y2):
        note = super().do_swipe(x1, y1, x2, y2)
        self._mark_dirty()
        return note

    # ---------------------------------------------------------- text verifier §6.3
    def _set_field_value(self, target, text):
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
        self._mark_dirty()

    def _read_field_value(self, target):
        nid = target.get("id") or ""
        for n in self.current_nodes():
            if (n.get("id") or "") == nid and n.get("edit"):
                return n.get("text") or ""
        return ""

    def _apply_text(self, target, text):
        ctl = self.control()
        nid = target.get("id") or ""
        if ctl.get("sticky_always"):
            return False
        if ctl.get("sticky_field") and self._sticky_attempts.get(nid, 0) == 0:
            self._sticky_attempts[nid] = 1
            return False  # sim field rejects the first set_text (retry test)
        self._set_field_value(target, text)
        return True

    def verified_input(self, text, target=None, text_hint=None, desc_hint=None,
                       id_hint=None, ref_hint=None):
        if target is None and ref_hint:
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
        if isinstance(target, tuple):
            raise StepError("node_not_found", "input field not found")
        if target.get("pw"):
            raise StepError("password_field",
                            "password fields may only be filled by the user",
                            bounds=target["b"])
        prev = self._read_field_value(target)
        norm = lambda s: " ".join((s or "").split())  # noqa: E731

        def verify():
            read = self._read_field_value(target)
            if norm(prev) == "":
                return norm(read) == norm(text), read
            return norm(text) in norm(read), read

        self._apply_text(target, text)
        ok, read = verify()
        if ok:
            self._last_input_note = "text filled"
            return target
        self._apply_text(target, text)  # one retry §6.3
        ok, read = verify()
        if ok:
            self._last_input_note = "text filled (text_verify retry 1x)"
            return target
        raise StepError("text_verify_failed",
                        f"text verification failed; content read back: {read[:80]!r}",
                        bounds=target["b"])

    def do_input(self, text, text_hint=None, desc_hint=None, id_hint=None,
                 ref_hint=None):
        return self.verified_input(text, text_hint=text_hint,
                                   desc_hint=desc_hint, id_hint=id_hint,
                                   ref_hint=ref_hint)

    # ---------------------------------------------------------- reflexes §6.1
    def reflex3(self, emit=None):
        """Return (kind, note) or None. Permission dialogs & choosers are never
        closed/chosen by reflexes."""
        if self._permission_active():
            return "permission", "reflex:permission_dialog"
        if self._chooser_active():
            return "chooser", "reflex:chooser"
        if not self.popup or not self.popup_at or time.time() < self.popup_at:
            return None
        nodes = self.current_nodes()
        has_info = any(n.get("text") and not n.get("click") for n in nodes
                       if n["b"][1] >= 600)
        has_sensitive = any(any(w in (n.get("text") or "").lower()
                                for w in SENSITIVE_WORDS) for n in nodes)
        if has_sensitive:
            return None
        for n in nodes:
            if not n.get("click"):
                continue
            label = (n.get("text") or "").strip().lower()
            if label in POPUP_BUTTONS3 or (label == "ok" and has_info):
                fp_dialog, _s, _p = self.current_fp_sids()
                self.log_audit(f"reflex_popup '{n.get('text')}' fp={fp_dialog}")
                self.tap_node(n)
                note = f"reflex_popup: {n.get('text')}"
                if emit:
                    emit({"event": "reflex_popup", "text": n.get("text")})
                return "popup", note
        return None

    def reflex_popup(self, emit=None):
        r = self.reflex3(emit)
        return r[1] if r else None

    # ---------------------------------------------------------- screenshot/template
    def _render_image(self):
        from PIL import Image, ImageDraw

        img = Image.new("RGB", (SCREEN_W, SCREEN_H), (18, 24, 38))
        d = ImageDraw.Draw(img)
        d.rectangle([0, 0, SCREEN_W, 80], fill=(14, 124, 102))
        d.text((24, 30), f"Simulation v3 — {self.screen} ({self.fg_package})",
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
        return img

    def screenshot(self, mode="full", max_w=None, ref=None,
                   x=None, y=None, w=None, h=None):
        img = self._render_image()
        if mode == "crop":
            if ref:
                n = self.resolve_id(ref)
                if n is None or isinstance(n, tuple):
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

    def ocr(self, x=None, y=None, w=None, h=None):
        """Honest OCR MOCK: lines from sim screen nodes (not ML Kit)."""
        t0 = time.time()
        rx = int(x or 0)
        ry = int(y or 0)
        rw = int(w or SCREEN_W)
        rh = int(h or SCREEN_H)
        lines = []
        for n in self.current_nodes():
            label = n.get("text") or n.get("desc") or ""
            if not label:
                continue
            b = n["b"]
            if b[2] < rx or b[0] > rx + rw or b[3] < ry or b[1] > ry + rh:
                continue
            lines.append({"t": label, "b": list(b)})
        ms = int((time.time() - t0) * 1000) + 8  # simulated processing ms
        return {"lines": lines, "ms": ms, "region": [rx, ry, rw, rh],
                "mock": True}

    def template_match(self, tpl_b64, x=None, y=None, w=None, h=None):
        from PIL import Image

        try:
            tpl = Image.open(io.BytesIO(rb.b64d(tpl_b64))).convert("L")
        except Exception as e:
            raise StepError("internal", f"cannot read template: {e}")
        screen = self._render_image().convert("L")
        rx = max(0, int(x or 0))
        ry = max(0, int(y or 0))
        rw = min(int(w or SCREEN_W), SCREEN_W - rx)
        rh = min(int(h or SCREEN_H), SCREEN_H - ry)
        region = screen.crop((rx, ry, rx + rw, ry + rh))

        def ncc_search(img, tpl_img, step=1, center=None, radius=None):
            iw, ih = img.size
            tw, th = tpl_img.size
            if tw < 2 or th < 2 or tw > iw or th > ih:
                return None
            pix = img.tobytes()
            tpix = tpl_img.tobytes()
            # zero-mean template (stride 2 for coarse-stage speed)
            stride = 2 if step > 1 else 1
            samples = []
            ssum = 0
            for ty in range(0, th, stride):
                base = ty * tw
                for tx in range(0, tw, stride):
                    v = tpix[base + tx]
                    samples.append((tx, ty, v))
                    ssum += v
            tmean = ssum / len(samples)
            tsamples = [(tx, ty, v - tmean) for tx, ty, v in samples]
            tss = sum(v * v for _x, _y, v in tsamples)
            if tss <= 0:
                return None
            # integral image for local mean/var
            integ = [[0] * (iw + 1) for _ in range(ih + 1)]
            integ2 = [[0] * (iw + 1) for _ in range(ih + 1)]
            for yy in range(ih):
                rowsum = 0
                rowsum2 = 0
                base = yy * iw
                for xx in range(iw):
                    v = pix[base + xx]
                    rowsum += v
                    rowsum2 += v * v
                    integ[yy + 1][xx + 1] = integ[yy][xx + 1] + rowsum
                    integ2[yy + 1][xx + 1] = integ2[yy][xx + 1] + rowsum2

            def rect_sum(tab, x0, y0, x1, y1):
                return tab[y1][x1] - tab[y0][x1] - tab[y1][x0] + tab[y0][x0]

            xs = range(0, iw - tw + 1, step)
            ys = range(0, ih - th + 1, step)
            if center is not None:
                cx, cy = center
                xs = range(max(0, cx - radius), min(iw - tw, cx + radius) + 1)
                ys = range(max(0, cy - radius), min(ih - th, cy + radius) + 1)
            best = None
            n_samp = len(tsamples)
            area = tw * th
            for yy in ys:
                for xx in xs:
                    s = rect_sum(integ, xx, yy, xx + tw, yy + th)
                    s2 = rect_sum(integ2, xx, yy, xx + tw, yy + th)
                    mean = s / area
                    var = s2 / area - mean * mean
                    if var <= 0:
                        continue
                    cross = 0.0
                    for tx, ty, tv in tsamples:
                        cross += pix[(yy + ty) * iw + (xx + tx)] * tv
                    # cross uses stride samples; var is roughly scaled:
                    denom = (var * area * (n_samp / area) * tss) ** 0.5 \
                        if step > 1 else (var * area * tss) ** 0.5
                    score = cross / denom if denom > 0 else 0.0
                    if best is None or score > best[0]:
                        best = (score, xx, yy)
            return best

        # Coarse stage width 180, fine stage width 360 ±4px (360 scale).
        coarse = region.resize((180, max(1, int(rh * 180 / rw))))
        tpl_c = tpl.resize((max(2, int(tpl.width * 180 / rw)),
                            max(2, int(tpl.height * 180 / rw))))
        best_c = ncc_search(coarse, tpl_c, step=2)
        if best_c is None:
            return {"found": False, "score": 0.0, "b": None}
        fine = region.resize((360, max(1, int(rh * 360 / rw))))
        tpl_f = tpl.resize((max(2, int(tpl.width * 360 / rw)),
                            max(2, int(tpl.height * 360 / rw))))
        center = (best_c[1] * 2, best_c[2] * 2)
        best_f = ncc_search(fine, tpl_f, step=1, center=center, radius=6)
        if best_f is None:
            best_f = (best_c[0], center[0], center[1])
        score = max(0.0, min(1.0, best_f[0]))
        scale = rw / 360.0
        bx = int(rx + best_f[1] * scale)
        by = int(ry + best_f[2] * scale)
        bw = int(tpl.width)
        bh = int(tpl.height)
        return {"found": score >= 0.80, "score": round(score, 3),
                "b": [bx, by, bx + bw, by + bh]}

    # ---------------------------------------------------------- shortcut §4.1
    def _confirm_gate(self, label):
        mode = self.control().get("confirm", "allow")
        self.log_audit(f"confirm '{label}' -> {mode}")
        if mode == "deny":
            raise StepError("denied_by_user",
                            f"user denied the confirmation '{label}'")
        return "user confirmation: allow"

    def do_shortcut(self, args):
        name = args.get("name")
        if name not in SHORTCUTS:
            raise StepError("shortcut_unknown", f"unknown shortcut: {name}")
        for req in SHORTCUTS[name]:
            if args.get(req) is None:
                raise StepError("internal", f"shortcut {name} needs arg {req}")

        def external(pkg, title, detail=""):
            self.fg_package = pkg
            self.screen = "external"
            self.external = {"title": title, "detail": detail}
            self.ready_at = time.time() + 0.2
            self._mark_dirty()
            return {"opened": True, "pkg": pkg}

        if name == "dial":
            return external("com.example.dialer", "Dialer", args["number"])
        if name == "sms":
            return external("com.example.messaging", "Pesan", args.get("number", ""))
        if name == "mailto":
            return external("com.example.mail", "Email", args.get("to", ""))
        if name == "geo":
            return external("com.example.maps", "Peta", args["q"])
        if name == "web":
            url = str(args["url"])
            if not url.startswith("https://"):
                raise StepError("internal", "web shortcut is https-only")
            return external("com.example.browser", "Browser", url)
        if name == "search":
            return external("com.example.browser", "Pencarian", args["q"])
        if name == "share_text":
            self.chooser = True
            self._mark_dirty()
            return {"opened": True, "pkg": "android"}
        if name == "app":
            self.open_app(str(args["pkg"]).lower())
            return {"opened": True, "pkg": self.fg_package}
        if name == "app_component":
            pkg = str(args["pkg"]).lower()
            if pkg in BLOCK_PACKAGES or any(s in pkg for s in BLOCK_SUBSTRINGS):
                raise StepError("blocked_app", f"package {pkg} is on the block list")
            return external(pkg, str(args["cls"]), pkg)
        if name.startswith("settings_"):
            self.fg_package = SETTINGS_PKG
            self.screen = "settings"
            self.ready_at = time.time() + 0.2
            self._mark_dirty()
            return {"opened": True, "pkg": SETTINGS_PKG}
        if name == "alarm":
            hour, minute = int(args["hour"]), int(args["minute"])
            if not (0 <= hour <= 23 and 0 <= minute <= 59):
                raise StepError("internal", "invalid alarm time")
            if args.get("skip_ui"):
                self._confirm_gate("set alarm")
                self.alarm = {"hour": hour, "minute": minute,
                              "message": args.get("message", "")}
                self.fg_package = "com.example.clock"
                self.screen = "clock"
                self._mark_dirty()
                return {"opened": True, "pkg": "com.example.clock",
                        "alarm": dict(self.alarm)}
            self.fg_package = "com.example.clock"
            self.screen = "clock"
            self._mark_dirty()
            return {"opened": True, "pkg": "com.example.clock"}
        if name == "timer":
            seconds = int(args["seconds"])
            if seconds <= 0:
                raise StepError("internal", "timer must be > 0")
            if args.get("skip_ui"):
                self._confirm_gate("set timer")
                self.timer = {"seconds": seconds,
                              "message": args.get("message", "")}
                self.fg_package = "com.example.clock"
                self.screen = "clock"
                self._mark_dirty()
                return {"opened": True, "pkg": "com.example.clock",
                        "timer": dict(self.timer)}
            self.fg_package = "com.example.clock"
            self.screen = "clock"
            self._mark_dirty()
            return {"opened": True, "pkg": "com.example.clock"}
        if name == "calendar_event":
            return external("com.example.calendar", "Kalender", args["title"])
        if name == "contact":
            return external("com.example.contacts", "Kontak", args.get("name", ""))
        raise StepError("shortcut_unknown", f"unknown shortcut: {name}")

    # ---------------------------------------------------------- binder §4.2
    def shell_guard(self, cmd):
        low = cmd.lower()
        for pat in SHELL_DENY_PATTERNS:
            if pat in low:
                raise StepError("shell_denied",
                                f"ShellGuard rejected pattern '{pat}'")

    def _shell_gate(self, cmd, label):
        if not self.control().get("shell_enabled", True):
            raise StepError("shell_disabled", "shell channel inactive (opt-in off)")
        self._confirm_gate(label)
        self.shell_guard(cmd)

    def _valid_arg(self, value, field):
        v = str(value or "")
        if not ARG_RE.match(v):
            raise StepError("binder_denied",
                            f"arg {field} invalid: {value!r} (only [A-Za-z0-9_.])")
        return v

    def do_binder(self, args):
        recipe = args.get("recipe")
        if recipe not in BINDER_RECIPES:
            raise StepError("binder_denied", f"unknown recipe: {recipe}")
        if recipe == "clipboard_set":
            text = str(args.get("text", ""))
            self.clipboard = text
            self.log_audit(f"binder clipboard_set len={len(text)}")
            return {"uid": 10234, "exit": 0, "stdout": "", "stderr": "",
                    "truncated": False, "timedOut": False}
        if recipe == "clipboard_get":
            self._confirm_gate("read clipboard")
            return {"uid": 10234, "exit": 0, "stdout": "", "stderr": "",
                    "truncated": False, "timedOut": False,
                    "text": self.clipboard}
        cmd = None
        effect = None
        if recipe in ("settings_put", "settings_get"):
            ns = str(args.get("ns") or "")
            if ns not in ("global", "secure", "system"):
                raise StepError("binder_denied", f"invalid ns: {ns!r}")
            key = self._valid_arg(args.get("key"), "key")
            if recipe == "settings_put":
                low = key.lower()
                if key in BINDER_FORBIDDEN_KEYS or any(
                        w in low for w in ("password", "token", "secret", "credential")):
                    raise StepError("binder_denied",
                                    f"settings_put rejected a forbidden key: {key}")
                value = str(args.get("value", ""))
                if not VALUE_RE.match(value):
                    raise StepError("binder_denied",
                                    "settings_put value must be one safe token")
                cmd = f"settings put {ns} {key} {value}"

                def effect(ns=ns, key=key, value=value):
                    self.settings_store[(ns, key)] = value
                    return ""
            else:
                cmd = f"settings get {ns} {key}"

                def effect(ns=ns, key=key):
                    return self.settings_store.get((ns, key), "null") + "\n"
        elif recipe in ("perm_grant", "perm_revoke"):
            pkg = self._valid_arg(args.get("pkg"), "pkg")
            perm = self._valid_arg(args.get("perm"), "perm")
            verb = "grant" if recipe == "perm_grant" else "revoke"
            cmd = f"pm {verb} {pkg} {perm}"

            def effect(pkg=pkg, perm=perm, verb=verb):
                if verb == "grant":
                    self.granted_perms.add((pkg, perm))
                else:
                    self.granted_perms.discard((pkg, perm))
                return ""
        elif recipe == "app_start":
            pkg = self._valid_arg(args.get("pkg"), "pkg")
            cmd = f"monkey -p {pkg} -c android.intent.category.LAUNCHER 1"

            def effect(pkg=pkg):
                self.open_app(pkg.lower())
                return ""
        elif recipe == "app_stop":
            pkg = self._valid_arg(args.get("pkg"), "pkg")
            cmd = f"am force-stop {pkg}"

            def effect(pkg=pkg):
                if self.fg_package == pkg:
                    self.screen = "home"
                    self.fg_package = "com.example.launcher"
                    self._mark_dirty()
                return ""
        elif recipe in ("wifi", "bluetooth"):
            on = args.get("on")
            if not isinstance(on, bool):
                raise StepError("binder_denied", f"{recipe} needs on:bool")
            cmd = f"svc {recipe} {'enable' if on else 'disable'}"

            def effect():
                return ""
        self._shell_gate(cmd, f"binder {recipe}")
        stdout = effect() if effect else ""
        self.log_audit(f"binder {recipe}: {cmd}")
        return {"uid": 2000, "exit": 0, "stdout": stdout, "stderr": "",
                "truncated": False, "timedOut": False, "cmd": cmd}

    def do_shell(self, cmd):
        self._shell_gate(cmd, "shell command")
        self.log_audit(f"shell: {cmd[:80]}")
        return {"exit": 0, "stdout": f"simulated shell: {cmd}\n", "stderr": "",
                "truncated": False, "timedOut": False, "uid": 2000}

    # ---------------------------------------------------------- act §5
    def do_act(self, id_str, verb, text=None, value=None):
        if self.is_blocked_fg():
            raise StepError("blocked_app", "foreground app is blocked")
        n = self.resolve_id(id_str)
        if n is None or isinstance(n, tuple):
            raise StepError("node_not_found", f"id {id_str} not found")
        if verb == "set_range":
            rng = n.get("rng")
            if not rng:
                raise StepError("not_range",
                                f"element {id_str} has no RangeInfo")
            if value is None:
                raise StepError("internal", "set_range needs a numeric value")
            target = max(rng["min"], min(rng["max"], float(value)))
            self.range_overrides[n.get("id") or ""] = target
            self._mark_dirty()
            self._last_range = {"min": rng["min"], "max": rng["max"],
                                "cur": target, "target": target,
                                "method": "set_progress"}
            return f"set_range:cur={target} target={target}"
        if verb == "tap":
            return self.do_tap(n)
        if verb == "long":
            return "long press"
        if verb == "set_text":
            if n.get("pw"):
                raise StepError("password_field",
                                "password fields may only be filled by the user",
                                bounds=n["b"])
            self.verified_input(text or "", target=n)
            return self._last_input_note
        if verb == "scroll":
            return self.do_swipe(360, 1200, 360, 400)
        if verb == "focus":
            if n.get("edit"):
                self.keyboard_open = True
                if self.screen == "keep_editor":
                    self.editor["focus"] = "title" if (n.get("id") or "").endswith(":id/title") else "body"
                self._mark_dirty()
            return "focus"
        if verb == "check":
            if not n.get("checkable"):
                raise StepError("internal", f"element {id_str} cannot be checked")
            nid = n.get("id") or ""
            cur = self.checked_overrides.get(nid, bool(n.get("checked")))
            self.checked_overrides[nid] = not cur
            self._mark_dirty()
            return f"check -> {not cur}"
        raise StepError("internal", f"unknown verb: {verb}")

    # ---------------------------------------------------------- program steps
    def _step_target_finder(self, step):
        do = step.get("do")
        if do == "tap_text":
            return lambda: self.find_node(step.get("text"), step.get("desc"),
                                          step.get("id"), step.get("nth"))
        if do == "tap_ref":
            return lambda: self.node_for_ref(step.get("ref"))
        if do == "input":
            def find_target():
                if step.get("loc"):
                    return self.resolve_loc(step["loc"], fuzzy_ok=True)
                if step.get("ref_hint"):
                    return self.node_for_ref(step["ref_hint"])
                if step.get("text_hint") or step.get("desc_hint") or step.get("id_hint"):
                    return self.find_node(step.get("text_hint"),
                                          step.get("desc_hint"),
                                          step.get("id_hint"))
                return next((n for n in self.current_nodes() if n.get("edit")), None)
            return find_target
        if do == "wait_text":
            return lambda: self.find_node(text=step.get("text")) or \
                self.find_node(desc=step.get("text"))
        if do == "wait_ref":
            if step.get("loc"):
                return lambda: self.resolve_loc(step["loc"], fuzzy_ok=True)
            return lambda: self.node_for_ref(step.get("ref"))
        if do == "act":
            return lambda: self.resolve_id(step.get("id") or "")
        if do == "set_range":
            return lambda: self.find_node(step.get("text"), step.get("desc"),
                                          step.get("id"), step.get("nth"))
        if do == "tap" and step.get("loc"):
            return lambda: self.resolve_loc(step["loc"], fuzzy_ok=True)
        return None

    def _wait_ready(self, step, emit=None):
        finder = self._step_target_finder(step)
        if finder is None:
            return True
        timeout = int(step.get("timeout_ms", 5000))
        deadline = time.time() + timeout / 1000
        while True:
            self.reflex3(emit)  # informative popups may close while waiting
            if finder() is not None:
                return True
            if time.time() >= deadline:
                return False
            time.sleep(0.06)

    def _step_sig(self, step):
        parts = [str(step.get("do"))]
        for k in ("text", "desc", "id", "ref", "sid", "key", "pkg", "name",
                  "recipe", "verb", "text_hint", "desc_hint", "id_hint",
                  "ref_hint", "ms"):
            if step.get(k) is not None:
                parts.append(f"{k}={step[k]}")
        loc = step.get("loc") or {}
        if loc.get("sid"):
            parts.append(f"loc_sid={loc['sid']}")
        elif loc.get("text"):
            parts.append(f"loc_text={loc['text']}")
        if step.get("x") is not None:
            parts.append(f"xy={step.get('x')},{step.get('y')}")
        return "|".join(parts)

    def _exec_step(self, step, shots, i):
        do = step.get("do")
        if self.is_blocked_fg() and do not in ("key", "open", "shortcut",
                                               "binder", "sleep_ms", "shot"):
            raise StepError("blocked_app",
                            "operation in a blocked app rejected")
        timeout = int(step.get("timeout_ms", 5000))
        if do == "act":
            return self.do_act(step.get("id") or "", step.get("verb", "tap"),
                               step.get("text"), step.get("value"))
        if do == "set_range":
            n = None
            if step.get("text") or step.get("desc") or step.get("id"):
                n = self.find_node(step.get("text"), step.get("desc"),
                                   step.get("id"), step.get("nth"))
            if n is None and (step.get("ref") or step.get("sid")):
                n = self.resolve_id(step.get("ref") or step.get("sid") or "")
            if n is None or isinstance(n, tuple):
                raise StepError("node_not_found", "set_range: node not found")
            # do_act needs a ref id; re-resolve via the node directly:
            rng = n.get("rng")
            if not rng:
                raise StepError("not_range", "set_range: node without RangeInfo")
            if step.get("value") is None:
                raise StepError("internal", "set_range needs a numeric value")
            target = max(rng["min"], min(rng["max"], float(step["value"])))
            self.range_overrides[n.get("id") or ""] = target
            self._mark_dirty()
            self._last_range = {"min": rng["min"], "max": rng["max"],
                                "cur": target, "target": target,
                                "method": "set_progress"}
            return f"set_range:cur={target} target={target}"
        if do == "tap" and step.get("loc"):
            n = self.resolve_loc(step["loc"], fuzzy_ok=True)
            if n is None:
                raise StepError("node_not_found", "skill locator not found")
            if isinstance(n, tuple):
                return self._exec_step({"do": "tap_xy", "x": n[1], "y": n[2]},
                                       shots, i)
            return self.do_tap(n)
        if do == "shortcut":
            sargs = dict(step.get("args") or {})
            sargs.setdefault("name", step.get("name"))
            for k, v in step.items():
                if k not in ("do", "expect", "expect_after", "on_fail",
                             "name", "args", "timeout_ms"):
                    sargs.setdefault(k, v)
            data = self.do_shortcut(sargs)
            return f"shortcut {sargs.get('name')} -> {data.get('pkg')}"
        if do == "binder":
            bargs = dict(step.get("args") or {})
            bargs.setdefault("recipe", step.get("recipe"))
            for k, v in step.items():
                if k not in ("do", "expect", "expect_after", "on_fail",
                             "recipe", "args", "timeout_ms"):
                    bargs.setdefault(k, v)
            self.do_binder(bargs)
            return f"binder {bargs.get('recipe')} ok"
        if do == "ocr_tap":
            result = self.ocr()
            target = (step.get("text") or "").lower()
            for line in result["lines"]:
                if target in line["t"].lower():
                    b = line["b"]
                    cx, cy = (b[0] + b[2]) // 2, (b[1] + b[3]) // 2
                    hit = None
                    for n in self.current_nodes():
                        nb = n["b"]
                        if nb[0] <= cx <= nb[2] and nb[1] <= cy <= nb[3] \
                                and (n.get("click") or n.get("edit")):
                            hit = n
                    if hit is None:
                        raise StepError("node_not_found",
                                        f"ocr_tap: line {line['t']!r} cannot be tapped")
                    note = self.do_tap(hit)
                    return f"ocr_tap {line['t']!r}" + (f"; {note}" if note else "")
            raise StepError("node_not_found",
                            f"ocr_tap: text {step.get('text')!r} not found in OCR")
        if do == "input":
            if step.get("loc"):
                n = self.resolve_loc(step["loc"], fuzzy_ok=True)
                if n is None or isinstance(n, tuple):
                    raise StepError("node_not_found", "input locator not found")
                self.verified_input(step.get("text", ""), target=n)
                return self._last_input_note
            if self._wait_until(lambda: self._step_target_finder(step)(), timeout) is None:
                raise StepError("node_not_found", "input field not found")
            self.verified_input(step.get("text", ""),
                                text_hint=step.get("text_hint"),
                                desc_hint=step.get("desc_hint"),
                                id_hint=step.get("id_hint"),
                                ref_hint=step.get("ref_hint"))
            return self._last_input_note
        if do in ("wait_ref", "assert_ref") and step.get("loc"):
            n = self.resolve_loc(step["loc"], fuzzy_ok=True)
            if n is None:
                if do == "wait_ref":
                    raise StepError("timeout", "ref (locator) did not appear")
                raise StepError("assert_failed", "assert_ref failed: locator absent")
            return "ref found" if do == "wait_ref" else "assert passed"
        return super()._exec_step(step, shots, i)

    def _settle(self):
        """Simulated event-based settle §6.4: wait for the screen to finish
        loading (ready_at), then 120ms quiet; 1500ms timeout."""
        deadline = time.time() + 1.5
        while time.time() < self.ready_at and time.time() < deadline:
            time.sleep(0.03)
        time.sleep(0.12)

    # ---------------------------------------------------------- program engine §3
    def run_program(self, cmd_id, args, emit, mode="program", delta_v3=True):
        with self.lock:
            if mode == "program":
                self.program_exec_count += 1
            else:
                self.batch_exec_count += 1
            self.running_batch_id = cmd_id
            self.batch_cancel.clear()
        print(f"{'PROGRAM' if mode == 'program' else 'BATCH'}_START id={cmd_id}",
              flush=True)
        steps = args.get("steps") or []
        shot_on_fail = args.get("shot_on_fail", "crop")
        max_ms = min(int(args.get("max_ms", 120000)), 300000)
        record = bool(args.get("record", mode == "program"))
        results, shots, traj_steps = [], [], []
        history_pairs, history = [], []
        failed_at = None
        err_code, err_msg, err_bounds = None, "", None
        failed_guard = None
        fp_start, sids_start, pkg_start = self.current_fp_sids()
        t_start = time.time()
        target_steps = {"tap_ref", "tap_text", "wait_text", "wait_ref",
                        "input", "scroll_until", "assert_text", "assert_ref",
                        "act", "tap", "ocr_tap"}
        try:
            for i, step in enumerate(steps):
                do = step.get("do")
                ctl = self.control()
                if self.batch_cancel.is_set():
                    failed_at, err_code, err_msg = i, "cancelled", "program cancelled"
                    break
                if ctl.get("session_die_at_step") == i:
                    ctl = dict(ctl, session_active=False)
                if not ctl.get("session_active", True):
                    failed_at, err_code, err_msg = i, "session_inactive", \
                        "control session died mid-program"
                    break
                if not ctl.get("screen_on", True):
                    failed_at, err_code, err_msg = i, "screen_off", \
                        "screen turned off mid-program"
                    break
                if (time.time() - t_start) * 1000 > max_ms:
                    failed_at, err_code, err_msg = i, "timeout", "program exceeded max_ms"
                    break
                t0 = time.time()
                note = ""
                guard_state = None
                try:
                    reflex_note = ""
                    if do in target_steps:
                        r = self.reflex3(emit)
                        if r:
                            reflex_note = r[1]
                    self._wait_ready(step, emit)
                    fp_before, sids_before, _pkg = self.current_fp_sids()
                    sig = self._step_sig(step)
                    # Loop detector §6.2 only for action steps; wait/assert/shot
                    # steps are not screen actions (repeated sleep is
                    # legitimate, e.g. waiting during the cancel test).
                    if do not in ("sleep_ms", "wait_text", "wait_ref",
                                  "assert_text", "assert_ref", "shot"):
                        pair = (fp_before, sig)
                        if pair in history_pairs:
                            raise StepError("stuck",
                                            f"loop detector: repeated (fp,action) pair: {sig}")
                        history_pairs.append(pair)
                    guard = step.get("expect")
                    if guard:
                        ok_g, detail = self.eval_guard(guard)
                        if not ok_g:
                            failed_guard = guard
                            raise StepError("guard_failed",
                                            f"guard failed before step: {detail}")
                        guard_state = "ok"
                    # resolved locator for the trajectory (before the action)
                    loc = {}
                    finder = self._step_target_finder(step)
                    if finder is not None:
                        try:
                            tn = finder()
                        except Exception:
                            tn = None
                        if tn is not None and not isinstance(tn, tuple):
                            loc = self.loc_of_node(tn)
                    step_note = self._exec_step(step, shots, i)
                    note = "; ".join(x for x in (reflex_note, step_note) if x)
                    self._settle()
                    fp_after, _s2, _p2 = self.current_fp_sids()
                    guard_after = step.get("expect_after")
                    if guard_after:
                        ok_g, detail = self.eval_guard(guard_after)
                        if not ok_g:
                            failed_guard = guard_after
                            raise StepError("guard_failed",
                                            f"guard expect_after failed: {detail}")
                        guard_state = "ok"
                    ms = int((time.time() - t0) * 1000)
                    rec = {"i": i, "do": do, "ok": True, "ms": ms}
                    if note:
                        rec["note"] = note
                    if guard_state:
                        rec["guard"] = guard_state
                    results.append(rec)
                    history.append({"fp": fp_before[:8], "action": sig, "result": "ok"})
                    if record:
                        orig = {k: v for k, v in step.items()
                                if k not in ("expect", "expect_after", "on_fail")}
                        traj_steps.append({
                            "i": i, "do": do, "step": orig, "loc": loc,
                            "fp_before": fp_before, "fp_after": fp_after,
                            "sids_before": sids_before, "ms": ms, "ok": True})
                    emit({"id": cmd_id, "event": "step", "i": i, "do": do,
                          "ok": True, "ms": ms,
                          **({"note": note} if note else {}),
                          **({"guard": guard_state} if guard_state else {})})
                    emit({"id": cmd_id, "event": "settle", "i": i, "fp": fp_after})
                except StepError as e:
                    ms = int((time.time() - t0) * 1000)
                    rec = {"i": i, "do": do, "ok": False, "ms": ms, "error": e.code}
                    combined = "; ".join(x for x in (reflex_note if 'reflex_note' in dir() else "", note) if x)
                    if combined:
                        rec["note"] = combined
                    if e.code == "guard_failed":
                        rec["guard"] = "fail"
                    results.append(rec)
                    history.append({"fp": fp_start[:8], "action": self._step_sig(step),
                                    "result": e.code})
                    emit({"id": cmd_id, "event": "step", "i": i, "do": do,
                          "ok": False, "ms": ms, "error": e.code,
                          **({"note": combined} if combined else {})})
                    failed_at, err_code, err_msg, err_bounds = i, e.code, e.msg, e.bounds
                    break
        finally:
            with self.lock:
                self.running_batch_id = None
        if self.is_blocked_fg():
            # Blocked apps are never read: no screen delta/fp.
            fp_end, pkg_end = "", self.fg_package
            data = {"steps": results, "failed_at": failed_at,
                    "delta": {"add": [], "del": [], "mod": []},
                    "package": pkg_end, "seq": self.seq, "fp": fp_end}
        else:
            fp_end, _se, pkg_end = self.current_fp_sids()
            snap = self.snap_data(full=False, v3=delta_v3)
            data = {"steps": results, "failed_at": failed_at,
                    "delta": snap["delta"], "package": snap["package"],
                    "seq": snap["seq"], "fp": fp_end}
        if shots:
            data["shots"] = shots
        trajectory = None
        if record:
            trajectory = {"fp_start": fp_start, "fp_end": fp_end,
                          "sids_start": sids_start, "pkg_start": pkg_start,
                          "pkg_end": pkg_end, "steps": traj_steps}
            data["trajectory"] = trajectory
        if failed_at is None and err_code is None:
            if record:
                self.last_trajectory = trajectory
            print(f"PROGRAM_END id={cmd_id} ok=True", flush=True)
            return {"ok": True, "data": data, "error": None}
        if failed_guard is not None:
            data["guard"] = failed_guard
        if err_code == "stuck":
            data["history"] = history[-10:]
        if shot_on_fail == "crop" and not self.is_blocked_fg():
            try:
                data["crop"] = self.crop_around(err_bounds)
            except Exception:
                pass
        elif shot_on_fail == "full" and not self.is_blocked_fg():
            try:
                data["shot"] = self.screenshot("full")
            except Exception:
                pass
        print(f"PROGRAM_END id={cmd_id} ok=False failed_at={failed_at} code={err_code}",
              flush=True)
        return {"ok": False, "data": data,
                "error": {"code": err_code or "internal", "msg": err_msg}}

    def run_batch(self, cmd_id, args, emit):
        # V2 batches run on the same engine (no guards/trajectory);
        # delta results use the internal v3 shape but rb2 ignores
        # extra fields, and del objects only appear on v:3 snaps — for batches,
        # return the v2-shaped delta so rb2 stays exactly compatible.
        env = self.run_program(cmd_id, dict(args, record=False), emit,
                               mode="batch", delta_v3=False)
        env["data"].pop("trajectory", None)
        return env

    # ---------------------------------------------------------- skill §8
    def skill_put(self, skill):
        if not isinstance(skill, dict) or not skill.get("name") \
                or not isinstance(skill.get("steps"), list) or not skill["steps"]:
            raise StepError("internal", "invalid skill shape (name/steps required)")
        pkg = (skill.get("pkg") or "").lower()
        if pkg in BLOCK_PACKAGES or any(s in pkg for s in BLOCK_SUBSTRINGS):
            raise StepError("blocked_app", f"skill for a blocked app rejected: {pkg}")
        sid = skill.get("id") or "sk-" + hashlib.sha256(
            json.dumps(skill, sort_keys=True, ensure_ascii=False).encode()).hexdigest()[:8]
        existing = self.skills.get(sid)
        stored = dict(skill)
        stored["id"] = sid
        stored["created_ms"] = int(time.time() * 1000)
        stored["success"] = existing.get("success", 0) if existing else 0
        stored["fail"] = existing.get("fail", 0) if existing else 0
        stored["degraded"] = existing.get("degraded", False) if existing else False
        self.skills[sid] = stored
        self.log_audit(f"skill_put {sid} {stored['name']}")
        return {"id": sid}

    def _substitute_params(self, skill, rargs):
        defaults = {p["name"]: p.get("default", "") for p in skill.get("params") or []}
        values = dict(defaults)
        values.update(rargs or {})

        def sub(value):
            if isinstance(value, str):
                for k, v in values.items():
                    value = value.replace("{{" + k + "}}", str(v))
                return value
            if isinstance(value, dict):
                return {k: sub(v) for k, v in value.items()}
            if isinstance(value, list):
                return [sub(v) for v in value]
            return value

        return [sub(dict(s)) for s in skill.get("steps") or []]

    def skill_replay(self, cmd_id, skill_id, rargs, emit):
        skill = self.skills.get(skill_id)
        if skill is None:
            raise StepError("skill_not_found", f"skill {skill_id} not found")
        fp_now, sids_now, pkg_now = self.current_fp_sids()
        gate = None
        if pkg_now == skill.get("pkg") and fp_now == skill.get("pre_fp"):
            gate = "exact"
        elif pkg_now == skill.get("pkg") and \
                jaccard(sids_now, skill.get("pre_sids") or []) >= 0.9:
            gate = "fuzzy"
        if gate is None:
            if self.is_blocked_fg():
                snap = {"delta": {"add": [], "del": [], "mod": []},
                        "package": pkg_now, "seq": self.seq}
                fp_now = ""
            else:
                snap = self.snap_data(full=False, v3=True)
            return {"ok": False,
                    "data": {"fp": fp_now, "delta": snap["delta"],
                             "package": snap["package"], "seq": snap["seq"],
                             "gate": "mismatch"},
                    "error": {"code": "skill_fp_mismatch",
                              "msg": "screen fingerprint does not match the skill; "
                                     "skill not run"}}
        print(f"SKILL_REPLAY id={skill_id} gate={gate}", flush=True)
        steps = self._substitute_params(skill, rargs)
        env = self.run_program(cmd_id, {"steps": steps, "record": False,
                                        "shot_on_fail": "crop"}, emit,
                               mode="program")
        env["data"]["gate"] = gate
        if env["ok"]:
            skill["success"] = skill.get("success", 0) + 1
            skill["post_fp"] = env["data"].get("fp")
            skill["degraded"] = False
            self.skill_consec_fail[skill_id] = 0
            env["data"]["success"] = skill["success"]
        else:
            skill["fail"] = skill.get("fail", 0) + 1
            consec = self.skill_consec_fail.get(skill_id, 0) + 1
            self.skill_consec_fail[skill_id] = consec
            if consec >= 2:
                skill["degraded"] = True
            env["data"]["fail"] = skill["fail"]
            env["data"]["degraded"] = skill["degraded"]
        return env

    # ---------------------------------------------------------- commands
    def handle(self, cmd, emit):
        ctype = cmd.get("type")
        args = cmd.get("args") or {}
        cmd_id = cmd["id"]
        print(f"CMD {ctype} id={cmd_id} args={json.dumps(args, ensure_ascii=False)[:300]}",
              flush=True)
        ctl = self.control()
        if ctype == "status":
            return {"ok": True, "error": None, "data": {
                "session_active": bool(ctl.get("session_active", True)),
                "screen_on": bool(ctl.get("screen_on", True)),
                "battery": 87, "a11y_on": True,
                "fg_package": self.fg_package,
                "shizuku_state": "ready", "shizuku_uid": 2000,
                "secure_settings": True,
                "shell_enabled": bool(ctl.get("shell_enabled", True)),
                "v": 3, "ns": self.current_ns,
                "ts": int(time.time())}}
        if not ctl.get("session_active", True):
            return {"ok": False, "data": {}, "error": {
                "code": "session_inactive", "msg": "control session is not active"}}
        if not ctl.get("screen_on", True):
            return {"ok": False, "data": {}, "error": {
                "code": "screen_off", "msg": "screen off/locked"}}
        blocked_reads = {"snap", "screen_tree", "screenshot", "ocr", "template",
                         "act", "tap_ref", "tap_node", "set_text", "wait_text",
                         "tap", "long_press", "swipe"}
        try:
            if ctype in blocked_reads and self.is_blocked_fg():
                raise StepError("blocked_app",
                                f"app {self.fg_package} is blocked; not read/operated")
            if ctype == "program":
                return self.run_program(cmd_id, args, emit, mode="program")
            if ctype == "batch":
                return self.run_batch(cmd_id, args, emit)
            if ctype == "snap":
                if args.get("prefetch"):
                    return {"ok": True, "error": None,
                            "data": self.snap_data(v3=True, prefetch=True)}
                return {"ok": True, "error": None,
                        "data": self.snap_data(full=bool(args.get("full")),
                                               v3=(args.get("v") == 3))}
            if ctype == "act":
                note = self.do_act(args.get("id") or "", args.get("verb", "tap"),
                                   args.get("text"), args.get("value"))
                snap = self.snap_data(full=False, v3=True)
                data = {"note": note, "delta": snap["delta"],
                        "fp": snap["fp"], "package": snap["package"],
                        "seq": snap["seq"]}
                if args.get("verb") == "set_range":
                    data["range"] = self._last_range
                return {"ok": True, "error": None, "data": data}
            if ctype == "tap_ref":
                ref = args.get("ref")
                n = self.node_for_ref(ref)
                if n is None:
                    snap = self.snap_data(full=False, v3=True)
                    return {"ok": False,
                            "data": {"delta": snap["delta"], "fp": snap["fp"],
                                     "package": snap["package"],
                                     "seq": snap["seq"]},
                            "error": {"code": "node_not_found",
                                      "msg": f"ref {ref} not found"}}
                note = self.do_tap(n)
                snap = self.snap_data(full=False, v3=True)
                return {"ok": True, "error": None,
                        "data": {"note": note, "delta": snap["delta"],
                                 "fp": snap["fp"], "package": snap["package"],
                                 "seq": snap["seq"]}}
            if ctype == "shortcut":
                return {"ok": True, "error": None, "data": self.do_shortcut(args)}
            if ctype == "binder":
                return {"ok": True, "error": None, "data": self.do_binder(args)}
            if ctype == "ocr":
                return {"ok": True, "error": None, "data": self.ocr(
                    args.get("x"), args.get("y"), args.get("w"), args.get("h"))}
            if ctype == "template":
                return {"ok": True, "error": None, "data": self.template_match(
                    args.get("tpl_b64") or "", args.get("x"), args.get("y"),
                    args.get("w"), args.get("h"))}
            if ctype == "skill_list":
                return {"ok": True, "error": None, "data": {"skills": [
                    {"id": s["id"], "name": s.get("name"), "pkg": s.get("pkg"),
                     "success": s.get("success", 0), "fail": s.get("fail", 0),
                     "degraded": s.get("degraded", False)}
                    for s in self.skills.values()]}}
            if ctype == "skill_put":
                return {"ok": True, "error": None,
                        "data": self.skill_put(args.get("skill") or {})}
            if ctype == "skill_get":
                skill = self.skills.get(args.get("id") or "")
                if skill is None:
                    raise StepError("skill_not_found",
                                    f"skill {args.get('id')} not found")
                return {"ok": True, "error": None, "data": {"skill": skill}}
            if ctype == "skill_delete":
                sid = args.get("id") or ""
                if sid not in self.skills:
                    raise StepError("skill_not_found", f"skill {sid} not found")
                del self.skills[sid]
                return {"ok": True, "error": None, "data": {"deleted": True}}
            if ctype == "skill_replay":
                return self.skill_replay(cmd_id, args.get("id") or "",
                                         args.get("args") or {}, emit)
            if ctype == "trajectory_last":
                if self.last_trajectory is None:
                    raise StepError("internal", "no successful program trajectory yet")
                return {"ok": True, "error": None,
                        "data": {"trajectory": self.last_trajectory}}
            if ctype == "shell":
                return {"ok": True, "error": None,
                        "data": self.do_shell(args.get("cmd") or "")}
            if ctype in ("shell_tap", "shell_swipe", "shell_key"):
                if not ctl.get("shell_enabled", True):
                    raise StepError("shell_disabled", "shell channel inactive")
                return {"ok": True, "error": None, "data": {
                    "exit": 0, "stdout": "", "stderr": "", "truncated": False,
                    "timedOut": False, "uid": 2000}}
            # other v1/v2 commands: delegate to the v2 brain (snap/screen/etc.
            # already handled above; the rest is exactly v2 behavior).
            return super().handle(cmd, emit)
        except StepError as e:
            data = {}
            if e.code == "node_not_found" and ctype in ("act", "tap_ref") \
                    and not self.is_blocked_fg():
                snap = self.snap_data(full=False, v3=True)
                data = {"delta": snap["delta"], "fp": snap["fp"],
                        "package": snap["package"], "seq": snap["seq"]}
            return {"ok": False, "data": data,
                    "error": {"code": e.code, "msg": e.msg}}


class FakePhone3:
    """WS v3 transport: ns=apac control+bulk + legacy control (simulated
    dual-homing). Outgoing CBOR binary frames; binary & text accepted."""

    def __init__(self, relay_url, device_id=None, token=None,
                 control_file=None, max_cmds=0, ns_mode="both"):
        self.relay = relay_url.rstrip("/")
        self.device_id = device_id or secrets.token_hex(8)
        self.token = token or secrets.token_bytes(32)
        self.enc_key, self.verifier = rb.derive_keys(self.device_id, self.token)
        self.brain = Brain3(control_file)
        self.max_cmds = max_cmds
        self.ns_mode = ns_mode
        self.handled = 0
        self.reply_cache = {}
        self.inflight = {}
        self._count_lock = threading.Lock()
        self.conns = {}  # (ns, chan) -> {ws, send_lock, event_buf, flush_handle}
        self.loop = None

    @property
    def pairing_code(self):
        tok = base64.urlsafe_b64encode(self.token).decode().rstrip("=")
        return f"RB1.{self.device_id}.{tok}"

    def pair(self):
        body = {"device_id": self.device_id,
                "verifier_b64": rb.b64e(self.verifier)}
        if self.ns_mode in ("both", "apac"):
            status, resp = rb.http_json(
                "POST", f"{self.relay}/v1/register?ns=apac", body=body)
            print(f"REGISTER apac HTTP {status} {resp}", flush=True)
            if status != 200 or not resp.get("ok"):
                print("apac register failed; continuing legacy-only", flush=True)
                self.ns_mode = "legacy"
        if self.ns_mode in ("both", "legacy"):
            status, resp = rb.http_json(
                "POST", f"{self.relay}/v1/pair", body=body)
            if status != 200 or not resp.get("ok"):
                raise SystemExit(f"pair failed: HTTP {status} {resp}")
        print(f"PAIRED device_id={self.device_id}", flush=True)
        print(f"CODE {self.pairing_code}", flush=True)

    def _bump(self):
        with self._count_lock:
            self.handled += 1
            return self.handled

    def execute(self, cmd, emit):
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

    # ---------------------------------------------------------- frame sending
    async def _send_frame(self, conn, kind, cmd_id, plain):
        wire = rb.encrypt_payload(self.enc_key, plain)
        raw = cbor_min.encode_envelope(kind, cmd_id, rb.b64d(wire["iv"]),
                                       rb.b64d(wire["ct"]))
        async with conn["send_lock"]:
            await conn["ws"].send(raw)

    def _emit_for(self, conn, cmd_id):
        def emit(ev):
            plain = dict(ev)
            plain.setdefault("id", cmd_id)
            print(f"EVENT {json.dumps(plain, ensure_ascii=False)}", flush=True)
            if conn["ns"] == "apac":
                # Coalescing §1.4: merge events within a 30ms window.
                buf = conn["event_buf"].setdefault(cmd_id, [])
                buf.append(plain)

                def flush(cid=cmd_id):
                    conn["flush_handles"].pop(cid, None)
                    events = conn["event_buf"].pop(cid, [])
                    if events:
                        asyncio.run_coroutine_threadsafe(
                            self._send_frame(conn, "event", cid,
                                             {"id": cid, "events": events}),
                            self.loop)

                def schedule(cid=cmd_id):
                    if cid not in conn["flush_handles"]:
                        conn["flush_handles"][cid] = self.loop.call_later(0.03, flush)

                self.loop.call_soon_threadsafe(schedule)
            else:
                asyncio.run_coroutine_threadsafe(
                    self._send_frame(conn, "event", cmd_id, plain), self.loop)
        return emit

    async def _run_cmd(self, conn, cmd):
        cmd_id = cmd["id"]
        self.brain.current_ns = conn["ns"] or "legacy"
        env = await asyncio.to_thread(self.execute, cmd, self._emit_for(conn, cmd_id))
        plain = {"id": cmd_id, "ok": env["ok"]}
        if env["ok"]:
            plain["data"] = env["data"]
        else:
            plain["error"] = env["error"]
            if env.get("data"):
                plain["data"] = env["data"]
        bulk_conn = self.conns.get((conn["ns"], "bulk"))
        ctl = self.brain.control()
        if ctl.get("bulk_absent"):
            bulk_conn = None  # v3.1 (t): no bulk peer
        if (cmd.get("args") or {}).get("bulk") and bulk_conn is not None \
                and ctl.get("bulk_stall"):
            # v3.1 (t): bulk socket accepts then goes silent; time-bounded
            # phone send (3 s) gives up -> result via control fallback.
            print(f"BULK_STALL id={cmd_id} ns={conn['ns']}", flush=True)
            await asyncio.sleep(3.0)
            if plain.get("data") is not None:
                plain["data"] = dict(plain["data"], via="control-fallback")
            await self._send_frame(conn, "result", cmd_id, plain)
        elif (cmd.get("args") or {}).get("bulk") and bulk_conn is not None:
            delay = int(self.brain.control().get("bulk_delay_ms") or 0)
            if delay:
                await asyncio.sleep(delay / 1000)  # simulated large bulk transfer
            print(f"BULK_SEND id={cmd_id} ns={conn['ns']}", flush=True)
            await self._send_frame(bulk_conn, "bulk", cmd_id, plain)
        else:
            if (cmd.get("args") or {}).get("bulk") and plain.get("data") is not None:
                plain["data"] = dict(plain["data"], via="control-fallback")
            await self._send_frame(conn, "result", cmd_id, plain)

    async def _conn_loop(self, ns, chan):
        import websockets

        base = self.relay
        ws_base = ("wss://" + base[8:]) if base.startswith("https://") else \
            ("ws://" + base[7:]) if base.startswith("http://") else base
        q = {"device_id": self.device_id, "role": "phone", "chan": chan, "bin": "1"}
        if ns == "apac":
            q["ns"] = "apac"
        url = f"{ws_base}/v1/ws?" + urllib.parse.urlencode(q)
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
                    conn = {"ws": ws, "ns": ns, "chan": chan,
                            "send_lock": asyncio.Lock(), "event_buf": {},
                            "flush_handles": {}}
                    self.conns[(ns, chan)] = conn
                    if chan == "control":
                        self.brain.reset_snap_state()
                    print(f"WS_CONNECTED ns={ns or 'legacy'} chan={chan}", flush=True)
                    tasks = []
                    async for raw in ws:
                        try:
                            if isinstance(raw, (bytes, bytearray)):
                                frame = cbor_min.decode_envelope(bytes(raw))
                                wire = {"iv": rb.b64e(frame["iv"]),
                                        "ct": rb.b64e(frame["ct"])}
                            else:
                                frame = json.loads(raw)
                                wire = frame
                        except Exception as e:
                            print(f"invalid frame ignored: {e}", flush=True)
                            continue
                        kind = frame.get("kind")
                        if kind == "hello":
                            print(f"HELLO ns={ns or 'legacy'} chan={chan} "
                                  f"pending={frame.get('pending')}", flush=True)
                            continue
                        if kind != "cmd":
                            continue
                        try:
                            cmd = rb.decrypt_payload(self.enc_key, wire)
                        except Exception as e:
                            print(f"command decryption failed: {e}", flush=True)
                            continue
                        if cmd.get("type") == "batch_cancel":
                            await self._run_cmd(conn, cmd)
                        else:
                            tasks.append(asyncio.ensure_future(
                                self._run_cmd(conn, cmd)))
                        if self.max_cmds and self.handled >= self.max_cmds:
                            print(f"DONE handled={self.handled}", flush=True)
                            return
                    print(f"WS_CLOSED clean ns={ns or 'legacy'} chan={chan}", flush=True)
            except Exception as e:
                code = getattr(e, "code", None)
                print(f"WS_CLOSED ns={ns or 'legacy'} chan={chan} code={code} "
                      f"{type(e).__name__}: {e}", flush=True)
                if code == 4000:
                    print("WS_REPLACED stopping", flush=True)
                    return
            finally:
                self.conns.pop((ns, chan), None)
            if self.max_cmds and self.handled >= self.max_cmds:
                print(f"DONE handled={self.handled}", flush=True)
                return
            delay = backoff[min(attempt, len(backoff) - 1)]
            attempt += 1
            await asyncio.sleep(delay)

    async def run(self):
        self.pair()
        self.loop = asyncio.get_event_loop()
        conns = []
        if self.ns_mode in ("both", "apac"):
            conns.append(("apac", "control"))
            conns.append(("apac", "bulk"))
        if self.ns_mode in ("both", "legacy"):
            conns.append(("", "control"))
        await asyncio.gather(*[self._conn_loop(ns, chan) for ns, chan in conns])


def main():
    ap = argparse.ArgumentParser(description="Fake RekanBridge v3 phone")
    ap.add_argument("--relay", required=True)
    ap.add_argument("--max-cmds", type=int, default=0)
    ap.add_argument("--device-id", default=None)
    ap.add_argument("--token-b64", default=None)
    ap.add_argument("--control-file", default=None)
    ap.add_argument("--ns", default="both", choices=["both", "apac", "legacy"])
    a = ap.parse_args()
    token = rb.b64d(a.token_b64) if a.token_b64 else None
    phone = FakePhone3(a.relay, device_id=a.device_id, token=token,
                       control_file=a.control_file, max_cmds=a.max_cmds,
                       ns_mode=a.ns)
    asyncio.run(phone.run())


if __name__ == "__main__":
    main()
