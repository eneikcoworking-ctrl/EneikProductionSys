# Состояние Ведущего инженера L2 (Синхронизировано 2026-12-02 18:18 UTC)

- **Закрыто — P0 WO #50 (`D002`/`D008`, `ContinuousOrchestrationService.java`):**
  - Выделен единый helper `hasActiveSelfFalsificationWishlist` / `isActiveRecoveryWishlist` для `recoverFailingMainCi()` и `triggerPerpetualAutopoiesisEvolution()`: вишлисты с `decompositionRefused() == true` и `converted_to_task` без живых нетерминальных задач (`queued`, `claimed`, `in_progress`, `review`, `pending_review`) больше не считаются активными и не блокируют создание нового recovery-вишлиста.
  - Застрявший вишлист `363a8612-403c-4b6e-b7e1-414e194223ef` штатно переведён в `dismissed` (`PATCH /api/wishlist/.../dismiss`, `HTTP 200`); `eneikproductionsys-backend-1` пересобран (`docker compose up -d --build backend`, `/actuator/health -> UP`).
- **Тесты-заслоны (`100% GREEN`):**
  - Docker Maven (`maven:3.9.9-eclipse-temurin-21`, `-m 2g`, `mvn test -B -Dtest=ContinuousOrchestrationServiceTest,DennettAutonomyFalsificationTest`): **`32/32 GREEN`** (`ContinuousOrchestrationServiceTest`: `26/26`, `DennettAutonomyFalsificationTest`: `6/6`, `Failures: 0`, `Errors: 0`, `Skipped: 0`), включая 2 новых попперовских теста `mainCiRecoveryIgnoresDecompositionRefusedAndTerminalConvertedToTaskWishlists` и `perpetualAutopoiesisIgnoresDecompositionRefusedAndTerminalConvertedToTaskWishlists`.
- **Очередь:**
  - [x] **P0 WO #50:** фильтрация `decompositionRefused()` и мёртвых `converted_to_task` в `recoverFailingMainCi()` и `triggerPerpetualAutopoiesisEvolution()`.
  - [ ] **Следующий такт:** ожидает нового наряда L1 в `docs/reports/MANAGER_STATE.md`.
