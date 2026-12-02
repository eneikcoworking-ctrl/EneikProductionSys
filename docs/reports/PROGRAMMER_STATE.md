# Состояние Ведущего инженера L2 (Синхронизировано 2026-12-02 21:14 UTC)

- **Закрыто — P0 WO #53, Такт 2 (P0-B, `D008`/`D013`, анти-дубликат `MAIN_CI_RECOVERY`):**
  - `ContinuousOrchestrationService.recoverFailingMainCi()`: проверка in-flight задач теперь использует `isLiveNonTerminalTask()` (учитывает `claimed` и `pending_review` наряду с `queued`, `in_progress`, `review`) и `isMainCiRecoveryTask()` (проверка `sourceWishlistId`, `payload.toc_constraint_ref`/`tocConstraintRef = "MAIN_CI_RECOVERY"` и заголовка задачи).
  - Добавлена проверка открытых recovery-PR через `GitHubPullRequestService.fetchOpenPullRequests()` (`isMainCiRecoveryPullRequest`), блокирующая создание дубля `MAIN_CI_RECOVERY` wishlist при наличии открытого PR на ветке recovery-задачи или с recovery-заголовком.
  - Выкат: `docker compose up -d --build backend` выполнен, контейнер пересобран и запущен.
- **Тесты-заслоны (`100% GREEN`):**
  - Docker Maven (`maven:3.9.9-eclipse-temurin-21`, `-m 2g`, `-Dtest=ContinuousOrchestrationServiceTest,DennettAutonomyFalsificationTest`): **`34/34 GREEN`** (`28 + 6`, `Failures: 0, Errors: 0, Skipped: 0`), включая новые тесты `mainCiRecoveryDeduplicatesClaimedAndPendingReviewTasksWithProductTitles` и `mainCiRecoveryDoesNotCreateDuplicateWhenRecoveryPrIsOpen`.
- **Очередь:**
  - [x] **P0 WO #53 — Такт 1 (P0-A)** и **Такт 2 (P0-B)** — закрыты.
  - [ ] **Следующий такт:** **P0 WO #54 — Такт 1 (WO #54-A, контур `AUDIT_READY` и эскалации моделей в `scripts/`)**.
