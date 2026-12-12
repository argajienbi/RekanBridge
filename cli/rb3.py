#!/usr/bin/env python3
"""RekanBridge CLI v3 — dual-channel WS (control+bulk), CBOR binary frames,
APAC namespace with fallback, HTTP v1 fallback.

Contract: ../docs/PROTOCOL-V3.md (§1 transport, §3 program, §4 shortcut/
binder, §5 act, §7 OCR/template, §8 skill, §9 CLI). Crypto/pairing exactly
as v1/v2 (rb.py). JSON text frames are still accepted (the relay forwards
text as-is; binary relay results are converted to JSON for non-bin clients).

Namespace: probe `ns=apac` via GET /v1/status; if paired, use apac and
store "ns" in the pairing file (additive, ignored by rb/rb2); otherwise the
legacy namespace. RB_NS=apac|legacy forces it. RB_NO_WS=1 / --no-ws forces
HTTP; RB_NO_BIN=1 / --no-bin forces JSON text frames (text-fallback testing).

Per-command-type timeouts (v0.3.1, PROTOCOL-V3 §9.1): screenshot/ocr/
template 30 s; snap/status/act 20 s; program/batch max_ms/1000+30;
other types 20 s. On timeout there is one retry: idempotent read-only
commands use a new cmd_id + bulk=false; action commands use the same
cmd_id (phone/relay dedup answers with the stored result, no re-execution).
Bulk results from the phone are now stored by the relay (v0.3.1), so the
HTTP GET /v1/result path can recover a lost bulk result.

Exit codes: 0 passed; 2 phone error/program failed; 1 transport/local; 130 Ctrl-C
with no program running.
"""

import argparse
import asyncio
import base64
import json
import os
import signal
import sys
import time
import urllib.parse
import uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import rb  # noqa: E402
import cbor_min  # noqa: E402

WS_CONNECT_TIMEOUT_S = 15

# Result-wait timeout per command type (seconds), v0.3.1. Replaces the old
# RESULT_WAIT_S=330: one lost result no longer means waiting
# 5.5 minutes. An explicit caller timeout always wins.
DEFAULT_TIMEOUT_S = 20
TIMEOUT_BY_TYPE = {
    "screenshot": 30,
    "shell_shot": 30,
    "ocr": 30,
    "template": 30,
    "snap": 20,
    "status": 20,
    "act": 20,
}
# Types whose time limit follows their argument (like program):
# program/batch/skill_replay use max_ms; shell uses timeout_s
# (+ phone confirmation margin); wait_text uses timeout_ms.
_PROGRAM_TYPES = ("program", "batch", "skill_replay")

# Idempotent read-only commands: safe to retry with a new cmd_id.
# All other types count as actions: the retry uses the same cmd_id so
# phone/relay dedup answers with the stored result, no re-execution.
READONLY_TYPES = frozenset({
    "status", "snap", "screen_tree", "screenshot", "shell_shot",
    "shell_dump", "ocr", "template", "wait_text", "skill_list",
    "skill_get", "trajectory_last",
})


def timeout_for(cmd_type, args=None, explicit=None):
    """Result-wait timeout (seconds) for one command type.

    explicit (when the caller provides one) always wins. program/batch/
    skill_replay: max_ms/1000+30 (max_ms default 120000). shell:
    timeout_s+30 (phone confirmation margin). wait_text:
    timeout_ms/1000+10. Otherwise TIMEOUT_BY_TYPE / DEFAULT_TIMEOUT_S.
    """
    if explicit is not None:
        return explicit
    args = args or {}
    if cmd_type in _PROGRAM_TYPES:
        try:
            max_ms = float(args.get("max_ms", 120000))
        except (TypeError, ValueError):
            max_ms = 120000
        return max_ms / 1000 + 30
    if cmd_type == "shell":
        try:
            return float(args.get("timeout_s", 30)) + 30
        except (TypeError, ValueError):
            return 60
    if cmd_type == "wait_text":
        try:
            return float(args.get("timeout_ms", 15000)) / 1000 + 10
        except (TypeError, ValueError):
            return 25
    return TIMEOUT_BY_TYPE.get(cmd_type, DEFAULT_TIMEOUT_S)


class TransportError(Exception):
    pass


class ResultTimeout(TransportError):
    """Command result-wait timeout (triggers one retry in send3)."""


def _fmt_timeout(timeout):
    return f"{timeout:g}"


# --------------------------------------------------------------- namespace

def _read_pairing_raw():
    try:
        with open(rb.PAIRING_PATH, encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {}


def _store_ns(ns):
    raw = _read_pairing_raw()
    if not raw or raw.get("ns") == ns:
        return
    raw["ns"] = ns
    fd = os.open(rb.PAIRING_PATH, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(raw, f, indent=2)
        f.write("\n")
    os.chmod(rb.PAIRING_PATH, 0o600)


def relay_status_ns(p, ns):
    q = {"device_id": p["device_id"]}
    if ns == "apac":
        q["ns"] = "apac"
    status, body = rb.http_json(
        "GET", f"{p['relay_url']}/v1/status?{urllib.parse.urlencode(q)}",
        p["verifier"], p["device_id"], retries=2)
    if status != 200:
        raise TransportError(f"relay /v1/status HTTP {status}: {body.get('error', body)}")
    return body


def resolve_ns(p):
    """Probe ns=apac (status); fall back to the legacy namespace. Save the choice."""
    forced = os.environ.get("RB_NS")
    if forced in ("apac", "legacy"):
        return "apac" if forced == "apac" else ""
    try:
        body = relay_status_ns(p, "apac")
        ns = "apac" if body.get("paired") else ""
    except Exception:
        ns = ""
    _store_ns(ns)
    return ns


def load3(relay_override=None):
    p = rb.load_pairing(relay_override)
    p["ns"] = resolve_ns(p)
    return p


def ns_q(p):
    return {"ns": "apac"} if p.get("ns") == "apac" else {}


# --------------------------------------------------------------- transport

def ws_url(p, chan="control", use_bin=True):
    base = p["relay_url"]
    if base.startswith("https://"):
        base = "wss://" + base[len("https://"):]
    elif base.startswith("http://"):
        base = "ws://" + base[len("http://"):]
    q = {"device_id": p["device_id"], "role": "cli", "chan": chan}
    if use_bin:
        q["bin"] = "1"
    q.update(ns_q(p))
    return f"{base}/v1/ws?{urllib.parse.urlencode(q)}"


def ws_headers(p):
    h = {"User-Agent": "RekanBridge/1.0"}
    h.update(rb.auth_headers(p["verifier"], p["device_id"]))
    return h


def _envelope(plain):
    return {"ok": bool(plain.get("ok")), "data": plain.get("data") or {},
            "error": plain.get("error") or {}, "id": plain.get("id")}


def _decrypt_frame(enc_key, frame):
    """frame: CBOR-decoded dict (iv/ct bytes) or JSON (iv/ct b64)."""
    if isinstance(frame.get("iv"), (bytes, bytearray)):
        wire = {"iv": rb.b64e(bytes(frame["iv"])), "ct": rb.b64e(bytes(frame["ct"]))}
    else:
        wire = frame
    return rb.decrypt_payload(enc_key, wire)


async def _ws_connect(p, chan, use_bin):
    import websockets

    return await asyncio.wait_for(
        websockets.connect(ws_url(p, chan, use_bin),
                           additional_headers=ws_headers(p),
                           max_size=2_000_000, ping_interval=25,
                           ping_timeout=20),
        timeout=WS_CONNECT_TIMEOUT_S)


class WSClient3:
    """Two cli WS connections (control + bulk). Outgoing CBOR binary frames
    (when bin is active); incoming binary and text frames accepted. A bulk
    result resolves the same future as a control result."""

    def __init__(self, p, use_bin=True):
        self.p = p
        self.use_bin = use_bin
        self.ws = None
        self.bulk_ws = None
        self.hello = None
        self.hello_bulk = None
        self._results = {}
        self._event_cb = {}
        self._tasks = []
        self._closed = False
        self.cmds_sent = 0
        self.frames_sent_bytes = 0
        self.bulk_frames_recv = 0

    async def connect(self):
        self.ws = await _ws_connect(self.p, "control", self.use_bin)
        self._tasks.append(asyncio.ensure_future(self._recv_loop(self.ws, "control")))
        try:
            self.bulk_ws = await _ws_connect(self.p, "bulk", self.use_bin)
            self._tasks.append(asyncio.ensure_future(self._recv_loop(self.bulk_ws, "bulk")))
        except Exception:
            self.bulk_ws = None
        for _ in range(50):
            if self.hello is not None or self._closed:
                break
            await asyncio.sleep(0.1)
        return self

    async def _recv_loop(self, ws, chan):
        try:
            async for raw in ws:
                try:
                    if isinstance(raw, (bytes, bytearray)):
                        frame = cbor_min.decode_envelope(bytes(raw))
                    else:
                        frame = json.loads(raw)
                except Exception:
                    continue
                kind = frame.get("kind")
                if kind == "hello":
                    if chan == "bulk":
                        self.hello_bulk = frame
                    else:
                        self.hello = frame
                    continue
                cmd_id = frame.get("cmd_id")
                if kind == "event":
                    cb = self._event_cb.get(cmd_id)
                    if cb is not None:
                        try:
                            plain = _decrypt_frame(self.p["enc_key"], frame)
                        except Exception:
                            continue
                        events = plain.get("events")
                        if isinstance(events, list):
                            for ev in events:
                                cb(ev)
                        else:
                            cb(plain)
                elif kind in ("result", "bulk"):
                    if kind == "bulk":
                        self.bulk_frames_recv += 1
                    fut = self._results.get(cmd_id)
                    if fut is not None and not fut.done():
                        try:
                            plain = _decrypt_frame(self.p["enc_key"], frame)
                            fut.set_result(_envelope(plain))
                        except Exception as e:
                            fut.set_exception(
                                TransportError(f"cannot decrypt result: {e}"))
        except Exception:
            pass
        finally:
            if chan == "control":
                self._closed = True
                for fut in self._results.values():
                    if not fut.done():
                        fut.set_exception(TransportError("WS connection dropped"))

    async def send_cmd(self, cmd_id, payload):
        wire = rb.encrypt_payload(self.p["enc_key"], payload)
        if self.use_bin:
            raw = cbor_min.encode_envelope(
                "cmd", cmd_id, rb.b64d(wire["iv"]), rb.b64d(wire["ct"]))
            await self.ws.send(raw)
            self.frames_sent_bytes += len(raw)
        else:
            raw = json.dumps({"kind": "cmd", "cmd_id": cmd_id,
                              "iv": wire["iv"], "ct": wire["ct"]})
            await self.ws.send(raw)
            self.frames_sent_bytes += len(raw.encode())
        self.cmds_sent += 1

    async def _http_result_once(self, cmd_id):
        def fetch():
            q = {"device_id": self.p["device_id"], "cmd_id": cmd_id}
            q.update(ns_q(self.p))
            status, body = rb.http_json(
                "GET", f"{self.p['relay_url']}/v1/result?{urllib.parse.urlencode(q)}",
                self.p["verifier"], self.p["device_id"], retries=1)
            if status != 200:
                return None
            result = body.get("result")
            if not result:
                return None
            plain = rb.decrypt_payload(self.p["enc_key"], result)
            if plain.get("id") != cmd_id:
                return None
            return _envelope(plain)

        try:
            return await asyncio.to_thread(fetch)
        except Exception:
            return None

    async def call(self, cmd_type, args, cmd_id=None, on_event=None,
                   timeout=None, cancel_event=None):
        timeout = timeout_for(cmd_type, args, timeout)
        cmd_id = cmd_id or uuid.uuid4().hex
        args = dict(args or {})
        if args.get("bulk") and self.bulk_ws is None:
            # Without a local bulk socket the result is requested via control so it
            # arrives directly; the v0.3.1 relay still stores bulk if the
            # phone sends it, and the HTTP poll below recovers it.
            args["bulk"] = False
        payload = {"id": cmd_id, "ts": int(time.time()), "type": cmd_type, "args": args}
        fut = asyncio.get_event_loop().create_future()
        self._results[cmd_id] = fut
        if on_event is not None:
            self._event_cb[cmd_id] = on_event
        try:
            await self.send_cmd(cmd_id, payload)
            deadline = time.time() + timeout
            cancel_sent = False
            next_http_check = time.time() + 5
            while True:
                wait = max(0.05, deadline - time.time())
                try:
                    return await asyncio.wait_for(asyncio.shield(fut), timeout=min(wait, 0.25))
                except asyncio.TimeoutError:
                    if time.time() >= next_http_check:
                        next_http_check = time.time() + 5
                        env = await self._http_result_once(cmd_id)
                        if env is not None:
                            return env
                    if cancel_event is not None and cancel_event.is_set() and not cancel_sent:
                        cancel_sent = True
                        cancel_id = uuid.uuid4().hex
                        cpayload = {"id": cancel_id, "ts": int(time.time()),
                                    "type": "batch_cancel",
                                    "args": {"target_id": cmd_id}}
                        cfut = asyncio.get_event_loop().create_future()
                        self._results[cancel_id] = cfut
                        try:
                            await self.send_cmd(cancel_id, cpayload)
                        except Exception:
                            pass
                    if time.time() >= deadline:
                        raise ResultTimeout(
                            f"timeout {_fmt_timeout(timeout)} s waiting for a WS result")
        finally:
            self._results.pop(cmd_id, None)
            self._event_cb.pop(cmd_id, None)

    async def close(self):
        for ws in (self.ws, self.bulk_ws):
            if ws is not None:
                try:
                    await ws.close()
                except Exception:
                    pass
        for t in self._tasks:
            t.cancel()


def _post_cmd3(p, cmd_id, payload):
    wire = rb.encrypt_payload(p["enc_key"], payload)
    q = urllib.parse.urlencode(ns_q(p))
    url = f"{p['relay_url']}/v1/cmd" + (f"?{q}" if q else "")
    status, body = rb.http_json(
        "POST", url, p["verifier"], p["device_id"],
        {"device_id": p["device_id"], "cmd_id": cmd_id,
         "iv": wire["iv"], "ct": wire["ct"]})
    if status != 200:
        raise TransportError(f"relay rejected the command (HTTP {status}): {body.get('error', body)}")


def http_call3(p, cmd_type, args, cmd_id=None, timeout=None,
               cancel_check=None):
    """HTTP v1 path (+ns). bulk is disabled so results arrive via control
    (the v0.3.1 relay stores bulk results too, so GET /v1/result here can
    still recover bulk sent by the phone)."""
    timeout = timeout_for(cmd_type, args, timeout)
    cmd_id = cmd_id or uuid.uuid4().hex
    args = dict(args or {})
    if args.get("bulk"):
        args["bulk"] = False
    payload = {"id": cmd_id, "ts": int(time.time()), "type": cmd_type, "args": args}
    _post_cmd3(p, cmd_id, payload)
    deadline = time.time() + timeout
    next_repost = time.time() + 20
    cancel_sent = False
    qd = {"device_id": p["device_id"], "cmd_id": cmd_id}
    qd.update(ns_q(p))
    q = urllib.parse.urlencode(qd)
    while time.time() < deadline:
        if cancel_check is not None and cancel_check() and not cancel_sent:
            cancel_sent = True
            cid = uuid.uuid4().hex
            try:
                _post_cmd3(p, cid, {"id": cid, "ts": int(time.time()),
                                    "type": "batch_cancel",
                                    "args": {"target_id": cmd_id}})
            except TransportError:
                pass
        if time.time() >= next_repost:
            try:
                _post_cmd3(p, cmd_id, payload)
                next_repost = time.time() + 20
            except TransportError:
                next_repost = time.time() + 5
        try:
            status, body = rb.http_json(
                "GET", f"{p['relay_url']}/v1/result?{q}",
                p["verifier"], p["device_id"], retries=1)
        except rb.RBError:
            time.sleep(1)
            continue
        if status != 200:
            raise TransportError(f"relay /v1/result HTTP {status}: {body.get('error', body)}")
        result = body.get("result")
        if result:
            plain = rb.decrypt_payload(p["enc_key"], result)
            if plain.get("id") != cmd_id:
                raise TransportError("result id does not match command id")
            return _envelope(plain)
    raise ResultTimeout(f"timeout {_fmt_timeout(timeout)} s waiting for an HTTP result")


def no_ws_forced(a=None):
    if os.environ.get("RB_NO_WS") == "1":
        return True
    return bool(getattr(a, "no_ws", False))


def no_bin_forced(a=None):
    if os.environ.get("RB_NO_BIN") == "1":
        return True
    return bool(getattr(a, "no_bin", False))


def _send3_once(p, cmd_type, args, cmd_id, on_event, timeout, use_ws,
                use_bin, cancel_flag):
    """One send attempt: WS v3 (primary) or HTTP. Returns (envelope, via).
    A non-timeout WS failure falls through to HTTP with the same cmd_id;
    ResultTimeout is passed up to send3 (retry)."""
    cancel_check = lambda: bool(cancel_flag and cancel_flag.get("cancel"))  # noqa: E731
    if use_ws:
        try:
            return asyncio.run(_ws_call(p, cmd_type, args, cmd_id, on_event,
                                        timeout, use_bin, cancel_flag)), \
                ("ws-cbor" if use_bin else "ws-text")
        except ResultTimeout:
            raise
        except Exception as e:
            print(f"(WS failed: {e}; fallback HTTP)", file=sys.stderr)
            return http_call3(p, cmd_type, args, cmd_id=cmd_id, timeout=timeout,
                              cancel_check=cancel_check), "http-fallback"
    return http_call3(p, cmd_type, args, cmd_id=cmd_id, timeout=timeout,
                      cancel_check=cancel_check), "http"


def send3(p, cmd_type, args, cmd_id=None, on_event=None, timeout=None,
          use_ws=True, use_bin=True, cancel_flag=None, allow_retry=True):
    """Send a command via WS v3 (primary) or HTTP. Returns (envelope, via).

    Per-type timeout (timeout_for) unless the caller gives one explicitly.
    On ResultTimeout there is one retry with the same timeout: idempotent
    read-only commands (READONLY_TYPES) use a NEW cmd_id and bulk=false;
    action commands use the SAME cmd_id so phone/relay dedup answers with
    the stored result without re-execution. The retry is skipped if
    cancel_flag is already set (Ctrl-C). The recovery path is logged to
    stderr; a retry that also fails propagates its error (transport exit
    code stays 1 in main).
    """
    timeout = timeout_for(cmd_type, args, timeout)
    cmd_id = cmd_id or uuid.uuid4().hex
    try:
        return _send3_once(p, cmd_type, args, cmd_id, on_event, timeout,
                           use_ws, use_bin, cancel_flag)
    except ResultTimeout:
        if not allow_retry or (cancel_flag and cancel_flag.get("cancel")):
            raise
        if cmd_type in READONLY_TYPES:
            retry_args = dict(args or {})
            retry_args["bulk"] = False
            print(f"[rb3] timeout {_fmt_timeout(timeout)} s; "
                  "read-only retry, new cmd, bulk=false", file=sys.stderr)
            return _send3_once(p, cmd_type, retry_args, uuid.uuid4().hex,
                               on_event, timeout, use_ws, use_bin, cancel_flag)
        print(f"[rb3] timeout {_fmt_timeout(timeout)} s; "
              "same-cmd retry (dedup)", file=sys.stderr)
        return _send3_once(p, cmd_type, args, cmd_id, on_event, timeout,
                           use_ws, use_bin, cancel_flag)


async def _ws_call(p, cmd_type, args, cmd_id, on_event, timeout, use_bin, cancel_flag):
    client = await WSClient3(p, use_bin=use_bin).connect()
    try:
        cancel_event = None
        if cancel_flag is not None:
            cancel_event = asyncio.Event()

            async def _watch_cancel():
                while not cancel_flag.get("cancel"):
                    await asyncio.sleep(0.1)
                cancel_event.set()

            asyncio.ensure_future(_watch_cancel())
        return await client.call(cmd_type, args, cmd_id=cmd_id, on_event=on_event,
                                 timeout=timeout, cancel_event=cancel_event)
    finally:
        await client.close()


def call_or_raise(p, cmd_type, args, a=None, timeout=None):
    env, via = send3(p, cmd_type, args, timeout=timeout,
                     use_ws=not no_ws_forced(a), use_bin=not no_bin_forced(a))
    if not env["ok"]:
        err = env["error"]
        e = rb.RBError(f"{err.get('code', 'internal')}: {err.get('msg', '')}".strip(": "),
                       code=err.get("code", "internal"), exit_code=2)
        e.data = env["data"]
        raise e
    return env["data"], via


# --------------------------------------------------------------- pure utils

def parse_kv(pairs):
    """['k=v', ...] -> dict; true/false->bool, integer->int, otherwise str."""
    out = {}
    for item in pairs or []:
        if "=" not in item:
            raise rb.RBError(f"argument must be in k=v form: {item!r}")
        k, v = item.split("=", 1)
        k = k.strip()
        if not k:
            raise rb.RBError(f"argument must be in k=v form: {item!r}")
        low = v.lower()
        if low == "true":
            out[k] = True
        elif low == "false":
            out[k] = False
        else:
            try:
                out[k] = int(v)
            except ValueError:
                out[k] = v
    return out


def jaccard(a, b):
    sa, sb = set(a or []), set(b or [])
    if not sa and not sb:
        return 1.0
    union = sa | sb
    if not union:
        return 1.0
    return len(sa & sb) / len(union)


def fuzzy_match(sids_now, sids_ref, min_score=0.9):
    return jaccard(sids_now, sids_ref) >= min_score


def parse_crop(s):
    parts = [int(x) for x in s.split(",")]
    if len(parts) != 4:
        raise rb.RBError("crop must be x,y,w,h")
    return {"x": parts[0], "y": parts[1], "w": parts[2], "h": parts[3]}


def build_skill(traj, name, param_map=None):
    """Compile a skill from a trajectory (§8.3). param_map: {index: name}.

    Mapped input-step text becomes {{param}}; assert/wait/ocr_tap text and
    locator text exactly equal to the original param value are also
    replaced with the same placeholder (so asserts on input-produced text
    stay correct when replay uses a different param value)."""
    param_map = param_map or {}
    steps = []
    params = []
    param_originals = {}
    auto_n = 0
    for st in traj.get("steps") or []:
        idx = st.get("i")
        orig = st.get("step") or {}
        do = st.get("do") or orig.get("do")
        loc = st.get("loc") or {}
        out = {}
        if do in ("tap_text", "tap_ref"):
            out = {"do": "tap", "loc": loc}
        elif do == "tap_xy":
            out = {"do": "tap", "loc": loc or {"b": [orig.get("x", 0), orig.get("y", 0),
                                                      orig.get("x", 0), orig.get("y", 0)]}}
        elif do == "act":
            out = {"do": "act", "loc": loc, "verb": orig.get("verb", "tap")}
            if orig.get("text") is not None:
                out["text"] = orig["text"]
            if orig.get("value") is not None:
                out["value"] = orig["value"]
        elif do == "input":
            text = orig.get("text", st.get("text", ""))
            pname = param_map.get(idx)
            if pname is None:
                auto_n += 1
                pname = f"text{auto_n}"
            params.append({"name": pname, "default": text})
            param_originals[pname] = text
            out = {"do": "input", "loc": loc, "text": "{{" + pname + "}}"}
        elif do == "ocr_tap":
            out = {"do": "ocr_tap", "text": orig.get("text", "")}
        elif do == "shortcut":
            out = {"do": "shortcut", "name": orig.get("name"),
                   "args": orig.get("args") or {}}
        elif do == "binder":
            out = {"do": "binder", "recipe": orig.get("recipe"),
                   "args": orig.get("args") or {}}
        elif do == "key":
            out = {"do": "key", "key": orig.get("key") or orig.get("action")}
        elif do == "open":
            out = {"do": "open", "pkg": orig.get("pkg")}
        elif do in ("wait_text", "assert_text"):
            out = {"do": do, "text": orig.get("text")}
        elif do in ("wait_ref", "assert_ref"):
            out = {"do": "tap" if False else do, "loc": loc}
        elif do == "scroll_until":
            out = {"do": "scroll_until", "text": orig.get("text"),
                   "max_swipes": orig.get("max_swipes", 10),
                   "dir": orig.get("dir", "down")}
        elif do == "swipe":
            out = {"do": "swipe", "x1": orig.get("x1"), "y1": orig.get("y1"),
                   "x2": orig.get("x2"), "y2": orig.get("y2")}
        elif do == "long_xy":
            out = {"do": "long_xy", "x": orig.get("x"), "y": orig.get("y")}
        elif do == "sleep_ms":
            out = {"do": "sleep_ms", "ms": orig.get("ms", 0)}
        else:
            out = {"do": do, "loc": loc}
        sids_before = st.get("sids_before") or []
        if sids_before:
            out["expect"] = {"fp_fuzzy": {"sids": list(sids_before), "min": 0.9}}
        steps.append(out)
    # Pass 2: replace text exactly equal to the original param value.
    for out in steps:
        for pname, original in param_originals.items():
            if not original:
                continue
            if out.get("do") in ("assert_text", "wait_text", "ocr_tap") \
                    and out.get("text") == original:
                out["text"] = "{{" + pname + "}}"
            loc = out.get("loc") or {}
            if loc.get("text") == original:
                loc["text"] = "{{" + pname + "}}"
    return {
        "name": name,
        "pkg": traj.get("pkg_start") or traj.get("pkg") or "",
        "params": params,
        "steps": steps,
        "pre_fp": traj.get("fp_start") or "",
        "pre_sids": list(traj.get("sids_start") or []),
        "post_fp": traj.get("fp_end") or "",
    }


# --------------------------------------------------------------- display

def fmt_rng(rng):
    if not isinstance(rng, dict):
        return ""
    return (f"rng[min={rng.get('min')} max={rng.get('max')} "
            f"cur={rng.get('cur')}]")


def fmt_ref3(r):
    label = r.get("t") or r.get("d") or ""
    extra = ""
    if r.get("t") and r.get("d"):
        extra = f" desc={r['d']!r}"
    b = r.get("b") or [0, 0, 0, 0]
    sid = f" sid={r['sid']}" if r.get("sid") else ""
    rng = f" {fmt_rng(r['rng'])}" if r.get("rng") else ""
    return (f"{r.get('r')}{sid} {r.get('k')} {label!r}{extra} "
            f"id={r.get('id') or '-'} b={b} {r.get('f') or ''}{rng}").rstrip()


def _fmt_del(entry):
    if isinstance(entry, dict):
        return f"{entry.get('r')} sid={entry.get('sid')}"
    return str(entry)


def print_snap3(data):
    fp = data.get("fp")
    head = f"package={data.get('package')} seq={data.get('seq')}"
    if fp:
        head += f" fp={fp} cached={data.get('cached')} cache_age_ms={data.get('cache_age_ms')}"
    else:
        head += " (v2 phone: no v3 fp/actions)"
    print(head)
    refs = data.get("refs") or []
    delta = data.get("delta") or {}
    add, mod, dele = delta.get("add") or [], delta.get("mod") or [], delta.get("del") or []
    if refs:
        for r in refs:
            print(fmt_ref3(r))
        print(f"({len(refs)} refs)")
    if add or mod or dele:
        for r in add:
            print(f"+ {fmt_ref3(r)}")
        for r in mod:
            print(f"~ {fmt_ref3(r)}")
        for r in dele:
            print(f"- {_fmt_del(r)}")
        print(f"(delta: +{len(add)} -{len(dele)} ~{len(mod)})")
    elif not refs:
        print("(empty delta: screen unchanged)")
    actions = data.get("actions")
    if actions:
        print("actions:")
        for act in actions:
            print(f"  {act.get('id')} sid={act.get('sid')} {act.get('verb')} {act.get('label')!r}")
        print(f"({len(actions)} actions)")


def print_delta3(delta):
    delta = delta or {}
    add, mod, dele = delta.get("add") or [], delta.get("mod") or [], delta.get("del") or []
    print(f"final delta: +{len(add)} -{len(dele)} ~{len(mod)}")
    for r in add:
        print(f"+ {fmt_ref3(r)}")
    for r in mod:
        print(f"~ {fmt_ref3(r)}")
    for r in dele:
        print(f"- {_fmt_del(r)}")


def save_shot_b64(b64s, suffix=""):
    raw = rb.b64d(b64s)
    os.makedirs(rb.SHOTS_DIR, exist_ok=True)
    path = os.path.join(rb.SHOTS_DIR, time.strftime("%Y%m%d-%H%M%S") + suffix + ".jpg")
    with open(path, "wb") as f:
        f.write(raw)
    return path, len(raw)


def _print_event3(ev):
    if ev.get("event") == "step":
        mark = "ok " if ev.get("ok") else "FAILED"
        note = f" — {ev['note']}" if ev.get("note") else ""
        guard = f" guard={ev['guard']}" if ev.get("guard") else ""
        err = f" [{ev['error']}]" if ev.get("error") else ""
        print(f"  [{ev.get('i')}] {ev.get('do')} {mark} {ev.get('ms')}ms{guard}{note}{err}",
              flush=True)
    elif ev.get("event") == "settle":
        print(f"  settle [{ev.get('i')}] fp={ev.get('fp')}", flush=True)
    else:
        print(f"  event: {json.dumps(ev, ensure_ascii=False)}", flush=True)


# --------------------------------------------------------------- commands

def cmd_pair(a):
    rb.cmd_pair(a)
    p = rb.load_pairing(a.relay)
    ns = resolve_ns(p)
    print(f"selected ns: {ns or 'legacy'} (saved in pairing)")


def cmd_status(a):
    p = load3(a.relay)
    relay = relay_status_ns(p, p["ns"])
    print(f"relay: paired={relay.get('paired')} last_seen={relay.get('last_seen')} "
          f"pending_cmds={relay.get('pending_cmds')} ns={relay.get('ns', p['ns'] or 'legacy')}")
    data, via = call_or_raise(p, "status", {}, a)
    print(f"(via {via}, ns={p['ns'] or 'legacy'})")
    print(json.dumps(data, indent=2, ensure_ascii=False))
    return data


def cmd_snap(a):
    p = load3(a.relay)
    args = {"v": 3}
    if a.full:
        args["full"] = True
    data, via = call_or_raise(p, "snap", args, a)
    print(f"(via {via})")
    print_snap3(data)
    return data


def parse_range_value(raw):
    """set_range value: int if integral, otherwise float."""
    try:
        return int(raw)
    except (TypeError, ValueError):
        pass
    try:
        return float(raw)
    except (TypeError, ValueError):
        raise rb.RBError(f"set_range value must be a number: {raw!r}")


def cmd_act(a):
    p = load3(a.relay)
    verb = a.verb or "tap"
    args = {"v": 3, "id": a.id, "verb": verb}
    if a.text is not None:
        args["text"] = a.text
    value = getattr(a, "value", None)
    if verb == "set_range":
        if value is None:
            raise rb.RBError("set_range needs a value: rb3 act <id> set_range <value>")
        args["value"] = parse_range_value(value)
    elif value is not None:
        raise rb.RBError(f"a value is only for the set_range verb, not {verb!r}")
    try:
        data, _via = call_or_raise(p, "act", args, a)
    except rb.RBError as e:
        data = getattr(e, "data", {}) or {}
        if data.get("delta"):
            print("fresh delta from the phone:")
            print_delta3(data["delta"])
        raise
    print(f"act {a.id} {args['verb']} ok fp={data.get('fp')}")
    if data.get("rng"):
        print(f"  {fmt_rng(data['rng'])}")
    if data.get("range"):
        print(f"  {fmt_rng(data['range'])} target={data['range'].get('target')} "
              f"method={data['range'].get('method')}")
    if data.get("note"):
        print(f"  {data['note']}")
    if data.get("delta"):
        print_delta3(data["delta"])
    return data


def cmd_tap_ref(a):
    p = load3(a.relay)
    try:
        data, _via = call_or_raise(p, "tap_ref", {"ref": a.ref}, a)
    except rb.RBError as e:
        data = getattr(e, "data", {}) or {}
        if data.get("delta"):
            print("fresh delta from the phone:")
            print_delta3(data["delta"])
        raise
    print(f"tap_ref {a.ref} ok")
    if data.get("delta"):
        print_delta3(data["delta"])
    return data


def _load_spec(path):
    if path and path != "-":
        with open(path, encoding="utf-8") as f:
            spec = json.load(f)
    else:
        spec = json.load(sys.stdin)
    if isinstance(spec, list):
        spec = {"steps": spec}
    return spec


def _report_program(env, steps, via, elapsed_ms, label="program"):
    data = env["data"]
    print(f"(via {via}, total {elapsed_ms}ms)")
    done = data.get("steps") or []
    if done:
        print("steps:")
        for s in done:
            mark = "ok " if s.get("ok") else "FAILED"
            note = f" — {s['note']}" if s.get("note") else ""
            guard = f" guard={s['guard']}" if s.get("guard") else ""
            err = f" [{s['error']}]" if s.get("error") else ""
            print(f"  [{s.get('i')}] {s.get('do')} {mark} {s.get('ms')}ms{guard}{note}{err}")
    if data.get("fp"):
        print(f"final fp: {data['fp']}")
    if data.get("delta"):
        print_delta3(data["delta"])
    for i, shot in enumerate(data.get("shots") or []):
        if shot.get("b64"):
            path, n = save_shot_b64(shot["b64"], suffix=f"-{label}-shot{i}")
            print(f"step shot {shot.get('i')}: {path} ({n} byte)")
    failed_at = data.get("failed_at")
    if env["ok"] and failed_at is None:
        print(f"{label} PASSED: {len(done)}/{len(steps)} steps")
        return True
    err = env["error"]
    code = err.get("code") or data.get("error_code") or "program_failed"
    msg = err.get("msg") or data.get("error_msg") or ""
    print(f"{label} FAILED at step {failed_at}: {code} {msg}".rstrip())
    if data.get("guard") is not None:
        print(f"  guard failed: {json.dumps(data['guard'], ensure_ascii=False)}")
    if failed_at is not None and 0 <= failed_at < len(steps):
        print(f"  failed step: {json.dumps(steps[failed_at], ensure_ascii=False)}")
    crop = data.get("crop") or {}
    if crop.get("b64"):
        path, n = save_shot_b64(crop["b64"], suffix=f"-{label}-fail-crop")
        print(f"failure crop: {path} ({crop.get('w')}x{crop.get('h')}, {n} byte)")
    e = rb.RBError(f"{code}: {msg}".strip(": "), code=code, exit_code=2)
    e.data = data
    e.already_printed = True
    raise e


def _sigint_flag():
    flag = {"cancel": False}
    old = signal.getsignal(signal.SIGINT)

    def on_sigint(_sig, _frm):
        if not flag["cancel"]:
            flag["cancel"] = True
            print("\nCtrl-C: sending batch_cancel, waiting for the final result...", flush=True)

    signal.signal(signal.SIGINT, on_sigint)
    return flag, old


async def _program_prefetch(p, args, use_bin, cancel_flag, timeout,
                            cmd_id=None):
    client = await WSClient3(p, use_bin=use_bin).connect()
    try:
        cancel_event = asyncio.Event()

        async def _watch_cancel():
            while not cancel_flag.get("cancel"):
                await asyncio.sleep(0.1)
            cancel_event.set()

        asyncio.ensure_future(_watch_cancel())
        prog_task = asyncio.ensure_future(
            client.call("program", args, cmd_id=cmd_id,
                        on_event=_print_event3,
                        timeout=timeout, cancel_event=cancel_event))
        await asyncio.sleep(0.2)
        prefetch_env = None
        try:
            prefetch_env = await client.call(
                "snap", {"v": 3, "prefetch": True})
        except Exception as e:
            print(f"(prefetch failed: {e})", file=sys.stderr)
        env = await prog_task
        return env, prefetch_env, client
    finally:
        await client.close()


def cmd_program(a):
    cancel_flag, old = _sigint_flag()
    p = load3(a.relay)
    spec = _load_spec(a.file)
    steps = spec.get("steps") or []
    if not steps:
        signal.signal(signal.SIGINT, old)
        raise rb.RBError("empty program: no steps")
    args = {"v": 3, "steps": steps,
            "shot_on_fail": spec.get("shot_on_fail", "crop"),
            "max_ms": spec.get("max_ms", 120000), "record": True}
    print(f"program: {len(steps)} steps (shot_on_fail={args['shot_on_fail']}, "
          f"max_ms={args['max_ms']}, prefetch={bool(a.prefetch)})", flush=True)
    t0 = time.time()
    try:
        timeout = timeout_for("program", args)
        if a.prefetch and not no_ws_forced(a):
            prog_cmd_id = uuid.uuid4().hex
            try:
                env, prefetch_env, _client = asyncio.run(
                    _program_prefetch(p, args, not no_bin_forced(a),
                                      cancel_flag, timeout,
                                      cmd_id=prog_cmd_id))
                via = "ws-cbor" if not no_bin_forced(a) else "ws-text"
            except ResultTimeout:
                if cancel_flag.get("cancel"):
                    raise
                # One program retry: same cmd_id (dedup, no re-
                # execution); send3 does not retry again so the total stays one.
                print(f"[rb3] timeout {_fmt_timeout(timeout)} s; "
                      "same-cmd retry (dedup)", file=sys.stderr)
                env, via = send3(p, "program", args, cmd_id=prog_cmd_id,
                                 on_event=_print_event3, timeout=timeout,
                                 use_ws=not no_ws_forced(a),
                                 use_bin=not no_bin_forced(a),
                                 cancel_flag=cancel_flag, allow_retry=False)
                prefetch_env = None
        else:
            env, via = send3(p, "program", args, on_event=_print_event3,
                             timeout=timeout, use_ws=not no_ws_forced(a),
                             use_bin=not no_bin_forced(a), cancel_flag=cancel_flag)
            prefetch_env = None
    finally:
        signal.signal(signal.SIGINT, old)
    elapsed_ms = int((time.time() - t0) * 1000)
    data = env["data"]
    if a.save_trajectory and data.get("trajectory"):
        with open(a.save_trajectory, "w", encoding="utf-8") as f:
            json.dump(data["trajectory"], f, ensure_ascii=False, indent=2)
        print(f"trajectory saved: {a.save_trajectory}")
    if a.prefetch:
        pre_fp = (prefetch_env or {}).get("data", {}).get("fp") if prefetch_env else None
        end_fp = data.get("fp") or (data.get("trajectory") or {}).get("fp_end")
        if pre_fp and end_fp and pre_fp == end_fp:
            print(f"prefetch: match (fp={pre_fp}) — using the prefetch result, "
                  "no fresh snap needed")
        else:
            print(f"prefetch: mismatch (prefetch fp={pre_fp}, final fp={end_fp}) "
                  "— discarded, taking a fresh snap")
            try:
                fresh, _v = call_or_raise(p, "snap", {"v": 3}, a)
                print(f"fresh snap fp={fresh.get('fp')} package={fresh.get('package')}")
            except rb.RBError as e:
                print(f"fresh snap failed: {e}", file=sys.stderr)
    _report_program(env, steps, via, elapsed_ms, label="program")
    return data


def cmd_plan(a):
    cancel_flag, old = _sigint_flag()
    p = load3(a.relay)
    spec = _load_spec(a.file)
    steps = spec.get("steps") or []
    if not steps:
        signal.signal(signal.SIGINT, old)
        raise rb.RBError("empty plan: no steps")
    args = {"steps": steps, "shot_on_fail": spec.get("shot_on_fail", "crop"),
            "max_ms": spec.get("max_ms", 120000)}
    print(f"plan (batch v2): {len(steps)} steps", flush=True)
    t0 = time.time()
    try:
        env, via = send3(p, "batch", args, on_event=_print_event3,
                         timeout=timeout_for("batch", args),
                         use_ws=not no_ws_forced(a), use_bin=not no_bin_forced(a),
                         cancel_flag=cancel_flag)
    finally:
        signal.signal(signal.SIGINT, old)
    elapsed_ms = int((time.time() - t0) * 1000)
    _report_program(env, steps, via, elapsed_ms, label="plan")
    return env["data"]


# ---- skill

def cmd_skill_list(a):
    p = load3(a.relay)
    data, _via = call_or_raise(p, "skill_list", {"v": 3}, a)
    skills = data.get("skills") or []
    if not skills:
        print("(no skills yet)")
    for s in skills:
        print(f"{s.get('id')} {s.get('name')!r} pkg={s.get('pkg')} "
              f"success={s.get('success')} fail={s.get('fail')} degraded={s.get('degraded')}")
    return data


def _resolve_skill_id(p, a, id_or_name):
    if id_or_name.startswith("sk-"):
        return id_or_name
    data, _via = call_or_raise(p, "skill_list", {"v": 3}, a)
    for s in data.get("skills") or []:
        if s.get("name") == id_or_name:
            return s["id"]
    raise rb.RBError(f"skill_not_found: skill {id_or_name!r} not found",
                     code="skill_not_found", exit_code=2)


def cmd_skill_show(a):
    p = load3(a.relay)
    sid = _resolve_skill_id(p, a, a.id)
    data, _via = call_or_raise(p, "skill_get", {"v": 3, "id": sid}, a)
    print(json.dumps(data.get("skill") or data, indent=2, ensure_ascii=False))
    return data


def cmd_skill_delete(a):
    p = load3(a.relay)
    sid = _resolve_skill_id(p, a, a.id)
    data, _via = call_or_raise(p, "skill_delete", {"v": 3, "id": sid}, a)
    print(f"skill {sid} deleted")
    return data


def cmd_skill_compile(a):
    p = load3(a.relay)
    if a.last:
        data, _via = call_or_raise(p, "trajectory_last", {"v": 3}, a)
        traj = data.get("trajectory") or data
    else:
        with open(a.from_file, encoding="utf-8") as f:
            traj = json.load(f)
    param_map = {}
    for item in a.param or []:
        idx_s, _, pname = item.partition(":")
        if not pname:
            raise rb.RBError(f"--param must be in index:name form: {item!r}")
        param_map[int(idx_s)] = pname
    skill = build_skill(traj, a.name, param_map)
    data, _via = call_or_raise(p, "skill_put", {"v": 3, "skill": skill}, a)
    print(f"skill saved: id={data.get('id')} name={a.name!r} "
          f"steps={len(skill['steps'])} params={[x['name'] for x in skill['params']]}")
    return data


def cmd_skill_replay(a):
    p = load3(a.relay)
    sid = _resolve_skill_id(p, a, a.id)
    rargs = parse_kv(a.arg or [])
    t0 = time.time()
    env, via = send3(p, "skill_replay", {"v": 3, "id": sid, "args": rargs},
                     on_event=_print_event3, use_ws=not no_ws_forced(a),
                     use_bin=not no_bin_forced(a))
    elapsed_ms = int((time.time() - t0) * 1000)
    data = env["data"]
    print(f"(via {via}, total {elapsed_ms}ms, gate={data.get('gate')})")
    for s in data.get("steps") or []:
        mark = "ok " if s.get("ok") else "FAILED"
        note = f" — {s['note']}" if s.get("note") else ""
        print(f"  [{s.get('i')}] {s.get('do')} {mark} {s.get('ms')}ms{note}")
    if env["ok"]:
        print(f"skill replay PASSED: {sid} success={data.get('success')}")
        return data
    err = env["error"]
    code = err.get("code", "internal")
    print(f"skill replay FAILED: {code} {err.get('msg', '')}".rstrip())
    if data.get("delta"):
        print_delta3(data["delta"])
    e = rb.RBError(f"{code}: {err.get('msg', '')}".strip(": "), code=code, exit_code=2)
    e.data = data
    e.already_printed = True
    raise e


# ---- shortcut / binder / ocr / template / shot

def cmd_shortcut(a):
    p = load3(a.relay)
    args = {"v": 3, "name": a.name}
    args.update(parse_kv(a.kv))
    data, _via = call_or_raise(p, "shortcut", args, a)
    print(f"shortcut {a.name} ok opened={data.get('opened')} pkg={data.get('pkg')}")
    extra = {k: v for k, v in data.items() if k not in ("opened", "pkg")}
    if extra:
        print(json.dumps(extra, ensure_ascii=False))
    return data


def cmd_binder(a):
    p = load3(a.relay)
    args = {"v": 3, "recipe": a.recipe}
    args.update(parse_kv(a.kv))
    data, _via = call_or_raise(p, "binder", args, a)
    print(f"binder {a.recipe} ok uid={data.get('uid')} exit={data.get('exit')}")
    if data.get("stdout"):
        print(data["stdout"], end="" if data["stdout"].endswith("\n") else "\n")
    if data.get("text") is not None:
        print(f"clipboard: {data['text']!r}")
    return data


def cmd_ocr(a):
    p = load3(a.relay)
    args = {"v": 3, "bulk": True}
    if a.crop:
        args.update(parse_crop(a.crop))
    data, via = call_or_raise(p, "ocr", args, a)
    print(f"(via {via}, bulk={data.get('via', 'bulk')})")
    for line in data.get("lines") or []:
        print(f"{line.get('b')} {line.get('t')!r}")
    print(f"({len(data.get('lines') or [])} lines, ms={data.get('ms')}, region={data.get('region')})")
    return data


def cmd_template(a):
    p = load3(a.relay)
    with open(a.file, "rb") as f:
        raw = f.read()
    args = {"v": 3, "tpl_b64": base64.b64encode(raw).decode()}
    if a.region:
        args.update(parse_crop(a.region))
    data, _via = call_or_raise(p, "template", args, a)
    print(f"template found={data.get('found')} score={data.get('score')} b={data.get('b')}")
    return data


def cmd_shot(a):
    p = load3(a.relay)
    args = {"bulk": True}
    if a.crop:
        args.update({"mode": "crop"})
        args.update(parse_crop(a.crop))
    elif a.crop_ref:
        args.update({"mode": "crop", "ref": a.crop_ref})
    elif a.small:
        args.update({"mode": "small"})
    else:
        args.update({"mode": "full", "max_w": a.max_w})
    data, via = call_or_raise(p, "screenshot", args, a)
    raw = rb.b64d(data["b64"])
    os.makedirs(rb.SHOTS_DIR, exist_ok=True)
    path = a.file or os.path.join(rb.SHOTS_DIR, time.strftime("%Y%m%d-%H%M%S") + ".jpg")
    with open(path, "wb") as f:
        f.write(raw)
    print(path)
    print(f"({data.get('w')}x{data.get('h')} {data.get('fmt')}, {len(raw)} byte, via {via})")
    return data


def cmd_watch(a):
    p = load3(a.relay)
    if no_ws_forced(a):
        raise rb.RBError("watch requires WebSocket (RB_NO_WS/--no-ws is active)")

    async def run():
        # Raw socket (no WSClient3 recv loop) so frames are not
        # consumed by two readers.
        use_bin = not no_bin_forced(a)
        ws_c = await _ws_connect(p, "control", use_bin)
        ws_b = None
        try:
            ws_b = await _ws_connect(p, "bulk", use_bin)
        except Exception:
            ws_b = None
        print("watch: WS control+bulk connected; Ctrl-C to stop", flush=True)

        async def show(ws, chan):
            async for raw in ws:
                try:
                    frame = cbor_min.decode_envelope(bytes(raw)) \
                        if isinstance(raw, (bytes, bytearray)) else json.loads(raw)
                except Exception:
                    print(f"[{chan}] unknown frame: {str(raw)[:200]}", flush=True)
                    continue
                kind = frame.get("kind")
                if kind == "hello":
                    print(f"[{chan}] hello pending={frame.get('pending')}", flush=True)
                elif kind in ("result", "event", "bulk"):
                    try:
                        plain = _decrypt_frame(p["enc_key"], frame)
                    except Exception as e:
                        print(f"[{chan}] {kind} cmd_id={frame.get('cmd_id')} "
                              f"(decryption failed: {e})", flush=True)
                        continue
                    print(f"[{chan}] {kind} cmd_id={frame.get('cmd_id')}: "
                          f"{json.dumps(plain, ensure_ascii=False)[:1000]}", flush=True)
                else:
                    print(f"[{chan}] frame kind={kind}", flush=True)

        try:
            await asyncio.gather(show(ws_c, "control"),
                                 show(ws_b, "bulk") if ws_b
                                 else asyncio.sleep(3600))
        finally:
            for ws in (ws_c, ws_b):
                if ws is not None:
                    try:
                        await ws.close()
                    except Exception:
                        pass

    try:
        asyncio.run(run())
    except (KeyboardInterrupt, asyncio.CancelledError):
        print("watch stopped")


# ---- passthrough v1

def _pass(cmd_type, build_args, fmt=None):
    def fn(a):
        p = load3(a.relay)
        data, _via = call_or_raise(p, cmd_type, build_args(a), a)
        if fmt:
            fmt(a, data)
        return data
    return fn


def _fmt_screen(a, data):
    print(f"package={data.get('package')} activity={data.get('activity')}")
    nodes = data.get("nodes") or []
    shown = 0
    for n in nodes:
        if rb.node_visible(n):
            print(rb.fmt_node(n))
            shown += 1
    print(f"({shown} nodes shown of {len(nodes)} node)")


def _fmt_shell(a, data):
    print(f"uid={data.get('uid')} exit={data.get('exit')} "
          f"timedOut={data.get('timedOut')} truncated={data.get('truncated')}")
    if data.get("stdout"):
        print(data["stdout"], end="" if data["stdout"].endswith("\n") else "\n")
    if data.get("stderr"):
        print("--- stderr ---", file=sys.stderr)
        print(data["stderr"], file=sys.stderr,
              end="" if data["stderr"].endswith("\n") else "\n")


def main(argv=None):
    ap = argparse.ArgumentParser(prog="rb3",
                                 description="RekanBridge CLI v3 (dual-channel WS + CBOR + APAC)")
    ap.add_argument("--relay", default=None, help="override relay URL")
    ap.add_argument("--no-ws", action="store_true", help="force HTTP v1 transport")
    ap.add_argument("--no-bin", action="store_true", help="force JSON text frames")
    sub = ap.add_subparsers(dest="cmd", required=True)

    s = sub.add_parser("pair", help="save the RB1 pairing code from the phone")
    s.add_argument("code")
    s.add_argument("--relay", default=None)
    s.set_defaults(fn=cmd_pair)

    s = sub.add_parser("status", help="relay status + phone status")
    s.set_defaults(fn=cmd_status)

    s = sub.add_parser("snap", help="v3 refs + sid/fp + action table")
    s.add_argument("--full", action="store_true")
    s.set_defaults(fn=cmd_snap)

    s = sub.add_parser("act", help="execute a verb on an action id/ref/sid")
    s.add_argument("id")
    s.add_argument("verb", nargs="?", default="tap",
                   choices=["tap", "long", "set_text", "scroll", "focus",
                            "check", "set_range"])
    s.add_argument("value", nargs="?", default=None,
                   help="value for the set_range verb (number)")
    s.add_argument("--text", default=None)
    s.set_defaults(fn=cmd_act)

    s = sub.add_parser("tap-ref", help="tap an element by ref (e.g. e7)")
    s.add_argument("ref")
    s.set_defaults(fn=cmd_tap_ref)

    s = sub.add_parser("program", help="run a guarded JSON program")
    s.add_argument("file")
    s.add_argument("--prefetch", action="store_true")
    s.add_argument("--save-trajectory", default=None)
    s.set_defaults(fn=cmd_program)

    s = sub.add_parser("plan", help="run a v2 JSON batch (compatibility)")
    s.add_argument("file", nargs="?", default="-")
    s.set_defaults(fn=cmd_plan)

    s = sub.add_parser("skill", help="skill: list|show|compile|replay|delete")
    sk = s.add_subparsers(dest="skill_cmd", required=True)
    ss = sk.add_parser("list")
    ss.set_defaults(fn=cmd_skill_list)
    ss = sk.add_parser("show")
    ss.add_argument("id")
    ss.set_defaults(fn=cmd_skill_show)
    ss = sk.add_parser("delete")
    ss.add_argument("id")
    ss.set_defaults(fn=cmd_skill_delete)
    ss = sk.add_parser("compile")
    ss.add_argument("--name", required=True)
    ss.add_argument("--from", dest="from_file", default=None)
    ss.add_argument("--last", action="store_true")
    ss.add_argument("--param", action="append", default=[])
    ss.set_defaults(fn=cmd_skill_compile)
    ss = sk.add_parser("replay")
    ss.add_argument("id")
    ss.add_argument("--arg", action="append", default=[])
    ss.set_defaults(fn=cmd_skill_replay)

    s = sub.add_parser("shortcut", help="intent shortcut (fixed phone registry)")
    s.add_argument("name")
    s.add_argument("kv", nargs="*")
    s.set_defaults(fn=cmd_shortcut)

    s = sub.add_parser("binder", help="binder recipe via the shell gate")
    s.add_argument("recipe")
    s.add_argument("kv", nargs="*")
    s.set_defaults(fn=cmd_binder)

    s = sub.add_parser("ocr", help="OCR screen/region (bulk result)")
    s.add_argument("--crop", default=None, help="x,y,w,h")
    s.set_defaults(fn=cmd_ocr)

    s = sub.add_parser("template", help="find an image template on screen")
    s.add_argument("file")
    s.add_argument("--region", default=None, help="x,y,w,h")
    s.set_defaults(fn=cmd_template)

    s = sub.add_parser("shot", help="screenshot (full/small/crop/crop-ref)")
    s.add_argument("file", nargs="?", default=None)
    s.add_argument("--max-w", type=int, default=720)
    s.add_argument("--small", action="store_true")
    s.add_argument("--crop", default=None, help="x,y,w,h")
    s.add_argument("--crop-ref", default=None)
    s.set_defaults(fn=cmd_shot)

    s = sub.add_parser("watch", help="show WS control+bulk frames (debug)")
    s.set_defaults(fn=cmd_watch)

    s = sub.add_parser("screen", help="compact screen tree (v1)")
    s.add_argument("--max-nodes", type=int, default=None)
    s.set_defaults(fn=_pass("screen_tree",
                            lambda a: ({"max_nodes": a.max_nodes} if a.max_nodes else {}),
                            _fmt_screen))
    s = sub.add_parser("tap", help="tap coordinates")
    s.add_argument("x", type=int)
    s.add_argument("y", type=int)
    s.set_defaults(fn=_pass("tap", lambda a: {"x": a.x, "y": a.y},
                            lambda a, d: print(f"tap ({a.x},{a.y}) ok")))
    s = sub.add_parser("tap-text", help="tap a node by text/desc/id")
    s.add_argument("text", nargs="?", default=None)
    s.add_argument("--desc", default=None)
    s.add_argument("--id", default=None)
    s.add_argument("--nth", type=int, default=None)
    s.set_defaults(fn=_pass("tap_node",
                            lambda a: {k: v for k, v in
                                       (("text", a.text), ("desc", a.desc),
                                        ("id", a.id), ("nth", a.nth)) if v is not None},
                            lambda a, d: print("tap_node ok" + (
                                f": {rb.fmt_node(d['node'])}" if d.get("node") else ""))))
    s = sub.add_parser("long", help="long-press coordinates")
    s.add_argument("x", type=int)
    s.add_argument("y", type=int)
    s.set_defaults(fn=_pass("long_press", lambda a: {"x": a.x, "y": a.y},
                            lambda a, d: print(f"long_press ({a.x},{a.y}) ok")))
    s = sub.add_parser("swipe", help="swipe")
    s.add_argument("x1", type=int)
    s.add_argument("y1", type=int)
    s.add_argument("x2", type=int)
    s.add_argument("y2", type=int)
    s.add_argument("--dur", type=int, default=None)
    s.set_defaults(fn=_pass("swipe",
                            lambda a: {k: v for k, v in
                                       (("x1", a.x1), ("y1", a.y1), ("x2", a.x2),
                                        ("y2", a.y2), ("dur_ms", a.dur)) if v is not None},
                            lambda a, d: print("swipe ok")))
    s = sub.add_parser("text", help="type text into a field")
    s.add_argument("text")
    s.add_argument("--text-hint", default=None)
    s.add_argument("--desc-hint", default=None)
    s.add_argument("--id-hint", default=None)
    s.set_defaults(fn=_pass("set_text",
                            lambda a: {k: v for k, v in
                                       (("text", a.text), ("text_hint", a.text_hint),
                                        ("desc_hint", a.desc_hint),
                                        ("id_hint", a.id_hint)) if v is not None},
                            lambda a, d: print(f"set_text ok (mode={d.get('mode')})")))
    s = sub.add_parser("key", help="system button")
    s.add_argument("action",
                   choices=["back", "home", "recents", "notifications", "quick_settings"])
    s.set_defaults(fn=_pass("key", lambda a: {"action": a.action},
                            lambda a, d: print(f"key {a.action} ok")))
    s = sub.add_parser("open", help="open an app by package")
    s.add_argument("pkg")
    s.set_defaults(fn=_pass("open_app", lambda a: {"pkg": a.pkg},
                            lambda a, d: print(f"open_app {a.pkg} ok")))
    s = sub.add_parser("wait-text", help="wait for text to appear on screen")
    s.add_argument("text")
    s.add_argument("--timeout", type=float, default=15)
    s.set_defaults(fn=_pass("wait_text",
                            lambda a: {"text": a.text,
                                       "timeout_ms": int(a.timeout * 1000)},
                            lambda a, d: print(f"found: {rb.fmt_node(d['node']) if d.get('node') else a.text}")))
    s = sub.add_parser("shell", help="privileged shell command via Shizuku (confirmed on the phone)")
    s.add_argument("command")
    s.add_argument("--timeout", type=int, default=30)
    s.set_defaults(fn=_pass("shell",
                            lambda a: {"cmd": a.command, "timeout_s": a.timeout},
                            _fmt_shell))
    s = sub.add_parser("shell-shot", help="screenshot via screencap shell")
    s.add_argument("file", nargs="?", default=None)
    s.add_argument("--max-w", type=int, default=720)
    s.set_defaults(fn=_pass("shell_shot", lambda a: {"max_w": a.max_w},
                            lambda a, d: print(f"shell_shot ok ({d.get('w')}x{d.get('h')})")))
    s = sub.add_parser("shell-dump", help="UI hierarchy via uiautomator dump")
    s.set_defaults(fn=_pass("shell_dump", lambda a: {},
                            lambda a, d: print((d.get("xml") or "")[:20000])))
    s = sub.add_parser("shell-tap", help="tap via input shell")
    s.add_argument("x", type=int)
    s.add_argument("y", type=int)
    s.set_defaults(fn=_pass("shell_tap", lambda a: {"x": a.x, "y": a.y},
                            lambda a, d: print(f"shell_tap ({a.x},{a.y}) ok")))
    s = sub.add_parser("shell-swipe", help="swipe via shell input")
    s.add_argument("x1", type=int)
    s.add_argument("y1", type=int)
    s.add_argument("x2", type=int)
    s.add_argument("y2", type=int)
    s.add_argument("--dur", type=int, default=None)
    s.set_defaults(fn=_pass("shell_swipe",
                            lambda a: {k: v for k, v in
                                       (("x1", a.x1), ("y1", a.y1), ("x2", a.x2),
                                        ("y2", a.y2), ("dur_ms", a.dur)) if v is not None},
                            lambda a, d: print("shell_swipe ok")))
    s = sub.add_parser("shell-key", help="button via shell input keyevent")
    s.add_argument("action",
                   choices=["back", "home", "recents", "enter", "delete", "power"])
    s.set_defaults(fn=_pass("shell_key", lambda a: {"action": a.action},
                            lambda a, d: print(f"shell_key {a.action} ok")))

    a = ap.parse_args(argv)
    try:
        a.fn(a)
    except rb.RBError as e:
        if not getattr(e, "already_printed", False):
            print(f"ERROR {e}", file=sys.stderr)
        sys.exit(e.exit_code)
    except TransportError as e:
        print(f"ERROR transport: {e}", file=sys.stderr)
        sys.exit(1)
    except KeyboardInterrupt:
        sys.exit(130)


if __name__ == "__main__":
    main()
