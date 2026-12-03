# Состояние Ведущего инженера L2 (Синхронизировано 2026-12-03 00:46 UTC)

- **Закрыто — P0 WO #59 (`D013`/`D010`, ограничение транзакции `OperationalPolicyService.snapshot()`):**
  - `src/main/java/com/eneik/production/services/operational/OperationalPolicyService.java`: снята внешняя `@Transactional(readOnly = true)` с `snapshot(UUID)`, `authorize(UUID, OperationalAction)` и `requireAllowed(UUID, OperationalAction)` (`TICK_SNAPSHOT` `ThreadLocal` сохранён без изменений).
  - `src/main/java/com/eneik/production/services/operational/FlowSpineService.java`: снята внешняя `@Transactional` с `build(UUID)` и `observe(UUID)`; локальное чтение БД и вычисление `countFailedTheResolverCanAct` (с ленивым `dependsOn`) вынесены в `readLocalModelData(UUID)` под коротким read-only `TransactionTemplate`, а `observe` сохраняет событие через `runInShortTransaction(...)`. Внешние/тяжёлые вызовы (`readinessService.computeForProject`, `systemStatusService.getStatus`, `designAssetService`, `gitHubPullRequestService.branchChecks`) выполняются вне транзакции без удержания Hikari-соединения.
  - `OperationalPolicyServiceTest.java` и `FlowSpineServiceTest.java`: добавлены заслоны `snapshotAuthorizeAndRequireAllowedDoNotHoldOuterTransactionalAnnotation`, `snapshotStillBindsAndClosesThreadLocalTickSnapshot`, `buildAndObserveDoNotHoldOuterTransactionAcrossExternalCalls`.
- **Тесты-заслоны (`100% GREEN`):**
  - Docker Maven (`maven:3.9.9-eclipse-temurin-21`, `-m 2g`, `-Dtest=OperationalPolicyServiceTest,OperationalFlowCoreServiceTest,FlowSpineServiceTest,ContinuousOrchestrationServiceTest,DennettAutonomyFalsificationTest`): **`93/93 GREEN`** (`Failures: 0, Errors: 0, Skipped: 0`).
- **Выкат и живое свидетельство (`2026-12-03 00:46 UTC`):**
  - `docker compose up -d --build backend` -> `http://localhost:8080/actuator/health` = `{"springBootStatus":"UP","status":"ok"}`, `ProxyLeakTask` в логах `eneikproductionsys-backend-1` = `0` (сразу после старта; L1 проверит окно >= 2 мин).
  - `eneikdru/eneik-factory-v2`: открытых PR **`32`**, `main` CI: `completed / failure` (`a5bca3d`, run `46978743164`).
- **Очередь:**
  - [x] **P0 WO #59** — закрыт.
  - [ ] **Следующий такт — P0 WO #60:** разбор причины `main` CI `failure` (`a5bca3d`) и очереди из `32` open PRs в `eneik-factory-v2` на стороне фабрики.
