#!/usr/bin/env python3
"""Popperian falsification unit tests for scripts/ewo_autopilot_feeder.py (WO #16)."""

from __future__ import annotations

import sys
import tempfile
import unittest
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))
import ewo_autopilot_feeder as feeder

SAMPLE_EWO_MD = """# Factory 2.0 — Worker Task Queue (`EWO-01` .. `EWO-05`)

## EWO-01: Weighted Entity Registry & Blind Leak Guard Gate
- **Worker Scope (`LOCAL_AGY`):** Load ONTOLOGY_ENTITIES.json and wire entity_leak_guard.py.
- **Meta-Audit Criteria (Relay Above):** Falsification test proves T1 <= 1.5.

## EWO-02: Zero-Leak Context Compiler & Memorilla (`K=16`) Weight Ranking
- **Worker Scope (`LOCAL_AGY`):** Update prompt builders and Memorilla K=16 ranking.
- **Meta-Audit Criteria (Relay Above):** Payloads pass entity_leak_guard.py --stdin.

## EWO-03: Sovereign `LOCAL_AGY` Worker Pipeline Optimization
- **Worker Scope (`LOCAL_AGY`):** Optimize sovereign_host_bridge.py and worktree cleanup.
- **Meta-Audit Criteria (Relay Above):** Zero orphaned worktrees.
"""


def _clear_flow_core(state: str = "IDLE", blocking_reason: str = "") -> dict[str, Any]:
    return {
        "snapshot": {
            "currentState": state,
            "blockingReason": blocking_reason,
            "counts": {
                "queuedTasks": 0,
                "activeTasks": 0,
                "reviewTasks": 0,
                "blockedTasks": 0,
                "failedTasksTotal": 0,
                "doneTasks": 2,
                "mainCiGreen": True,
                "decompositionComplete": True,
            },
        }
    }


class EwoAutopilotFeederFalsificationTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp_dir = Path(self._tmp.name)
        self.ewo_file = self.tmp_dir / "EVOLUTION_WORK_ORDERS.md"
        self.ewo_file.write_text(SAMPLE_EWO_MD, encoding="utf-8")
        self.state_file = self.tmp_dir / "state.json"
        self.digest_file = self.tmp_dir / "AUTOPILOT_DIGEST.md"
        self.fixed_now = lambda: datetime(2026, 11, 29, 17, 0, 0, tzinfo=timezone.utc)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _config(self, dry_run: bool = False) -> feeder.FeederConfig:
        return feeder.FeederConfig(
            project_id=feeder.DEFAULT_PROJECT_ID,
            base_url="http://127.0.0.1:8080",
            ewo_file=str(self.ewo_file),
            state_file=str(self.state_file),
            digest_file=str(self.digest_file),
            dry_run=dry_run,
        )

    def test_gate_16_1_stop_on_entity_leak(self) -> None:
        """Заслон 16-1: entity_leak_guard rc != 0 blocks submission before any API calls."""
        http_calls: list[tuple[str, str]] = []

        def fake_http(method: str, url: str, payload: dict[str, Any] | None) -> tuple[int, Any]:
            http_calls.append((method, url))
            return 200, {}

        result = feeder.run_feeder(
            self._config(),
            leak_guard_fn=lambda _s, _p: (1, "LEAK DETECTED: 1 violation"),
            disk_usage_fn=lambda _p: (55.0, 18.0),
            http_fn=fake_http,
            now_fn=self.fixed_now,
        )

        self.assertEqual(result["decision"], "STOP_LEAK_DETECTED")
        self.assertEqual(http_calls, [])
        self.assertLessEqual(len(self.digest_file.read_text(encoding="utf-8").splitlines()), 25)

    def test_gate_16_2_stop_on_critical_disk(self) -> None:
        """Заслон 16-2: root disk >= 78% blocks submission before any API calls."""
        http_calls: list[tuple[str, str]] = []

        def fake_http(method: str, url: str, payload: dict[str, Any] | None) -> tuple[int, Any]:
            http_calls.append((method, url))
            return 200, {}

        result = feeder.run_feeder(
            self._config(),
            leak_guard_fn=lambda _s, _p: (0, "ENTITY_LEAK_GUARD: CLEAN (0 leaks)"),
            disk_usage_fn=lambda _p: (78.0, 8.5),
            http_fn=fake_http,
            now_fn=self.fixed_now,
        )

        self.assertEqual(result["decision"], "STOP_DISK_CRITICAL")
        self.assertEqual(http_calls, [])

    def test_gate_16_3_idempotency_no_duplicate_ewo01(self) -> None:
        """Заслон 16-3: already submitted [EWO-01] in pending status is never duplicated."""
        posts: list[dict[str, Any]] = []
        called_urls: list[str] = []

        def fake_http(method: str, url: str, payload: dict[str, Any] | None) -> tuple[int, Any]:
            called_urls.append(url)
            self.assertNotIn("/internal/", url, "Must never call /internal/* endpoints")
            if url.endswith("/actuator/health"):
                return 200, {"status": "ok", "springBootStatus": "UP"}
            if "/api/wishlist?" in url:
                return 200, [
                    {
                        "id": "7c7ada6f-d12f-4f30-a2f4-db3d09755f5d",
                        "content": "[EWO-01] Weighted Entity Registry & Blind Leak Guard Gate",
                        "status": "pending",
                    }
                ]
            if "/flow-core" in url:
                return 200, _clear_flow_core(state="DECOMPOSING")
            if method == "POST":
                posts.append(payload or {})
                return 201, {"id": "unexpected"}
            raise AssertionError(f"Unexpected call: {method} {url}")

        result = feeder.run_feeder(
            self._config(),
            leak_guard_fn=lambda _s, _p: (0, "CLEAN"),
            disk_usage_fn=lambda _p: (69.0, 12.0),
            http_fn=fake_http,
            now_fn=self.fixed_now,
        )

        self.assertEqual(result["decision"], "WAITING")
        self.assertEqual(result["current_ewo"], "EWO-01")
        self.assertEqual(result["next_ewo"], "EWO-02")
        self.assertEqual(posts, [])
        self.assertTrue(any("/flow-core" in u for u in called_urls))

    def test_gate_16_4_clean_transition_ewo01_to_ewo02(self) -> None:
        """Заслон 16-4: submits EWO-02 as client wishlist when EWO-01 is done and queue is clear."""
        posts: list[dict[str, Any]] = []

        def fake_http(method: str, url: str, payload: dict[str, Any] | None) -> tuple[int, Any]:
            self.assertNotIn("/internal/", url)
            if url.endswith("/actuator/health"):
                return 200, {"status": "ok", "springBootStatus": "UP"}
            if "/api/wishlist?" in url:
                return 200, [
                    {
                        "id": "7c7ada6f-d12f-4f30-a2f4-db3d09755f5d",
                        "content": "[EWO-01] Weighted Entity Registry & Blind Leak Guard Gate",
                        "status": "converted_to_task",
                    }
                ]
            if "/flow-core" in url:
                return 200, _clear_flow_core(state="IDLE")
            if method == "POST" and url.endswith("/api/wishlist"):
                posts.append(payload or {})
                return 201, {"id": "ewo02-uuid-1111"}
            raise AssertionError(f"Unexpected call: {method} {url}")

        result = feeder.run_feeder(
            self._config(),
            leak_guard_fn=lambda _s, _p: (0, "CLEAN"),
            disk_usage_fn=lambda _p: (68.0, 12.5),
            http_fn=fake_http,
            now_fn=self.fixed_now,
        )

        self.assertEqual(result["decision"], "SUBMITTED")
        self.assertEqual(result["submitted_wishlist_id"], "ewo02-uuid-1111")
        self.assertEqual(result["current_ewo"], "EWO-02")
        self.assertEqual(len(posts), 1)
        self.assertEqual(posts[0]["projectId"], feeder.DEFAULT_PROJECT_ID)
        self.assertEqual(posts[0]["source"], "client")
        self.assertIsNone(posts[0]["sourceRoleTag"])
        self.assertTrue(posts[0]["content"].startswith("[EWO-02] "))

    def test_gate_16_5_pause_on_three_consecutive_stalls_and_reset_on_recovery(self) -> None:
        """Заслон 16-5: 3 consecutive SYSTEM_STALLED trigger STOP_STALL_LIMIT; normal state resets counter."""
        flow_state = {"state": "SYSTEM_STALLED", "reason": "worker timeout"}
        posts: list[dict[str, Any]] = []

        def fake_http(method: str, url: str, payload: dict[str, Any] | None) -> tuple[int, Any]:
            if url.endswith("/actuator/health"):
                return 200, {"status": "ok", "springBootStatus": "UP"}
            if "/api/wishlist?" in url:
                return 200, [
                    {
                        "id": "7c7ada6f-d12f-4f30-a2f4-db3d09755f5d",
                        "content": "[EWO-01] Weighted Entity Registry",
                        "status": "converted_to_task",
                    }
                ]
            if "/flow-core" in url:
                return 200, _clear_flow_core(state=flow_state["state"], blocking_reason=flow_state["reason"])
            if method == "POST":
                posts.append(payload or {})
                return 201, {"id": "unexpected"}
            raise AssertionError(f"Unexpected call: {method} {url}")

        r1 = feeder.run_feeder(
            self._config(),
            leak_guard_fn=lambda _s, _p: (0, "CLEAN"),
            disk_usage_fn=lambda _p: (68.0, 12.5),
            http_fn=fake_http,
            now_fn=self.fixed_now,
        )
        r2 = feeder.run_feeder(
            self._config(),
            leak_guard_fn=lambda _s, _p: (0, "CLEAN"),
            disk_usage_fn=lambda _p: (68.0, 12.5),
            http_fn=fake_http,
            now_fn=self.fixed_now,
        )
        r3 = feeder.run_feeder(
            self._config(),
            leak_guard_fn=lambda _s, _p: (0, "CLEAN"),
            disk_usage_fn=lambda _p: (68.0, 12.5),
            http_fn=fake_http,
            now_fn=self.fixed_now,
        )

        self.assertEqual(r1["decision"], "WAITING_STALL_INCIDENT")
        self.assertEqual(r1["consecutive_stalls"], 1)
        self.assertEqual(r2["decision"], "WAITING_STALL_INCIDENT")
        self.assertEqual(r2["consecutive_stalls"], 2)
        self.assertEqual(r3["decision"], "STOP_STALL_LIMIT")
        self.assertEqual(r3["consecutive_stalls"], 3)
        self.assertEqual(posts, [])

        # Recovery resets stall counter to 0
        flow_state["state"] = "DECOMPOSING"
        flow_state["reason"] = ""
        r4 = feeder.run_feeder(
            self._config(),
            leak_guard_fn=lambda _s, _p: (0, "CLEAN"),
            disk_usage_fn=lambda _p: (68.0, 12.5),
            http_fn=fake_http,
            now_fn=self.fixed_now,
        )
        self.assertEqual(r4["decision"], "WAITING")
        self.assertEqual(r4["consecutive_stalls"], 0)

    def test_backend_down_stop_gate(self) -> None:
        """Backend health != UP triggers STOP_BACKEND_DOWN."""
        result = feeder.run_feeder(
            self._config(),
            leak_guard_fn=lambda _s, _p: (0, "CLEAN"),
            disk_usage_fn=lambda _p: (65.0, 13.0),
            http_fn=lambda _m, _u, _p: (503, {"springBootStatus": "DOWN"}),
            now_fn=self.fixed_now,
        )
        self.assertEqual(result["decision"], "STOP_BACKEND_DOWN")


if __name__ == "__main__":
    unittest.main()
