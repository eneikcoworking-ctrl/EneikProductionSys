#!/usr/bin/env python3
"""
Unified Token Telemetry & External Quota Guard for Eneik Ecosystem.

ДИРЕКТИВА ОПЕРАТОРА 2026-12-01:
- Никаких искусственных лимитов и ограничений (нет дневных капов на вызовы AGY,
  нет резервов, нет капов на тики релея, нет искусственных лимитов токенов).
- Всё считаем ТОЛЬКО в токенах с указанием моделей (и DeepSeek, и AGY).
- Единственные блокировки — реальные внешние отказы провайдеров (HTTP 402 /
  баланс DeepSeek ниже физического floor, либо 429 от Google по конкретному профилю)
  и явная ручная пауза Оператора (`factory_paused`).
"""

from __future__ import annotations

import fcntl
import json
import os
import re
import tempfile
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

BUDGET_FILE = Path(os.environ.get("ENEIK_BUDGET_FILE", "/var/lib/eneik_budget.json"))
LOCK_FILE = Path(os.environ.get("ENEIK_BUDGET_LOCK", "/var/lib/eneik_budget.lock"))

DEFAULT_LIMITS = {
    # Искусственные лимиты отключены навсегда (директива Оператора 2026-12-01).
    # Остаются только физические параметры внешнего API DeepSeek:
    "artificial_limits_disabled": True,
    "deepseek_balance_floor_usd": float(os.environ.get("ENEIK_DEEPSEEK_BALANCE_FLOOR_USD", "0.20")),
    "deepseek_balance_cache_sec": 300,
    "deepseek_exhausted_cooldown_sec": 1800,
}

# Официальные ставки DeepSeek ($/1M токенов) — ТОЛЬКО для справочного зеркала.
# Ни один гейт не использует эти значения.
DEEPSEEK_RATES_REF_USD_PER_1M = {
    "deepseek-flash": (0.07, 0.27, 1.10),   # cache hit, cache miss, completion
    "deepseek-v4-pro": (0.14, 0.54, 2.20),
}


def utc_day(now: float | None = None) -> str:
    return datetime.fromtimestamp(now if now is not None else time.time(), tz=timezone.utc).strftime("%Y-%m-%d")


def read_deepseek_api_key() -> str:
    if os.environ.get("DEEPSEEK_API_KEY"):
        return os.environ["DEEPSEEK_API_KEY"].strip()
    for candidate in (
        Path("/opt/EneikProductionSys/.env"),
        Path("/etc/systemd/system/sovereign-ops.service"),
        Path("/opt/agent-support/credentials/deepseek.key"),
    ):
        if not candidate.exists():
            continue
        try:
            text = candidate.read_text(encoding="utf-8", errors="ignore").strip()
            if candidate.name == "deepseek.key" and text and " " not in text:
                return text
            m = re.search(r"(?:^|Environment=[\"']?)DEEPSEEK_API_KEY=([^\s\"']+)", text, re.MULTILINE)
            if m:
                return m.group(1).strip()
        except OSError:
            pass
    return ""


def _empty_state(day: str) -> dict[str, Any]:
    return {
        "day": day,
        "factory_paused": False,
        "pause_reason": "",
        "limits": dict(DEFAULT_LIMITS),
        "agy_calls": 0,
        "agy_calls_by_source": {},
        "agy_calls_by_model": {},
        "agy_tokens": {"input": 0, "output": 0, "thinking": 0, "cache_read": 0, "total": 0},
        "agy_tokens_by_model": {},
        "agy_tokens_by_source": {},
        "agy_accounts": {},
        "agy_worker_fallback_calls": 0,
        "relay_ticks": 0,
        "last_relay_tick_ts": 0.0,
        "relay_emergency_credits": 0,
        "relay_emergency_granted_today": 0,
        "relay_emergency_grants": [],
        "deepseek_calls": 0,
        "deepseek_calls_by_model": {},
        # Реальные затраты токенов (единственная бюджетная единица с 2026-12-01).
        # cache_hit / cache_miss — классы prompt-токенов, completion — ответ модели.
        "deepseek_tokens": {"cache_hit": 0, "cache_miss": 0, "completion": 0, "total": 0},
        "deepseek_tokens_by_model": {},
        "deepseek_tokens_by_source": {},
        # Справочное зеркало ($) из официальных ставок: НЕ гейт, только для чтения глазами.
        "deepseek_usd_ref": 0.0,
        "deepseek_usd_est": 0.0,  # legacy-алиас deepseek_usd_ref (совместимость читателей)
        "deepseek_last_balance_usd": None,
        "deepseek_balance_checked_at": 0.0,
        "deepseek_exhausted_until": 0.0,
        "deepseek_last_error": "",
        "updated_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    }


def _atomic_write_json(path: Path, data: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(prefix=path.name + ".", dir=str(path.parent))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=2)
            f.write("\n")
        os.chmod(tmp, 0o644)
        os.replace(tmp, path)
    finally:
        if os.path.exists(tmp):
            os.unlink(tmp)


def _load_unlocked(now: float | None = None) -> dict[str, Any]:
    day = utc_day(now)
    if BUDGET_FILE.exists():
        try:
            data = json.loads(BUDGET_FILE.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                if data.get("day") != day:
                    fresh = _empty_state(day)
                    fresh["factory_paused"] = bool(data.get("factory_paused", False))
                    fresh["pause_reason"] = str(data.get("pause_reason", ""))
                    fresh["deepseek_last_balance_usd"] = data.get("deepseek_last_balance_usd")
                    fresh["deepseek_balance_checked_at"] = data.get("deepseek_balance_checked_at", 0.0)
                    fresh["deepseek_exhausted_until"] = data.get("deepseek_exhausted_until", 0.0)
                    fresh["agy_accounts"] = dict(data.get("agy_accounts") or {})
                    return fresh
                merged = _empty_state(day)
                merged.update(data)
                limits = {**DEFAULT_LIMITS, **(data.get("limits") or {})}
                limits["artificial_limits_disabled"] = True
                merged["limits"] = limits
                tok = merged.get("deepseek_tokens")
                if not isinstance(tok, dict):
                    tok = {}
                merged["deepseek_tokens"] = {
                    "cache_hit": int(tok.get("cache_hit", 0) or 0),
                    "cache_miss": int(tok.get("cache_miss", 0) or 0),
                    "completion": int(tok.get("completion", 0) or 0),
                    "total": int(tok.get("total", 0) or 0),
                }
                if not isinstance(merged.get("deepseek_tokens_by_model"), dict):
                    merged["deepseek_tokens_by_model"] = {}
                if not isinstance(merged.get("deepseek_tokens_by_source"), dict):
                    merged["deepseek_tokens_by_source"] = {}

                atok = merged.get("agy_tokens")
                if not isinstance(atok, dict):
                    atok = {}
                merged["agy_tokens"] = {
                    "input": int(atok.get("input", 0) or 0),
                    "output": int(atok.get("output", 0) or 0),
                    "thinking": int(atok.get("thinking", 0) or 0),
                    "cache_read": int(atok.get("cache_read", 0) or 0),
                    "total": int(atok.get("total", 0) or 0),
                }
                if not isinstance(merged.get("agy_calls_by_model"), dict):
                    merged["agy_calls_by_model"] = {}
                if not isinstance(merged.get("agy_tokens_by_model"), dict):
                    merged["agy_tokens_by_model"] = {}
                if not isinstance(merged.get("agy_tokens_by_source"), dict):
                    merged["agy_tokens_by_source"] = {}
                merged["agy_accounts"] = dict(data.get("agy_accounts") or {})
                return merged
        except Exception:
            pass
    return _empty_state(day)


def _with_lock(fn):
    LOCK_FILE.parent.mkdir(parents=True, exist_ok=True)
    with open(LOCK_FILE, "a+", encoding="utf-8") as lf:
        fcntl.flock(lf.fileno(), fcntl.LOCK_EX)
        try:
            state = _load_unlocked()
            res, dirty = fn(state)
            if dirty:
                state["updated_at"] = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
                _atomic_write_json(BUDGET_FILE, state)
            return res
        finally:
            fcntl.flock(lf.fileno(), fcntl.LOCK_UN)


def get_status() -> dict[str, Any]:
    return _with_lock(lambda st: (dict(st), False))


def set_factory_paused(paused: bool, reason: str = "") -> dict[str, Any]:
    def _op(st):
        st["factory_paused"] = bool(paused)
        st["pause_reason"] = reason if paused else ""
        return dict(st), True
    return _with_lock(_op)


def is_factory_paused() -> tuple[bool, str]:
    st = get_status()
    return bool(st.get("factory_paused", False)), str(st.get("pause_reason", ""))


def is_deepseek_balance_error(err_text: str, status_code: int | None = None) -> bool:
    if status_code == 402:
        return True
    low = (err_text or "").lower()
    return any(
        tok in low
        for tok in (
            "insufficient balance",
            "insufficient_balance",
            "payment required",
            "http 402",
            "code 402",
            "credit balance is too low",
            "out of balance",
            "no balance",
        )
    )


def fetch_deepseek_balance_usd(api_key: str, timeout: int = 8) -> float | None:
    if not api_key:
        return None
    req = urllib.request.Request(
        "https://api.deepseek.com/user/balance",
        headers={"Authorization": f"Bearer {api_key}", "Accept": "application/json"},
        method="GET",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        if not data.get("is_available", True):
            return 0.0
        infos = data.get("balance_infos") or []
        for info in infos:
            if str(info.get("currency", "")).upper() == "USD":
                return float(info.get("total_balance", 0.0))
        if infos:
            return float(infos[0].get("total_balance", 0.0))
    except Exception:
        return None
    return None


def deepseek_tokens_today(state: dict[str, Any] | None = None) -> int:
    """Суммарные токены за текущий бюджетный день (реальный расход)."""
    st = state if state is not None else get_status()
    tok = st.get("deepseek_tokens") or {}
    total = int(tok.get("total", 0) or 0)
    if total > 0:
        return total
    return int(tok.get("cache_hit", 0) or 0) + int(tok.get("cache_miss", 0) or 0) + int(tok.get("completion", 0) or 0)


def can_use_deepseek(estimated_tokens: int = 20_000, check_remote_balance: bool = True, **_kwargs: Any) -> tuple[bool, str]:
    api_key = read_deepseek_api_key()
    if not api_key:
        return False, "deepseek_key_missing"

    now = time.time()
    st = get_status()
    limits = st["limits"]

    if now < float(st.get("deepseek_exhausted_until", 0.0)):
        rem = int(float(st["deepseek_exhausted_until"]) - now)
        return False, f"deepseek_balance_exhausted_cooldown({rem}s)"

    # Никаких искусственных лимитов токенов — проверяем только реальный баланс аккаунта.
    if check_remote_balance:
        last_checked = float(st.get("deepseek_balance_checked_at", 0.0))
        cached_bal = st.get("deepseek_last_balance_usd")
        if cached_bal is None or (now - last_checked) >= float(limits["deepseek_balance_cache_sec"]):
            bal = fetch_deepseek_balance_usd(api_key)
            if bal is not None:
                def _save_bal(s):
                    s["deepseek_last_balance_usd"] = round(bal, 4)
                    s["deepseek_balance_checked_at"] = now
                    if bal < float(s["limits"]["deepseek_balance_floor_usd"]):
                        s["deepseek_exhausted_until"] = now + float(s["limits"]["deepseek_exhausted_cooldown_sec"])
                        s["deepseek_last_error"] = f"balance_below_floor({bal:.4f} < {s['limits']['deepseek_balance_floor_usd']})"
                    return bal, True
                cached_bal = _with_lock(_save_bal)

        if cached_bal is not None and float(cached_bal) < float(limits["deepseek_balance_floor_usd"]):
            return False, f"deepseek_balance_below_floor(${float(cached_bal):.2f} < ${float(limits['deepseek_balance_floor_usd']):.2f})"

    return True, "ok"


def mark_deepseek_exhausted(reason: str = "http_402") -> None:
    now = time.time()
    def _op(st):
        st["deepseek_exhausted_until"] = now + float(st["limits"]["deepseek_exhausted_cooldown_sec"])
        st["deepseek_last_error"] = reason[:200]
        return None, True
    _with_lock(_op)


def _token_breakdown(usage: dict[str, Any] | None, total_tokens: int = 0) -> tuple[int, int, int, int]:
    """Возвращает (cache_hit, cache_miss, completion, total) в токенах.

    Приоритет — фактические поля `usage` от API DeepSeek. Если разбивки нет,
    единственная честная величина — total_tokens (классифицируем как uncached prompt:
    завышение, а не занижение расхода).
    """
    total_fallback = max(int(total_tokens or 0), 0)
    if usage and isinstance(usage, dict):
        try:
            hit = max(int(usage.get("prompt_cache_hit_tokens", 0) or 0), 0)
            prompt = max(int(usage.get("prompt_tokens", 0) or 0), 0)
            miss = max(int(usage.get("prompt_cache_miss_tokens", 0) or 0), 0)
            comp = max(int(usage.get("completion_tokens", 0) or 0), 0)
            total = max(int(usage.get("total_tokens", 0) or 0), 0)
        except (TypeError, ValueError):
            return 0, total_fallback, 0, total_fallback
        if miss == 0 and prompt > hit:
            miss = prompt - hit
        if comp == 0 and total > prompt:
            comp = total - prompt
        if total == 0:
            total = max(prompt, hit + miss) + comp
        if total > 0:
            return hit, miss, comp, total
    return 0, total_fallback, 0, total_fallback


def _usd_reference(model: str, hit: int, miss: int, comp: int) -> float:
    """Справочное зеркало стоимости. Гейты бюджета его НЕ используют."""
    rates = DEEPSEEK_RATES_REF_USD_PER_1M.get(model)
    if rates is None:
        rates = DEEPSEEK_RATES_REF_USD_PER_1M["deepseek-v4-pro"] if "pro" in (model or "") else DEEPSEEK_RATES_REF_USD_PER_1M["deepseek-flash"]
    cache_rate, input_rate, output_rate = rates
    usd = (hit * cache_rate + miss * input_rate + comp * output_rate) / 1_000_000.0
    return round(max(usd, 0.0), 6)


def record_deepseek_usage(
    model: str,
    total_tokens: int = 0,
    source: str = "generic",
    usage: dict[str, Any] | None = None,
) -> int:
    """
    Учитывает реальный расход DeepSeek в ТОКЕНАХ (единственная бюджетная единица).

    Возвращает фактически списанные токены (total). Разбивка сохраняется
    по классам (cache hit / cache miss / completion), по моделям и по источникам.
    """
    hit, miss, comp, total = _token_breakdown(usage, total_tokens)
    usd_ref = _usd_reference(model, hit, miss, comp)

    def _op(st):
        st["deepseek_calls"] = int(st.get("deepseek_calls", 0)) + 1
        by_m = st.setdefault("deepseek_calls_by_model", {})
        by_m[model] = int(by_m.get(model, 0)) + 1

        tok = st.setdefault("deepseek_tokens", {})
        for key, val in (("cache_hit", hit), ("cache_miss", miss), ("completion", comp), ("total", total)):
            tok[key] = int(tok.get(key, 0) or 0) + int(val)

        per_model = st.setdefault("deepseek_tokens_by_model", {}).setdefault(
            model, {"cache_hit": 0, "cache_miss": 0, "completion": 0, "total": 0}
        )
        for key, val in (("cache_hit", hit), ("cache_miss", miss), ("completion", comp), ("total", total)):
            per_model[key] = int(per_model.get(key, 0) or 0) + int(val)

        per_source = st.setdefault("deepseek_tokens_by_source", {})
        per_source[source] = int(per_source.get(source, 0) or 0) + int(total)

        st["deepseek_usd_ref"] = round(float(st.get("deepseek_usd_ref", 0.0) or 0.0) + usd_ref, 6)
        st["deepseek_usd_est"] = st["deepseek_usd_ref"]  # legacy-алиас
        return total, True

    return int(_with_lock(_op))


def parse_reset_seconds(text: str) -> int:
    m = re.search(r"Resets in (?:(\d+)d)?(?:(\d+)h)?(?:(\d+)m)?(?:(\d+)s)?", text, re.IGNORECASE)
    if m and any(m.groups()):
        d = int(m.group(1) or 0)
        h = int(m.group(2) or 0)
        mn = int(m.group(3) or 0)
        s = int(m.group(4) or 0)
        return d * 86400 + h * 3600 + mn * 60 + s
    return 0


def mark_agy_limit(profile: str, reason: str = "429_resource_exhausted", cooldown_sec: int = 1800) -> None:
    now = time.time()
    parsed_sec = parse_reset_seconds(reason)
    eff_cooldown = parsed_sec if parsed_sec > 0 else cooldown_sec
    is_weekly = eff_cooldown > 86400 or "individual quota reached" in reason.lower()

    def _op(st):
        accs = st.setdefault("agy_accounts", {})
        acc_info = accs.setdefault(profile, {})
        new_until = now + eff_cooldown
        prev_until = float(acc_info.get("exhausted_until", 0.0))
        eff_is_weekly = is_weekly
        # Не откатывать более длинный сброс коротким дефолтом: недельный exhausted_until
        # не должен схлопнуться до 30 мин из-за "AI credits too low" без строки "Resets in".
        if parsed_sec == 0 and prev_until > new_until:
            new_until = prev_until
            eff_is_weekly = (prev_until - now) > 86400 or "individual quota reached" in reason.lower()
        acc_info["status"] = "exhausted"
        acc_info["exhausted_until"] = new_until
        acc_info["last_error"] = reason[:200]
        acc_info["limit_type"] = "weekly" if eff_is_weekly else "5h"
        return None, True
    _with_lock(_op)


def clear_agy_limit(profile: str) -> None:
    def _op(st):
        accs = st.setdefault("agy_accounts", {})
        acc_info = accs.get(profile)
        if not acc_info:
            return None, False
        if (
            acc_info.get("status") == "ok"
            and float(acc_info.get("exhausted_until", 0.0)) == 0.0
            and not acc_info.get("last_error")
            and not acc_info.get("limit_type")
        ):
            return None, False
        acc_info["status"] = "ok"
        acc_info["exhausted_until"] = 0.0
        acc_info["last_error"] = ""
        acc_info["limit_type"] = ""
        return None, True
    _with_lock(_op)


def get_agy_account_status(profile: str) -> dict[str, Any]:
    st = get_status()
    now = time.time()
    acc_info = (st.get("agy_accounts") or {}).get(profile, {})
    exh_until = float(acc_info.get("exhausted_until", 0.0))
    if exh_until > now:
        rem = int(exh_until - now)
        limit_type = acc_info.get("limit_type") or ("weekly" if rem > 86400 else "5h")
        return {
            "status": "exhausted",
            "exhausted_until": exh_until,
            "rem_sec": rem,
            "limit_type": limit_type,
            "last_error": acc_info.get("last_error", "resource_exhausted"),
        }
    return {
        "status": "ok",
        "exhausted_until": 0.0,
        "rem_sec": 0,
        "limit_type": "",
        "last_error": "",
    }


def _agy_token_breakdown(usage: dict[str, Any] | None, total_tokens: int = 0) -> tuple[int, int, int, int, int]:
    """Возвращает (input, output, thinking, cache_read, total) в токенах из вывода agy."""
    total_fallback = max(int(total_tokens or 0), 0)
    if usage and isinstance(usage, dict):
        try:
            inp = max(int(usage.get("input_tokens", usage.get("prompt_tokens", 0)) or 0), 0)
            out = max(int(usage.get("output_tokens", usage.get("completion_tokens", 0)) or 0), 0)
            think = max(int(usage.get("thinking_tokens", 0) or 0), 0)
            cache = max(int(usage.get("cache_read_tokens", 0) or 0), 0)
            total = max(int(usage.get("total_tokens", 0) or 0), 0)
        except (TypeError, ValueError):
            return total_fallback, 0, 0, 0, total_fallback
        if total == 0:
            total = inp + out
        if total > 0:
            return inp, out, think, cache, total
    return total_fallback, 0, 0, 0, total_fallback


def agy_tokens_today(state: dict[str, Any] | None = None) -> int:
    """Суммарные токены AGY за текущий день."""
    st = state if state is not None else get_status()
    tok = st.get("agy_tokens") or {}
    total = int(tok.get("total", 0) or 0)
    if total > 0:
        return total
    return int(tok.get("input", 0) or 0) + int(tok.get("output", 0) or 0)


def can_use_agy(source: str = "generic", is_worker_fallback: bool = False) -> tuple[bool, str]:
    """Искусственные лимиты AGY отключены навсегда. Всегда разрешено."""
    return True, "unlimited"


def record_agy_usage(
    model: str,
    usage: dict[str, Any] | None = None,
    source: str = "generic",
    total_tokens: int = 0,
    is_worker_fallback: bool = False,
    count_call: bool = True,
) -> int:
    """Учитывает вызов и реальные токены AGY с указанием модели."""
    eff_model = str(model or "unknown").strip() or "unknown"
    inp, out, think, cache, total = _agy_token_breakdown(usage, total_tokens)

    def _op(st):
        if count_call:
            st["agy_calls"] = int(st.get("agy_calls", 0)) + 1
            by_s = st.setdefault("agy_calls_by_source", {})
            by_s[source] = int(by_s.get(source, 0)) + 1
            by_m = st.setdefault("agy_calls_by_model", {})
            by_m[eff_model] = int(by_m.get(eff_model, 0)) + 1
            if is_worker_fallback:
                st["agy_worker_fallback_calls"] = int(st.get("agy_worker_fallback_calls", 0)) + 1

        tok = st.setdefault("agy_tokens", {"input": 0, "output": 0, "thinking": 0, "cache_read": 0, "total": 0})
        for key, val in (("input", inp), ("output", out), ("thinking", think), ("cache_read", cache), ("total", total)):
            tok[key] = int(tok.get(key, 0) or 0) + int(val)

        per_model = st.setdefault("agy_tokens_by_model", {}).setdefault(
            eff_model, {"input": 0, "output": 0, "thinking": 0, "cache_read": 0, "total": 0, "calls": 0}
        )
        for key, val in (("input", inp), ("output", out), ("thinking", think), ("cache_read", cache), ("total", total)):
            per_model[key] = int(per_model.get(key, 0) or 0) + int(val)
        if count_call:
            per_model["calls"] = int(per_model.get("calls", 0) or 0) + 1

        per_source = st.setdefault("agy_tokens_by_source", {})
        per_source[source] = int(per_source.get(source, 0) or 0) + int(total)
        return total, True

    return int(_with_lock(_op))


def record_agy_call(
    source: str = "generic",
    is_worker_fallback: bool = False,
    model: str | None = None,
    usage: dict[str, Any] | None = None,
    total_tokens: int = 0,
) -> None:
    if model or usage or total_tokens:
        record_agy_usage(
            model=model or "unknown",
            usage=usage,
            source=source,
            total_tokens=total_tokens,
            is_worker_fallback=is_worker_fallback,
            count_call=True,
        )
        return

    def _op(st):
        st["agy_calls"] = int(st.get("agy_calls", 0)) + 1
        by_s = st.setdefault("agy_calls_by_source", {})
        by_s[source] = int(by_s.get(source, 0)) + 1
        if is_worker_fallback:
            st["agy_worker_fallback_calls"] = int(st.get("agy_worker_fallback_calls", 0)) + 1
        return None, True
    _with_lock(_op)


def check_relay_budget(now: float | None = None) -> tuple[str, int, str]:
    """Returns (decision: 'run'|'paused', wait_sec, detail). Без искусственных лимитов."""
    st = get_status()
    if st.get("factory_paused"):
        return "paused", 300, str(st.get("pause_reason") or "paused_by_operator")
    return "run", 0, "unlimited"


def grant_emergency_relay_credits(
    count: int = 6,
    reason: str = "",
    episode_id: str | None = None,
    granted_by: str = "l1-patrol",
    now: float | None = None,
) -> dict[str, Any]:
    """Совместимость: искусственные лимиты релея отключены, возвращаем статус без ограничений."""
    return {
        "granted": 0,
        "credits_left": 0,
        "granted_today": 0,
        "limit": 0,
        "reason": f"unlimited:{reason}" if reason else "unlimited",
    }


def record_relay_tick(source: str = "factory_relay", now: float | None = None) -> None:
    now = now if now is not None else time.time()
    def _op(st):
        st["relay_ticks"] = int(st.get("relay_ticks", 0)) + 1
        st["last_relay_tick_ts"] = now
        return None, True
    _with_lock(_op)


def get_tokens_summary(state: dict[str, Any] | None = None) -> dict[str, Any]:
    """Единая сводка расхода токенов с разбивкой по провайдерам и моделям."""
    st = state if state is not None else get_status()
    ds_total = deepseek_tokens_today(st)
    agy_total = agy_tokens_today(st)
    return {
        "day": st.get("day"),
        "unit": "tokens",
        "artificial_limits_disabled": True,
        "total_tokens_today": ds_total + agy_total,
        "deepseek": {
            "tokens_today": ds_total,
            "calls_today": int(st.get("deepseek_calls", 0) or 0),
            "breakdown": st.get("deepseek_tokens") or {},
            "by_model": st.get("deepseek_tokens_by_model") or {},
            "by_source": st.get("deepseek_tokens_by_source") or {},
            "usd_reference_only": st.get("deepseek_usd_ref", 0.0),
        },
        "agy": {
            "tokens_today": agy_total,
            "calls_today": int(st.get("agy_calls", 0) or 0),
            "breakdown": st.get("agy_tokens") or {},
            "by_model": st.get("agy_tokens_by_model") or {},
            "by_source": st.get("agy_tokens_by_source") or {},
            "calls_by_model": st.get("agy_calls_by_model") or {},
        },
    }


if __name__ == "__main__":
    import sys
    if len(sys.argv) >= 2 and sys.argv[1] == "pause":
        reason = " ".join(sys.argv[2:]) or "manual_pause"
        print(json.dumps(set_factory_paused(True, reason), ensure_ascii=False, indent=2))
    elif len(sys.argv) >= 2 and sys.argv[1] == "resume":
        print(json.dumps(set_factory_paused(False, ""), ensure_ascii=False, indent=2))
    elif len(sys.argv) >= 2 and sys.argv[1] == "tokens":
        print(json.dumps(get_tokens_summary(), ensure_ascii=False, indent=2))
    else:
        print(json.dumps(get_status(), ensure_ascii=False, indent=2))
