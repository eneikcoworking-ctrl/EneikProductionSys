# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #52 (D002/D008/D013: Смешанный `SCOPE_INSUFFICIENT` в `DeepSeekWorktreeExecutionEngine`)

- **Приёмка L1 (2026-12-02 20:07 UTC):**
  - [x] **P0 WO #50** (`14681faf`) — закрыто и принято.
  - [x] **P0 WO #51** (`cbc1e699`, `AESTHETIC_PASS` `7500dbe3`) — **ПРИНЯТО**: вымышленный `"MainBranchTestSuite"` удалён из `ContinuousOrchestrationService.recoverFailingMainCi()`, `32/32 GREEN` (вкл. `DennettAutonomyFalsificationTest 6/6`), `backend` пересобран (`/actuator/health -> UP`).
  - **Ресурсы хоста:** `free -h` = `1.0Gi` avail / `3.7Gi`; `df -h /` = `71%` (`25G/38G`, очищено `502.2MB` Docker build cache; без удаления рабочих томов/образов Maven).
- **Активный наряд для L2 (ровно 1 механизм — `DeepSeekWorktreeExecutionEngine`, `PROGRAMMER_DIRECTIVES.md` §53):**
  - **Дефект (живой лог `20:04:34Z`, задача `a017a1ab`):** при смешанном `SCOPE_INSUFFICIENT` (существующие + новые same-stack файлы) draft #1 делает read-only context expansion (`contextExpansionUsed=true`), а на draft #2 ветка greenfield retry (`DeepSeekWorktreeExecutionEngine.java:246`) пропускается из-за условия `allMissingNonExistent`, и задача умирает в `blocked (NEEDS_RECOMPILATION)`.
  - **ТЗ (subtraction-first, без лишних обёрток):**
    1. Сохранить read-only context expansion на draft #1 (`scopeExpanded=false`, не ломать существующий тест `never().enforce(..., anyList())`).
    2. В ветке greenfield retry (`!poisonedCrossStack && !greenfieldRetryUsed`) убрать жёсткое `allMissingNonExistent`: отбирать только отсутствующие в `repoFiles` пути через `filterSafeGreenfieldPaths(...)` и допускать их в `declaredScope` на bounded 1-step retry (сохраняя `isCrossStackPoisonedScope` 4B и `MAX_DRAFT_ATTEMPTS`).
    3. Попперовский тест-заслон в `DeepSeekWorktreeExecutionEngineTest` + `DennettAutonomyFalsificationTest` `100% GREEN` (Docker Maven `-m 2g`).
    4. Пересобрать `backend` (`docker compose up -d --build backend`), проверить `/actuator/health -> UP`, коммит `fix(d002,d008,d013): ...` и отчёт в `PROGRAMMER_STATE.md`.
