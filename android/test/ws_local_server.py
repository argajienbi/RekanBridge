"""Small local WS server mimicking the PROTOCOL-V2 §1 + PROTOCOL-V3 §1 contract.

Phase 1 (v2): upgrade /v1/ws?device_id=..&role=phone, hello, fragmented
cmd, ping->pong, masked text result, clean close.
Phase 2 (v3 binary control): upgrade with chan=control&bin=1&ns=apac,
send the cmd as a BINARY CBOR frame, expect a binary CBOR result
(kind=result) from the client, check the decoded envelope.
Phase 3 (v3 bulk): upgrade chan=bulk&bin=1, expect a binary frame
kind=bulk from the client.
"""
import base64
import hashlib
import socket
import struct
import sys

GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
PORT = 18765

failures = []


def check(name: str, cond: bool):
    print(("PASS  " if cond else "FAIL  ") + name, flush=True)
    if not cond:
        failures.append(name)


def accept_key(key: str) -> str:
    digest = hashlib.sha1((key + GUID).encode("ascii")).digest()
    return base64.b64encode(digest).decode("ascii")


def encode_frame(opcode: int, payload: bytes, fin: bool = True) -> bytes:
    b0 = (0x80 if fin else 0) | opcode
    ln = len(payload)
    if ln < 126:
        header = bytes([b0, ln])
    elif ln <= 0xFFFF:
        header = bytes([b0, 126]) + struct.pack(">H", ln)
    else:
        header = bytes([b0, 127]) + struct.pack(">Q", ln)
    return header + payload


def read_exact(conn: socket.socket, n: int) -> bytes:
    buf = b""
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("connection closed")
        buf += chunk
    return buf


def read_frame(conn: socket.socket):
    b0, b1 = read_exact(conn, 2)
    fin = bool(b0 & 0x80)
    opcode = b0 & 0x0F
    masked = bool(b1 & 0x80)
    ln = b1 & 0x7F
    if ln == 126:
        ln = struct.unpack(">H", read_exact(conn, 2))[0]
    elif ln == 127:
        ln = struct.unpack(">Q", read_exact(conn, 8))[0]
    mask = read_exact(conn, 4) if masked else None
    payload = read_exact(conn, ln) if ln > 0 else b""
    if mask:
        payload = bytes(p ^ mask[i % 4] for i, p in enumerate(payload))
    return fin, opcode, masked, payload


# ---------- CBOR subset (envelope) ----------

def cbor_head(major: int, arg: int) -> bytes:
    mt = major << 5
    if arg < 24:
        return bytes([mt | arg])
    if arg <= 0xFF:
        return bytes([mt | 24, arg])
    if arg <= 0xFFFF:
        return bytes([mt | 25]) + struct.pack(">H", arg)
    return bytes([mt | 26]) + struct.pack(">I", arg)


def cbor_encode(v) -> bytes:
    if v is None:
        return b"\xf6"
    if isinstance(v, bool):
        return b"\xf5" if v else b"\xf4"
    if isinstance(v, bytes):
        return cbor_head(2, len(v)) + v
    if isinstance(v, str):
        b = v.encode("utf-8")
        return cbor_head(3, len(b)) + b
    if isinstance(v, int):
        return cbor_head(0, v) if v >= 0 else cbor_head(1, -1 - v)
    if isinstance(v, list):
        return cbor_head(4, len(v)) + b"".join(cbor_encode(e) for e in v)
    if isinstance(v, dict):
        out = cbor_head(5, len(v))
        for k, val in v.items():
            out += cbor_encode(k) + cbor_encode(val)
        return out
    raise TypeError(type(v))


def cbor_decode(data: bytes, pos: int = 0):
    ib = data[pos]
    pos += 1
    major, info = ib >> 5, ib & 0x1F

    def arg(info, pos):
        if info < 24:
            return info, pos
        if info == 24:
            return data[pos], pos + 1
        if info == 25:
            return struct.unpack(">H", data[pos:pos + 2])[0], pos + 2
        if info == 26:
            return struct.unpack(">I", data[pos:pos + 4])[0], pos + 4
        if info == 27:
            return struct.unpack(">Q", data[pos:pos + 8])[0], pos + 8
        raise ValueError("info")

    if major == 0:
        return arg(info, pos)
    if major == 1:
        v, pos = arg(info, pos)
        return -1 - v, pos
    if major == 2:
        n, pos = arg(info, pos)
        return data[pos:pos + n], pos + n
    if major == 3:
        n, pos = arg(info, pos)
        return data[pos:pos + n].decode("utf-8"), pos + n
    if major == 4:
        n, pos = arg(info, pos)
        out = []
        for _ in range(n):
            v, pos = cbor_decode(data, pos)
            out.append(v)
        return out, pos
    if major == 5:
        n, pos = arg(info, pos)
        out = {}
        for _ in range(n):
            k, pos = cbor_decode(data, pos)
            v, pos = cbor_decode(data, pos)
            out[k] = v
        return out, pos
    if major == 7:
        return {20: False, 21: True, 22: None}[info], pos
    raise ValueError("major")


def handshake(conn: socket.socket):
    data = b""
    while b"\r\n\r\n" not in data:
        chunk = conn.recv(4096)
        if not chunk:
            raise ConnectionError("handshake interrupted")
        data += chunk
    head = data.decode("latin-1")
    lines = head.split("\r\n")
    headers = {}
    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers[k.strip().lower()] = v.strip()
    resp = (
        "HTTP/1.1 101 Switching Protocols\r\n"
        "Upgrade: websocket\r\n"
        "Connection: Upgrade\r\n"
        f"Sec-WebSocket-Accept: {accept_key(headers.get('sec-websocket-key', ''))}\r\n"
        "\r\n"
    )
    conn.sendall(resp.encode("ascii"))
    return lines[0], headers


def phase_v2(conn: socket.socket):
    line, headers = handshake(conn)
    check("v2: request line upgrade /v1/ws role=phone", line.startswith("GET /v1/ws?device_id=testdev&role=phone"))
    check("v2: header Upgrade websocket", headers.get("upgrade") == "websocket")
    check("v2: X-RB-Auth header present", bool(headers.get("x-rb-auth")))
    check("v2: X-RB-Ts header present", bool(headers.get("x-rb-ts")))
    check("v2: Sec-WebSocket-Key present", len(headers.get("sec-websocket-key", "")) > 0)

    conn.sendall(encode_frame(1, b'{"kind":"hello","pending":1}'))

    cmd = b'{"kind":"cmd","cmd_id":"c1","iv":"aXY=","ct":"Y3Q="}'
    conn.sendall(encode_frame(1, cmd[:20], fin=False))
    conn.sendall(encode_frame(0, cmd[20:], fin=True))
    conn.sendall(encode_frame(9, b"srv"))

    got_pong = False
    got_result = None
    got_masked = False
    for _ in range(8):
        fin, opcode, masked, payload = read_frame(conn)
        if opcode == 10:
            got_pong = payload == b"srv"
            got_masked = masked
        elif opcode == 1:
            got_result = payload.decode("utf-8")
            got_masked = masked
        elif opcode == 8:
            break
        if got_pong and got_result is not None:
            break
    check("v2: client pong answers server ping", got_pong)
    check("v2: client frame masked", got_masked)
    check(
        "v2: client result arrives intact",
        got_result == '{"kind":"result","cmd_id":"c1","iv":"aXY=","ct":"Y3Q="}',
    )

    conn.sendall(encode_frame(8, struct.pack(">H", 1000)))
    try:
        fin, opcode, masked, payload = read_frame(conn)
        check("v2: client replies to close", opcode == 8)
    except Exception:
        check("v2: client replies to close", False)


def phase_v3_control(conn: socket.socket):
    line, headers = handshake(conn)
    check("v3: chan=control bin=1 ns=apac", "chan=control" in line and "bin=1" in line and "ns=apac" in line)

    iv = bytes(range(12))
    ct = b"\x01\x02\x03\x04"
    env = cbor_encode({"kind": "cmd", "cmd_id": "c2", "iv": iv, "ct": ct})
    conn.sendall(encode_frame(2, env))

    fin, opcode, masked, payload = read_frame(conn)
    check("v3: binary result opcode 2", opcode == 2)
    check("v3: binary result masked", masked)
    try:
        decoded, end = cbor_decode(payload)
        ok = (
            end == len(payload)
            and decoded.get("kind") == "result"
            and decoded.get("cmd_id") == "c2"
            and decoded.get("iv") == iv
            and decoded.get("ct") == ct
        )
    except Exception as e:
        print("CBOR decode failed:", e, flush=True)
        ok = False
    check("v3: valid CBOR result envelope (iv/ct bytes intact)", ok)

    conn.sendall(encode_frame(8, struct.pack(">H", 1000)))
    try:
        fin, opcode, masked, payload = read_frame(conn)
        check("v3: client replies to close", opcode == 8)
    except Exception:
        check("v3: client replies to close", False)


def phase_v3_bulk(conn: socket.socket):
    line, headers = handshake(conn)
    check("v3 bulk: chan=bulk bin=1", "chan=bulk" in line and "bin=1" in line)

    fin, opcode, masked, payload = read_frame(conn)
    check("v3 bulk: binary frame", opcode == 2)
    try:
        decoded, end = cbor_decode(payload)
        ok = end == len(payload) and decoded.get("kind") == "bulk" and decoded.get("cmd_id") == "c3"
    except Exception as e:
        print("CBOR bulk decode failed:", e, flush=True)
        ok = False
    check("v3 bulk: envelope kind=bulk cmd c3", ok)

    conn.sendall(encode_frame(8, struct.pack(">H", 1000)))
    try:
        fin, opcode, masked, payload = read_frame(conn)
        check("v3 bulk: client replies to close", opcode == 8)
    except Exception:
        check("v3 bulk: client replies to close", False)


def main() -> int:
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", PORT))
    srv.listen(3)
    srv.settimeout(30)
    print(f"local WS server waiting on 127.0.0.1:{PORT}", flush=True)

    for phase in (phase_v2, phase_v3_control, phase_v3_bulk):
        conn, _ = srv.accept()
        conn.settimeout(15)
        try:
            phase(conn)
        finally:
            conn.close()

    srv.close()
    print("WS-LOCAL-SERVER: " + ("ALL PASS" if not failures else f"{len(failures)} FAIL"), flush=True)
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
