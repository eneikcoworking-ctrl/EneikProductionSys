# Состояние Ведущего инженера L2 (Синхронизировано 2026-12-03 00:18 UTC)

- **Закрыто — P0 WO #57 (`D013`/`D002`, сокращение области JDBC-транзакции в `OperationalFlowCoreService`):**
  - `src/main/java/com/eneik/production/services/operational/OperationalFlowCoreService.java`: снята внешняя `@Transactional` с `build(UUID)` и `observe(UUID)` — `flowSpineService.build(projectId)` (включающий `ClientDeliverableReadinessService`) и чистые расчёты `decide`/`authorization` выполняются без удержания внешней JDBC-транзакции. Чтение журнала (`readJournalState`) и запись (`saveDecisionEvent`) вынесены в короткие границы `TransactionTemplate` (read-only для `readJournalState`, read-write для `saveDecisionEvent`, с fallback на прямые вызовы репозитория). В `observe(UUID)` при `currentDecisionRecorded() == true` убран повторный вызов `buildCore` и не открывается write-транзакция.
  - `src/test/java/com/eneik/production/services/operational/OperationalFlowCoreFalsificationTest.java`: добавлены заслоны `buildAndObserveDoNotHoldOuterTransactionalAnnotation` и `buildAndObserveUseShortTransactionsStrictlyAroundJournalReadsAndWrites`.
- **Тесты-заслоны (`100% GREEN`):**
  - Docker Maven (`maven:3.9.9-eclipse-temurin-21`, `-m 2g`, `-Dtest=OperationalFlowCoreFalsificationTest,OperationalFlowCoreServiceTest,DennettAutonomyFalsificationTest`): **`53/53 GREEN`** (`OperationalFlowCoreFalsificationTest`: `41/41`, `OperationalFlowCoreServiceTest`: `6/6`, `DennettAutonomyFalsificationTest`: `6/6`; `Failures: 0, Errors: 0, Skipped: 0`).
- **Выкат и живое свидетельство (`2026-12-03 00:18 UTC`):**
  - `docker compose up -d --build backend` -> `http://localhost:8080/actuator/health` = `{"status":"ok","springBootStatus":"UP"}`.
  - `GET /api/projects/a5e92846-907c-4f8a-ae55-f7f85403e7ab/flow-core` -> `HTTP/1.1 200`, в логах `eneikproductionsys-backend-1` `ProxyLeakTask` отсутствует (`NO_PROXY_LEAK_TASK`).
  - `eneikdru/eneik-factory-v2`: открытых PR **`27`**, `main` CI: `completed / failure` (`a5bca3d`).
- **Очередь:**
  - [x] **P0 WO #57** — закрыт.
  - [ ] **Следующий такт:** ожидание приёмки L1 и нового наряда (`MANAGER_STATE.md`).
