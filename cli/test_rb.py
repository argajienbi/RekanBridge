#!/usr/bin/env python3
"""RekanBridge crypto unit tests: RFC 5869 HKDF vectors, AES-GCM round-trip, HMAC auth."""

import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import rb  # noqa: E402
from cryptography.exceptions import InvalidTag  # noqa: E402


class TestHKDF(unittest.TestCase):
    def test_rfc5869_case1(self):
        ikm = bytes.fromhex("0b" * 22)
        salt = bytes.fromhex("000102030405060708090a0b0c")
        info = bytes.fromhex("f0f1f2f3f4f5f6f7f8f9")
        okm = rb.hkdf_sha256(salt, ikm, info, 42)
        self.assertEqual(
            okm.hex(),
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5"
            "bf34007208d5b887185865",
        )

    def test_rfc5869_case3_empty_salt_info(self):
        ikm = bytes.fromhex("0b" * 22)
        okm = rb.hkdf_sha256(b"", ikm, b"", 42)
        self.assertEqual(
            okm.hex(),
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2"
            "d9d201395faa4b61a96c8",
        )

    def test_derive_keys_distinct_and_stable(self):
        token = bytes(range(32))
        enc1, ver1 = rb.derive_keys("0123456789abcdef", token)
        enc2, ver2 = rb.derive_keys("0123456789abcdef", token)
        self.assertEqual((enc1, ver1), (enc2, ver2))
        self.assertNotEqual(enc1, ver1)
        self.assertEqual(len(enc1), 32)
        self.assertEqual(len(ver1), 32)


class TestAESGCM(unittest.TestCase):
    def test_round_trip(self):
        enc_key, _ = rb.derive_keys("0123456789abcdef", bytes(range(32)))
        obj = {"id": "abc", "ts": 123, "type": "tap", "args": {"x": 10, "y": 20}}
        wire = rb.encrypt_payload(enc_key, obj)
        self.assertEqual(len(rb.b64d(wire["iv"])), 12)
        self.assertEqual(rb.decrypt_payload(enc_key, wire), obj)

    def test_tamper_rejected(self):
        enc_key, _ = rb.derive_keys("0123456789abcdef", bytes(range(32)))
        wire = rb.encrypt_payload(enc_key, {"id": "x", "ok": True})
        ct = bytearray(rb.b64d(wire["ct"]))
        ct[0] ^= 1
        wire["ct"] = rb.b64e(bytes(ct))
        with self.assertRaises(InvalidTag):
            rb.decrypt_payload(enc_key, wire)

    def test_wrong_key_rejected(self):
        enc_key, _ = rb.derive_keys("0123456789abcdef", bytes(range(32)))
        other, _ = rb.derive_keys("0123456789abcdef", bytes(range(32, 64)))
        wire = rb.encrypt_payload(enc_key, {"id": "x"})
        with self.assertRaises(InvalidTag):
            rb.decrypt_payload(other, wire)


class TestAuthAndPairing(unittest.TestCase):
    def test_auth_header_shape(self):
        _, verifier = rb.derive_keys("0123456789abcdef", bytes(range(32)))
        h = rb.auth_headers(verifier, "0123456789abcdef", ts=1700000000)
        self.assertEqual(h["X-RB-Ts"], "1700000000")
        self.assertEqual(len(h["X-RB-Auth"]), 64)
        h2 = rb.auth_headers(verifier, "0123456789abcdef", ts=1700000001)
        self.assertNotEqual(h["X-RB-Auth"], h2["X-RB-Auth"])

    def test_pairing_code_round_trip(self):
        import base64

        token = bytes(range(32))
        code = "RB1.0123456789abcdef." + base64.urlsafe_b64encode(token).decode().rstrip("=")
        device_id, _b64, parsed = rb.parse_pairing_code(code)
        self.assertEqual(device_id, "0123456789abcdef")
        self.assertEqual(parsed, token)

    def test_pairing_code_rejects_bad(self):
        with self.assertRaises(rb.RBError):
            rb.parse_pairing_code("RB2.0123456789abcdef.AAAA")
        with self.assertRaises(rb.RBError):
            rb.parse_pairing_code("RB1.zzzz.AAAA")


if __name__ == "__main__":
    unittest.main(verbosity=2)
