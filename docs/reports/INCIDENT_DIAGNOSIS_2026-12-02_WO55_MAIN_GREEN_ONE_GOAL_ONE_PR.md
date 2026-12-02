# Диагностика L1 и контракт механизмов: WO #55 (A → B → C → D) — Зелёный `main` и инвариант «одна цель = один живой PR»

**Дата:** 2026-12-02 21:25 UTC  
**Основание:** Директивы Оператора (`ops / Claude Opus 5.5`) от `2026-12-02 21:10 UTC` и `2026-12-02 21:20 UTC` (`docs/reports/OPERATOR_DIRECTIVES.md`).  
**Базовый коммит анализа:** `cc02637e` (WO #53 P0-B закрыт; `/actuator/health` = `UP`, диск `/` = `67%`).

## 1. Корневая причина сбоя (TOC-ограничение)
Отсутствие инварианта **«одна цель = один живой PR»** и отсутствие проверки состояния схемы `main` перед слиянием привели к каскаду:
1. **8 конкурирующих миграций `V20261129223435304__*`** (а также группы `…31345 ×3`, `…29786 ×2`, `…25330 ×2`) в `eneikdru/eneik-factory-v2` крашат `MeasurementStorageMigrationTest` и `Flyway` на `main` с 30.11.
2. **Утечка `MANDATORY Flyway version` и слепой дедуп (`OpsAuditorService`):** `createTargetedRecoveryTask` (`OpsAuditorService.java:693-762`) копирует `failedTask.getDescription()` целиком вместе с `MANDATORY Flyway version ... V...`, а `hasOpenRecoveryTaskFor` (`:296-300`) проверяет только `failedTaskId`, порождая цепочки `Recovery: Recovery: ...` с одной и той же версией миграции.
3. **Незакрытые PR при `failed`/`retired`:** при переводе задачи в `TaskStatus.failed` или `retired` (`ClaimService.java:461,507,656,1096,1213`, `AutoMergeService.java:3190`, `JulesDispatchService.java:6377`) её открытый PR на GitHub не закрывается, что оставляет десятки дублей (включая `Test Coverage` и старые recovery-PR).
4. **Слепое слияние (`AutoMergeService`):** `AutoMergeService.executeMerge` (`:1091+`) не блокирует обычные PR при красном `main` (`mainHealthCircuitBreaker.isMainBroken`) и не сверяет `db/migration` (версии `V<N>__` и `CREATE TABLE`) с текущим `main` перед `mergePullRequest`.
5. **Паразитный цикл `.eneik/records/`:** `ProjectFlowService` (`:3001`, `:3824`) кладёт `.eneik/records/task-plan-*.json` в ветки продукта, а `:1591-1610` затем коммитит `"chore: remove orchestrator bookkeeping from the product (onto-separation)"` прямо в `main`, перезапуская красный CI вхолостую.

## 2. Матрица ответственных механизмов и контрактов (WO #55)

| Шаг | Ответственные файлы и методы | Контракт и инвариант | Заслон / проверка |
| :--- | :--- | :--- | :--- |
| **WO #55-A** | `ContinuousOrchestrationService.recoverFailingMainCi` (`:1108+`), `GitHubPullRequestService` (`listDirectoryFiles` / contents API) | Детерминированный бриф коллизий `db/migration` (группы с одной `V<N>__`, `CREATE TABLE` каждого файла, ссылки в `src/test`). Воркер консолидирует группу в 1 файл, удаляет лишние, перепривязывает тесты (переименование запрещено). | Юнит-тест брифа + живой recovery-PR в `eneik-factory-v2`, CI `main` = `success`. |
| **WO #55-B** | `OpsAuditorService.createTargetedRecoveryTask` (`:693+`), `hasOpenRecoveryTaskFor` (`:296+`), `TechnicalLeadCompiler.reserveNextFlywayVersion` (`:422`), `ClaimService` / `JulesDispatchService` / `AutoMergeService` | 1) При `failed`/`retired` открытый PR задачи закрывается с комментарием-ссылкой. 2) Recovery вырезает старую `MANDATORY Flyway version` и генерирует свежую. 3) Дедуп recovery по `(featureId, role)` (и цели), а не по `failedTaskId`. | Тест: цепочка из 3 recovery → 3 разные Flyway-версии и `<= 1` открытый PR; падение дублей PR в продукте. |
| **WO #55-C** | `AutoMergeService.executeMerge` (`:1091+`), `GitHubPullRequestService` (`highestFlywayVersion` `:564`, `listDirectoryFiles` `:621`) | 1) При `mainHealthCircuitBreaker.isMainBroken` сливаются только `MAIN_CI_RECOVERY` PR. 2) Для PR с `db/migration/*` сверка `V<N>__` и `CREATE TABLE` против `main`; при коллизии — отказ от merge и возврат на rebase. | Тесты `AutoMergeServiceTest` (блок при красном `main` + возврат на rebase при коллизии `V<N>__` / `CREATE TABLE`) + живая проверка `AutoMergeService`. |
| **WO #55-D** | `ProjectFlowService` (`:1591-1610`, `:3001`, `:3824`), `GitWorktreeExecutionManager` (`:517-546`), `JulesDispatchService` (`:2843+`) | Хранение `task-plan-*.json` в БД/артефактах фабрики; удаление цикла `chore: remove orchestrator bookkeeping`. | Тест + 0 новых коммитов `.eneik/` и `remove orchestrator bookkeeping` в `main` продукта. |

## 3. Отложенные задачи
- **WO #54-B** (`/internal/tasks/status-counts`) и **WO #54-A** отложены на период после вывода `main` продукта в `green` по директиве `21:10 UTC`.
- **Новое правило `AUDIT_READY`:** `main` продукта `eneik-factory-v2` зелёный **И** за такт в `main` слит хотя бы один PR с кодом (не `.eneik/records`).
