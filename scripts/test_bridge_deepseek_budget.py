#!/usr/bin/env python3
"""Tests for sovereign_host_bridge DeepSeek budget HTTP endpoints."""

import importlib.util
import json
import os
import tempfile
import threading
import unittest
import urllib.request
from pathlib import Path
from unittest import mock

SCRIPTS_DIR = Path("/opt/EneikProductionSys/scripts")


def load_module(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, str(path))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class BridgeDeepSeekBudgetTest(unittest.TestCase):
    def setUp(self):
        self.tmpdir = tempfile.TemporaryDirectory()
        os.environ["ENEIK_BUDGET_FILE"] = str(Path(self.tmpdir.name) / "budget.json")
        os.environ["ENEIK_BUDGET_LOCK"] = str(Path(self.tmpdir.name) / "budget.lock")
        self.bg = load_module("eneik_budget_guard_bridge_test", SCRIPTS_DIR / "eneik_budget_guard.py")

    def tearDown(self):
        self.tmpdir.cleanup()

    def test_bridge_deepseek_budget_http_endpoints(self):
        bridge = load_module("sovereign_host_bridge_budget_test", SCRIPTS_DIR / "sovereign_host_bridge.py")
        bridge.budget_guard = self.bg

        server = bridge.ThreadingHTTPServer(("127.0.0.1", 0), bridge.SovereignBridgeHandler)
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            with mock.patch.object(self.bg, "read_deepseek_api_key", return_value="sk-test-key"), \
                 mock.patch.object(self.bg, "fetch_deepseek_balance_usd", return_value=5.0):
                with urllib.request.urlopen(f"http://127.0.0.1:{port}/budget/deepseek/can-use?estimated_usd=0.03") as resp:
                    self.assertEqual(resp.status, 200)
                    data = json.loads(resp.read().decode("utf-8"))
                    self.assertTrue(data["allowed"])
                    self.assertEqual(data["reason"], "ok")

                rec_req = urllib.request.Request(
                    f"http://127.0.0.1:{port}/budget/deepseek/record",
                    data=json.dumps({
                        "model": "deepseek-chat",
                        "prompt_tokens": 10000,
                        "completion_tokens": 500,
                        "prompt_cache_hit_tokens": 8000,
                        "total_tokens": 10500,
                        "source": "java_deepseek_worktree",
                    }).encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with urllib.request.urlopen(rec_req) as resp:
                    self.assertEqual(resp.status, 200)
                    rec_data = json.loads(resp.read().decode("utf-8"))
                    # Учёт только в токенах: 10000 prompt + 500 completion = 10500 токенов.
                    self.assertEqual(rec_data["unit"], "tokens")
                    self.assertEqual(rec_data["recorded_tokens"], 10500)

                exh_req = urllib.request.Request(
                    f"http://127.0.0.1:{port}/budget/deepseek/exhausted",
                    data=json.dumps({"reason": "HTTP 402 Insufficient Balance"}).encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with urllib.request.urlopen(exh_req) as resp:
                    self.assertEqual(resp.status, 200)
                    exh_data = json.loads(resp.read().decode("utf-8"))
                    self.assertTrue(exh_data["marked"])

                with urllib.request.urlopen(f"http://127.0.0.1:{port}/budget/deepseek/can-use?estimated_usd=0.03") as resp:
                    self.assertEqual(resp.status, 200)
                    blocked_data = json.loads(resp.read().decode("utf-8"))
                    self.assertFalse(blocked_data["allowed"])
                    self.assertIn("cooldown", blocked_data["reason"])
        finally:
            server.shutdown()
            server.server_close()

    def test_bridge_default_provider_is_agy_first_with_deepseek_reserve(self):
        bridge = load_module("sovereign_host_bridge_order_test", SCRIPTS_DIR / "sovereign_host_bridge.py")
        bridge.budget_guard = self.bg
        self.assertEqual(bridge.BRIDGE_PRIMARY_PROVIDER, "agy_first")
        self.assertEqual(bridge.select_deepseek_models("anything", {}), ["deepseek-v4-pro", "deepseek-flash"])

        server = bridge.ThreadingHTTPServer(("127.0.0.1", 0), bridge.SovereignBridgeHandler)
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            # When AGY is blocked/exhausted, bridge activates DeepSeek reserve automatically
            with mock.patch.object(self.bg, "is_factory_paused", return_value=(False, "")), \
                 mock.patch.object(self.bg, "can_use_agy", return_value=(False, "quota_exhausted")), \
                 mock.patch.object(self.bg, "can_use_deepseek", return_value=(True, "ok")), \
                 mock.patch.object(bridge, "call_deepseek_worker", return_value='{"ok": true}') as m_ds:
                req = urllib.request.Request(
                    f"http://127.0.0.1:{port}/execute-agy",
                    data=json.dumps({"user": "remotecli3", "prompt": "Return JSON"}).encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with urllib.request.urlopen(req) as resp:
                    self.assertEqual(resp.status, 200)
                    body = json.loads(resp.read().decode("utf-8"))
                    self.assertEqual(body["provider"], "deepseek_reserve:deepseek-v4-pro")
                    self.assertIn("quota_exhausted", body["fallbackReason"])
                    m_ds.assert_called_once()
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    unittest.main(verbosity=2)
