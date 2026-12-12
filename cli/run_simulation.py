#!/usr/bin/env python3
"""RekanBridge end-to-end simulation test: fake phone <-> live relay <-> rb CLI.

Writes evidence to ../docs/SIMULATION-EVIDENCE.txt. Non-zero exit on any FAIL.

Requires RB_RELAY to be set to your relay URL (no default relay).
"""

import os
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
BASE = os.path.dirname(HERE)
PY = os.path.join(HERE, ".venv", "bin", "python")
RB = os.path.join(BASE, "rb")
LOG_PATH = os.path.join(BASE, "docs", "SIMULATION-EVIDENCE.txt")
RELAY = os.environ.get("RB_RELAY", "").rstrip("/")
if not RELAY:
    sys.exit("error: set RB_RELAY to your relay URL (e.g. RB_RELAY=https://rekanbridge-relay.<your-subdomain>.workers.dev)")

sys.path.insert(0, HERE)
import rb as rbmod  # noqa: E402

# Simulation pairing isolation: NEVER touch the production .pairing.json
# (the real phone pairing). All run_rb calls use a separate sim file.
PAIRING_PROD = os.path.join(BASE, ".pairing.json")
PAIRING_SIM = os.path.join(BASE, ".pairing-sim.json")
rbmod.PAIRING_PATH = PAIRING_SIM
SIM_ENV = dict(os.environ, RB_PAIRING_FILE=PAIRING_SIM)

log_lines = []
results = []


def log(s=""):
    print(s, flush=True)
    log_lines.append(s)


def check(name, cond, detail=""):
    status = "PASS" if cond else "FAIL"
    results.append((name, cond))
    log(f"[{status}] {name}" + (f" — {detail}" if detail else ""))
    return cond


def run_rb(*args):
    proc = subprocess.run(
        [RB, *args], capture_output=True, text=True, timeout=180, env=SIM_ENV
    )
    out = (proc.stdout or "") + (proc.stderr or "")
    log(f"$ rb {' '.join(args)}")
    for line in out.rstrip().splitlines():
        log(f"  {line}")
    log(f"  (exit {proc.returncode})")
    return proc.returncode, out


def start_phone(tag, max_cmds):
    logfile = f"/tmp/rekanbridge-fake-{tag}.log"
    f = open(logfile, "w")
    proc = subprocess.Popen(
        [PY, os.path.join(HERE, "fake_phone.py"), "--relay", RELAY,
         "--max-cmds", str(max_cmds)],
        stdout=f, stderr=subprocess.STDOUT, text=True,
    )
    code = None
    deadline = time.time() + 60
    while time.time() < deadline:
        if os.path.exists(logfile):
            with open(logfile) as fh:
                for line in fh:
                    if line.startswith("CODE "):
                        code = line.split(" ", 1)[1].strip()
                        break
        if code:
            break
        if proc.poll() is not None:
            break
        time.sleep(0.5)
    if not code:
        raise SystemExit(f"fake phone {tag} failed to pair; log: {open(logfile).read()}")
    log(f"fake phone {tag} pairing: code {code[:24]}... (device {code.split('.')[1]})")
    return proc, code, logfile


def main():
    log("=" * 72)
    log("REKANBRIDGE SIMULATION TEST EVIDENCE — relay + CLI + fake phone")
    log(f"Time (UTC): {time.strftime('%Y-%m-%d %H:%M:%S', time.gmtime())}")
    log(f"Relay: {RELAY}")
    log("=" * 72)

    # Fingerprint the production pairing file before the test (isolation is mandatory).
    prod_before = None
    if os.path.exists(PAIRING_PROD):
        st = os.stat(PAIRING_PROD)
        prod_before = (st.st_mtime_ns, st.st_size)
    log(f"Simulation pairing: {PAIRING_SIM} (production untouched)")

    log("\n--- Crypto unit tests (test_rb.py) ---")
    proc = subprocess.run(
        [PY, "-m", "unittest", "test_rb", "-v"],
        capture_output=True, text=True, cwd=HERE, timeout=120,
    )
    for line in (proc.stdout + proc.stderr).rstrip().splitlines():
        log(f"  {line}")
    check("unit: HKDF RFC 5869 + AES-GCM round-trip + auth/pairing",
          proc.returncode == 0)

    log("\n--- Health relay ---")
    import urllib.request
    req = urllib.request.Request(RELAY + "/", headers={"User-Agent": "RekanBridge/1.0"})
    with urllib.request.urlopen(req, timeout=20) as r:
        body = r.read().decode()
    log(f"  GET / -> {body}")
    check("relay health ok", '"rekanbridge-relay"' in body)

    log("\n--- Main scenario: fake phone #1 (20 commands) ---")
    phone, code, phone_log = start_phone("one", 20)

    rc, out = run_rb("pair", code, "--relay", RELAY)
    check("rb pair saved + relay paired=True",
          rc == 0 and "pairing saved" in out and "paired=True" in out)
    mode = oct(os.stat(rbmod.PAIRING_PATH).st_mode & 0o777)
    check(".pairing-sim.json chmod 600", mode == "0o600", f"mode={mode}")

    rc, out = run_rb("status")
    check("rb status: active session from the fake phone",
          rc == 0 and '"session_active": true' in out and "com.example.fakeapp" in out)

    rc, out = run_rb("screen")
    check("rb screen: tree readable (Masuk, Kata sandi, PW)",
          rc == 0 and "Masuk" in out and "Kata sandi" in out and "PW" in out)

    rc, out = run_rb("shot")
    shot_path = out.strip().splitlines()[0].strip() if out.strip() else ""
    ok_shot = False
    detail = ""
    if rc == 0 and os.path.exists(shot_path):
        with open(shot_path, "rb") as fh:
            magic = fh.read(2)
        size = os.path.getsize(shot_path)
        ok_shot = magic == b"\xff\xd8" and size > 1000
        detail = f"path={shot_path} size={size} magic={magic.hex()}"
    check("rb shot: valid JPEG saved", ok_shot, detail)

    rc, out = run_rb("tap-text", "Masuk")
    check("rb tap-text Masuk ok", rc == 0 and "tap_node ok" in out)

    rc, out = run_rb("tap-text", "TombolTidakAda")
    check("rb tap-text not found -> node_not_found exit 2",
          rc == 2 and "node_not_found" in out)

    rc, out = run_rb("text", "hello@example.com")
    check("rb text ke field email ok", rc == 0 and "set_text ok" in out)

    rc, out = run_rb("text", "secret123", "--desc-hint", "Kata sandi")
    check("rb text ke password -> password_field exit 2",
          rc == 2 and "password_field" in out)

    rc, out = run_rb("open", "com.bca")
    check("rb open com.bca -> blocked_app exit 2",
          rc == 2 and "blocked_app" in out)

    rc, out = run_rb("open", "com.example.fakeapp")
    check("rb open regular app ok", rc == 0 and "ok" in out)

    rc, out = run_rb("wait-text", "Selamat datang")
    check("rb wait-text finds the text", rc == 0 and "found" in out)

    rc, out = run_rb("key", "back")
    check("rb key back ok", rc == 0)

    rc, out = run_rb("swipe", "360", "1200", "360", "400")
    check("rb swipe ok", rc == 0)

    rc, out = run_rb("tap", "360", "610")
    check("rb tap coordinates ok", rc == 0)

    rc, out = run_rb("long", "360", "610")
    check("rb long ok", rc == 0)

    rc, out = run_rb("shell", "dumpsys battery")
    check("rb shell dumpsys battery ok (uid 2000)",
          rc == 0 and "uid=2000" in out and "simulated shell" in out)

    rc, out = run_rb("shell", "cat keystore.properties")
    check("rb shell credentials -> shell_denied exit 2",
          rc == 2 and "shell_denied" in out)

    rc, out = run_rb("shell-shot")
    shell_shot_path = out.strip().splitlines()[0].strip() if out.strip() else ""
    ok_shell_shot = False
    if rc == 0 and os.path.exists(shell_shot_path):
        with open(shell_shot_path, "rb") as fh:
            ok_shell_shot = fh.read(2) == b"\xff\xd8"
    check("rb shell-shot: valid JPEG saved", ok_shell_shot)

    rc, out = run_rb("shell-dump")
    check("rb shell-dump: hierarchy XML readable",
          rc == 0 and "<hierarchy>" in out)

    rc, out = run_rb("shell-tap", "360", "610")
    check("rb shell-tap ok", rc == 0)

    rc, out = run_rb("shell-key", "back")
    check("rb shell-key back ok", rc == 0)

    phone.wait(timeout=60)
    log("\n--- Fake phone #1 log ---")
    with open(phone_log) as fh:
        for line in fh.read().rstrip().splitlines():
            log(f"  {line}")
    check("fake phone handled 20 commands then stopped cleanly",
          phone.returncode == 0)

    log("\n--- Relay auth tests (direct, no phone) ---")
    p = rbmod.load_pairing(RELAY)
    import urllib.parse
    q = urllib.parse.urlencode({"device_id": p["device_id"]})

    # stale ts: build headers manually with ts -1000 seconds
    import json as _json
    import urllib.error
    import urllib.request as _rq

    def raw_call(req, tries=5):
        """Raw request with transport retries (wobbly VM network path)."""
        import http.client as _hc

        last = None
        for i in range(tries):
            try:
                with _rq.urlopen(req, timeout=30) as r:
                    return r.status, _json.loads(r.read().decode())
            except urllib.error.HTTPError as e:
                return e.code, _json.loads(e.read().decode())
            except (urllib.error.URLError, TimeoutError, ConnectionError,
                    OSError, _hc.HTTPException) as e:
                last = e
                time.sleep(1.5 * (i + 1))
                # A used Request cannot be replayed; the caller rebuilds it
                # when needed — here data/headers are copied.
                req = _rq.Request(req.full_url, data=req.data,
                                  headers=dict(req.header_items()),
                                  method=req.get_method())
        raise last

    def raw_get(headers):
        headers = {"User-Agent": "RekanBridge/1.0", **headers}
        req = _rq.Request(f"{RELAY}/v1/status?{q}", headers=headers, method="GET")
        return raw_call(req)

    stale = rbmod.auth_headers(p["verifier"], p["device_id"], ts=int(time.time()) - 1000)
    st, body = raw_get(stale)
    log(f"  stale ts -> HTTP {st} {body}")
    check("stale-ts auth rejected 401 stale_ts", st == 401 and body.get("error") == "stale_ts")

    bad = rbmod.auth_headers(b"\x00" * 32, p["device_id"])
    st, body = raw_get(bad)
    log(f"  wrong HMAC -> HTTP {st} {body}")
    check("wrong-HMAC auth rejected 401 bad_auth", st == 401 and body.get("error") == "bad_auth")

    q2 = urllib.parse.urlencode({"device_id": "aaaaaaaaaaaaaaaa"})
    fake_v = rbmod.hkdf_sha256(b"aaaaaaaaaaaaaaaa", b"\x01" * 32,
                                b"rekanbridge-v1-relay-verifier", 32)
    req = _rq.Request(f"{RELAY}/v1/status?{q2}",
                      headers={"User-Agent": "RekanBridge/1.0",
                               **rbmod.auth_headers(fake_v, "aaaaaaaaaaaaaaaa")},
                      method="GET")
    st, body = raw_call(req)
    log(f"  unpaired device -> HTTP {st} {body}")
    check("unpaired device -> 404 not_paired", st == 404 and body.get("error") == "not_paired")

    big = b'{"device_id":"' + p["device_id"].encode() + b'","cmd_id":"x","iv":"AAAA","ct":"' + b"A" * 1_600_000 + b'"}'
    req = _rq.Request(f"{RELAY}/v1/cmd", data=big, method="POST",
                      headers={"Content-Type": "application/json",
                               "User-Agent": "RekanBridge/1.0",
                               **rbmod.auth_headers(p["verifier"], p["device_id"])})
    st, body = raw_call(req)
    log(f"  body 1,6 MB -> HTTP {st} {body}")
    check("body > 1.500.000 byte -> 413 body_too_large",
          st == 413 and body.get("error") == "body_too_large")

    log("\n--- Full-queue test (fake phone #2 killed after pairing) ---")
    phone2, code2, _log2 = start_phone("two", 0)
    dev2, _b64, tok2 = rbmod.parse_pairing_code(code2)
    enc2, ver2 = rbmod.derive_keys(dev2, tok2)
    # Wait for phone #2 first poll to touch the relay (last_seen set) before
    # killing it, so the last_seen check does not race terminate.
    p2 = {"device_id": dev2, "verifier": ver2, "relay_url": RELAY}
    deadline = time.time() + 30
    while time.time() < deadline:
        if rbmod.relay_status(p2).get("last_seen"):
            break
        time.sleep(1)
    phone2.terminate()
    phone2.wait(timeout=10)
    accepted = 0
    last_status, last_body = None, {}
    for i in range(21):
        wire = rbmod.encrypt_payload(enc2, {
            "id": f"queue-{i}", "ts": int(time.time()), "type": "status", "args": {},
        })
        st, body = rbmod.http_json(
            "POST", f"{RELAY}/v1/cmd", ver2, dev2,
            {"device_id": dev2, "cmd_id": f"queue-{i}",
             "iv": wire["iv"], "ct": wire["ct"]},
        )
        if st == 200:
            accepted += 1
        last_status, last_body = st, body
    log(f"  21 POST /v1/cmd without polling: accepted={accepted}, last HTTP {last_status} {last_body}")
    check("queue max 20 -> 21st command rejected 429 queue_full",
          accepted == 20 and last_status == 429 and last_body.get("error") == "queue_full")

    st_body = rbmod.relay_status({"device_id": dev2, "verifier": ver2, "relay_url": RELAY})
    log(f"  status relay device #2: {st_body}")
    check("pending_cmds=20 & last_seen set from phone poll",
          st_body.get("pending_cmds") == 20 and st_body.get("last_seen"))

    prod_after = None
    if os.path.exists(PAIRING_PROD):
        st = os.stat(PAIRING_PROD)
        prod_after = (st.st_mtime_ns, st.st_size)
    check("isolation: production .pairing.json unchanged during simulation",
          prod_before == prod_after,
          f"before={prod_before} after={prod_after}")

    log("\n--- Summary ---")
    n_pass = sum(1 for _n, ok in results if ok)
    for name, ok in results:
        log(f"  {'PASS' if ok else 'FAIL'}  {name}")
    log(f"\nTotal: {n_pass}/{len(results)} passed")

    # Clean up the simulation pairing (sim file only; production untouched).
    if os.path.exists(PAIRING_SIM):
        os.remove(PAIRING_SIM)
        log("Note: .pairing-sim.json is deleted after the test; "
            "the production .pairing.json is not modified by the simulation.")

    with open(LOG_PATH, "w", encoding="utf-8") as f:
        f.write("\n".join(log_lines) + "\n")
    log(f"\nEvidence log: {LOG_PATH}")
    sys.exit(0 if n_pass == len(results) else 1)


if __name__ == "__main__":
    main()
