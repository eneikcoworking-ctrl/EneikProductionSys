#!/usr/bin/env python3
"""Relay efficiency ledger (read-only).

Отвечает на два вопроса по живым данным, без реконструкций:
  1) СКОЛЬКО СТОИТ один такт релея (вызовы, оценка входных токенов, $ DeepSeek).
  2) СКОЛЬКО СОБЫТИЙ КЛИЕНТСКОЙ ЦЕННОСТИ этот такт дал (коммиты в main продукта
     и смёрженные PR в продукт — не в собственный код Фабрики).

KPI: estimated_input_tokens_per_client_value_event.
Если знаменатель 0 — стоимость события ценности равна бесконечности (честный вердикт).

Запуск:
  python3 scripts/relay_efficiency_ledger.py                # сегодня UTC
  python3 scripts/relay_efficiency_ledger.py --day 2026-11-30 --write
Ничего не меняет в экосистеме. Только читает файлы, лог и GitHub API (read-only).
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

BUDGET_FILE = Path(os.environ.get("ENEIK_BUDGET_FILE", "/var/lib/eneik_budget.json"))
RELAY_LOG = Path("/var/log/autonomous_factory_relay.log")
REPORT_MD = Path("/opt/EneikProductionSys/docs/reports/RELAY_EFFICIENCY_LEDGER.md")

# Роль -> HOME с per-user контекстом agy (источник «payload»)
ROLE_HOMES = {
    "L1_philosopher(remotecli2)": Path("/home/remotecli2"),
    "L2_engineer(remotecli)": Path("/home/remotecli"),
    "Aesthetic(root)": Path("/root"),
}

# Продукт (клиентская ценность) vs Фабрика (самореференция)
VALUE_REPOS = ["eneikdru/knowledge-base-crie"]
SELF_REPOS = ["eneikdru/eneik-factory-v2"]

BYTES_PER_TOKEN = 4.0
RESEND_FACTOR = 3.0  # каждый tool-шаг заново отправляет накопленный контекст


def day_bounds(day: str) -> tuple[float, float, str]:
    d = datetime.strptime(day, "%Y-%m-%d").replace(tzinfo=timezone.utc)
    start = d.timestamp()
    return start, start + 86400, d.strftime("%Y-%m-%dT%H:%M:%SZ")


def read_budget() -> dict:
    try:
        return json.loads(BUDGET_FILE.read_text())
    except Exception:
        return {}


def count_ticks(day: str) -> dict:
    """Считает по логу релея: запуски тактов, 429-блокировки, паузы daily_cap."""
    res = {"ticks_started": 0, "agy_429": 0, "daily_cap_pauses": 0, "ticks_by_role": {}}
    if not RELAY_LOG.exists():
        return res
    for line in RELAY_LOG.read_text(errors="replace").splitlines():
        if not line.startswith(f"[{day} "):
            continue
        if "Запуск такта агента [" in line:
            res["ticks_started"] += 1
            role = line.split("Запуск такта агента [", 1)[1].split("]", 1)[0]
            res["ticks_by_role"][role] = res["ticks_by_role"].get(role, 0) + 1
        if "429" in line or "credits balance is too low" in line:
            res["agy_429"] += 1
        if "daily_cap" in line:
            res["daily_cap_pauses"] += 1
    return res


def payload_bytes(home: Path, start: float) -> int:
    total = 0
    base = home / ".gemini" / "antigravity-cli" / "conversations"
    if not base.exists():
        return 0
    for p in base.rglob("*"):
        try:
            st = p.stat()
        except OSError:
            continue
        if p.is_file() and st.st_mtime >= start:
            total += st.st_size
    return total


def github_count(repo: str, since_iso: str) -> dict:
    """Коммиты в main и смёрженные PR за день (публичный API, read-only)."""
    out = {"commits_main": 0, "merged_prs": 0, "ok": True}
    try:
        url = f"https://api.github.com/repos/{repo}/commits?sha=main&since={since_iso}&per_page=100"
        with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "eneik-ledger"}), timeout=12) as r:
            data = json.load(r)
        out["commits_main"] = len(data) if isinstance(data, list) else 0
        url = f"https://api.github.com/repos/{repo}/pulls?state=closed&per_page=100&sort=updated&direction=desc"
        with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "eneik-ledger"}), timeout=12) as r:
            prs = json.load(r)
        out["merged_prs"] = sum(1 for p in prs if (p.get("merged_at") or "") >= since_iso)
    except Exception as e:  # noqa: BLE001
        out["ok"] = False
        out["error"] = str(e)[:120]
    return out


def build(day: str) -> dict:
    start, _end, since_iso = day_bounds(day)
    b = read_budget()
    ticks = count_ticks(day)

    roles = {}
    for name, home in ROLE_HOMES.items():
        raw = payload_bytes(home, start)
        roles[name] = {
            "payload_bytes": raw,
            "payload_mb": round(raw / 1e6, 2),
            "est_input_tokens": int(raw / BYTES_PER_TOKEN * RESEND_FACTOR),
        }
    tokens_total = sum(v["est_input_tokens"] for v in roles.values())

    value = {r: github_count(r, since_iso) for r in VALUE_REPOS}
    self_ = {r: github_count(r, since_iso) for r in SELF_REPOS}
    value_events = sum(v["commits_main"] for v in value.values())
    self_events = sum(v["commits_main"] for v in self_.values())

    agy_calls = int(b.get("agy_calls", 0)) if b.get("day") == day else None
    ds_tokens_bd = (b.get("deepseek_tokens") or {}) if b.get("day") == day else {}
    ds_tokens = int(ds_tokens_bd.get("total", 0) or 0) or (
        int(ds_tokens_bd.get("cache_hit", 0) or 0)
        + int(ds_tokens_bd.get("cache_miss", 0) or 0)
        + int(ds_tokens_bd.get("completion", 0) or 0)
    )
    ds_tokens = ds_tokens if b.get("day") == day else None
    n_ticks = ticks["ticks_started"] or None

    return {
        "day": day,
        "ticks": ticks,
        "agy_calls_budget": agy_calls,
        "agy_calls_by_source": b.get("agy_calls_by_source", {}) if b.get("day") == day else {},
        "deepseek_tokens_budget": ds_tokens,
        "deepseek_tokens_by_model": b.get("deepseek_tokens_by_model", {}) if b.get("day") == day else {},
        "payload_by_role": roles,
        "est_input_tokens_total": tokens_total,
        "value_events": {"product": value, "total": value_events},
        "self_events": {"factory": self_, "total": self_events},
        "kpi": {
            "est_input_tokens_per_tick": int(tokens_total / n_ticks) if n_ticks else None,
            "est_input_tokens_per_value_event": int(tokens_total / value_events) if value_events else "INF",
            "value_ratio": round(value_events / (value_events + self_events), 3) if (value_events + self_events) else None,
            "deepseek_tokens_per_tick": int(ds_tokens / n_ticks) if (ds_tokens and n_ticks) else None,
        },
    }


def render_md(rep: dict) -> str:
    k = rep["kpi"]
    lines = [
        "",
        f"### {rep['day']} — релей: стоимость vs ценность (read-only лидер)",
        "",
        "| Метрика | Значение |",
        "|---|---|",
        f"| Тактов запущено (лог) | {rep['ticks']['ticks_started']} |",
        f"| 429-блокировок / пауз по daily_cap | {rep['ticks']['agy_429']} / {rep['ticks']['daily_cap_pauses']} |",
        f"| Вызовов agy (бюджет-файл) | {rep['agy_calls_budget']} |",
        f"| DeepSeek, токенов за день (факт API) | {rep['deepseek_tokens_budget']} |",
        f"| DeepSeek, токенов на такт | {k['deepseek_tokens_per_tick']} |",
        f"| Оценка входных токенов за день | {rep['est_input_tokens_total']:,} |",
        f"| **Токенов на такт** | **{k['est_input_tokens_per_tick']}** |",
        f"| **Токенов на событие клиентской ценности** | **{k['est_input_tokens_per_value_event']}** |",
        f"| Доля работы в продукт (value_ratio) | {k['value_ratio']} |",
        f"| Коммитов в main продукта | {rep['value_events']['total']} |",
        f"| Коммитов в main Фабрики (самореференция) | {rep['self_events']['total']} |",
        "",
        "| Роль (HOME) | Payload, MB | Оценка входных токенов |",
        "|---|---|---|",
    ]
    for name, v in rep["payload_by_role"].items():
        lines.append(f"| {name} | {v['payload_mb']} | {v['est_input_tokens']:,} |")
    lines.append("")
    return "\n".join(lines)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--day", default=datetime.now(timezone.utc).strftime("%Y-%m-%d"))
    ap.add_argument("--write", action="store_true", help="дописать отчёт в docs/reports/RELAY_EFFICIENCY_LEDGER.md")
    ap.add_argument("--json", action="store_true", help="только JSON")
    args = ap.parse_args()

    rep = build(args.day)
    if args.write:
        header = "# RELAY EFFICIENCY LEDGER\n\nЖивые замеры стоимости такта релея и событий клиентской ценности.\n"
        if not REPORT_MD.exists():
            REPORT_MD.write_text(header)
        with REPORT_MD.open("a") as f:
            f.write(render_md(rep))
    if args.json:
        print(json.dumps(rep, ensure_ascii=False, indent=2))
    else:
        print(render_md(rep))
    return 0


if __name__ == "__main__":
    sys.exit(main())
