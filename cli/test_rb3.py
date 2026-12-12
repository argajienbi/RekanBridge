#!/usr/bin/env python3
"""RekanBridge v3 unit tests: CBOR codec, k=v parsing, skill compilation,
fuzzy fp matching, deterministic sid/fp, guards, locator.

Run: cli/.venv/bin/python -m pytest cli/test_rb3.py -q
or:  cli/.venv/bin/python cli/test_rb3.py
"""

import argparse
import contextlib
import io
import os
import sys
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import cbor_min  # noqa: E402
import rb3  # noqa: E402
import fake_phone3  # noqa: E402


class TestCbor(unittest.TestCase):
    def test_roundtrip_scalars(self):
        for obj in (0, 1, 23, 24, 255, 256, 65535, 65536, 2 ** 32, -1, -24,
                    -256, -65536, True, False, None, "", "hello", "üñïçødé ✓"):
            self.assertEqual(cbor_min.decode(cbor_min.encode(obj)), obj)

    def test_roundtrip_bytes_and_nested(self):
        obj = {"kind": "cmd", "cmd_id": "abc", "iv": b"\x01" * 12,
               "ct": bytes(range(256)),
               "nested": [1, "two", [True, None], {"x": b"\x00\xff"}]}
        self.assertEqual(cbor_min.decode(cbor_min.encode(obj)), obj)

    def test_envelope_roundtrip(self):
        raw = cbor_min.encode_envelope("result", "cmd-1", b"\x07" * 12, b"\x09" * 40)
        env = cbor_min.decode_envelope(raw)
        self.assertEqual(env["kind"], "result")
        self.assertEqual(env["cmd_id"], "cmd-1")
        self.assertEqual(env["iv"], b"\x07" * 12)
        self.assertEqual(env["ct"], b"\x09" * 40)

    def test_envelope_slimmer_than_json(self):
        import base64
        import json
        iv, ct = bytes(range(12)), bytes(range(200))
        cbor_len = len(cbor_min.encode_envelope("cmd", "x" * 32, iv, ct))
        json_len = len(json.dumps(
            {"kind": "cmd", "cmd_id": "x" * 32,
             "iv": base64.b64encode(iv).decode(),
             "ct": base64.b64encode(ct).decode()}).encode())
        self.assertLess(cbor_len, json_len)

    def test_malformed_decode_rejected(self):
        for bad in (b"", b"\xff", b"\x5f\xff", b"\xa1\x61a", b"\x01\x02",
                    b"\x62\xff\xfe", b"\xc0\x00"):
            with self.assertRaises(cbor_min.CborError, msg=repr(bad)):
                cbor_min.decode(bad)

    def test_invalid_envelope_rejected(self):
        raw = cbor_min.encode({"kind": "cmd", "cmd_id": "x",
                               "iv": b"short", "ct": b"y"})
        with self.assertRaises(cbor_min.CborError):
            cbor_min.decode_envelope(raw)
        raw = cbor_min.encode({"kind": "odd", "cmd_id": "x",
                               "iv": b"\x00" * 12, "ct": b"y"})
        with self.assertRaises(cbor_min.CborError):
            cbor_min.decode_envelope(raw)


class TestParseKv(unittest.TestCase):
    def test_type(self):
        out = rb3.parse_kv(["hour=7", "skip_ui=true", "off=false",
                            "pkg=com.example.app", "msg=hello world", "n=-3"])
        self.assertEqual(out, {"hour": 7, "skip_ui": True, "off": False,
                               "pkg": "com.example.app", "msg": "hello world",
                               "n": -3})

    def test_without_equals_rejected(self):
        with self.assertRaises(Exception):
            rb3.parse_kv(["no-equals-sign"])

    def test_crop(self):
        self.assertEqual(rb3.parse_crop("10,20,300,400"),
                         {"x": 10, "y": 20, "w": 300, "h": 400})
        with self.assertRaises(Exception):
            rb3.parse_crop("1,2,3")


class TestFuzzy(unittest.TestCase):
    def test_jaccard(self):
        self.assertEqual(rb3.jaccard([], []), 1.0)
        self.assertEqual(rb3.jaccard(["a"], ["a"]), 1.0)
        self.assertAlmostEqual(rb3.jaccard(["a", "b"], ["b", "c"]), 1 / 3)
        # 19/21 = 0.905 >= 0.9 -> match
        self.assertTrue(rb3.fuzzy_match([f"s{i}" for i in range(20)],
                                        [f"s{i}" for i in range(19)] + ["x"], 0.9))
        self.assertFalse(rb3.fuzzy_match(["a"], ["b"], 0.9))


def _traj_example():
    return {
        "fp_start": "0123456789abcdef", "fp_end": "fedcba9876543210",
        "sids_start": ["aaaa0001", "bbbb0002"],
        "pkg_start": "com.google.android.keep",
        "steps": [
            {"i": 0, "do": "tap_text",
             "step": {"do": "tap_text", "desc": "Buat catatan"},
             "loc": {"sid": "aaaa0001", "res_id": "x:id/fab", "text": "",
                     "desc": "Buat catatan", "b": [560, 1380, 680, 1500]},
             "sids_before": ["aaaa0001", "bbbb0002"]},
            {"i": 1, "do": "input",
             "step": {"do": "input", "text": "Initial title", "desc_hint": "Judul"},
             "loc": {"sid": "cccc0003", "res_id": "x:id/title", "text": "",
                     "desc": "Judul", "b": [48, 220, 672, 320]},
             "sids_before": ["cccc0003"]},
            {"i": 2, "do": "input",
             "step": {"do": "input", "text": "Initial body", "desc_hint": "Catatan"},
             "loc": {"sid": "dddd0004", "res_id": "x:id/body", "text": "",
                     "desc": "Catatan", "b": [48, 340, 672, 700]},
             "sids_before": ["cccc0003", "dddd0004"]},
            {"i": 3, "do": "assert_text",
             "step": {"do": "assert_text", "text": "Initial title"},
             "loc": {}, "sids_before": ["cccc0003"]},
            {"i": 4, "do": "key", "step": {"do": "key", "key": "back"},
             "loc": {}, "sids_before": ["cccc0003"]},
        ],
    }


class TestCompileSkill(unittest.TestCase):
    def test_param_mapping(self):
        skill = rb3.build_skill(_traj_example(), "create-note",
                                {1: "title", 2: "body"})
        self.assertEqual(skill["pkg"], "com.google.android.keep")
        self.assertEqual(skill["pre_fp"], "0123456789abcdef")
        self.assertEqual(skill["pre_sids"], ["aaaa0001", "bbbb0002"])
        self.assertEqual([p["name"] for p in skill["params"]], ["title", "body"])
        self.assertEqual(skill["steps"][0]["do"], "tap")
        self.assertEqual(skill["steps"][0]["loc"]["sid"], "aaaa0001")
        self.assertEqual(skill["steps"][1]["text"], "{{title}}")
        self.assertEqual(skill["steps"][2]["text"], "{{body}}")
        self.assertEqual(skill["steps"][1]["expect"]["fp_fuzzy"]["min"], 0.9)
        # asserts on input-produced text are parameterized too
        self.assertEqual(skill["steps"][3]["text"], "{{title}}")
        self.assertEqual(skill["steps"][4], {"do": "key", "key": "back",
                                             "expect": {"fp_fuzzy": {
                                                 "sids": ["cccc0003"],
                                                 "min": 0.9}}})

    def test_param_default_text_n(self):
        skill = rb3.build_skill(_traj_example(), "no-map")
        self.assertEqual([p["name"] for p in skill["params"]], ["text1", "text2"])
        self.assertEqual(skill["steps"][1]["text"], "{{text1}}")
        self.assertEqual(skill["params"][0]["default"], "Initial title")


class TestSidFpGuard(unittest.TestCase):
    def _brain(self):
        b = fake_phone3.Brain3(None)
        b.keep_notes = [f"Seed note {i:02d}" for i in range(1, 21)]
        b.screen = "keep_list"
        b.fg_package = fake_phone3.KEEP_PKG
        b.ready_at = 0
        b.popup = None
        return b

    def test_sid_deterministic_and_stable(self):
        b1, b2 = self._brain(), self._brain()
        fp1, sids1, _ = b1.current_fp_sids()
        fp2, sids2, _ = b2.current_fp_sids()
        self.assertEqual(fp1, fp2)
        self.assertEqual(sids1, sids2)
        self.assertEqual(len(fp1), 16)
        self.assertTrue(all(len(s) == 8 for s in sids1))

    def test_sid_edit_field_stable_when_content_changes(self):
        b = self._brain()
        fab = b.find_node(desc="Buat catatan")
        b.tap_node(fab)
        b.ready_at = 0
        title = b.find_node(desc="Judul")
        sid_before = fake_phone3.sid_of(title)
        b.do_input("New title", desc_hint="Judul")
        title2 = b.find_node(desc="Judul")
        self.assertEqual(sid_before, fake_phone3.sid_of(title2))

    def test_guard_all_kinds(self):
        b = self._brain()
        fp, sids, _pkg = b.current_fp_sids()
        fab_ref = next(r["r"] for r in b.snap_data(full=True, v3=True)["refs"]
                       if r["d"] == "Buat catatan")
        fab_sid = next(r["sid"] for r in b.snap_data(full=True, v3=True)["refs"]
                       if r["d"] == "Buat catatan")
        self.assertTrue(b.eval_guard({"fp": fp})[0])
        self.assertFalse(b.eval_guard({"fp": "0" * 16})[0])
        self.assertTrue(b.eval_guard({"fp_fuzzy": {"sids": sids, "min": 0.9}})[0])
        self.assertTrue(b.eval_guard({"text": "Catatan"})[0])
        self.assertTrue(b.eval_guard({"absent_text": "TidakAdaXYZ"})[0])
        self.assertFalse(b.eval_guard({"absent_text": "Catatan"})[0])
        self.assertTrue(b.eval_guard({"sid": fab_sid})[0])
        self.assertTrue(b.eval_guard({"ref": fab_ref})[0])
        self.assertTrue(b.eval_guard({"pkg": fake_phone3.KEEP_PKG})[0])
        self.assertFalse(b.eval_guard({"pkg": "com.other"})[0])

    def test_delta_v3_del_objects_v2_del_strings(self):
        b = self._brain()
        b.snap_data(full=True, v3=True)
        fab = b.find_node(desc="Buat catatan")
        b.tap_node(fab)
        b.ready_at = 0
        d3 = b.snap_data(full=False, v3=True)["delta"]
        self.assertTrue(d3["del"] and all(isinstance(x, dict) for x in d3["del"]))
        b2 = self._brain()
        b2.snap_data(full=True, v3=False)
        fab2 = b2.find_node(desc="Buat catatan")
        b2.tap_node(fab2)
        b2.ready_at = 0
        d2 = b2.snap_data(full=False, v3=False)["delta"]
        self.assertTrue(d2["del"] and all(isinstance(x, str) for x in d2["del"]))

    def test_actions_without_set_text_for_pw(self):
        b = self._brain()
        b.open_app(fake_phone3.FAKE_PKG)
        b.ready_at = 0
        data = b.snap_data(full=True, v3=True)
        pw_ref = next(r for r in data["refs"] if "pw" in r["f"].split())
        self.assertFalse(any(a["id"] == pw_ref["r"] and a["verb"] == "set_text"
                             for a in data["actions"]))

    def test_loop_detector_sleep_not_stuck(self):
        b = self._brain()
        env = b.run_program("u1", {"steps": [
            {"do": "sleep_ms", "ms": 10}, {"do": "sleep_ms", "ms": 10},
            {"do": "assert_text", "text": "Catatan"}]},
            lambda e: None, mode="program")
        self.assertTrue(env["ok"])
        env = b.run_program("u2", {"steps": [
            {"do": "tap_text", "text": "Catatan"},
            {"do": "tap_text", "text": "Catatan"}]},
            lambda e: None, mode="program")
        self.assertFalse(env["ok"])
        self.assertEqual(env["error"]["code"], "stuck")

    def test_weighted_locator(self):
        b = self._brain()
        data = b.snap_data(full=True, v3=True)
        fab = next(r for r in data["refs"] if r["d"] == "Buat catatan")
        n = b.resolve_loc({"sid": fab["sid"]})
        self.assertEqual(n["id"], fab["id"])
        n = b.resolve_loc({"sid": "ffffffff", "res_id": fab["id"],
                           "text": "", "desc": "Buat catatan"})
        self.assertIsNotNone(n)
        self.assertIsNone(b.resolve_loc({"sid": "ffffffff", "text": "TidakAda"}))


class TestTimeoutFor(unittest.TestCase):
    def test_visual_type_30(self):
        for t in ("screenshot", "ocr", "template"):
            self.assertEqual(rb3.timeout_for(t, {}), 30, t)

    def test_snap_status_act_20(self):
        for t in ("snap", "status", "act"):
            self.assertEqual(rb3.timeout_for(t, {}), 20, t)

    def test_program_batch_from_max_ms(self):
        self.assertEqual(rb3.timeout_for("program", {"max_ms": 120000}), 150)
        self.assertEqual(rb3.timeout_for("batch", {"max_ms": 60000}), 90)
        self.assertEqual(rb3.timeout_for("program", {}), 150)
        self.assertEqual(rb3.timeout_for("skill_replay", {}), 150)

    def test_default_20_and_explicit_wins(self):
        self.assertEqual(rb3.timeout_for("tap", {}), 20)
        self.assertEqual(rb3.timeout_for("shortcut", {}), 20)
        self.assertEqual(rb3.timeout_for("screenshot", {}, explicit=7), 7)
        self.assertEqual(rb3.timeout_for("program", {"max_ms": 1000},
                                         explicit=180), 180)

    def test_shell_and_wait_text_follow_arguments(self):
        self.assertEqual(rb3.timeout_for("shell", {"timeout_s": 30}), 60)
        self.assertEqual(rb3.timeout_for("wait_text", {"timeout_ms": 15000}), 25)


def _env_ok(data=None):
    return {"ok": True, "data": data or {}, "error": {}, "id": "x"}


class TestRetryPolicy(unittest.TestCase):
    """send3 retry policy: transport mocked, no network."""

    def _run_send3(self, cmd_type, args, outcomes, **kw):
        calls = []

        def fake_once(p, ct, a, cmd_id, on_event, timeout, use_ws,
                      use_bin, cancel_flag):
            calls.append({"cmd_type": ct, "args": dict(a or {}),
                          "cmd_id": cmd_id, "timeout": timeout})
            out = outcomes[len(calls) - 1]
            if isinstance(out, Exception):
                raise out
            return out

        err = io.StringIO()
        with mock.patch.object(rb3, "_send3_once", fake_once), \
                contextlib.redirect_stderr(err):
            try:
                result = rb3.send3({}, cmd_type, args, **kw)
                return result, calls, err.getvalue(), None
            except Exception as e:  # noqa: BLE001 - tested at the caller
                return None, calls, err.getvalue(), e

    def test_readonly_retry_new_cmd_bulk_false(self):
        result, calls, err, exc = self._run_send3(
            "screenshot", {"bulk": True, "mode": "small"},
            [rb3.ResultTimeout("timeout 30 s waiting for a WS result"),
             (_env_ok({"b64": "x"}), "ws-cbor")])
        self.assertIsNone(exc)
        self.assertEqual(result[1], "ws-cbor")
        self.assertEqual(len(calls), 2)
        self.assertNotEqual(calls[0]["cmd_id"], calls[1]["cmd_id"])
        self.assertFalse(calls[1]["args"]["bulk"])
        self.assertEqual(calls[1]["args"]["mode"], "small")
        self.assertEqual(calls[0]["timeout"], 30)
        self.assertEqual(calls[1]["timeout"], 30)
        self.assertIn("[rb3] timeout 30 s; read-only retry, new cmd, bulk=false",
                      err)

    def test_action_retry_same_cmd_dedup(self):
        result, calls, err, exc = self._run_send3(
            "act", {"v": 3, "id": "e7", "verb": "tap"},
            [rb3.ResultTimeout("timeout 20 s waiting for a WS result"),
             (_env_ok(), "ws-cbor")], cmd_id="cmd-fixed")
        self.assertIsNone(exc)
        self.assertEqual(len(calls), 2)
        self.assertEqual(calls[0]["cmd_id"], "cmd-fixed")
        self.assertEqual(calls[1]["cmd_id"], "cmd-fixed")
        self.assertEqual(calls[1]["args"], {"v": 3, "id": "e7", "verb": "tap"})
        self.assertEqual(calls[1]["timeout"], 20)
        self.assertIn("[rb3] timeout 20 s; same-cmd retry (dedup)", err)

    def test_program_retry_same_cmd_timeout_max_ms(self):
        _result, calls, err, exc = self._run_send3(
            "program", {"max_ms": 60000, "steps": []},
            [rb3.ResultTimeout("timeout 90 s waiting for a WS result"),
             (_env_ok(), "ws-cbor")])
        self.assertIsNone(exc)
        self.assertEqual(calls[0]["timeout"], 90)
        self.assertEqual(calls[0]["cmd_id"], calls[1]["cmd_id"])
        self.assertIn("same-cmd retry (dedup)", err)

    def test_retry_failure_also_transport_error(self):
        _result, calls, _err, exc = self._run_send3(
            "snap", {"v": 3},
            [rb3.ResultTimeout("timeout 20 s waiting for a WS result"),
             rb3.ResultTimeout("timeout 20 s waiting for a WS result")])
        self.assertIsInstance(exc, rb3.TransportError)
        self.assertEqual(len(calls), 2)

    def test_non_timeout_error_without_retry(self):
        _result, calls, _err, exc = self._run_send3(
            "act", {"v": 3, "id": "e7", "verb": "tap"},
            [rb3.TransportError("WS connection dropped")])
        self.assertIsInstance(exc, rb3.TransportError)
        self.assertNotIsInstance(exc, rb3.ResultTimeout)
        self.assertEqual(len(calls), 1)

    def test_cancel_blocks_retry(self):
        _result, calls, _err, exc = self._run_send3(
            "program", {"max_ms": 60000, "steps": []},
            [rb3.ResultTimeout("timeout 90 s waiting for a WS result")],
            cancel_flag={"cancel": True})
        self.assertIsInstance(exc, rb3.ResultTimeout)
        self.assertEqual(len(calls), 1)

    def test_explicit_timeout_forwarded(self):
        _result, calls, _err, exc = self._run_send3(
            "status", {}, [(_env_ok(), "ws-cbor")], timeout=180)
        self.assertIsNone(exc)
        self.assertEqual(calls[0]["timeout"], 180)

    def test_ws_failure_fallback_http_same_cmd(self):
        seen = {}

        async def fake_ws_call(p, ct, a, cmd_id, on_event, timeout,
                               use_bin, cancel_flag):
            seen["ws_cmd_id"] = cmd_id
            raise rb3.TransportError("WS connection dropped")

        def fake_http(p, ct, a, cmd_id=None, timeout=None, cancel_check=None):
            seen["http_cmd_id"] = cmd_id
            seen["http_timeout"] = timeout
            return _env_ok()

        err = io.StringIO()
        with mock.patch.object(rb3, "_ws_call", fake_ws_call), \
                mock.patch.object(rb3, "http_call3", fake_http), \
                contextlib.redirect_stderr(err):
            env, via = rb3.send3({}, "act", {"v": 3, "id": "e7", "verb": "tap"},
                                 cmd_id="cmd-abc")
        self.assertTrue(env["ok"])
        self.assertEqual(via, "http-fallback")
        self.assertEqual(seen["ws_cmd_id"], "cmd-abc")
        self.assertEqual(seen["http_cmd_id"], "cmd-abc")
        self.assertEqual(seen["http_timeout"], 20)


class TestSetRange(unittest.TestCase):
    def _act_args(self, **over):
        ns = argparse.Namespace(id="e7", verb="set_range", value="50",
                                text=None, relay=None)
        for k, v in over.items():
            setattr(ns, k, v)
        captured = {}

        def fake_call_or_raise(p, cmd_type, args, a=None, timeout=None):
            captured["cmd_type"] = cmd_type
            captured["args"] = args
            return {"fp": "abc", "rng": {"min": 0, "max": 100, "cur": 50}}, "ws-cbor"

        out = io.StringIO()
        with mock.patch.object(rb3, "load3", lambda relay=None: {}), \
                mock.patch.object(rb3, "call_or_raise", fake_call_or_raise), \
                contextlib.redirect_stdout(out):
            rb3.cmd_act(ns)
        return captured, out.getvalue()

    def test_set_range_args_and_output(self):
        captured, out = self._act_args()
        self.assertEqual(captured["cmd_type"], "act")
        self.assertEqual(captured["args"],
                         {"v": 3, "id": "e7", "verb": "set_range", "value": 50})
        self.assertIn("rng[min=0 max=100 cur=50]", out)

    def test_set_range_float(self):
        captured, _out = self._act_args(value="0.5")
        self.assertEqual(captured["args"]["value"], 0.5)

    def test_set_range_without_value_rejected(self):
        with self.assertRaises(Exception):
            self._act_args(value=None)

    def test_value_for_other_verb_rejected(self):
        with self.assertRaises(Exception):
            self._act_args(verb="tap", value="5")

    def test_fmt_ref_rng(self):
        line = rb3.fmt_ref3({"r": "e9", "sid": "aabbccdd", "k": "slider",
                             "t": "Volume", "d": "", "id": "x:id/vol",
                             "b": [0, 0, 10, 10], "f": "click",
                             "rng": {"min": 0, "max": 100, "cur": 42}})
        self.assertIn("rng[min=0 max=100 cur=42]", line)
        line = rb3.fmt_ref3({"r": "e9", "k": "btn", "t": "OK", "b": [0, 0, 1, 1]})
        self.assertNotIn("rng[", line)

    def test_skill_act_set_range_value_carried(self):
        traj = {"pkg_start": "com.example", "fp_start": "f" * 16,
                "sids_start": [], "fp_end": "e" * 16,
                "steps": [{"i": 0, "do": "act",
                           "step": {"do": "act", "verb": "set_range",
                                    "value": 70},
                           "loc": {"sid": "aaaa0001"}, "sids_before": []}]}
        skill = rb3.build_skill(traj, "set-volume")
        self.assertEqual(skill["steps"][0]["verb"], "set_range")
        self.assertEqual(skill["steps"][0]["value"], 70)


if __name__ == "__main__":
    unittest.main(verbosity=2)
