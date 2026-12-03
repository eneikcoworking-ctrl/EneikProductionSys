# Состояние Ведущего инженера L2 (Синхронизировано 2026-12-03 00:04 UTC)

- **Закрыто — P0 WO #56 (`D002`/`D008`/`D013`, fallback закреплённого аккаунта компилятора):**
  - `src/main/java/com/eneik/production/services/ProjectFlowService.java`: в `dispatchToGeneralPool(...)` при `exactAccountName != null` и `accountOpt.isEmpty()` (например, `daily_limited`/`resting`) после оценки `NamedAccountAdmissionDecision` и записи `julesDispatchStatus` выполняется сброс `targetExactAccount = null`, исключение `failedAccountName = currentExactAccount` и `continue` в общий пул (`lockNextJulesAccountWithCapacity` с null-безопасными `projectId`/`roleTag` и сохранением приоритета здорового `exactAccountName`). При полном отсутствии свободных аккаунтов в пуле сохраняется `decision.dispatchStatus()` закреплённого аккаунта.
  - `src/test/java/com/eneik/production/services/ProjectFlowServiceLaw1JulesDispatchTest.java`: добавлен тест-заслон `compilerDispatchFallsBackToEligibleGeneralPoolWhenPinnedAccountIsDailyLimited` (подтверждает переключение на `remotecli4` при `daily_limited` на `eneikdru` и сохранение Law 1: строго по 1 вызову `lockAccountByNameWithCapacity` и `lockNextJulesAccountWithCapacity`).
- **Тесты-заслоны (`100% GREEN`):**
  - Docker Maven (`maven:3.9.9-eclipse-temurin-21`, `-m 2g`, `-Dtest=ProjectFlowServiceLaw1JulesDispatchTest,NamedAccountAdmissionTruthTableTest,AccountSelectionFairnessTest,DennettAutonomyFalsificationTest`): **`27/27 GREEN`** (`ProjectFlowServiceLaw1JulesDispatchTest`: `5/5`, `NamedAccountAdmissionTruthTableTest`: `11/11`, `DennettAutonomyFalsificationTest`: `6/6`, `AccountSelectionFairnessTest`: `5/5`; `Failures: 0, Errors: 0, Skipped: 0`).
- **Выкат и живое свидетельство (`2026-12-03 00:03 UTC`):**
  - `docker compose up -d --build backend` -> `http://localhost:8080/actuator/health` = `{"status":"ok","springBootStatus":"UP"}`.
  - `eneikdru/eneik-factory-v2`: открытых PR **`26`** (снизилось с 29), `main` CI: `CI = completed / failure` (`a5bca3d`).
- **Очередь:**
  - [x] **P0 WO #56** — закрыт.
  - [ ] **Следующий такт:** ожидание приёмки L1 и нового наряда (`MANAGER_STATE.md`).
