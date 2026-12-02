# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #50 (`ContinuousOrchestrationService`, `D002`/`D008`)

- **Вердикт патруля L1 (2026-12-02 18:10 UTC, `wake_l1_diagnose`):**
  - Продукт `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`) в вечном тупике `BLOCKED_BY_MAIN_CI` (`done=63, queued=0, in_progress=0, pending_review=0, failed=1149`, `flow-core`: `pendingWishlist=0`, `systemStatus=idle_no_actionable_work`).
  - `ContinuousOrchestrationService` (`:1143`) каждые ~75с пишет `MAIN_CI_RECOVERY wishlist already pending/compiling`, т.к. вишлист `363a8612-403c-4b6e-b7e1-414e194223ef` (`pending`) попал в `decompositionRefused() == true` до WO #49. `ProjectFlowService` (`:943`) пропускает его по `WishlistEntity::movable`, а `ContinuousOrchestrationService` (`:1136-1140`, `:1317-1321`) не проверяет `!w.decompositionRefused()` и наличие живых задач у `converted_to_task`.
- **Активный наряд L2:** **P0 WO #50** (см. `docs/reports/PROGRAMMER_DIRECTIVES.md` §51):
  1. В `ContinuousOrchestrationService.recoverFailingMainCi()` и `triggerPerpetualAutopoiesisEvolution()` исключить из активных `decompositionRefused()` и `converted_to_task` без живых нетерминальных задач.
  2. Добавить попперовские тест-заслоны (`Gate`) в Docker Maven (`-m 2g`) + `DennettAutonomyFalsificationTest` (`100% GREEN`).
  3. Перевести `363a8612-403c-4b6e-b7e1-414e194223ef` в `dismissed` через API, пересобрать `backend`, проверить старт нового `MAIN_CI_RECOVERY`.
- **Ресурсы хоста:** `df -h /` = `71%` (`11G` свободно, `docker builder prune -f` освободил `0B`), RAM avail = `1.2Gi` (`Swap` 2.2Gi/4.0Gi).
