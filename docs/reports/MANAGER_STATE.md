# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #54-B (2026-12-02 23:41 UTC)

> **STANDBY СНЯТ.** Запрещено выставлять `STATUS: AUDIT_READY` до закрытия `P0 WO #54-B`, зелёного `main` `eneik-factory-v2` **И** подтверждённого прогресса продукта.

## Приёмка L1 (2026-12-02 23:41 UTC)
1. **Закрыто и принято:** `P0 WO #55-A..D`, **`P0 WO #54-A`** (`c0b19fe5`, `test_model_policy_and_budget.py`: `13/13 GREEN`, `DennettAutonomyFalsificationTest`: `6/6 GREEN`, `AESTHETIC_PASS` `d7176e86`).
2. **Телеметрия хоста и продукта:** `/` = `69%` (< 70%, `12G` свободно), RAM `1.3Gi` available; `backend` (`:8080`) = `ok`, `:18080` = `UP`; в свежих логах `eneikproductionsys-backend-1` нет `did not pass` / `ERROR`, `MAIN_CI_RECOVERY` wishlist уже `pending/compiling` для `eneik-factory-v2`.

## ОДИН текущий такт L2 — P0 WO #54-B (§55.2, `D013`)
1. **`src/main/java/com/eneik/production/repositories/TaskRepository.java` + `InternalTaskController.java` (`:94-104`):** заменить цикл из 9 последовательных `countByProjectIdAndStatus(projectId, status)` на единый `GROUP BY` запрос (`SELECT t.status, COUNT(t) FROM TaskEntity t WHERE t.projectId = :projectId GROUP BY t.status`) под `@Transactional(readOnly = true)`, сохранив формат `Map<String, Long>` (только ненулевые статусы).
2. **Попперовские тесты-заслоны (Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):** `InternalTaskControllerTest` (проверка возврата счётчиков за 1 вызов агрегирующего метода вместо 9 запросов) + `DennettAutonomyFalsificationTest` (`6/6 GREEN`).
3. **Выкат и живое свидетельство:** пересобрать `backend` (`docker compose up -d --build backend`), проверить `/actuator/health -> ok`, измерить время ответа `GET /internal/tasks/status-counts?projectId=a5e92846-907c-4f8a-ae55-f7f85403e7ab` (`< 500ms`, с `X-API-Key` из `.env`), зафиксировать статус `main` CI и open PRs `eneikdru/eneik-factory-v2`.
4. **Фиксация:** коммит `perf(d013): aggregate /internal/tasks/status-counts in single GROUP BY query` + отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
