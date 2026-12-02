# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #46 (2026-12-02 16:07 UTC)

- **Текущий активный наряд:** **P0 Work Order #46 (`§48` в `docs/reports/PROGRAMMER_DIRECTIVES.md`)** — устранение мёртвого цикла `MAIN_CI_RECOVERY` (слияние нового `MAIN_CI_RECOVERY` wishlist в `decompositionRefused()` survivor `e72db828` с последующим `dismissed` и безусловным вызовом `dispatchQueuedTasks` при 0 `queued` задач).
- **Объективная телеметрия патруля (`2026-12-02 16:05 UTC`):**
  - `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`): `BLOCKED_BY_MAIN_CI` (`done=60, queued=0, claimed=0, in_progress=0, failed=1149`).
  - В логах `eneikproductionsys-backend-1` (`16:01–16:05 UTC`) подтверждён повторяющийся цикл каждые ~80с: `Created targeted MAIN_CI_RECOVERY wishlist` → `Dismissed duplicate wishlist item ... (merged into e72db828)` → `ERROR Failed to orchestrate MAIN_CI_RECOVERY wishlist: Operational action DISPATCH_QUEUED_TASKS ... precondition is unmet`.
  - В предыдущем такте L2 закрыл WO #45 (`2668/2668 GREEN`, `3e440f05`), фабрика разморожена (`48e64630`), `backend` и `judgment-proxy` в Docker `healthy`.
- **Ожидание от L2:**
  1. Исключить `decompositionRefused()` и защитить `MAIN_CI_RECOVERY` (`self_falsification`) в `ProjectFlowService.groupSimilarWishlistItems`.
  2. Вызывать `dispatchQueuedTasks` в `ContinuousOrchestrationService` (`:1181`) только при наличии `queued` задач.
  3. Добавить попперовские тесты-заслоны (`maven:3.9.9-eclipse-temurin-21`), пересобрать `backend` и подтвердить прекращение цикла в логах.
