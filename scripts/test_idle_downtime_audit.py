#!/usr/bin/env python3
"""Попперовские тесты-заслоны для систематического аудита простоев (> 5 часов).

Проверяются чистые функции без сети: детекция эпизодов, причинная классификация,
идемпотентность реестра и отчёт. Никаких таймеров и внешних вызовов.
"""

from __future__ import annotations

import sys
from pathlib import Path

import pytest

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import idle_downtime_audit as audit  # noqa: E402

H = 3600


def _samples(pairs, start=1_000_000.0, step=2 * H):
    return [{"ts": start + i * step, "done": done} for i, done in enumerate(pairs)]


def test_progress_every_sample_yields_no_episode():
    samples = _samples([10, 11, 12, 13])
    episodes = audit.detect_idle_episodes(samples, threshold_sec=5 * H, now_ts=samples[-1]["ts"] + 60)
    assert episodes == []


def test_five_hour_flat_run_is_one_open_episode():
    # done не растёт: 3 наблюдения по 2ч → 4ч от последнего прогресса, затем окно 5ч
    samples = _samples([10, 10, 10, 10], step=2 * H)
    now_ts = samples[-1]["ts"]
    episodes = audit.detect_idle_episodes(samples, threshold_sec=5 * H, now_ts=now_ts)
    assert len(episodes) == 1
    ep = episodes[0]
    assert ep["open"] is True
    assert ep["duration_sec"] >= 5 * H
    assert ep["start_ts"] == pytest.approx(samples[0]["ts"] - 1.0, abs=1.0)


def test_short_stall_below_threshold_is_not_reported():
    samples = _samples([10, 10, 10], step=1 * H)
    episodes = audit.detect_idle_episodes(
        samples, threshold_sec=5 * H, now_ts=samples[-1]["ts"] + 60
    )
    assert episodes == []


def test_episode_closed_by_new_merge_is_not_open():
    samples = _samples([10, 10, 10, 10, 11], step=2 * H)
    episodes = audit.detect_idle_episodes(
        samples, threshold_sec=5 * H, now_ts=samples[-1]["ts"] + 60
    )
    assert len(episodes) == 1
    assert episodes[0]["open"] is False
    assert episodes[0]["end_ts"] == pytest.approx(samples[-1]["ts"])


def test_head_commit_inside_stall_shifts_episode_start():
    # Свежий коммит в main — тоже прогресс: эпизод не может начинаться раньше него.
    samples = _samples([10, 10, 10, 10], step=3 * H)
    head_ts = samples[1]["ts"]
    episodes = audit.detect_idle_episodes(
        samples, threshold_sec=5 * H, now_ts=samples[-1]["ts"], head_commit_ts=head_ts
    )
    assert len(episodes) == 1
    assert episodes[0]["start_ts"] >= head_ts - 1.0
    assert episodes[0]["duration_sec"] >= 5 * H


def test_classify_relay_daily_cap_and_red_main_chain():
    evidence = {
        "now_ts": 2_000_000.0,
        "budget": {
            "relay_ticks": 48,
            "last_relay_tick_ts": 1_995_000.0,
            "limits": {"relay_daily_ticks": 48, "relay_emergency_credits_daily": 8},
            "relay_emergency_granted_today": 0,
            "agy_accounts": {"primary": {"status": "exhausted", "exhausted_until": 2_100_000.0}},
        },
        "product": {
            "ci_conclusion": "failure",
            "head_sha": "55e6043f026b5722fd5b10cabb11d8cb55203c56",
            "ci_run_ts": 1_990_000.0,
            "flyway_dups": {"V20261129223435304": 8},
            "open_prs": 99,
            "recovery_prs": 40,
            "newest_pr_number": 1010,
        },
        "wo_state": {"pending_stage": "aesthetic", "last": 1_980_000.0, "attempts": 0},
    }
    causes = audit.classify_causes(evidence, episode_start_ts=1_992_000.0)
    codes = [c["code"] for c in causes]
    assert codes[0] == "relay_daily_cap"
    assert "main_ci_red" in codes
    assert "flyway_version_collision" in codes
    assert "recovery_flood" in codes
    assert "wo_stalled_in_stage" in codes
    assert "agy_accounts_exhausted" in codes
    assert all(c["detail"] for c in causes)


def test_classify_healthy_looking_evidence_is_honest_unknown():
    evidence = {
        "now_ts": 2_000_000.0,
        "budget": {"relay_ticks": 5, "limits": {"relay_daily_ticks": 48}, "agy_accounts": {}},
        "product": {"ci_conclusion": "success", "flyway_dups": {}, "open_prs": 2, "recovery_prs": 0},
        "wo_state": {},
    }
    causes = audit.classify_causes(evidence, episode_start_ts=1_999_000.0)
    assert [c["code"] for c in causes] == ["no_progress_markers"]


def test_ledger_merge_is_idempotent_per_start_ts():
    ledger = {"episodes": []}
    ep = {"start_ts": 1_990_000.0, "end_ts": None, "open": True, "duration_sec": 6 * H,
          "done_at_start": 58, "done_at_end": 58}
    causes = [{"code": "main_ci_red", "kind": "product", "detail": "x"}]
    first = audit.merge_episode_into_ledger(ledger, ep, causes, now_ts=2_000_000.0)
    second = audit.merge_episode_into_ledger(ledger, ep, causes, now_ts=2_001_000.0)
    assert first["id"] == second["id"]
    assert len(ledger["episodes"]) == 1
    assert ledger["episodes"][0]["critical"] is True
    assert ledger["episodes"][0]["cause_codes"] == ["main_ci_red"]


def test_report_marks_absent_episode_and_lists_history():
    ledger = {
        "episodes": [
            {"id": "dt-1", "start_ts": 1.0, "started_utc": "2026-11-30 08:52:21 UTC", "open": False,
             "duration_sec": 7 * H, "done_at_start": 58, "done_at_end": 58,
             "cause_codes": ["main_ci_red"], "causes": []},
        ]
    }
    text = audit.render_report(ledger, active=None, now_ts=2_000_000.0, product={"repo": "r"})
    assert "Активного простоя > 5ч нет" in text
    assert "`main_ci_red`" in text


def test_report_renders_active_episode_causes():
    active = {"started_utc": "2026-11-30 08:52:21 UTC", "duration_sec": 7 * H + 60,
              "done_at_start": 58, "done_at_end": 58,
              "causes": [{"code": "relay_daily_cap", "kind": "mechanism", "detail": "48/48"}]}
    text = audit.render_report({"episodes": []}, active=active, now_ts=2_000_000.0, product={})
    assert "Активный простой" in text
    assert "7ч 1м" in text
    assert "relay_daily_cap" in text
