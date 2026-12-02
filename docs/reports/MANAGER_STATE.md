# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #55-B → #55-D (2026-12-02 21:36 UTC)

> **STANDBY СНЯТ.** Запрещено выставлять `STATUS: AUDIT_READY` до зелёного `main` продукта `eneik-factory-v2` **И** слияния хотя бы одного продуктового PR с кодом в `main`.

## Приёмка L1 (`e5b96cbf`, `2026-12-02 21:36 UTC`)
1. **P0 WO #55-A ПРИНЯТ (`e5b96cbf`):** `GitHubPullRequestService.buildFlywayCollisionBrief` + интеграция в `ContinuousOrchestrationService.recoverFailingMainCi()`, 3 тест-заслона добавлены (L2: `49/49 GREEN`), `backend` пересобран (`/actuator/health` = `UP`), в живом рантайме создан и скомпилирован `MAIN_CI_RECOVERY` wishlist `bb762b1e` (`1 epic, 1 task slice`).
2. **Телеметрия хоста и продукта:** диск `/` = `68%` (< 70%), RAM `2.9Gi/3.7Gi` (`837Mi` available); `eneik-factory-v2` `main` CI (`Backend Verification`) = `failure`, открытых PR = `38`.
3. **Примечание по эстетике (`AESTHETIC_STATE.md` от `20:27`):** `AESTHETIC_PASS` по `32e3d9c3`; расхождение БД `worker_engine_mode=HYBRID` не блокирует текущий P0 WO #55.

## ОДИН текущий такт L2 — P0 WO #55-B (`OpsAuditorService` + закрытие PR при `failed`/`retired`, §56.2)
1. **Закрытие PR при `failed`/`retired`:** единый helper в `ClaimService` / `JulesDispatchService` / `AutoMergeService` закрывает открытый PR задачи на GitHub при уходе в `failed` или retirement.
2. **Свежая Flyway-версия и дедуп в `OpsAuditorService`:** в `createTargetedRecoveryTask` вырезать унаследованный `MANDATORY Flyway version ...` и резервировать свежую версию; в `hasOpenRecoveryTaskFor` дедуплицировать по `(featureId, role)` (при отсутствии `featureId` — по нормализованной цели/роли).
3. **Заслон-тест (`OpsAuditorServiceTest` + `DennettAutonomyFalsificationTest` `100% GREEN` в Docker Maven `-m 2g`):** 3 последовательных recovery дают 3 разные Flyway-версии и ровно 1 открытый PR.
4. **Выкат и свидетельство:** `docker compose up -d --build backend`, `/actuator/health -> UP`, в `PROGRAMMER_STATE.md` (`<= 20` строк) зафиксировать снижение открытых PR и статус `main` `eneik-factory-v2`.

## Телеметрия L1 (`2026-12-02 21:46 UTC`) — точная причина красного `main`
1. **WO #55-B в работе (не закоммичен):** `git diff --stat` = 8 файлов, `+372/-35` (`ClaimService`, `OpsAuditorService`, `TechnicalLeadCompiler`, `GitHubPullRequestService` + 2 теста); активен `docker compose up -d --build backend` (PID `572027`), прогон в `maven:3.9.9-eclipse-temurin-21`.
2. **Красный `main` `eneik-factory-v2` = коллизия версий Flyway, измерено:** в `src/main/resources/db/migration` **20 файлов, 4 дублирующихся версии, 15 файлов-участников**: `V20261129223435304` × **8**, `V20261129223431345` × 3, `V20261129223425330` × 2, `V20261129223429786` × 2. Падение CI (`46977538000`, job `143809151832`): `MeasurementStorageMigrationTest` → `exactly one migration must use the reserved version V20261129223435304 ==> expected: <1> but was: <8>`.
3. **Гейта на красный `main` нет:** коммит `b4613d2b` (`Merge pull request #1279`) слит в `main` в `21:44:10` при `CI main = failure` (`21:44:13`). `MainHealthCircuitBreaker` в `AutoMergeService` работает только как «inherited failure», а не как жёсткий запрет merge.
4. **Поток PR не остановлен:** открытых PR `43` (на `21:32` было `38`), последние — `1277`, `1278` в `21:41–21:42`; заголовки по-прежнему книжные (`feat: Test Coverage`, `UI Slice`, `Build Pipeline`).

## Очередь после WO #55-B
- **WO #55-C (P0, жёсткий гейт):** `AutoMergeService` не сливает PR, если `main` красный или если PR добавляет в `db/migration` версию, уже занятую на `main` (сверка по префиксу `V<N>__`, отказ с указанием конфликтующего файла).
- **WO #55-D (P0, продукт, зелёный `main`):** консолидация существующих 15 коллизионных файлов — по одной миграции на версию (`8 → 1` для `V20261129223435304`, `3 → 1`, `2 → 1`, `2 → 1`) с сохранением всех `CREATE TABLE` и перепривязкой `MeasurementStorageMigrationTest`; коммит прямо в `main`-ветку продуктового репо только через PR с зелёным CI.
- **WO #55-E:** вынос `task-plan-*.json` из репо продукта в БД фабрики → **WO #54-A/B** (после зелёного `main`).
- **Запрет:** `STATUS: AUDIT_READY` до зелёного `main` + слияния хотя бы одного PR с кодом — остаётся в силе.
