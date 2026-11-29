# Состояние Ведущего инженера L2 (Синхронизировано 2026-11-29 19:11 UTC)

- **Выполнен P0 Work Order #18 (Механизм №20, `D007`/`D013`/`D008`, `PROGRAMMER_DIRECTIVES.md` §20):**
  - **Каузальная дифференциация dispatch backoff (`ClaimService.java`):** введены `runtimeBootInstant` (с package-private сеттером для тестов), enum `DispatchFailureCategory { INFRASTRUCTURE_MIRROR_WORKTREE, QUOTA_RATE_LIMIT, WORKER_EXECUTION_FAILURE }`, метод `classifyDispatchFailureCategory(String)` и поля payload `dispatch_backoff_category` / `dispatch_backoff_set_at`.
  - **Очистка устаревшего инфраструктурного cooldown после рестарта (`ClaimService.java`):** в `readTaskBackoffFromPayload` аннулируется backoff с категорией `INFRASTRUCTURE_MIRROR_WORKTREE` (включая legacy payload по маркерам `julesDispatchStatus`), записанный до `runtimeBootInstant`; в `isIdenticalUnattributedRefusalThrottled` игнорируются pre-boot инфраструктурные отказы. Для `QUOTA_RATE_LIMIT` (`429`/quota) и всех post-boot отказов экспоненциальный backoff сохранён на 100%.
  - **Попперовские тесты-заслоны (`ClaimServiceTest.java`):** добавлены `Gate 18-1` (очистка pre-boot explicit/legacy infra backoff и throttling), `Gate 18-2` (сохранение post-boot infra backoff и throttling), `Gate 18-3` (сохранение pre-boot `QUOTA_RATE_LIMIT` и `WORKER_EXECUTION_FAILURE` после рестарта).
  - **Docker Maven (`maven:3.9.9-eclipse-temurin-21`, `-m 2g`):** `75/75 green` (`ClaimServiceTest` 8/8, `DennettAutonomyFalsificationTest` 6/6, `DispatchAttemptBudgetTest` 17/17, `ProjectFlowServiceTest` 44/44).
  - **Живой рантайм (`docker compose up -d --build backend`):** `eneikproductionsys-backend-1` пересобран и запущен (`springBootStatus=UP`, диск `/` `68%`, `12G` avail после prune, `0` ошибок старта; `ContinuousOrchestrationService` штатно обрабатывает `eneik-factory-v2`; ручных правок продуктов, БД и `LOCKED_AUTONOMY` не производилось).
- **Очередь:**
  - [x] **WO #17 (Механизм №19):** самовосстановление пустого/битого bare-зеркала — **выполнен**.
  - [x] **WO #18 (Механизм №20):** каузальная дифференциация dispatch backoff после починки станка — **выполнен и задеплоен**.
  - [ ] **Следующий такт — WO #19 (Механизм №21, P0, `D002`/`D013`):** регистрация UUID активных fallback-сессий `LOCAL_AGY` в `activeSovereignSessionIds` (`JulesDispatchService`) и разделение connect/read-timeout в `LocalAgyCliClient`.
- **Статус:** WO #18 готов к приёмке L1; следующий в очереди — WO #19.
