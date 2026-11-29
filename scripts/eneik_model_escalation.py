#!/usr/bin/env python3
"""Systemic stall-to-High model auto-escalation for Eneik Factory (L1/L2/Aesthetic & Ops Console).

Objective progress signals (reset stall timer & return to Medium):
  1. Active product progress: increase in (done + pending_review) tasks on active product (eneik-factory-v2).
  2. Factory engineering progress: new git commit touching src/ or scripts/.

Escalation triggers (automatic switch Medium -> High):
  1. No objective progress for >= ENEIK_STALL_ESCALATION_SEC (default: 7200s = 2 hours).
  2. Consecutive Work Order failures >= ENEIK_FAILURES_ESCALATION_THRESHOLD (default: 2).
"""

import json
import os
import subprocess
import tempfile
import time
from typing import Any, Dict, Optional, Tuple

DEFAULT_STATE_FILE = "/var/lib/eneik_model_escalation.json"
DEFAULT_REPO_DIR = "/opt/EneikProductionSys"
DEFAULT_ACTIVE_PROJECT_ID = "a5e92846-907c-4f8a-ae55-f7f85403e7ab"
DEFAULT_STALL_SEC = 7200  # 2 hours
DEFAULT_FAILURES_THRESHOLD = 2


def get_state_file(state_file: Optional[str] = None) -> str:
    return state_file or os.environ.get("ENEIK_MODEL_ESCALATION_FILE") or DEFAULT_STATE_FILE


def get_stall_threshold_sec(override: Optional[int] = None) -> int:
    if override is not None:
        return max(60, int(override))
    raw = os.environ.get("ENEIK_STALL_ESCALATION_SEC", str(DEFAULT_STALL_SEC))
    try:
        return max(60, int(raw))
    except Exception:
        return DEFAULT_STALL_SEC


def get_failures_threshold(override: Optional[int] = None) -> int:
    if override is not None:
        return max(1, int(override))
    raw = os.environ.get("ENEIK_FAILURES_ESCALATION_THRESHOLD", str(DEFAULT_FAILURES_THRESHOLD))
    try:
        return max(1, int(raw))
    except Exception:
        return DEFAULT_FAILURES_THRESHOLD


def get_active_project_id() -> str:
    return os.environ.get("ENEIK_ACTIVE_PROJECT_ID") or DEFAULT_ACTIVE_PROJECT_ID


def get_latest_code_commit(repo_dir: str = DEFAULT_REPO_DIR) -> Tuple[str, float]:
    """Returns (commit_hash, commit_unix_ts) for the latest commit touching src/ or scripts/."""
    try:
        out = subprocess.check_output(
            [
                "git",
                "-c",
                f"safe.directory={repo_dir}",
                "-C",
                repo_dir,
                "log",
                "-n",
                "1",
                "--format=%H %ct",
                "--",
                "src/",
                "scripts/",
            ],
            stderr=subprocess.DEVNULL,
            timeout=5,
        ).decode("utf-8", errors="ignore").strip()
        parts = out.split()
        if len(parts) >= 2:
            return parts[0], float(parts[1])
    except Exception:
        pass
    return "", 0.0


def _read_state(path: str) -> Dict[str, Any]:
    try:
        if os.path.exists(path):
            with open(path, "r", encoding="utf-8") as f:
                data = json.load(f)
                if isinstance(data, dict):
                    return data
    except Exception:
        pass
    return {}


def _write_state(path: str, state: Dict[str, Any]) -> None:
    parent = os.path.dirname(path) or "."
    os.makedirs(parent, exist_ok=True)
    fd, tmp_path = tempfile.mkstemp(prefix=".eneik_esc_", dir=parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(state, f, ensure_ascii=False, indent=2)
        os.chmod(tmp_path, 0o644)
        os.replace(tmp_path, path)
    except Exception:
        try:
            os.unlink(tmp_path)
        except Exception:
            pass
        raise


def promote_model_to_high(model_name: str) -> str:
    """Promotes a Medium model identifier to its High equivalent."""
    if not model_name:
        return "Gemini 4 Neon (High)"
    if "(Medium)" in model_name:
        return model_name.replace("(Medium)", "(High)")
    if "(Low)" in model_name:
        return model_name.replace("(Low)", "(High)")
    if model_name.endswith("-medium"):
        return model_name[:-7] + "-high"
    if model_name.endswith("-low"):
        return model_name[:-4] + "-high"
    return model_name


def evaluate_escalation(
    now: Optional[float] = None,
    code_commit: Optional[str] = None,
    code_commit_ts: Optional[float] = None,
    product_progress_count: Optional[int] = None,
    consecutive_failures: int = 0,
    stall_threshold_sec: Optional[int] = None,
    failures_threshold: Optional[int] = None,
    repo_dir: str = DEFAULT_REPO_DIR,
    state_file: Optional[str] = None,
) -> Dict[str, Any]:
    """Evaluates objective progress and updates/persists the model escalation tier ('medium' | 'high')."""
    now_ts = float(now if now is not None else time.time())
    threshold = get_stall_threshold_sec(stall_threshold_sec)
    fail_thr = get_failures_threshold(failures_threshold)
    path = get_state_file(state_file)

    if code_commit is None or code_commit_ts is None:
        git_hash, git_ts = get_latest_code_commit(repo_dir)
        if code_commit is None:
            code_commit = git_hash
        if code_commit_ts is None:
            code_commit_ts = git_ts

    st = _read_state(path)
    if not st:
        init_progress_ts = float(code_commit_ts) if code_commit_ts and code_commit_ts > 0 else now_ts
        st = {
            "tier": "medium",
            "reason": "initialized",
            "last_progress_ts": init_progress_ts,
            "last_progress_kind": "git_baseline" if code_commit else "init",
            "last_code_commit": code_commit or "",
            "last_product_progress_count": int(product_progress_count or 0),
            "stall_threshold_sec": threshold,
            "consecutive_wo_failures": 0,
            "escalated_at": 0.0,
            "updated_at": now_ts,
        }

    prev_commit = str(st.get("last_code_commit") or "")
    prev_prod_count = int(st.get("last_product_progress_count") or 0)
    cur_prod_count = int(product_progress_count) if product_progress_count is not None else prev_prod_count

    product_progressed = product_progress_count is not None and cur_prod_count > prev_prod_count
    code_progressed = bool(code_commit) and bool(prev_commit) and code_commit != prev_commit

    if product_progressed or code_progressed:
        st["last_progress_ts"] = now_ts
        st["last_progress_kind"] = "product_tasks" if product_progressed else "factory_code_commit"
        if code_commit:
            st["last_code_commit"] = code_commit
        if product_progress_count is not None:
            st["last_product_progress_count"] = cur_prod_count
        st["tier"] = "medium"
        st["reason"] = f"progress_detected({st['last_progress_kind']})"
        st["escalated_at"] = 0.0
        st["consecutive_wo_failures"] = 0
    else:
        if code_commit and not prev_commit:
            st["last_code_commit"] = code_commit
        if product_progress_count is not None and cur_prod_count != prev_prod_count:
            st["last_product_progress_count"] = max(prev_prod_count, cur_prod_count)

        stall_sec = max(0.0, now_ts - float(st.get("last_progress_ts") or now_ts))
        st["consecutive_wo_failures"] = int(consecutive_failures or 0)
        if st["consecutive_wo_failures"] >= fail_thr:
            if st.get("tier") != "high":
                st["escalated_at"] = now_ts
            st["tier"] = "high"
            st["reason"] = f"consecutive_failures({st['consecutive_wo_failures']}>={fail_thr})"
        elif stall_sec >= threshold:
            if st.get("tier") != "high":
                st["escalated_at"] = now_ts
            st["tier"] = "high"
            st["reason"] = f"no_progress_for_{int(stall_sec)}s(threshold={threshold}s)"
        else:
            st["tier"] = "medium"
            st["reason"] = f"within_window({int(stall_sec)}s/{threshold}s)"

    st["stall_threshold_sec"] = threshold
    st["updated_at"] = now_ts
    try:
        _write_state(path, st)
    except Exception:
        pass
    return st


def get_current_tier(
    now: Optional[float] = None,
    state_file: Optional[str] = None,
    stall_threshold_sec: Optional[int] = None,
) -> str:
    """Fast read-only check of the current model tier ('medium' | 'high')."""
    path = get_state_file(state_file)
    st = _read_state(path)
    if not st:
        return "medium"
    if st.get("tier") == "high":
        return "high"
    now_ts = float(now if now is not None else time.time())
    threshold = int(st.get("stall_threshold_sec") or get_stall_threshold_sec(stall_threshold_sec))
    last_ts = float(st.get("last_progress_ts") or now_ts)
    if now_ts - last_ts >= threshold:
        return "high"
    return "medium"
