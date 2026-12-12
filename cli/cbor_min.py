#!/usr/bin/env python3
"""CBOR subset codec for the RekanBridge v3 envelope (PROTOCOL-V3 §1.2).

Decision: cbor2 is NOT available in cli/.venv (checked 12 Dec 2026), and the
v3 envelope subset is narrow, so the codec is hand-written to guarantee
subset conformance without a new dependency. Supported subset (RFC 8949):

- major 0/1: integer (including negative), argument 0..2^64-1, definite form
- major 2: byte string (bytes)
- major 3: text string (str, UTF-8)
- major 4: array (list/tuple)
- major 5: map (dict with str keys; int keys also accepted when decoding)
- major 7: false (0xf4), true (0xf5), null (0xf6)

Not supported: float, tag, indefinite-length, other simple values. Decoding
rejects forms outside the subset with CborError (the relay rejects malformed
binary frames with close 1007; clients treat a failed decode as an invalid
frame and ignore it or close, depending on context).

V3 envelope: {"kind": str, "cmd_id": str, "iv": bytes12, "ct": bytes}.
"""

import struct


class CborError(Exception):
    pass


# ---------------------------------------------------------------- encode

def _head(major, arg):
    if arg < 0:
        raise CborError("negative head argument")
    if arg < 24:
        return bytes([(major << 5) | arg])
    if arg < 256:
        return bytes([(major << 5) | 24, arg])
    if arg < 65536:
        return bytes([(major << 5) | 25]) + struct.pack(">H", arg)
    if arg < 4294967296:
        return bytes([(major << 5) | 26]) + struct.pack(">I", arg)
    return bytes([(major << 5) | 27]) + struct.pack(">Q", arg)


def encode(obj):
    """Encode a Python object (subset above) -> CBOR bytes."""
    if obj is None:
        return b"\xf6"
    if obj is True:
        return b"\xf5"
    if obj is False:
        return b"\xf4"
    if isinstance(obj, int):
        if obj >= 0:
            return _head(0, obj)
        return _head(1, -1 - obj)
    if isinstance(obj, (bytes, bytearray)):
        raw = bytes(obj)
        return _head(2, len(raw)) + raw
    if isinstance(obj, str):
        raw = obj.encode("utf-8")
        return _head(3, len(raw)) + raw
    if isinstance(obj, (list, tuple)):
        out = [_head(4, len(obj))]
        for item in obj:
            out.append(encode(item))
        return b"".join(out)
    if isinstance(obj, dict):
        out = [_head(5, len(obj))]
        for k, v in obj.items():
            if not isinstance(k, str):
                raise CborError(f"map key must be str, got {type(k).__name__}")
            out.append(encode(k))
            out.append(encode(v))
        return b"".join(out)
    raise CborError(f"type not supported by the CBOR subset: {type(obj).__name__}")


def encode_envelope(kind, cmd_id, iv, ct):
    """Binary v3 envelope frame: map {kind, cmd_id, iv bytes, ct bytes}."""
    if kind not in ("cmd", "result", "event", "bulk"):
        raise CborError(f"invalid envelope kind: {kind}")
    if not isinstance(iv, (bytes, bytearray)) or len(iv) != 12:
        raise CborError("envelope iv must be 12 bytes")
    if not isinstance(ct, (bytes, bytearray)):
        raise CborError("envelope ct must be bytes")
    return encode({"kind": kind, "cmd_id": str(cmd_id),
                   "iv": bytes(iv), "ct": bytes(ct)})


# ---------------------------------------------------------------- decode

def _read_head(data, pos):
    if pos >= len(data):
        raise CborError("truncated CBOR (head)")
    b0 = data[pos]
    major, ai = b0 >> 5, b0 & 0x1F
    pos += 1
    if ai < 24:
        return major, ai, pos
    if ai == 24:
        if pos >= len(data):
            raise CborError("truncated CBOR (1-byte arg)")
        return major, data[pos], pos + 1
    if ai == 25:
        if pos + 2 > len(data):
            raise CborError("truncated CBOR (2-byte arg)")
        return major, struct.unpack(">H", data[pos:pos + 2])[0], pos + 2
    if ai == 26:
        if pos + 4 > len(data):
            raise CborError("truncated CBOR (4-byte arg)")
        return major, struct.unpack(">I", data[pos:pos + 4])[0], pos + 4
    if ai == 27:
        if pos + 8 > len(data):
            raise CborError("truncated CBOR (8-byte arg)")
        return major, struct.unpack(">Q", data[pos:pos + 8])[0], pos + 8
    raise CborError(f"additional info {ai} outside the subset (indefinite/reserved)")


def _decode_at(data, pos, depth):
    if depth > 32:
        raise CborError("CBOR nested too deep")
    major, arg, pos = _read_head(data, pos)
    if major == 0:
        return arg, pos
    if major == 1:
        return -1 - arg, pos
    if major == 2:
        if pos + arg > len(data):
            raise CborError("truncated CBOR (byte string)")
        return bytes(data[pos:pos + arg]), pos + arg
    if major == 3:
        if pos + arg > len(data):
            raise CborError("truncated CBOR (text string)")
        try:
            return data[pos:pos + arg].decode("utf-8"), pos + arg
        except UnicodeDecodeError as e:
            raise CborError(f"text string is not valid UTF-8: {e}")
    if major == 4:
        items = []
        for _ in range(arg):
            item, pos = _decode_at(data, pos, depth + 1)
            items.append(item)
        return items, pos
    if major == 5:
        out = {}
        for _ in range(arg):
            k, pos = _decode_at(data, pos, depth + 1)
            v, pos = _decode_at(data, pos, depth + 1)
            if not isinstance(k, (str, int)):
                raise CborError("map key outside the subset")
            out[k] = v
        return out, pos
    if major == 7:
        if arg == 20:
            return False, pos
        if arg == 21:
            return True, pos
        if arg == 22:
            return None, pos
        raise CborError(f"simple value {arg} outside the subset")
    raise CborError(f"major type {major} outside the subset")


def decode(data):
    """Decode one CBOR item; leftover bytes after the item -> CborError."""
    if not isinstance(data, (bytes, bytearray)) or len(data) == 0:
        raise CborError("empty CBOR data / not bytes")
    obj, pos = _decode_at(bytes(data), 0, 0)
    if pos != len(data):
        raise CborError(f"leftover bytes after CBOR item: {len(data) - pos}")
    return obj


def decode_envelope(data):
    """Decode + validate the v3 envelope shape. Returns a dict
    {kind, cmd_id, iv: bytes, ct: bytes}."""
    obj = decode(data)
    if not isinstance(obj, dict):
        raise CborError("envelope is not a map")
    kind = obj.get("kind")
    if kind not in ("cmd", "result", "event", "bulk"):
        raise CborError(f"invalid envelope kind: {kind!r}")
    cmd_id = obj.get("cmd_id")
    if not isinstance(cmd_id, str) or not cmd_id:
        raise CborError("invalid envelope cmd_id")
    iv, ct = obj.get("iv"), obj.get("ct")
    if not isinstance(iv, bytes) or len(iv) != 12:
        raise CborError("envelope iv must be a 12-byte byte string")
    if not isinstance(ct, bytes) or not ct:
        raise CborError("envelope ct must be a non-empty byte string")
    return {"kind": kind, "cmd_id": cmd_id, "iv": iv, "ct": ct}
