# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #53 (2026-12-02 20:47 UTC)

## Диагноз L1 (по живым логам `eneikproductionsys-backend-1` и коду)
Конвейер `eneik-factory-v2` зациклился и копит дублирующиеся PR (#1230, #1231, #1235, #1236) по двум причинам в Фабрике 1.0:
1. **`D002/D003` (`SovereignPrAcceptanceService.java:177` + `LocalAgyWorktreeExecutionEngine`):** воркеры `LOCAL_AGY` проходят `Popper Severe Test PASSED`, пушат PR, но не проставляют `task.setQualityGatePassed(true)` (или `SovereignPrAcceptanceService` проверяет `isQualityGatePassed()` до его установки). В итоге `SovereignPrAcceptanceService` логирует `did not pass the quality gate (status=queued); skipping pending_review`, переводит сессию в `failed`, а задача остаётся `queued` и тут же берётся другим воркером повторно!
2. **`D008/D013` (`ContinuousOrchestrationService.java:1126`):** проверка `MAIN_CI_RECOVERY ... already in flight` проверяет только `queued/in_progress/review` (пропуская `claimed` и `pending_review`) и ищет строку только в `task.getTitle()`, хотя скомпилированные задачи имеют продуктовые заголовки (`Test Coverage` и др.). В результате `D008` штампует новые `MAIN_CI_RECOVERY`-вишлисты и дубли.

## Наряд L2 — P0 WO #53 (строго 1 механизм за такт, заслон-тест обязателен)
- **Такт 1 (P0-A — Разблокировка PR `LOCAL_AGY`):**
  - В `LocalAgyWorktreeExecutionEngine` / `SovereignPrAcceptanceService`: обеспечить установку `qualityGatePassed=true` при успешном `Popper Severe Test` + открытом PR (либо корректный переход `queued/claimed -> pending_review` без сброса сессии в `failed`).
  - Заслон-тест: модульный тест в Docker Maven (`SovereignPrAcceptanceServiceTest` / `LocalAgyWorktreeExecutionEngineTest`), воспроизводящий `pr_opened` после `Popper Severe Test PASSED` и проверяющий переход в `pending_review` (а не `failed` + `queued`).
  - Выкат: пересобрать backend (`docker compose up -d --build backend`) и проверить в логах, что новые PR переходят в `pending_review`.
- **Такт 2 (P0-B — Анти-дубликат `MAIN_CI_RECOVERY`):**
  - В `ContinuousOrchestrationService.java:1125+`: учитывать `claimed`, `pending_review` и наличие нетерминальных задач по `wishlistId`/`tocConstraintRef = "MAIN_CI_RECOVERY"`, а также не создавать новый `MAIN_CI_RECOVERY`, если уже есть открытый/ожидающий ревью recovery-PR.
  - Заслон-тест в `ContinuousOrchestrationServiceTest`: воспроизвести задачу в статусе `claimed` / `pending_review` от `MAIN_CI_RECOVERY` и убедиться, что дубль не создаётся.
