#!/usr/bin/env python3
"""RekanBridge v2 end-to-end simulation test: fake v2 phone <-> relay <-> rb2 CLI.

Required scenarios (PROTOCOL-V2 §1–§7): WS connect/hello/resume, reconnect +
replaced, snap full/delta, 8-step Keep batch, mid-batch failure,
sensitive confirmation allow/deny, popup reflex, scroll_until, session
death mid-batch, batch_cancel, HTTP fallback, batch dedup, bad WS auth.
§7 measurements go to ../docs/MEASURE-V2-SIMULATION.txt; evidence log to
../docs/SIMULATION-EVIDENCE-V2.txt.

Binding isolation: simulation pairing .pairing-sim.json + its own simulation
device_id; the production .pairing.json is never read/written (stat-checked
before/after). Relay: RB_RELAY env var (required, no default).
Exit: 0 all passed; 1 some FAIL; 3 relay WS not ready (blocker).
"""

import asyncio
import base64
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
RB2 = os.path.join(BASE, "rb2")
LOG_PATH = os.path.join(BASE, "docs", "SIMULATION-EVIDENCE-V2.txt")
UKUR_PATH = os.path.join(BASE, "docs", "MEASURE-V2-SIMULATION.txt")
RELAY = os.environ.get("RB_RELAY", "").rstrip("/")
if not RELAY:
    sys.exit("error: set RB_RELAY to your relay URL (e.g. RB_RELAY=https://rekanbridge-relay.<your-subdomain>.workers.dev)")
CONTROL = "/tmp/rekanbridge-sim-control.json"

sys.path.insert(0, HERE)
import rb as rbmod  # noqa: E402
import rb2 as rb2mod  # noqa: E402

PAIRING_PROD = os.path.join(BASE, ".pairing.json")
PAIRING_SIM = os.path.join(BASE, ".pairing-sim.json")
rbmod.PAIRING_PATH = PAIRING_SIM
SIM_ENV = dict(os.environ, RB_PAIRING_FILE=PAIRING_SIM)

log_lines, results = [], []
measure = {}


def log(s=""):
    print(s, flush=True)
    log_lines.append(str(s))


def check(name, cond, detail=""):
    results.append((name, bool(cond)))
    log(f"[{'PASS' if cond else 'FAIL'}] {name}" + (f" — {detail}" if detail else ""))
    return cond


def set_control(**kw):
    cur = {"confirm": "allow", "session_active": True, "screen_on": True,
           "session_die_at_step": None, "popup": False}
    if os.path.exists(CONTROL):
        try:
            cur.update(json.load(open(CONTROL)))
        except Exception:
            pass
    cur.update(kw)
    with open(CONTROL, "w") as f:
        json.dump(cur, f)


def run_rb2(*args, env_extra=None, timeout=240, stdin=None):
    env = dict(SIM_ENV)
    if env_extra:
        env.update(env_extra)
    proc = subprocess.run([RB2, *args], capture_output=True, text=True,
                          timeout=timeout, env=env, input=stdin)
    out = (proc.stdout or "") + (proc.stderr or "")
    log(f"$ rb2 {' '.join(args)}")
    for line in out.rstrip().splitlines():
        log(f"  {line}")
    log(f"  (exit {proc.returncode})")
    return proc.returncode, out


def write_plan(name, steps, **kw):
    path = f"/tmp/rekanbridge-plan-{name}.json"
    spec = {"steps": steps}
    spec.update(kw)
    with open(path, "w") as f:
        json.dump(spec, f)
    return path


class PhoneProc:
    def __init__(self, tag, device_id, token, http=False):
        self.tag = tag
        self.logfile = f"/tmp/rekanbridge-fake2-{tag}.log"
        self.f = open(self.logfile, "w")
        args = [PY, os.path.join(HERE, "fake_phone2.py"), "--relay", RELAY,
                "--device-id", device_id,
                "--token-b64", base64.urlsafe_b64encode(token).decode().rstrip("="),
                "--control-file", CONTROL]
        if http:
            args.append("--http")
        self.proc = subprocess.Popen(args, stdout=self.f, stderr=subprocess.STDOUT,
                                     text=True)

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


def internal_call(p, ctype, args, cmd_id=None, on_event=None, use_ws=True,
                  timeout=120):
    env, via = rb2mod.send2(p, ctype, args, cmd_id=cmd_id, on_event=on_event,
                            use_ws=use_ws, timeout=timeout)
    return env, via


def main():
    log("=" * 72)
    log("REKANBRIDGE V2 SIMULATION TEST EVIDENCE — relay + rb2 + fake v2 phone")
    log(f"Time (UTC): {time.strftime('%Y-%m-%d %H:%M:%S', time.gmtime())}")
    log(f"Relay: {RELAY}")
    log("=" * 72)

    prod_before = None
    if os.path.exists(PAIRING_PROD):
        st = os.stat(PAIRING_PROD)
        prod_before = (st.st_mtime_ns, st.st_size)
    log(f"Simulation pairing: {PAIRING_SIM} (production untouched)")
    set_control(confirm="allow", session_active=True, screen_on=True,
                session_die_at_step=None, popup=False)

    # ---------- relay WS readiness ----------
    log("\n--- Relay readiness ---")
    import urllib.request
    req = urllib.request.Request(RELAY + "/", headers={"User-Agent": "RekanBridge/1.0"})
    with urllib.request.urlopen(req, timeout=20) as r:
        body = r.read().decode()
    log(f"  GET / -> {body}")
    check("relay health ok", '"rekanbridge-relay"' in body)

    device_id = secrets.token_hex(8)
    token = secrets.token_bytes(32)
    enc_key, verifier = rbmod.derive_keys(device_id, token)
    log(f"  simulation device: {device_id}")

    async def ws_probe():
        import websockets
        base = RELAY.replace("https://", "wss://").replace("http://", "ws://")
        url = f"{base}/v1/ws?device_id={device_id}&role=cli"
        headers = {"User-Agent": "RekanBridge/1.0"}
        headers.update(rbmod.auth_headers(verifier, device_id))
        try:
            async with websockets.connect(url, additional_headers=headers,
                                          open_timeout=10) as ws:
                frame = await asyncio.wait_for(ws.recv(), timeout=10)
                return ("connected", frame)
        except Exception as e:
            status = getattr(getattr(e, "response", None), "status_code", None)
            return ("rejected", f"{type(e).__name__} status={status} {e}")

    # Pair first so the WS probe is not rejected as not_paired.
    st, b = rbmod.http_json("POST", f"{RELAY}/v1/pair",
                            body={"device_id": device_id,
                                  "verifier_b64": rbmod.b64e(verifier)})
    check("pair the simulation device to the relay", st == 200 and b.get("ok"), f"HTTP {st} {b}")

    probe_kind, probe_detail = asyncio.run(ws_probe())
    log(f"  probe WS: {probe_kind} {probe_detail}")
    if probe_kind != "connected":
        log("BLOCKER: relay WS not ready (upgrade rejected). "
            "V2 simulation not run; no results fabricated.")
        with open(LOG_PATH, "w", encoding="utf-8") as f:
            f.write("\n".join(log_lines) + "\n")
        sys.exit(3)
    check("relay WS accepts upgrade + hello", '"hello"' in str(probe_detail),
          str(probe_detail)[:120])

    # ---------- Brain unit: fingerprint & delta ----------
    log("\n--- Brain unit (fingerprint/delta §2, no relay) ---")
    import fake_phone2
    brain = fake_phone2.Brain(CONTROL)
    brain.open_app("com.google.android.keep")
    brain.ready_at = 0
    brain.popup = None
    s1 = brain.snap_data(full=True)
    refs1 = {r["r"]: r for r in s1["refs"]}
    fab = next((r for r in s1["refs"] if r["d"] == "Buat catatan"), None)
    check("unit: full snap contains the 'Buat catatan' FAB as btn",
          fab is not None and fab["k"] == "btn", f"refs={len(refs1)}")
    s2 = brain.snap_data(full=False)
    check("unit: second snap without changes -> empty delta",
          s2["refs"] == [] and s2["delta"] == {"add": [], "del": [], "mod": []})
    fab_node = brain.find_node(desc="Buat catatan")
    brain.tap_node(fab_node)
    brain.ready_at = 0
    s3 = brain.snap_data(full=False)
    d3 = s3["delta"]
    check("unit: delta after screen change (add Judul, del FAB)",
          any(r["d"] == "Judul" for r in d3["add"]) and fab["r"] in d3["del"],
          f"add={len(d3['add'])} del={len(d3['del'])} mod={len(d3['mod'])}")
    s4 = brain.snap_data(full=True)
    check("unit: ref stable for the same fingerprint across snaps",
          any(r["r"] == fab["r"] for r in s4["refs"]) is False
          and brain.node_for_ref(fab["r"]) is None
          and brain.node_for_ref(next(r["r"] for r in s4["refs"] if r["d"] == "Judul")) is not None)
    brain.do_input("Hello", desc_hint="Judul")
    s5 = brain.snap_data(full=False)
    check("unit: small-change delta bytes < full bytes",
          plain_bytes(s5) < plain_bytes(s4),
          f"delta={plain_bytes(s5)} full={plain_bytes(s4)}")

    # ---------- queue resume ----------
    log("\n--- WS connect/hello/queue resume ---")
    resume_id = "resume-" + secrets.token_hex(4)
    wire = rbmod.encrypt_payload(enc_key, {"id": resume_id, "ts": int(time.time()),
                                           "type": "status", "args": {}})
    st, b = rbmod.http_json("POST", f"{RELAY}/v1/cmd", verifier, device_id,
                            {"device_id": device_id, "cmd_id": resume_id,
                             "iv": wire["iv"], "ct": wire["ct"]})
    check("queue a command before the phone connects", st == 200, f"HTTP {st}")
    phone = PhoneProc("main", device_id, token)
    ok_hello = phone.wait_log("HELLO pending=1", timeout=30)
    check("phone WS connect -> hello pending=1 (resume)", ok_hello)
    q = f"device_id={device_id}&cmd_id={resume_id}"
    got = None
    deadline = time.time() + 30
    while time.time() < deadline and got is None:
        st, b = rbmod.http_json("GET", f"{RELAY}/v1/result?{q}", verifier, device_id)
        if b.get("result"):
            got = rbmod.decrypt_payload(enc_key, b["result"])
        else:
            time.sleep(1)
    check("queued command executed after phone connect (resume)",
          got is not None and got.get("ok") is True,
          f"result={str(got)[:120]}")

    code = f"RB1.{device_id}." + base64.urlsafe_b64encode(token).decode().rstrip("=")
    rc, out = run_rb2("pair", code, "--relay", RELAY)
    check("rb2 pair saved (sim)", rc == 0 and "pairing saved" in out)
    mode = oct(os.stat(PAIRING_SIM).st_mode & 0o777)
    check(".pairing-sim.json chmod 600", mode == "0o600", mode)
    p = rbmod.load_pairing(RELAY)

    # ---------- status/snap/tap-ref ----------
    log("\n--- status, snap full/delta, tap-ref ---")
    rc, out = run_rb2("status")
    check("rb2 status via WS", rc == 0 and "(via ws)" in out
          and '"session_active": true' in out)
    rc, out = run_rb2("open", "com.google.android.keep")
    check("rb2 open Keep", rc == 0)
    time.sleep(1)
    rc, out_full = run_rb2("snap", "--full")
    check("rb2 snap --full: Keep refs readable",
          rc == 0 and "Buat catatan" in out_full and "Catatan" in out_full)
    fab_ref = None
    for line in out_full.splitlines():
        if "'Buat catatan'" in line:
            fab_ref = line.split()[0]
    check("FAB ref found from snap output", fab_ref is not None, str(fab_ref))
    rc, out = run_rb2("snap")
    check("rb2 snap empty delta when the screen is unchanged",
          rc == 0 and "empty delta" in out)
    rc, out = run_rb2("tap-ref", fab_ref)
    check("rb2 tap-ref FAB -> editor", rc == 0 and "ok" in out)
    rc, out = run_rb2("snap")
    check("delta after tap-ref contains the Judul field",
          rc == 0 and "Judul" in out and "delta:" in out)
    rc, out = run_rb2("tap-ref", "e9999")
    check("unknown tap-ref -> node_not_found exit 2 + fresh delta",
          rc == 2 and "node_not_found" in out)
    rc, out = run_rb2("key", "back")
    check("rb2 key back to the list", rc == 0)

    # Full vs delta bytes (measurement, internal path). A typical delta =
    # a small change (filling one field), not a total screen change.
    env_full, _ = internal_call(p, "snap", {"full": True})
    full_bytes = plain_bytes(env_full["data"])
    env_tap, _ = internal_call(p, "tap_ref", {"ref": fab_ref})
    time.sleep(0.5)  # editor finished "loading"
    env_dmove, _ = internal_call(p, "snap", {})
    move_delta_bytes = plain_bytes(env_dmove["data"])
    internal_call(p, "set_text", {"text": "Delta test", "desc_hint": "Judul"})
    env_delta, _ = internal_call(p, "snap", {})
    delta_bytes = plain_bytes(env_delta["data"])
    env_tree, _ = internal_call(p, "screen_tree", {})
    tree_bytes = plain_bytes(env_tree["data"])
    check("byte delta < byte full (relay live)", delta_bytes < full_bytes,
          f"delta={delta_bytes} full={full_bytes}")
    measure["snap_full_bytes"] = full_bytes
    measure["snap_delta_bytes"] = delta_bytes
    measure["snap_move_delta_bytes"] = move_delta_bytes
    measure["screen_tree_bytes"] = tree_bytes
    run_rb2("key", "back")

    # ---------- 8-step Keep batch + popup reflex ----------
    log("\n--- Benchmark 8-step Keep batch (popup reflex active) ---")
    set_control(popup=True)
    keep_steps = [
        {"do": "open", "pkg": "com.google.android.keep"},
        {"do": "wait_text", "text": "Catatan", "timeout_ms": 8000},
        {"do": "tap_text", "desc": "Buat catatan", "timeout_ms": 8000},
        {"do": "input", "text": "Introduction from Muse", "desc_hint": "Judul"},
        {"do": "input", "text": "Hello, this is a RekanBridge v2 test note.",
         "desc_hint": "Catatan"},
        {"do": "assert_text", "text": "Introduction from Muse"},
        {"do": "key", "key": "back"},
        {"do": "key", "key": "back"},
    ]
    events = []
    t0 = time.time()
    env, via = internal_call(p, "batch",
                             {"steps": keep_steps, "shot_on_fail": "crop",
                              "max_ms": 60000},
                             on_event=events.append, timeout=120)
    batch_e2e_ms = int((time.time() - t0) * 1000)
    steps_done = env["data"].get("steps") or []
    phone_exec_ms = sum(s.get("ms", 0) for s in steps_done)
    check("8-step Keep batch fully succeeds",
          env["ok"] and env["data"].get("failed_at") is None
          and len(steps_done) == 8 and all(s["ok"] for s in steps_done),
          f"via={via} e2e={batch_e2e_ms}ms exec={phone_exec_ms}ms")
    step_events = [e for e in events if e.get("event") == "step"]
    check("batch step events received live (8 events)",
          len(step_events) == 8, f"events={len(step_events)}")
    check("'Lewati' popup closed by reflex mid-batch",
          any("reflex_popup" in str(e.get("note", "")) or e.get("event") == "reflex_popup"
              for e in events)
          and "reflex_popup" in phone.log_text())
    check("first back closes the keyboard, second back saves",
          "keyboard closed" in str(steps_done[6].get("note", ""))
          and "saved" in str(steps_done[7].get("note", "")),
          f"step6={steps_done[6].get('note')} step7={steps_done[7].get('note')}")
    measure["batch_e2e_ms"] = batch_e2e_ms
    measure["batch_phone_exec_ms"] = phone_exec_ms
    measure["batch_steps"] = steps_done
    rc, out = run_rb2("snap", "--full")
    check("saved note visible in the Keep list",
          rc == 0 and "Introduction from Muse" in out)

    # CLI plan (subprocess) — the path Muse uses day to day
    cli_steps = [
        {"do": "open", "pkg": "com.google.android.keep"},
        {"do": "tap_text", "desc": "Buat catatan", "timeout_ms": 8000},
        {"do": "input", "text": "rb2 CLI note", "desc_hint": "Judul"},
        {"do": "assert_text", "text": "rb2 CLI note"},
        {"do": "key", "key": "back"},
        {"do": "key", "key": "back"},
    ]
    plan_path = write_plan("cli", cli_steps)
    rc, out = run_rb2("plan", plan_path)
    check("rb2 plan CLI: exit 0, live events printed, PASSED",
          rc == 0 and "[0] open ok" in out and "plan PASSED" in out)
    set_control(popup=False)

    # ---------- mid-batch failure ----------
    log("\n--- Mid-batch failure (delta+crop) ---")
    fail_steps = [
        {"do": "open", "pkg": "com.google.android.keep"},
        {"do": "tap_text", "text": "TombolTidakAda", "timeout_ms": 900},
        {"do": "assert_text", "text": "will not be reached"},
    ]
    plan_path = write_plan("fail", fail_steps)
    rc, out = run_rb2("plan", plan_path)
    m = re.search(r"failure crop: (\S+)", out)
    crop_ok = False
    crop_bytes = None
    if m and os.path.exists(m.group(1)):
        with open(m.group(1), "rb") as fh:
            crop_ok = fh.read(2) == b"\xff\xd8"
        crop_bytes = os.path.getsize(m.group(1))
    check("failed batch: exit 2 + failed step + failure crop JPEG saved",
          rc == 2 and "plan FAILED at step 1" in out and crop_ok,
          f"crop={m.group(1) if m else '-'} bytes={crop_bytes}")
    check("failed batch includes the final delta", "final delta:" in out)
    env_shot, _ = internal_call(p, "screenshot", {"mode": "full"})
    full_shot_bytes = len(rbmod.b64d(env_shot["data"]["b64"]))
    env_crop, _ = internal_call(p, "screenshot", {"mode": "crop", "x": 180, "y": 620, "w": 360, "h": 360})
    crop_shot_bytes = len(rbmod.b64d(env_crop["data"]["b64"]))
    check("crop smaller than full", crop_shot_bytes < full_shot_bytes,
          f"crop={crop_shot_bytes} full={full_shot_bytes}")
    measure["shot_full_bytes"] = full_shot_bytes
    measure["shot_crop_bytes"] = crop_shot_bytes
    measure["batch_fail_crop_bytes"] = crop_bytes

    # ---------- shot small / crop-ref ----------
    log("\n--- shot small & crop-ref ---")
    rc, out = run_rb2("shot", "--small")
    small_path = out.strip().splitlines()[0].strip() if out.strip() else ""
    small_ok = False
    if rc == 0 and os.path.exists(small_path):
        from PIL import Image
        with Image.open(small_path) as im:
            small_ok = im.width <= 480
    check("rb2 shot --small: width ≤480", small_ok, small_path)
    env_snap, _ = internal_call(p, "snap", {"full": True})
    title_ref = next((r["r"] for r in env_snap["data"]["refs"] if r["t"] == "Catatan"), None)
    rc, out = run_rb2("shot", "--crop-ref", title_ref)
    crop_path = out.strip().splitlines()[0].strip() if out.strip() else ""
    crop_dim_ok = False
    if rc == 0 and os.path.exists(crop_path):
        from PIL import Image
        with Image.open(crop_path) as im:
            crop_dim_ok = (im.width, im.height) == (360, 360)
    check("rb2 shot --crop-ref: 360x360", crop_dim_ok, f"ref={title_ref} {crop_path}")

    # ---------- sensitive confirmation ----------
    log("\n--- Sensitive confirmation allow & deny ---")
    confirm_steps = [
        {"do": "open", "pkg": "com.example.fakeapp"},
        {"do": "tap_text", "text": "Kirim", "timeout_ms": 8000},
        {"do": "assert_text", "text": "Terkirim"},
    ]
    set_control(confirm="allow")
    plan_path = write_plan("confirm-allow", confirm_steps)
    rc, out = run_rb2("plan", plan_path)
    check("confirmation allow: batch continues & passes",
          rc == 0 and "plan PASSED" in out and "user confirmation: allow" in out)
    set_control(confirm="deny")
    plan_path = write_plan("confirm-deny", confirm_steps)
    rc, out = run_rb2("plan", plan_path)
    check("confirmation deny: batch stops denied_by_user at step 1",
          rc == 2 and "denied_by_user" in out and "plan FAILED at step 1" in out)
    set_control(confirm="allow")

    # ---------- scroll_until ----------
    log("\n--- scroll_until found & not found ---")
    scroll_ok_steps = [
        {"do": "open", "pkg": "com.example.longlist"},
        {"do": "scroll_until", "text": "Item 25", "max_swipes": 6},
        {"do": "assert_text", "text": "Item 25"},
    ]
    plan_path = write_plan("scroll-ok", scroll_ok_steps)
    rc, out = run_rb2("plan", plan_path)
    check("scroll_until finds Item 25", rc == 0 and "plan PASSED" in out
          and "target found" in out)
    scroll_fail_steps = [
        {"do": "open", "pkg": "com.example.longlist"},
        {"do": "scroll_until", "text": "Item 99", "max_swipes": 3},
    ]
    plan_path = write_plan("scroll-fail", scroll_fail_steps)
    rc, out = run_rb2("plan", plan_path)
    check("scroll_until not found -> fails node_not_found",
          rc == 2 and "node_not_found" in out and "plan FAILED at step 1" in out)

    # ---------- session death mid-batch ----------
    log("\n--- Session death mid-batch ---")
    set_control(session_die_at_step=2)
    die_steps = [
        {"do": "open", "pkg": "com.google.android.keep"},
        {"do": "wait_text", "text": "Catatan", "timeout_ms": 8000},
        {"do": "tap_text", "desc": "Buat catatan", "timeout_ms": 8000},
        {"do": "input", "text": "Will not be filled", "desc_hint": "Judul"},
    ]
    plan_path = write_plan("session-death", die_steps)
    rc, out = run_rb2("plan", plan_path)
    check("session death: batch stops session_inactive, 2 finished steps recorded",
          rc == 2 and "session_inactive" in out
          and "[0] open ok" in out and "[1] wait_text ok" in out
          and "plan FAILED at step 2" in out)
    set_control(session_die_at_step=None)
    rc, out = run_rb2("status")
    check("after the session recovers, status is normal again", rc == 0)

    # ---------- batch_cancel via Ctrl-C ----------
    log("\n--- batch_cancel (Ctrl-C on rb2 plan) ---")
    cancel_steps = [{"do": "open", "pkg": "com.google.android.keep"}] + \
        [{"do": "sleep_ms", "ms": 900} for _ in range(6)]
    plan_path = write_plan("cancel", cancel_steps)
    proc = subprocess.Popen([RB2, "plan", plan_path], stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True, env=SIM_ENV)
    time.sleep(1.5)
    proc.send_signal(signal.SIGINT)
    try:
        out, _ = proc.communicate(timeout=60)
    except subprocess.TimeoutExpired:
        proc.kill()
        out, _ = proc.communicate()
    log(f"$ rb2 plan {plan_path} (SIGINT)")
    for line in out.rstrip().splitlines():
        log(f"  {line}")
    log(f"  (exit {proc.returncode})")
    check("Ctrl-C -> batch_cancel -> exit 2 cancelled",
          proc.returncode == 2 and "cancelled" in out
          and "BATCH_CANCEL" in phone.log_text() and "found=True" in phone.log_text())

    # ---------- resent-batch dedup ----------
    log("\n--- Batch dedup (same cmd_id resent) ---")
    dedup_id = "dedup-" + secrets.token_hex(4)
    dedup_steps = [
        {"do": "open", "pkg": "com.google.android.keep"},
        {"do": "wait_text", "text": "Catatan", "timeout_ms": 8000},
    ]
    env1, _ = internal_call(p, "batch", {"steps": dedup_steps}, cmd_id=dedup_id)
    env2, _ = internal_call(p, "batch", {"steps": dedup_steps}, cmd_id=dedup_id)
    starts = phone.log_text().count(f"BATCH_START id={dedup_id}")
    check("same-cmd_id batch executed once, same result returned",
          env1["ok"] and env2["ok"] and starts == 1
          and env1["data"]["steps"] == env2["data"]["steps"],
          f"BATCH_START count={starts}")

    # ---------- fallback HTTP ----------
    log("\n--- HTTP fallback (WS disabled on the client) ---")
    rc, out = run_rb2("snap", "--full", env_extra={"RB_NO_WS": "1"})
    check("RB_NO_WS=1 snap via HTTP", rc == 0 and "(via http)" in out
          and "Catatan" in out)
    fb_steps = [
        {"do": "open", "pkg": "com.google.android.keep"},
        {"do": "wait_text", "text": "Catatan", "timeout_ms": 8000},
        {"do": "assert_text", "text": "Catatan"},
    ]
    plan_path = write_plan("fallback", fb_steps)
    rc, out = run_rb2("plan", plan_path, env_extra={"RB_NO_WS": "1"})
    check("RB_NO_WS=1 plan via HTTP passes (no live events)",
          rc == 0 and "plan PASSED" in out and "(via http" in out)

    # ---------- watch ----------
    log("\n--- watch ---")
    watch = subprocess.Popen([RB2, "watch"], stdout=subprocess.PIPE,
                             stderr=subprocess.STDOUT, text=True, env=SIM_ENV)
    time.sleep(2)
    run_rb2("status")
    time.sleep(1)
    watch.send_signal(signal.SIGINT)
    try:
        wout, _ = watch.communicate(timeout=20)
    except subprocess.TimeoutExpired:
        watch.kill()
        wout, _ = watch.communicate()
    log("$ rb2 watch (SIGINT)")
    for line in wout.rstrip().splitlines()[:10]:
        log(f"  {line}")
    check("watch shows the incoming result",
          "watch: WS connected" in wout and "result cmd_id=" in wout)

    # ---------- bad WS auth ----------
    log("\n--- Bad WS auth rejected ---")

    async def bad_auth_probe():
        import websockets
        base = RELAY.replace("https://", "wss://").replace("http://", "ws://")
        url = f"{base}/v1/ws?device_id={device_id}&role=cli"
        headers = {"User-Agent": "RekanBridge/1.0"}
        headers.update(rbmod.auth_headers(b"\x00" * 32, device_id))
        try:
            async with websockets.connect(url, additional_headers=headers,
                                          open_timeout=10) as ws:
                frame = await asyncio.wait_for(ws.recv(), timeout=5)
                return ("accepted", frame)
        except Exception as e:
            status = getattr(getattr(e, "response", None), "status_code", None)
            code = getattr(e, "code", None)
            return ("rejected", f"{type(e).__name__} status={status} code={code} {e}")

    kind, detail = asyncio.run(bad_auth_probe())
    log(f"  bad auth probe: {kind} {detail}")
    check("bad-HMAC WS auth rejected by the relay", kind == "rejected", detail[:160])

    # ---------- reconnect + replaced ----------
    log("\n--- Reconnect phone & replaced (4000) ---")
    phone2 = PhoneProc("replacement", device_id, token)
    replaced = phone.wait_log("WS_REPLACED", timeout=20) or \
        "code=4000" in phone.log_text()
    check("new phone connection closes the old one (4000 replaced)", replaced)
    phone.stop()
    ok_hello2 = phone2.wait_log("HELLO", timeout=20)
    rc, out = run_rb2("status")
    check("replacement phone serves commands after reconnect",
          ok_hello2 and rc == 0 and '"session_active": true' in out)
    env_snap, _ = internal_call(p, "snap", {})
    check("first snap after reconnect = full refs",
          len(env_snap["data"].get("refs") or []) > 0)
    phone = phone2

    # ---------- latency measurement ----------
    log("\n--- WS vs long-poll latency measurement (§7) ---")

    async def ws_latencies():
        client = await rb2mod.WSClient(p).connect()
        lat = []
        try:
            for _ in range(25):
                t0 = time.time()
                await client.call("status", {}, timeout=30)
                lat.append(int((time.time() - t0) * 1000))
        finally:
            await client.close()
        return lat

    ws_lat = asyncio.run(ws_latencies())
    log(f"  WS status x25 (ms): {ws_lat}")
    phone.stop()
    phone_http = PhoneProc("http", device_id, token, http=True)
    ok_http = phone_http.wait_log("HTTP_MODE", timeout=20)
    check("HTTP long-poll mode phone ready", ok_http)
    http_lat = []
    for _ in range(25):
        t0 = time.time()
        rbmod.send_command(p, "status", {})
        http_lat.append(int((time.time() - t0) * 1000))
    log(f"  long-poll status x25 (ms): {http_lat}")
    rc, out = run_rb2("status", env_extra={"RB_NO_WS": "1"})
    check("rb2 HTTP fallback serves the long-poll phone", rc == 0)
    phone_http.stop()
    measure["ws_lat_ms"] = ws_lat
    measure["http_lat_ms"] = http_lat
    measure["ws_lat_median"] = statistics.median(ws_lat)
    measure["http_lat_median"] = statistics.median(http_lat)
    check("WS latency measured (median of 25)", len(ws_lat) == 25,
          f"median WS={measure['ws_lat_median']}ms long-poll={measure['http_lat_median']}ms")

    # ---------- isolation & summary ----------
    prod_after = None
    if os.path.exists(PAIRING_PROD):
        st = os.stat(PAIRING_PROD)
        prod_after = (st.st_mtime_ns, st.st_size)
    check("isolation: production .pairing.json unchanged during simulation",
          prod_before == prod_after, f"before={prod_before} after={prod_after}")

    n_pass = sum(1 for _n, ok in results if ok)
    log("\n--- Summary ---")
    for name, ok in results:
        log(f"  {'PASS' if ok else 'FAIL'}  {name}")
    log(f"\nTotal: {n_pass}/{len(results)} passed")

    write_measurements()

    if os.path.exists(PAIRING_SIM):
        os.remove(PAIRING_SIM)
        log("Note: .pairing-sim.json is deleted after the test; "
            "the production .pairing.json is not modified by the simulation.")
    with open(LOG_PATH, "w", encoding="utf-8") as f:
        f.write("\n".join(log_lines) + "\n")
    log(f"\nEvidence log: {LOG_PATH}")
    log(f"Measurements: {UKUR_PATH}")
    sys.exit(0 if n_pass == len(results) else 1)


def write_measurements():
    lines = []
    lines.append("REKANBRIDGE V2 MEASUREMENT — SIMULATION (PROTOCOL-V2 §7)")
    lines.append(f"Time (UTC): {time.strftime('%Y-%m-%d %H:%M:%S', time.gmtime())}")
    lines.append(f"Relay: {RELAY} (simulation device; fake v2 phone on the same VM)")
    lines.append("")
    lines.append("== Status-command latency: WS vs long-poll (25 samples) ==")
    lines.append("Method: WS = one persistent WS connection (rb2 WSClient), 25x status.")
    lines.append("long-poll = the original v1 CLI path (rb.send_command: POST /v1/cmd +")
    lines.append("long-poll GET /v1/result, a new HTTP connection per request, fake phone")
    lines.append("in long-poll mode) — exactly what every rb v1 call experiences.")
    lines.append(f"WS (ms):        {measure.get('ws_lat_ms')}")
    lines.append(f"long-poll (ms): {measure.get('http_lat_ms')}")
    lines.append(f"median WS        = {measure.get('ws_lat_median')} ms")
    lines.append(f"median long-poll = {measure.get('http_lat_median')} ms")
    if measure.get("ws_lat_ms"):
        lines.append(f"WS min/max       = {min(measure['ws_lat_ms'])}/{max(measure['ws_lat_ms'])} ms")
    if measure.get("http_lat_ms"):
        lines.append(f"long-poll min/max = {min(measure['http_lat_ms'])}/{max(measure['http_lat_ms'])} ms")
    lines.append("")
    lines.append("== Snapshot sizes (result JSON plaintext bytes) ==")
    fb, db = measure.get("snap_full_bytes"), measure.get("snap_delta_bytes")
    lines.append(f"full snap (Keep list)    = {fb} byte  (~{fb // 4 if fb else '?'} token)")
    lines.append(f"typical delta snap (fill 1 field) = {db} byte  (~{db // 4 if db else '?'} token)")
    lines.append(f"total-screen-change delta snap = {measure.get('snap_move_delta_bytes')} byte")
    if fb and db:
        lines.append(f"delta/full = {db / fb:.1%}")
    lines.append(f"screen_tree v1 (comparison) = {measure.get('screen_tree_bytes')} byte")
    lines.append("")
    lines.append("== Benchmark 8-step Keep batch ==")
    lines.append(f"end-to-end (send -> final result) = {measure.get('batch_e2e_ms')} ms")
    lines.append(f"fake-phone execution (sum of step ms) = {measure.get('batch_phone_exec_ms')} ms")
    for s in measure.get("batch_steps", []):
        lines.append(f"  [{s.get('i')}] {s.get('do')} ok={s.get('ok')} {s.get('ms')}ms"
                     + (f" — {s['note']}" if s.get("note") else ""))
    lines.append("")
    lines.append("== Screenshot crop vs full (byte JPEG) ==")
    lines.append(f"full = {measure.get('shot_full_bytes')} byte")
    lines.append(f"crop 360x360 = {measure.get('shot_crop_bytes')} byte")
    lines.append(f"batch failure crop (saved by rb2) = {measure.get('batch_fail_crop_bytes')} byte")
    lines.append("")
    lines.append("== Summary ==")
    if measure.get("ws_lat_median") is not None and measure.get("http_lat_median"):
        lines.append(f"- WS median {measure['ws_lat_median']} ms vs long-poll "
                     f"{measure['http_lat_median']} ms per status command.")
    if fb and db:
        lines.append(f"- Typical delta {db} byte vs full {fb} byte "
                     f"({db / fb:.0%} of the size; tokens ~{db // 4} vs ~{fb // 4}).")
    lines.append(f"- 8-step Keep batch: {measure.get('batch_e2e_ms')} ms end-to-end, "
                 f"{measure.get('batch_phone_exec_ms')} ms fake-phone execution, 1 model round.")
    if measure.get("shot_full_bytes") and measure.get("shot_crop_bytes"):
        lines.append(f"- Crop {measure['shot_crop_bytes']} byte vs full "
                     f"{measure['shot_full_bytes']} byte "
                     f"({measure['shot_crop_bytes'] / measure['shot_full_bytes']:.0%}).")
    lines.append("- Note: local simulation numbers (fake phone on the VM, relay "
                 + ("production" if "workers.dev" in RELAY else "local double")
                 + "); a real phone adds cellular network latency + Android rendering.")
    with open(UKUR_PATH, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    log("\n" + "\n".join(lines))


if __name__ == "__main__":
    main()
