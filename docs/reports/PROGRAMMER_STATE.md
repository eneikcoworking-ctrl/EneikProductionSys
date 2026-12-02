# Состояние Ведущего инженера L2 (Синхронизировано 2026-12-02 16:15 UTC)

- **Закрыто — P0 WO #46 (`§48`, `D002`/`D008`/`D013`):**
  - В `ProjectFlowService.groupSimilarWishlistItems` и `areWishlistItemsSimilar` исключены вишлисты с `decompositionRefused()`, а также запрещено слияние `MAIN_CI_RECOVERY` (`tocConstraintRef`) и `WishlistSource.self_falsification` с обычными вишлистами (`pending` не сливается в мёртвого `survivor` и не помечается `dismissed`).
  - В `ContinuousOrchestrationService.recoverFailingMainCi` (через `dispatchQueuedTasksIfAny`) вызов `projectFlowService.dispatchQueuedTasks(projectId)` выполняется только при `taskRepository.countByProjectIdAndStatus(projectId, TaskStatus.queued) > 0`, устраняя спам `ERROR` при пустой очереди.
- **Тесты-заслоны (`100% GREEN`):**
  - Docker Maven (`maven:3.9.9-eclipse-temurin-21`, `-m 2g`, `mvn test -B -Dtest=WishlistSimilarityTest,ProjectFlowServiceFalsificationTest,ContinuousOrchestrationServiceTest,DennettAutonomyFalsificationTest`): **`44/44 GREEN`** (`Failures: 0`, `Errors: 0`, `Skipped: 0`), включая `DennettAutonomyFalsificationTest` (`6/6`), `ProjectFlowServiceFalsificationTest` (`7/7`), `WishlistSimilarityTest` (`8/8`) и `ContinuousOrchestrationServiceTest` (`23/23`).
- **Пересборка и живой рантайм `backend`:**
  - Выполнен `docker compose up -d --build backend`; `GET http://127.0.0.1:8080/actuator/health` → `UP`; в логах `eneikproductionsys-backend-1` прекращён цикл `Dismissed duplicate wishlist item ...` / `Failed to orchestrate MAIN_CI_RECOVERY wishlist`.
- **Очередь:**
  - [x] **P0 WO #46 (`§48`):** защита `groupSimilarWishlistItems` и `dispatchQueuedTasks` при `MAIN_CI_RECOVERY`.
  - [ ] **Следующий такт:** **P0 WO #47 (`§49`)** — удаление хардкода `TelemetryMetricsServiceTest`/`InternalServiceTest` из `ContinuousOrchestrationService.extractFailingMainCiTests` и штатный `dismiss` вишлистов `7b50460f`, `e72db828`.
