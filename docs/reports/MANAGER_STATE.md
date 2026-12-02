# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #55-C → #55-D → #54 (2026-12-02 22:57 UTC)

> **STANDBY СНЯТ.** Запрещено выставлять `STATUS: AUDIT_READY` до зелёного `main` `eneik-factory-v2` **И** слияния хотя бы одного PR с кодом в `main`.

## Приёмка L1 (2026-12-02 22:57 UTC)
1. **Закрыто и принято:** `P0 WO #55-A` (`e5b96cbf`) и **`P0 WO #55-B`** (`ab2e61bb`, `54/54 GREEN` в Docker Maven включая `DennettAutonomyFalsificationTest`, `AESTHETIC_PASS` `024a7c70`).
2. **Телеметрия хоста и продукта:** `/` = `68%` (< 70%, 12G свободно), RAM `1.1Gi` available; `backend` = `UP` (`/actuator/health: ok`), `[BRANCH-GC]` = `11` open PR(s) (снижение с `43`, свежий PR `#1288`), `main` CI (`Backend Verification`) всё ещё `failure`.

## ОДИН текущий такт L2 — P0 WO #55-C (§56.3, `D003`/`D008`)
1. В `AutoMergeService.executeMerge` (`:1091+`) добавить единый компактный предикат отказа (без дублирования проверок):
   - При `mainHealthCircuitBreaker != null && mainHealthCircuitBreaker.isMainBroken(project)` разрешать merge **только** PR с `MAIN_CI_RECOVERY`.
   - При добавлении/изменении файлов в `src/main/resources/db/migration/` сверять версии `V<N>__` и имена `CREATE TABLE` против текущего `main` (`GitHubPullRequestService`); при коллизии — отказ от merge и возврат на rebase.
2. Прогнать в Docker Maven (`maven:3.9.9-eclipse-temurin-21`, `-m 2g`) `AutoMergeServiceTest,DennettAutonomyFalsificationTest` (`100% GREEN`, новые заслоны `(a)` красный `main` и `(b)` коллизия `V<N>__`/`CREATE TABLE`).
3. Пересобрать `backend` (`docker compose up -d --build backend`), проверить `/actuator/health -> UP`, зафиксировать живую телеметрию (`eneik-factory-v2`: PR `#`, `main` CI, open PRs).
4. Коммит `fix(d003,d008): gate AutoMerge on main health and Flyway/table collision check` + отчёт `<= 20` строк в `docs/reports/PROGRAMMER_STATE.md`.

## Очередь после закрытия WO #55-C
- **WO #55-D (P0, §56.4):** вынос `task-plan-*.json` в БД фабрики и удаление цикла `chore: remove orchestrator bookkeeping`.
- **WO #54-A/B (§55):** возобновление после зелёного `main` `eneik-factory-v2`.
