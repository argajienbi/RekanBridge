#!/usr/bin/env python3
"""RekanBridge CLI v2 — WebSocket transport primary, automatic HTTP v1 fallback.

Contract: ../docs/PROTOCOL-V2.md (§1 WS, §2 refs/delta, §3 batch, §6 CLI).
Reuses crypto/pairing/HTTP from rb.py; the old rb behavior is unchanged.

Transport:
- WS: GET /v1/ws?device_id=..&role=cli, X-RB-Auth/X-RB-Ts auth same as
  HTTP. JSON text frames {kind, cmd_id, iv, ct}; batch step events arrive
  live. Hello {kind:"hello",pending:N} after connect.
- If WS fails (connect/handshake/drop before a result), automatic fallback
  to HTTP v1 (POST /v1/cmd + long-poll GET /v1/result). Plans still run
  without live events. RB_NO_WS=1 or --no-ws forces the HTTP path (fallback testing).

Exit codes: 0 success; 2 error from the phone / batch failed; 1 local/transport error;
130 Ctrl-C with no batch running.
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

RESULT_WAIT_S = 330  # batch max_ms 300 s + confirmation margin
WS_CONNECT_TIMEOUT_S = 15


# --------------------------------------------------------------- transport

class TransportError(Exception):
    pass


def ws_url(p, role="cli"):
    base = p["relay_url"]
    if base.startswith("https://"):
        base = "wss://" + base[len("https://"):]
    elif base.startswith("http://"):
        base = "ws://" + base[len("http://"):]
    q = urllib.parse.urlencode({"device_id": p["device_id"], "role": role})
    return f"{base}/v1/ws?{q}"


def ws_headers(p):
    h = {"User-Agent": "RekanBridge/1.0"}
    h.update(rb.auth_headers(p["verifier"], p["device_id"]))
    return h


def _envelope(plain: dict) -> dict:
    """Phone result -> {ok, data, error} (data is kept even when ok=false,
    e.g. a failed batch result carrying steps/delta/crop)."""
    return {
        "ok": bool(plain.get("ok")),
        "data": plain.get("data") or {},
        "error": plain.get("error") or {},
        "id": plain.get("id"),
    }


async def _ws_connect(p):
    import websockets

    ws = await asyncio.wait_for(
        websockets.connect(
            ws_url(p),
            additional_headers=ws_headers(p),
            max_size=2_000_000,
            ping_interval=25,
            ping_timeout=20,
        ),
        timeout=WS_CONNECT_TIMEOUT_S,
    )
    # First frame: hello {pending:N} (best-effort; do not fail if
    # the relay sends another frame first — handle it in the receive loop).
    return ws


class WSClient:
    """One cli WS connection: send cmd, receive result/event per cmd_id."""

    def __init__(self, p):
        self.p = p
        self.ws = None
        self.hello = None
        self._results = {}   # cmd_id -> asyncio.Future[envelope]
        self._event_cb = {}  # cmd_id -> callable(plain_event)
        self._recv_task = None
        self._closed = False

    async def connect(self):
        self.ws = await _ws_connect(self.p)
        self._recv_task = asyncio.ensure_future(self._recv_loop())
        # Wait briefly for hello (the relay sends it after connect).
        for _ in range(50):
            if self.hello is not None or self._closed:
                break
            await asyncio.sleep(0.1)
        return self

    async def _recv_loop(self):
        try:
            async for raw in self.ws:
                try:
                    frame = json.loads(raw)
                except Exception:
                    continue
                kind = frame.get("kind")
                if kind == "hello":
                    self.hello = frame
                    continue
                cmd_id = frame.get("cmd_id")
                if kind == "event":
                    cb = self._event_cb.get(cmd_id)
                    if cb is not None:
                        try:
                            plain = rb.decrypt_payload(self.p["enc_key"], frame)
                        except Exception:
                            continue
                        cb(plain)
                elif kind == "result":
                    fut = self._results.get(cmd_id)
                    if fut is not None and not fut.done():
                        try:
                            plain = rb.decrypt_payload(self.p["enc_key"], frame)
                            fut.set_result(_envelope(plain))
                        except Exception as e:
                            fut.set_exception(
                                TransportError(f"cannot decrypt result: {e}"))
        except Exception:
            pass
        finally:
            self._closed = True
            for fut in self._results.values():
                if not fut.done():
                    fut.set_exception(TransportError("WS connection dropped"))

    async def send_cmd(self, cmd_id, payload):
        wire = rb.encrypt_payload(self.p["enc_key"], payload)
        frame = {"kind": "cmd", "cmd_id": cmd_id, "iv": wire["iv"], "ct": wire["ct"]}
        await self.ws.send(json.dumps(frame))

    async def _http_result_once(self, cmd_id):
        """Check for a stored result at the relay via HTTP (WS fallback)."""
        def fetch():
            q = urllib.parse.urlencode(
                {"device_id": self.p["device_id"], "cmd_id": cmd_id})
            status, body = rb.http_json(
                "GET", f"{self.p['relay_url']}/v1/result?{q}",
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
                   timeout=RESULT_WAIT_S, cancel_event=None):
        """Send a command, wait for the result. cancel_event (asyncio.Event): if
        set while waiting, send batch_cancel {target_id: cmd_id} once, then
        keep waiting for the final batch result. The stored relay result is
        also checked via HTTP every ~5 s (resend dedup & reconnect)."""
        cmd_id = cmd_id or uuid.uuid4().hex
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
                                    "type": "batch_cancel", "args": {"target_id": cmd_id}}
                        cfut = asyncio.get_event_loop().create_future()
                        self._results[cancel_id] = cfut
                        try:
                            await self.send_cmd(cancel_id, cpayload)
                        except Exception:
                            pass
                    if time.time() >= deadline:
                        raise TransportError(f"timeout {timeout} s waiting for a WS result")
        finally:
            self._results.pop(cmd_id, None)
            self._event_cb.pop(cmd_id, None)

    async def close(self):
        if self.ws is not None:
            try:
                await self.ws.close()
            except Exception:
                pass
        if self._recv_task is not None:
            self._recv_task.cancel()


def http_call(p, cmd_type, args, cmd_id=None, timeout=RESULT_WAIT_S,
              cancel_check=None):
    """HTTP v1 path: POST /v1/cmd + long-poll for the result. Returns the envelope.
    cancel_check(): callable -> bool; if True while waiting, POST
    batch_cancel once, then keep waiting for the final result."""
    cmd_id = cmd_id or uuid.uuid4().hex
    payload = {"id": cmd_id, "ts": int(time.time()), "type": cmd_type, "args": args}
    rb._post_cmd(p, cmd_id, payload)
    deadline = time.time() + timeout
    next_repost = time.time() + 20
    cancel_sent = False
    q = urllib.parse.urlencode({"device_id": p["device_id"], "cmd_id": cmd_id})
    while time.time() < deadline:
        if cancel_check is not None and cancel_check() and not cancel_sent:
            cancel_sent = True
            cid = uuid.uuid4().hex
            try:
                rb._post_cmd(p, cid, {"id": cid, "ts": int(time.time()),
                                      "type": "batch_cancel",
                                      "args": {"target_id": cmd_id}})
            except rb.RBError:
                pass
        if time.time() >= next_repost:
            try:
                rb._post_cmd(p, cmd_id, payload)
                next_repost = time.time() + 20
            except rb.RBError:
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
    raise TransportError(f"timeout {timeout} s waiting for an HTTP result")


def no_ws_forced(a=None):
    if os.environ.get("RB_NO_WS") == "1":
        return True
    return bool(getattr(a, "no_ws", False))


def send2(p, cmd_type, args, cmd_id=None, on_event=None, timeout=RESULT_WAIT_S,
          use_ws=True, cancel_flag=None):
    """Send a command via WS (primary) or HTTP. Returns (envelope, via).
    cancel_flag: dict {"cancel": bool} that a SIGINT handler can set."""
    if use_ws:
        try:
            return asyncio.run(_ws_call(p, cmd_type, args, cmd_id, on_event,
                                        timeout, cancel_flag)), "ws"
        except Exception as e:
            # HTTP fallback: only when the command may not have been sent/answered.
            # If WS drops mid-batch, the result stays stored at the relay
            # (120 s TTL) and can be fetched via HTTP with the same cmd_id.
            print(f"(WS failed: {e}; fallback HTTP)", file=sys.stderr)
            cmd_id = cmd_id or uuid.uuid4().hex
            # First try fetching a possibly existing result via the full HTTP path
            # (re-POSTing the same cmd_id is safe: at-most-once dedup).
            return http_call(p, cmd_type, args, cmd_id=cmd_id, timeout=timeout,
                             cancel_check=(lambda: bool(cancel_flag and cancel_flag.get("cancel")))), "http-fallback"
    return http_call(p, cmd_type, args, cmd_id=cmd_id, timeout=timeout,
                     cancel_check=(lambda: bool(cancel_flag and cancel_flag.get("cancel")))), "http"


async def _ws_call(p, cmd_type, args, cmd_id, on_event, timeout, cancel_flag):
    client = await WSClient(p).connect()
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


def call_or_raise(p, cmd_type, args, a=None, timeout=RESULT_WAIT_S):
    """send2 + raise RBError exit 2 if the phone returns an error."""
    env, via = send2(p, cmd_type, args, timeout=timeout,
                     use_ws=not no_ws_forced(a))
    if not env["ok"]:
        err = env["error"]
        e = rb.RBError(f"{err.get('code', 'internal')}: {err.get('msg', '')}".strip(": "),
                       code=err.get("code", "internal"), exit_code=2)
        e.data = env["data"]
        raise e
    return env["data"], via


# --------------------------------------------------------------- display

def fmt_ref(r):
    label = r.get("t") or r.get("d") or ""
    extra = ""
    if r.get("t") and r.get("d"):
        extra = f" desc={r['d']!r}"
    b = r.get("b") or [0, 0, 0, 0]
    return (f"{r.get('r')} {r.get('k')} {label!r}{extra} id={r.get('id') or '-'} "
            f"b={b} {r.get('f') or ''}").rstrip()


def print_snap(data):
    print(f"package={data.get('package')} seq={data.get('seq')}")
    refs = data.get("refs") or []
    delta = data.get("delta") or {}
    add = delta.get("add") or []
    mod = delta.get("mod") or []
    dele = delta.get("del") or []
    if refs:
        for r in refs:
            print(fmt_ref(r))
        print(f"({len(refs)} refs)")
    if add or mod or dele:
        for r in add:
            print(f"+ {fmt_ref(r)}")
        for r in mod:
            print(f"~ {fmt_ref(r)}")
        for r in dele:
            print(f"- {r}")
        print(f"(delta: +{len(add)} -{len(dele)} ~{len(mod)})")
    elif not refs:
        print("(empty delta: screen unchanged)")


def print_delta_summary(delta):
    delta = delta or {}
    add, mod, dele = delta.get("add") or [], delta.get("mod") or [], delta.get("del") or []
    print(f"final delta: +{len(add)} -{len(dele)} ~{len(mod)}")
    for r in add:
        print(f"+ {fmt_ref(r)}")
    for r in mod:
        print(f"~ {fmt_ref(r)}")
    for r in dele:
        print(f"- {r}")


def save_shot_b64(b64s, suffix=""):
    raw = rb.b64d(b64s)
    os.makedirs(rb.SHOTS_DIR, exist_ok=True)
    path = os.path.join(
        rb.SHOTS_DIR, time.strftime("%Y%m%d-%H%M%S") + suffix + ".jpg")
    with open(path, "wb") as f:
        f.write(raw)
    return path, len(raw)


# --------------------------------------------------------------- commands

def cmd_pair(a):
    rb.cmd_pair(a)


def cmd_status(a):
    p = rb.load_pairing(a.relay)
    relay = rb.relay_status(p)
    print(f"relay: paired={relay.get('paired')} last_seen={relay.get('last_seen')} "
          f"pending_cmds={relay.get('pending_cmds')}")
    data, via = call_or_raise(p, "status", {}, a)
    print(f"(via {via})")
    print(json.dumps(data, indent=2, ensure_ascii=False))
    return data


def cmd_snap(a):
    p = rb.load_pairing(a.relay)
    args = {"full": True} if a.full else {}
    data, via = call_or_raise(p, "snap", args, a)
    print(f"(via {via})")
    print_snap(data)
    return data


def cmd_tap_ref(a):
    p = rb.load_pairing(a.relay)
    try:
        data, _via = call_or_raise(p, "tap_ref", {"ref": a.ref}, a)
    except rb.RBError as e:
        data = getattr(e, "data", {}) or {}
        if data.get("delta"):
            print("fresh delta from the phone:")
            print_delta_summary(data["delta"])
        raise
    print(f"tap_ref {a.ref} ok")
    if data.get("delta"):
        print_delta_summary(data["delta"])
    return data


def _print_event(ev):
    if ev.get("event") == "step":
        mark = "ok " if ev.get("ok") else "FAILED"
        note = f" — {ev['note']}" if ev.get("note") else ""
        print(f"  [{ev.get('i')}] {ev.get('do')} {mark} {ev.get('ms')}ms{note}",
              flush=True)
    else:
        print(f"  event: {json.dumps(ev, ensure_ascii=False)}", flush=True)


def cmd_plan(a):
    p = rb.load_pairing(a.relay)
    if a.file and a.file != "-":
        with open(a.file, encoding="utf-8") as f:
            spec = json.load(f)
    else:
        spec = json.load(sys.stdin)
    if isinstance(spec, list):
        spec = {"steps": spec}
    steps = spec.get("steps") or []
    if not steps:
        raise rb.RBError("empty plan: no steps")
    args = {"steps": steps,
            "shot_on_fail": spec.get("shot_on_fail", "crop"),
            "max_ms": spec.get("max_ms", 120000)}
    print(f"plan: {len(steps)} steps (shot_on_fail={args['shot_on_fail']}, "
          f"max_ms={args['max_ms']})")

    cancel_flag = {"cancel": False}
    old_handler = signal.getsignal(signal.SIGINT)

    def on_sigint(_sig, _frm):
        if not cancel_flag["cancel"]:
            cancel_flag["cancel"] = True
            print("\nCtrl-C: sending batch_cancel, waiting for the final result...",
                  flush=True)

    signal.signal(signal.SIGINT, on_sigint)
    t0 = time.time()
    try:
        env, via = send2(p, "batch", args, on_event=_print_event,
                         timeout=max(RESULT_WAIT_S, args["max_ms"] / 1000 + 90),
                         use_ws=not no_ws_forced(a), cancel_flag=cancel_flag)
    finally:
        signal.signal(signal.SIGINT, old_handler)
    elapsed_ms = int((time.time() - t0) * 1000)
    data = env["data"]
    print(f"(via {via}, total {elapsed_ms}ms)")

    done_steps = data.get("steps") or []
    if done_steps:
        print("steps:")
        for s in done_steps:
            mark = "ok " if s.get("ok") else "FAILED"
            note = f" — {s['note']}" if s.get("note") else ""
            err = f" [{s['error']}]" if s.get("error") else ""
            print(f"  [{s.get('i')}] {s.get('do')} {mark} {s.get('ms')}ms{note}{err}")
    if data.get("delta"):
        print_delta_summary(data["delta"])
    for i, shot in enumerate(data.get("shots") or []):
        if shot.get("b64"):
            path, n = save_shot_b64(shot["b64"], suffix=f"-plan-shot{i}")
            print(f"step shot {shot.get('i')}: {path} ({n} byte)")

    failed_at = data.get("failed_at")
    batch_ok = env["ok"] and failed_at is None
    if batch_ok:
        print(f"plan PASSED: {len(done_steps)}/{len(steps)} steps")
        return data

    # Batch failed: print the cause, save the crop if any, exit 2.
    err = env["error"]
    code = err.get("code") or data.get("error_code") or "batch_failed"
    msg = err.get("msg") or data.get("error_msg") or ""
    fail_step = None
    if failed_at is not None and 0 <= failed_at < len(steps):
        fail_step = steps[failed_at]
    print(f"plan FAILED at step {failed_at}: {code} {msg}".rstrip())
    if fail_step:
        print(f"  failed step: {json.dumps(fail_step, ensure_ascii=False)}")
    crop = data.get("crop") or {}
    if crop.get("b64"):
        path, n = save_shot_b64(crop["b64"], suffix="-plan-fail-crop")
        print(f"failure crop: {path} ({crop.get('w')}x{crop.get('h')}, {n} byte)")
    elif data.get("shot", {}).get("b64"):
        path, n = save_shot_b64(data["shot"]["b64"], suffix="-plan-fail")
        print(f"failure screenshot: {path} ({n} byte)")
    e = rb.RBError(f"{code}: {msg}".strip(": "), code=code, exit_code=2)
    e.data = data
    e.already_printed = True
    raise e


def cmd_watch(a):
    p = rb.load_pairing(a.relay)
    if no_ws_forced(a):
        raise rb.RBError("watch requires WebSocket (RB_NO_WS/--no-ws is active)")

    # Watch runs directly on raw WS so every frame shows as-is.
    async def run2():
        import websockets

        ws = await _ws_connect(p)
        print("watch: WS connected; Ctrl-C to stop", flush=True)
        try:
            async for raw in ws:
                try:
                    frame = json.loads(raw)
                except Exception:
                    print(f"unknown frame: {raw[:200]}", flush=True)
                    continue
                kind = frame.get("kind")
                if kind == "hello":
                    print(f"hello pending={frame.get('pending')}", flush=True)
                elif kind in ("result", "event"):
                    try:
                        plain = rb.decrypt_payload(p["enc_key"], frame)
                    except Exception as e:
                        print(f"{kind} cmd_id={frame.get('cmd_id')} "
                              f"(decryption failed: {e})", flush=True)
                        continue
                    print(f"{kind} cmd_id={frame.get('cmd_id')}: "
                          f"{json.dumps(plain, ensure_ascii=False)[:1000]}",
                          flush=True)
                else:
                    print(f"frame: {raw[:300]}", flush=True)
        finally:
            await ws.close()

    try:
        asyncio.run(run2())
    except KeyboardInterrupt:
        print("watch stopped")


def cmd_shot(a):
    p = rb.load_pairing(a.relay)
    args = {}
    if a.crop_ref:
        args = {"mode": "crop", "ref": a.crop_ref}
    elif a.small:
        args = {"mode": "small"}
    else:
        args = {"mode": "full", "max_w": a.max_w}
    data, via = call_or_raise(p, "screenshot", args, a)
    raw = rb.b64d(data["b64"])
    os.makedirs(rb.SHOTS_DIR, exist_ok=True)
    path = a.file or os.path.join(
        rb.SHOTS_DIR, time.strftime("%Y%m%d-%H%M%S") + ".jpg")
    with open(path, "wb") as f:
        f.write(raw)
    print(path)
    print(f"({data.get('w')}x{data.get('h')} {data.get('fmt')}, {len(raw)} byte, via {via})")
    return data


# ---- v1 verb passthrough (v2 transport, same output format as rb)

def _pass(cmd_type, build_args, fmt=None):
    def fn(a):
        p = rb.load_pairing(a.relay)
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


def _fmt_tap_text(a, data):
    node = data.get("node")
    print("tap_node ok" + (f": {rb.fmt_node(node)}" if node else ""))


def _fmt_shell(a, data):
    print(f"uid={data.get('uid')} exit={data.get('exit')} "
          f"timedOut={data.get('timedOut')} truncated={data.get('truncated')}")
    if data.get("stdout"):
        print(data["stdout"], end="" if data["stdout"].endswith("\n") else "\n")
    if data.get("stderr"):
        print("--- stderr ---", file=sys.stderr)
        print(data["stderr"], file=sys.stderr,
              end="" if data["stderr"].endswith("\n") else "\n")


def _fmt_shell_shot(a, data):
    raw = rb.b64d(data["b64"])
    os.makedirs(rb.SHOTS_DIR, exist_ok=True)
    path = a.file or os.path.join(
        rb.SHOTS_DIR, time.strftime("%Y%m%d-%H%M%S") + "-shell.jpg")
    with open(path, "wb") as f:
        f.write(raw)
    print(path)
    print(f"({data.get('w')}x{data.get('h')} {data.get('fmt')}, {len(raw)} byte, via screencap shell)")


def _fmt_shell_dump(a, data):
    xml = data.get("xml") or ""
    print(xml[:20000])
    print(f"({len(xml)} chars of uiautomator XML)")


def _fmt_wait_text(a, data):
    node = data.get("node")
    print(f"found: {rb.fmt_node(node) if node else a.text}")


def main(argv=None):
    ap = argparse.ArgumentParser(
        prog="rb2", description="RekanBridge CLI v2 (WS primary, HTTP fallback)")
    ap.add_argument("--relay", default=None, help="override relay URL")
    ap.add_argument("--no-ws", action="store_true",
                    help="force HTTP v1 transport (fallback testing)")
    sub = ap.add_subparsers(dest="cmd", required=True)

    s = sub.add_parser("pair", help="save the RB1 pairing code from the phone")
    s.add_argument("code")
    s.add_argument("--relay", default=None)
    s.set_defaults(fn=cmd_pair)

    s = sub.add_parser("status", help="relay status + phone status")
    s.set_defaults(fn=cmd_status)

    s = sub.add_parser("snap", help="compact screen refs + delta (v2 §2)")
    s.add_argument("--full", action="store_true", help="send all refs")
    s.set_defaults(fn=cmd_snap)

    s = sub.add_parser("tap-ref", help="tap an element by ref (e.g. e7)")
    s.add_argument("ref")
    s.set_defaults(fn=cmd_tap_ref)

    s = sub.add_parser("plan", help="run a JSON batch (file, or - for stdin)")
    s.add_argument("file", nargs="?", default="-")
    s.set_defaults(fn=cmd_plan)

    s = sub.add_parser("watch", help="show incoming WS events/results (debug)")
    s.set_defaults(fn=cmd_watch)

    s = sub.add_parser("shot", help="screenshot (full/small/crop-ref)")
    s.add_argument("file", nargs="?", default=None)
    s.add_argument("--max-w", type=int, default=720)
    s.add_argument("--small", action="store_true", help="mode small (≤480 q60)")
    s.add_argument("--crop-ref", default=None, help="360x360 crop around a ref")
    s.set_defaults(fn=cmd_shot)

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
                            _fmt_tap_text))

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
                            _fmt_wait_text))

    s = sub.add_parser("shell", help="privileged shell command via Shizuku (confirmed on the phone)")
    s.add_argument("command")
    s.add_argument("--timeout", type=int, default=30)
    s.set_defaults(fn=_pass("shell",
                            lambda a: {"cmd": a.command, "timeout_s": a.timeout},
                            _fmt_shell))

    s = sub.add_parser("shell-shot", help="screenshot via screencap shell")
    s.add_argument("file", nargs="?", default=None)
    s.add_argument("--max-w", type=int, default=720)
    s.set_defaults(fn=_pass("shell_shot", lambda a: {"max_w": a.max_w}, _fmt_shell_shot))

    s = sub.add_parser("shell-dump", help="UI hierarchy via uiautomator dump")
    s.set_defaults(fn=_pass("shell_dump", lambda a: {}, _fmt_shell_dump))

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
