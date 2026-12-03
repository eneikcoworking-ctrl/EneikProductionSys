# Диагностика L1: Обрыв родословной `MAIN_CI_RECOVERY` (`W_root -> W_slice -> Task`), обрезка промпта `110KB` в `sovereign_host_bridge` и пропуск тестов в `buildFlywayCollisionBrief` (WO #61)

**Дата:** 2026-12-03 04:11 UTC  
**Основание:** Срочная директива Оператора (`2026-12-03 04:06 UTC`, `operator-review / Claude Opus`) в [OPERATOR_DIRECTIVES.md](file:///opt/EneikProductionSys/docs/reports/OPERATOR_DIRECTIVES.md), аудит кода и живой телеметрии после выката `WO #60-C` (`f4d6c070`).  
**Философский профиль (RAG):** `D010` (Голдман — утрата каузальной родословной `data/artifact lineage`), `D003` (Эванс/Леонелли — дрейф контракта `toc_constraint_ref` при передаче между контекстами), `D008` (Поппер — фальсификация сквозного цикла в рантайме), `D013` (Runtime drift — устаревший демон `eneik-sovereign-bridge.service`).

---

## 1. Живая телеметрия и состояние ресурсов (2026-12-03 04:10 UTC)
- **Ресурсы хоста:** диск `/` = `72%` (`26G/38G`, `11G` свободно), RAM `782Mi` available (`Swap: 1.7Gi/4.0Gi`).
- **Рантайм фабрики:** `:8080/actuator/health` = `{"springBootStatus":"UP","status":"ok"}`, `ProxyLeakTask` за последние 15 мин = `0`.
- **Демон моста:** `eneik-sovereign-bridge.service` (`PID 451226`) запущен `2026-12-02 20:19:43 UTC` (не перезапускался после правок).
- **Продукт `eneikdru/eneik-factory-v2`:** `main` всё ещё красный (`a5bca3d`, `4` открытых PR). Зелёный recovery-PR `#1342` (`feat: Test Coverage (81ae6be6)`) был отклонён `AutoMergeService` с `REJECTED_QUINEAN_CORE_VIOLATION` (`03:59:26Z`).

---

## 2. Подтверждённая цепочка отказов (проверено по коду)

### 2.1. Обрыв каузальной родословной `W_root -> W_slice -> Task` (`D010` / `D003`)
1. `ContinuousOrchestrationService.recoverFailingMainCi` ([ContinuousOrchestrationService.java#L1179-L1185](file:///opt/EneikProductionSys/src/main/java/com/eneik/production/services/ContinuousOrchestrationService.java#L1179-L1185)) создаёт корневой вишлист `W_root` с `sourceRoleTag = "BARCAN-TAG-06"` и `tocConstraintRef = "MAIN_CI_RECOVERY"`.
2. `ProjectFlowService.buildTaskGraphForOneEpic` ([ProjectFlowService.java#L3198-L3236](file:///opt/EneikProductionSys/src/main/java/com/eneik/production/services/ProjectFlowService.java#L3198-L3236)) создаёт дочерний `sliceWishlist` (`W_slice`) с `originWishlistId = W_root.getId()`, но передаёт его в `compileSliceMetadata` ([ProjectFlowService.java#L3370-L3423](file:///opt/EneikProductionSys/src/main/java/com/eneik/production/services/ProjectFlowService.java#L3370-L3423)), где `technicalLeadCompiler.compile(...)` ([TechnicalLeadCompiler.java#L460](file:///opt/EneikProductionSys/src/main/java/com/eneik/production/services/compiler/TechnicalLeadCompiler.java#L460)) **перезатирает `W_slice.tocConstraintRef`** ответом LLM (или `"TOC-CONSTRAINT-DECOMPOSITION"`).
3. `TechnicalLeadCompiler.createTaskFromWishlist` ([TechnicalLeadCompiler.java#L689-L713](file:///opt/EneikProductionSys/src/main/java/com/eneik/production/services/compiler/TechnicalLeadCompiler.java#L689-L713)) читает уже перезатёртый `W_slice.getTocConstraintRef()` в `payload.toc_constraint_ref` и ставит `task.sourceWishlistId = W_slice.getId()`.
4. `AutoMergeService.isMainCiRecoveryPr` ([AutoMergeService.java#L1392-L1406](file:///opt/EneikProductionSys/src/main/java/com/eneik/production/services/AutoMergeService.java#L1392-L1406)) и `ContinuousOrchestrationService.isMainCiRecoveryTask` ([ContinuousOrchestrationService.java#L1306-L1328](file:///opt/EneikProductionSys/src/main/java/com/eneik/production/services/ContinuousOrchestrationService.java#L1306-L1328)) проверяют только `W_slice`, не поднимаясь к `originWishlistId`. В результате для нарезанных задач оба метода возвращают **`false`**, блокируя `judgeQuineanEpistemicBoundary` (`:2806`), `refuseMergeByMainHealthOrMigrationCollision` (`:1350`) и дедупликацию recovery-задач.
5. Дополнительно в `AutoMergeService.executeMerge` ([AutoMergeService.java#L1260-L1265](file:///opt/EneikProductionSys/src/main/java/com/eneik/production/services/AutoMergeService.java#L1260-L1265) и [#L1336](file:///opt/EneikProductionSys/src/main/java/com/eneik/production/services/AutoMergeService.java#L1336)): `mainRepairProject` выставляется только при `!checks.successful()`. Если `MAIN_CI_RECOVERY` PR проходит CI полностью зелёным, `mainHealthCircuitBreaker.invalidate(project)` на `:1336` вообще не вызывается.

### 2.2. Обрезка контекста в `sovereign_host_bridge.py` (`D013` / `D003`)
- В [sovereign_host_bridge.py#L398-L435](file:///opt/EneikProductionSys/scripts/sovereign_host_bridge.py#L398-L435) промпты длиннее `110KB` режутся посередине (`...[middle truncated to fit Linux MAX_ARG_STRLEN 128KB]...`) и передаются через `argv` (`-p prompt`, `stdin=DEVNULL`), что уничтожает середину `Dennett Dynamic Scope Expansion` и провоцирует `SCOPE_INSUFFICIENT`.
- Переход на передачу `{"event":"user","message":{"content":prompt}}` через `stdin` в `agy --model <m> --input-format stream-json --output-format stream-json` и обязательный `systemctl restart eneik-sovereign-bridge.service` полностью устраняют ограничение `MAX_ARG_STRLEN`.

### 2.3. Пропуск тестов в `GitHubPullRequestService.buildFlywayCollisionBrief` (`D003`)
- В [GitHubPullRequestService.java#L797](file:///opt/EneikProductionSys/src/main/java/com/eneik/production/services/github/GitHubPullRequestService.java#L797) поиск ссылок в `src/test/` выполняется только по точному `testEntry.getValue().contains(fileName)`, без учёта префикса версии `entry.getKey()` (например, `V20261129223435304` в `MeasurementStorageMigrationTest.java`).

---

## 3. Канонический контракт и ответственные механизмы
- **Инвариант родословной `MAIN_CI_RECOVERY`:**
  - Если корневой вишлист `W_root` имеет `tocConstraintRef == "MAIN_CI_RECOVERY"`, любой его срез `W_slice` и порождённая задача `TaskEntity` обязаны сохранять `tocConstraintRef = "MAIN_CI_RECOVERY"` и `payload.toc_constraint_ref = "MAIN_CI_RECOVERY"`.
  - При наличии `FlywayCollisionBrief` `W_root` получает `sourceRoleTag = "BARCAN-TAG-08"` (реляционная целостность/контракт, Леонелли), а не `BARCAN-TAG-06`.
  - `AutoMergeService.isMainCiRecoveryPr` и `ContinuousOrchestrationService.isMainCiRecoveryTask` обязаны проверять как `sourceWishlist`, так и `sourceWishlist.getOriginWishlistId()`.
  - `AutoMergeService.executeMerge` обязан вызывать `mainHealthCircuitBreaker.invalidate(project)` при успешном слиянии **любого** `MAIN_CI_RECOVERY` PR (включая зелёный PR).
- **Инвариант доставки контекста (`sovereign_host_bridge`):** 0% усечения промпта (`stdin stream-json`), живой процесс `eneik-sovereign-bridge.service` перезапущен.
- **Ответственные механизмы:** `ContinuousOrchestrationService`, `ProjectFlowService`, `TechnicalLeadCompiler`, `AutoMergeService`, `GitHubPullRequestService`, `scripts/sovereign_host_bridge.py`.
