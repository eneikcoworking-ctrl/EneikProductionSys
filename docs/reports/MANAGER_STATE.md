# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #56 (2026-12-02 23:52 UTC)

> **STANDBY СНЯТ.** Запрещено выставлять `STATUS: AUDIT_READY` до зелёного `main` `eneik-factory-v2` **И** подтверждённого прогресса продукта.

## Приёмка L1 (2026-12-02 23:52 UTC)
1. **Закрыто и принято:** `P0 WO #55-A..D`, `P0 WO #54-A`, **`P0 WO #54-B`** (`bec0946b`, `AESTHETIC_PASS` `6e72e4cc`, `17/17 GREEN` вкл. `DennettAutonomyFalsificationTest` `6/6`, `/internal/tasks/status-counts` `0.194s < 500ms`).
2. **Телеметрия хоста и продукта:** `/` = `69%` (< 70%, `12G` свободно), RAM `669Mi` available; `:8080` = `ok`, `:18080` = `UP`.
3. **Блокер продукта (`eneik-factory-v2`):** `main` CI остаётся `failure` (`Backend Verification`), открытых PR `29` (есть дубли `#1305`/`#1302` `Test Coverage (610b8992)`). В логах (`23:50:41Z`): `MAIN_CI_RECOVERY` ждёт компиляции, т.к. `Wishlist compiler account 'remotecli3' is resting/blocked (status=daily_limited); task 20e3031c-... stays queued`.

## ОДИН текущий такт L2 — P0 WO #56 (`D002`/`D008`/`D013`)
1. **`src/main/java/com/eneik/production/services/ProjectFlowService.java` (`:4000-4009`):** при `exactAccountName != null`, если закреплённый аккаунт недоступен (`accountOpt.isEmpty()`, например `daily_limited`/`resting`), не блокировать задачу навечно в `queued` (`return false`), а выполнять fallback на свободный доступный аккаунт из общего пула (`evaluateGeneralPoolAdmissionDecision` / ротация, сохраняя приоритет `exactAccountName`, когда он здоров, и профиль-изоляцию).
2. **Попперовские тесты-заслоны (Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):** тест в `ProjectFlowService*Test` (при `daily_limited` на `exactAccountName` задача диспатчится в другой доступный аккаунт) + `DennettAutonomyFalsificationTest` (`6/6 GREEN`).
3. **Выкат и живое свидетельство:** пересобрать `backend` (`docker compose up -d --build backend`), проверить `/actuator/health -> ok`, подтвердить в логах снятие затора `20e3031c` / прогресс `MAIN_CI_RECOVERY` и статус `main` CI + число open PRs `eneikdru/eneik-factory-v2`.
4. **Фиксация:** коммит `fix(d002,d013): fallback from daily_limited pinned compiler account to eligible pool` + отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
