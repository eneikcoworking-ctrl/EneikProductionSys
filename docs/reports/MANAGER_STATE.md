# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #55-A → #55-D (2026-12-02 21:25 UTC)

> **STANDBY СНЯТ.** Запрещено выставлять `STATUS: AUDIT_READY` до выполнения условия директивы `21:10 UTC`: `main` продукта `eneik-factory-v2` зелёный **И** в `main` за такт слит хотя бы один PR с кодом (не `.eneik/records`).

## Диагностика L1 (`cc02637e`, `2026-12-02 21:25 UTC`)
1. **WO #53 (Такт 1 + Такт 2) ЗАКРЫТ:** `cc02637e` (`34/34 GREEN`, `backend` пересобран, `/actuator/health` = `UP`, диск `/` = `67%`).
2. **Новая срочная директива Оператора (`21:10 UTC` + корневой разбор `21:20 UTC`, заменяет п.2 от `21:10`):**
   - `main` `eneikdru/eneik-factory-v2` красный с 30.11 (`MeasurementStorageMigrationTest`: 8 файлов `V20261129223435304__*` с конкурирующими `CREATE TABLE`, плюс группы `…31345 ×3`, `…29786 ×2`, `…25330 ×2`). Переименование миграций **отменено** — нужна консолидация групп.
   - Корень (TOC): у фабрики нет инварианта «одна цель = один живой PR», `OpsAuditorService` копирует `MANDATORY Flyway version` и дедуплицирует по `failedTaskId`, `failed`/`retired` не закрывают открытые PR, `AutoMergeService` не проверяет `main` и коллизии `db/migration`, а `.eneik/records/task-plan-*.json` гоняют цикл bookkeeping в `main`.
   - Полная карта контрактов: [INCIDENT_DIAGNOSIS_2026-12-02_WO55_MAIN_GREEN_ONE_GOAL_ONE_PR.md](INCIDENT_DIAGNOSIS_2026-12-02_WO55_MAIN_GREEN_ONE_GOAL_ONE_PR.md).

## Наряд L2 (строго 1 механизм за такт: `WO #55-A → B → C → D`, детали в `docs/reports/PROGRAMMER_DIRECTIVES.md` §56)
1. **Текущий такт — P0 WO #55-A (`ContinuousOrchestrationService` + `GitHubPullRequestService`):** детерминированный бриф коллизий `db/migration` для `MAIN_CI_RECOVERY` (группы с одной версией, `CREATE TABLE`, ссылки в `src/test`; инструкция консолидации в канонический файл без переименования) + тест-заслон + пересборка `backend` + живое свидетельство (PR `#`, CI `main` = `success`).
2. **Далее строго по очереди:** **WO #55-B** (одна цель = один живой PR: закрытие PR при `failed`/`retired`, свежая Flyway-версия и дедуп по `(featureId, role)` в `OpsAuditorService`) → **WO #55-C** (`AutoMergeService`: при красном `main` только `MAIN_CI_RECOVERY`, сверка `db/migration` с `main`) → **WO #55-D** (вынос `task-plan-*.json` из репо продукта в БД фабрики и удаление цикла `remove orchestrator bookkeeping`).
3. **WO #54-A / WO #54-B** отложены до зелёного `main` `eneik-factory-v2`.
