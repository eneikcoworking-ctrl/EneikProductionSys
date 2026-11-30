#!/usr/bin/env python3
"""Popperian falsification tests for 2-hour L1 autonomous super-factory patrol."""

import importlib.util
import json
import os
import tempfile
import unittest
from pathlib import Path

SCRIPTS_DIR = Path("/opt/EneikProductionSys/scripts")


def load_patrol():
    spec = importlib.util.spec_from_file_location("l1_autonomous_patrol_test", str(SCRIPTS_DIR / "l1_autonomous_patrol.py"))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def make_snapshot(
    *,
    now: float = 1_800_007_200.0,
    done: int = 5,
    review: int = 2,
    queued: int = 8,
    claimed: int = 0,
    in_progress: int = 0,
    blocked: int = 0,
    state: str = "QUEUED",
    disk_pct: float = 65.0,
    backend_ok: bool = True,
    blockers: dict | None = None,
    code_ts: float = 1_800_006_000.0,
):
    return {
        "timestamp": now,
        "timestamp_utc": "2026-11-30 03:00:00 UTC",
        "project_id": "a5e92846-907c-4f8a-ae55-f7f85403e7ab",
        "resources": {"disk_used_pct": disk_pct, "disk_free_gb": 12.0, "mem_avail_mb": 1200, "pruned": False},
        "services": {
            "backend": {"ok": backend_ok, "detail": "UP" if backend_ok else "DOWN"},
            "judgment_proxy": {"ok": True, "detail": "ok"},
            "sovereign_bridge": {"ok": True, "detail": "ok"},
        },
        "flow": {"current_state": state, "value_status": "in_progress", "blocking_reason": None},
        "tasks": {
            "done": done,
            "pending_review": review,
            "claimed": claimed,
            "in_progress": in_progress,
            "queued": queued,
            "blocked": blocked,
            "failed": 0,
            "open_work": review + claimed + in_progress + queued + blocked,
            "progress_total": done + review,
        },
        "blockers": blockers or {},
        "latest_code_commit": "abc1234",
        "latest_code_commit_ts": code_ts,
    }


class L1AutonomousPatrolTest(unittest.TestCase):
    def setUp(self):
        self.patrol = load_patrol()

    def test_parse_blocker_hits_detects_deterministic_worker_and_legacy_regressions(self):
        sample_log = "\n".join([
            "2026-11-30T02:53:10Z WARN AutoMergeService: Refusing to merge PR #19 because branch worker/abc does not contain Jules session token deepseek-123 (owner_mismatch)",
            "2026-11-30T02:54:00Z WARN BranchGarbageCollectorService: Closing stagnated PR #17",
            "2026-11-30T02:55:00Z WARN BranchGarbageCollectorService: Orphaned PR without active task #18",
            "2026-11-30T02:56:00Z WARN OpsAuditorService: Unexpected end-of-input: expected close marker for Array",
            "2026-11-30T02:57:00Z WARN OpsAuditorService: Unexpected end-of-input: expected close marker for Array",
            "2026-11-30T02:58:00Z INFO Normal healthy heartbeat line",
        ])
        hits = self.patrol.parse_blocker_hits(sample_log)
        self.assertEqual(hits["owner_mismatch"]["count"], 1)
        self.assertEqual(hits["pr_gc_kill"]["count"], 2)
        self.assertEqual(hits["json_parse_error"]["count"], 2)
        self.assertNotIn("db_or_pool_error", hits)

    def test_audit_ready_stalled_no_merges_for_2h_wakes_l1(self):
        now = 1_800_007_200.0
        snap = make_snapshot(now=now, done=5, review=2, queued=8)
        prev = {"last_checked_ts": now - 7200, "last_done": 5}
        action, reasons = self.patrol.evaluate_patrol_decision(
            snap, prev, "# STATUS: AUDIT_READY — OK\n", {}, relay_busy=False, factory_paused=False
        )
        self.assertEqual(action, "wake_l1_diagnose")
        self.assertTrue(any("product_stalled_no_merges" in r for r in reasons), reasons)

    def test_audit_ready_owner_mismatch_wakes_l1_even_on_first_tick(self):
        snap = make_snapshot(
            done=5,
            review=2,
            queued=8,
            blockers={"owner_mismatch": {"count": 1, "threshold": 1, "samples": ["Refusing to merge PR #19"]}},
        )
        action, reasons = self.patrol.evaluate_patrol_decision(
            snap, {}, "# STATUS: AUDIT_READY\n", {}, relay_busy=False, factory_paused=False
        )
        self.assertEqual(action, "wake_l1_diagnose")
        self.assertIn("blocker:owner_mismatch(1x)", reasons)

    def test_audit_ready_healthy_flow_with_real_merges_is_noop(self):
        now = 1_800_007_200.0
        snap = make_snapshot(now=now, done=8, review=1, queued=5)
        prev = {"last_checked_ts": now - 7200, "last_done": 5}
        action, reasons = self.patrol.evaluate_patrol_decision(
            snap, prev, "# STATUS: AUDIT_READY\n", {}, relay_busy=False, factory_paused=False
        )
        self.assertEqual(action, "healthy_noop")
        self.assertTrue(any("delta_done=3" in r for r in reasons), reasons)

    def test_relay_busy_skips_without_collision(self):
        snap = make_snapshot(blockers={"owner_mismatch": {"count": 3, "threshold": 1, "samples": ["x"]}})
        action, _ = self.patrol.evaluate_patrol_decision(
            snap, {}, "# STATUS: AUDIT_READY\n", {}, relay_busy=True, factory_paused=False
        )
        self.assertEqual(action, "skip_relay_busy")

    def test_active_wo_healthy_skips_but_exhausted_wakes_l1_deadlock(self):
        now = 1_800_007_200.0
        snap = make_snapshot(now=now)
        wo_text = "# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #25\n"

        act_ok, _ = self.patrol.evaluate_patrol_decision(
            snap, {}, wo_text, {"attempts": 0, "last": now - 300}, relay_busy=False
        )
        self.assertEqual(act_ok, "skip_wo_active")

        act_dead, reasons = self.patrol.evaluate_patrol_decision(
            snap, {}, wo_text, {"attempts": 3, "last": now - 300}, relay_busy=False
        )
        self.assertEqual(act_dead, "wake_l1_deadlock")
        self.assertTrue(any("wo_exhausted" in r for r in reasons))

    def test_paused_and_critical_disk_guardrails(self):
        snap = make_snapshot(disk_pct=82.5)
        act_pause, _ = self.patrol.evaluate_patrol_decision(
            snap, {}, "# STATUS: AUDIT_READY\n", {}, factory_paused=True
        )
        self.assertEqual(act_pause, "skip_paused")

        act_disk, _ = self.patrol.evaluate_patrol_decision(
            snap, {}, "# STATUS: AUDIT_READY\n", {}, factory_paused=False
        )
        self.assertEqual(act_disk, "skip_disk_critical")

    def test_arm_relay_for_l2_and_prompt_invariants(self):
        with tempfile.TemporaryDirectory() as tmp:
            wo_path = Path(tmp) / "wo.json"
            self.patrol.arm_relay_for_l2(wo_path)
            data = json.loads(wo_path.read_text(encoding="utf-8"))
            self.assertEqual(data["pending_stage"], "l2")
            self.assertEqual(data["attempts"], 0)

        prompt = self.patrol.build_l1_patrol_prompt(
            "wake_l1_diagnose",
            ["blocker:owner_mismatch(2x)"],
            make_snapshot(),
            {"tier": "high", "reason": "no_progress_for_7200s"},
        )
        self.assertIn("ANTI-HANG", prompt)
        self.assertIn("schedule", prompt)
        self.assertIn("ACTIVE_AUTONOMOUS_WORK_ORDER", prompt)
        self.assertIn("НЕ ПРАВЬ репозиторий продукта руками", prompt)


if __name__ == "__main__":
    unittest.main(verbosity=2)
