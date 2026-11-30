#!/usr/bin/env python3
"""Систематический аудит простоев фабрики (> 5 часов) — надфабричный уровень L1 Философа.

Операторская директива (2026-11-30, Дмитрий Ефремов):
    «Делай это систематически, анализируй каждый простой дольше 5 часов.»

Зачем это нужно
---------------
`2026-11-30` показал системный дефект: станок умел *обнаруживать* простой (2-часовой патруль L1
видел `wo_stalled_for_23864s`), но не умел его *объяснять и пробивать*: эскалация L1 трижды
упиралась в `BUDGET_GUARD daily_cap (relay_daily_cap(48/48))` и молча откладывалась до полуночи.
Итог — 7ч 40м простоя (08:52 → 16:32 UTC).

Модуль делает три вещи:
 1. **Детекция эпизодов простоя** по объективным маркерам прогресса продукта: рост `done`
    (смерженные задачи) и/или свежий коммит в `main`. Всё, что не даёт ни одного маркера дольше
    `threshold_sec` (по умолчанию 5ч), — эпизод простоя.
 2. **Классификация причин** по живым данным: исчерпанный лимит тиков релея, красный `main` CI,
    коллизия версий Flyway, флуд дублей `Recovery:` PR, зависший WO, исчерпанные AGY-аккаунты,
    нездоровый рантайм.
 3. **Реестр эпизодов** (`/var/lib/eneik_downtime_ledger.json`) + отчёт
    (`docs/reports/DOWNTIME_AUDIT.md`): каждый простой > 5ч остаётся в истории с причиной,
    длительностью и тем, что его закрыло.

Модуль не содержит таймеров/schedule и не блокируется: один проход, короткие сетевые таймауты,
при недоступности сети — деградация до локальных источников.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import time
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

REPO_DIR = Path(os.environ.get("ENEIK_REPO_DIR", "/opt/EneikProductionSys"))
LEDGER_FILE = Path(os.environ.get("ENEIK_DOWNTIME_LEDGER", "/var/lib/eneik_downtime_ledger.json"))
REPORT_MD = REPO_DIR / "docs" / "reports" / "DOWNTIME_AUDIT.md"
PATROL_LOG_MD = REPO_DIR / "docs" / "reports" / "L1_PATROL_LOG.md"
PATROL_STATE_FILE = Path(os.environ.get("ENEIK_L1_PATROL_STATE_FILE", "/var/lib/eneik_l1_patrol_state.json"))
BUDGET_FILE = Path(os.environ.get("ENEIK_BUDGET_FILE", "/var/lib/eneik_budget.json"))
ESCALATION_FILE = Path(os.environ.get("ENEIK_MODEL_ESCALATION_FILE", "/var/lib/eneik_model_escalation.json"))
WO_STATE_FILE = Path(os.environ.get("ENEIK_WO_STATE_FILE", "/var/lib/eneik_work_order_relay.state.json"))
ENV_FILE = REPO_DIR / ".env"

# Порог «простой > 5 часов» — прямая директива Оператора.
STALL_THRESHOLD_SEC = int(os.environ.get("ENEIK_DOWNTIME_STALL_SEC", str(5 * 3600)))
# От этого порога эпизод критический: эскалация обязана пробить суточный лимит тиков релея.
STALL_EMERGENCY_SEC = int(os.environ.get("ENEIK_DOWNTIME_EMERGENCY_SEC", str(5 * 3600)))
PRODUCT_REPO = os.environ.get("ENEIK_PRODUCT_REPO", "eneikdru/eneik-factory-v2")
GH_API = "https://api.github.com"
NET_TIMEOUT = int(os.environ.get("ENEIK_DOWNTIME_NET_TIMEOUT", "6"))
MAX_LEDGER_EPISODES = 200
RECOVERY_FLOOD_THRESHOLD = int(os.environ.get("ENEIK_RECOVERY_FLOOD_THRESHOLD", "25"))


def _utc(ts: float | None) -> str:
    if not ts:
        return "—"
    return datetime.fromtimestamp(float(ts), tz=timezone.utc).strftime("%Y-%m-%d %H:%M:%S UTC")


def _read_json(path: Path) -> dict[str, Any]:
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except Exception:
        return {}


def _write_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(text, encoding="utf-8")
    tmp.replace(path)


def _write_json(path: Path, data: Any) -> None:
    _write_text(path, json.dumps(data, ensure_ascii=False, indent=2))


def _github_token() -> str:
    token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN") or ""
    if token:
        return token.strip()
    try:
        for line in ENV_FILE.read_text(encoding="utf-8").splitlines():
            if line.startswith("GITHUB_TOKEN="):
                return line.split("=", 1)[1].strip().strip('"').strip("'")
    except Exception:
        pass
    return ""


def _gh_get(path: str, token: str) -> Any:
    if not token:
        raise RuntimeError("no_github_token")
    req = urllib.request.Request(
        f"{GH_API}{path}",
        headers={
            "Authorization": f"Bearer {token}",
            "Accept": "application/vnd.github+json",
            "User-Agent": "eneik-downtime-audit",
        },
    )
    with urllib.request.urlopen(req, timeout=NET_TIMEOUT) as resp:
        return json.loads(resp.read().decode("utf-8"))


def _parse_gh_ts(value: str) -> float:
    try:
        return datetime.strptime(value, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=timezone.utc).timestamp()
    except Exception:
        return 0.0


# ---------------------------------------------------------------------------------------------
# Маркеры прогресса
# ---------------------------------------------------------------------------------------------
def parse_patrol_log_markers(path: Path | None = None) -> list[dict[str, Any]]:
    """Сэмплы (ts, done) из markdown-журнала патруля — объективные маркеры прогресса."""
    path = path or PATROL_LOG_MD
    samples: list[dict[str, Any]] = []
    line_re = re.compile(r"`(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}) UTC`.*?done=`(\d+)`")
    try:
        text = path.read_text(encoding="utf-8")
    except Exception:
        return samples
    for line in text.splitlines():
        m = line_re.search(line)
        if not m:
            continue
        ts = _parse_gh_ts(m.group(1).replace(" ", "T") + "Z")
        if ts:
            samples.append({"ts": ts, "done": int(m.group(2)), "source": "patrol_md"})
    return samples


def collect_live_product_markers(token: str = "") -> dict[str, Any]:
    """Живые маркеры продукта: HEAD `main`, статус CI, PR-флуд, коллизии версий Flyway."""
    token = token or _github_token()
    out: dict[str, Any] = {"repo": PRODUCT_REPO, "ok": False, "errors": []}
    try:
        commits = _gh_get(f"/repos/{PRODUCT_REPO}/commits?sha=main&per_page=1", token)
        head = commits[0]
        msg = (head.get("commit", {}).get("message") or "").splitlines()
        out["head_sha"] = head.get("sha")
        out["head_ts"] = _parse_gh_ts(head.get("commit", {}).get("author", {}).get("date") or "")
        out["head_message"] = (msg[0] if msg else "")[:120]
    except Exception as exc:  # noqa: BLE001
        out["errors"].append(f"commits:{type(exc).__name__}")
        return out

    try:
        runs = _gh_get(f"/repos/{PRODUCT_REPO}/actions/runs?branch=main&per_page=1", token)
        run = (runs.get("workflow_runs") or [{}])[0]
        out["ci_conclusion"] = run.get("conclusion") or run.get("status") or "unknown"
        out["ci_run_url"] = run.get("html_url")
        out["ci_run_ts"] = _parse_gh_ts(run.get("created_at") or "")
    except Exception as exc:  # noqa: BLE001
        out["ci_conclusion"] = "unknown"
        out["errors"].append(f"runs:{type(exc).__name__}")

    try:
        prs = _gh_get(f"/repos/{PRODUCT_REPO}/pulls?state=open&per_page=100", token)
        out["open_prs"] = len(prs)
        out["recovery_prs"] = len(
            [p for p in prs if "recovery:" in str(p.get("title") or "").lower()]
        )
        out["newest_pr_number"] = max([int(p.get("number") or 0) for p in prs], default=0)
        out["newest_pr_ts"] = max([_parse_gh_ts(p.get("created_at") or "") for p in prs], default=0.0)
    except Exception as exc:  # noqa: BLE001
        out["errors"].append(f"pulls:{type(exc).__name__}")

    try:
        items = _gh_get(f"/repos/{PRODUCT_REPO}/contents/src/main/resources/db/migration?ref=main", token)
        dups: dict[str, int] = {}
        if isinstance(items, list):
            versions: dict[str, int] = {}
            for item in items:
                name = str(item.get("name") or "")
                if name.lower().endswith(".sql"):
                    v = name.split("__")[0]
                    versions[v] = versions.get(v, 0) + 1
            dups = {v: c for v, c in versions.items() if c > 1}
        out["flyway_dups"] = dups
    except Exception as exc:  # noqa: BLE001
        out["flyway_dups"] = {}
        out["errors"].append(f"migrations:{type(exc).__name__}")

    out["ok"] = bool(out.get("head_ts"))
    return out


# ---------------------------------------------------------------------------------------------
# Чистые функции (покрыты тестами без сети)
# ---------------------------------------------------------------------------------------------
def detect_idle_episodes(
    samples: list[dict[str, Any]],
    *,
    threshold_sec: int = STALL_THRESHOLD_SEC,
    now_ts: float | None = None,
    head_commit_ts: float = 0.0,
) -> list[dict[str, Any]]:
    """Интервалы без объективного прогресса продукта длиной >= `threshold_sec`.

    Прогресс = рост `done` ИЛИ более свежий коммит в `main`, чем на предыдущем наблюдении.
    """
    now_ts = now_ts or time.time()
    clean = sorted([s for s in samples if s.get("ts")], key=lambda s: float(s["ts"]))
    if not clean:
        return []

    last_progress = float(clean[0]["ts"]) - 1.0
    if head_commit_ts:
        last_progress = max(last_progress, float(head_commit_ts))

    episodes: list[dict[str, Any]] = []
    current: dict[str, Any] | None = None
    prev: dict[str, Any] | None = None

    for s in clean:
        ts = float(s["ts"])
        done = int(s.get("done") or 0)
        if prev is None:
            progressed = True
        else:
            progressed = done > int(prev.get("done") or 0)
            if head_commit_ts and head_commit_ts > float(prev["ts"]):
                progressed = True
        if progressed:
            last_progress = max(last_progress, ts)
            if current is not None and float(current["start_ts"]) < last_progress:
                current["end_ts"] = last_progress
                current["open"] = False
                current["duration_sec"] = max(0.0, last_progress - float(current["start_ts"]))
                episodes.append(current)
                current = None
        if ts - last_progress >= threshold_sec:
            if current is None:
                current = {
                    "start_ts": last_progress,
                    "done_at_start": int((prev or {}).get("done") or done),
                    "done_at_end": done,
                    "samples": 1,
                }
            else:
                current["samples"] = int(current.get("samples", 0)) + 1
                current["done_at_end"] = done
        prev = s

    if current is not None:
        start = float(current["start_ts"])
        if now_ts - start >= threshold_sec:
            current["end_ts"] = now_ts
            current["open"] = True
            current["duration_sec"] = now_ts - start
            episodes.append(current)
        else:
            tail = max(float(clean[-1]["ts"]), start)
            current["end_ts"] = tail
            current["open"] = False
            current["duration_sec"] = tail - start
            episodes.append(current)
    return episodes


def classify_causes(evidence: dict[str, Any], *, episode_start_ts: float = 0.0) -> list[dict[str, Any]]:
    """Причинная цепочка простоя по объективным данным (порядок = приоритет внимания)."""
    causes: list[dict[str, Any]] = []
    now_ts = float(evidence.get("now_ts") or time.time())

    budget = evidence.get("budget") or {}
    limits = budget.get("limits") or {}
    ticks = int(budget.get("relay_ticks") or 0)
    max_ticks = int(limits.get("relay_daily_ticks") or 0)
    last_tick_ts = float(budget.get("last_relay_tick_ts") or 0.0)
    credits = int(budget.get("relay_emergency_granted_today") or 0)
    if max_ticks and ticks >= max_ticks:
        in_window = (last_tick_ts >= episode_start_ts) if episode_start_ts else True
        causes.append(
            {
                "code": "relay_daily_cap",
                "kind": "mechanism",
                "detail": (
                    f"relay_daily_cap({ticks}/{max_ticks}); последний тик {_utc(last_tick_ts)} "
                    f"{'внутри' if in_window else 'до'} эпизода; emergency-кредитов выдано сегодня: {credits}"
                ),
            }
        )

    product = evidence.get("product") or {}
    conclusion = str(product.get("ci_conclusion") or "").lower()
    if conclusion in ("failure", "timed_out", "startup_failure", "cancelled"):
        causes.append(
            {
                "code": "main_ci_red",
                "kind": "product",
                "detail": (
                    f"CI `main` = {conclusion} на {str(product.get('head_sha') or '')[:8]} "
                    f"({_utc(product.get('ci_run_ts'))}) → новые PR получают `ciStatus=failure`, авто-мёрж стоит"
                ),
            }
        )

    dups = product.get("flyway_dups") or {}
    if dups:
        worst = sorted(dups.items(), key=lambda kv: -int(kv[1]))[:3]
        causes.append(
            {
                "code": "flyway_version_collision",
                "kind": "mechanism",
                "detail": f"дубли V-версий в `main`: {', '.join(f'{v}x{c}' for v, c in worst)}",
            }
        )

    recovery_prs = int(product.get("recovery_prs") or 0)
    open_prs = int(product.get("open_prs") or 0)
    if recovery_prs >= RECOVERY_FLOOD_THRESHOLD:
        causes.append(
            {
                "code": "recovery_flood",
                "kind": "mechanism",
                "detail": (
                    f"открыто {open_prs} PR, из них {recovery_prs} — дубли `Recovery:`; "
                    f"новейший #{product.get('newest_pr_number')} в {_utc(product.get('newest_pr_ts'))}"
                ),
            }
        )

    wo = evidence.get("wo_state") or {}
    wo_last = float(wo.get("last") or 0.0)
    if wo.get("pending_stage") and wo_last and (now_ts - wo_last) >= STALL_THRESHOLD_SEC:
        age = int(now_ts - wo_last)
        causes.append(
            {
                "code": "wo_stalled_in_stage",
                "kind": "mechanism",
                "detail": (
                    f"WO завис на стадии `{wo.get('pending_stage')}` {age}s "
                    f"(attempts={wo.get('attempts', 0)}, last={_utc(wo_last)})"
                ),
            }
        )

    accounts = budget.get("agy_accounts") or {}
    if accounts:
        eligible = [
            name
            for name, info in accounts.items()
            if str((info or {}).get("status")) != "exhausted"
            or float((info or {}).get("exhausted_until") or 0) <= now_ts
        ]
        if not eligible:
            causes.append(
                {
                    "code": "agy_accounts_exhausted",
                    "kind": "mechanism",
                    "detail": "все AGY-аккаунты исчерпаны → L1/L2 не могут быть разбужены на AGY",
                }
            )

    services = evidence.get("services") or {}
    bad = [f"{name}={info.get('detail')}" for name, info in services.items() if info and info.get("ok") is False]
    if bad:
        causes.append({"code": "runtime_unhealthy", "kind": "mechanism", "detail": "; ".join(bad)})

    if not causes:
        causes.append(
            {
                "code": "no_progress_markers",
                "kind": "unknown",
                "detail": "ни мержей, ни коммитов, известные причины не подтверждены — нужен разбор логов рантайма",
            }
        )
    return causes


def merge_episode_into_ledger(
    ledger: dict[str, Any], episode: dict[str, Any], causes: list[dict[str, Any]], *, now_ts: float
) -> dict[str, Any]:
    """Идемпотентное (по start_ts) обновление реестра эпизодов простоя."""
    episodes = ledger.setdefault("episodes", [])
    episode_id = f"dt-{int(episode['start_ts'])}"
    target = next((e for e in episodes if e.get("id") == episode_id), None)
    if target is None:
        target = {"id": episode_id, "start_ts": float(episode["start_ts"]), "first_seen_ts": now_ts}
        episodes.append(target)
    open_ = bool(episode.get("open"))
    duration = float(episode.get("duration_sec") or 0)
    target.update(
        {
            "started_utc": _utc(episode["start_ts"]),
            "last_seen_utc": _utc(now_ts),
            "end_ts": None if open_ else float(episode.get("end_ts") or 0.0) or None,
            "ended_utc": None if open_ else _utc(episode.get("end_ts")),
            "open": open_,
            "duration_sec": int(duration),
            "critical": duration >= STALL_EMERGENCY_SEC,
            "done_at_start": episode.get("done_at_start"),
            "done_at_end": episode.get("done_at_end"),
            "causes": causes,
            "cause_codes": [c["code"] for c in causes],
        }
    )
    episodes.sort(key=lambda e: float(e.get("start_ts") or 0))
    if len(episodes) > MAX_LEDGER_EPISODES:
        ledger["episodes"] = episodes[-MAX_LEDGER_EPISODES:]
    ledger["updated_utc"] = _utc(now_ts)
    ledger["stall_threshold_sec"] = STALL_THRESHOLD_SEC
    return target


def render_report(
    ledger: dict[str, Any], *, active: dict[str, Any] | None, now_ts: float, product: dict[str, Any]
) -> str:
    hours_thr = STALL_THRESHOLD_SEC // 3600
    lines = [
        "# Аудит простоев фабрики (систематически, порог > 5 часов)",
        "",
        "Автоматический надфабричный анализ L1 Философа (`scripts/idle_downtime_audit.py`, вызывается "
        "2-часовым патрулём `eneik-l1-patrol.timer`). Каждый эпизод без объективного прогресса продукта "
        f"(ни мержей, ни коммитов в `main`) длиной ≥ `{hours_thr}ч` попадает в реестр с причинной цепочкой.",
        "",
        f"- Обновлено: `{_utc(now_ts)}`",
        f"- Продукт: `{PRODUCT_REPO}` → HEAD `{str(product.get('head_sha') or '—')[:8]}` "
        f"(`{_utc(product.get('head_ts'))}`), CI `main` = **{product.get('ci_conclusion') or 'unknown'}**, "
        f"открытых PR: `{product.get('open_prs', '—')}` (из них `Recovery:` `{product.get('recovery_prs', '—')}`)",
        f"- Всего эпизодов в реестре: `{len(ledger.get('episodes') or [])}`",
        "",
    ]
    if active:
        dur = int(active.get("duration_sec") or 0)
        lines += [
            "## 🔴 Активный простой",
            "",
            f"- Начало: `{active.get('started_utc')}` → длительность **{dur // 3600}ч {dur % 3600 // 60}м**",
            f"- Задачи в продукте: done `{active.get('done_at_start')}` → `{active.get('done_at_end')}`",
            "- Причины:",
        ]
        for cause in active.get("causes") or []:
            lines.append(f"  - **`{cause['code']}`** ({cause['kind']}) — {cause['detail']}")
        lines.append("")
    else:
        lines += ["## 🟢 Активного простоя > 5ч нет", ""]

    historical = [e for e in (ledger.get("episodes") or []) if not e.get("open")]
    if historical:
        lines += [
            "## История закрытых эпизодов",
            "",
            "| Начало | Длительность | done | Причины |",
            "|---|---|---|---|",
        ]
        for ep in historical[-12:]:
            dur = int(ep.get("duration_sec") or 0)
            codes = ", ".join(f"`{c}`" for c in (ep.get("cause_codes") or [])) or "—"
            lines.append(
                f"| `{ep.get('started_utc')}` | {dur // 3600}ч {dur % 3600 // 60}м | "
                f"{ep.get('done_at_start')} → {ep.get('done_at_end')} | {codes} |"
            )
        lines.append("")

    lines += [
        "## Правила разбора (для Оператора)",
        "",
        "1. Каждая причина из списка обязана превратиться в **механизм станка** (Work Order для L2), "
        "а не в ручную правку продукта.",
        "2. Простой ≥ 5ч автоматически выдаёт **emergency-кредиты релею** (пробивает `relay_daily_cap`), "
        "поэтому станок больше не может «молча ждать полуночи».",
        "3. Эпизод закрывается только объективно: новый коммит в `main` или рост `done`.",
        "",
        f"_Реестр: `{LEDGER_FILE}`_",
        "",
    ]
    return "\n".join(lines)


# ---------------------------------------------------------------------------------------------
# Основной проход
# ---------------------------------------------------------------------------------------------
def run_audit(
    *,
    now_ts: float | None = None,
    use_network: bool = True,
    persist: bool = True,
    services: dict[str, Any] | None = None,
) -> dict[str, Any]:
    now_ts = now_ts or time.time()
    patrol_state = _read_json(PATROL_STATE_FILE)
    budget = _read_json(BUDGET_FILE)
    wo_state = _read_json(WO_STATE_FILE)
    escalation = _read_json(ESCALATION_FILE)

    samples = parse_patrol_log_markers()
    if patrol_state.get("last_checked_ts"):
        samples.append(
            {
                "ts": float(patrol_state["last_checked_ts"]),
                "done": int(patrol_state.get("last_done") or 0),
                "source": "patrol_state",
            }
        )

    product = collect_live_product_markers() if use_network else {"repo": PRODUCT_REPO, "ok": False, "errors": ["network_disabled"]}
    head_ts = float(product.get("head_ts") or 0.0)
    if head_ts:
        samples.append({"ts": head_ts, "done": int((patrol_state or {}).get("last_done") or 0), "source": "gh_head"})

    episodes = detect_idle_episodes(samples, now_ts=now_ts, head_commit_ts=head_ts)
    ledger = _read_json(LEDGER_FILE) or {"episodes": []}

    active: dict[str, Any] | None = None
    for ep in episodes:
        evidence = {
            "now_ts": now_ts,
            "budget": budget,
            "wo_state": wo_state,
            "escalation": escalation,
            "product": product,
            "services": services or {},
        }
        causes = classify_causes(evidence, episode_start_ts=float(ep["start_ts"]))
        merged = merge_episode_into_ledger(ledger, ep, causes, now_ts=now_ts)
        if ep.get("open"):
            active = merged

    result = {
        "now_ts": now_ts,
        "now_utc": _utc(now_ts),
        "threshold_sec": STALL_THRESHOLD_SEC,
        "active_episode": active,
        "episodes_seen": len(episodes),
        "product": product,
        "requires_escalation": bool(active and int(active.get("duration_sec") or 0) >= STALL_EMERGENCY_SEC),
    }

    if persist:
        _write_json(LEDGER_FILE, ledger)
        _write_text(
            REPORT_MD,
            render_report(ledger, active=active, now_ts=now_ts, product=product),
        )
    return result


def main() -> int:
    parser = argparse.ArgumentParser(description="Систематический аудит простоев фабрики (> 5 часов)")
    parser.add_argument("--dry-run", action="store_true", help="Только анализ, без записи реестра/отчёта")
    parser.add_argument("--no-network", action="store_true", help="Не обращаться к GitHub API")
    parser.add_argument("--threshold-hours", type=float, default=None, help="Порог эпизода в часах (по умолчанию 5)")
    parser.add_argument("--json", action="store_true", help="Печать результата как JSON")
    args = parser.parse_args()

    if args.threshold_hours:
        global STALL_THRESHOLD_SEC, STALL_EMERGENCY_SEC
        STALL_THRESHOLD_SEC = int(args.threshold_hours * 3600)
        STALL_EMERGENCY_SEC = int(args.threshold_hours * 3600)

    result = run_audit(use_network=not args.no_network, persist=not args.dry_run)
    if args.json or args.dry_run:
        print(json.dumps(result, ensure_ascii=False, indent=2))
    else:
        active = result.get("active_episode")
        if active:
            print(
                f"Активный простой: {active.get('started_utc')} "
                f"({int(active.get('duration_sec') or 0) // 3600}ч) причины={active.get('cause_codes')}"
            )
        else:
            print("Активного простоя > порога нет.")
    return 2 if result.get("requires_escalation") else 0


if __name__ == "__main__":
    raise SystemExit(main())
