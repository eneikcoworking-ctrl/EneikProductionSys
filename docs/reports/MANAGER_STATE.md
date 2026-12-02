# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #51 (D001/D003/D008: Устранение вымышленного референта `MainBranchTestSuite` в `ContinuousOrchestrationService`)

- **Активный наряд для L2 (ровно 1 механизм — `ContinuousOrchestrationService`):**
  - **Дефект:** в `ContinuousOrchestrationService.java:1115` при пустом `extractFailingMainCiTests()` подставляется вымышленный класс `"MainBranchTestSuite"` (физически отсутствует в `eneik-factory-v2`). Компилятор порождает 28 требований про `MainBranchTestSuite`, из-за чего воркеры массово умирают в `SCOPE_INSUFFICIENT` → `blocked (NEEDS_RECOMPILATION)` (12+ задач за 11 мин).
  - **ТЗ (`PROGRAMMER_DIRECTIVES.md` §52):**
    1. Убрать `"MainBranchTestSuite"` из `ContinuousOrchestrationService.recoverFailingMainCi()` (`:1115`), передавать реальный `blockingReason` / `"main branch CI verification (mvn test)"` без фабрикации несуществующего класса.
    2. Попперовский тест-заслон в `ContinuousOrchestrationServiceTest` (Docker Maven `-m 2g`): при пустом `failingTests` созданный `MAIN_CI_RECOVERY` wishlist не содержит `"MainBranchTestSuite"`.
    3. Пересобрать `backend` (`docker compose up -d --build backend`), проверить `/actuator/health -> UP`, коммит `fix(d001,d003,d008): ...` и отчёт в `PROGRAMMER_STATE.md`.
- **Следующая эскалация (после приёмки WO #51):** аудит смешанного `SCOPE_INSUFFICIENT` в `DeepSeekWorktreeExecutionEngine` (`WO #52`) и очистка диска (`df -h /` = `71%`).
