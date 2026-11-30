#!/usr/bin/env python3
"""AGY Identity Audit — правда о том, сколько РЕАЛЬНЫХ Google-аккаунтов кормит экосистема.

Мотив (форензика 2026-11-30): PROFILES в sovereign-ops объявляют три «независимых»
аккаунта (account_primary / secondary / tertiary) и relay ротирует их как резерв.
Фактически во всех HOME-ах (root, remotecli..remotecliN) и во всех profiles/*/ лежит
ОДИН И ТОТ ЖЕ OAuth refresh_token => одна квота, одна подписка, один лимит.
Ротация не ротирует бюджет: каждый «резервный» такт выжигает ту же самую квоту.

Скрипт read-only, LLM не вызывает. Возвращает exit 0, если identity-модель честная
(каждый объявленный аккаунт = отдельный refresh_token), иначе exit 2 + отчёт.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path

HOME_CANDIDATES = [
    "/root",
    *[f"/home/remotecli{i}" if i else "/home/remotecli" for i in range(0, 12)],
    "/opt/sovereign-ops/profiles/account_primary",
    "/opt/sovereign-ops/profiles/account_secondary",
    "/opt/sovereign-ops/profiles/account_tertiary",
]


def token_fingerprint(home: Path) -> dict:
    out = {"home": str(home), "exists": home.exists()}
    creds = home / ".gemini" / "oauth_creds.json"
    accounts = home / ".gemini" / "google_accounts.json"
    if creds.exists():
        try:
            data = json.loads(creds.read_text(encoding="utf-8", errors="ignore"))
            rt = str(data.get("refresh_token") or "")
            out["refresh_token_hash"] = hashlib.sha256(rt.encode()).hexdigest()[:12] if rt else ""
            out["access_token_expiry"] = data.get("expiry", "")
        except Exception as exc:  # noqa: BLE001
            out["error"] = f"creds_parse: {exc}"
    else:
        out["refresh_token_hash"] = ""
    if accounts.exists():
        try:
            out["declared_email"] = (json.loads(accounts.read_text(encoding="utf-8", errors="ignore")) or {}).get("active", "")
        except Exception:  # noqa: BLE001
            out["declared_email"] = ""
    return out


def audit() -> dict:
    rows = [r for r in (token_fingerprint(Path(h)) for h in HOME_CANDIDATES) if r.get("refresh_token_hash") or r.get("error")]
    by_hash: dict[str, list[str]] = {}
    for r in rows:
        by_hash.setdefault(r.get("refresh_token_hash", "?"), []).append(r["home"])
    consumers = {h: hs for h, hs in by_hash.items() if len(hs) > 1}
    declared_profiles = sorted(h for h in (r["home"] for r in rows) if "/profiles/" in h)
    distinct_identities = len([h for h in by_hash if h and h != "?"])
    return {
        "checked_at_utc": __import__("datetime").datetime.now(__import__("datetime").timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "homes_with_credentials": len(rows),
        "distinct_identities": distinct_identities,
        "declared_ops_profiles": declared_profiles,
        "identity_groups": consumers,
        "verdict": "MONO_IDENTITY_FAKE_ROTATION" if (len(declared_profiles) > 1 and distinct_identities < len(declared_profiles)) else "OK",
        "rows": rows,
    }


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--json", action="store_true", help="машинный вывод")
    args = ap.parse_args()
    res = audit()
    if args.json:
        print(json.dumps(res, indent=2, ensure_ascii=False))
    else:
        print(f"AGY IDENTITY AUDIT @ {res['checked_at_utc']}")
        print(f"  HOME-ов с credentials: {res['homes_with_credentials']}, различных identity: {res['distinct_identities']}")
        print(f"  объявлено ops-профилей: {len(res['declared_ops_profiles'])}")
        for h, homes in res["identity_groups"].items():
            print(f"  identity {h}: {len(homes)} потребителей -> {', '.join(homes)}")
        print(f"  ВЕРДИКТ: {res['verdict']}")
        if res["verdict"] != "OK":
            print("  => ротация профилей НЕ ротирует квоту; 'независимая проверка на втором профиле' ничего не доказывает.")
    return 0 if res["verdict"] == "OK" else 2


if __name__ == "__main__":
    raise SystemExit(main())
