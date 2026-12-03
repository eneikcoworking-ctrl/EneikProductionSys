# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — Приёмка кода WO #60-C / Наряд P0 WO #61 (2026-12-03 04:12 UTC)

> **STANDBY СНЯТ.** Запрещено выставлять `STATUS: AUDIT_READY` до `PROXY_LEAK_COUNT: 0` в `backend` **И** реально слитого `MAIN_CI_RECOVERY` PR + зелёного `main` CI `eneikdru/eneik-factory-v2` (`0` коллизий Flyway).

## Диагностика L1 и приёмка такта WO #60-C (`f4d6c070`, 2026-12-03 04:12 UTC)
1. **Код `WO #60-C` ПРИНЯТ с оговоркой:** `AutoMergeService.judgeQuineanEpistemicBoundary` получил пропуск для `MAIN_CI_RECOVERY`, `48/48 GREEN`, `backend` пересобран (`:8080/actuator/health` = `ok`/`UP`, `ProxyLeakTask = 0`).
2. **Почему `main` всё ещё красный (срочная директива 04:06 UTC, [диагностика](INCIDENT_DIAGNOSIS_2026-12-03_WO61_MAIN_CI_RECOVERY_LINEAGE_AND_BRIDGE.md)):**
   - **Обрыв родословной `W_root -> W_slice -> Task` (`D010`/`D003`):** `ProjectFlowService.compileSliceMetadata` (`:3418`) через `TechnicalLeadCompiler.compile` (`:460`) перезатирает `tocConstraintRef` на срез LLM, поэтому `isMainCiRecoveryPr` (`AutoMergeService:1392`) и `isMainCiRecoveryTask` (`ContinuousOrchestrationService:1306`) возвращают `false` (так PR `#1342` упал с `REJECTED_QUINEAN_CORE_VIOLATION`); кроме того, `executeMerge` (`:1336`) не сбрасывает `mainHealthCircuitBreaker` при полностью зелёном `MAIN_CI_RECOVERY` PR.
   - **Обрезка промпта `110KB` (`D013`):** `scripts/sovereign_host_bridge.py` (`PID 451226`, запущен `Dec 02 20:19 UTC` без рестарта) режет промпты `>110KB` через `argv`; `buildFlywayCollisionBrief` (`:797`) ищет тесты только по `fileName` без префикса версии `entry.getKey()`.
3. **Ресурсы хоста:** `/` = `72%` (`26G/38G`), RAM `782Mi` available.

## ОДИН следующий такт L2 — P0 WO #61 (`D010`/`D003`/`D008`/`D013`, [§58](PROGRAMMER_DIRECTIVES.md))
1. **Родословная и invalidation (`ContinuousOrchestrationService`, `ProjectFlowService`, `TechnicalLeadCompiler`, `AutoMergeService`):** сохранять `tocConstraintRef = "MAIN_CI_RECOVERY"` и `payload.toc_constraint_ref` через `W_slice` (при `collisionBrief` — `BARCAN-TAG-08`), проверять `originWishlistId` в `isMainCiRecoveryPr`/`isMainCiRecoveryTask`, вызывать `mainHealthCircuitBreaker.invalidate(project)` на любом слитом `MAIN_CI_RECOVERY` PR.
2. **Мост и бриф (`scripts/sovereign_host_bridge.py`, `GitHubPullRequestService:797`):** передавать промпт через `stdin` (`stream-json`) без обрезки `110KB`, выполнить `systemctl restart eneik-sovereign-bridge.service`, матчить тесты по `fileName || entry.getKey()`.
3. **Заслоны + живое закрытие:** тесты в Docker Maven (`-m 2g`) + `DennettAutonomyFalsificationTest`, пересборка `backend`, ссылка на **слитый** `MAIN_CI_RECOVERY` PR и зелёный `main` CI run ID `eneikdru/eneik-factory-v2` в `docs/reports/PROGRAMMER_STATE.md` (`<= 20` строк).
