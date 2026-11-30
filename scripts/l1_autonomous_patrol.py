#!/usr/bin/env python3
"""2-Hour Autonomous L1 Philosopher Super-Factory Patrol (Over-Factory Watchdog).

Runs every 2 hours via systemd (`eneik-l1-patrol.timer`) independently of
`eneik-autonomous-factory.service` so that even when the factory relay is idle
in `STATUS: AUDIT_READY`, the top-level L1 Philosopher periodically verifies
real autonomous progress on the active product (`eneik-factory-v2`), scans
backend logs for deterministic-worker / legacy-gate regressions, updates
systemic model escalation (`eneik_model_escalation`), and wakes L1 to issue a
targeted Work Order for L2 whenever progress stalls or blockers recur.
"""

from __future__ import annotations

import argparse
import fcntl
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import autonomous_factory_relay as relay
import eneik_budget_guard as budget_guard
import eneik_model_escalation as model_escalation
import idle_downtime_audit as downtime_audit

REPO_DIR = Path(os.environ.get("ENEIK_REPO_DIR", "/opt/EneikProductionSys"))
MANAGER_STATE_FILE = REPO_DIR / "docs" / "reports" / "MANAGER_STATE.md"
PATROL_LOG_MD = REPO_DIR / "docs" / "reports" / "L1_PATROL_LOG.md"
PATROL_STATE_FILE = Path(os.environ.get("ENEIK_L1_PATROL_STATE_FILE", "/var/lib/eneik_l1_patrol_state.json"))
PATROL_LOCK_FILE = Path(os.environ.get("ENEIK_L1_PATROL_LOCK_FILE", "/var/lib/eneik_l1_patrol.lock"))
WORK_ORDER_STATE_FILE = Path(os.environ.get("ENEIK_WO_STATE_FILE", "/var/lib/eneik_work_order_relay.state.json"))

BASE_URL = os.environ.get("ENEIK_BASE_URL", "http://127.0.0.1:8080")
JUDGMENT_HEALTH_URL = os.environ.get("ENEIK_JUDGMENT_HEALTH_URL", "http://127.0.0.1:8093/health")
BRIDGE_HEALTH_URL = os.environ.get("ENEIK_BRIDGE_HEALTH_URL", "http://127.0.0.1:8095/health")
AUTH_TOKEN = os.environ.get("ENEIK_API_KEY", relay.AUTH_TOKEN)
BACKEND_CONTAINER = os.environ.get("ENEIK_BACKEND_CONTAINER", "eneikproductionsys-backend-1")
PATROL_WINDOW_SEC = int(os.environ.get("ENEIK_L1_PATROL_WINDOW_SEC", "5400"))  # 1.5h min delta window for 2h timer

BLOCKER_PATTERNS: list[tuple[str, re.Pattern[str], int]] = [
    # (category, regex, severity_threshold_to_trigger)
    (
        "owner_mismatch",
        re.compile(r"owner_mismatch|Refusing to merge PR|does not contain Jules session token", re.IGNORECASE),
        1,
    ),
    (
        "pr_gc_kill",
        re.compile(r"Orphaned PR without active task|Closing stagnated PR|marked as stagnated", re.IGNORECASE),
        2,
    ),
    (
        "scope_rejection",
        re.compile(r"SCOPE_INSUFFICIENT|FileScopeEnforcer.*(?:reject|denied|violation|outside)", re.IGNORECASE),
        2,
    ),
    (
        "json_parse_error",
        re.compile(
            r"Unexpected end-of-input|JsonParseException|Illegal unquoted character|LazyTruncationDetectedException",
            re.IGNORECASE,
        ),
        2,
    ),
    (
        "auth_or_git_error",
        re.compile(
            r"401 Unauthorized|no history in common|422 Unprocessable|remote\.origin\.url|fatal: not a git repository",
            re.IGNORECASE,
        ),
        2,
    ),
    (
        "db_or_pool_error",
        re.compile(r"HikariPool.*timed out|SQL Error:|Value too long for column", re.IGNORECASE),
        1,
    ),
    (
        "runtime_stall",
        re.compile(r"SYSTEM_STALLED|STALL_BOTTLENECK", re.IGNORECASE),
        1,
    ),
]


def utc_now_str(now: float | None = None) -> str:
    ts = now if now is not None else time.time()
    return datetime.fromtimestamp(ts, tz=timezone.utc).strftime("%Y-%m-%d %H:%M:%S UTC")


def log(msg: str) -> None:
    print(f"[{utc_now_str()}] [L1-Patrol] {msg}", flush=True)


def _http_get_json(url: str, headers: dict[str, str] | None = None, timeout: int = 8) -> tuple[bool, Any]:
    req = urllib.request.Request(url, headers=headers or {"Accept": "application/json"}, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="ignore")
            if not raw.strip():
                return 200 <= resp.status < 300, {}
            try:
                return 200 <= resp.status < 300, json.loads(raw)
            except Exception:
                return 200 <= resp.status < 300, {"raw": raw[:200]}
    except Exception as exc:
        return False, {"error": str(exc)[:200]}


def _read_json(path: Path) -> dict[str, Any]:
    try:
        if path.exists():
            data = json.loads(path.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                return data
    except Exception:
        pass
    return {}


def _atomic_write_json(path: Path, data: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_path = tempfile.mkstemp(prefix=f".{path.name}.", dir=str(path.parent))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            json.dump(data, fh, ensure_ascii=False, indent=2)
            fh.write("\n")
        os.chmod(tmp_path, 0o644)
        os.replace(tmp_path, path)
    finally:
        if os.path.exists(tmp_path):
            os.unlink(tmp_path)


def parse_blocker_hits(log_text: str, max_samples: int = 2) -> dict[str, dict[str, Any]]:
    """Scans backend logs for recurring deterministic/legacy blocker signatures."""
    hits: dict[str, dict[str, Any]] = {}
    if not log_text:
        return hits
    for raw_line in log_text.splitlines():
        line = raw_line.strip()
        if not line:
            continue
        for category, pattern, threshold in BLOCKER_PATTERNS:
            if pattern.search(line):
                entry = hits.setdefault(category, {"count": 0, "threshold": threshold, "samples": []})
                entry["count"] += 1
                samples = entry["samples"]
                clipped = line[:220]
                if len(samples) < max_samples:
                    samples.append(clipped)
                else:
                    samples[-1] = clipped
    return hits


def check_host_resources(run_prune: bool = True) -> dict[str, Any]:
    st = os.statvfs("/")
    free_gb = (st.f_bavail * st.f_frsize) / (1024**3)
    total_gb = (st.f_blocks * st.f_frsize) / (1024**3)
    used_pct = round(((total_gb - free_gb) / total_gb) * 100.0, 1) if total_gb > 0 else 0.0
    pruned = False
    if run_prune and used_pct >= 68.0:
        log(f"Диск {used_pct}% >= 68% — запуск гигиены Docker (builder/image prune)...")
        subprocess.run(["docker", "builder", "prune", "-f"], capture_output=True, timeout=60)
        subprocess.run(["docker", "image", "prune", "-f"], capture_output=True, timeout=60)
        pruned = True
        st2 = os.statvfs("/")
        free_gb = (st2.f_bavail * st2.f_frsize) / (1024**3)
        used_pct = round(((total_gb - free_gb) / total_gb) * 100.0, 1) if total_gb > 0 else used_pct

    mem_avail_mb = None
    try:
        for line in Path("/proc/meminfo").read_text(encoding="utf-8").splitlines():
            if line.startswith("MemAvailable:"):
                mem_avail_mb = int(line.split()[1]) // 1024
                break
    except Exception:
        pass
    return {
        "disk_used_pct": used_pct,
        "disk_free_gb": round(free_gb, 1),
        "mem_avail_mb": mem_avail_mb,
        "pruned": pruned,
    }


def is_relay_agent_running() -> bool:
    """Returns True if autonomous_factory_relay.py currently has a live child agy/sudo process."""
    try:
        out = subprocess.check_output(
            ["ps", "-eo", "pid=,ppid=,args="],
            text=True,
            timeout=5,
        )
    except Exception:
        return False

    relay_pids: set[int] = set()
    procs: list[tuple[int, int, str]] = []
    for line in out.splitlines():
        parts = line.strip().split(None, 2)
        if len(parts) < 3:
            continue
        try:
            pid = int(parts[0])
            ppid = int(parts[1])
        except ValueError:
            continue
        args = parts[2]
        procs.append((pid, ppid, args))
        if "autonomous_factory_relay.py" in args:
            relay_pids.add(pid)

    if not relay_pids:
        return False

    # Walk descendants of autonomous_factory_relay.py
    descendants = set(relay_pids)
    changed = True
    while changed:
        changed = False
        for pid, ppid, _ in procs:
            if ppid in descendants and pid not in descendants:
                descendants.add(pid)
                changed = True

    for pid, ppid, args in procs:
        if pid in descendants and pid not in relay_pids:
            if "agy" in args or "mvn" in args or "docker" in args:
                return True
    return False


def fetch_backend_logs(since: str = "2h", tail: int = 800) -> str:
    try:
        proc = subprocess.run(
            ["docker", "logs", "--since", since, "--tail", str(tail), BACKEND_CONTAINER],
            capture_output=True,
            text=True,
            timeout=15,
        )
        return (proc.stdout or "") + "\n" + (proc.stderr or "")
    except Exception as exc:
        return f"DOCKER_LOGS_ERROR: {exc}"


def collect_patrol_snapshot(now: float | None = None, run_prune: bool = True) -> dict[str, Any]:
    now_ts = float(now if now is not None else time.time())
    active_pid = model_escalation.get_active_project_id()
    resources = check_host_resources(run_prune=run_prune)

    api_headers = {"X-API-Key": AUTH_TOKEN, "Accept": "application/json"}
    backend_ok, backend_body = _http_get_json(f"{BASE_URL}/actuator/health")
    judgment_ok, judgment_body = _http_get_json(JUDGMENT_HEALTH_URL)
    bridge_ok, bridge_body = _http_get_json(BRIDGE_HEALTH_URL)

    services = {
        "backend": {
            "ok": bool(backend_ok and str((backend_body or {}).get("status", "")).upper() == "UP"),
            "detail": (backend_body or {}).get("status") or (backend_body or {}).get("error") or "unknown",
        },
        "judgment_proxy": {
            "ok": bool(judgment_ok and str((judgment_body or {}).get("status", "")).lower() in ("ok", "up")),
            "detail": (judgment_body or {}).get("status") or (judgment_body or {}).get("error") or "unknown",
        },
        "sovereign_bridge": {
            "ok": bool(bridge_ok and str((bridge_body or {}).get("status", "")).lower() in ("ok", "up")),
            "detail": (bridge_body or {}).get("status") or (bridge_body or {}).get("error") or "unknown",
        },
    }

    flow_ok, flow_data = _http_get_json(f"{BASE_URL}/api/projects/{active_pid}/flow-core", headers=api_headers)
    snap = (flow_data.get("snapshot") or {}) if flow_ok and isinstance(flow_data, dict) else {}
    counts_ok, task_counts = _http_get_json(
        f"{BASE_URL}/internal/tasks/status-counts?projectId={active_pid}",
        headers=api_headers,
    )
    if not (counts_ok and isinstance(task_counts, dict)):
        task_counts = {}

    done = int(task_counts.get("done", 0) or 0)
    pending_review = int(task_counts.get("pending_review", 0) or 0)
    claimed = int(task_counts.get("claimed", 0) or 0)
    in_progress = int(task_counts.get("in_progress", 0) or 0)
    queued = int(task_counts.get("queued", 0) or 0)
    blocked = int(task_counts.get("blocked", 0) or 0)
    failed = int(task_counts.get("failed", 0) or 0)

    log_text = fetch_backend_logs(since="2h", tail=1000)
    blockers = parse_blocker_hits(log_text)
    code_hash, code_ts = model_escalation.get_latest_code_commit(str(REPO_DIR))

    return {
        "timestamp": now_ts,
        "timestamp_utc": utc_now_str(now_ts),
        "project_id": active_pid,
        "resources": resources,
        "services": services,
        "flow": {
            "current_state": snap.get("currentState"),
            "value_status": snap.get("valueStatus"),
            "blocking_reason": snap.get("blockingReason"),
        },
        "tasks": {
            "done": done,
            "pending_review": pending_review,
            "claimed": claimed,
            "in_progress": in_progress,
            "queued": queued,
            "blocked": blocked,
            "failed": failed,
            "open_work": pending_review + claimed + in_progress + queued + blocked,
            "progress_total": done + pending_review,
        },
        "blockers": blockers,
        "latest_code_commit": code_hash,
        "latest_code_commit_ts": code_ts,
    }


def evaluate_patrol_decision(
    snapshot: dict[str, Any],
    prev_state: dict[str, Any],
    manager_state_text: str,
    wo_state: dict[str, Any],
    *,
    relay_busy: bool = False,
    factory_paused: bool = False,
    patrol_window_sec: int = PATROL_WINDOW_SEC,
) -> tuple[str, list[str]]:
    """Pure decision function for the 2-hour L1 patrol.

    Returns `(action, reasons)` where action is one of:
      - `skip_paused`
      - `skip_disk_critical`
      - `skip_relay_busy`
      - `skip_wo_active`
      - `wake_l1_deadlock`
      - `wake_l1_diagnose`
      - `healthy_noop`
    """
    if factory_paused:
        return "skip_paused", ["factory_paused"]

    disk_pct = float((snapshot.get("resources") or {}).get("disk_used_pct") or 0.0)
    if disk_pct >= 80.0:
        return "skip_disk_critical", [f"disk_critical({disk_pct}%)"]

    if relay_busy:
        return "skip_relay_busy", ["relay_agent_running"]

    now_ts = float(snapshot.get("timestamp") or time.time())
    wo_active = relay.has_active_work_order(manager_state_text)
    if wo_active:
        attempts = int((wo_state or {}).get("attempts") or 0)
        last_wo_ts = float((wo_state or {}).get("last") or 0.0)
        code_ts = float(snapshot.get("latest_code_commit_ts") or 0.0)
        if attempts >= 3:
            return "wake_l1_deadlock", [f"wo_exhausted(attempts={attempts})"]
        if last_wo_ts > 0 and (now_ts - last_wo_ts) >= 7200 and (code_ts == 0 or (now_ts - code_ts) >= 7200):
            return "wake_l1_deadlock", [f"wo_stalled_for_{int(now_ts - last_wo_ts)}s"]
        return "skip_wo_active", ["active_work_order_managed_by_relay"]

    reasons: list[str] = []

    services = snapshot.get("services") or {}
    for svc_name, svc_info in services.items():
        if not bool((svc_info or {}).get("ok")):
            reasons.append(f"service_unhealthy:{svc_name}({(svc_info or {}).get('detail')})")

    if disk_pct >= 75.0:
        reasons.append(f"disk_high({disk_pct}%)")

    blockers = snapshot.get("blockers") or {}
    for cat, info in blockers.items():
        cnt = int((info or {}).get("count") or 0)
        thr = int((info or {}).get("threshold") or 2)
        if cnt >= thr:
            reasons.append(f"blocker:{cat}({cnt}x)")

    flow = snapshot.get("flow") or {}
    cur_state = str(flow.get("current_state") or "")
    tasks = snapshot.get("tasks") or {}
    done = int(tasks.get("done") or 0)
    open_work = int(tasks.get("open_work") or 0)
    pending_review = int(tasks.get("pending_review") or 0)

    if cur_state in ("SYSTEM_STALLED", "BLOCKED_BY_FAILED_FRONTIER"):
        reasons.append(f"flow_state:{cur_state}")

    prev_ts = float((prev_state or {}).get("last_checked_ts") or 0.0)
    prev_done = int((prev_state or {}).get("last_done") or 0)
    elapsed = now_ts - prev_ts if prev_ts > 0 else 0.0
    delta_done = done - prev_done if prev_ts > 0 else 0

    if open_work > 0 and prev_ts > 0 and elapsed >= patrol_window_sec and delta_done <= 0:
        reasons.append(
            f"product_stalled_no_merges(done={done},delta_done={delta_done},review={pending_review},open={open_work},elapsed={int(elapsed)}s)"
        )

    if reasons:
        return "wake_l1_diagnose", reasons

    return "healthy_noop", [f"flow_healthy(done={done},delta_done={delta_done},open={open_work},state={cur_state})"]


def build_l1_patrol_prompt(
    action: str,
    reasons: list[str],
    snapshot: dict[str, Any],
    escalation_state: dict[str, Any],
) -> str:
    tasks = snapshot.get("tasks") or {}
    flow = snapshot.get("flow") or {}
    res = snapshot.get("resources") or {}
    svcs = snapshot.get("services") or {}
    blockers = snapshot.get("blockers") or {}

    blocker_lines = []
    for cat, info in blockers.items():
        samples = " | ".join(info.get("samples") or [])
        blocker_lines.append(f"  - {cat}: {info.get('count')}x — {samples}")
    blockers_block = "\n".join(blocker_lines) if blocker_lines else "  - нет совпадений по стандартным сигнатурам (проверь свежие логи docker logs вручную)"

    return (
        "Ты — L1 Философ (Менеджер-архитектор, верхний надфабричный уровень) EneikProductionSys.\n"
        "Сработал АВТОНОМНЫЙ 2-ЧАСОВОЙ ПАТРУЛЬ (`eneik-l1-patrol.timer`), утверждённый Оператором Дмитрием Ефремовым.\n"
        f"Триггер патруля: `{action}` | Причины: {', '.join(reasons)}\n"
        f"Текущий уровень эскалации моделей: `{escalation_state.get('tier')}` ({escalation_state.get('reason')})\n\n"
        "### Объективный снимок на момент патруля:\n"
        f"- Время: {snapshot.get('timestamp_utc')}\n"
        f"- Хост: диск `/` = {res.get('disk_used_pct')}% ({res.get('disk_free_gb')} GB свободно), RAM avail = {res.get('mem_avail_mb')} MB\n"
        f"- Сервисы: backend={svcs.get('backend', {}).get('detail')}, judgment={svcs.get('judgment_proxy', {}).get('detail')}, bridge={svcs.get('sovereign_bridge', {}).get('detail')}\n"
        f"- Активный продукт `eneik-factory-v2` (`{snapshot.get('project_id')}`): "
        f"state={flow.get('current_state')}, valueStatus={flow.get('value_status')}, blockingReason={flow.get('blocking_reason')}\n"
        f"- Задачи: done={tasks.get('done')}, pending_review={tasks.get('pending_review')}, "
        f"claimed={tasks.get('claimed')}, in_progress={tasks.get('in_progress')}, queued={tasks.get('queued')}, blocked={tasks.get('blocked')}, failed={tasks.get('failed')}\n"
        f"- Сигнатуры блокеров в `eneikproductionsys-backend-1` за 2ч:\n{blockers_block}\n\n"
        "### Твой протокол действий (строго за один проход, БЕЗ schedule/таймеров):\n"
        "1. Прочти `docs/reports/MANAGER_STATE.md`, `docs/reports/PROGRAMMER_STATE.md` и проверь живые логи `docker logs --since 2h --tail 150 eneikproductionsys-backend-1`.\n"
        "2. Особое внимание удели последствиям чрезмерной детерминизации воркеров (legacy-проверки веток/токенов Jules, жёсткие scope-фильтры, парсинг JSON, ложные закрытия PR сборщиком, зависания ревью/мержа, ошибки онбординга/аудитора).\n"
        "3. КАТЕГОРИЧЕСКИ НЕ ПРАВЬ репозиторий продукта руками (`GEMINI.md` §0) — чиним ТОЛЬКО механизмы станка `EneikProductionSys`.\n"
        "4. Если подтверждён реальный системный блокер станка или тупик WO:\n"
        "   - Допиши ровно ОДИН точный P0/P1 Work Order в `docs/reports/PROGRAMMER_DIRECTIVES.md` (с попперовскими тест-заслонами `Gate`).\n"
        "   - Обнови `docs/reports/MANAGER_STATE.md` (<= 20 строк) с заголовком `# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — ...` (сняв `AUDIT_READY`).\n"
        "   - Допиши краткую строку в `docs/reports/L1_PATROL_LOG.md`.\n"
        "   - Сделай `git commit` только по обновлённым `docs/reports/...` (`git add docs/reports/MANAGER_STATE.md docs/reports/PROGRAMMER_DIRECTIVES.md docs/reports/L1_PATROL_LOG.md`).\n"
        "5. Если это не дефект станка (например, все PR уже мёржатся или идёт легитимная работа воркеров) — НЕ создавай фиктивный WO; запиши честный вердикт в `docs/reports/L1_PATROL_LOG.md`.\n"
        "6. КРИТИЧЕСКИ ВАЖНО (ANTI-HANG): НИКОГДА не вызывай инструмент `schedule` или таймеры — просто заверши ход."
    )


def append_patrol_log_md(line: str, path: Path = PATROL_LOG_MD, max_lines: int = 180) -> None:
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        header = "# Автономный 2-часовой патруль L1 Философа (`eneik-l1-patrol.timer`)\n\n"
        existing_lines: list[str] = []
        if path.exists():
            raw = path.read_text(encoding="utf-8").splitlines()
            existing_lines = [ln for ln in raw if ln.startswith("- ")]
        existing_lines.append(line)
        kept = existing_lines[-max_lines:]
        path.write_text(header + "\n".join(kept) + "\n", encoding="utf-8")
    except Exception as exc:
        log(f"Предупреждение записи {path}: {exc}")


def arm_relay_for_l2(wo_state_file: Path = WORK_ORDER_STATE_FILE) -> None:
    """Resets WORK_ORDER_STATE_FILE to pending_stage=l2 so autonomous_factory_relay dispatches L2 immediately."""
    _atomic_write_json(
        wo_state_file,
        {"pending_stage": "l2", "attempts": 0, "last": 0, "cooldown_until": 0},
    )


def run_patrol(dry_run: bool = False) -> dict[str, Any]:
    PATROL_LOCK_FILE.parent.mkdir(parents=True, exist_ok=True)
    with open(PATROL_LOCK_FILE, "a+", encoding="utf-8") as lock_fh:
        try:
            fcntl.flock(lock_fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            log("Другой экземпляр L1-патруля уже выполняется — выход.")
            return {"action": "skip_locked", "reasons": ["patrol_already_running"]}

        now_ts = time.time()
        prev_state = _read_json(PATROL_STATE_FILE)
        wo_state = _read_json(WORK_ORDER_STATE_FILE)
        snapshot = collect_patrol_snapshot(now=now_ts, run_prune=not dry_run)

        # Always refresh systemic stall-to-High model escalation from live product + code metrics
        if dry_run:
            escalation_state = {
                "tier": model_escalation.get_current_tier(now=now_ts),
                "reason": _read_json(Path(model_escalation.get_state_file())).get("reason", "read_only"),
            }
        else:
            escalation_state = model_escalation.evaluate_escalation(
                now=now_ts,
                code_commit=snapshot.get("latest_code_commit") or None,
                code_commit_ts=snapshot.get("latest_code_commit_ts") or None,
                product_progress_count=snapshot["tasks"]["progress_total"],
                consecutive_failures=int(wo_state.get("attempts") or 0),
                repo_dir=str(REPO_DIR),
            )

        paused, pause_reason = budget_guard.is_factory_paused()
        relay_busy = is_relay_agent_running()
        manager_state_text = relay.read_manager_state(str(MANAGER_STATE_FILE))

        action, reasons = evaluate_patrol_decision(
            snapshot,
            prev_state,
            manager_state_text,
            wo_state,
            relay_busy=relay_busy,
            factory_paused=paused,
        )

        result: dict[str, Any] = {
            "timestamp_utc": snapshot["timestamp_utc"],
            "action": action,
            "reasons": reasons,
            "escalation_tier": escalation_state.get("tier"),
            "escalation_reason": escalation_state.get("reason"),
            "tasks": snapshot["tasks"],
            "flow": snapshot["flow"],
            "resources": snapshot["resources"],
            "blockers": {k: v["count"] for k, v in (snapshot.get("blockers") or {}).items()},
            "dry_run": dry_run,
        }

        # --- Систематический аудит простоев > 5ч (директива Оператора 2026-11-30) -------------
        # Каждый эпизод без объективного прогресса продукта >= 5ч обязан быть объяснён
        # (реестр /var/lib/eneik_downtime_ledger.json + docs/reports/DOWNTIME_AUDIT.md) и
        # пробить суточный лимит тиков релея через emergency-кредиты, чтобы станок не
        # «молча ждал полуночи» (инцидент 08:52 → 16:32 UTC 2026-11-30).
        downtime_res: dict[str, Any] = {}
        try:
            downtime_res = downtime_audit.run_audit(
                now_ts=now_ts,
                use_network=not dry_run,
                persist=not dry_run,
                services=snapshot.get("services") or {},
            )
        except Exception as exc:  # noqa: BLE001
            log(f"DOWNTIME_AUDIT failed: {type(exc).__name__}: {str(exc)[:200]}")
        active_dt = (downtime_res or {}).get("active_episode")
        if active_dt:
            dt_dur = int(active_dt.get("duration_sec") or 0)
            dt_codes = list(active_dt.get("cause_codes") or [])
            log(
                f"DOWNTIME_EPISODE id={active_dt.get('id')} duration={dt_dur}s "
                f"({dt_dur // 3600}ч{dt_dur % 3600 // 60:02d}м) causes={','.join(dt_codes)}"
            )
            result["downtime_episode"] = {
                "id": active_dt.get("id"),
                "started_utc": active_dt.get("started_utc"),
                "duration_sec": dt_dur,
                "causes": dt_codes,
            }
            if (downtime_res or {}).get("requires_escalation"):
                if action in ("healthy_noop", "skip_wo_active"):
                    action = "wake_l1_deadlock"
                reasons = list(reasons) + [f"downtime_episode_{dt_dur}s"]
                result["action"] = action
                result["reasons"] = reasons
                if not dry_run:
                    grant = budget_guard.grant_emergency_relay_credits(
                        6,
                        reason=f"confirmed_idle_stall {dt_dur}s causes={','.join(dt_codes)}",
                        episode_id=str(active_dt.get("id")),
                    )
                    log(
                        f"EMERGENCY_CREDITS granted={grant.get('granted')} "
                        f"credits_left={grant.get('credits_left')} "
                        f"today={grant.get('granted_today')}/{grant.get('limit')}"
                    )

        log(
            f"Решение={action} | tier={escalation_state.get('tier')} | "
            f"done={snapshot['tasks']['done']} review={snapshot['tasks']['pending_review']} "
            f"queued={snapshot['tasks']['queued']} | причины={'; '.join(reasons)}"
        )

        if dry_run:
            return result

        woke_ok = None
        if action in ("wake_l1_diagnose", "wake_l1_deadlock"):
            b_dec, _, b_detail = budget_guard.check_relay_budget()
            if b_dec == "paused":
                log(f"BUDGET_GUARD paused ({b_detail}) — пробуждение L1 пропущено.")
                result["action"] = "skip_paused"
            elif b_dec == "daily_cap":
                log(f"BUDGET_GUARD daily_cap ({b_detail}) — пробуждение L1 отложено до нового лимита.")
                result["action"] = "skip_daily_cap"
            else:
                prompt = build_l1_patrol_prompt(action, reasons, snapshot, escalation_state)
                log(f"Пробуждение L1 Философа (remotecli2, tier={escalation_state.get('tier')})...")
                ok, out = relay.run_agent_command("remotecli2", prompt, timeout_seconds=720)
                woke_ok = ok
                result["l1_wake_ok"] = ok
                if ok:
                    new_manager_text = relay.read_manager_state(str(MANAGER_STATE_FILE))
                    if relay.has_active_work_order(new_manager_text):
                        arm_relay_for_l2(WORK_ORDER_STATE_FILE)
                        log("L1 выдал ACTIVE_AUTONOMOUS_WORK_ORDER — WORK_ORDER_STATE сброшен в pending_stage=l2.")
                else:
                    log(f"Пробуждение L1 завершилось ошибкой: {str(out)[:240]}")

        # Persist patrol baseline state
        new_state = {
            "last_checked_ts": now_ts,
            "last_checked_utc": snapshot["timestamp_utc"],
            "last_done": snapshot["tasks"]["done"],
            "last_pending_review": snapshot["tasks"]["pending_review"],
            "last_open_work": snapshot["tasks"]["open_work"],
            "last_action": result["action"],
            "last_reasons": reasons,
            "last_l1_wake_ts": now_ts if woke_ok is not None else float(prev_state.get("last_l1_wake_ts") or 0.0),
            "last_l1_wake_ok": woke_ok if woke_ok is not None else prev_state.get("last_l1_wake_ok"),
            "escalation_tier": escalation_state.get("tier"),
        }
        _atomic_write_json(PATROL_STATE_FILE, new_state)

        md_line = (
            f"- `{snapshot['timestamp_utc']}` | `{result['action']}` | tier=`{escalation_state.get('tier')}` | "
            f"done=`{snapshot['tasks']['done']}`, review=`{snapshot['tasks']['pending_review']}`, "
            f"queued=`{snapshot['tasks']['queued']}` | disk=`{snapshot['resources']['disk_used_pct']}%` | "
            f"{'; '.join(reasons)}"
        )
        if action not in ("wake_l1_diagnose", "wake_l1_deadlock") or not woke_ok:
            append_patrol_log_md(md_line)

        return result


def main() -> int:
    parser = argparse.ArgumentParser(description="Eneik 2-Hour Autonomous L1 Philosopher Patrol")
    parser.add_argument("--dry-run", action="store_true", help="Collect snapshot and print decision without invoking L1")
    args = parser.parse_args()
    res = run_patrol(dry_run=args.dry_run)
    if args.dry_run:
        print(json.dumps(res, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
