#!/usr/bin/env python3
"""Deterministic EWO-01..EWO-05 autopilot feeder with Buchak Class-C stop-gates.

Reads Factory 2.0 EWO queue from EVOLUTION_WORK_ORDERS.md, enforces Class-C
stop-gates (Zero-Leak SHA-256 guard, root disk < 78%, backend :8080 UP, stall
limit < 3), queries canonical public APIs (/api/projects/{id}/flow-core and
/api/wishlist), idempotently submits the next EWO as a client wishlist, and
writes a compact digest (<= 25 lines) to docs/reports/AUTOPILOT_DIGEST.md.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

DEFAULT_PROJECT_ID = "a5e92846-907c-4f8a-ae55-f7f85403e7ab"
DEFAULT_BASE_URL = "http://127.0.0.1:8080"
DEFAULT_EWO_FILE = "/opt/EneikProductionSys-v2/docs/factory-2.0/EVOLUTION_WORK_ORDERS.md"
DEFAULT_LEAK_GUARD_SCRIPT = "/opt/EneikProductionSys-v2/scripts/entity_leak_guard.py"
DEFAULT_LEAK_GUARD_PATH = "/opt/EneikProductionSys-v2/docs/factory-2.0/"
DEFAULT_STATE_FILE = "/tmp/eneik_ewo_autopilot.state.json"
DEFAULT_DIGEST_FILE = "docs/reports/AUTOPILOT_DIGEST.md"

DISK_STOP_THRESHOLD_PCT = 78.0
MAX_CONSECUTIVE_STALLS = 3
HTTP_TIMEOUT_SEC = 5
LEAK_GUARD_TIMEOUT_SEC = 15

STALL_STATES = frozenset({"SYSTEM_STALLED", "BLOCKED_BY_FAILED_FRONTIER"})
BLOCKING_FLOW_STATES = frozenset({"SYSTEM_STALLED", "BLOCKED_BY_FAILED_FRONTIER", "DECOMPOSING"})
ACTIVE_WISHLIST_STATUSES = frozenset({"pending", "compiling"})

EWO_HEADER_RE = re.compile(r"^##\s+(EWO-\d+):\s*(.+?)\s*$")
EWO_TAG_RE = re.compile(r"\[(EWO-\d+)\]")


@dataclass(frozen=True)
class EwoItem:
    code: str
    title: str
    worker_scope: str
    meta_audit: str

    def to_wishlist_content(self) -> str:
        parts = [f"[{self.code}] {self.title} (Factory 2.0, branch factory-2.0):"]
        if self.worker_scope:
            parts.append(self.worker_scope)
        if self.meta_audit:
            parts.append(f"Meta-Audit Criteria: {self.meta_audit}")
        return " ".join(parts).strip()


@dataclass(frozen=True)
class FeederConfig:
    project_id: str = DEFAULT_PROJECT_ID
    base_url: str = DEFAULT_BASE_URL
    ewo_file: str = DEFAULT_EWO_FILE
    leak_guard_script: str = DEFAULT_LEAK_GUARD_SCRIPT
    leak_guard_path: str = DEFAULT_LEAK_GUARD_PATH
    state_file: str = DEFAULT_STATE_FILE
    digest_file: str = DEFAULT_DIGEST_FILE
    disk_threshold_pct: float = DISK_STOP_THRESHOLD_PCT
    max_consecutive_stalls: int = MAX_CONSECUTIVE_STALLS
    dry_run: bool = False


def parse_ewo_queue(markdown_text: str) -> list[EwoItem]:
    items: list[EwoItem] = []
    current_code: str | None = None
    current_title = ""
    scope_lines: list[str] = []
    audit_lines: list[str] = []

    def flush() -> None:
        if current_code is not None:
            items.append(
                EwoItem(
                    code=current_code,
                    title=current_title,
                    worker_scope=" ".join(scope_lines).strip(),
                    meta_audit=" ".join(audit_lines).strip(),
                )
            )

    for raw_line in markdown_text.splitlines():
        line = raw_line.strip()
        header = EWO_HEADER_RE.match(line)
        if header:
            flush()
            current_code = header.group(1)
            current_title = header.group(2)
            scope_lines = []
            audit_lines = []
            continue
        if current_code is None or not line:
            continue
        if "Worker Scope" in line:
            cleaned = re.sub(r"^-\s*\*\*Worker Scope[^*]*\*\*\s*", "", line).strip()
            if cleaned:
                scope_lines.append(cleaned)
        elif "Meta-Audit Criteria" in line:
            cleaned = re.sub(r"^-\s*\*\*Meta-Audit Criteria[^*]*\*\*\s*", "", line).strip()
            if cleaned:
                audit_lines.append(cleaned)

    flush()
    return items


def check_root_disk_usage_pct(path: str = "/") -> tuple[float, float]:
    st = os.statvfs(path)
    total_blocks = st.f_blocks
    used_blocks = max(0, total_blocks - st.f_bfree)
    denom = used_blocks + st.f_bavail
    used_pct = (used_blocks / denom * 100.0) if denom > 0 else 100.0
    avail_gb = (st.f_bavail * st.f_frsize) / (1024 ** 3)
    return round(used_pct, 1), round(avail_gb, 2)


def run_entity_leak_guard(script_path: str, target_path: str) -> tuple[int, str]:
    try:
        proc = subprocess.run(
            [sys.executable, script_path, "--path", target_path],
            capture_output=True,
            text=True,
            timeout=LEAK_GUARD_TIMEOUT_SEC,
            check=False,
        )
        output = (proc.stdout or proc.stderr or "").strip()
        return proc.returncode, output
    except Exception as exc:
        return 1, f"guard_exec_error: {exc}"


def http_json(
    method: str,
    url: str,
    payload: dict[str, Any] | None = None,
    timeout: int = HTTP_TIMEOUT_SEC,
) -> tuple[int, Any]:
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    headers = {"Accept": "application/json"}
    if data is not None:
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8", errors="replace")
            return resp.status, json.loads(body) if body.strip() else {}
    except urllib.error.HTTPError as exc:
        body = exc.read().decode("utf-8", errors="replace")
        try:
            parsed = json.loads(body) if body.strip() else {"error": str(exc)}
        except json.JSONDecodeError:
            parsed = {"error": body or str(exc)}
        return exc.code, parsed
    except Exception as exc:
        return 0, {"error": str(exc)}


def load_state(path: str) -> dict[str, Any]:
    p = Path(path)
    if not p.exists():
        return {"consecutive_stalls": 0, "submitted_ewos": {}, "last_decision": None}
    try:
        data = json.loads(p.read_text(encoding="utf-8"))
        if isinstance(data, dict):
            data.setdefault("consecutive_stalls", 0)
            data.setdefault("submitted_ewos", {})
            return data
    except Exception:
        pass
    return {"consecutive_stalls": 0, "submitted_ewos": {}, "last_decision": None}


def save_state(path: str, state: dict[str, Any]) -> None:
    p = Path(path)
    p.parent.mkdir(parents=True, exist_ok=True)
    tmp = p.with_suffix(p.suffix + ".tmp")
    tmp.write_text(json.dumps(state, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    tmp.replace(p)


def find_submitted_ewos(wishlists: list[dict[str, Any]]) -> dict[str, dict[str, str]]:
    found: dict[str, dict[str, str]] = {}
    for item in wishlists:
        content = str(item.get("content") or "")
        match = EWO_TAG_RE.search(content)
        if match:
            code = match.group(1)
            found[code] = {
                "id": str(item.get("id") or ""),
                "status": str(item.get("status") or ""),
            }
    return found


def render_digest(result: dict[str, Any]) -> str:
    counts = result.get("counts") or {}
    submitted = result.get("submitted_ewos") or {}
    submitted_summary = (
        ", ".join(f"{k}({v.get('status', '?')})" for k, v in sorted(submitted.items()))
        if submitted
        else "none"
    )
    lines = [
        "# Factory 2.0 Autopilot Digest (EWO-01..EWO-05)",
        f"- **Timestamp (UTC):** `{result['timestamp']}` (`dry_run={result['dry_run']}`)",
        f"- **Decision:** `{result['decision']}` — {result['reason']}",
        f"- **Project:** `eneik-factory-v2` (`{result['project_id']}`)",
        f"- **Queue:** submitted=[{submitted_summary}] | current=`{result.get('current_ewo') or 'none'}` | next=`{result.get('next_ewo') or 'complete'}`",
        f"- **Flow Core:** `currentState={result.get('current_state', 'UNKNOWN')}`, `blockingReason={result.get('blocking_reason') or 'none'}`",
        (
            "- **Counts:** "
            f"`queued={counts.get('queuedTasks', '?')}`, "
            f"`active={counts.get('activeTasks', '?')}`, "
            f"`review={counts.get('reviewTasks', '?')}`, "
            f"`blocked={counts.get('blockedTasks', '?')}`, "
            f"`failed={counts.get('failedTasksTotal', '?')}`, "
            f"`done={counts.get('doneTasks', '?')}`, "
            f"`mainCiGreen={counts.get('mainCiGreen', '?')}`"
        ),
        (
            "- **Host & Stop-Gates (Class C):** "
            f"`leakGuard={result['gates']['leak_guard']}`, "
            f"`disk={result['gates']['disk_pct']}% ({result['gates']['disk_avail_gb']}G avail, limit <{result['gates']['disk_limit_pct']}%)`, "
            f"`backend={result['gates']['backend']}`, "
            f"`stalls={result['consecutive_stalls']}/{result['max_consecutive_stalls']}`"
        ),
    ]
    if result.get("submitted_wishlist_id"):
        lines.append(f"- **Last Submitted Wishlist:** `{result['submitted_wishlist_id']}`")
    return "\n".join(lines) + "\n"


def run_feeder(
    config: FeederConfig,
    *,
    leak_guard_fn: Callable[[str, str], tuple[int, str]] = run_entity_leak_guard,
    disk_usage_fn: Callable[[str], tuple[float, float]] = check_root_disk_usage_pct,
    http_fn: Callable[[str, str, dict[str, Any] | None], tuple[int, Any]] = http_json,
    now_fn: Callable[[], datetime] = lambda: datetime.now(timezone.utc),
) -> dict[str, Any]:
    timestamp = now_fn().strftime("%Y-%m-%dT%H:%M:%SZ")
    state = load_state(config.state_file)
    consecutive_stalls = int(state.get("consecutive_stalls") or 0)

    ewo_text = Path(config.ewo_file).read_text(encoding="utf-8")
    ewo_queue = parse_ewo_queue(ewo_text)

    gates: dict[str, Any] = {
        "leak_guard": "SKIPPED",
        "disk_pct": None,
        "disk_avail_gb": None,
        "disk_limit_pct": config.disk_threshold_pct,
        "backend": "SKIPPED",
    }

    result: dict[str, Any] = {
        "timestamp": timestamp,
        "dry_run": config.dry_run,
        "project_id": config.project_id,
        "decision": "UNKNOWN",
        "reason": "",
        "current_ewo": None,
        "next_ewo": None,
        "current_state": "UNKNOWN",
        "blocking_reason": "",
        "counts": {},
        "submitted_ewos": {},
        "submitted_wishlist_id": None,
        "consecutive_stalls": consecutive_stalls,
        "max_consecutive_stalls": config.max_consecutive_stalls,
        "gates": gates,
    }

    def finalize() -> dict[str, Any]:
        state["last_timestamp"] = timestamp
        state["last_decision"] = result["decision"]
        state["last_reason"] = result["reason"]
        state["consecutive_stalls"] = result["consecutive_stalls"]
        if not config.dry_run:
            save_state(config.state_file, state)
        if config.digest_file:
            digest_path = Path(config.digest_file)
            digest_path.parent.mkdir(parents=True, exist_ok=True)
            digest_path.write_text(render_digest(result), encoding="utf-8")
        return result

    # Class-C Stop-Gate 1: Zero-Leak SHA-256 guard
    rc, guard_out = leak_guard_fn(config.leak_guard_script, config.leak_guard_path)
    gates["leak_guard"] = "CLEAN" if rc == 0 else f"FAIL(rc={rc})"
    if rc != 0:
        result["decision"] = "STOP_LEAK_DETECTED"
        result["reason"] = f"entity_leak_guard failed (rc={rc}): {guard_out[:180]}"
        return finalize()

    # Class-C Stop-Gate 2: Root disk < 78%
    disk_pct, disk_avail_gb = disk_usage_fn("/")
    gates["disk_pct"] = disk_pct
    gates["disk_avail_gb"] = disk_avail_gb
    if disk_pct >= config.disk_threshold_pct:
        result["decision"] = "STOP_DISK_CRITICAL"
        result["reason"] = f"root disk {disk_pct}% >= {config.disk_threshold_pct}%"
        return finalize()

    # Class-C Stop-Gate 3: Backend :8080 health UP
    base = config.base_url.rstrip("/")
    health_code, health_body = http_fn("GET", f"{base}/actuator/health", None)
    health_ok = (
        health_code == 200
        and isinstance(health_body, dict)
        and health_body.get("springBootStatus") == "UP"
    )
    gates["backend"] = "UP" if health_ok else f"DOWN(http={health_code})"
    if not health_ok:
        result["decision"] = "STOP_BACKEND_DOWN"
        result["reason"] = f"/actuator/health returned http={health_code}, body={str(health_body)[:160]}"
        return finalize()

    # Read wishlists (public canonical API)
    wl_url = f"{base}/api/wishlist?{urllib.parse.urlencode({'projectId': config.project_id})}"
    wl_code, wl_body = http_fn("GET", wl_url, None)
    if wl_code != 200 or not isinstance(wl_body, list):
        result["decision"] = "STOP_BACKEND_DOWN"
        result["reason"] = f"GET /api/wishlist failed: http={wl_code}"
        return finalize()

    # Read flow-core (public canonical API; never call /internal/tasks/status-counts)
    fc_url = f"{base}/api/projects/{config.project_id}/flow-core"
    fc_code, fc_body = http_fn("GET", fc_url, None)
    if fc_code != 200 or not isinstance(fc_body, dict):
        result["decision"] = "STOP_BACKEND_DOWN"
        result["reason"] = f"GET /api/projects/{{id}}/flow-core failed: http={fc_code}"
        return finalize()

    snapshot = fc_body.get("snapshot") if isinstance(fc_body.get("snapshot"), dict) else fc_body
    current_state = str(snapshot.get("currentState") or "UNKNOWN")
    blocking_reason = str(snapshot.get("blockingReason") or "")
    counts = snapshot.get("counts") if isinstance(snapshot.get("counts"), dict) else {}

    result["current_state"] = current_state
    result["blocking_reason"] = blocking_reason
    result["counts"] = counts

    submitted_ewos = find_submitted_ewos(wl_body)
    result["submitted_ewos"] = submitted_ewos
    submitted_codes = set(submitted_ewos.keys())
    if submitted_codes:
        ordered_submitted = [item.code for item in ewo_queue if item.code in submitted_codes]
        result["current_ewo"] = ordered_submitted[-1] if ordered_submitted else sorted(submitted_codes)[-1]

    next_item = next((item for item in ewo_queue if item.code not in submitted_codes), None)
    result["next_ewo"] = next_item.code if next_item else None

    # Stall tracking & Class-C Stop-Gate 4: 3 consecutive stalls
    if current_state in STALL_STATES:
        consecutive_stalls += 1
        result["consecutive_stalls"] = consecutive_stalls
        if consecutive_stalls >= config.max_consecutive_stalls:
            result["decision"] = "STOP_STALL_LIMIT"
            result["reason"] = (
                f"{current_state} observed {consecutive_stalls} consecutive times "
                f"(limit={config.max_consecutive_stalls}); branch paused"
            )
            return finalize()
        result["decision"] = "WAITING_STALL_INCIDENT"
        result["reason"] = (
            f"{current_state} incident {consecutive_stalls}/{config.max_consecutive_stalls}"
            + (f" ({blocking_reason})" if blocking_reason else "")
        )
        return finalize()

    # Normal (non-stalled) state resets consecutive stall counter
    result["consecutive_stalls"] = 0

    if next_item is None:
        result["decision"] = "ALL_EWO_SUBMITTED"
        result["reason"] = f"All {len(ewo_queue)} EWO items are already submitted"
        return finalize()

    # Check queue readiness conditions
    blockers: list[str] = []
    active_wishlists = [
        w for w in wl_body if str(w.get("status") or "").lower() in ACTIVE_WISHLIST_STATUSES
    ]
    if active_wishlists:
        blockers.append(f"active_wishlists={len(active_wishlists)}")

    for key in ("queuedTasks", "activeTasks", "reviewTasks", "blockedTasks", "failedTasksTotal"):
        val = int(counts.get(key, 0) or 0)
        if val != 0:
            blockers.append(f"{key}={val}")

    if counts.get("mainCiGreen") is not True:
        blockers.append(f"mainCiGreen={counts.get('mainCiGreen')}")

    if current_state in BLOCKING_FLOW_STATES:
        blockers.append(f"currentState={current_state}")

    if blockers:
        result["decision"] = "WAITING"
        result["reason"] = f"Holding {next_item.code}: " + ", ".join(blockers)
        return finalize()

    payload = {
        "projectId": config.project_id,
        "source": "client",
        "sourceRoleTag": None,
        "content": next_item.to_wishlist_content(),
    }

    if config.dry_run:
        result["decision"] = "DRY_RUN_WOULD_SUBMIT"
        result["reason"] = f"Queue clear; dry-run would submit {next_item.code}"
        return finalize()

    post_code, post_body = http_fn("POST", f"{base}/api/wishlist", payload)
    if post_code not in (200, 201):
        result["decision"] = "SUBMIT_FAILED"
        result["reason"] = f"POST /api/wishlist for {next_item.code} returned http={post_code}"
        return finalize()

    wl_id = str(post_body.get("id") or "") if isinstance(post_body, dict) else ""
    result["submitted_wishlist_id"] = wl_id
    result["current_ewo"] = next_item.code
    result["submitted_ewos"][next_item.code] = {"id": wl_id, "status": "pending"}
    state.setdefault("submitted_ewos", {})[next_item.code] = {
        "id": wl_id,
        "submitted_at": timestamp,
    }
    result["decision"] = "SUBMITTED"
    result["reason"] = f"Submitted {next_item.code} as wishlist {wl_id or 'created'}"
    return finalize()


def parse_args(argv: list[str] | None = None) -> FeederConfig:
    parser = argparse.ArgumentParser(description="EWO-01..EWO-05 deterministic autopilot feeder")
    parser.add_argument("--project-id", default=DEFAULT_PROJECT_ID)
    parser.add_argument("--base-url", default=DEFAULT_BASE_URL)
    parser.add_argument("--ewo-file", default=DEFAULT_EWO_FILE)
    parser.add_argument("--leak-guard-script", default=DEFAULT_LEAK_GUARD_SCRIPT)
    parser.add_argument("--leak-guard-path", default=DEFAULT_LEAK_GUARD_PATH)
    parser.add_argument("--state-file", default=DEFAULT_STATE_FILE)
    parser.add_argument("--digest-file", default=DEFAULT_DIGEST_FILE)
    parser.add_argument("--disk-threshold-pct", type=float, default=DISK_STOP_THRESHOLD_PCT)
    parser.add_argument("--max-stalls", type=int, default=MAX_CONSECUTIVE_STALLS)
    parser.add_argument("--dry-run", action="store_true")
    ns = parser.parse_args(argv)
    return FeederConfig(
        project_id=ns.project_id,
        base_url=ns.base_url,
        ewo_file=ns.ewo_file,
        leak_guard_script=ns.leak_guard_script,
        leak_guard_path=ns.leak_guard_path,
        state_file=ns.state_file,
        digest_file=ns.digest_file,
        disk_threshold_pct=ns.disk_threshold_pct,
        max_consecutive_stalls=ns.max_stalls,
        dry_run=ns.dry_run,
    )


def main(argv: list[str] | None = None) -> int:
    config = parse_args(argv)
    result = run_feeder(config)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    if result["decision"].startswith("STOP_") or result["decision"] == "SUBMIT_FAILED":
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
