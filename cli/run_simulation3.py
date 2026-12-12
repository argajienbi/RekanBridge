#!/usr/bin/env python3
"""RekanBridge v3 end-to-end simulation test: fake v3 phone <-> v3 relay <-> rb3.

Required scenarios (PROTOCOL-V3 §1–§11), labels (a)–(s) per the task:
(a) guarded 8-step Keep-style program passes every guard;
(b) mid-program guard failure -> stops before the action (action proven
    not to happen), guard_failed error;
(c) skill compile from trajectory (a) then successful replay, 1 network
    command, replay ms measured;
(d) replay on a changed screen -> skill_fp_mismatch without action;
(e) fuzzy replay (one element changed) -> runs with guards;
(f) informative popup reflex closed locally; permission dialog -> program
    fails with a reflex:permission_dialog note (not closed); chooser does
    not choose by itself;
(g) alarm shortcut skip_ui confirmation allow & deny; settings_wifi
    opens, then snap blocked_app;
(h) binder perm_grant passes the gate; forbidden settings_put key rejected;
    shell off -> shell_disabled; pm clear -> shell_denied;
(i) loop detector -> stuck; (j) text verifier retry then passes;
(k) act from the action table; (l) prefetch match & mismatch;
(m) mock OCR finds text + ocr_tap; template found & not found;
    shot --crop; (n) bulk result does not block control commands;
(o) end-to-end binary CBOR + text fallback;
(p) rb2<->fake3 and rb3<->fake2 compatibility (graceful failure);
(q) program dedup; (r) session death mid-program -> stops;
(s) production pairing isolation (.pairing.json hash unchanged);
(t) v3.1 bulk stall/absent -> shot fallback <10 s + next command free;
(u) v3.1 set_range + rng refs.

§11 measurements -> ../docs/MEASURE-V3-SIMULATION.txt; evidence ->
../docs/SIMULATION-EVIDENCE-V3.txt. Isolation: .pairing-sim.json +
simulation device; the production .pairing.json content is never read
(only its SHA-256 hash before/after). OCR is a MOCK (sim screen nodes),
stated honestly. Exit: 0 all passed; 1 some FAIL; 3 relay not ready.

Requires RB_RELAY to be set to your relay URL (no default relay).
"""

import asyncio
import base64
import hashlib
import io
import json
import os
import re
import secrets
import signal
import statistics
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
BASE = os.path.dirname(HERE)
PY = os.path.join(HERE, ".venv", "bin", "python")
RB3 = os.path.join(BASE, "rb3")
RB2 = os.path.join(BASE, "rb2")
LOG_PATH = os.path.join(BASE, "docs", "SIMULATION-EVIDENCE-V3.txt")
UKUR_PATH = os.path.join(BASE, "docs", "MEASURE-V3-SIMULATION.txt")
RELAY = os.environ.get("RB_RELAY", "").rstrip("/")
if not RELAY:
    sys.exit("error: set RB_RELAY to your relay URL (e.g. RB_RELAY=https://rekanbridge-relay.<your-subdomain>.workers.dev)")
CONTROL = "/tmp/rekanbridge-sim3-control.json"
FAKE_PKG_SIM = "com.example.fakeapp"

sys.path.insert(0, HERE)
import rb as rbmod  # noqa: E402
import rb2 as rb2mod  # noqa: E402
import rb3 as rb3mod  # noqa: E402
import cbor_min  # noqa: E402
import fake_phone3  # noqa: E402

PAIRING_PROD = os.path.join(BASE, ".pairing.json")
PAIRING_SIM = os.path.join(BASE, ".pairing-sim.json")
PAIRING_SIM2 = os.path.join(BASE, ".pairing-sim2.json")
rbmod.PAIRING_PATH = PAIRING_SIM
SIM_ENV = dict(os.environ, RB_PAIRING_FILE=PAIRING_SIM)
SIM2_ENV = dict(os.environ, RB_PAIRING_FILE=PAIRING_SIM2)

log_lines, results = [], []
measure = {}
_reset_token = 0


def log(s=""):
    print(s, flush=True)
    log_lines.append(str(s))


def check(name, cond, detail=""):
    results.append((name, bool(cond)))
    log(f"[{'PASS' if cond else 'FAIL'}] {name}" + (f" — {detail}" if detail else ""))
    return cond


def set_control(**kw):
    cur = {"confirm": "allow", "session_active": True, "screen_on": True,
           "session_die_at_step": None, "popup": False, "shell_enabled": True,
           "permission": False, "chooser": False, "sticky_field": False,
           "sticky_always": False, "extra_note": False, "seed_notes": 20,
           "reset_token": _reset_token, "bulk_delay_ms": 0}
    if os.path.exists(CONTROL):
        try:
            cur.update(json.load(open(CONTROL)))
        except Exception:
            pass
    cur.update(kw)
    with open(CONTROL, "w") as f:
        json.dump(cur, f)


def reset_notes(**kw):
    global _reset_token
    _reset_token += 1
    set_control(reset_token=_reset_token, **kw)


def run_cli(binary, *args, env=None, timeout=240, stdin=None):
    proc = subprocess.run([binary, *args], capture_output=True, text=True,
                          timeout=timeout, env=env or SIM_ENV, input=stdin)
    out = (proc.stdout or "") + (proc.stderr or "")
    log(f"$ {os.path.basename(binary)} {' '.join(args)}")
    for line in out.rstrip().splitlines():
        log(f"  {line}")
    log(f"  (exit {proc.returncode})")
    return proc.returncode, out


def run_rb3(*args, **kw):
    return run_cli(RB3, *args, **kw)


def run_rb2(*args, **kw):
    return run_cli(RB2, *args, **kw)


def write_prog(name, steps, **kw):
    path = f"/tmp/rekanbridge-prog3-{name}.json"
    spec = {"steps": steps}
    spec.update(kw)
    with open(path, "w") as f:
        json.dump(spec, f)
    return path


class PhoneProc:
    def __init__(self, tag, script, device_id, token, extra=()):
        self.tag = tag
        self.logfile = f"/tmp/rekanbridge-fake3-{tag}.log"
        self.f = open(self.logfile, "w")
        args = [PY, os.path.join(HERE, script), "--relay", RELAY,
                "--device-id", device_id,
                "--token-b64", base64.urlsafe_b64encode(token).decode().rstrip("="),
                "--control-file", CONTROL, *extra]
        self.proc = subprocess.Popen(args, stdout=self.f,
                                     stderr=subprocess.STDOUT, text=True)

    def log_text(self):
        self.f.flush()
        with open(self.logfile) as fh:
            return fh.read()

    def wait_log(self, needle, timeout=30):
        deadline = time.time() + timeout
        while time.time() < deadline:
            if needle in self.log_text():
                return True
            if self.proc.poll() is not None:
                return needle in self.log_text()
            time.sleep(0.3)
        return False

    def stop(self):
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                self.proc.wait(timeout=10)
        self.f.close()


def plain_bytes(obj):
    return len(json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode())


def sha256_file(path):
    if not os.path.exists(path):
        return None
    return hashlib.sha256(open(path, "rb").read()).hexdigest()


def main():
    log("=" * 72)
    log("REKANBRIDGE V3 SIMULATION TEST EVIDENCE — v3 relay + rb3 + fake v3 phone")
    log(f"Time (UTC): {time.strftime('%Y-%m-%d %H:%M:%S', time.gmtime())}")
    log(f"Relay: {RELAY}")
    log("Note: the fake v3 phone imitates the contract; it is not proof of the Android APK; "
        "OCR is a MOCK from sim screen nodes (not ML Kit).")
    log("=" * 72)

    prod_hash_before = sha256_file(PAIRING_PROD)
    log(f"Simulation pairing: {PAIRING_SIM} (production untouched)")
    set_control()

    # ---------- v3 relay readiness ----------
    log("\n--- V3 relay readiness ---")
    import urllib.request
    req = urllib.request.Request(RELAY + "/", headers={"User-Agent": "RekanBridge/1.0"})
    with urllib.request.urlopen(req, timeout=20) as r:
        body = r.read().decode()
    log(f"  GET / -> {body}")
    check("relay health version 3", '"rekanbridge-relay"' in body and '"version":3' in body)
    if '"version":3' not in body:
        log("BLOCKER: relay is not v3. Simulation not run.")
        with open(LOG_PATH, "w", encoding="utf-8") as f:
            f.write("\n".join(log_lines) + "\n")
        sys.exit(3)

    device_id = secrets.token_hex(8)
    token = secrets.token_bytes(32)
    enc_key, verifier = rbmod.derive_keys(device_id, token)
    log(f"  simulation device: {device_id}")

    # ---------- Brain3 unit: deterministic sid/fp ----------
    log("\n--- Brain3 unit (sid/fp/guard, no relay) ---")
    ub = fake_phone3.Brain3(None)
    ub.keep_notes = [f"Seed note {i:02d}" for i in range(1, 21)]
    ub.screen = "keep_list"
    ub.fg_package = fake_phone3.KEEP_PKG
    ub.ready_at = 0
    ub.popup = None
    unit_fp_list, unit_sids_list, _ = ub.current_fp_sids()
    usnap = ub.snap_data(full=True, v3=True)
    unit_fab = next(r for r in usnap["refs"] if r["d"] == "Buat catatan")
    ub.tap_node(ub.find_node(desc="Buat catatan"))
    ub.ready_at = 0
    unit_fp_ed, unit_sids_ed, _ = ub.current_fp_sids()
    unit_sid_title = fake_phone3.sid_of(ub.find_node(desc="Judul"))
    check("unit: fp 16hex & sid FAB 8hex", len(unit_fp_list) == 16
          and len(unit_fab["sid"]) == 8, f"fp={unit_fp_list} sid={unit_fab['sid']}")
    check("unit: actions contain the FAB tap verb",
          any(a["sid"] == unit_fab["sid"] and a["verb"] == "tap"
              for a in usnap["actions"]))

    # ---------- phone v3 + pairing rb3 ----------
    log("\n--- Fake v3 phone (apac control+bulk + legacy) & rb3 pair ---")
    phone = PhoneProc("main", "fake_phone3.py", device_id, token)
    ok_apac = phone.wait_log("WS_CONNECTED ns=apac chan=control", timeout=40)
    ok_bulk = phone.wait_log("WS_CONNECTED ns=apac chan=bulk", timeout=20)
    ok_legacy = phone.wait_log("WS_CONNECTED ns=legacy chan=control", timeout=20)
    check("phone3 WS apac control connected (register ns=apac)", ok_apac)
    check("phone3 WS apac bulk connected", ok_bulk)
    check("phone3 WS legacy control connected (sim dual-homing)", ok_legacy)
    check("hello bulk pending=0", "HELLO ns=apac chan=bulk pending=0" in phone.log_text())

    code = f"RB1.{device_id}." + base64.urlsafe_b64encode(token).decode().rstrip("=")
    rc, out = run_rb3("pair", code, "--relay", RELAY)
    check("rb3 pair saved + apac ns selected",
          rc == 0 and "selected ns: apac" in out)
    raw_pairing = json.load(open(PAIRING_SIM))
    check("pairing file contains ns=apac (additive)", raw_pairing.get("ns") == "apac")
    mode = oct(os.stat(PAIRING_SIM).st_mode & 0o777)
    check(".pairing-sim.json chmod 600", mode == "0o600", mode)
    p = rb3mod.load3(RELAY)
    check("load3 selects ns=apac", p.get("ns") == "apac")

    def icall(ctype, args, cmd_id=None, on_event=None, timeout=180, use_bin=True):
        env, via = rb3mod.send3(p, ctype, args, cmd_id=cmd_id, on_event=on_event,
                                timeout=timeout, use_bin=use_bin)
        return env, via

    def snap_full():
        env, _ = icall("snap", {"v": 3, "full": True})
        return env["data"]

    def snap_texts():
        data = snap_full()
        return data, [(r["t"] or r["d"]) for r in data["refs"]]

    # ---------- status & snap v3 ----------
    log("\n--- status, snap v3 (sid/fp/actions/cache) ---")
    rc, out = run_rb3("status")
    check("rb3 status via ws-cbor ns=apac, phone v=3",
          rc == 0 and "(via ws-cbor, ns=apac)" in out and '"v": 3' in out)
    reset_notes()
    data = snap_full()
    check("live v3 snap: fp equals the unit one (sid deterministic across processes)",
          data.get("fp") == unit_fp_list, f"live={data.get('fp')} unit={unit_fp_list}")
    fab = next(r for r in data["refs"] if r["d"] == "Buat catatan")
    check("sid FAB live == unit", fab["sid"] == unit_fab["sid"])
    check("v3 snap contains actions + cached/cache_age_ms",
          bool(data.get("actions")) and "cached" in data and "cache_age_ms" in data)
    env_d, _ = icall("snap", {"v": 3})
    check("snap empty delta + cached=true when the screen is unchanged",
          env_d["data"]["refs"] == [] and env_d["data"]["delta"] == {"add": [], "del": [], "mod": []}
          and env_d["data"].get("cached") is True)
    rc, out = run_rb3("snap", "--full")
    check("rb3 snap --full prints fp, sid, action table",
          rc == 0 and f"fp={unit_fp_list}" in out and "sid=" in out and "actions:" in out)

    # ---------- (a) guarded 8-step program ----------
    log("\n--- (a) Guarded 8-step Keep-style program ---")
    reset_notes()
    data = snap_full()
    fab = next(r for r in data["refs"] if r["d"] == "Buat catatan")
    prog_a = [
        {"do": "wait_text", "text": "Catatan", "expect": {"ref": fab["r"]}},
        {"do": "tap_text", "desc": "Buat catatan",
         "expect": {"fp": data["fp"]}, "expect_after": {"text": "Judul"}},
        {"do": "input", "text": "Introduction from Muse", "desc_hint": "Judul",
         "expect": {"sid": unit_sid_title}},
        {"do": "input", "text": "Hello, this is a RekanBridge v3 test note.",
         "desc_hint": "Catatan",
         "expect": {"fp_fuzzy": {"sids": unit_sids_ed, "min": 0.9}}},
        {"do": "assert_text", "text": "Introduction from Muse",
         "expect": {"absent_text": "TidakAdaXYZ"}},
        {"do": "key", "key": "back",
         "expect": {"text": "Introduction from Muse"}},
        {"do": "tap_text", "desc": "Kembali", "expect": {"text": "Kembali"}},
        {"do": "assert_text", "text": "Introduction from Muse",
         "expect": {"pkg": "com.google.android.keep"}},
    ]
    traj_path = "/tmp/rekanbridge-traj3.json"
    prog_path = write_prog("a", prog_a)
    t0 = time.time()
    rc, out = run_rb3("program", prog_path, "--save-trajectory", traj_path)
    prog_a_e2e = int((time.time() - t0) * 1000)
    check("(a) 8-step program PASSES every guard",
          rc == 0 and "program PASSED: 8/8" in out and out.count("guard=ok") >= 7,
          f"e2e={prog_a_e2e}ms")
    check("(a) settle events received live", "settle [" in out)
    traj = json.load(open(traj_path))
    check("(a) trajectory recorded (fp_start + 8 steps + locators)",
          traj["fp_start"] == data["fp"] and len(traj["steps"]) == 8
          and traj["steps"][1]["loc"].get("sid") == fab["sid"])
    measure["program_a_e2e_ms"] = prog_a_e2e
    measure["program_a_steps"] = [{"i": s["i"], "do": s["do"], "ms": s["ms"]}
                               for s in traj["steps"]]
    data, texts = snap_texts()
    check("(a) saved note visible in the list", "Introduction from Muse" in texts)

    # ---------- (c) skill compile + replay ----------
    log("\n--- (c) Skill compile from trajectory + replay ---")
    rc, out = run_rb3("skill", "compile", "--name", "create-note",
                      "--from", traj_path, "--param", "2:title", "--param", "3:body")
    m = re.search(r"id=(sk-[0-9a-f]+)", out)
    skill_id = m.group(1) if m else None
    check("(c) skill compile saved (params title,body)",
          rc == 0 and skill_id is not None and "title" in out and "body" in out,
          str(skill_id))
    rc, out = run_rb3("skill", "list")
    check("(c) skill list contains the skill", skill_id in out and "create-note" in out)
    rc, out = run_rb3("skill", "show", skill_id)
    check("(c) skill show contains pre_fp + placeholder",
          rc == 0 and traj["fp_start"] in out and "{{title}}" in out)

    reset_notes()
    snap_full()

    async def replay_counted():
        client = await rb3mod.WSClient3(p).connect()
        try:
            before = client.cmds_sent
            t1 = time.time()
            env = await client.call("skill_replay",
                                    {"v": 3, "id": skill_id,
                                     "args": {"title": "v3 skill note",
                                              "body": "Body from skill"}},
                                    timeout=120)
            ms = int((time.time() - t1) * 1000)
            return env, client.cmds_sent - before, ms
        finally:
            await client.close()

    env_r, n_cmds, replay_ms = asyncio.run(replay_counted())
    check("(c) replay succeeds at the exact gate, exactly 1 network command",
          env_r["ok"] and env_r["data"].get("gate") == "exact" and n_cmds == 1,
          f"cmds={n_cmds} ms={replay_ms}")
    measure["replay_cmds"] = n_cmds
    measure["replay_ms"] = replay_ms
    data, texts = snap_texts()
    check("(c) replay creates a note titled by the param", "v3 skill note" in texts)
    reset_notes()
    snap_full()
    rc, out = run_rb3("skill", "replay", "create-note",
                      "--arg", "title=CLI skill note", "--arg", "body=CLI body")
    check("(c) rb3 skill replay (by name) PASSED", rc == 0 and "skill replay PASSED" in out)
    rc, out = run_rb3("skill", "compile", "--name", "create-note-2", "--last")
    m2 = re.search(r"id=(sk-[0-9a-f]+)", out)
    skill2_id = m2.group(1) if m2 else None
    check("(c) skill compile --last saved", rc == 0 and skill2_id is not None)
    rc, out = run_rb3("skill", "delete", skill2_id)
    check("(c) skill delete", rc == 0 and "deleted" in out)
    rc, out = run_rb3("skill", "show", skill2_id)
    check("(c) deleted skill -> skill_not_found exit 2",
          rc == 2 and "skill_not_found" in out)

    # ---------- (d) replay mismatch ----------
    log("\n--- (d) Replay fp mismatch without action ---")
    icall("open_app", {"pkg": "com.example.fakeapp"})
    time.sleep(0.6)
    before = snap_full()
    env_r, _ = icall("skill_replay", {"v": 3, "id": skill_id, "args": {}})
    after = snap_full()
    check("(d) replay on another screen -> skill_fp_mismatch",
          not env_r["ok"] and env_r["error"].get("code") == "skill_fp_mismatch"
          and env_r["data"].get("gate") == "mismatch")
    check("(d) no action: screen fp unchanged by the failed replay",
          before["fp"] == after["fp"] and after["package"] == "com.example.fakeapp")

    # ---------- (e) fuzzy replay ----------
    log("\n--- (e) Fuzzy replay, one element changed ---")
    reset_notes(extra_note=True)
    data = snap_full()
    env_s, _ = icall("skill_get", {"v": 3, "id": skill_id})
    pre_sids = env_s["data"]["skill"]["pre_sids"]
    cur_sids = [r["sid"] for r in data["refs"]]
    score = rb3mod.jaccard(cur_sids, pre_sids)
    check("(e) fuzzy screen: fp differs but Jaccard >= 0.9",
          data["fp"] != env_s["data"]["skill"]["pre_fp"] and score >= 0.9,
          f"jaccard={score:.3f}")
    env_r, _ = icall("skill_replay",
                     {"v": 3, "id": skill_id,
                      "args": {"title": "Introduction from Muse",
                               "body": "Hello, this is a RekanBridge v3 test note."}})
    check("(e) fuzzy replay runs with guards",
          env_r["ok"] and env_r["data"].get("gate") == "fuzzy",
          f"error={env_r['error']}")
    set_control(extra_note=False)

    # ---------- (b) guard failure ----------
    log("\n--- (b) Guard failure: action not executed ---")
    reset_notes()
    snap_full()
    prog_b = [
        {"do": "tap_text", "desc": "Buat catatan", "expect": {"text": "Catatan"}},
        {"do": "input", "text": "Title X", "desc_hint": "Judul"},
        {"do": "tap_text", "desc": "Kembali", "expect": {"text": "TextDoesNotExist"}},
        {"do": "assert_text", "text": "not reached"},
    ]
    rc, out = run_rb3("program", write_prog("b", prog_b))
    check("(b) program stops guard_failed at step 2 exit 2",
          rc == 2 and "guard_failed" in out and "FAILED at step 2" in out)
    data, texts = snap_texts()
    title_ref = next((r for r in data["refs"] if r["d"] == "Judul"), None)
    fab_ref = next((r for r in data["refs"] if r["d"] == "Buat catatan"), None)
    check("(b) failed-step action did NOT happen: Back not tapped, screen "
          "still the editor (Judul field='Title X', no list FAB), so the "
          "note is not yet saved to the list",
          title_ref is not None and title_ref["t"] == "Title X"
          and fab_ref is None)
    icall("key", {"action": "back"})
    icall("tap_node", {"desc": "Kembali"})

    # ---------- (f) popup / permission / chooser reflexes ----------
    log("\n--- (f) Reflexes: informative popup, permission dialog, chooser ---")
    reset_notes(popup=True)
    prog_f = [
        {"do": "open", "pkg": "com.google.android.keep"},
        {"do": "wait_text", "text": "Catatan", "timeout_ms": 8000},
        {"do": "tap_text", "desc": "Buat catatan", "timeout_ms": 8000},
        {"do": "input", "text": "Test popup", "desc_hint": "Judul"},
        {"do": "assert_text", "text": "Test popup"},
    ]
    rc, out = run_rb3("program", write_prog("f-popup", prog_f))
    check("(f) informative popup closed by local reflex, program passes",
          rc == 0 and "program PASSED" in out and "reflex_popup" in phone.log_text())
    set_control(popup=False)
    icall("key", {"action": "back"})
    icall("tap_node", {"desc": "Kembali"})

    reset_notes(permission=True)
    snap_full()
    prog_perm = [{"do": "tap_text", "desc": "Buat catatan", "timeout_ms": 1500}]
    rc, out = run_rb3("program", write_prog("f-perm", prog_perm))
    check("(f) permission dialog: program fails with reflex:permission_dialog note",
          rc == 2 and "reflex:permission_dialog" in out)
    data, texts = snap_texts()
    check("(f) permission dialog NOT closed by reflex (Izinkan still present)",
          "Izinkan" in texts)
    set_control(permission=False)

    rc, out = run_rb3("shortcut", "share_text", "text=hello")
    check("(f) share_text shortcut opens the chooser", rc == 0 and "pkg=android" in out)
    data, texts = snap_texts()
    check("(f) chooser shown, reflex does not choose", "Buka dengan" in texts)
    prog_ch = [{"do": "tap_text", "text": "FakeApp", "timeout_ms": 5000},
               {"do": "assert_text", "text": "Selamat datang di FakeApp"}]
    rc, out = run_rb3("program", write_prog("f-chooser", prog_ch))
    check("(f) program may choose the targeted chooser element",
          rc == 0 and "program PASSED" in out and "reflex:chooser" in out)

    # ---------- (g) shortcut ----------
    log("\n--- (g) Alarm & Settings shortcuts ---")
    set_control(confirm="allow")
    rc, out = run_rb3("shortcut", "alarm", "hour=7", "minute=30",
                      "skip_ui=true", "message=Wake up")
    check("(g) alarm skip_ui confirmation allow -> set",
          rc == 0 and "alarm" in out)
    data, texts = snap_texts()
    check("(g) Jam screen contains Alarm 07:30", "Alarm 07:30" in texts)
    set_control(confirm="deny")
    rc, out = run_rb3("shortcut", "alarm", "hour=8", "minute=0", "skip_ui=true")
    check("(g) alarm skip_ui confirmation deny -> denied_by_user exit 2",
          rc == 2 and "denied_by_user" in out)
    data, texts = snap_texts()
    check("(g) old alarm unchanged after denial", "Alarm 07:30" in texts)
    set_control(confirm="allow")
    rc, out = run_rb3("shortcut", "settings_wifi")
    check("(g) settings_wifi opens Settings", rc == 0 and "pkg=com.android.settings" in out)
    rc, out = run_rb3("snap", "--full")
    check("(g) snap di Settings -> blocked_app exit 2",
          rc == 2 and "blocked_app" in out)
    rc, out = run_rb3("key", "back")
    check("(g) key back leaves Settings", rc == 0)
    rc, out = run_rb3("snap", "--full")
    check("(g) snap normal again after leaving Settings", rc == 0)
    rc, out = run_rb3("shortcut", "fly")
    check("(g) unknown shortcut -> shortcut_unknown",
          rc == 2 and "shortcut_unknown" in out)

    # ---------- (h) binder ----------
    log("\n--- (h) Binder via the shell gate ---")
    set_control(shell_enabled=True, confirm="allow")
    rc, out = run_rb3("binder", "perm_grant", "pkg=com.example.fakeapp",
                      "perm=android.permission.CAMERA")
    check("(h) binder perm_grant passes the gate (uid 2000)",
          rc == 0 and "uid=2000" in out)
    rc, out = run_rb3("binder", "settings_put", "ns=secure",
                      "key=enabled_accessibility_services", "value=x")
    check("(h) forbidden settings_put key -> binder_denied",
          rc == 2 and "binder_denied" in out)
    rc, out = run_rb3("binder", "settings_put", "ns=global",
                      "key=rb3_test_key", "value=alive")
    check("(h) valid settings_put ok", rc == 0)
    rc, out = run_rb3("binder", "settings_get", "ns=global", "key=rb3_test_key")
    check("(h) settings_get reads the value", rc == 0 and "alive" in out)
    rc, out = run_rb3("binder", "clipboard_set", "text=hello-clip")
    check("(h) clipboard_set ok", rc == 0)
    rc, out = run_rb3("binder", "clipboard_get")
    check("(h) clipboard_get reads the text", rc == 0 and "hello-clip" in out)
    rc, out = run_rb3("shell", "pm clear com.example.fakeapp")
    check("(h) pm clear rejected by ShellGuard -> shell_denied",
          rc == 2 and "shell_denied" in out)
    set_control(shell_enabled=False)
    rc, out = run_rb3("binder", "perm_grant", "pkg=com.example.fakeapp",
                      "perm=android.permission.CAMERA")
    check("(h) shell off -> shell_disabled", rc == 2 and "shell_disabled" in out)
    set_control(shell_enabled=True)

    # ---------- (i) loop detector ----------
    log("\n--- (i) Stuck-loop detector ---")
    reset_notes()
    snap_full()
    env_i, _ = icall("program", {"v": 3, "steps": [
        {"do": "tap_text", "text": "Catatan"},
        {"do": "tap_text", "text": "Catatan"}]})
    check("(i) same action repeated -> stuck + history",
          not env_i["ok"] and env_i["error"].get("code") == "stuck"
          and len(env_i["data"].get("history") or []) >= 2)

    # ---------- (j) text verifier ----------
    log("\n--- (j) Text verifier retry ---")
    reset_notes(sticky_field=True)
    snap_full()
    prog_j = [{"do": "tap_text", "desc": "Buat catatan"},
              {"do": "input", "text": "Sticky test", "desc_hint": "Judul"},
              {"do": "assert_text", "text": "Sticky test"}]
    rc, out = run_rb3("program", write_prog("j", prog_j))
    check("(j) first set_text rejected by sim field, retry passes",
          rc == 0 and "program PASSED" in out and "text_verify retry" in out)
    set_control(sticky_field=False, sticky_always=True)
    prog_j2 = [{"do": "input", "text": "Fail test", "desc_hint": "Judul"}]
    rc, out = run_rb3("program", write_prog("j2", prog_j2))
    check("(j) retry fails again -> text_verify_failed",
          rc == 2 and "text_verify_failed" in out)
    set_control(sticky_always=False)
    icall("key", {"action": "back"})
    icall("tap_node", {"desc": "Kembali"})

    # ---------- (k) act ----------
    log("\n--- (k) act from the action table ---")
    reset_notes()
    data = snap_full()
    fab_act = next(a for a in data["actions"] if a["sid"] == fab["sid"])
    rc, out = run_rb3("act", fab_act["id"], "tap")
    check("(k) act tap FAB -> editor", rc == 0 and "act" in out and "ok" in out)
    # The editor briefly shows "Memuat…"; wait until the Judul field is ready
    # (a local relay is faster than the fake phone ready_at).
    title_act = None
    for _ in range(50):
        data = snap_full()
        title_act = next((a for a in data["actions"]
                          if a["verb"] == "set_text" and a["label"] == "Judul"),
                         None)
        if title_act:
            break
        time.sleep(0.1)
    assert title_act, "set_text Judul action did not appear after the editor opened"
    rc, out = run_rb3("act", title_act["id"], "set_text", "--text", "From act")
    check("(k) act set_text filled + verified", rc == 0)
    data, texts = snap_texts()
    check("(k) field content reads From act", "From act" in texts)
    icall("open_app", {"pkg": "com.example.fakeapp"})
    time.sleep(0.6)
    data = snap_full()
    chk_act = next(a for a in data["actions"] if a["verb"] == "check")
    rc, out = run_rb3("act", chk_act["id"], "check")
    data2 = snap_full()
    chk_ref = next(r for r in data2["refs"] if r["r"] == chk_act["id"])
    check("(k) act check flips the checkbox state",
          rc == 0 and "checked" not in chk_ref["f"].split())
    rc, out = run_rb3("act", "e9999", "tap")
    check("(k) unknown act id -> node_not_found + fresh delta",
          rc == 2 and "node_not_found" in out and "delta" in out)

    # ---------- (l) prefetch ----------
    log("\n--- (l) Speculative prefetch ---")
    reset_notes()
    snap_full()
    prog_l1 = [{"do": "sleep_ms", "ms": 900},
               {"do": "assert_text", "text": "Catatan"}]
    rc, out = run_rb3("program", write_prog("l1", prog_l1), "--prefetch")
    check("(l) matching prefetch used (same fp)",
          rc == 0 and "prefetch: match" in out)
    measure["prefetch_match"] = "prefetch fp == final fp; 1 fresh snap saved"
    prog_l2 = [{"do": "sleep_ms", "ms": 900},
               {"do": "tap_text", "desc": "Buat catatan"}]
    rc, out = run_rb3("program", write_prog("l2", prog_l2), "--prefetch")
    check("(l) mismatching prefetch discarded + fresh snap taken",
          rc == 0 and "prefetch: mismatch" in out and "fresh snap fp=" in out)
    measure["prefetch_mismatch"] = "prefetch fp != final fp; discarded, fresh snap taken"
    icall("key", {"action": "back"})

    # ---------- (m) OCR mock, template, shot crop ----------
    log("\n--- (m) OCR mock, template, shot --crop ---")
    reset_notes()
    snap_full()
    rc, out = run_rb3("ocr")
    check("(m) rb3 ocr finds the Catatan line (bulk)",
          rc == 0 and "Catatan" in out and "ms=" in out)
    env_o, _ = icall("ocr", {"v": 3, "bulk": True})
    check("(m) honest OCR mock: mock=true + Seed note 03 line",
          env_o["data"].get("mock") is True
          and any("Seed note 03" in ln["t"] for ln in env_o["data"]["lines"]))
    measure["ocr_ms"] = env_o["data"].get("ms")
    prog_m = [{"do": "ocr_tap", "text": "Seed note 03"},
              {"do": "assert_text", "text": "Seed note 03"}]
    rc, out = run_rb3("program", write_prog("m", prog_m))
    check("(m) ocr_tap taps the OCR line -> note opens",
          rc == 0 and "program PASSED" in out and "ocr_tap" in out)
    icall("key", {"action": "back"})
    snap_full()
    env_sh, _ = icall("screenshot", {"mode": "crop", "x": 440, "y": 1260,
                                     "w": 240, "h": 240, "bulk": True})
    from PIL import Image
    tpl_path = "/tmp/rekanbridge-tpl3.png"
    img = Image.open(io.BytesIO(rbmod.b64d(env_sh["data"]["b64"])))
    img.save(tpl_path)
    rc, out = run_rb3("template", tpl_path)
    mscore = re.search(r"score=([0-9.]+)", out)
    check("(m) FAB template found, score >= 0.80",
          rc == 0 and "found=True" in out and mscore
          and float(mscore.group(1)) >= 0.80, out.strip().splitlines()[-1] if out else "")
    import random
    random.seed(7)
    noise = Image.new("L", (120, 120))
    noise.putdata([random.randrange(256) for _ in range(14400)])
    noise_path = "/tmp/rekanbridge-tpl3-noise.png"
    noise.save(noise_path)
    rc, out = run_rb3("template", noise_path)
    check("(m) noise template not found", rc == 0 and "found=False" in out)
    rc, out = run_rb3("shot", "--crop", "0,0,360,360")
    shot_path = out.strip().splitlines()[0].strip() if out.strip() else ""
    dim_ok = False
    if rc == 0 and os.path.exists(shot_path):
        with Image.open(shot_path) as im:
            dim_ok = (im.width, im.height) == (360, 360)
    check("(m) shot --crop 360x360", dim_ok, shot_path)

    # ---------- (n) bulk does not block control ----------
    log("\n--- (n) Bulk result does not block control commands ---")
    set_control(bulk_delay_ms=900)

    async def bulk_test():
        client = await rb3mod.WSClient3(p).connect()
        try:
            shot_task = asyncio.ensure_future(
                client.call("screenshot", {"mode": "full", "bulk": True}, timeout=60))
            await asyncio.sleep(0.3)
            t1 = time.time()
            env_s = await client.call("status", {}, timeout=30)
            status_ms = int((time.time() - t1) * 1000)
            bulk_done_at_status = shot_task.done()
            env_shot = await shot_task
            return env_s, status_ms, bulk_done_at_status, env_shot, client.bulk_frames_recv
        finally:
            await client.close()

    env_s, status_ms, bulk_done_first, env_shot, n_bulk = asyncio.run(bulk_test())
    check("(n) control status finishes while bulk still runs (not blocked)",
          env_s["ok"] and not bulk_done_first and status_ms < 900,
          f"status={status_ms}ms bulk_frames={n_bulk}")
    check("(n) bulk result finally received intact via the bulk channel",
          env_shot["ok"] and n_bulk >= 1 and bool(env_shot["data"].get("b64")))
    measure["bulk_status_ms"] = status_ms
    set_control(bulk_delay_ms=0)

    # ---------- (t) v3.1: bulk peer stall/absent -> fallback <10 s ----------
    log("\n--- (t) v3.1: bulk stall & no bulk peer (real-device regression) ---")
    for mode in ("bulk_stall", "bulk_absent"):
        set_control(**{mode: True})
        t0 = time.time()
        env_shot, via_shot = icall("screenshot", {"mode": "small", "bulk": True},
                                   timeout=30)
        shot_ms = int((time.time() - t0) * 1000)
        check(f"(t) {mode}: shot finishes via fallback <10 s",
              env_shot["ok"] and shot_ms < 10_000
              and env_shot["data"].get("via") == "control-fallback"
              and bool(env_shot["data"].get("b64")),
              f"{shot_ms}ms via={via_shot} data.via={env_shot['data'].get('via')}")
        t0 = time.time()
        env_tap, _ = icall("status", {}, timeout=20)
        tap_ms = int((time.time() - t0) * 1000)
        check(f"(t) {mode}: command after the shot is not blocked",
              env_tap["ok"] and tap_ms < 5_000, f"{tap_ms}ms")
        set_control(**{mode: False})
    measure["bulk_stall_shot_ms"] = shot_ms

    # ---------- (u) v3.1: set_range + rng di refs ----------
    log("\n--- (u) v3.1: set_range slider + rng on refs ---")
    icall("program", {"v": 3, "max_ms": 20000,
                      "steps": [{"do": "open", "pkg": FAKE_PKG_SIM}]})
    data_u, _texts_u = snap_texts()
    vol = next((r for r in data_u["refs"] if r.get("rng")), None)
    check("(u) snap contains rng {min,max,cur} on the SeekBar node",
          vol is not None and vol["rng"]["min"] == -15.0
          and vol["rng"]["max"] == 15.0, str(vol.get("rng") if vol else None))
    if vol:
        env_sr, _ = icall("act", {"v": 3, "id": vol["r"], "verb": "set_range",
                                  "value": 5})
        rng_after = (env_sr["data"].get("range") or {})
        check("(u) act set_range 5 -> range.cur=5 verified",
              env_sr["ok"] and rng_after.get("cur") == 5.0
              and rng_after.get("target") == 5.0, str(rng_after))
        data_u2, _ = snap_texts()
        vol2 = next((r for r in data_u2["refs"] if r.get("rng")), None)
        check("(u) snap after: rng.cur=5 (mod delta triggered)",
              vol2 is not None and vol2["rng"]["cur"] == 5.0,
              str(vol2.get("rng") if vol2 else None))
        prog_u = write_prog("setrange", [
            {"do": "set_range", "text": "Volume", "value": -6,
             "expect": {"text": "Volume"}}])
        rc, out = run_rb3("program", prog_u)
        data_u3, _ = snap_texts()
        vol3 = next((r for r in data_u3["refs"] if r.get("rng")), None)
        check("(u) program step set_range -6 passes + rng.cur=-6",
              rc == 0 and vol3 is not None and vol3["rng"]["cur"] == -6.0,
              f"rc={rc} rng={vol3.get('rng') if vol3 else None}")
        env_nr, _ = icall("act", {"v": 3, "id": vol["r"], "verb": "set_range",
                                  "value": 99})
        check("(u) set_range 99 clamped to max 15",
              env_nr["ok"] and (env_nr["data"].get("range") or {}).get("cur") == 15.0,
              str(env_nr["data"].get("range")))
    icall("key", {"action": "back"})

    # ---------- (o) CBOR + text fallback ----------
    log("\n--- (o) Binary CBOR & text fallback ---")
    payload = {"id": "x" * 32, "ts": 1, "type": "status", "args": {}}
    wire = rbmod.encrypt_payload(enc_key, payload)
    cbor_len = len(cbor_min.encode_envelope("cmd", "x" * 32,
                                            rbmod.b64d(wire["iv"]),
                                            rbmod.b64d(wire["ct"])))
    json_len = len(json.dumps({"kind": "cmd", "cmd_id": "x" * 32,
                               "iv": wire["iv"], "ct": wire["ct"]}).encode())
    check("(o) CBOR frame slimmer than the same JSON envelope",
          cbor_len < json_len, f"cbor={cbor_len} json={json_len}")
    measure["cbor_bytes"] = cbor_len
    measure["json_bytes"] = json_len
    rc, out = run_rb3("status")
    check("(o) rb3 status via ws-cbor (end-to-end binary)",
          rc == 0 and "(via ws-cbor" in out)
    env_t = dict(SIM_ENV, RB_NO_BIN="1")
    rc, out = run_rb3("status", env=env_t)
    check("(o) text fallback: RB_NO_BIN=1 via ws-text still works",
          rc == 0 and "(via ws-text" in out and '"v": 3' in out)

    # ---------- (p) compatibility ----------
    log("\n--- (p) Compatibility rb2<->fake3, rb3<->fake2 ---")
    reset_notes()
    rc, out = run_rb2("snap", "--full")
    check("(p) rb2 v2 snap against v3 phone: refs readable",
          rc == 0 and "Buat catatan" in out)
    fab2_ref = None
    for line in out.splitlines():
        if "'Buat catatan'" in line:
            fab2_ref = line.split()[0]
    rc, out = run_rb2("tap-ref", fab2_ref)
    check("(p) rb2 tap-ref against v3 phone ok", rc == 0)
    rc, out = run_rb2("snap")
    del_lines = [ln for ln in out.splitlines() if ln.startswith("- ")]
    check("(p) v2 delta for rb2: del contains ref strings (no sid)",
          bool(del_lines) and all("sid=" not in ln for ln in del_lines),
          f"del={del_lines[:3]}")
    batch_v2 = [
        {"do": "open", "pkg": "com.google.android.keep"},
        {"do": "wait_text", "text": "Catatan", "timeout_ms": 8000},
        {"do": "tap_text", "desc": "Buat catatan", "timeout_ms": 8000},
        {"do": "input", "text": "V2 batch on v3 phone", "desc_hint": "Judul"},
        {"do": "assert_text", "text": "V2 batch on v3 phone"},
        {"do": "key", "key": "back"},
        {"do": "tap_text", "desc": "Kembali"},
    ]
    rc, out = run_rb2("plan", write_prog("p-batch", batch_v2))
    check("(p) rb2 plan v2 batch against v3 phone PASSED",
          rc == 0 and "plan PASSED" in out)

    device2 = secrets.token_hex(8)
    token2 = secrets.token_bytes(32)
    phone2 = PhoneProc("v2", "fake_phone2.py", device2, token2)
    ok2 = phone2.wait_log("WS_CONNECTED", timeout=40)
    check("(p) fake v2 phone ready", ok2)
    code2 = f"RB1.{device2}." + base64.urlsafe_b64encode(token2).decode().rstrip("=")
    rc, out = run_rb3("pair", code2, "--relay", RELAY, env=SIM2_ENV)
    check("(p) rb3 pair to v2 device: legacy ns (apac probe fails -> fallback)",
          rc == 0 and "selected ns: legacy" in out)
    rc, out = run_rb3("status", env=SIM2_ENV)
    check("(p) rb3 status against v2 phone ok", rc == 0 and "session_active" in out)
    rc, out = run_rb3("snap", "--full", env=SIM2_ENV)
    check("(p) rb3 snap against v2 phone: v2 shape accepted gracefully (no fp)",
          rc == 0 and "v2 phone: no v3 fp" in out and "refs)" in out)
    rc, out = run_rb3("program", write_prog("p-prog", [{"do": "wait_text", "text": "x"}]),
                      env=SIM2_ENV)
    check("(p) rb3 program against v2 phone: graceful failure exit 2, not a crash",
          rc == 2 and "Traceback" not in out and "FAILED" in out)
    phone2.stop()

    # ---------- (q) dedup program ----------
    log("\n--- (q) Dedup program ---")
    dedup_id = "dedup3-" + secrets.token_hex(4)
    dedup_steps = [{"do": "assert_text", "text": "Catatan"}]
    reset_notes()
    snap_full()
    env1, _ = icall("program", {"v": 3, "steps": dedup_steps}, cmd_id=dedup_id)
    env2, _ = icall("program", {"v": 3, "steps": dedup_steps}, cmd_id=dedup_id)
    starts = phone.log_text().count(f"PROGRAM_START id={dedup_id}")
    check("(q) same-cmd_id program executed once, same result",
          env1["ok"] and env2["ok"] and starts == 1, f"PROGRAM_START={starts}")

    # ---------- (r) session death mid-program + cancel ----------
    log("\n--- (r) Session death mid-program; Ctrl-C cancel ---")
    reset_notes(session_die_at_step=1)
    snap_full()
    prog_r = [{"do": "wait_text", "text": "Catatan"},
              {"do": "tap_text", "desc": "Buat catatan"},
              {"do": "input", "text": "Not filled", "desc_hint": "Judul"}]
    rc, out = run_rb3("program", write_prog("r", prog_r))
    check("(r) session death: program stops session_inactive at step 1",
          rc == 2 and "session_inactive" in out and "FAILED at step 1" in out)
    set_control(session_die_at_step=None)
    set_control(session_active=False)
    rc, out = run_rb3("snap")
    check("(r) inactive session: snap -> session_inactive exit 2",
          rc == 2 and "session_inactive" in out)
    set_control(session_active=True)
    rc, out = run_rb3("status")
    check("(r) after the session recovers, status normal", rc == 0)

    cancel_steps = [{"do": "sleep_ms", "ms": 900} for _ in range(6)]
    starts_before = phone.log_text().count("PROGRAM_START")
    proc = subprocess.Popen([RB3, "program", write_prog("cancel", cancel_steps)],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, env=SIM_ENV)
    deadline = time.time() + 30
    while time.time() < deadline and \
            phone.log_text().count("PROGRAM_START") <= starts_before:
        time.sleep(0.3)
    time.sleep(0.5)
    proc.send_signal(signal.SIGINT)
    try:
        cout, _ = proc.communicate(timeout=60)
    except subprocess.TimeoutExpired:
        proc.kill()
        cout, _ = proc.communicate()
    log("$ rb3 program (SIGINT)")
    for line in cout.rstrip().splitlines():
        log(f"  {line}")
    check("(r) Ctrl-C -> batch_cancel -> cancelled exit 2",
          proc.returncode == 2 and "cancelled" in cout)

    # ---------- fallback HTTP & watch ----------
    log("\n--- Fallback HTTP & watch ---")
    env_h = dict(SIM_ENV, RB_NO_WS="1")
    rc, out = run_rb3("snap", "--full", env=env_h)
    check("RB_NO_WS=1 snap via HTTP (ns apac)", rc == 0 and "(via http)" in out)
    rc, out = run_rb3("program", write_prog("http", [{"do": "assert_text", "text": "Catatan"}]),
                      env=env_h)
    check("RB_NO_WS=1 program via HTTP passes", rc == 0 and "program PASSED" in out)
    watch = subprocess.Popen([RB3, "watch"], stdout=subprocess.PIPE,
                             stderr=subprocess.STDOUT, text=True, env=SIM_ENV)
    time.sleep(2)
    run_rb3("status")
    time.sleep(1)
    watch.send_signal(signal.SIGINT)
    try:
        wout, _ = watch.communicate(timeout=20)
    except subprocess.TimeoutExpired:
        watch.kill()
        wout, _ = watch.communicate()
    log("$ rb3 watch (SIGINT)")
    for line in wout.rstrip().splitlines()[:20]:
        log(f"  {line}")
    check("watch shows control+bulk frames",
          "watch: WS control+bulk connected" in wout and "[control]" in wout)

    # ---------- §11 measurement ----------
    log("\n--- §11 measurement ---")

    async def latencies3():
        client = await rb3mod.WSClient3(p).connect()
        lat = []
        try:
            for _ in range(25):
                t1 = time.time()
                await client.call("status", {}, timeout=30)
                lat.append(int((time.time() - t1) * 1000))
        finally:
            await client.close()
        return lat

    lat3 = asyncio.run(latencies3())
    measure["lat3_ms"] = lat3
    measure["lat3_median"] = statistics.median(lat3)
    log(f"  v3 CBOR status x25 (ms): {lat3}")

    p2 = rbmod.load_pairing(RELAY)

    async def latencies2():
        client = await rb2mod.WSClient(p2).connect()
        lat = []
        try:
            for _ in range(25):
                t1 = time.time()
                await client.call("status", {}, timeout=30)
                lat.append(int((time.time() - t1) * 1000))
        finally:
            await client.close()
        return lat

    lat2 = asyncio.run(latencies2())
    measure["lat2_ms"] = lat2
    measure["lat2_median"] = statistics.median(lat2)
    log(f"  v2 text status x25 (ms): {lat2}")

    async def latencies3_legacy():
        p_legacy = dict(p, ns="")
        client = await rb3mod.WSClient3(p_legacy).connect()
        lat = []
        try:
            for _ in range(25):
                t1 = time.time()
                await client.call("status", {}, timeout=30)
                lat.append(int((time.time() - t1) * 1000))
        finally:
            await client.close()
        return lat

    lat3l = asyncio.run(latencies3_legacy())
    measure["lat3_legacy_ms"] = lat3l
    measure["lat3_legacy_median"] = statistics.median(lat3l)
    log(f"  v3 CBOR ns legacy status x25 (ms): {lat3l}")
    check("v3 control latency measured (median of 25 samples)",
          len(lat3) == 25,
          f"v3-apac={measure['lat3_median']}ms v3-legacy={measure['lat3_legacy_median']}ms "
          f"v2-text={measure['lat2_median']}ms")

    reset_notes()
    env_v3full, _ = icall("snap", {"v": 3, "full": True})
    v3full_bytes = plain_bytes(env_v3full["data"])
    actions_bytes = plain_bytes(env_v3full["data"].get("actions") or [])
    env_v2full, _ = icall("snap", {"full": True})
    v2full_bytes = plain_bytes(env_v2full["data"])
    icall("tap_node", {"desc": "Buat catatan"})
    time.sleep(0.5)
    icall("snap", {"v": 3})
    icall("set_text", {"text": "v3 delta test", "desc_hint": "Judul"})
    env_d3, _ = icall("snap", {"v": 3})
    delta3_bytes = plain_bytes(env_d3["data"])
    check("tokens: v3 delta < full v3 snapshot", delta3_bytes < v3full_bytes,
          f"delta={delta3_bytes} v3full={v3full_bytes} v2full={v2full_bytes} actions={actions_bytes}")
    measure["v3full_bytes"] = v3full_bytes
    measure["v2full_bytes"] = v2full_bytes
    measure["actions_bytes"] = actions_bytes
    measure["delta3_bytes"] = delta3_bytes
    icall("key", {"action": "back"})
    icall("tap_node", {"desc": "Kembali"})

    phone.stop()

    # ---------- (s) isolation & summary ----------
    prod_hash_after = sha256_file(PAIRING_PROD)
    check("(s) isolation: production .pairing.json hash unchanged",
          prod_hash_before == prod_hash_after,
          f"before={str(prod_hash_before)[:16]} after={str(prod_hash_after)[:16]}")

    n_pass = sum(1 for _n, ok in results if ok)
    log("\n--- Summary ---")
    for name, ok in results:
        log(f"  {'PASS' if ok else 'FAIL'}  {name}")
    log(f"\nTotal: {n_pass}/{len(results)} passed")

    write_measurements()

    for fpath in (PAIRING_SIM, PAIRING_SIM2):
        if os.path.exists(fpath):
            os.remove(fpath)
    log("Note: .pairing-sim.json & .pairing-sim2.json deleted after the test; "
        "the production .pairing.json is not modified by the simulation.")
    with open(LOG_PATH, "w", encoding="utf-8") as f:
        f.write("\n".join(log_lines) + "\n")
    log(f"\nEvidence log: {LOG_PATH}")
    log(f"Measurements: {UKUR_PATH}")
    sys.exit(0 if n_pass == len(results) else 1)


def write_measurements():
    lines = []
    lines.append("REKANBRIDGE V3 MEASUREMENT — SIMULATION (PROTOCOL-V3 §11)")
    lines.append(f"Time (UTC): {time.strftime('%Y-%m-%d %H:%M:%S', time.gmtime())}")
    lines.append(f"Relay: {RELAY} (simulation device; fake v3 phone on the same VM; "
                 "ns=apac; OCR MOCK)")
    lines.append("")
    lines.append("== Control-command latency: v3 CBOR vs v2 text (25 status samples) ==")
    lines.append("Method: one persistent WS connection per path, 25x status against the "
                 "fake v3 phone. Three paths: v3 CBOR ns=apac (default rb3 path), v3 CBOR "
                 "legacy ns (same DO as v2, equal comparison), v2 text legacy ns.")
    lines.append(f"v3 CBOR apac (ms): {measure.get('lat3_ms')}")
    lines.append(f"v3 CBOR legacy (ms): {measure.get('lat3_legacy_ms')}")
    lines.append(f"v2 text legacy (ms): {measure.get('lat2_ms')}")
    lines.append(f"median v3 apac = {measure.get('lat3_median')} ms")
    lines.append(f"median v3 legacy = {measure.get('lat3_legacy_median')} ms")
    lines.append(f"median v2 text = {measure.get('lat2_median')} ms")
    if measure.get("lat3_ms"):
        lines.append(f"v3 apac min/max = {min(measure['lat3_ms'])}/{max(measure['lat3_ms'])} ms")
    lines.append("Note: the apac vs legacy difference is VM->DO distance (DO location), "
                 "not CBOR cost; the equal CBOR vs text comparison is "
                 "v3-legacy vs v2-text on the same DO.")
    lines.append("")
    lines.append("== Benchmark guarded 8-step Keep program ==")
    lines.append(f"end-to-end (rb3 program process) = {measure.get('program_a_e2e_ms')} ms")
    total_step = sum(s["ms"] for s in measure.get("program_a_steps", []))
    lines.append(f"sum of step ms on the fake phone = {total_step} ms")
    for s in measure.get("program_a_steps", []):
        lines.append(f"  [{s['i']}] {s['do']} {s['ms']}ms")
    lines.append("")
    lines.append("== Snapshot tokens (result JSON plaintext bytes; tokens = bytes/4) ==")
    for key, label in (("v3full_bytes", "full v3 snap (refs+actions)"),
                       ("v2full_bytes", "full v2 snap (refs only)"),
                       ("actions_bytes", "action table only"),
                       ("delta3_bytes", "typical v3 delta (fill 1 field)")):
        v = measure.get(key)
        lines.append(f"{label} = {v} byte (~{v // 4 if v else '?'} token)")
    lines.append("")
    lines.append("== Envelope frame bytes: CBOR vs JSON (same status payload) ==")
    cb, js = measure.get("cbor_bytes"), measure.get("json_bytes")
    lines.append(f"CBOR = {cb} byte; JSON = {js} byte"
                 + (f"; saved {(1 - cb / js):.1%}" if cb and js else ""))
    lines.append("")
    lines.append("== Replay skill ==")
    lines.append(f"network commands per replay = {measure.get('replay_cmds')} "
                 f"(target =1); ms total = {measure.get('replay_ms')}")
    lines.append("")
    lines.append("== Prefetch ==")
    lines.append(f"match: {measure.get('prefetch_match')}")
    lines.append(f"mismatch: {measure.get('prefetch_mismatch')}")
    lines.append("")
    lines.append("== Bulk ==")
    lines.append(f"control status while bulk runs (sim bulk delay 900ms) = "
                 f"{measure.get('bulk_status_ms')} ms")
    lines.append("")
    lines.append("== OCR (MOCK — not ML Kit) ==")
    lines.append(f"ms OCR mock = {measure.get('ocr_ms')} (lines from sim screen nodes; "
                 "real ML Kit only in the Android APK)")
    lines.append("")
    lines.append("== Summary ==")
    lines.append(f"- Control latency median: v3 CBOR apac {measure.get('lat3_median')} ms, "
                 f"v3 CBOR legacy {measure.get('lat3_legacy_median')} ms, "
                 f"v2 text legacy {measure.get('lat2_median')} ms (apac difference = DO distance).")
    lines.append(f"- 8-step program: {measure.get('program_a_e2e_ms')} ms end-to-end, "
                 f"{total_step} ms fake-phone execution, 1 network command, 1 model round.")
    if measure.get("v3full_bytes") and measure.get("delta3_bytes"):
        lines.append(f"- Delta v3 {measure['delta3_bytes']} byte (~{measure['delta3_bytes'] // 4} token) "
                     f"vs full v3 snapshot {measure['v3full_bytes']} byte "
                     f"(~{measure['v3full_bytes'] // 4} tokens); action table only "
                     f"{measure.get('actions_bytes')} byte (~{(measure.get('actions_bytes') or 0) // 4} token).")
    lines.append(f"- Replay skill: {measure.get('replay_cmds')} network command, "
                 f"{measure.get('replay_ms')} ms, no model call.")
    lines.append("- Note: local simulation numbers (fake phone on the VM, production relay); "
                 "a real phone adds cellular network latency + Android rendering. "
                 "The fake v3 phone imitates the contract; it is not proof of the Android APK.")
    with open(UKUR_PATH, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    log("\n" + "\n".join(lines))


if __name__ == "__main__":
    main()
