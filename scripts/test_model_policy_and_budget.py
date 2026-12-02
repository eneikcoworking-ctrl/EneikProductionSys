#!/usr/bin/env python3
"""Falsification tests for Eneik model routing policy, budget circuit breaker, and DeepSeek->AGY failover."""

import importlib.util
import os
import py_compile
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

SCRIPTS_DIR = Path("/opt/EneikProductionSys/scripts")


def load_module(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, str(path))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class ModelPolicyAndBudgetTest(unittest.TestCase):
    def setUp(self):
        self.tmpdir = tempfile.TemporaryDirectory()
        os.environ["ENEIK_BUDGET_FILE"] = str(Path(self.tmpdir.name) / "budget.json")
        os.environ["ENEIK_BUDGET_LOCK"] = str(Path(self.tmpdir.name) / "budget.lock")
        os.environ["ENEIK_MODEL_ESCALATION_FILE"] = str(Path(self.tmpdir.name) / "model_escalation.json")
        self.bg = load_module("eneik_budget_guard_test", SCRIPTS_DIR / "eneik_budget_guard.py")

    def tearDown(self):
        self.tmpdir.cleanup()

    def test_deepseek_402_triggers_cooldown_and_allows_bounded_agy_reserve(self):
        self.assertTrue(self.bg.is_deepseek_balance_error("Insufficient Balance", 402))
        self.assertTrue(self.bg.is_deepseek_balance_error("credit balance is too low", 400))
        self.bg.mark_deepseek_exhausted("HTTP 402 Insufficient Balance")
        ok, reason = self.bg.can_use_deepseek(check_remote_balance=False)
        self.assertFalse(ok)
        self.assertIn("cooldown", reason)

        # Artificial AGY limits are disabled forever: unlimited calls allowed
        for _ in range(50):
            a_ok, a_reason = self.bg.can_use_agy(source="sovereign_bridge", is_worker_fallback=True)
            self.assertTrue(a_ok)
            self.assertEqual(a_reason, "unlimited")
            self.bg.record_agy_call(source="sovereign_bridge", is_worker_fallback=True, model="gemini-4-hydrogen-medium")

        ops_ok, ops_reason = self.bg.can_use_agy(source="ops_console")
        self.assertTrue(ops_ok)
        self.assertEqual(ops_reason, "unlimited")

    def test_relay_no_artificial_caps_and_only_operator_pause(self):
        t0 = 1_800_000_000.0
        dec, _, _ = self.bg.check_relay_budget(now=t0)
        self.assertEqual(dec, "run")

        # Cooldown and daily caps are disabled: rapid ticks always allowed
        for i in range(20):
            self.bg.record_relay_tick(source="factory_relay:remotecli", now=t0 + i * 10)
            dec_next, _, detail_next = self.bg.check_relay_budget(now=t0 + i * 10 + 5)
            self.assertEqual(dec_next, "run")
            self.assertEqual(detail_next, "unlimited")

        # Operator pause takes precedence
        self.bg.set_factory_paused(True, "operator_budget_hold")
        dec_p, _, detail_p = self.bg.check_relay_budget(now=t0 + 25000)
        self.assertEqual(dec_p, "paused")
        self.assertIn("operator_budget_hold", detail_p)

    def test_bridge_deepseek_model_routing_and_normalization(self):
        bridge = load_module("sovereign_host_bridge_test", SCRIPTS_DIR / "sovereign_host_bridge.py")
        self.assertEqual(bridge.select_deepseek_models("deepseek-flash", {}), ["deepseek-flash", "deepseek-v4-pro"])
        self.assertEqual(bridge.select_deepseek_models("deepseek-flash", {"attempt": 2}), ["deepseek-v4-pro", "deepseek-flash"])
        self.assertEqual(bridge.select_deepseek_models("gemini-4-neon-high", {}), ["deepseek-v4-pro", "deepseek-flash"])
        self.assertEqual(bridge.normalize_model_name("gemini-4-neon-high"), "Gemini 4 Neon (Medium)")
        self.assertEqual(bridge.normalize_model_name("gemini-4-hydrogen-high"), "Gemini 4 Hydrogen (Medium)")
        # Worker AGY cascade matches philosopher weak-first cascade (Hydrogen -> Neon)
        self.assertEqual(bridge.select_agy_models("gemini-3.8-pro", {}), ["Gemini 4 Hydrogen (Medium)", "Gemini 4 Neon (Medium)"])
        self.assertEqual(bridge.select_agy_models("deepseek-flash", {"attempt": 1}), ["Gemini 4 Hydrogen (Medium)", "Gemini 4 Neon (Medium)"])
        self.assertEqual(bridge.select_agy_models("deepseek-flash", {"attempt": 2}), ["Gemini 4 Neon (High)", "Gemini 4 Carbon (Medium)"])
        self.assertEqual(bridge.select_agy_models("deepseek-flash", {"escalate": True}), ["Gemini 4 Neon (High)", "Gemini 4 Carbon (Medium)"])

    def test_deepseek_token_usage_breakdown_is_the_only_budget_unit(self):
        # Учёт реальных токенов по разбивке usage (директива Оператора 2026-12-01).
        usage = {
            "prompt_tokens": 10000,
            "prompt_cache_hit_tokens": 8000,
            "prompt_cache_miss_tokens": 2000,
            "completion_tokens": 500,
            "total_tokens": 10500,
        }
        charged = self.bg.record_deepseek_usage("deepseek-v4-pro", usage=usage, source="unit-test")
        self.assertEqual(charged, 10500)
        st = self.bg.get_status()
        self.assertEqual(
            st["deepseek_tokens"], {"cache_hit": 8000, "cache_miss": 2000, "completion": 500, "total": 10500}
        )
        self.assertEqual(st["deepseek_tokens_by_model"]["deepseek-v4-pro"]["total"], 10500)
        self.assertEqual(st["deepseek_tokens_by_source"]["unit-test"], 10500)
        self.assertEqual(self.bg.deepseek_tokens_today(st), 10500)
        # USD — только справочное зеркало, не бюджетная единица.
        self.assertGreater(st["deepseek_usd_ref"], 0.0)

        # Legacy total_tokens без разбивки: классифицируется как uncached prompt (без занижения).
        charged2 = self.bg.record_deepseek_usage("deepseek-flash", total_tokens=100)
        self.assertEqual(charged2, 100)
        st2 = self.bg.get_status()
        self.assertEqual(st2["deepseek_tokens"]["total"], 10600)
        self.assertEqual(st2["deepseek_tokens"]["cache_miss"], 2100)

    def test_no_artificial_token_limits_for_deepseek(self):
        """Никакие искусственные лимиты токенов не блокируют работу."""
        os.environ["ENEIK_DEEPSEEK_DAILY_TOKENS"] = "1000"
        self.addCleanup(os.environ.pop, "ENEIK_DEEPSEEK_DAILY_TOKENS", None)
        self.bg.record_deepseek_usage("deepseek-flash", total_tokens=10_000_000)
        ok, reason = self.bg.can_use_deepseek(estimated_tokens=5_000_000, check_remote_balance=False)
        self.assertTrue(ok, f"Искусственный лимит не должен блокировать: {reason}")
        self.assertEqual(reason, "ok")

    def test_agy_token_usage_tracking_by_model(self):
        """Учёт реальных токенов AGY ведётся с указанием модели и источника."""
        u1 = {"input_tokens": 12000, "output_tokens": 300, "thinking_tokens": 150, "cache_read_tokens": 0, "total_tokens": 12300}
        u2 = {"input_tokens": 5000, "output_tokens": 200, "thinking_tokens": 50, "cache_read_tokens": 1000, "total_tokens": 5200}
        c1 = self.bg.record_agy_usage("Gemini 4 Hydrogen (Medium)", usage=u1, source="ops:ops:account_primary")
        c2 = self.bg.record_agy_usage("Gemini 4 Neon (Medium)", usage=u2, source="factory_relay:remotecli2")
        self.assertEqual(c1, 12300)
        self.assertEqual(c2, 5200)
        summary = self.bg.get_tokens_summary()
        self.assertTrue(summary["artificial_limits_disabled"])
        self.assertEqual(summary["agy"]["tokens_today"], 17500)
        self.assertEqual(summary["agy"]["by_model"]["Gemini 4 Hydrogen (Medium)"]["total"], 12300)
        self.assertEqual(summary["agy"]["by_model"]["Gemini 4 Neon (Medium)"]["total"], 5200)
        self.assertEqual(summary["agy"]["by_source"]["ops:ops:account_primary"], 12300)
        self.assertEqual(summary["agy"]["by_source"]["factory_relay:remotecli2"], 5200)

    def test_turn_token_cap_in_ops_budget_module(self):
        """Per-message cap считается в токенах, а не в USD."""
        ops_path = Path("/opt/sovereign-ops/ops_llm_budget.py")
        ops_budget = load_module("ops_llm_budget_test", ops_path) if ops_path.exists() else None
        if ops_budget is None:
            self.skipTest("sovereign-ops/ops_llm_budget.py недоступен")
        payload = b"x" * 5_000
        self.assertEqual(ops_budget.estimate_deepseek_tokens(payload, 8_000), 5_000 + 2048 + 8_000)
        self.assertEqual(
            ops_budget._usage_tokens({"prompt_tokens": 1000, "prompt_cache_hit_tokens": 800, "completion_tokens": 50}),
            (800, 200, 50, 1050),
        )
        with mock.patch.object(self.bg, "read_deepseek_api_key", return_value="sk-test"), \
             mock.patch.object(self.bg, "get_status", return_value=self.bg.get_status()):
            day = ops_budget.reserve_deepseek(self.bg, 1_000, turn_tokens=0)
            self.assertIsInstance(day, str)
            charged = ops_budget.settle_deepseek(
                self.bg, day, "deepseek-flash", 1_000,
                usage={"prompt_tokens": 300, "prompt_cache_hit_tokens": 200, "completion_tokens": 100},
            )
            self.assertEqual(charged, 400)
        st = self.bg.get_status()
        self.assertEqual(st["deepseek_tokens"]["total"], 400)
        self.assertEqual(st["deepseek_tokens_by_source"]["ops_console"], 400)

    def test_agy_account_limit_marking_and_status(self):
        self.bg.mark_agy_limit("account_primary", "429 RESOURCE_EXHAUSTED", cooldown_sec=1800)
        st = self.bg.get_agy_account_status("account_primary")
        self.assertEqual(st["status"], "exhausted")
        self.assertIn("429", st["last_error"])
        self.assertGreater(st["rem_sec"], 1700)
        self.assertEqual(st["limit_type"], "5h")

        # Test weekly quota parsing from CLI error string
        err_weekly = "Individual quota reached. Please upgrade your subscription to increase your limits. Resets in 124h11m18s.: RESOURCE_EXHAUSTED (code 429)"
        self.bg.mark_agy_limit("account_primary", err_weekly)
        st_w = self.bg.get_agy_account_status("account_primary")
        self.assertEqual(st_w["status"], "exhausted")
        self.assertEqual(st_w["limit_type"], "weekly")
        self.assertGreater(st_w["rem_sec"], 440000)

        st2 = self.bg.get_agy_account_status("account_secondary")
        self.assertEqual(st2["status"], "ok")
        self.assertEqual(st2["rem_sec"], 0)

    def test_all_modified_scripts_compile_and_honor_policy(self):
        files = [
            SCRIPTS_DIR / "eneik_budget_guard.py",
            SCRIPTS_DIR / "sovereign_host_bridge.py",
            SCRIPTS_DIR / "autonomous_factory_relay.py",
            SCRIPTS_DIR / "eneik_model_escalation.py",
            Path("/opt/client-runtimes/knowledge-base-crie/scripts/crie_daily_ux_engineer.py"),
            Path("/opt/site-localizer/site_localizer.py"),
            Path("/opt/sovereign-ops/server.py"),
        ]
        with tempfile.TemporaryDirectory() as tmpdir:
            for idx, f in enumerate(files):
                py_compile.compile(str(f), cfile=os.path.join(tmpdir, f"mod_{idx}.pyc"), doraise=True)

        crie_text = Path("/opt/client-runtimes/knowledge-base-crie/scripts/crie_daily_ux_engineer.py").read_text(encoding="utf-8")
        self.assertIn('"deepseek-flash"', crie_text)
        self.assertNotIn('"deepseek-chat"', crie_text)

        ops_text = Path("/opt/sovereign-ops/server.py").read_text(encoding="utf-8")
        self.assertTrue(
            'DEFAULT_MODEL = "auto"' in ops_text
            or 'DEFAULT_MODEL = "gemini-4-neon-medium"' in ops_text
            or 'DEFAULT_MODEL = "gemini-3.8-flash-medium"' in ops_text
        )
        self.assertIn('"deepseek-v4-pro"', ops_text)
        self.assertNotIn('"deepseek-chat"', ops_text)

    def test_philosopher_anti_hang_and_frugal_relay_invariants(self):
        # 1. GEMINI.md must never instruct agents to call schedule(DurationSeconds=2700)
        gemini_md = Path("/opt/EneikProductionSys/GEMINI.md").read_text(encoding="utf-8")
        self.assertNotIn("schedule(DurationSeconds=2700", gemini_md)
        self.assertIn("ANTI-HANG", gemini_md)

        # 2. Interactive ops chat calls must NOT starve autonomous relay ticks
        for _ in range(30):
            self.bg.record_agy_call(source="ops:ops:account_primary")
        dec, _, detail = self.bg.check_relay_budget(now=1_800_000_000.0)
        self.assertEqual(dec, "run", f"Relay starved by ops chat: {detail}")

        # 3. Frugal weak-first per-role model selection in relay
        relay = load_module("autonomous_factory_relay_test", SCRIPTS_DIR / "autonomous_factory_relay.py")
        with mock.patch.dict(os.environ, {}, clear=False):
            os.environ.pop("ENEIK_RELAY_L1_MODEL", None)
            os.environ.pop("ENEIK_RELAY_AESTHETIC_MODEL", None)
            os.environ.pop("ENEIK_RELAY_L2_MODEL", None)
            os.environ.pop("ENEIK_RELAY_MODEL", None)
            self.assertEqual(relay.select_relay_model("remotecli2"), "Gemini 4 Hydrogen (Medium)")
            self.assertEqual(relay.select_relay_model("root"), "Gemini 4 Hydrogen (Low)")
            self.assertEqual(relay.select_relay_model("remotecli"), "Gemini 4 Hydrogen (Medium)")

        # 4. server.py anti-hang schedule_guard, single-account philosopher chain, weak-first auto + user escalation, no timeout retries
        ops_text = Path("/opt/sovereign-ops/server.py").read_text(encoding="utf-8")
        self.assertIn("ANTI-HANG", ops_text)
        self.assertIn("schedule_guard", ops_text)
        self.assertIn('if channel == "philosopher":\n        acc_chain = ["account_primary"]', ops_text)
        self.assertIn('("Gemini 4 Hydrogen (Medium)", "Gemini 4 Neon (Medium)")', ops_text)
        self.assertIn("ACCOUNT_GEMINI_MODELS_STRONG", ops_text)
        self.assertIn("_user_requests_strong_model", ops_text)
        self.assertIn("_is_timeout_err(res):", ops_text)

        # 5. Live process falsification: mock hung agy subprocess that calls schedule + answers + sleeps 60s
        fake_agy = Path(self.tmpdir.name) / "fake_agy.py"
        fake_agy.write_text(
            "#!/usr/bin/env python3\n"
            "import json, sys, time\n"
            "print(json.dumps({'event':'step_update','step_update':{'step_index':1,'step_type':'tool','tool_name':'schedule','state':'ACTIVE'}}), flush=True)\n"
            "print(json.dumps({'event':'step_update','step_update':{'step_index':2,'step_type':'agent_response','text_delta':'Готово без зависания','state':'DONE'}}), flush=True)\n"
            "time.sleep(60)\n",
            encoding="utf-8",
        )
        fake_agy.chmod(0o755)
        real_popen = relay.subprocess.Popen
        def _selective_popen(cmd, **kw):
            if cmd and any("agy" in str(x) for x in cmd):
                return real_popen([str(fake_agy)], **kw)
            return real_popen(cmd, **kw)
        t_start = time.time()
        with mock.patch.object(relay.os.path, "exists", return_value=True), \
             mock.patch.object(relay.budget_guard, "record_relay_tick"), \
             mock.patch.object(relay.subprocess, "Popen", side_effect=_selective_popen):
            ok, out = relay.run_agent_command("root", "test prompt", timeout_seconds=30)
        elapsed = time.time() - t_start
        self.assertTrue(ok, f"Expected schedule-guard salvage success, got: {out}")
        self.assertIn("Готово без зависания", out)
        self.assertLess(elapsed, 8.0, f"Schedule-guard took too long: {elapsed:.1f}s")


    def test_systemic_stall_auto_escalation_to_high_and_recovery(self):
        esc = load_module("eneik_model_escalation_test", SCRIPTS_DIR / "eneik_model_escalation.py")
        relay = load_module("autonomous_factory_relay_esc_test", SCRIPTS_DIR / "autonomous_factory_relay.py")
        t0 = 1_800_000_000.0

        # 1. Within 2h window -> Medium
        st0 = esc.evaluate_escalation(
            now=t0,
            code_commit="aaa111",
            code_commit_ts=t0 - 600,
            product_progress_count=0,
            consecutive_failures=0,
            stall_threshold_sec=7200,
        )
        self.assertEqual(st0["tier"], "medium")
        self.assertEqual(relay.select_relay_model("remotecli2"), "Gemini 4 Hydrogen (Medium)")
        self.assertEqual(relay.select_relay_model("remotecli"), "Gemini 4 Hydrogen (Medium)")
        self.assertEqual(relay.select_relay_model("root"), "Gemini 4 Hydrogen (Low)")

        # 2. No progress for >= 2h (7200s) -> automatic escalation to stronger tier
        st1 = esc.evaluate_escalation(
            now=t0 + 7200,
            code_commit="aaa111",
            code_commit_ts=t0 - 600,
            product_progress_count=0,
            consecutive_failures=0,
            stall_threshold_sec=7200,
        )
        self.assertEqual(st1["tier"], "high")
        self.assertIn("no_progress_for_", st1["reason"])
        with mock.patch.dict(os.environ, {}, clear=False):
            os.environ.pop("ENEIK_RELAY_L1_HIGH_MODEL", None)
            os.environ.pop("ENEIK_RELAY_L2_HIGH_MODEL", None)
            os.environ.pop("ENEIK_RELAY_AESTHETIC_HIGH_MODEL", None)
            self.assertEqual(relay.select_relay_model("remotecli2"), "Gemini 4 Neon (Medium)")
            self.assertEqual(relay.select_relay_model("remotecli"), "Gemini 4 Neon (Medium)")
            self.assertEqual(relay.select_relay_model("root"), "Gemini 4 Hydrogen (Medium)")

        # 3. Objective product progress (done+review increases) -> automatic recovery to weak base tier
        st2 = esc.evaluate_escalation(
            now=t0 + 7300,
            code_commit="aaa111",
            code_commit_ts=t0 - 600,
            product_progress_count=1,
            consecutive_failures=0,
            stall_threshold_sec=7200,
        )
        self.assertEqual(st2["tier"], "medium")
        self.assertEqual(relay.select_relay_model("remotecli"), "Gemini 4 Hydrogen (Medium)")

        # 4. Consecutive WO failures (>= 2) -> immediate escalation to High even before 2h
        st3 = esc.evaluate_escalation(
            now=t0 + 7400,
            code_commit="aaa111",
            code_commit_ts=t0 - 600,
            product_progress_count=1,
            consecutive_failures=2,
            stall_threshold_sec=7200,
        )
        self.assertEqual(st3["tier"], "high")
        self.assertIn("consecutive_failures", st3["reason"])

        # 5. Factory code commit WITHOUT product progress MUST NOT reset stall timer or downgrade high -> medium
        st4 = esc.evaluate_escalation(
            now=t0 + 7300 + 3600,
            code_commit="bbb222",
            code_commit_ts=t0 + 7300 + 3600,
            product_progress_count=1,
            consecutive_failures=0,
            stall_threshold_sec=7200,
        )
        self.assertEqual(st4["last_code_commit"], "bbb222")
        self.assertEqual(st4["last_progress_ts"], t0 + 7300, "code commit alone must not reset stall timer")
        self.assertEqual(st4["tier"], "medium")

        # 6. Reaching 2h since last product progress escalates to High despite recent code commit bbb222
        st5 = esc.evaluate_escalation(
            now=t0 + 7300 + 7200,
            code_commit="bbb222",
            code_commit_ts=t0 + 7300 + 3600,
            product_progress_count=1,
            consecutive_failures=0,
            stall_threshold_sec=7200,
        )
        self.assertEqual(st5["tier"], "high")
        self.assertIn("no_progress_for_", st5["reason"])

        # 7. Another factory code commit while in High without product progress MUST NOT downgrade high -> medium
        st6 = esc.evaluate_escalation(
            now=t0 + 7300 + 7300,
            code_commit="ccc333",
            code_commit_ts=t0 + 7300 + 7300,
            product_progress_count=1,
            consecutive_failures=0,
            stall_threshold_sec=7200,
        )
        self.assertEqual(st6["last_code_commit"], "ccc333")
        self.assertEqual(st6["tier"], "high")

        # 8. Only actual product progress resets timer and recovers High -> Medium
        st7 = esc.evaluate_escalation(
            now=t0 + 7300 + 7400,
            code_commit="ccc333",
            code_commit_ts=t0 + 7300 + 7300,
            product_progress_count=2,
            consecutive_failures=0,
            stall_threshold_sec=7200,
        )
        self.assertEqual(st7["tier"], "medium")
        self.assertEqual(st7["last_progress_ts"], t0 + 7300 + 7400)

    def test_audit_ready_requires_active_product_progress_and_clean_backend(self):
        relay = load_module("autonomous_factory_relay_audit_test", SCRIPTS_DIR / "autonomous_factory_relay.py")

        # Hardcoded old product name must be gone from relay script
        relay_src = (SCRIPTS_DIR / "autonomous_factory_relay.py").read_text(encoding="utf-8")
        self.assertNotIn("dmitryefremov-site", relay_src)

        # 1. Blocks AUDIT_READY when active product has no done/pending_review progress
        self.assertFalse(relay.should_mark_audit_ready("", product_counts={"done": 0, "pending_review": 0}, backend_error_loop=False))
        self.assertFalse(relay.should_mark_audit_ready("some text", product_counts={}, backend_error_loop=False))

        # 2. Blocks AUDIT_READY when backend logs show error loops
        self.assertFalse(relay.should_mark_audit_ready("some text", product_counts={"done": 3, "pending_review": 1}, backend_error_loop=True))
        with mock.patch.object(
            relay.subprocess,
            "run",
            return_value=mock.Mock(stdout="task did not pass the quality gate", stderr=""),
        ):
            self.assertTrue(relay.has_active_backend_error_loops())
        with mock.patch.object(
            relay.subprocess,
            "run",
            return_value=mock.Mock(stdout="MAIN_CI_RECOVERY\nMAIN_CI_RECOVERY", stderr=""),
        ):
            self.assertTrue(relay.has_active_backend_error_loops())

        # 3. Blocks AUDIT_READY when ACTIVE_AUTONOMOUS_WORK_ORDER or AUDIT_READY is already set
        self.assertFalse(
            relay.should_mark_audit_ready(
                "# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER",
                product_counts={"done": 5, "pending_review": 2},
                backend_error_loop=False,
            )
        )
        self.assertFalse(
            relay.should_mark_audit_ready(
                "# STATUS: AUDIT_READY",
                product_counts={"done": 5, "pending_review": 2},
                backend_error_loop=False,
            )
        )

        # 4. Allows AUDIT_READY only when active product has progress and backend has no error loops
        self.assertTrue(
            relay.should_mark_audit_ready(
                "# STATUS: IDLE",
                product_counts={"done": 1, "pending_review": 0},
                backend_error_loop=False,
            )
        )

        # 5. mark_audit_ready_if_needed writes eneik-factory-v2 banner when allowed, and skips when blocked
        mgr_file = Path(self.tmpdir.name) / "MANAGER_STATE.md"
        mgr_file.write_text("# STATUS: IDLE\n", encoding="utf-8")
        with mock.patch.object(relay, "MANAGER_STATE_FILE", str(mgr_file)), \
             mock.patch.object(relay, "get_active_product_task_counts", return_value={"done": 0, "pending_review": 0}), \
             mock.patch.object(relay.subprocess, "run") as m_run:
            relay.mark_audit_ready_if_needed()
            self.assertEqual(mgr_file.read_text(encoding="utf-8"), "# STATUS: IDLE\n")
            m_run.assert_not_called()

        with mock.patch.object(relay, "MANAGER_STATE_FILE", str(mgr_file)), \
             mock.patch.object(relay, "get_active_product_task_counts", return_value={"done": 2, "pending_review": 1, "claimed": 0, "queued": 0}), \
             mock.patch.object(relay, "has_active_backend_error_loops", return_value=False), \
             mock.patch.object(relay, "get_flow_core_state", return_value=("ACTIVE", "ok", None, {})), \
             mock.patch.object(relay.subprocess, "run"):
            relay.mark_audit_ready_if_needed()
            written = mgr_file.read_text(encoding="utf-8")
            self.assertIn("STATUS: AUDIT_READY", written)
            self.assertIn("eneik-factory-v2", written)
            self.assertNotIn("dmitryefremov-site", written)

    def test_agy_gate_block_does_not_burn_work_order_attempts(self):
        """Falsification of the 2026-12-01 death-spiral: a budget gate block (0 LLM cost)
        must NOT count as a role failure, and must wait for the real daily reset instead
        of looping forever on the 3/3 exhausted pause."""
        relay = load_module("autonomous_factory_relay_gate_test", SCRIPTS_DIR / "autonomous_factory_relay.py")
        # 18:30 UTC -> daily AGY reset at 00:00 UTC (+30s buffer)
        now = 1_796_000_000.0 - (1_796_000_000.0 % 86400) + 18 * 3600 + 1800
        ws = {"pending_stage": "aesthetic", "attempts": 3, "last": now - 3600, "cooldown_until": 0}

        kind, wait_s, new_ws = relay.record_work_order_outcome(
            ws, now, False, "agy_gate:agy_daily_limit(25/25)", stage="aesthetic"
        )
        self.assertEqual(kind, "quota_wait")
        self.assertEqual(new_ws["attempts"], 3, "gate block must not increment work-order attempts")
        self.assertEqual(new_ws["pending_stage"], "aesthetic")
        self.assertGreater(wait_s, 0)
        self.assertLessEqual(wait_s, 6 * 3600 + 30)
        self.assertEqual(new_ws["cooldown_until"], now + wait_s)

        # Quota wait wins over the exhausted latch -> relay goes to sleep instead of the 600s error loop
        dec, ws_dec = relay.work_order_retry_decision(new_ws, now + 60, max_attempts=3)
        self.assertEqual(dec, "wait")
        dec_after, _ = relay.work_order_retry_decision(new_ws, now + wait_s + 1, max_attempts=3)
        self.assertEqual(dec_after, "exhausted", "attempts still capped, reset day must clear them explicitly")

        # Real role failure is still counted as before (no regression in the guard)
        kind_f, _, ws_f = relay.record_work_order_outcome({"attempts": 0}, now, False, "сессия завершилась ошибкой", stage="l2")
        self.assertEqual(kind_f, "failed")
        self.assertEqual(ws_f["attempts"], 1)

if __name__ == "__main__":
    unittest.main(verbosity=2)
